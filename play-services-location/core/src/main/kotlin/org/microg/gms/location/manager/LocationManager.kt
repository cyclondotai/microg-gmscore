// Modified by Cyclon in 2026: Geofence registration, lifecycle, cache routing, and GPS power management.
/*
 * SPDX-FileCopyrightText: 2023 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.location.manager

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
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
    private val networkLocationListener by lazy { LocationListenerCompat { updateNetworkLocation(it) } }
    private val settings by lazy { LocationSettings(context) }
    private val powerManager by lazy { context.getSystemService<PowerManager>() }
    private val sensorManager by lazy { context.getSystemService<SensorManager>() }
    private val powerPolicy = LocationPowerPolicy()
    private val policyLock = Any()
    private var boundToSystemNetworkLocation: Boolean = false
    private val activePermissionRequestLock = Mutex()
    private var activePermissionRequest: Deferred<Boolean>? = null
    private var lastGpsLocation: Location? = null
    private var lastNetworkLocation: Location? = null

    private var currentGpsInterval: Long = -1
    private var currentGpsWorkSource: WorkSource? = null
    private var currentNetworkInterval: Long = -1
    private var currentNetworkLowPower: Boolean? = null
    private var gpsPolicyJob: Job? = null
    private var powerReceiverRegistered: Boolean = false
    private var significantMotionArmed: Boolean = false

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

    suspend fun addBinderRequest(clientIdentity: ClientIdentity, binder: IBinder, callback: ILocationCallback, request: LocationRequest) {
        updateBinderRequest(clientIdentity, null, binder, callback, request)
    }

    suspend fun updateBinderRequest(
        clientIdentity: ClientIdentity,
        oldBinder: IBinder?,
        binder: IBinder,
        callback: ILocationCallback,
        request: LocationRequest
    ) {
        Log.d(TAG, "updateBinderRequest $clientIdentity $request")
        request.verify(context, clientIdentity)
        val new = requestManager.update(oldBinder, binder, clientIdentity, callback, request, lastLocationCapsule)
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
            gpsPolicyJob?.cancel()
            gpsPolicyJob = null
            syncSignificantMotion(false)
            powerPolicy.reset()
            currentGpsInterval = -1
            currentGpsWorkSource = null
            currentNetworkInterval = -1
            currentNetworkLowPower = null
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
            context.startService(intent)
        }

        val locationManager = context.getSystemService<SystemLocationManager>() ?: return
        try {
            if (boundToSystemNetworkLocation) {
                LocationManagerCompat.removeUpdates(locationManager, networkLocationListener)
                boundToSystemNetworkLocation = false
            }
            LocationManagerCompat.removeUpdates(locationManager, gpsLocationListener)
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

    private fun syncSignificantMotion(arm: Boolean) {
        val manager = sensorManager ?: return
        val sensor = runCatching { manager.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION) }.getOrNull() ?: return
        if (arm && !significantMotionArmed) {
            significantMotionArmed = runCatching { manager.requestTriggerSensor(significantMotionListener, sensor) }.getOrDefault(false)
        } else if (!arm && significantMotionArmed) {
            runCatching { manager.cancelTriggerSensor(significantMotionListener, sensor) }
            significantMotionArmed = false
        }
    }

    private fun rawGpsDemandInterval(): Long = when {
        deviceOrientationManager.isActive -> min(requestManager.intervalMillis, DEVICE_ORIENTATION_INTERVAL)
        requestManager.priority == PRIORITY_HIGH_ACCURACY && requestManager.granularity == GRANULARITY_FINE -> requestManager.intervalMillis
        else -> Long.MAX_VALUE
    }

    private fun scheduleGpsPolicyEvaluation(delayMs: Long?) {
        gpsPolicyJob?.cancel()
        gpsPolicyJob = if (delayMs != null) {
            lifecycleScope.launchWhenStarted {
                delay(delayMs)
                updateLocationRequests()
            }
        } else {
            null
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
            requestedGpsInterval != Long.MAX_VALUE &&
                    (lastGpsLocation?.accuracy ?: Float.POSITIVE_INFINITY) <= NETWORK_OFF_GPS_ACCURACY &&
                    (lastGpsLocation?.elapsedMillis ?: 0) > now - NETWORK_OFF_GPS_AGE -> Long.MAX_VALUE
            requestManager.priority < PRIORITY_PASSIVE && requestManager.granularity == GRANULARITY_COARSE -> max(requestManager.intervalMillis, MAX_COARSE_UPDATE_INTERVAL)
            requestManager.priority < PRIORITY_PASSIVE && requestManager.granularity == GRANULARITY_FINE -> max(requestManager.intervalMillis, MAX_FINE_UPDATE_INTERVAL)
            deviceOrientationManager.isActive -> DEVICE_ORIENTATION_INTERVAL
            else -> Long.MAX_VALUE
        }
        val screenOn = runCatching { powerManager?.isInteractive }.getOrNull() ?: true
        val deviceIdle = if (SDK_INT >= 23) runCatching { powerManager?.isDeviceIdleMode }.getOrNull() == true else false
        var lastKnownGpsToProcess: Location? = null
        synchronized(policyLock) {
            val plan = powerPolicy.evaluate(
                nowMs = now,
                demand = LocationPowerPolicy.Demand(
                    gpsRequestedIntervalMs = requestedGpsInterval,
                    networkRequestedIntervalMs = requestedNetworkInterval,
                    hasFastBinderRequest = requestManager.hasFastBinderRequest,
                    deviceOrientationActive = deviceOrientationManager.isActive,
                    screenOn = screenOn,
                    deviceIdle = deviceIdle,
                )
            )
            scheduleGpsPolicyEvaluation(plan.nextEvaluationDelayMs)
            syncSignificantMotion(plan.armSignificantMotion)

            val gpsInterval = plan.gpsIntervalMs
            val networkInterval = plan.networkIntervalMs
            val lowPower = requestManager.granularity <= GRANULARITY_COARSE || requestManager.priority >= Priority.PRIORITY_LOW_POWER || (requestManager.priority >= Priority.PRIORITY_BALANCED_POWER_ACCURACY && requestManager.intervalMillis >= BALANCE_LOW_POWER_INTERVAL) || (!screenOn && powerPolicy.stationary)

            if (context.hasNetworkLocationServiceBuiltIn() && (currentNetworkInterval != networkInterval || currentNetworkLowPower != lowPower)) {
                val intent = Intent(ACTION_NETWORK_LOCATION_SERVICE)
                intent.`package` = context.packageName
                intent.putExtra(EXTRA_PENDING_INTENT, coarsePendingIntent)
                intent.putExtra(EXTRA_ENABLE, networkInterval != Long.MAX_VALUE)
                intent.putExtra(EXTRA_INTERVAL_MILLIS, networkInterval)
                intent.putExtra(EXTRA_LOW_POWER, lowPower)
                intent.putExtra(EXTRA_WORK_SOURCE, requestManager.workSource)
                context.startService(intent)
                currentNetworkInterval = networkInterval
                currentNetworkLowPower = lowPower
            }

            val locationManager = context.getSystemService<SystemLocationManager>() ?: return
            val desiredWorkSource = if (gpsInterval == Long.MAX_VALUE) null else WorkSource(requestManager.workSource)
            if (gpsInterval != currentGpsInterval || desiredWorkSource != currentGpsWorkSource) {
                val stoppingGps = gpsInterval == Long.MAX_VALUE && currentGpsInterval != Long.MAX_VALUE
                try {
                    locationManager.requestSystemProviderUpdates(GPS_PROVIDER, gpsInterval, QUALITY_HIGH_ACCURACY, gpsLocationListener, desiredWorkSource)
                    currentGpsInterval = gpsInterval
                    currentGpsWorkSource = desiredWorkSource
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
            if (!context.hasNetworkLocationServiceBuiltIn() && LocationManagerCompat.hasProvider(locationManager, NETWORK_PROVIDER) && (currentNetworkInterval != networkInterval || currentNetworkLowPower != lowPower)) {
                boundToSystemNetworkLocation = true
                if (networkInterval == Long.MAX_VALUE) {
                    // Fetch last location from GPS, just to make sure we already considered it
                    try {
                        locationManager.getLastKnownLocation(NETWORK_PROVIDER)?.let { updateNetworkLocation(it) }
                    } catch (e: SecurityException) {
                        // Ignore
                    }
                }
                try {
                    val quality = if (lowPower) QUALITY_LOW_POWER else QUALITY_BALANCED_POWER_ACCURACY
                    locationManager.requestSystemProviderUpdates(NETWORK_PROVIDER, networkInterval, quality, networkLocationListener, requestManager.workSource)
                    currentNetworkInterval = networkInterval
                    currentNetworkLowPower = lowPower
                } catch (e: Exception) {
                    // Ignore
                }
            }
        }
        lastKnownGpsToProcess?.let { updateGpsLocation(it) }
    }

    @SuppressLint("MissingPermission")
    private fun SystemLocationManager.requestSystemProviderUpdates(
        provider: String,
        interval: Long,
        @Quality quality: Int,
        listener: LocationListenerCompat,
        workSource: WorkSource? = null,
    ) {
        try {
            if (interval != Long.MAX_VALUE) {
                Log.d(TAG, "Request updates for $provider at interval ${interval}ms (workSource=$workSource)")
                if (SDK_INT >= 31 && workSource != null) {
                    val applied = runCatching {
                        val builder = SystemLocationRequest.Builder(interval).setQuality(quality)
                        val isEmpty = runCatching {
                            WorkSource::class.java.getMethod("isEmpty").invoke(workSource) as? Boolean
                        }.getOrDefault(false) == true
                        if (!isEmpty) {
                            SystemLocationRequest.Builder::class.java
                                .getMethod("setWorkSource", WorkSource::class.java)
                                .invoke(builder, workSource)
                        }
                        this.requestLocationUpdates(provider, builder.build(), context.mainExecutor, listener)
                        true
                    }.getOrDefault(false)
                    if (applied) return
                }
                LocationManagerCompat.requestLocationUpdates(this, provider, Builder(interval).setQuality(quality).build(), listener, context.mainLooper)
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

    private fun updateGpsLocation(location: Location) {
        if (location.provider != GPS_PROVIDER) return
        val now = SystemClock.elapsedRealtime()
        val screenOn = runCatching { powerManager?.isInteractive }.getOrNull() ?: true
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
        val screenOn = runCatching { powerManager?.isInteractive }.getOrNull()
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
        const val NETWORK_OFF_GPS_AGE = 5000L
        const val NETWORK_OFF_GPS_ACCURACY = 10f
        const val BALANCE_LOW_POWER_INTERVAL = 30_000L
    }
}
