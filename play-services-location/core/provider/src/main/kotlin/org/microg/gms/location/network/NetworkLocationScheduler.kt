/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.location.network

import org.microg.gms.location.network.wifi.WifiDetails
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Suspend-aware periodic network scan scheduler, bounded wake-lease tracker,
 * stationary/Doze power throttle, and passive Wi-Fi freshness/reuse controller
 * for [NetworkLocationService].
 *
 * Pure Kotlin with no Android framework dependencies so host unit tests can
 * exercise the production state machine deterministically with fake clocks
 * (including deep-sleep stretches where elapsed realtime advances while uptime
 * is frozen).
 */
internal class NetworkLocationScheduler(
    private val clock: Clock,
    private val alarmScheduler: AlarmScheduler,
    private val wakeController: WakeController,
    private val motionMonitor: MotionMonitor,
    private val callbacks: Callbacks,
    private val isWifiUsable: (WifiDetails) -> Boolean = ::defaultIsWifiUsable,
) {
    interface Clock {
        fun elapsedRealtimeMs(): Long
    }

    interface AlarmScheduler {
        fun scheduleWakeup(triggerAtElapsedMs: Long, windowMs: Long, lowPower: Boolean)
        fun cancel()
    }

    interface WakeController {
        fun acquire(timeoutMs: Long)
        fun release()
    }

    interface MotionMonitor {
        fun isAvailable(): Boolean
        fun arm(): Boolean
        fun cancel()
    }

    interface Callbacks {
        // Read at dispatch time. Settings can change between an observation and the next alarm.
        fun isWifiScanEnabled(): Boolean

        /**
         * Reads cached hardware Wi-Fi scan results (e.g., WifiScanner.getSingleScanResults or
         * WifiManager.scanResults) without starting an active radio scan.
         */
        fun readCachedWifiResults(): List<WifiDetails> = emptyList()

        /**
         * Executes a scheduled scan cycle (active Wi-Fi scan, passive Wi-Fi reuse, and/or cell scan).
         */
        fun executeScan(plan: ScanPlan)

        /**
         * Schedules a software wake-lease cleanup timer after [delayMs] of active runtime.
         */
        fun scheduleWakeTimeout(delayMs: Long)

        /**
         * Cancels any pending software wake-lease cleanup timer.
         */
        fun cancelWakeTimeout()
    }

    data class ScanDemand(
        val highPowerIntervalMillis: Long = Long.MAX_VALUE,
        val lowPowerIntervalMillis: Long = Long.MAX_VALUE,
        val hasBypass: Boolean = false,
        val geofencesOnly: Boolean = false,
    ) {
        val hasActiveRequest: Boolean
            get() = highPowerIntervalMillis != Long.MAX_VALUE || lowPowerIntervalMillis != Long.MAX_VALUE
    }

    data class PowerEnvironment(
        val screenOn: Boolean = true,
        val deviceIdle: Boolean = false,
    )

    data class LocationSample(
        val elapsedRealtimeMs: Long,
        val latitude: Double,
        val longitude: Double,
        val accuracyMeters: Float,
    )

    enum class AsyncWorkKind {
        WIFI_SCAN,
        CELL_SCAN,
        WIFI_LOOKUP,
        CELL_LOOKUP,
        DEBOUNCE,
    }

    enum class WifiScanAction {
        DISABLED,
        ACTIVE_SCAN,
        REUSE_PASSIVE,
    }

    data class ScanPlan(
        val lowPower: Boolean,
        val wifiAction: WifiScanAction,
        val reusableWifiDetails: List<WifiDetails> = emptyList(),
        val reusableWifiElapsedMs: Long? = null,
        val runCellScan: Boolean = true,
    )

    data class FreshWifiSelection(
        val details: List<WifiDetails>,
        val newestElapsedMs: Long,
        val bssids: Set<String>,
    )

    data class Metrics(
        val activeWifiScans: Int,
        val passiveWifiReuses: Int,
        val passivePushSatisfied: Int,
        val alarmWakeups: Int,
        val wakeAcquires: Int,
        val wakeReleases: Int,
        val wakeTimeouts: Int,
    )

    private data class AsyncWorkOp(
        val token: Long,
        val kind: AsyncWorkKind,
        val deadlineElapsedMs: Long,
    )

    private val lock = Any()
    private var isShutdown = false

    private var demand = ScanDemand()
    private var powerEnvironment = PowerEnvironment()

    private var lastHighPowerScanElapsedMs = NO_SCAN
    private var lastLowPowerScanElapsedMs = NO_SCAN

    private var scheduledAlarmAtElapsedMs: Long? = null
    private var scheduledAlarmWindowMs: Long = 0L
    private var scheduledAlarmLowPower: Boolean = true

    private var motionArmed = false
    private var motionArmFailed = false

    // Stationary & movement tracking
    var stationary: Boolean = false
        private set
    private var stationaryWifiAnchor: Set<String>? = null
    private var stationaryConnectedBssid: String? = null
    private var stationaryCellAnchor: Set<String>? = null
    private var stationaryLocationAnchor: LocationSample? = null
    private var stationaryAnchorElapsedMs: Long = NO_SCAN
    private var stableObservationCount: Int = 0
    private var lastStableObservationElapsedMs: Long = NO_SCAN
    private var hasKnownConnectedBssid: Boolean = false
    private var lastKnownConnectedBssid: String? = null

    // Passive Wi-Fi reuse state
    private var latestPassiveWifiDetails: List<WifiDetails> = emptyList()
    private var latestPassiveWifiElapsedMs: Long = NO_SCAN
    private var lastConsumedWifiElapsedMs: Long = NO_SCAN
    private var lastFailedWifiElapsedMs: Long = NO_SCAN
    private var lastInvalidationElapsedMs: Long = NO_SCAN
    private var lastResolvedWifiLocationElapsedMs: Long = NO_SCAN

    // Bounded wake-lease state
    private var wakeHeld = false
    private var wakeCycleStartElapsedMs = NO_SCAN
    private var wakeHardDeadlineElapsedMs = NO_SCAN
    private var nextAsyncToken = 1L
    private var inScanDispatch = false
    private val inFlightWork = LinkedHashMap<Long, AsyncWorkOp>()

    // Diagnostic metrics
    private var activeWifiScans = 0
    private var passiveWifiReuses = 0
    private var passivePushSatisfied = 0
    private var alarmWakeups = 0
    private var wakeAcquires = 0
    private var wakeReleases = 0
    private var wakeTimeouts = 0

    val hasActiveDemand: Boolean
        get() = synchronized(lock) { !isShutdown && demand.hasActiveRequest }

    val isWakeHeld: Boolean
        get() = synchronized(lock) { wakeHeld }

    val isMotionArmed: Boolean
        get() = synchronized(lock) { motionArmed }

    val nextScheduledAlarmElapsedMs: Long?
        get() = synchronized(lock) { scheduledAlarmAtElapsedMs }

    val effectiveHighPowerIntervalMillis: Long
        get() = synchronized(lock) { computeEffectiveIntervals().first }

    val effectiveLowPowerIntervalMillis: Long
        get() = synchronized(lock) { computeEffectiveIntervals().second }

    val effectiveIntervalMillis: Long
        get() = synchronized(lock) {
            val (high, low) = computeEffectiveIntervals()
            min(high, low)
        }

    val lastHighPowerScanRealtimeMs: Long
        get() = synchronized(lock) { if (lastHighPowerScanElapsedMs == NO_SCAN) 0L else lastHighPowerScanElapsedMs }

    val lastLowPowerScanRealtimeMs: Long
        get() = synchronized(lock) { if (lastLowPowerScanElapsedMs == NO_SCAN) 0L else lastLowPowerScanElapsedMs }

    fun metrics(): Metrics = synchronized(lock) {
        Metrics(
            activeWifiScans = activeWifiScans,
            passiveWifiReuses = passiveWifiReuses,
            passivePushSatisfied = passivePushSatisfied,
            alarmWakeups = alarmWakeups,
            wakeAcquires = wakeAcquires,
            wakeReleases = wakeReleases,
            wakeTimeouts = wakeTimeouts,
        )
    }

    fun updateDemand(
        newDemand: ScanDemand,
        forceNow: Boolean = false,
        forceLowPower: Boolean = true,
    ) = synchronized(lock) {
        if (isShutdown) return@synchronized
        val normalizedHigh = normalizeInterval(newDemand.highPowerIntervalMillis)
        val rawLow = normalizeInterval(newDemand.lowPowerIntervalMillis)
        val normalizedLow = if (normalizedHigh <= rawLow) Long.MAX_VALUE else rawLow
        demand = ScanDemand(
            highPowerIntervalMillis = normalizedHigh,
            lowPowerIntervalMillis = normalizedLow,
            hasBypass = newDemand.hasBypass,
            geofencesOnly = newDemand.geofencesOnly,
        )

        if (!demand.geofencesOnly) clearStationaryState()
        if (!demand.hasActiveRequest) {
            cancelScheduledAlarm()
            disarmMotion(resetFailed = true)
            clearStationaryState()
            releaseWakeLease(timedOut = false)
            return@synchronized
        }

        val now = clock.elapsedRealtimeMs()
        if (forceNow) {
            val scanLowPower = when {
                !forceLowPower && normalizedHigh != Long.MAX_VALUE -> false
                normalizedLow != Long.MAX_VALUE -> true
                normalizedHigh != Long.MAX_VALUE -> false
                else -> true
            }
            triggerScanCycle(lowPower = scanLowPower, now = now)
        } else {
            evaluateSchedule(now)
        }
    }

    fun onPowerEnvironmentChanged(newEnvironment: PowerEnvironment) = synchronized(lock) {
        if (isShutdown) return@synchronized
        val prev = powerEnvironment
        powerEnvironment = newEnvironment
        val now = clock.elapsedRealtimeMs()

        if (!prev.screenOn && newEnvironment.screenOn) {
            clearStationaryState()
            disarmMotion(resetFailed = true)
        } else if (prev.screenOn && !newEnvironment.screenOn) {
            // Start a clean stationary observation window when the screen turns off.
            stationary = false
            stationaryWifiAnchor = null
            stationaryConnectedBssid = null
            stationaryLocationAnchor = null
            stationaryAnchorElapsedMs = NO_SCAN
            stableObservationCount = 0
            lastStableObservationElapsedMs = NO_SCAN
        }

        if (prev.deviceIdle && !newEnvironment.deviceIdle) {
            // Exiting Doze: re-evaluate immediately so overdue scans catch up.
            motionArmFailed = false
        }

        if (demand.hasActiveRequest) {
            evaluateSchedule(now)
        } else {
            syncMotionSensor()
        }
    }

    fun onSignificantMotion() = synchronized(lock) {
        if (isShutdown) return@synchronized
        val now = clock.elapsedRealtimeMs()
        motionArmed = false
        motionArmFailed = false
        lastInvalidationElapsedMs = max(lastInvalidationElapsedMs, now)
        clearStationaryState()
        if (demand.hasActiveRequest) {
            evaluateSchedule(now)
        }
    }

    fun onNetworkChanged(connectedBssid: String? = null, force: Boolean = false) = synchronized(lock) {
        if (isShutdown) return@synchronized
        val normalizedBssid = connectedBssid?.lowercase()?.takeIf { it.isNotBlank() && it != INVALID_BSSID }
        if (!force && hasKnownConnectedBssid && normalizedBssid == lastKnownConnectedBssid) {
            return@synchronized
        }
        hasKnownConnectedBssid = true
        lastKnownConnectedBssid = normalizedBssid
        val now = clock.elapsedRealtimeMs()
        lastInvalidationElapsedMs = max(lastInvalidationElapsedMs, now)
        val wasStationary = stationary
        clearStationaryState()
        if (demand.hasActiveRequest && (wasStationary || powerEnvironment.deviceIdle)) {
            evaluateSchedule(now)
        }
    }

    /**
     * Records a Wi-Fi scan observation (passive push or active scan result).
     * Returns `true` if this observation broke stationary state (indicating movement/network change)
     * so callers can bypass age throttling and resolve location immediately.
     */
    fun onWifiObservation(
        wifis: List<WifiDetails>,
        passive: Boolean,
        connectedBssid: String? = null,
    ): Boolean = synchronized(lock) {
        if (isShutdown || wifis.isEmpty()) return@synchronized false
        val now = clock.elapsedRealtimeMs()
        val selection = selectFreshWifiDetails(
            candidates = wifis,
            nowElapsedMs = now,
            maxAgeMs = MAX_CACHEABLE_WIFI_AGE_MS,
            minAllowedElapsedMs = NO_SCAN,
            isUsable = isWifiUsable,
        ) ?: return@synchronized false

        val normalizedConnected = connectedBssid?.lowercase()?.takeIf { it.isNotBlank() && it != INVALID_BSSID }
        if (normalizedConnected != null) {
            hasKnownConnectedBssid = true
            lastKnownConnectedBssid = normalizedConnected
        }

        if (selection.newestElapsedMs >= latestPassiveWifiElapsedMs) {
            latestPassiveWifiDetails = selection.details
            latestPassiveWifiElapsedMs = selection.newestElapsedMs
        }
        if (!passive) {
            lastConsumedWifiElapsedMs = max(lastConsumedWifiElapsedMs, selection.newestElapsedMs)
        }

        val exitedStationary = updateStationaryFromWifi(
            bssids = selection.bssids,
            obsElapsedMs = selection.newestElapsedMs,
            connectedBssid = normalizedConnected,
            now = now,
        )
        if (exitedStationary) {
            // Older passive scans are stale, while this observation reflects the new position.
            lastInvalidationElapsedMs = max(lastInvalidationElapsedMs, selection.newestElapsedMs)
            if (demand.hasActiveRequest) {
                // Pull the next alarm in to the normal (non-stationary) interval without
                // double-triggering an active scan while the caller processes this observation.
                scheduleNextAlarmOnly(now)
            }
        }
        return@synchronized exitedStationary
    }

    fun onCellObservation(cellIds: Set<String>): Boolean = synchronized(lock) {
        if (isShutdown || cellIds.isEmpty()) return@synchronized false
        val now = clock.elapsedRealtimeMs()
        val prev = stationaryCellAnchor
        stationaryCellAnchor = cellIds
        if (!powerEnvironment.screenOn && stationary && prev != null && prev.intersect(cellIds).isEmpty()) {
            lastInvalidationElapsedMs = max(lastInvalidationElapsedMs, now)
            clearStationaryState()
            if (demand.hasActiveRequest) {
                evaluateSchedule(now)
            }
            return@synchronized true
        }
        return@synchronized false
    }

    fun onWifiLocationResolved(
        scanElapsedMs: Long,
        location: LocationSample,
        fromPassivePush: Boolean,
    ) = synchronized(lock) {
        if (isShutdown) return@synchronized
        val now = clock.elapsedRealtimeMs()
        if (scanElapsedMs > 0L) {
            lastResolvedWifiLocationElapsedMs = max(lastResolvedWifiLocationElapsedMs, scanElapsedMs)
            lastConsumedWifiElapsedMs = max(lastConsumedWifiElapsedMs, scanElapsedMs)
        }
        val exitedStationary = updateStationaryFromLocation(location, now)
        if (fromPassivePush && callbacks.isWifiScanEnabled() && demand.hasActiveRequest && scanElapsedMs > 0L) {
            val prevLow = lastLowPowerScanElapsedMs
            val prevHigh = lastHighPowerScanElapsedMs
            lastLowPowerScanElapsedMs = max(lastLowPowerScanElapsedMs, scanElapsedMs)
            if (demand.highPowerIntervalMillis != Long.MAX_VALUE &&
                location.accuracyMeters <= PASSIVE_HIGH_POWER_ACCURACY_M
            ) {
                lastHighPowerScanElapsedMs = max(lastHighPowerScanElapsedMs, scanElapsedMs)
            }
            if (lastLowPowerScanElapsedMs != prevLow || lastHighPowerScanElapsedMs != prevHigh) {
                passivePushSatisfied++
            }
            scheduleNextAlarmOnly(now)
        } else if (exitedStationary && demand.hasActiveRequest) {
            evaluateSchedule(now)
        }
    }

    fun onWifiLocationFailed(scanElapsedMs: Long) = synchronized(lock) {
        if (isShutdown || scanElapsedMs <= 0L) return@synchronized
        lastFailedWifiElapsedMs = max(lastFailedWifiElapsedMs, scanElapsedMs)
    }

    fun onLocationResolved(location: LocationSample) = synchronized(lock) {
        if (isShutdown) return@synchronized
        val now = clock.elapsedRealtimeMs()
        val exitedStationary = updateStationaryFromLocation(location, now)
        if (exitedStationary && demand.hasActiveRequest) {
            evaluateSchedule(now)
        }
    }

    fun onAlarmFired() = synchronized(lock) {
        if (isShutdown) return@synchronized
        val now = clock.elapsedRealtimeMs()
        val expectedAt = scheduledAlarmAtElapsedMs
        val expectedLowPower = scheduledAlarmLowPower
        scheduledAlarmAtElapsedMs = null

        if (!demand.hasActiveRequest) {
            disarmMotion(resetFailed = false)
            releaseWakeLease(timedOut = false)
            return@synchronized
        }

        alarmWakeups++
        val (effHigh, effLow) = computeEffectiveIntervals()
        val nextHighAt = nextDueElapsedMs(lastHighPowerScanElapsedMs, effHigh, now)
        val nextLowAt = nextDueElapsedMs(lastLowPowerScanElapsedMs, effLow, now)

        val highDue = effHigh != Long.MAX_VALUE && nextHighAt <= now + EARLY_ALARM_TOLERANCE_MS
        val lowDue = effLow != Long.MAX_VALUE && nextLowAt <= now + EARLY_ALARM_TOLERANCE_MS
        val expectedDue = expectedAt != null && expectedAt <= now + EARLY_ALARM_TOLERANCE_MS

        when {
            highDue -> triggerScanCycle(lowPower = false, now = now)
            lowDue -> triggerScanCycle(lowPower = true, now = now)
            expectedDue -> triggerScanCycle(lowPower = expectedLowPower, now = now)
            else -> scheduleNextAlarmOnly(now)
        }
    }

    fun beginAsyncWork(
        kind: AsyncWorkKind,
        timeoutMs: Long = defaultTimeoutFor(kind),
    ): Long = synchronized(lock) {
        if (isShutdown || !demand.hasActiveRequest) return@synchronized NO_TOKEN
        val now = clock.elapsedRealtimeMs()
        if (!wakeHeld) {
            acquireWakeCycle(now)
        }
        val cappedDeadline = min(safeAdd(now, timeoutMs.coerceAtLeast(1L)), wakeHardDeadlineElapsedMs)
        if (cappedDeadline <= now) {
            releaseWakeLease(timedOut = true)
            return@synchronized NO_TOKEN
        }
        val token = nextAsyncToken++
        inFlightWork[token] = AsyncWorkOp(token, kind, cappedDeadline)
        scheduleWakeTimeoutLocked(now)
        return@synchronized token
    }

    fun finishAsyncWork(token: Long) = synchronized(lock) {
        if (token == NO_TOKEN) return@synchronized
        val removed = inFlightWork.remove(token) ?: return@synchronized
        if (inFlightWork.isEmpty() && !inScanDispatch) {
            releaseWakeLease(timedOut = false)
        } else if (wakeHeld && removed.deadlineElapsedMs != Long.MAX_VALUE) {
            scheduleWakeTimeoutLocked(clock.elapsedRealtimeMs())
        }
    }

    fun cancelAsyncWork(kind: AsyncWorkKind) = synchronized(lock) {
        val iterator = inFlightWork.values.iterator()
        var removedAny = false
        while (iterator.hasNext()) {
            if (iterator.next().kind == kind) {
                iterator.remove()
                removedAny = true
            }
        }
        if (removedAny) {
            if (inFlightWork.isEmpty() && !inScanDispatch) {
                releaseWakeLease(timedOut = false)
            } else if (wakeHeld) {
                scheduleWakeTimeoutLocked(clock.elapsedRealtimeMs())
            }
        }
    }

    fun onWakeTimeout() = synchronized(lock) {
        if (isShutdown || !wakeHeld) return@synchronized
        val now = clock.elapsedRealtimeMs()
        var expiredAny = false
        val iterator = inFlightWork.values.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().deadlineElapsedMs <= now) {
                iterator.remove()
                expiredAny = true
            }
        }
        if (now >= wakeHardDeadlineElapsedMs || (inFlightWork.isEmpty() && !inScanDispatch)) {
            releaseWakeLease(timedOut = now >= wakeHardDeadlineElapsedMs || expiredAny)
        } else {
            scheduleWakeTimeoutLocked(now)
        }
    }

    fun shutdown() = synchronized(lock) {
        if (isShutdown) return@synchronized
        isShutdown = true
        demand = ScanDemand()
        cancelScheduledAlarm()
        disarmMotion(resetFailed = true)
        clearStationaryState()
        releaseWakeLease(timedOut = false)
    }

    fun dumpSummary(): String = synchronized(lock) {
        val (effHigh, effLow) = computeEffectiveIntervals()
        "Scheduler: stationary=$stationary screenOn=${powerEnvironment.screenOn} deviceIdle=${powerEnvironment.deviceIdle} " +
            "motionArmed=$motionArmed wakeHeld=$wakeHeld inFlight=${inFlightWork.size} " +
            "effHigh=${if (effHigh == Long.MAX_VALUE) "off" else "${effHigh}ms"} " +
            "effLow=${if (effLow == Long.MAX_VALUE) "off" else "${effLow}ms"} " +
            "nextAlarm=${scheduledAlarmAtElapsedMs ?: "none"} " +
            "wifiActive=$activeWifiScans wifiPassiveReuse=$passiveWifiReuses passivePushSatisfied=$passivePushSatisfied " +
            "alarms=$alarmWakeups wakeAcquires=$wakeAcquires wakeReleases=$wakeReleases wakeTimeouts=$wakeTimeouts"
    }

    private fun evaluateSchedule(now: Long) {
        if (!demand.hasActiveRequest) {
            cancelScheduledAlarm()
            disarmMotion(resetFailed = true)
            return
        }
        val (effHigh, effLow) = computeEffectiveIntervals()
        val nextHighAt = nextDueElapsedMs(lastHighPowerScanElapsedMs, effHigh, now)
        val nextLowAt = nextDueElapsedMs(lastLowPowerScanElapsedMs, effLow, now)
        when {
            effHigh != Long.MAX_VALUE && nextHighAt <= now -> triggerScanCycle(lowPower = false, now = now)
            effLow != Long.MAX_VALUE && nextLowAt <= now -> triggerScanCycle(lowPower = true, now = now)
            else -> scheduleNextAlarmOnly(now)
        }
    }

    private fun triggerScanCycle(lowPower: Boolean, now: Long) {
        // Re-anchor scan timestamps before invoking callbacks so synchronous callbacks cannot loop.
        if (!lowPower) {
            lastHighPowerScanElapsedMs = now
        }
        lastLowPowerScanElapsedMs = now

        acquireWakeCycle(now)

        val effectiveInterval = effectiveIntervalFor(lowPower)
        val maxReusableAgeMs = maxPassiveWifiAgeMs(lowPower, effectiveInterval)
        val wifiEnabled = callbacks.isWifiScanEnabled()
        val reusable = if (wifiEnabled) findReusablePassiveWifi(now, maxReusableAgeMs) else null

        val plan = if (!wifiEnabled) {
            ScanPlan(lowPower = lowPower, wifiAction = WifiScanAction.DISABLED, runCellScan = true)
        } else if (reusable != null) {
            lastConsumedWifiElapsedMs = max(lastConsumedWifiElapsedMs, reusable.newestElapsedMs)
            passiveWifiReuses++
            val wifiLocationRecent = lastResolvedWifiLocationElapsedMs != NO_SCAN &&
                now - lastResolvedWifiLocationElapsedMs <= max(effectiveInterval * 2L, CELL_SKIP_WIFI_FRESH_MS)
            val runCell = !wifiLocationRecent || (!lowPower && !stationary && !powerEnvironment.deviceIdle)
            ScanPlan(
                lowPower = lowPower,
                wifiAction = WifiScanAction.REUSE_PASSIVE,
                reusableWifiDetails = reusable.details,
                reusableWifiElapsedMs = reusable.newestElapsedMs,
                runCellScan = runCell,
            )
        } else {
            activeWifiScans++
            ScanPlan(
                lowPower = lowPower,
                wifiAction = WifiScanAction.ACTIVE_SCAN,
                runCellScan = true,
            )
        }

        inScanDispatch = true
        try {
            callbacks.executeScan(plan)
        } finally {
            inScanDispatch = false
        }

        if (isShutdown || !demand.hasActiveRequest) {
            releaseWakeLease(timedOut = false)
            return
        }

        scheduleNextAlarmOnly(now)

        if (inFlightWork.isEmpty()) {
            releaseWakeLease(timedOut = false)
        } else {
            scheduleWakeTimeoutLocked(now)
        }
    }

    private fun scheduleNextAlarmOnly(now: Long) {
        syncMotionSensor()
        if (!demand.hasActiveRequest) {
            cancelScheduledAlarm()
            return
        }

        val (effHigh, effLow) = computeEffectiveIntervals()
        val nextHighAt = nextDueElapsedMs(lastHighPowerScanElapsedMs, effHigh, now)
        val nextLowAt = nextDueElapsedMs(lastLowPowerScanElapsedMs, effLow, now)

        val targetAt: Long
        val targetLowPower: Boolean
        val targetInterval: Long
        if (effLow != Long.MAX_VALUE && nextLowAt < nextHighAt) {
            targetAt = max(nextLowAt, now + MIN_RESCHEDULE_DELAY_MS)
            targetLowPower = true
            targetInterval = effLow
        } else if (effHigh != Long.MAX_VALUE) {
            targetAt = max(nextHighAt, now + MIN_RESCHEDULE_DELAY_MS)
            targetLowPower = false
            targetInterval = effHigh
        } else {
            cancelScheduledAlarm()
            return
        }

        val windowMs = computeCoalescingWindowMs(targetInterval, targetLowPower)
        val existingAt = scheduledAlarmAtElapsedMs
        if (existingAt != null &&
            scheduledAlarmLowPower == targetLowPower &&
            existingAt > now
        ) {
            val slack = min(windowMs, ALARM_DEDUP_MAX_SLACK_MS)
            if (targetAt >= existingAt - ALARM_DEDUP_EARLIER_SLACK_MS && targetAt <= existingAt + slack) {
                return
            }
        }

        alarmScheduler.scheduleWakeup(targetAt, windowMs, targetLowPower)
        scheduledAlarmAtElapsedMs = targetAt
        scheduledAlarmWindowMs = windowMs
        scheduledAlarmLowPower = targetLowPower
    }

    private fun findReusablePassiveWifi(now: Long, maxAgeMs: Long): FreshWifiSelection? {
        if (maxAgeMs <= 0L) return null
        val minAllowed = maxOf(
            lastInvalidationElapsedMs,
            if (lastConsumedWifiElapsedMs == NO_SCAN) NO_SCAN else lastConsumedWifiElapsedMs + 1L,
            if (lastFailedWifiElapsedMs == NO_SCAN) NO_SCAN else lastFailedWifiElapsedMs + 1L,
        )

        val fromPush = if (latestPassiveWifiDetails.isNotEmpty()) {
            selectFreshWifiDetails(
                candidates = latestPassiveWifiDetails,
                nowElapsedMs = now,
                maxAgeMs = maxAgeMs,
                minAllowedElapsedMs = minAllowed,
                isUsable = isWifiUsable,
            )
        } else {
            null
        }

        val cachedRaw = callbacks.readCachedWifiResults()
        val fromCache = if (cachedRaw.isNotEmpty()) {
            selectFreshWifiDetails(
                candidates = cachedRaw,
                nowElapsedMs = now,
                maxAgeMs = maxAgeMs,
                minAllowedElapsedMs = minAllowed,
                isUsable = isWifiUsable,
            )
        } else {
            null
        }

        return when {
            fromPush == null -> fromCache
            fromCache == null -> fromPush
            fromCache.newestElapsedMs > fromPush.newestElapsedMs -> fromCache
            else -> fromPush
        }
    }

    private fun maxPassiveWifiAgeMs(lowPower: Boolean, effectiveIntervalMs: Long): Long {
        if (effectiveIntervalMs == Long.MAX_VALUE) return 0L
        val cap = when {
            powerEnvironment.deviceIdle || (!powerEnvironment.screenOn && stationary) -> STATIONARY_PASSIVE_REUSE_MAX_AGE_MS
            lowPower -> LOW_POWER_PASSIVE_REUSE_MAX_AGE_MS
            else -> ACTIVE_PASSIVE_REUSE_MAX_AGE_MS
        }
        return min(effectiveIntervalMs / 2L, cap)
    }

    private fun computeEffectiveIntervals(): Pair<Long, Long> {
        val reqHigh = demand.highPowerIntervalMillis
        val reqLow = demand.lowPowerIntervalMillis
        val floorMs = when {
            demand.hasBypass -> 0L
            powerEnvironment.deviceIdle -> DOZE_MIN_SCAN_INTERVAL_MS
            !powerEnvironment.screenOn && stationary && motionArmed && demand.geofencesOnly -> STATIONARY_MIN_SCAN_INTERVAL_MS
            else -> 0L
        }
        val effHigh = if (reqHigh == Long.MAX_VALUE) Long.MAX_VALUE else max(reqHigh, floorMs)
        var effLow = if (reqLow == Long.MAX_VALUE) Long.MAX_VALUE else max(reqLow, floorMs)
        if (effHigh <= effLow) effLow = Long.MAX_VALUE
        return effHigh to effLow
    }

    private fun effectiveIntervalFor(lowPower: Boolean): Long {
        val (effHigh, effLow) = computeEffectiveIntervals()
        return if (lowPower && effLow != Long.MAX_VALUE) effLow else min(effHigh, effLow)
    }

    private fun computeCoalescingWindowMs(intervalMs: Long, lowPower: Boolean): Long = when {
        powerEnvironment.deviceIdle || (!powerEnvironment.screenOn && stationary) ->
            (intervalMs / 3L).coerceIn(5_000L, 60_000L)
        lowPower ->
            (intervalMs / 4L).coerceIn(2_000L, 30_000L)
        else ->
            (intervalMs / 5L).coerceIn(1_000L, 15_000L)
    }

    private fun updateStationaryFromWifi(
        bssids: Set<String>,
        obsElapsedMs: Long,
        connectedBssid: String?,
        now: Long,
    ): Boolean {
        if (!demand.geofencesOnly || powerEnvironment.screenOn || bssids.isEmpty()) {
            return false
        }
        val anchor = stationaryWifiAnchor
        if (anchor == null) {
            stationaryWifiAnchor = bssids
            stationaryConnectedBssid = connectedBssid
            stationaryAnchorElapsedMs = obsElapsedMs
            stableObservationCount = 0
            lastStableObservationElapsedMs = obsElapsedMs
            return false
        }

        val overlap = jaccardOverlap(anchor, bssids)
        val connectedChanged = stationaryConnectedBssid != null &&
            connectedBssid != stationaryConnectedBssid

        if (connectedChanged || overlap < STATIONARY_EXIT_OVERLAP) {
            val wasStationary = stationary
            stationary = false
            stationaryWifiAnchor = bssids
            stationaryConnectedBssid = connectedBssid
            stationaryLocationAnchor = null
            stationaryAnchorElapsedMs = obsElapsedMs
            stableObservationCount = 0
            lastStableObservationElapsedMs = obsElapsedMs
            if (wasStationary) {
                disarmMotion(resetFailed = false)
            }
            return wasStationary
        }

        val matchesAnchor = overlap >= STATIONARY_MATCH_OVERLAP ||
            (connectedBssid != null && connectedBssid == stationaryConnectedBssid && overlap >= STATIONARY_CONNECTED_OVERLAP)
        if (matchesAnchor && obsElapsedMs - lastStableObservationElapsedMs >= STATIONARY_SAMPLE_STEP_MS) {
            stableObservationCount++
            lastStableObservationElapsedMs = obsElapsedMs
            if (stationaryConnectedBssid == null && connectedBssid != null) {
                stationaryConnectedBssid = connectedBssid
            }
            if (!stationary &&
                stableObservationCount >= STATIONARY_CONFIRM_COUNT &&
                obsElapsedMs - stationaryAnchorElapsedMs >= STATIONARY_MIN_DWELL_MS
            ) {
                stationary = true
                if (demand.hasActiveRequest) {
                    scheduleNextAlarmOnly(now)
                }
            }
        }
        return false
    }

    private fun updateStationaryFromLocation(location: LocationSample, now: Long): Boolean {
        if (!demand.geofencesOnly || powerEnvironment.screenOn) return false
        val anchor = stationaryLocationAnchor
        if (anchor == null) {
            stationaryLocationAnchor = location
            if (stationaryAnchorElapsedMs == NO_SCAN) {
                stationaryAnchorElapsedMs = location.elapsedRealtimeMs
                lastStableObservationElapsedMs = location.elapsedRealtimeMs
            }
            return false
        }
        val movedMeters = distanceMeters(anchor.latitude, anchor.longitude, location.latitude, location.longitude)
        val exitThreshold = max(STATIONARY_EXIT_DISTANCE_M, anchor.accuracyMeters + location.accuracyMeters)
        if (movedMeters > exitThreshold) {
            val wasStationary = stationary
            clearStationaryState()
            stationaryLocationAnchor = location
            stationaryAnchorElapsedMs = location.elapsedRealtimeMs
            lastStableObservationElapsedMs = location.elapsedRealtimeMs
            if (wasStationary) {
                lastInvalidationElapsedMs = max(lastInvalidationElapsedMs, location.elapsedRealtimeMs)
            }
            return wasStationary
        }
        if (stationaryWifiAnchor == null &&
            movedMeters <= STATIONARY_LOCATION_RADIUS_M &&
            location.elapsedRealtimeMs - lastStableObservationElapsedMs >= STATIONARY_SAMPLE_STEP_MS
        ) {
            stableObservationCount++
            lastStableObservationElapsedMs = location.elapsedRealtimeMs
            if (!stationary &&
                stableObservationCount >= STATIONARY_CONFIRM_COUNT &&
                location.elapsedRealtimeMs - stationaryAnchorElapsedMs >= STATIONARY_MIN_DWELL_MS
            ) {
                stationary = true
                if (demand.hasActiveRequest) {
                    scheduleNextAlarmOnly(now)
                }
            }
        }
        return false
    }

    private fun clearStationaryState() {
        stationary = false
        stationaryWifiAnchor = null
        stationaryConnectedBssid = null
        stationaryLocationAnchor = null
        stationaryAnchorElapsedMs = NO_SCAN
        stableObservationCount = 0
        lastStableObservationElapsedMs = NO_SCAN
    }

    private fun syncMotionSensor() {
        val shouldArm = !isShutdown &&
            demand.hasActiveRequest &&
            !demand.hasBypass &&
            !powerEnvironment.screenOn &&
            (stationary || powerEnvironment.deviceIdle)
        if (shouldArm) {
            if (!motionArmed && !motionArmFailed) {
                if (motionMonitor.isAvailable()) {
                    val armed = motionMonitor.arm()
                    motionArmed = armed
                    if (!armed) motionArmFailed = true
                } else {
                    motionArmFailed = true
                }
            }
        } else {
            disarmMotion(resetFailed = true)
        }
    }

    private fun disarmMotion(resetFailed: Boolean) {
        if (motionArmed) {
            motionMonitor.cancel()
            motionArmed = false
        }
        if (resetFailed) {
            motionArmFailed = false
        }
    }

    private fun cancelScheduledAlarm() {
        if (scheduledAlarmAtElapsedMs != null) {
            scheduledAlarmAtElapsedMs = null
            scheduledAlarmWindowMs = 0L
        }
        alarmScheduler.cancel()
    }

    private fun acquireWakeCycle(now: Long) {
        if (wakeHeld) return
        wakeHeld = true
        wakeCycleStartElapsedMs = now
        wakeHardDeadlineElapsedMs = safeAdd(now, MAX_WAKE_DURATION_MS)
        wakeAcquires++
        wakeController.acquire(MAX_WAKE_DURATION_MS)
        scheduleWakeTimeoutLocked(now)
    }

    private fun scheduleWakeTimeoutLocked(now: Long) {
        if (!wakeHeld) {
            callbacks.cancelWakeTimeout()
            return
        }
        val earliestOpDeadline = inFlightWork.values.minOfOrNull { it.deadlineElapsedMs }
        val nextDeadline = if (earliestOpDeadline != null) {
            min(earliestOpDeadline, wakeHardDeadlineElapsedMs)
        } else {
            wakeHardDeadlineElapsedMs
        }
        val delayMs = (nextDeadline - now).coerceAtLeast(1L)
        callbacks.scheduleWakeTimeout(delayMs)
    }

    private fun releaseWakeLease(timedOut: Boolean) {
        inFlightWork.clear()
        callbacks.cancelWakeTimeout()
        if (!wakeHeld) return
        wakeHeld = false
        wakeCycleStartElapsedMs = NO_SCAN
        wakeHardDeadlineElapsedMs = NO_SCAN
        if (timedOut) wakeTimeouts++
        wakeReleases++
        wakeController.release()
    }

    companion object {
        const val NO_SCAN = Long.MIN_VALUE
        const val NO_TOKEN = 0L

        const val MIN_SCAN_INTERVAL_MS = 1_000L
        const val MIN_RESCHEDULE_DELAY_MS = 1_000L
        const val EARLY_ALARM_TOLERANCE_MS = 2_000L
        const val ALARM_DEDUP_EARLIER_SLACK_MS = 1_000L
        const val ALARM_DEDUP_MAX_SLACK_MS = 5_000L

        const val MAX_WAKE_DURATION_MS = 15_000L
        const val WIFI_SCAN_TIMEOUT_MS = 8_000L
        const val CELL_SCAN_TIMEOUT_MS = 6_000L
        const val LOOKUP_TIMEOUT_MS = 8_000L
        const val DEBOUNCE_WAKE_TIMEOUT_MS = 6_000L

        const val STATIONARY_MIN_SCAN_INTERVAL_MS = 180_000L
        const val DOZE_MIN_SCAN_INTERVAL_MS = 900_000L
        const val STATIONARY_SAMPLE_STEP_MS = 20_000L
        const val STATIONARY_MIN_DWELL_MS = 60_000L
        const val STATIONARY_CONFIRM_COUNT = 2
        const val STATIONARY_MATCH_OVERLAP = 0.50
        const val STATIONARY_CONNECTED_OVERLAP = 0.35
        const val STATIONARY_EXIT_OVERLAP = 0.35
        const val STATIONARY_LOCATION_RADIUS_M = 50f
        const val STATIONARY_EXIT_DISTANCE_M = 100f

        const val ACTIVE_PASSIVE_REUSE_MAX_AGE_MS = 15_000L
        const val LOW_POWER_PASSIVE_REUSE_MAX_AGE_MS = 30_000L
        const val STATIONARY_PASSIVE_REUSE_MAX_AGE_MS = 60_000L
        const val MAX_CACHEABLE_WIFI_AGE_MS = 120_000L
        const val CLOCK_SKEW_TOLERANCE_MS = 5_000L
        const val PASSIVE_HIGH_POWER_ACCURACY_M = 100f
        const val CELL_SKIP_WIFI_FRESH_MS = 120_000L

        private const val INVALID_BSSID = "02:00:00:00:00:00"

        fun defaultTimeoutFor(kind: AsyncWorkKind): Long = when (kind) {
            AsyncWorkKind.WIFI_SCAN -> WIFI_SCAN_TIMEOUT_MS
            AsyncWorkKind.CELL_SCAN -> CELL_SCAN_TIMEOUT_MS
            AsyncWorkKind.WIFI_LOOKUP -> LOOKUP_TIMEOUT_MS
            AsyncWorkKind.CELL_LOOKUP -> LOOKUP_TIMEOUT_MS
            AsyncWorkKind.DEBOUNCE -> DEBOUNCE_WAKE_TIMEOUT_MS
        }

        fun defaultIsWifiUsable(wifi: WifiDetails): Boolean {
            val ssid = wifi.ssid
            return ssid != "" && ssid?.endsWith("_nomap") != true && wifi.macAddress.isNotBlank()
        }

        fun selectFreshWifiDetails(
            candidates: List<WifiDetails>,
            nowElapsedMs: Long,
            maxAgeMs: Long,
            minAllowedElapsedMs: Long = NO_SCAN,
            isUsable: (WifiDetails) -> Boolean = ::defaultIsWifiUsable,
        ): FreshWifiSelection? {
            if (candidates.isEmpty() || maxAgeMs < 0L) return null
            val fresh = ArrayList<WifiDetails>(candidates.size)
            val bssids = LinkedHashSet<String>()
            var newest = NO_SCAN
            for (wifi in candidates) {
                if (!isUsable(wifi)) continue
                val elapsed = wifi.elapsedRealtimeMillis ?: continue
                if (elapsed <= 0L) continue
                if (elapsed > nowElapsedMs + CLOCK_SKEW_TOLERANCE_MS) continue
                if (minAllowedElapsedMs != NO_SCAN && elapsed < minAllowedElapsedMs) continue
                val ageMs = nowElapsedMs - elapsed
                if (ageMs > maxAgeMs) continue
                fresh.add(wifi)
                bssids.add(wifi.macAddress.lowercase().replace(":", ""))
                if (elapsed > newest) newest = elapsed
            }
            if (fresh.isEmpty() || newest == NO_SCAN) return null
            return FreshWifiSelection(details = fresh, newestElapsedMs = newest, bssids = bssids)
        }

        fun jaccardOverlap(a: Set<String>, b: Set<String>): Double {
            if (a.isEmpty() && b.isEmpty()) return 1.0
            if (a.isEmpty() || b.isEmpty()) return 0.0
            var intersection = 0
            for (item in a) {
                if (item in b) intersection++
            }
            val union = a.size + b.size - intersection
            return if (union <= 0) 0.0 else intersection.toDouble() / union.toDouble()
        }

        fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
            val earthRadiusM = 6_371_000.0
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1)
            val sinLat = sin(dLat / 2.0)
            val sinLon = sin(dLon / 2.0)
            val a = sinLat * sinLat + cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sinLon * sinLon
            return (2.0 * earthRadiusM * asin(min(1.0, sqrt(a)))).toFloat()
        }

        private fun normalizeInterval(intervalMillis: Long): Long = when {
            intervalMillis == Long.MAX_VALUE -> Long.MAX_VALUE
            intervalMillis < MIN_SCAN_INTERVAL_MS -> MIN_SCAN_INTERVAL_MS
            else -> intervalMillis
        }

        private fun nextDueElapsedMs(lastScanElapsedMs: Long, intervalMs: Long, now: Long): Long {
            if (intervalMs == Long.MAX_VALUE) return Long.MAX_VALUE
            if (lastScanElapsedMs == NO_SCAN) return now
            return safeAdd(lastScanElapsedMs, intervalMs)
        }

        private fun safeAdd(a: Long, b: Long): Long {
            if (a == Long.MAX_VALUE || b == Long.MAX_VALUE) return Long.MAX_VALUE
            val sum = a + b
            return if (a > 0 && b > 0 && sum < 0) Long.MAX_VALUE else sum
        }
    }
}
