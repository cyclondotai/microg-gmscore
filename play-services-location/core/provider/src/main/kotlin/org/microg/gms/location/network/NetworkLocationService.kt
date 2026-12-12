/*
 * SPDX-FileCopyrightText: 2023 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.location.network

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.*
import android.os.Build.VERSION.SDK_INT
import android.util.Log
import androidx.annotation.GuardedBy
import androidx.core.app.PendingIntentCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.content.getSystemService
import androidx.core.location.LocationListenerCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.location.LocationRequestCompat
import androidx.core.os.bundleOf
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.microg.gms.location.*
import org.microg.gms.location.network.NetworkLocationScheduler.AsyncWorkKind
import org.microg.gms.location.network.NetworkLocationScheduler.LocationSample
import org.microg.gms.location.network.NetworkLocationScheduler.PowerEnvironment
import org.microg.gms.location.network.NetworkLocationScheduler.ScanDemand
import org.microg.gms.location.network.NetworkLocationScheduler.ScanPlan
import org.microg.gms.location.network.NetworkLocationScheduler.WifiScanAction
import org.microg.gms.location.network.cell.CellDetails
import org.microg.gms.location.network.cell.CellDetailsCallback
import org.microg.gms.location.network.cell.CellDetailsSource
import org.microg.gms.location.network.ichnaea.IchnaeaServiceClient
import org.microg.gms.location.network.wifi.*
import java.io.FileDescriptor
import java.io.PrintWriter
import java.util.*
import kotlin.math.*

class NetworkLocationService : LifecycleService(), WifiDetailsCallback, CellDetailsCallback {
    private lateinit var handlerThread: HandlerThread
    private lateinit var handler: Handler
    private lateinit var scheduler: NetworkLocationScheduler

    @GuardedBy("activeRequests")
    private val activeRequests = HashSet<NetworkLocationRequest>()
    private var wifiDetailsSource: WifiDetailsSource? = null
    private var cellDetailsSource: CellDetailsSource? = null
    private val ichnaea by lazy { IchnaeaServiceClient(this) }
    private val database by lazy { LocationDatabase(this) }
    private val movingWifiHelper by lazy { MovingWifiHelper(this) }
    private val settings by lazy { LocationSettings(this) }
    private val alarmManager by lazy { getSystemService<AlarmManager>() }
    private val powerManager by lazy { getSystemService<PowerManager>() }
    private val sensorManager by lazy { getSystemService<SensorManager>() }

    private var wakeLock: PowerManager.WakeLock? = null
    private var alarmPendingIntent: PendingIntent? = null
    private var stateReceiverRegistered = false

    private val fallbackAlarmRunnable = Runnable { scheduler.onAlarmFired() }
    private val wakeTimeoutRunnable = Runnable { scheduler.onWakeTimeout() }
    private val debounceRunnable = Runnable {
        try {
            sendLocationUpdate(true)
        } finally {
            scheduler.cancelAsyncWork(AsyncWorkKind.DEBOUNCE)
        }
    }

    private val alarmListener = if (SDK_INT >= 24) {
        AlarmManager.OnAlarmListener {
            scheduler.onAlarmFired()
        }
    } else {
        null
    }

    private val significantMotionListener = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
            handler.post {
                scheduler.onSignificantMotion()
            }
        }
    }

    private val systemStateReceiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            when (action) {
                Intent.ACTION_SCREEN_ON,
                Intent.ACTION_SCREEN_OFF,
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                    handler.post {
                        scheduler.onPowerEnvironmentChanged(readPowerEnvironment())
                    }
                }
                WifiManager.NETWORK_STATE_CHANGED_ACTION -> {
                    handler.post {
                        val bssid = runCatching {
                            getSystemService<WifiManager>()?.connectionInfo?.bssid
                        }.getOrNull()
                        scheduler.onNetworkChanged(connectedBssid = bssid)
                    }
                }
            }
        }
    }

    private var highPowerIntervalMillis = Long.MAX_VALUE
    private var lowPowerIntervalMillis = Long.MAX_VALUE

    private var lastWifiDetailsRealtimeMillis = 0L
    private var lastCellDetailsRealtimeMillis = 0L

    private val locationLock = Any()
    private var lastWifiLocation: Location? = null
    private var lastCellLocation: Location? = null
    private var lastLocation: Location? = null

    private val passiveLocationListener by lazy { LocationListenerCompat { onNewPassiveLocation(it) } }

    @GuardedBy("gpsLocationBuffer")
    private val gpsLocationBuffer = LinkedList<Location>()
    private var passiveListenerActive = false

    private var currentLocalMovingWifi: WifiDetails? = null
    private var lastLocalMovingWifiLocationCandidate: Location? = null

    private val interval: Long
        get() = if (::scheduler.isInitialized) {
            scheduler.effectiveIntervalMillis
        } else {
            min(highPowerIntervalMillis, lowPowerIntervalMillis)
        }

    override fun onCreate() {
        super.onCreate()
        handlerThread = HandlerThread(NetworkLocationService::class.java.simpleName)
        handlerThread.start()
        handler = Handler(handlerThread.looper)

        wakeLock = runCatching {
            powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG)?.apply {
                setReferenceCounted(false)
            }
        }.getOrNull()

        scheduler = NetworkLocationScheduler(
            clock = object : NetworkLocationScheduler.Clock {
                override fun elapsedRealtimeMs(): Long = SystemClock.elapsedRealtime()
            },
            alarmScheduler = object : NetworkLocationScheduler.AlarmScheduler {
                override fun scheduleWakeup(triggerAtElapsedMs: Long, windowMs: Long, lowPower: Boolean) {
                    scheduleElapsedWakeupAlarm(triggerAtElapsedMs, windowMs)
                }

                override fun cancel() {
                    cancelElapsedWakeupAlarm()
                }
            },
            wakeController = object : NetworkLocationScheduler.WakeController {
                override fun acquire(timeoutMs: Long) {
                    runCatching { wakeLock?.acquire(timeoutMs) }
                }

                override fun release() {
                    runCatching {
                        wakeLock?.let { if (it.isHeld) it.release() }
                    }
                }
            },
            motionMonitor = object : NetworkLocationScheduler.MotionMonitor {
                override fun isAvailable(): Boolean = runCatching {
                    sensorManager?.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION) != null
                }.getOrDefault(false)

                override fun arm(): Boolean {
                    val manager = sensorManager ?: return false
                    val sensor = runCatching { manager.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION) }.getOrNull() ?: return false
                    return runCatching { manager.requestTriggerSensor(significantMotionListener, sensor) }.getOrDefault(false)
                }

                override fun cancel() {
                    val manager = sensorManager ?: return
                    val sensor = runCatching { manager.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION) }.getOrNull() ?: return
                    runCatching { manager.cancelTriggerSensor(significantMotionListener, sensor) }
                }
            },
            callbacks = object : NetworkLocationScheduler.Callbacks {
                override fun isWifiScanEnabled() = this@NetworkLocationService.isWifiScanEnabled()

                override fun readCachedWifiResults(): List<WifiDetails> {
                    return wifiDetailsSource?.getCachedScanResults().orEmpty()
                }

                override fun executeScan(plan: ScanPlan) {
                    executeScheduledScan(plan)
                }

                override fun scheduleWakeTimeout(delayMs: Long) {
                    handler.removeCallbacks(wakeTimeoutRunnable)
                    handler.postDelayed(wakeTimeoutRunnable, delayMs)
                }

                override fun cancelWakeTimeout() {
                    handler.removeCallbacks(wakeTimeoutRunnable)
                }
            },
            isWifiUsable = { wifi ->
                wifi.isRequestable || (settings.wifiMoving && wifi.isMoving && movingWifiHelper.isLocallyRetrievable(wifi))
            },
        )
        scheduler.onPowerEnvironmentChanged(readPowerEnvironment())
        registerSystemStateReceiver()

        wifiDetailsSource = WifiDetailsSource.create(this, this).apply { enable() }
        cellDetailsSource = CellDetailsSource.create(this, this).apply { enable() }
        if (settings.effectiveEndpoint == null && (settings.wifiIchnaea || settings.cellIchnaea)) {
            sendBroadcast(Intent(ACTION_CONFIGURATION_REQUIRED).apply {
                `package` = packageName
                putExtra(EXTRA_CONFIGURATION, CONFIGURATION_FIELD_ONLINE_SOURCE)
            })
        }
    }

    @Suppress("DEPRECATION")
    private fun registerSystemStateReceiver() {
        if (stateReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            if (SDK_INT >= 23) addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
        }
        runCatching {
            ContextCompat.registerReceiver(this, systemStateReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            stateReceiverRegistered = true
        }
    }

    private fun unregisterSystemStateReceiver() {
        if (!stateReceiverRegistered) return
        stateReceiverRegistered = false
        runCatching { unregisterReceiver(systemStateReceiver) }
    }

    private fun readPowerEnvironment(): PowerEnvironment {
        val pm = powerManager
        val screenOn = if (pm == null) {
            true
        } else if (SDK_INT >= 20) {
            runCatching { pm.isInteractive }.getOrDefault(true)
        } else {
            @Suppress("DEPRECATION")
            runCatching { pm.isScreenOn }.getOrDefault(true)
        }
        val deviceIdle = if (SDK_INT >= 23 && pm != null) {
            runCatching { pm.isDeviceIdleMode }.getOrDefault(false)
        } else {
            false
        }
        return PowerEnvironment(screenOn = screenOn, deviceIdle = deviceIdle)
    }

    private fun getOrCreateAlarmPendingIntent(): PendingIntent? {
        alarmPendingIntent?.let { return it }
        val intent = Intent(this, NetworkLocationService::class.java).apply {
            action = ACTION_ALARM_WAKEUP
        }
        return PendingIntentCompat.getService(
            this,
            REQUEST_CODE_ALARM_WAKEUP,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT,
            false,
        ).also { alarmPendingIntent = it }
    }

    private fun scheduleElapsedWakeupAlarm(triggerAtElapsedMs: Long, windowMs: Long) {
        cancelElapsedWakeupAlarm()
        val manager = alarmManager
        val scheduled = if (manager != null) {
            val listener = alarmListener
            if (SDK_INT >= 24 && listener != null) {
                runCatching {
                    manager.setWindow(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        triggerAtElapsedMs,
                        windowMs,
                        ALARM_TAG,
                        listener,
                        handler,
                    )
                    true
                }.onFailure {
                    Log.w(TAG, "Failed to schedule OnAlarmListener wakeup", it)
                }.getOrDefault(false)
            } else {
                val pendingIntent = getOrCreateAlarmPendingIntent()
                if (pendingIntent != null) {
                    runCatching {
                        manager.setWindow(
                            AlarmManager.ELAPSED_REALTIME_WAKEUP,
                            triggerAtElapsedMs,
                            windowMs,
                            pendingIntent,
                        )
                        true
                    }.onFailure {
                        Log.w(TAG, "Failed to schedule PendingIntent wakeup", it)
                    }.getOrDefault(false)
                } else {
                    false
                }
            }
        } else {
            false
        }

        if (!scheduled) {
            val delayMs = (triggerAtElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(1L)
            handler.postDelayed(fallbackAlarmRunnable, delayMs)
        }
    }

    private fun cancelElapsedWakeupAlarm() {
        handler.removeCallbacks(fallbackAlarmRunnable)
        val manager = alarmManager ?: return
        val listener = alarmListener
        if (SDK_INT >= 24 && listener != null) {
            runCatching { manager.cancel(listener) }
        }
        alarmPendingIntent?.let { pi ->
            runCatching { manager.cancel(pi) }
        }
    }

    private fun updatePassiveGpsListenerRegistration() {
        try {
            getSystemService<LocationManager>()?.let { locationManager ->
                if ((settings.cellLearning || settings.wifiLearning) && (highPowerIntervalMillis != Long.MAX_VALUE)) {
                    if (!passiveListenerActive) {
                        LocationManagerCompat.requestLocationUpdates(
                            locationManager,
                            LocationManager.PASSIVE_PROVIDER,
                            LocationRequestCompat.Builder(LocationRequestCompat.PASSIVE_INTERVAL)
                                .setQuality(LocationRequestCompat.QUALITY_LOW_POWER)
                                .setMinUpdateIntervalMillis(GPS_PASSIVE_INTERVAL)
                                .build(),
                            passiveLocationListener,
                            handlerThread.looper
                        )
                        passiveListenerActive = true
                    }
                } else {
                    if (passiveListenerActive) {
                        LocationManagerCompat.removeUpdates(locationManager, passiveLocationListener)
                        passiveListenerActive = false
                    }
                }
            }
        } catch (e: SecurityException) {
            Log.d(TAG, "GPS location retriever not initialized due to lack of permission")
        } catch (e: Exception) {
            Log.d(TAG, "GPS location retriever not initialized", e)
        }
    }

    private fun isWifiScanEnabled(): Boolean =
        settings.wifiLearning || settings.wifiCaching || settings.wifiIchnaea

    private fun isCellScanEnabled(): Boolean =
        settings.cellLearning || settings.cellCaching || settings.cellIchnaea

    private fun startCellScan(workSource: WorkSource?) {
        if (!isCellScanEnabled()) return
        scheduler.beginAsyncWork(AsyncWorkKind.CELL_SCAN)
        cellDetailsSource?.startScan(workSource)
    }

    @Suppress("DEPRECATION")
    @SuppressLint("WrongConstant")
    private fun executeScheduledScan(plan: ScanPlan) {
        val lowPower = plan.lowPower
        val nowElapsed = SystemClock.elapsedRealtime()
        val currentLocalMovingWifi = currentLocalMovingWifi
        val lastWifiScanIsSufficientlyNewForMoving = lastWifiDetailsRealtimeMillis > nowElapsed - MAX_LOCAL_WIFI_SCAN_AGE_MS
        val movingWifiWasProducingRecentResults = (lastLocalMovingWifiLocationCandidate?.elapsedMillis ?: 0L) > nowElapsed - max(MAX_LOCAL_WIFI_AGE_MS, interval * 2)
        val movingWifiLocationWasAccurate = (lastLocalMovingWifiLocationCandidate?.accuracy ?: Float.MAX_VALUE) <= MOVING_WIFI_HIGH_POWER_ACCURACY
        if (settings.wifiMoving && currentLocalMovingWifi != null &&
            movingWifiWasProducingRecentResults &&
            lastWifiScanIsSufficientlyNewForMoving &&
            (movingWifiLocationWasAccurate || lowPower) &&
            getSystemService<WifiManager>()?.connectionInfo?.bssid == currentLocalMovingWifi.macAddress
        ) {
            Log.d(TAG, "Skip network scan and use current local wifi instead. low=$lowPower accurate=$movingWifiLocationWasAccurate")
            processWifiDetails(
                wifis = listOf(currentLocalMovingWifi.copy(timestamp = System.currentTimeMillis(), elapsedRealtimeMillis = nowElapsed)),
                passive = false,
                fromReuse = true,
            )
            return
        }

        val workSource = synchronized(activeRequests) { activeRequests.minByOrNull { it.intervalMillis }?.workSource }
        if (plan.wifiAction != WifiScanAction.DISABLED) {
            if (plan.wifiAction == WifiScanAction.REUSE_PASSIVE && plan.reusableWifiDetails.isNotEmpty()) {
                val ageMs = plan.reusableWifiElapsedMs?.let { nowElapsed - it } ?: 0L
                Log.d(TAG, "Reuse fresh passive wifi scan (${plan.reusableWifiDetails.size} APs, age=${ageMs}ms) for $workSource")
                val fallbackCell = if (!plan.runCellScan && isCellScanEnabled()) workSource else null
                processWifiDetails(
                    wifis = plan.reusableWifiDetails,
                    passive = true,
                    fromReuse = true,
                    fallbackCellWorkSource = fallbackCell,
                )
            } else {
                Log.d(TAG, "Start active network wifi scan for $workSource")
                scheduler.beginAsyncWork(AsyncWorkKind.WIFI_SCAN)
                wifiDetailsSource?.startScan(workSource)
            }
        } else if (settings.wifiMoving) {
            // No need to scan if only moving wifi enabled, instead simulate scan based on current connection info
            val connectionInfo = getSystemService<WifiManager>()?.connectionInfo
            if (SDK_INT >= 31 && connectionInfo != null && connectionInfo.toWifiDetails() != null) {
                processWifiDetails(listOfNotNull(connectionInfo.toWifiDetails()), passive = false, fromReuse = true)
            } else if (currentLocalMovingWifi != null && connectionInfo?.bssid == currentLocalMovingWifi.macAddress) {
                processWifiDetails(
                    listOf(currentLocalMovingWifi.copy(timestamp = System.currentTimeMillis(), elapsedRealtimeMillis = nowElapsed)),
                    passive = false,
                    fromReuse = true,
                )
            } else {
                // Can't simulate scan, so just scan
                scheduler.beginAsyncWork(AsyncWorkKind.WIFI_SCAN)
                wifiDetailsSource?.startScan(workSource)
            }
        }

        if (plan.runCellScan && isCellScanEnabled()) {
            startCellScan(workSource)
        }
    }

    private fun updateRequests(forceNow: Boolean = false, lowPower: Boolean = true) {
        var hasBypass = false
        var geofencesOnly = true
        synchronized(activeRequests) {
            lowPowerIntervalMillis = Long.MAX_VALUE
            highPowerIntervalMillis = Long.MAX_VALUE
            for (request in activeRequests) {
                if (request.bypass) hasBypass = true
                if (!request.geofencesOnly) geofencesOnly = false
                if (request.lowPower) lowPowerIntervalMillis = min(lowPowerIntervalMillis, request.intervalMillis)
                else highPowerIntervalMillis = min(highPowerIntervalMillis, request.intervalMillis)
            }
        }

        // Low power must be strictly less than high power
        if (highPowerIntervalMillis <= lowPowerIntervalMillis) lowPowerIntervalMillis = Long.MAX_VALUE

        if (highPowerIntervalMillis == Long.MAX_VALUE && lowPowerIntervalMillis == Long.MAX_VALUE) {
            handler.removeCallbacks(debounceRunnable)
        }

        scheduler.updateDemand(
            newDemand = ScanDemand(
                highPowerIntervalMillis = highPowerIntervalMillis,
                lowPowerIntervalMillis = lowPowerIntervalMillis,
                hasBypass = hasBypass,
                geofencesOnly = geofencesOnly,
            ),
            forceNow = forceNow,
            forceLowPower = lowPower,
        )

        updatePassiveGpsListenerRegistration()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_ALARM_WAKEUP) {
            runCatching { wakeLock?.acquire(NetworkLocationScheduler.MAX_WAKE_DURATION_MS) }
            handler.post {
                scheduler.onAlarmFired()
                if (!scheduler.isWakeHeld) {
                    runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
                }
            }
        } else if (intent?.action == ACTION_NETWORK_LOCATION_SERVICE) {
            handler.post {
                val pendingIntent = IntentCompat.getParcelableExtra(intent, EXTRA_PENDING_INTENT, PendingIntent::class.java) ?: return@post
                val enable = intent.getBooleanExtra(EXTRA_ENABLE, false)
                if (enable) {
                    val intervalMillis = intent.getLongExtra(EXTRA_INTERVAL_MILLIS, -1L)
                    if (intervalMillis < 0) return@post
                    var forceNow = intent.getBooleanExtra(EXTRA_FORCE_NOW, false)
                    val lowPower = intent.getBooleanExtra(EXTRA_LOW_POWER, true)
                    val geofencesOnly = intent.getBooleanExtra(EXTRA_GEOFENCES_ONLY, false)
                    val bypass = intent.getBooleanExtra(EXTRA_BYPASS, false)
                    val workSource = IntentCompat.getParcelableExtra(intent, EXTRA_WORK_SOURCE, WorkSource::class.java) ?: WorkSource()
                    synchronized(activeRequests) {
                        if (activeRequests.any { it.pendingIntent == pendingIntent }) {
                            forceNow = false
                            activeRequests.removeAll { it.pendingIntent == pendingIntent }
                        }
                        activeRequests.add(NetworkLocationRequest(pendingIntent, intervalMillis, lowPower, bypass, workSource, geofencesOnly))
                    }
                    updateRequests(forceNow, lowPower)
                } else {
                    synchronized(activeRequests) {
                        activeRequests.removeAll { it.pendingIntent == pendingIntent }
                    }
                    updateRequests()
                }
            }
        } else if (intent?.action == ACTION_NETWORK_IMPORT_EXPORT) {
            handler.post {
                val callback = IntentCompat.getParcelableExtra(intent, EXTRA_MESSENGER, Messenger::class.java)
                val replyWhat = intent.getIntExtra(EXTRA_REPLY_WHAT, 0)
                when (intent.getStringExtra(EXTRA_DIRECTION)) {
                    DIRECTION_EXPORT -> {
                        val name = intent.getStringExtra(EXTRA_NAME)
                        val uri = name?.let { database.exportLearned(it) }
                        callback?.send(Message.obtain().apply {
                            what = replyWhat
                            data = bundleOf(
                                EXTRA_DIRECTION to DIRECTION_EXPORT,
                                EXTRA_NAME to name,
                                EXTRA_URI to uri,
                            )
                        })
                    }
                    DIRECTION_IMPORT -> {
                        val uri = IntentCompat.getParcelableExtra(intent, EXTRA_URI, Uri::class.java)
                        val counter = uri?.let { database.importLearned(it) } ?: 0
                        callback?.send(Message.obtain().apply {
                            what = replyWhat
                            arg1 = counter
                            data = bundleOf(
                                EXTRA_DIRECTION to DIRECTION_IMPORT,
                                EXTRA_URI to uri,
                            )
                        })
                    }
                }
            }
        }
        super.onStartCommand(intent, flags, startId)
        return START_STICKY
    }

    override fun onDestroy() {
        unregisterSystemStateReceiver()
        if (::handler.isInitialized) {
            handler.removeCallbacks(debounceRunnable)
            handler.removeCallbacks(fallbackAlarmRunnable)
            handler.removeCallbacks(wakeTimeoutRunnable)
        }
        if (::scheduler.isInitialized) {
            scheduler.shutdown()
        }
        alarmPendingIntent?.cancel()
        alarmPendingIntent = null
        if (passiveListenerActive) {
            try {
                getSystemService<LocationManager>()?.let {
                    LocationManagerCompat.removeUpdates(it, passiveLocationListener)
                }
            } catch (_: SecurityException) {
                // The permission may have been revoked since this listener was registered.
            }
            passiveListenerActive = false
        }
        wifiDetailsSource?.disable()
        wifiDetailsSource = null
        cellDetailsSource?.disable()
        cellDetailsSource = null
        if (::handlerThread.isInitialized) {
            handlerThread.quitSafely()
        }
        super.onDestroy()
    }

    fun Location.mayTakeAltitude(location: Location?) {
        if (location != null && !hasAltitude() && location.hasAltitude()) {
            altitude = location.altitude
            verticalAccuracy = location.verticalAccuracy
        }
    }

    suspend fun queryWifiLocation(wifis: List<WifiDetails>): Location? {
        var candidate: Location? = queryCurrentLocalMovingWifiLocation()
        if ((candidate?.accuracy ?: Float.MAX_VALUE) <= 50f) return candidate
        val databaseCandidate = queryWifiLocationFromDatabase(wifis)
        if (databaseCandidate != null && (candidate == null || databaseCandidate.precision > candidate.precision)) {
            databaseCandidate.mayTakeAltitude(candidate)
            candidate = databaseCandidate
        }
        if ((candidate?.accuracy ?: Float.MAX_VALUE) <= 50f && (candidate?.precision ?: 0.0) > 1.0) return candidate
        val ichnaeaCandidate = queryIchnaeaWifiLocation(wifis, minimumPrecision = (candidate?.precision ?: 0.0))
        if (ichnaeaCandidate != null && ichnaeaCandidate.accuracy >= (candidate?.accuracy ?: 0f)) {
            ichnaeaCandidate.mayTakeAltitude(candidate)
            candidate = ichnaeaCandidate
        }
        return candidate
    }

    private suspend fun queryCurrentLocalMovingWifiLocation(): Location? {
        var candidate: Location? = null
        val currentLocalMovingWifi = currentLocalMovingWifi
        if (currentLocalMovingWifi != null && settings.wifiMoving) {
            try {
                withTimeout(5000L) {
                    lastLocalMovingWifiLocationCandidate = movingWifiHelper.retrieveMovingLocation(currentLocalMovingWifi)
                }
                candidate = lastLocalMovingWifiLocationCandidate
            } catch (e: Exception) {
                lastLocalMovingWifiLocationCandidate = null
                Log.w(TAG, "Failed retrieving location for current moving wifi ${currentLocalMovingWifi.ssid}", e)
            }
        }
        return candidate
    }

    private suspend fun queryWifiLocationFromDatabase(wifis: List<WifiDetails>): Location? =
        queryLocationFromRetriever(wifis, 1000.0) { database.getWifiLocation(it, settings.wifiLearning) }

    private suspend fun queryCellLocationFromDatabase(cells: List<CellDetails>): Location? =
        queryLocationFromRetriever(cells, 50000.0) { it.location ?: database.getCellLocation(it, settings.cellLearning) }

    private val NetworkDetails.signalStrengthBounded: Int
        get() = (signalStrength ?: -100).coerceIn(-100, -10)

    private val NetworkDetails.ageBounded: Long
        get() = (System.currentTimeMillis() - (timestamp ?: 0)).coerceIn(0, 60000)

    private val NetworkDetails.weight: Double
        get() = min(1.0, sqrt(2000.0 / ageBounded)) / signalStrengthBounded.toDouble().pow(2)

    private fun <T : NetworkDetails> queryLocationFromRetriever(data: List<T>, maxClusterDistance: Double = 0.0, retriever: (T) -> Location?): Location? {
        val locations = data.mapNotNull { detail -> retriever(detail)?.takeIf { it != NEGATIVE_CACHE_ENTRY }?.let { detail to it } }
        if (locations.isNotEmpty()) {
            val clusters = locations.map { mutableListOf(it) }
            for (cellLocation in locations) {
                for (cluster in clusters) {
                    if (cluster.first() == cellLocation) continue
                    if (cluster.first().second.distanceTo(cellLocation.second) < max(cluster.first().second.accuracy * 2.0, maxClusterDistance)) {
                        cluster.add(cellLocation)
                    }
                }
            }
            val cluster = clusters.maxBy { it.sumOf { it.second.precision } }

            return Location(PROVIDER_CACHE).apply {
                latitude = cluster.weightedAverage { it.second.latitude to it.first.weight }
                longitude = cluster.weightedAverage { it.second.longitude to it.first.weight }
                accuracy = min(
                    cluster.map { it.second.distanceTo(this) + it.second.accuracy }.average().toFloat() / cluster.size,
                    cluster.minOf { it.second.accuracy }
                )
                val altitudeCluster = cluster.filter { it.second.hasAltitude() }.takeIf { it.isNotEmpty() }
                if (altitudeCluster != null) {
                    altitude = altitudeCluster.weightedAverage { it.second.altitude to it.first.weight }
                    verticalAccuracy = min(
                        altitudeCluster.map { abs(altitude - it.second.altitude) + (it.second.verticalAccuracy ?: it.second.accuracy) }.average().toFloat() / cluster.size,
                        altitudeCluster.minOf { it.second.verticalAccuracy ?: it.second.accuracy }
                    )
                }
                precision = cluster.sumOf { it.second.precision }
                time = System.currentTimeMillis()
            }
        }
        return null
    }

    private suspend fun queryIchnaeaWifiLocation(wifis: List<WifiDetails>, minimumPrecision: Double = 0.0): Location? {
        if (settings.wifiIchnaea && wifis.size >= 3 && wifis.size / IchnaeaServiceClient.WIFI_BASE_PRECISION_COUNT >= minimumPrecision) {
            try {
                val ichnaeaCandidate = ichnaea.retrieveMultiWifiLocation(wifis) { wifi, location ->
                    if (settings.wifiCaching) database.putWifiLocation(wifi, location)
                }!!
                ichnaeaCandidate.time = System.currentTimeMillis()
                return ichnaeaCandidate
            } catch (e: Exception) {
                Log.w(TAG, "Failed retrieving location for ${wifis.size} wifi networks", e)
            }
        }
        return null
    }

    private fun <T> List<T>.weightedAverage(f: (T) -> Pair<Double, Double>): Double {
        val valuesAndWeights = map { f(it) }
        return valuesAndWeights.sumOf { it.first * it.second } / valuesAndWeights.sumOf { it.second }
    }

    override fun onWifiDetailsAvailable(wifis: List<WifiDetails>) {
        onWifiDetailsAvailable(wifis, passive = false)
    }

    override fun onWifiDetailsAvailable(wifis: List<WifiDetails>, passive: Boolean) {
        handler.post {
            try {
                processWifiDetails(wifis = wifis, passive = passive, fromReuse = false)
            } finally {
                // Hand the existing bounded wake lock to the lookup before ending the scan.
                if (!passive) scheduler.cancelAsyncWork(AsyncWorkKind.WIFI_SCAN)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun processWifiDetails(
        wifis: List<WifiDetails>,
        passive: Boolean,
        fromReuse: Boolean,
        fallbackCellWorkSource: WorkSource? = null,
    ) {
        if (wifis.isEmpty() || (!isWifiScanEnabled() && !settings.wifiMoving)) {
            if (fallbackCellWorkSource != null) startCellScan(fallbackCellWorkSource)
            return
        }

        val nowElapsed = SystemClock.elapsedRealtime()
        val nowWall = System.currentTimeMillis()
        val normalizedWifis = wifis.map { wifi ->
            if (wifi.elapsedRealtimeMillis != null) {
                wifi
            } else {
                val fallbackElapsed = wifi.timestamp?.let { ts -> (nowElapsed - (nowWall - ts)).coerceAtLeast(1L) }
                wifi.copy(elapsedRealtimeMillis = fallbackElapsed)
            }
        }

        val scanResultRealtimeMillis = normalizedWifis
            .mapNotNull { it.elapsedRealtimeMillis }
            .maxOrNull()
            ?.coerceAtMost(nowElapsed)
            ?: nowElapsed
        val scanResultTimestamp = min(
            normalizedWifis.maxOf { it.timestamp ?: Long.MAX_VALUE },
            nowWall,
        )

        val connectedBssid = runCatching { getSystemService<WifiManager>()?.connectionInfo?.bssid }.getOrNull()
        val exitedStationary = if (!fromReuse) {
            scheduler.onWifiObservation(normalizedWifis, passive = passive, connectedBssid = connectedBssid)
        } else {
            false
        }

        currentLocalMovingWifi = connectedBssid
            ?.let { bssid -> normalizedWifis.filter { it.macAddress == bssid && it.isMoving } }
            ?.filter { movingWifiHelper.isLocallyRetrievable(it) }
            ?.singleOrNull()
        val requestableWifis = normalizedWifis.filter(WifiDetails::isRequestable)
        if (requestableWifis.isEmpty() && currentLocalMovingWifi == null) {
            if (fallbackCellWorkSource != null) startCellScan(fallbackCellWorkSource)
            return
        }

        if (passive && !fromReuse && !scheduler.hasActiveDemand) {
            // Passive scan cached in scheduler; do not wake or resolve without active requests.
            return
        }

        updateWifiLocation(
            requestableWifis = requestableWifis,
            scanResultRealtimeMillis = scanResultRealtimeMillis,
            scanResultTimestamp = scanResultTimestamp,
            passive = passive,
            fromReuse = fromReuse,
            bypassAgeThrottle = !passive || fromReuse || exitedStationary,
            fallbackCellWorkSource = fallbackCellWorkSource,
        )
    }

    private fun updateWifiLocation(
        requestableWifis: List<WifiDetails>,
        scanResultRealtimeMillis: Long = 0,
        scanResultTimestamp: Long = 0,
        passive: Boolean = false,
        fromReuse: Boolean = false,
        bypassAgeThrottle: Boolean = false,
        fallbackCellWorkSource: WorkSource? = null,
    ) {
        if (settings.wifiLearning) {
            for (wifi in requestableWifis.filter { it.elapsedRealtimeMillis != null || it.timestamp != null }) {
                val wifiElapsedMillis = wifi.elapsedRealtimeMillis
                    ?: (SystemClock.elapsedRealtime() - (System.currentTimeMillis() - wifi.timestamp!!))
                getGpsLocation(wifiElapsedMillis)?.let {
                    database.learnWifiLocation(wifi, it)
                }
            }
        }
        val currentInterval = interval
        if (!bypassAgeThrottle &&
            currentInterval != Long.MAX_VALUE &&
            scanResultRealtimeMillis < lastWifiDetailsRealtimeMillis + currentInterval / 2 &&
            lastWifiDetailsRealtimeMillis != 0L &&
            scanResultRealtimeMillis != 0L
        ) {
            Log.d(TAG, "Ignoring wifi details, similar age as last ($scanResultRealtimeMillis < $lastWifiDetailsRealtimeMillis + $currentInterval / 2)")
            return
        }
        val previousLastRealtimeMillis = lastWifiDetailsRealtimeMillis
        if (scanResultRealtimeMillis != 0L) lastWifiDetailsRealtimeMillis = scanResultRealtimeMillis
        val lookupToken = scheduler.beginAsyncWork(AsyncWorkKind.WIFI_LOOKUP)
        lifecycleScope.launch {
            try {
                val location = queryWifiLocation(requestableWifis)
                if (location == null) {
                    lastWifiDetailsRealtimeMillis = previousLastRealtimeMillis
                    if (scanResultRealtimeMillis > 0L) {
                        scheduler.onWifiLocationFailed(scanResultRealtimeMillis)
                    }
                    if (fallbackCellWorkSource != null) {
                        handler.post { startCellScan(fallbackCellWorkSource) }
                    }
                    return@launch
                }
                if (scanResultTimestamp != 0L) location.time = max(scanResultTimestamp, location.time)
                if (scanResultRealtimeMillis != 0L) location.elapsedRealtimeNanos = max(location.elapsedRealtimeNanos, scanResultRealtimeMillis * 1_000_000L)
                synchronized(locationLock) {
                    lastWifiLocation = location
                }
                scheduler.onWifiLocationResolved(
                    scanElapsedMs = scanResultRealtimeMillis,
                    location = location.toLocationSample(),
                    fromPassivePush = passive && !fromReuse,
                )
                sendLocationUpdate()
            } finally {
                scheduler.finishAsyncWork(lookupToken)
            }
        }
    }

    override fun onWifiSourceFailed() {
        handler.post {
            scheduler.cancelAsyncWork(AsyncWorkKind.WIFI_SCAN)
            // Wifi source failed, create a new one
            wifiDetailsSource?.disable()
            wifiDetailsSource = WifiDetailsSource.create(this, this).apply { enable() }
        }
    }

    private suspend fun queryCellLocation(cells: List<CellDetails>): Location? {
        val candidate = queryCellLocationFromDatabase(cells)
        if ((candidate?.precision ?: 0.0) > 1.0) return candidate
        val cellsToUpdate = cells.filter { it.location == null && database.getCellLocation(it, settings.cellLearning) == null }
        for (cell in cellsToUpdate) {
            queryIchnaeaCellLocation(cell)
        }
        // Try again after fetching records from internet
        return queryCellLocationFromDatabase(cells)
    }

    private suspend fun queryIchnaeaCellLocation(cell: CellDetails): Location? {
        if (settings.cellIchnaea) {
            try {
                val ichnaeaCandidate = ichnaea.retrieveSingleCellLocation(cell) { cell, location ->
                    if (settings.cellCaching) database.putCellLocation(cell, location)
                } ?: NEGATIVE_CACHE_ENTRY
                if (settings.cellCaching) {
                    if (ichnaeaCandidate == NEGATIVE_CACHE_ENTRY) {
                        database.putCellLocation(cell, NEGATIVE_CACHE_ENTRY)
                        return null
                    } else {
                        ichnaeaCandidate.time = System.currentTimeMillis()
                        database.putCellLocation(cell, ichnaeaCandidate)
                        return ichnaeaCandidate
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed retrieving location for cell network", e)
            }
        }
        return null
    }

    override fun onCellDetailsAvailable(cells: List<CellDetails>) {
        handler.post {
            try {
                processCellDetails(cells)
            } finally {
                scheduler.cancelAsyncWork(AsyncWorkKind.CELL_SCAN)
            }
        }
    }

    private fun processCellDetails(cells: List<CellDetails>) {
        if (cells.isEmpty()) return
        if (settings.cellLearning) {
            for (cell in cells.filter { it.timestamp != null && it.location == null }) {
                val cellElapsedMillis = SystemClock.elapsedRealtime() - (System.currentTimeMillis() - cell.timestamp!!)
                getGpsLocation(cellElapsedMillis)?.let {
                    database.learnCellLocation(cell, it)
                }
            }
        }
        val cellIds = cells.mapNotNull { cell ->
            cell.cid?.let { "${cell.type}:${cell.mcc}:${cell.mnc}:${cell.lac ?: cell.tac}:$it" }
                ?: cell.bsid?.let { "${cell.type}:${cell.sid}:${cell.nid}:$it" }
        }.toSet()
        val exitedStationary = scheduler.onCellObservation(cellIds)

        val scanResultTimestamp = min(cells.maxOf { it.timestamp ?: Long.MAX_VALUE }, System.currentTimeMillis())
        val scanResultRealtimeMillis = SystemClock.elapsedRealtime() - (System.currentTimeMillis() - scanResultTimestamp)
        val currentInterval = interval
        if (!exitedStationary &&
            currentInterval != Long.MAX_VALUE &&
            scanResultRealtimeMillis < lastCellDetailsRealtimeMillis + currentInterval / 2 &&
            lastCellDetailsRealtimeMillis != 0L
        ) {
            Log.d(TAG, "Ignoring cell details, similar age as last ($scanResultRealtimeMillis < $lastCellDetailsRealtimeMillis + $currentInterval / 2)")
            return
        }
        val previousLastRealtimeMillis = lastCellDetailsRealtimeMillis
        lastCellDetailsRealtimeMillis = scanResultRealtimeMillis
        val lookupToken = scheduler.beginAsyncWork(AsyncWorkKind.CELL_LOOKUP)
        lifecycleScope.launch {
            try {
                val location = queryCellLocation(cells)
                if (location == null) {
                    lastCellDetailsRealtimeMillis = previousLastRealtimeMillis
                    return@launch
                }
                if (scanResultTimestamp != 0L) location.time = max(scanResultTimestamp, location.time)
                if (scanResultRealtimeMillis != 0L) location.elapsedRealtimeNanos = max(location.elapsedRealtimeNanos, scanResultRealtimeMillis * 1_000_000L)
                synchronized(locationLock) {
                    lastCellLocation = location
                }
                scheduler.onLocationResolved(location.toLocationSample())
                sendLocationUpdate()
            } finally {
                scheduler.finishAsyncWork(lookupToken)
            }
        }
    }

    private fun Location.toLocationSample(): LocationSample = LocationSample(
        elapsedRealtimeMs = elapsedMillis,
        latitude = latitude,
        longitude = longitude,
        accuracyMeters = if (hasAccuracy()) accuracy else Float.POSITIVE_INFINITY,
    )

    private fun sendLocationUpdate(now: Boolean = false) {
        fun cliffLocations(old: Location?, new: Location?): Location? {
            // We move from wifi towards cell with accuracy
            if (old == null) return new
            if (new == null) return old
            val diff = new.elapsedMillis - old.elapsedMillis
            if (diff < LOCATION_TIME_CLIFF_START_MS) return old
            if (diff > LOCATION_TIME_CLIFF_END_MS) return new
            val pct = (diff - LOCATION_TIME_CLIFF_START_MS).toDouble() / (LOCATION_TIME_CLIFF_END_MS - LOCATION_TIME_CLIFF_START_MS).toDouble()
            return Location(old).apply {
                provider = "cliff"
                latitude = old.latitude * (1.0 - pct) + new.latitude * pct
                longitude = old.longitude * (1.0 - pct) + new.longitude * pct
                accuracy = (old.accuracy * (1.0 - pct) + new.accuracy * pct).toFloat()
                altitude = old.altitude * (1.0 - pct) + new.altitude * pct
                time = (old.time.toDouble() * (1.0 - pct) + new.time.toDouble() * pct).toLong()
                elapsedRealtimeNanos = (old.elapsedRealtimeNanos.toDouble() * (1.0 - pct) + new.elapsedRealtimeNanos.toDouble() * pct).toLong()
            }
        }
        val location = synchronized(locationLock) {
            if (lastCellLocation == null && lastWifiLocation == null) return
            when {
                // Only non-null
                lastCellLocation == null -> lastWifiLocation
                lastWifiLocation == null -> lastCellLocation
                // Consider cliff end
                lastCellLocation!!.elapsedMillis > lastWifiLocation!!.elapsedMillis + LOCATION_TIME_CLIFF_END_MS -> lastCellLocation
                lastWifiLocation!!.elapsedMillis > lastCellLocation!!.elapsedMillis + LOCATION_TIME_CLIFF_START_MS -> lastWifiLocation
                // Wifi out of cell range with higher precision
                lastCellLocation!!.precision > lastWifiLocation!!.precision && lastWifiLocation!!.distanceTo(lastCellLocation!!) > 2 * lastCellLocation!!.accuracy -> lastCellLocation
                // Consider cliff start
                lastCellLocation!!.elapsedMillis > lastWifiLocation!!.elapsedMillis + LOCATION_TIME_CLIFF_START_MS -> cliffLocations(lastWifiLocation, lastCellLocation)
                else -> lastWifiLocation
            }
        } ?: return
        if (location == lastLocation) return
        if (lastLocation == lastWifiLocation && lastLocation.let { it != null && location.accuracy > it.accuracy } && !now) {
            Log.d(TAG, "Debounce inaccurate location update")
            handler.removeCallbacks(debounceRunnable)
            scheduler.cancelAsyncWork(AsyncWorkKind.DEBOUNCE)
            scheduler.beginAsyncWork(AsyncWorkKind.DEBOUNCE)
            handler.postDelayed(debounceRunnable, DEBOUNCE_DELAY_MS)
            return
        }
        handler.removeCallbacks(debounceRunnable)
        if (!now) scheduler.cancelAsyncWork(AsyncWorkKind.DEBOUNCE)
        lastLocation = location
        var removedDeadRequest = false
        synchronized(activeRequests) {
            for (request in activeRequests.toList()) {
                try {
                    request.send(this@NetworkLocationService, location)
                } catch (e: Exception) {
                    Log.w(TAG, "Pending intent error $request")
                    if (activeRequests.remove(request)) {
                        removedDeadRequest = true
                    }
                }
            }
        }
        if (removedDeadRequest) {
            handler.post { updateRequests() }
        }
    }

    private fun onNewPassiveLocation(location: Location) {
        if (location.provider != LocationManager.GPS_PROVIDER || location.accuracy > GPS_PASSIVE_MIN_ACCURACY) return
        synchronized(gpsLocationBuffer) {
            if (gpsLocationBuffer.isNotEmpty() && gpsLocationBuffer.last.elapsedMillis < SystemClock.elapsedRealtime() - GPS_BUFFER_SIZE * GPS_PASSIVE_INTERVAL) {
                gpsLocationBuffer.clear()
            } else if (gpsLocationBuffer.size >= GPS_BUFFER_SIZE) {
                gpsLocationBuffer.remove()
            }
            gpsLocationBuffer.offer(location)
        }
    }

    private fun getGpsLocation(elapsedMillis: Long): Location? {
        if (elapsedMillis + GPS_BUFFER_SIZE * GPS_PASSIVE_INTERVAL < SystemClock.elapsedRealtime()) return null
        synchronized(gpsLocationBuffer) {
            if (gpsLocationBuffer.isEmpty()) return null
            for (location in gpsLocationBuffer.descendingIterator()) {
                if (location.elapsedMillis in (elapsedMillis - GPS_PASSIVE_INTERVAL)..(elapsedMillis + GPS_PASSIVE_INTERVAL)) return location
                if (location.elapsedMillis < elapsedMillis) return null
            }
        }
        return null
    }

    override fun dump(fd: FileDescriptor?, writer: PrintWriter, args: Array<out String>?) {
        val lastHigh = if (::scheduler.isInitialized) scheduler.lastHighPowerScanRealtimeMs else 0L
        val lastLow = if (::scheduler.isInitialized) scheduler.lastLowPowerScanRealtimeMs else 0L
        writer.println("Last scan elapsed realtime: high-power: ${lastHigh.formatRealtime()}, low-power: ${lastLow.formatRealtime()}")
        writer.println("Last scan result time: wifi: ${lastWifiDetailsRealtimeMillis.formatRealtime()}, cells: ${lastCellDetailsRealtimeMillis.formatRealtime()}")
        writer.println("Interval: high-power: ${highPowerIntervalMillis.formatDuration()}, low-power: ${lowPowerIntervalMillis.formatDuration()}")
        if (::scheduler.isInitialized) {
            writer.println(scheduler.dumpSummary())
        }
        writer.println("Last wifi location: $lastWifiLocation${if (lastWifiLocation == lastLocation) " (active)" else ""}")
        writer.println("Last cell location: $lastCellLocation${if (lastCellLocation == lastLocation) " (active)" else ""}")
        writer.println("Wifi settings: ichnaea=${settings.wifiIchnaea} moving=${settings.wifiMoving} learn=${settings.wifiLearning}")
        writer.println("Cell settings: ichnaea=${settings.cellIchnaea} learn=${settings.cellLearning}")
        writer.println("Ichnaea settings: source=${settings.onlineSource?.id} endpoint=${settings.effectiveEndpoint} contribute=${settings.ichnaeaContribute}")
        ichnaea.dump(writer)
        writer.println("GPS location buffer size=${gpsLocationBuffer.size} first=${gpsLocationBuffer.firstOrNull()?.elapsedMillis?.formatRealtime()} last=${gpsLocationBuffer.lastOrNull()?.elapsedMillis?.formatRealtime()}")
        database.dump(writer)
        synchronized(activeRequests) {
            if (activeRequests.isNotEmpty()) {
                writer.println("Active requests:")
                for (request in activeRequests) {
                    writer.println("- ${request.workSource} ${request.intervalMillis.formatDuration()} (low power: ${request.lowPower}, bypass: ${request.bypass}) reported ${request.lastRealtime.formatRealtime()}")
                }
            }
        }
    }

    companion object {
        private const val ACTION_ALARM_WAKEUP = "org.microg.gms.location.network.ACTION_ALARM_WAKEUP"
        private const val ALARM_TAG = "microg:network-location"
        private const val WAKELOCK_TAG = "microg:network-location-scan"
        private const val REQUEST_CODE_ALARM_WAKEUP = 4049

        const val GPS_BUFFER_SIZE = 60
        const val GPS_PASSIVE_INTERVAL = 1000L
        const val GPS_PASSIVE_MIN_ACCURACY = 25f
        const val LOCATION_TIME_CLIFF_START_MS = 30000L
        const val LOCATION_TIME_CLIFF_END_MS = 60000L
        const val DEBOUNCE_DELAY_MS = 5000L
        const val MAX_WIFI_SCAN_CACHE_AGE = 1000L * 60 * 60 * 24 // 1 day
        const val MAX_LOCAL_WIFI_AGE_MS = 60_000_000L // 1 minute
        const val MAX_LOCAL_WIFI_SCAN_AGE_MS = 600_000_000L // 10 minutes
        const val MOVING_WIFI_HIGH_POWER_ACCURACY = 100f
    }
}
