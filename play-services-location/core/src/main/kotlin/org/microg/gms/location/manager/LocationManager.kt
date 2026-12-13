// Modified by Cyclon in 2026: Geofence registration, lifecycle, cache routing, and GPS power management.
/*
 * SPDX-FileCopyrightText: 2023 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.location.manager

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlarmManager
import android.app.PendingIntent
import android.app.PendingIntent.FLAG_UPDATE_CURRENT
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.location.Location
import android.location.LocationManager.*
import android.os.*
import android.os.Build.VERSION.SDK_INT
import android.util.Log
import androidx.core.app.PendingIntentCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.core.location.LocationListenerCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.location.LocationRequestCompat.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.location.*
import com.google.android.gms.location.Granularity.GRANULARITY_COARSE
import com.google.android.gms.location.Granularity.GRANULARITY_FINE
import com.google.android.gms.location.Priority.PRIORITY_HIGH_ACCURACY
import com.google.android.gms.location.Priority.PRIORITY_PASSIVE
import com.google.android.gms.location.internal.ClientIdentity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.microg.gms.location.*
import org.microg.gms.location.core.BuildConfig
import org.microg.gms.utils.IntentCacheManager
import java.io.PrintWriter
import kotlin.math.max
import kotlin.math.min
import android.location.LocationManager as SystemLocationManager
import android.location.LocationRequest as SystemLocationRequest

class LocationManager(private val context: Context, override val lifecycle: Lifecycle) : LifecycleOwner {
    private var coarsePendingIntent: PendingIntent? = null
    private val postProcessor by lazy { LocationPostProcessor() }
    private val lastLocationCapsule by lazy { LastLocationCapsule(context) }
    val database by lazy { LocationAppsDatabase(context) }
    private val requestManager by lazy { LocationRequestManager(context, lifecycle, postProcessor, database) { updateLocationRequests() } }
    private val gpsLocationListener by lazy { LocationListenerCompat { updateGpsLocation(it) } }
    private var passiveIntervalMs = Long.MAX_VALUE
    private val passiveGpsListener = LocationListenerCompat { location ->
        // Reuse GPS fixes paid for by another app without counting them as our own GPS acquisitions.
        if (location.provider == GPS_PROVIDER && passiveIntervalMs != Long.MAX_VALUE) {
            lastLocationCapsule.updateFineLocation(location)
            sendNewLocation()
        }
    }
    private val networkLocationListener by lazy { LocationListenerCompat { updateNetworkLocation(it) } }
    private val settings by lazy { LocationSettings(context) }
    private val powerManager by lazy { context.getSystemService<PowerManager>() }
    private val sensorManager by lazy { context.getSystemService<SensorManager>() }
    private val alarmManager by lazy { context.getSystemService<AlarmManager>() }
    private val mainHandler by lazy { Handler(context.mainLooper) }
    private val powerPolicy = LocationPowerPolicy()
    private val policyLock = Any()
    private var boundToSystemNetworkLocation: Boolean = false
    private val activePermissionRequestLock = Mutex()
    private var activePermissionRequest: Deferred<Boolean>? = null
    private var lastGpsLocation: Location? = null
    private var lastNetworkLocation: Location? = null

    private var currentGpsInterval: Long = -1
    private var currentGpsWorkSource: WorkSource? = null
    private var currentGpsDurationDeadlineMs: Long? = null
    private var currentNetworkInterval: Long = -1
    private var currentNetworkGeofencesOnly = false
    private var currentNetworkLowPower: Boolean? = null
    private var currentNetworkWorkSource: WorkSource? = null
    private var gpsPolicyJob: Job? = null
    private var scheduledPolicyAlarmAtMs: Long? = null
    private var powerReceiverRegistered: Boolean = false
    private var significantMotionArmed: Boolean = false
    private var significantMotionArmFailed: Boolean = false

    private val gpsPolicyAlarmListener = if (SDK_INT >= 24) {
        AlarmManager.OnAlarmListener {
            synchronized(policyLock) {
                scheduledPolicyAlarmAtMs = null
            }
            updateLocationRequests()
        }
    } else {
        null
    }

    private val powerStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val now = SystemClock.elapsedRealtime()
            synchronized(policyLock) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_ON -> powerPolicy.onScreenChanged(true, now)
                    Intent.ACTION_SCREEN_OFF -> powerPolicy.onScreenChanged(false, now)
                    PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                        val idle = if (SDK_INT >= 23) powerManager?.isDeviceIdleMode == true else false
                        powerPolicy.onDeviceIdleChanged(idle, now)
                    }
                    else -> return
                }
            }
            updateLocationRequests()
        }
    }

    private val significantMotionListener = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
            synchronized(policyLock) {
                significantMotionArmed = false
                powerPolicy.onSignificantMotion(SystemClock.elapsedRealtime())
            }
            updateLocationRequests()
        }
    }

    val deviceOrientationManager = DeviceOrientationManager(context, lifecycle) { updateLocationRequests() }
    internal val geofenceManager = GeofenceManager(context, this, lifecycle)

    var started: Boolean = false
        private set

    suspend fun getLastLocation(clientIdentity: ClientIdentity, request: LastLocationRequest): Location? {
        if (request.maxUpdateAgeMillis < 0) throw IllegalArgumentException()
        GranularityUtil.checkValidGranularity(request.granularity)
        if (request.isBypass) {
            val permission = if (SDK_INT >= 33) "android.permission.LOCATION_BYPASS" else Manifest.permission.WRITE_SECURE_SETTINGS
            if (context.checkPermission(permission, clientIdentity.pid, clientIdentity.uid) != PackageManager.PERMISSION_GRANTED) {
                throw SecurityException("Caller must hold $permission for location bypass")
            }
        }
        if (request.impersonation != null) {
            Log.w(TAG, "${clientIdentity.packageName} wants to impersonate ${request.impersonation!!.packageName}. Ignoring.")
        }
        val permissionGranularity = context.granularityFromPermission(clientIdentity)
        var effectiveGranularity = getEffectiveGranularity(request.granularity, permissionGranularity)
        if (effectiveGranularity == GRANULARITY_FINE && database.getForceCoarse(clientIdentity.packageName) && !clientIdentity.isSelfUser()) effectiveGranularity = GRANULARITY_COARSE
        val returnedLocation = if (effectiveGranularity > permissionGranularity) {
            // No last location available at requested granularity due to lack of permission
            null
        } else {
            ensurePermissions()
            val preLocation = lastLocationCapsule.getLocation(effectiveGranularity, request.maxUpdateAgeMillis)
            val processedLocation = postProcessor.process(preLocation, effectiveGranularity, clientIdentity.isGoogle(context))
            if (!context.noteAppOpForEffectiveGranularity(clientIdentity, effectiveGranularity)) {
                // App Op denied
                null
            } else if (processedLocation != null && clientIdentity.isSelfProcess()) {
                // When the request is coming from us, we want to make sure to return a new object to not accidentally modify the internal state
                Location(processedLocation)
            } else {
                processedLocation
            }
        }
        if (!clientIdentity.isSelfUser()) database.noteAppLocation(clientIdentity.packageName, returnedLocation)
        return returnedLocation?.let { Location(it).apply { provider = "fused" } }
    }

    fun getLocationAvailability(clientIdentity: ClientIdentity, request: LocationAvailabilityRequest): LocationAvailability {
        if (request.bypass) {
            val permission = if (SDK_INT >= 33) "android.permission.LOCATION_BYPASS" else Manifest.permission.WRITE_SECURE_SETTINGS
            if (context.checkPermission(permission, clientIdentity.pid, clientIdentity.uid) != PackageManager.PERMISSION_GRANTED) {
                throw SecurityException("Caller must hold $permission for location bypass")
            }
        }
        if (request.impersonation != null) {
            Log.w(TAG, "${clientIdentity.packageName} wants to impersonate ${request.impersonation!!.packageName}. Ignoring.")
        }
        return lastLocationCapsule.locationAvailability
    }

    suspend fun addBinderRequest(
        clientIdentity: ClientIdentity,
        binder: IBinder,
        callback: ILocationCallback,
        request: LocationRequest,
        isCurrentLocation: Boolean = false,
        isInternalSampler: Boolean = false,
    ) {
        updateBinderRequest(clientIdentity, null, binder, callback, request, isCurrentLocation, isInternalSampler)
    }

    suspend fun updateBinderRequest(
        clientIdentity: ClientIdentity,
        oldBinder: IBinder?,
        binder: IBinder,
        callback: ILocationCallback,
        request: LocationRequest,
        isCurrentLocation: Boolean = false,
        isInternalSampler: Boolean = false,
    ) {
        Log.d(TAG, "updateBinderRequest $clientIdentity $request")
        request.verify(context, clientIdentity)
        val new = requestManager.update(oldBinder, binder, clientIdentity, callback, request, lastLocationCapsule, isCurrentLocation, isInternalSampler)
        if (new) {
            val permissionsChanged = ensurePermissions()
            if (permissionsChanged) {
                updateLocationRequests()
            }
        }
    }

    suspend fun removeBinderRequest(binder: IBinder) {
        requestManager.remove(binder)
    }

    suspend fun addIntentRequest(clientIdentity: ClientIdentity, pendingIntent: PendingIntent, request: LocationRequest) {
        request.verify(context, clientIdentity)
        ensurePermissions()
        requestManager.add(pendingIntent, clientIdentity, request, lastLocationCapsule)
    }

    suspend fun removeIntentRequest(pendingIntent: PendingIntent) {
        requestManager.remove(pendingIntent)
    }

    fun start() {
        synchronized(this) {
            if (started) return
            started = true
        }
        val intent = Intent(context, LocationManagerService::class.java)
        intent.action = LocationManagerService.ACTION_REPORT_LOCATION
        coarsePendingIntent = PendingIntentCompat.getService(context, 0, intent, FLAG_UPDATE_CURRENT, true)
        registerPowerStateReceiver()
        lastLocationCapsule.start()
        requestManager.start()
        geofenceManager.start()
    }

    fun stop() {
        synchronized(this) {
            if (!started) return
            started = false
        }
        synchronized(policyLock) {
            cancelGpsPolicyEvaluation()
            syncSignificantMotion(false)
            powerPolicy.reset()
            passiveIntervalMs = Long.MAX_VALUE
            currentGpsInterval = -1
            currentGpsWorkSource = null
            currentGpsDurationDeadlineMs = null
            currentNetworkInterval = -1
            currentNetworkLowPower = null
            currentNetworkWorkSource = null
            significantMotionArmFailed = false
        }
        unregisterPowerStateReceiver()
        requestManager.stop()
        geofenceManager.stop()
        lastLocationCapsule.stop()
        deviceOrientationManager.stop()

        if (context.hasNetworkLocationServiceBuiltIn()) {
            val intent = Intent(ACTION_NETWORK_LOCATION_SERVICE)
            intent.`package` = context.packageName
            intent.putExtra(EXTRA_PENDING_INTENT, coarsePendingIntent)
            intent.putExtra(EXTRA_ENABLE, false)
            runCatching { context.startService(intent) }
        }

        val locationManager = context.getSystemService<SystemLocationManager>() ?: return
        try {
            LocationManagerCompat.removeUpdates(locationManager, passiveGpsListener)
            if (boundToSystemNetworkLocation) {
                if (SDK_INT >= 31) locationManager.removeUpdates(networkLocationListener)
                else LocationManagerCompat.removeUpdates(locationManager, networkLocationListener)
                boundToSystemNetworkLocation = false
            }
            if (SDK_INT >= 31) locationManager.removeUpdates(gpsLocationListener)
            else LocationManagerCompat.removeUpdates(locationManager, gpsLocationListener)
        } catch (e: SecurityException) {
            // Ignore
        }
    }

    private fun registerPowerStateReceiver() {
        if (powerReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            if (SDK_INT >= 23) addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
        }
        runCatching {
            ContextCompat.registerReceiver(context, powerStateReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            powerReceiverRegistered = true
        }
    }

    private fun unregisterPowerStateReceiver() {
        if (!powerReceiverRegistered) return
        powerReceiverRegistered = false
        runCatching { context.unregisterReceiver(powerStateReceiver) }
    }

    private fun hasSignificantMotionSensor(): Boolean {
        if (significantMotionArmFailed) return false
        val manager = sensorManager ?: return false
        return runCatching { manager.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION) != null }.getOrDefault(false)
    }

    private fun syncSignificantMotion(arm: Boolean): Boolean {
        val manager = sensorManager
        val sensor = manager?.let { runCatching { it.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION) }.getOrNull() }
        if (sensor == null) {
            significantMotionArmed = false
            return !arm
        }
        if (arm && !significantMotionArmed) {
            significantMotionArmed = runCatching { manager.requestTriggerSensor(significantMotionListener, sensor) }.getOrDefault(false)
            if (!significantMotionArmed) {
                significantMotionArmFailed = true
                return false
            }
            significantMotionArmFailed = false
        } else if (!arm) {
            if (significantMotionArmed) {
                runCatching { manager.cancelTriggerSensor(significantMotionListener, sensor) }
                significantMotionArmed = false
            }
            significantMotionArmFailed = false
        }
        return true
    }

    private fun rawGpsDemandInterval(): Long = when {
        deviceOrientationManager.isActive -> min(requestManager.intervalMillis, DEVICE_ORIENTATION_INTERVAL)
        requestManager.priority == PRIORITY_HIGH_ACCURACY && requestManager.granularity == GRANULARITY_FINE -> requestManager.intervalMillis
        else -> Long.MAX_VALUE
    }

    private fun cancelGpsPolicyEvaluation() {
        gpsPolicyJob?.cancel()
        gpsPolicyJob = null
        scheduledPolicyAlarmAtMs = null
        val listener = gpsPolicyAlarmListener
        if (SDK_INT >= 24 && listener != null) {
            runCatching { alarmManager?.cancel(listener) }
        }
    }

    private fun scheduleGpsPolicyEvaluation(nowMs: Long, delayMs: Long?) {
        if (delayMs == null) {
            cancelGpsPolicyEvaluation()
            return
        }
        val targetMs = nowMs + delayMs
        val existingAlarmAt = scheduledPolicyAlarmAtMs
        if (existingAlarmAt != null && existingAlarmAt > nowMs &&
            targetMs >= existingAlarmAt - 1_000L && targetMs <= existingAlarmAt + 5_000L
        ) {
            // Avoid cancelling and re-setting the wakeup alarm on every 1 Hz GPS fix.
            return
        }
        cancelGpsPolicyEvaluation()
        val listener = gpsPolicyAlarmListener
        val manager = alarmManager
        val windowMs = min(delayMs / 2L, 10_000L).coerceAtLeast(1_000L)
        val scheduledAlarm = if (SDK_INT >= 24 && listener != null && manager != null) {
            runCatching {
                manager.setWindow(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    targetMs,
                    windowMs,
                    "microg:location-power",
                    listener,
                    mainHandler,
                )
                scheduledPolicyAlarmAtMs = targetMs
                true
            }.getOrDefault(false)
        } else {
            false
        }
        if (!scheduledAlarm) {
            gpsPolicyJob = lifecycleScope.launchWhenStarted {
                delay(delayMs)
                updateLocationRequests()
            }
        }
    }

    private fun Location.toFixSample() = LocationPowerPolicy.FixSample(
        elapsedMs = elapsedMillis,
        accuracyM = if (hasAccuracy()) accuracy else Float.POSITIVE_INFINITY,
        lat = latitude,
        lon = longitude,
    )

    private fun updateLocationRequests() {
        val now = SystemClock.elapsedRealtime()
        val requestedGpsInterval = rawGpsDemandInterval()
        val requestedNetworkInterval = when {
            requestManager.priority < PRIORITY_PASSIVE && requestManager.granularity == GRANULARITY_COARSE -> max(requestManager.intervalMillis, MAX_COARSE_UPDATE_INTERVAL)
            requestManager.priority < PRIORITY_PASSIVE && requestManager.granularity == GRANULARITY_FINE ->
                // Only a temporary approach sampler can lower the network floor. A concurrent
                // high-frequency GPS request must not set the scan cadence.
                min(max(requestManager.intervalMillis, MAX_FINE_UPDATE_INTERVAL), requestManager.geofenceIntervalMillis)
            deviceOrientationManager.isActive -> DEVICE_ORIENTATION_INTERVAL
            else -> Long.MAX_VALUE
        }
        val screenOn = runCatching { powerManager?.screenInteractive() }.getOrNull() ?: true
        val deviceIdle = if (SDK_INT >= 23) runCatching { powerManager?.isDeviceIdleMode }.getOrNull() == true else false
        var lastKnownGpsToProcess: Location? = null
        var lastKnownNetworkToProcess: Location? = null
        synchronized(policyLock) {
            fun evaluatePlan() = powerPolicy.evaluate(
                nowMs = now,
                demand = LocationPowerPolicy.Demand(
                    gpsRequestedIntervalMs = requestedGpsInterval,
                    networkRequestedIntervalMs = requestedNetworkInterval,
                    hasFastBinderRequest = requestManager.hasFastBinderRequest,
                    hasNonOneShotFastRequest = requestManager.hasNonOneShotFastRequest,
                    hasOneShotRequest = requestManager.hasOneShotRequest,
                    oneShotDeadlineElapsedMs = requestManager.oneShotDeadlineElapsedMs,
                    oneShotMaxUpdateAgeMs = requestManager.oneShotMaxUpdateAgeMillis,
                    deviceOrientationActive = deviceOrientationManager.isActive,
                    screenOn = screenOn,
                    deviceIdle = deviceIdle,
                    significantMotionAvailable = hasSignificantMotionSensor(),
                )
            )
            var plan = evaluatePlan()
            if (plan.armSignificantMotion && !syncSignificantMotion(true)) {
                // Sensor arm failed: re-evaluate with significantMotionAvailable=false so a
                // bounded recovery alarm is scheduled instead of stranding in STATIONARY_PAUSED.
                plan = evaluatePlan()
            } else if (!plan.armSignificantMotion) {
                syncSignificantMotion(false)
            }
            scheduleGpsPolicyEvaluation(now, plan.nextEvaluationDelayMs)

            val gpsInterval = plan.gpsIntervalMs
            val gpsDurationLimit = plan.gpsDurationLimitMs
            val networkInterval = plan.networkIntervalMs
            val lowPower = requestManager.granularity <= GRANULARITY_COARSE || requestManager.priority >= Priority.PRIORITY_LOW_POWER || (requestManager.priority >= Priority.PRIORITY_BALANCED_POWER_ACCURACY && requestManager.intervalMillis >= BALANCE_LOW_POWER_INTERVAL) || (!screenOn && powerPolicy.stationary)
            val desiredNetworkWorkSource = if (networkInterval == Long.MAX_VALUE) null else WorkSource(requestManager.networkWorkSource)

            val locationManager = context.getSystemService<SystemLocationManager>()
            if (locationManager != null) {
                val passive = if (gpsInterval == Long.MAX_VALUE) requestManager.geofencePassiveIntervalMillis else Long.MAX_VALUE
                if (passive != passiveIntervalMs) {
                    runCatching {
                        locationManager.requestSystemProviderUpdates(
                            PASSIVE_PROVIDER, passive,
                            QUALITY_LOW_POWER, passiveGpsListener,
                        )
                        passiveIntervalMs = passive
                    }.onFailure { Log.w(TAG, "Could not update passive GPS subscription", it) }
                }
                val desiredGpsWorkSource = if (gpsInterval == Long.MAX_VALUE) null else WorkSource(requestManager.gpsWorkSource)
                val desiredDeadlineMs = if (gpsInterval == Long.MAX_VALUE || gpsDurationLimit == null) null else now + gpsDurationLimit
                val deadlineChanged = when {
                    desiredDeadlineMs == null && currentGpsDurationDeadlineMs == null -> false
                    desiredDeadlineMs == null || currentGpsDurationDeadlineMs == null -> true
                    currentGpsDurationDeadlineMs!! <= now -> true
                    // Tighten promptly if policy switched to a shorter bounded window.
                    desiredDeadlineMs < currentGpsDurationDeadlineMs!! - 2_000L -> true
                    // Extend a rolling continuous watchdog when the registered deadline is
                    // approaching (<15s + interval left) rather than churning on every 1 Hz fix.
                    desiredDeadlineMs > currentGpsDurationDeadlineMs!! + 5_000L &&
                        currentGpsDurationDeadlineMs!! - now <= 15_000L + gpsInterval -> true
                    else -> false
                }
                val gpsChanged = gpsInterval != currentGpsInterval ||
                    desiredGpsWorkSource != currentGpsWorkSource ||
                    deadlineChanged
                if (gpsChanged) {
                    val stoppingGps = gpsInterval == Long.MAX_VALUE && currentGpsInterval != Long.MAX_VALUE
                    try {
                        locationManager.requestSystemProviderUpdates(
                            GPS_PROVIDER,
                            gpsInterval,
                            QUALITY_HIGH_ACCURACY,
                            gpsLocationListener,
                            desiredGpsWorkSource,
                            gpsDurationLimit,
                        )
                        currentGpsInterval = gpsInterval
                        currentGpsWorkSource = desiredGpsWorkSource
                        currentGpsDurationDeadlineMs = desiredDeadlineMs
                    } catch (e: Exception) {
                        // Ignore
                    }
                    if (stoppingGps) {
                        // Fetch last location from GPS, just to make sure we already considered it
                        try {
                            val newGpsLocation = locationManager.getLastKnownLocation(GPS_PROVIDER)
                            if (newGpsLocation != null && newGpsLocation.elapsedMillis > (lastGpsLocation?.elapsedMillis ?: 0)) {
                                lastKnownGpsToProcess = newGpsLocation
                            }
                        } catch (e: SecurityException) {
                            // Ignore
                        }
                    }
                }
            }

            val networkChanged = currentNetworkInterval != networkInterval ||
                currentNetworkLowPower != lowPower || currentNetworkGeofencesOnly != requestManager.geofencesOnly ||
                desiredNetworkWorkSource != currentNetworkWorkSource
            if (context.hasNetworkLocationServiceBuiltIn() && networkChanged) {
                val intent = Intent(ACTION_NETWORK_LOCATION_SERVICE)
                intent.`package` = context.packageName
                intent.putExtra(EXTRA_PENDING_INTENT, coarsePendingIntent)
                intent.putExtra(EXTRA_ENABLE, networkInterval != Long.MAX_VALUE)
                intent.putExtra(EXTRA_INTERVAL_MILLIS, networkInterval)
                intent.putExtra(EXTRA_LOW_POWER, lowPower)
                intent.putExtra(EXTRA_GEOFENCES_ONLY, requestManager.geofencesOnly)
                intent.putExtra(EXTRA_WORK_SOURCE, desiredNetworkWorkSource ?: WorkSource())
                runCatching {
                    context.startService(intent)
                    currentNetworkInterval = networkInterval
                    currentNetworkLowPower = lowPower
                    currentNetworkGeofencesOnly = requestManager.geofencesOnly
                    currentNetworkWorkSource = desiredNetworkWorkSource
                }.onFailure {
                    Log.w(TAG, "Failed to update built-in network location service: ${it.message}")
                }
            } else if (locationManager != null && !context.hasNetworkLocationServiceBuiltIn() &&
                LocationManagerCompat.hasProvider(locationManager, NETWORK_PROVIDER) && networkChanged) {
                boundToSystemNetworkLocation = true
                if (networkInterval == Long.MAX_VALUE) {
                    try {
                        lastKnownNetworkToProcess = locationManager.getLastKnownLocation(NETWORK_PROVIDER)
                    } catch (e: SecurityException) {
                        // Ignore
                    }
                }
                try {
                    val quality = if (lowPower) QUALITY_LOW_POWER else QUALITY_BALANCED_POWER_ACCURACY
                    locationManager.requestSystemProviderUpdates(
                        NETWORK_PROVIDER,
                        networkInterval,
                        quality,
                        networkLocationListener,
                        desiredNetworkWorkSource,
                        null,
                    )
                    currentNetworkInterval = networkInterval
                    currentNetworkLowPower = lowPower
                    currentNetworkGeofencesOnly = requestManager.geofencesOnly
                    currentNetworkWorkSource = desiredNetworkWorkSource
                } catch (e: Exception) {
                    // Ignore
                }
            }
        }
        lastKnownGpsToProcess?.let { updateGpsLocation(it) }
        lastKnownNetworkToProcess?.let { updateNetworkLocation(it) }
    }

    @SuppressLint("MissingPermission")
    private fun SystemLocationManager.requestSystemProviderUpdates(
        provider: String,
        interval: Long,
        @Quality quality: Int,
        listener: LocationListenerCompat,
        workSource: WorkSource? = null,
        durationLimitMs: Long? = null,
    ) {
        try {
            if (interval != Long.MAX_VALUE) {
                Log.d(TAG, "Request updates for $provider at interval ${interval}ms (duration=${durationLimitMs ?: "unlimited"} workSource=$workSource)")
                if (SDK_INT >= 31) {
                    val applied = runCatching {
                        val builder = SystemLocationRequest.Builder(interval).setQuality(quality)
                        if (durationLimitMs != null && durationLimitMs > 0L) {
                            builder.setDurationMillis(durationLimitMs)
                        }
                        if (workSource != null) {
                            val isEmpty = runCatching {
                                WorkSource::class.java.getMethod("isEmpty").invoke(workSource) as? Boolean
                            }.getOrDefault(false) == true
                            if (!isEmpty) {
                                runCatching {
                                    SystemLocationRequest.Builder::class.java
                                        .getMethod("setWorkSource", WorkSource::class.java)
                                        .invoke(builder, workSource)
                                }
                            }
                        }
                        this.requestLocationUpdates(provider, builder.build(), context.mainExecutor, listener)
                        true
                    }.getOrDefault(false)
                    if (applied) return
                }
                val compatBuilder = Builder(interval).setQuality(quality)
                if (durationLimitMs != null && durationLimitMs > 0L) {
                    compatBuilder.setDurationMillis(durationLimitMs)
                }
                LocationManagerCompat.requestLocationUpdates(this, provider, compatBuilder.build(), listener, context.mainLooper)
            } else {
                Log.d(TAG, "Remove updates for $provider")
                if (SDK_INT >= 31) {
                    this.removeUpdates(listener)
                } else {
                    LocationManagerCompat.removeUpdates(this, listener)
                }
            }
        } catch (e: SecurityException) {
            throw RuntimeException(e)
        } catch (e: Exception) {
            throw RuntimeException(e)
        }
    }

    fun updateNetworkLocation(location: Location) {
        lastNetworkLocation = location
        val moved = synchronized(policyLock) {
            powerPolicy.onNetworkFix(location.toFixSample(), SystemClock.elapsedRealtime())
        }
        val lastLocation = lastLocationCapsule.getLocation(GRANULARITY_FINE)

        // Ignore outdated location
        if (lastLocation != null && location.elapsedMillis + UPDATE_CLIFF_MS < lastLocation.elapsedMillis) {
            if (moved) updateLocationRequests()
            return
        }

        if (lastLocation == null ||
            lastLocation.accuracy > location.accuracy ||
            lastLocation.elapsedMillis + min(requestManager.intervalMillis * 2, UPDATE_CLIFF_MS) < location.elapsedMillis ||
            lastLocation.accuracy + ((location.elapsedMillis - lastLocation.elapsedMillis) / 1000.0) > location.accuracy
        ) {
            lastLocationCapsule.updateCoarseLocation(location)
            sendNewLocation()
        }
        if (moved) updateLocationRequests()
    }

    fun injectLocation(location: Location) {
        val copy = Location(location)
        if (copy.provider.isNullOrEmpty()) {
            copy.provider = GPS_PROVIDER
        }
        if (copy.time <= 0L) {
            copy.time = System.currentTimeMillis()
        }
        if (copy.elapsedRealtimeNanos <= 0L) {
            copy.elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        }
        lastLocationCapsule.updateFineLocation(copy)
        sendNewLocation()
    }

    private fun updateGpsLocation(location: Location) {
        if (location.provider != GPS_PROVIDER) return
        val now = SystemClock.elapsedRealtime()
        val screenOn = runCatching { powerManager?.screenInteractive() }.getOrNull() ?: true
        lastGpsLocation = location
        synchronized(policyLock) {
            powerPolicy.onGpsFix(location.toFixSample(), now, rawGpsDemandInterval(), screenOn)
        }
        lastLocationCapsule.updateFineLocation(location)
        sendNewLocation()
        updateLocationRequests()
    }

    private fun sendNewLocation() {
        lifecycleScope.launchWhenStarted {
            requestManager.processNewLocation(lastLocationCapsule)
        }
        lastLocationCapsule.getLocation(GRANULARITY_FINE)?.let { deviceOrientationManager.onLocationChanged(it) }
    }

    /**
     * @return `true` if permissions changed
     */
    private suspend fun ensurePermissions(): Boolean {
        if (SDK_INT < 23)
            return false

        val permissions = mutableListOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
        if (SDK_INT >= 29) permissions.add(Manifest.permission.ACCESS_BACKGROUND_LOCATION)

        if (permissions.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED })
            return false

        if (BuildConfig.FORCE_SHOW_BACKGROUND_PERMISSION.isNotEmpty()) permissions.add(BuildConfig.FORCE_SHOW_BACKGROUND_PERMISSION)

        return requestPermission(permissions)
    }

    private suspend fun requestPermission(permissions: List<String>): Boolean {
        val (completable, deferred) = activePermissionRequestLock.withLock {
            if (activePermissionRequest == null) {
                val completable = CompletableDeferred<Boolean>()
                activePermissionRequest = completable
                completable to activePermissionRequest!!
            } else {
                null to activePermissionRequest!!
            }
        }
        if (completable != null) {
            val intent = Intent(context, AskPermissionActivity::class.java)
            intent.putExtra(EXTRA_MESSENGER, Messenger(object : Handler(Looper.getMainLooper()) {
                override fun handleMessage(msg: Message) {
                    if (msg.what == Activity.RESULT_OK) {
                        lastLocationCapsule.fetchFromSystem()
                        updateLocationRequests()
                        val grantResults = msg.data?.getIntArray(EXTRA_GRANT_RESULTS) ?: IntArray(0)
                        completable.complete(grantResults.size == permissions.size && grantResults.all { it == PackageManager.PERMISSION_GRANTED })
                    } else {
                        completable.complete(false)
                    }
                }
            }))
            intent.putExtra(EXTRA_PERMISSIONS, permissions.toTypedArray())
            intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
            context.startActivity(intent)
            Log.d(TAG, "Started AskPermissionActivity")
        }
        return deferred.await()
    }

    fun dump(writer: PrintWriter) {
        val now = SystemClock.elapsedRealtime()
        val screenOn = runCatching { powerManager?.screenInteractive() }.getOrNull()
        val doze = if (SDK_INT >= 23) runCatching { powerManager?.isDeviceIdleMode }.getOrNull() else false
        val policyText = synchronized(policyLock) { "${powerPolicy.summary(now)} sigMotionArmed=$significantMotionArmed" }
        writer.println("Location availability: ${lastLocationCapsule.locationAvailability}")
        writer.println("Last coarse location: ${postProcessor.process(lastLocationCapsule.getLocation(GRANULARITY_COARSE), GRANULARITY_COARSE, true)}")
        writer.println("Last fine location: ${postProcessor.process(lastLocationCapsule.getLocation(GRANULARITY_FINE), GRANULARITY_FINE, true)}")
        writer.println("Interval: gps=${if (currentGpsInterval==Long.MAX_VALUE) "off" else currentGpsInterval.formatDuration()} network=${if (currentNetworkInterval==Long.MAX_VALUE) "off" else currentNetworkInterval.formatDuration()}")
        writer.println("Power policy: $policyText screenOn=$screenOn doze=$doze")
        writer.println("Network location: built-in=${context.hasNetworkLocationServiceBuiltIn()} system=$boundToSystemNetworkLocation")
        requestManager.dump(writer)
        deviceOrientationManager.dump(writer)
    }

    fun handleCacheIntent(intent: Intent) {
        when (IntentCacheManager.getType(intent)) {
            GeofenceManager.CACHE_TYPE -> geofenceManager.handleCacheIntent(intent)
            LocationRequestManager.CACHE_TYPE -> {
                requestManager.handleCacheIntent(intent)
            }

            else -> {
                Log.w(TAG, "Unknown cache intent: $intent")
            }
        }
    }

    companion object {
        const val MAX_COARSE_UPDATE_INTERVAL = 20_000L
        const val MAX_FINE_UPDATE_INTERVAL = 10_000L
        const val EXTENSION_CLIFF_MS = 10_000L
        const val UPDATE_CLIFF_MS = 30_000L
        const val DEVICE_ORIENTATION_INTERVAL = 10_000L
        const val BALANCE_LOW_POWER_INTERVAL = 30_000L
    }
}


@Suppress("DEPRECATION")
internal fun PowerManager.screenInteractive(): Boolean = if (SDK_INT >= 20) isInteractive else isScreenOn
