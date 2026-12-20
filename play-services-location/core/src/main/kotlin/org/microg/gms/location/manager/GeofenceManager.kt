/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.location.manager

import android.Manifest
import android.app.AlarmManager
import android.app.AppOpsManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.internal.safeparcel.SafeParcelableSerializer
import com.google.android.gms.location.GeofenceStatusCodes
import com.google.android.gms.location.GeofencingEvent
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.Granularity
import com.google.android.gms.location.ILocationCallback
import com.google.android.gms.location.LocationAvailability
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.internal.ClientIdentity
import com.google.android.gms.location.internal.ParcelableGeofence
import com.google.android.gms.location.internal.RemoveGeofencingRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.microg.gms.location.isInterpolated
import org.microg.gms.location.withoutInternalExtras
import org.microg.gms.utils.IntentCacheManager
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import android.location.LocationManager as SystemLocationManager

/** App-scoped registration, fused sampling, suspend-safe deadlines, and same-boot recovery. */
internal class GeofenceManager(
    private val context: Context,
    private val locations: LocationManager,
    override val lifecycle: Lifecycle,
) : LifecycleOwner {
    private val engine = GeofenceLifecycleEngine<PendingIntent, Location, ParcelableGeofence>(::geofenceDistanceMeters)
    private val ownerIdentities = mutableMapOf<String, ClientIdentity>()
    private val bindings = mutableMapOf<String, IBinder>()
    private val bindingRequests = mutableMapOf<String, GeofenceSamplerRequest>()
    private val cache by lazy { IntentCacheManager.create<LocationManagerService, Bundle>(context, CACHE_TYPE) }
    private val mainHandler by lazy { Handler(context.mainLooper) }
    private val alarmManager by lazy { context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager }
    private val appOpsManager by lazy { context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager }
    private val osWakeLock: PowerManager.WakeLock? by lazy {
        runCatching {
            (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "microg:geofence-delivery")
                ?.apply { setReferenceCounted(false) }
        }.getOrNull()
    }
    private val wakeGate = WakeLeaseGate(object : WakeLockAdapter {
        override fun acquire(timeoutMs: Long) {
            runCatching { osWakeLock?.acquire(timeoutMs) }
        }

        override fun release() {
            runCatching {
                if (osWakeLock?.isHeld == true) osWakeLock?.release()
            }
        }
    })

    private val ready = CompletableDeferred<Unit>()
    private val lock = Mutex()
    private val deliveryLock = Mutex()
    @Volatile private var started = false
    private var holdingService = false
    private var receiversRegistered = false
    private var appOpsWatching = false
    private var scheduledAlarmAtMs: Long? = null
    private var deadlineFallbackJob: Job? = null

    @Volatile
    private var watchedPackages: Set<String> = emptySet()

    private class ProbeJob(val highAccuracy: Boolean) {
        lateinit var job: Job
        /** Still waiting for its fix. Until it has one, a GPS probe may take its place. */
        var acquiring = true
    }
    private val probesInFlight = mutableMapOf<String, ProbeJob>()

    private val deadlineAlarmListener = if (Build.VERSION.SDK_INT >= 24) {
        AlarmManager.OnAlarmListener {
            scheduledAlarmAtMs = null
            launchWithWake { handleDeadline() }
        }
    } else {
        null
    }

    private val locationStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (watchedPackages.isEmpty()) return
            launchWithWake { handleEnvironmentChanged() }
        }
    }

    private val packageStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_PACKAGE_REMOVED &&
                intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
            ) {
                return
            }
            val pkg = intent?.data?.schemeSpecificPart
            if (pkg != null && pkg !in watchedPackages) return
            launchWithWake { handleEnvironmentChanged() }
        }
    }

    private val appOpsListener = AppOpsManager.OnOpChangedListener { _, packageName ->
        if (watchedPackages.isEmpty()) return@OnOpChangedListener
        if (packageName != null && packageName !in watchedPackages) return@OnOpChangedListener
        launchWithWake { handleEnvironmentChanged() }
    }

    fun start() {
        if (started) return
        started = true
        registerSystemWatchers()
        cache
    }

    fun stop() {
        cancelDeadline()
        unregisterSystemWatchers()
        probesInFlight.values.toList().forEach { it.job.cancel() }
        probesInFlight.clear()
        bindings.clear()
        bindingRequests.clear()
        wakeGate.releaseAll()
        started = false
    }

    private fun registerSystemWatchers() {
        if (!receiversRegistered) {
            val locationFilter = IntentFilter().apply {
                addAction(SystemLocationManager.MODE_CHANGED_ACTION)
                addAction(SystemLocationManager.PROVIDERS_CHANGED_ACTION)
            }
            val packageFilter = IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_DATA_CLEARED)
                addDataScheme("package")
            }
            runCatching {
                ContextCompat.registerReceiver(
                    context,
                    locationStateReceiver,
                    locationFilter,
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                ContextCompat.registerReceiver(
                    context,
                    packageStateReceiver,
                    packageFilter,
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                receiversRegistered = true
            }.onFailure {
                runCatching { context.unregisterReceiver(locationStateReceiver) }
                runCatching { context.unregisterReceiver(packageStateReceiver) }
            }
        }
        if (!appOpsWatching) {
            runCatching {
                appOpsManager?.startWatchingMode(AppOpsManager.OPSTR_FINE_LOCATION, null, appOpsListener)
                appOpsWatching = true
            }
        }
    }

    private fun unregisterSystemWatchers() {
        if (receiversRegistered) {
            receiversRegistered = false
            runCatching { context.unregisterReceiver(locationStateReceiver) }
            runCatching { context.unregisterReceiver(packageStateReceiver) }
        }
        if (appOpsWatching) {
            appOpsWatching = false
            runCatching { appOpsManager?.stopWatchingMode(appOpsListener) }
        }
    }

    private fun ownPermission(): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        if (Build.VERSION.SDK_INT >= 29 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return true
    }

    private fun isLocationEnabled(): Boolean {
        val system = context.getSystemService(Context.LOCATION_SERVICE) as? SystemLocationManager ?: return true
        return runCatching { LocationManagerCompat.isLocationEnabled(system) }.getOrDefault(true)
    }

    private fun ownerAccess(owner: GeofenceOwner): GeofenceOwnerAccess {
        val pm = context.packageManager
        val installedUid = try {
            pm.getApplicationInfo(owner.packageName, 0).uid
        } catch (_: PackageManager.NameNotFoundException) {
            return GeofenceOwnerAccess.REMOVED
        } catch (_: RuntimeException) {
            return GeofenceOwnerAccess.BLOCKED
        }
        if (installedUid != owner.uid) return GeofenceOwnerAccess.REMOVED
        if (pm.checkPermission(Manifest.permission.ACCESS_FINE_LOCATION, owner.packageName) != PackageManager.PERMISSION_GRANTED) {
            return GeofenceOwnerAccess.REMOVED
        }
        if (Build.VERSION.SDK_INT >= 29 &&
            pm.checkPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION, owner.packageName) != PackageManager.PERMISSION_GRANTED
        ) {
            return GeofenceOwnerAccess.REMOVED
        }
        val appOpAllowed = try {
            val ops = appOpsManager ?: return GeofenceOwnerAccess.ALLOWED
            val mode = if (Build.VERSION.SDK_INT >= 29) {
                ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_FINE_LOCATION, owner.uid, owner.packageName)
            } else {
                @Suppress("DEPRECATION")
                ops.checkOpNoThrow(AppOpsManager.OPSTR_FINE_LOCATION, owner.uid, owner.packageName)
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (_: Exception) {
            false
        }
        return if (appOpAllowed) GeofenceOwnerAccess.ALLOWED else GeofenceOwnerAccess.BLOCKED
    }

    private fun currentEnvironment(): GeofenceEnvironment {
        val available = ownPermission() && isLocationEnabled()
        return object : GeofenceEnvironment {
            override val ownAvailable: Boolean = available
            // A batch can restore hundreds of entries for the same package.
            private val access = mutableMapOf<GeofenceOwner, GeofenceOwnerAccess>()
            override fun ownerAccess(owner: GeofenceOwner) = access.getOrPut(owner) {
                this@GeofenceManager.ownerAccess(owner)
            }
        }
    }

    suspend fun add(owner: ClientIdentity, request: GeofencingRequest?, intent: PendingIntent?): Int {
        start()
        withTimeout(5_000) { ready.await() }
        val ownerKey = GeofenceOwner(owner.packageName, owner.uid)
        val env = currentEnvironment()
        if (env.ownerAccess(ownerKey) != GeofenceOwnerAccess.ALLOWED) {
            return GeofenceStatusCodes.GEOFENCE_INSUFFICIENT_LOCATION_PERMISSION
        }
        if (!env.ownAvailable) {
            return GeofenceStatusCodes.GEOFENCE_NOT_AVAILABLE
        }
        if (intent == null || intent.creatorUid != owner.uid || intent.creatorPackage != owner.packageName) {
            return CommonStatusCodes.DEVELOPER_ERROR
        }
        if (Build.VERSION.SDK_INT >= 31 && intent.isImmutable) {
            return CommonStatusCodes.DEVELOPER_ERROR
        }
        val fences = request?.geofences?.map { it as? ParcelableGeofence ?: return CommonStatusCodes.DEVELOPER_ERROR }
            ?: return CommonStatusCodes.DEVELOPER_ERROR
        val specPairs = fences.map { it.toSpec() to it }

        var probes: List<GeofenceProbeRequest> = emptyList()
        val status = lock.withLock {
            val now = SystemClock.elapsedRealtime()
            val freshEnv = currentEnvironment()
            when (val result = engine.add(ownerKey, intent, specPairs, request.initialTrigger, now, freshEnv)) {
                is GeofenceAddResult.Rejected -> {
                    result.outcome?.let {
                        persistChanges(it)
                        applyRuntimeState(it, throwOnBindError = false)
                    }
                    when (result.error) {
                        GeofenceAddError.INSUFFICIENT_LOCATION_PERMISSION ->
                            GeofenceStatusCodes.GEOFENCE_INSUFFICIENT_LOCATION_PERMISSION
                        GeofenceAddError.NOT_AVAILABLE -> GeofenceStatusCodes.GEOFENCE_NOT_AVAILABLE
                        GeofenceAddError.TOO_MANY_GEOFENCES -> GeofenceStatusCodes.GEOFENCE_TOO_MANY_GEOFENCES
                        GeofenceAddError.TOO_MANY_PENDING_INTENTS -> GeofenceStatusCodes.GEOFENCE_TOO_MANY_PENDING_INTENTS
                        GeofenceAddError.DEVELOPER_ERROR -> CommonStatusCodes.DEVELOPER_ERROR
                    }
                }

                is GeofenceAddResult.Accepted -> {
                    val previousIdentity = ownerIdentities[owner.packageName]
                    ownerIdentities[owner.packageName] = owner
                    try {
                        persistChanges(result.outcome)
                        applyRuntimeState(result.outcome, throwOnBindError = true)
                        probes = result.outcome.probeRequests
                        CommonStatusCodes.SUCCESS
                    } catch (_: Exception) {
                        // A failed registration must not leave newly admitted fences behind.
                        val rolledBack = engine.rollbackAdd(owner.packageName, result.previousEntries,
                            SystemClock.elapsedRealtime(), freshEnv, result.previousDiagnostics)
                        if (previousIdentity != null && engine.hasOwner(owner.packageName)) {
                            ownerIdentities[owner.packageName] = previousIdentity
                        }
                        persistChanges(rolledBack)
                        runCatching { applyRuntimeState(rolledBack, throwOnBindError = false) }
                        GeofenceStatusCodes.GEOFENCE_NOT_AVAILABLE
                    }
                }
            }
        }
        dispatchProbes(probes)
        return status
    }

    internal suspend fun contains(owner: ClientIdentity, id: String): Boolean {
        start()
        withTimeout(5_000) { ready.await() }
        return lock.withLock { engine.getRecord(owner.packageName, id)?.owner?.uid == owner.uid }
    }

    /** The live state of [owner]'s fence [id] for `GEOFENCES_V1` `stats`, or null when [owner] holds no such fence. */
    internal suspend fun stats(owner: ClientIdentity, id: String): Bundle? {
        start()
        withTimeout(5_000) { ready.await() }
        val fields = lock.withLock {
            engine.stats(GeofenceOwner(owner.packageName, owner.uid), id, SystemClock.elapsedRealtime())
        } ?: return null
        return Bundle().apply {
            for ((key, value) in fields) when (value) {
                is Int -> putInt(key, value)
                is Long -> putLong(key, value)
                is Float -> putFloat(key, value)
                is Boolean -> putBoolean(key, value)
            }
        }
    }

    suspend fun remove(owner: ClientIdentity, request: RemoveGeofencingRequest?): Int {
        start()
        withTimeout(5_000) { ready.await() }
        if (request == null) return CommonStatusCodes.DEVELOPER_ERROR
        if (request.pendingIntent?.let { it.creatorUid != owner.uid } == true) return CommonStatusCodes.DEVELOPER_ERROR
        val probes = lock.withLock {
            val outcome = engine.remove(
                owner = GeofenceOwner(owner.packageName, owner.uid),
                requestIds = request.geofenceIds.orEmpty().toSet(),
                destination = request.pendingIntent,
                nowMs = SystemClock.elapsedRealtime(),
                env = currentEnvironment(),
            )
            persistChanges(outcome)
            applyRuntimeState(outcome, throwOnBindError = false)
            outcome.probeRequests
        }
        dispatchProbes(probes)
        return CommonStatusCodes.SUCCESS
    }

    suspend fun removeAll(owner: ClientIdentity): Int {
        start()
        withTimeout(5_000) { ready.await() }
        val probes = lock.withLock {
            val outcome = engine.removeAll(
                owner = GeofenceOwner(owner.packageName, owner.uid),
                nowMs = SystemClock.elapsedRealtime(),
                env = currentEnvironment(),
            )
            persistChanges(outcome)
            applyRuntimeState(outcome, throwOnBindError = false)
            outcome.probeRequests
        }
        dispatchProbes(probes)
        return CommonStatusCodes.SUCCESS
    }


    fun handleCacheIntent(intent: Intent) {
        cache.processIntent(intent)
        launchWithWake {
            val outcome = lock.withLock {
                val now = SystemClock.elapsedRealtime()
                val env = currentEnvironment()
                var pruneCache = cache.getEntries().size > 500
                for (row in cache.getEntries().take(500)) {
                    runCatching {
                        row.classLoader = ParcelableGeofence::class.java.classLoader
                        val pkg = requireNotNull(row.getString("owner"))
                        val uid = row.getInt("uid")
                        val ownerIdentity = ClientIdentity(pkg).apply {
                            this.uid = uid
                            this.pid = 0
                            this.attributionTag = row.getString("attr")
                        }
                        val pending = requireNotNull(row.getParcelable<PendingIntent>("intent"))
                        val fence = requireNotNull(row.getParcelable<ParcelableGeofence>("fence"))
                        val state = GeofenceState(
                            inside = when (row.getInt("inside", -1)) {
                                1 -> true
                                0 -> false
                                else -> null
                            },
                            enteredAt = row.getLong("entered"),
                            dwelled = row.getBoolean("dwelled"),
                            dwellArmed = row.getBoolean("armed"),
                            // No pending indoor fix: the outside fix that ended it may never have been written.
                            enteredViaIndoor = row.getBoolean("viaIndoor"),
                            indoorSuppressedUntilMs = row.getLong("suppressedUntil"),
                        )
                        if (pending.creatorUid == uid && pending.creatorPackage == pkg) {
                            val record = GeofenceRecord(
                                owner = GeofenceOwner(pkg, uid),
                                destination = pending,
                                spec = fence.toSpec(),
                                initialTrigger = row.getInt("initial"),
                                payload = fence,
                                state = state,
                            )
                            if (engine.restoreEntry(record, now, env)) {
                                if (pkg !in ownerIdentities) ownerIdentities[pkg] = ownerIdentity
                            } else {
                                pruneCache = true
                            }
                        } else {
                            pruneCache = true
                        }
                    }.onFailure { pruneCache = true }
                }
                val reconciled = engine.reconcile(now, env)
                persistChanges(reconciled, pruneCache)
                applyRuntimeState(reconciled, throwOnBindError = false)
                ready.complete(Unit)
                reconciled
            }
            dispatchProbes(outcome.probeRequests)
        }
    }

    /** Evaluates [locationsBatch] and delivers its transitions; returns its probes instead of dispatching them when not [dispatch]. */
    private suspend fun evaluateLocations(
        ownerPackage: String,
        locationsBatch: List<Location>,
        dispatch: Boolean = true,
    ): List<GeofenceProbeRequest> {
        if (locationsBatch.isEmpty()) return emptyList()
        val outcome = lock.withLock {
            val now = SystemClock.elapsedRealtime()
            val wallNow = System.currentTimeMillis()
            val fixes = locationsBatch.map { loc ->
                val elapsedMs = loc.elapsedRealtimeNanos / 1_000_000L
                GeofenceFix(
                    latitude = loc.latitude,
                    longitude = loc.longitude,
                    accuracy = loc.accuracy,
                    hasAccuracy = loc.hasAccuracy(),
                    elapsedMs = elapsedMs,
                    // The triggering location goes to the app: without microG's internal mark.
                    raw = loc.withoutInternalExtras(),
                    timeMs = loc.time.takeIf { it > 0L } ?: (wallNow - (now - elapsedMs)),
                    interpolated = loc.isInterpolated,
                )
            }
            val result = engine.onLocationBatch(ownerPackage, fixes, now, currentEnvironment())
            persistChanges(result)
            applyRuntimeState(result, throwOnBindError = false)
            result
        }
        deliverAll(outcome.deliveries)
        if (!dispatch) return outcome.probeRequests
        dispatchProbes(outcome.probeRequests)
        return emptyList()
    }

    private suspend fun handleAvailability(ownerPackage: String, available: Boolean) {
        val outcome = lock.withLock {
            val result = engine.onLocationAvailabilityChanged(
                ownerPackage = ownerPackage,
                available = available,
                nowMs = SystemClock.elapsedRealtime(),
                env = currentEnvironment(),
            )
            persistChanges(result)
            applyRuntimeState(result, throwOnBindError = false)
            result
        }
        dispatchProbes(outcome.probeRequests)
    }

    private suspend fun handleSamplerCancelled(ownerPackage: String, binder: IBinder) {
        val outcome = lock.withLock {
            // Removing a superseded sampling request also cancels its callback. Only react to the active one.
            if (bindings[ownerPackage] !== binder) return@withLock null
            probesInFlight.remove(ownerPackage)?.job?.cancel()
            bindings.remove(ownerPackage)
            bindingRequests.remove(ownerPackage)
            val result = engine.onSamplerCancelled(ownerPackage, SystemClock.elapsedRealtime(), currentEnvironment())
            persistChanges(result)
            applyRuntimeState(result, throwOnBindError = false)
            result
        }
        if (outcome != null) {
            dispatchProbes(outcome.probeRequests)
        }
    }

    private suspend fun handleDeadline() {
        val outcome = lock.withLock {
            val result = engine.onDeadline(SystemClock.elapsedRealtime(), currentEnvironment())
            persistChanges(result)
            applyRuntimeState(result, throwOnBindError = false)
            result
        }
        dispatchProbes(outcome.probeRequests)
    }

    private suspend fun handleEnvironmentChanged() {
        val outcome = lock.withLock {
            val result = engine.onEnvironmentChanged(SystemClock.elapsedRealtime(), currentEnvironment())
            persistChanges(result)
            applyRuntimeState(result, throwOnBindError = false)
            result
        }
        dispatchProbes(outcome.probeRequests)
    }

    private fun persistChanges(outcome: GeofenceStepOutcome<PendingIntent, Location, ParcelableGeofence>, prune: Boolean = false) {
        if (!prune && outcome.saved.isEmpty() && outcome.removedKeys.isEmpty()) return
        cache.replaceAll(engine.allRecords().map { record ->
            Bundle().apply {
                putString("owner", record.owner.packageName)
                putInt("uid", record.owner.uid)
                ownerIdentities[record.owner.packageName]?.attributionTag?.let { putString("attr", it) }
                putParcelable("intent", record.destination)
                putParcelable("fence", record.payload)
                putInt("initial", record.initialTrigger)
                putInt(
                    "inside",
                    when (record.state.inside) {
                        true -> 1
                        false -> 0
                        null -> -1
                    },
                )
                putLong("entered", record.state.enteredAt)
                putBoolean("dwelled", record.state.dwelled)
                putBoolean("armed", record.state.dwellArmed)
                putBoolean("viaIndoor", record.state.enteredViaIndoor)
                putLong("suppressedUntil", record.state.indoorSuppressedUntilMs)
            }
        })
    }

    private suspend fun applyRuntimeState(
        outcome: GeofenceStepOutcome<PendingIntent, Location, ParcelableGeofence>,
        throwOnBindError: Boolean,
    ) {
        var nextDeadline = outcome.nextDeadlineElapsedMs
        val desiredSamplers = outcome.desiredSamplers

        // Unbind owners that are removed, suspended, or waiting for recovery backoff.
        for (pkg in bindings.keys.filter { it !in desiredSamplers }.toList()) {
            probesInFlight.remove(pkg)?.job?.cancel()
            bindings.remove(pkg)?.let { locations.removeBinderRequest(it) }
            bindingRequests.remove(pkg)
        }

        for ((pkg, desired) in desiredSamplers) {
            if (bindings.containsKey(pkg) && bindingRequests[pkg] == desired) continue
            bindings.remove(pkg)?.let { locations.removeBinderRequest(it) }
            bindingRequests.remove(pkg)
            val ownerIdentity = ownerIdentities[pkg] ?: continue
            val binder = Binder()
            val callback = object : ILocationCallback.Stub() {
                override fun onLocationResult(result: LocationResult?) {
                    val batch = result?.locations?.takeIf { it.isNotEmpty() }
                        ?: result?.lastLocation?.let { listOf(it) }
                        ?: return
                    launchWithWake { evaluateLocations(pkg, batch) }
                }

                override fun onLocationAvailability(availability: LocationAvailability?) {
                    val available = availability?.isLocationAvailable ?: return
                    launchWithWake { handleAvailability(pkg, available) }
                }

                override fun cancel() {
                    launchWithWake { handleSamplerCancelled(pkg, binder) }
                }
            }
            try {
                locations.addBinderRequest(
                    ownerIdentity,
                    binder,
                    callback,
                    LocationRequest.Builder(desired.plan.priority, desired.plan.intervalMs)
                        .setMinUpdateIntervalMillis(desired.minUpdateIntervalMs)
                        .setGranularity(Granularity.GRANULARITY_FINE)
                        .setMaxUpdateAgeMillis(0)
                        .build(),
                    isInternalSampler = true,
                )
                bindings[pkg] = binder
                bindingRequests[pkg] = desired
            } catch (e: Exception) {
                runCatching { locations.removeBinderRequest(binder) }
                if (throwOnBindError) throw e
                val retryOutcome = engine.onSamplerBindFailed(pkg, SystemClock.elapsedRealtime(), currentEnvironment())
                persistChanges(retryOutcome)
                nextDeadline = retryOutcome.nextDeadlineElapsedMs
            }
        }

        ownerIdentities.keys.retainAll { engine.hasOwner(it) }
        watchedPackages = ownerIdentities.keys.toSet()
        scheduleDeadline(nextDeadline)

        // Registrations outlive the registering client's Binder connection. Starting the existing
        // service also permits same-boot intent-cache recovery after process recreation.
        if (outcome.hasEntries && !holdingService) {
            context.startService(Intent(context, GoogleLocationManagerService::class.java))
            holdingService = true
        } else if (!outcome.hasEntries && holdingService) {
            context.stopService(Intent(context, GoogleLocationManagerService::class.java))
            holdingService = false
        }
    }

    private fun cancelDeadline() {
        deadlineFallbackJob?.cancel()
        deadlineFallbackJob = null
        scheduledAlarmAtMs = null
        val listener = deadlineAlarmListener
        if (Build.VERSION.SDK_INT >= 24 && listener != null) {
            runCatching { alarmManager?.cancel(listener) }
        }
    }

    private fun scheduleDeadline(deadlineElapsedMs: Long?) {
        if (deadlineElapsedMs == null) {
            cancelDeadline()
            return
        }
        val now = SystemClock.elapsedRealtime()
        val targetMs = maxOf(deadlineElapsedMs, now)
        val existing = scheduledAlarmAtMs
        if (existing != null && existing >= now && abs(targetMs - existing) <= 500L) {
            return
        }
        cancelDeadline()
        val delayMs = (targetMs - now).coerceAtLeast(0L)
        if (delayMs == 0L) {
            scheduledAlarmAtMs = targetMs
            mainHandler.post {
                if (!started || scheduledAlarmAtMs != targetMs) return@post
                scheduledAlarmAtMs = null
                launchWithWake { handleDeadline() }
            }
            return
        }
        val listener = deadlineAlarmListener
        val manager = alarmManager
        val windowMs = minOf(delayMs / 4L, 5_000L).coerceAtLeast(1_000L)
        val scheduled = if (Build.VERSION.SDK_INT >= 24 && listener != null && manager != null) {
            runCatching {
                manager.setWindow(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    targetMs,
                    windowMs,
                    "microg:geofence-deadline",
                    listener,
                    mainHandler,
                )
                scheduledAlarmAtMs = targetMs
                true
            }.getOrDefault(false)
        } else {
            false
        }
        if (!scheduled) {
            scheduledAlarmAtMs = targetMs
            deadlineFallbackJob = lifecycleScope.launchWhenStarted {
                delay(delayMs)
                scheduledAlarmAtMs = null
                handleDeadline()
            }
        }
    }

    private fun launchWithWake(block: suspend () -> Unit) {
        if (!started) return
        val leaseId = wakeGate.acquire(SystemClock.elapsedRealtime())
        val timeoutRunnable = Runnable { wakeGate.release(leaseId, SystemClock.elapsedRealtime()) }
        mainHandler.postDelayed(timeoutRunnable, GEOFENCE_DELIVERY_WAKE_TIMEOUT_MS)
        val job = lifecycleScope.launchWhenStarted {
            try {
                block()
            } finally {
                mainHandler.removeCallbacks(timeoutRunnable)
                wakeGate.release(leaseId, SystemClock.elapsedRealtime())
            }
        }
        job.invokeOnCompletion {
            mainHandler.removeCallbacks(timeoutRunnable)
            wakeGate.release(leaseId, SystemClock.elapsedRealtime())
        }
    }

    private suspend fun deliverAll(deliveries: List<GeofenceDelivery<PendingIntent, Location, ParcelableGeofence>>) {
        if (deliveries.isEmpty()) return
        val dispatchLease = wakeGate.acquire(SystemClock.elapsedRealtime())
        val canceledDestinations = mutableListOf<PendingIntent>()
        try {
            deliveryLock.withLock {
                for (delivery in deliveries) {
                    val event = Intent()
                        .putExtra(GeofencingEvent.EXTRA_TRANSITION, delivery.transitionType)
                        .putExtra(GeofencingEvent.EXTRA_TRIGGERING_LOCATION, delivery.triggeringLocation)
                        .putExtra(
                            GeofencingEvent.EXTRA_GEOFENCE_LIST,
                            ArrayList(delivery.fences.map { SafeParcelableSerializer.serializeToBytes(it) }),
                        )
                    // Core shares a single destination across fences and has no Play SDK parcel classes.
                    if (delivery.destination.creatorPackage == CoreGeofences.PACKAGE) {
                        event.putStringArrayListExtra(CoreGeofences.IDS, ArrayList(delivery.fences.mapNotNull { it.requestId }))
                    }
                    val deliveryLease = wakeGate.acquire(SystemClock.elapsedRealtime(), GEOFENCE_DELIVERY_WAKE_TIMEOUT_MS)
                    val released = AtomicBoolean(false)
                    val timeoutRunnable = Runnable {
                        if (released.compareAndSet(false, true)) {
                            wakeGate.release(deliveryLease, SystemClock.elapsedRealtime())
                        }
                    }
                    mainHandler.postDelayed(timeoutRunnable, GEOFENCE_DELIVERY_WAKE_TIMEOUT_MS)
                    val onFinished = PendingIntent.OnFinished { _, _, _, _, _ ->
                        mainHandler.removeCallbacks(timeoutRunnable)
                        if (released.compareAndSet(false, true)) {
                            wakeGate.release(deliveryLease, SystemClock.elapsedRealtime())
                        }
                    }
                    try {
                        delivery.destination.send(context, 0, event, onFinished, mainHandler)
                    } catch (_: PendingIntent.CanceledException) {
                        mainHandler.removeCallbacks(timeoutRunnable)
                        if (released.compareAndSet(false, true)) {
                            wakeGate.release(deliveryLease, SystemClock.elapsedRealtime())
                        }
                        canceledDestinations += delivery.destination
                    } catch (_: Exception) {
                        mainHandler.removeCallbacks(timeoutRunnable)
                        if (released.compareAndSet(false, true)) {
                            wakeGate.release(deliveryLease, SystemClock.elapsedRealtime())
                        }
                    }
                }
            }
        } finally {
            wakeGate.release(dispatchLease, SystemClock.elapsedRealtime())
        }

        if (canceledDestinations.isNotEmpty()) {
            val outcome = lock.withLock {
                val now = SystemClock.elapsedRealtime()
                val env = currentEnvironment()
                var latest: GeofenceStepOutcome<PendingIntent, Location, ParcelableGeofence>? = null
                for (dest in canceledDestinations.distinct()) {
                    val step = engine.onDestinationCanceled(dest, now, env)
                    persistChanges(step)
                    latest = step
                }
                latest?.also { applyRuntimeState(it, throwOnBindError = false) }
            }
            if (outcome != null) {
                dispatchProbes(outcome.probeRequests)
            }
        }
    }

    private suspend fun dispatchProbes(probes: List<GeofenceProbeRequest>) {
        for (probe in probes) {
            val pkg = probe.ownerPackage
            val highAccuracy = probe.reason == GeofenceProbeReason.AMBIGUOUS || probe.reason == GeofenceProbeReason.APPROACH
            lock.withLock {
                val identity = ownerIdentities[pkg]
                val running = probesInFlight[pkg]?.takeIf { it.job.isActive }
                // A GPS fix also serves a balanced probe still waiting for its fix; anything else waits for it.
                val blocked = running != null && !(highAccuracy && !running.highAccuracy && running.acquiring)
                if (identity == null || !started || pkg !in bindings || blocked) {
                    // Not dispatched: it must not cost the fence its cooldown.
                    engine.releaseProbe(probe)
                    return@withLock
                }
                // Both approach and ambiguity probes spend the fence cooldown. Keep
                // listening after the target if the first fix still needs refinement.
                val targetFences = probe.charge?.previous?.keys.orEmpty().mapNotNull { engine.getRecord(pkg, it)?.spec }
                if (highAccuracy && targetFences.isEmpty()) {
                    engine.releaseProbe(probe)
                    return@withLock
                }
                running?.job?.cancel()
                val entry = ProbeJob(highAccuracy)
                entry.job = lifecycleScope.launch(start = CoroutineStart.LAZY) {
                    val fix = try {
                        locations.confirmGeofenceLocation(
                            identity, GEOFENCE_CONFIRMATION_DURATION_MS,
                            highAccuracy = highAccuracy,
                            targetElapsedMs = probe.targetElapsedMs,
                            targetFences = targetFences,
                            // The regular sampler can miss fixes closer than its five-second floor.
                            // The engine deduplicates simultaneous deliveries by elapsed time.
                            onIntermediate = { location -> launchWithWake { evaluateLocations(pkg, listOf(location)) } },
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null // The balanced subscription remains active after a failed confirmation.
                    }
                    // Judge and deliver the fix, which nothing may preempt any more, then free this owner's probe
                    // slot before following up: a balanced probe that comes back ambiguous can start a GPS one.
                    lock.withLock { entry.acquiring = false }
                    // Once evaluated, a charged follow-up must either run or be released, even if
                    // delivery removes this binding and cancels the original probe.
                    withContext(NonCancellable) {
                        val followUps = if (fix != null) evaluateLocations(pkg, listOf(fix), dispatch = false) else emptyList()
                        lock.withLock { if (probesInFlight[pkg] === entry) probesInFlight.remove(pkg) }
                        dispatchProbes(followUps)
                    }
                }
                probesInFlight[pkg] = entry
                entry.job.start()
            }
        }
    }

    private fun ParcelableGeofence.toSpec(): GeofenceSpec = GeofenceSpec(
        requestId = requestId.orEmpty(),
        latitude = latitude,
        longitude = longitude,
        radius = radius,
        expirationTime = expirationTime,
        transitionTypes = transitionTypes,
        notificationResponsiveness = notificationResponsiveness,
        loiteringDelay = loiteringDelay,
        regionType = regionType,
    )

    companion object {
        const val CACHE_TYPE = 0x43594746
    }
}
