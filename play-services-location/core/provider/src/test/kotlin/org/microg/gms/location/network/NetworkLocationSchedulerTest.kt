/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.location.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.microg.gms.location.network.NetworkLocationScheduler.AsyncWorkKind
import org.microg.gms.location.network.NetworkLocationScheduler.LocationSample
import org.microg.gms.location.network.NetworkLocationScheduler.PowerEnvironment
import org.microg.gms.location.network.NetworkLocationScheduler.ScanDemand
import org.microg.gms.location.network.NetworkLocationScheduler.ScanPlan
import org.microg.gms.location.network.NetworkLocationScheduler.WifiScanAction
import org.microg.gms.location.network.wifi.WifiDetails

class NetworkLocationSchedulerTest {

    private data class RecordedScan(
        val elapsedMs: Long,
        val uptimeMs: Long,
        val plan: ScanPlan,
    )

    private data class ScheduledAlarm(
        val scheduledAtElapsedMs: Long,
        val triggerAtElapsedMs: Long,
        val windowMs: Long,
        val lowPower: Boolean,
    )

    /**
     * Deterministic fake-clock harness with separate elapsedRealtime and uptimeMillis clocks:
     * - During [deepSleep], elapsedRealtime advances while uptimeMillis freezes (modeling AP deep suspend),
     *   except during brief periods while a wake lock is held (when both clocks advance until the wake
     *   lock is released or times out).
     * - During [advanceAwake], both elapsedRealtime and uptimeMillis advance together.
     */
    private class FakeDeepSleepHarness(
        startElapsedMs: Long = 10_000L,
        var motionAvailable: Boolean = true,
        var motionArmSuccess: Boolean = true,
    ) {
        var elapsedMs: Long = startElapsedMs
            private set
        var uptimeMs: Long = startElapsedMs
            private set

        var wifiEnabled = true
        var cachedWifiResults: List<WifiDetails> = emptyList()
        var onExecuteScan: ((ScanPlan) -> Unit)? = null

        val executedScans = mutableListOf<RecordedScan>()
        val alarmHistory = mutableListOf<ScheduledAlarm>()
        var alarmCancelCount = 0
            private set

        var activeAlarmTriggerAtElapsedMs: Long? = null
            private set
        var activeAlarmWindowMs: Long = 0L
            private set

        // Wake-timeout timer models Handler.postDelayed (runs on uptimeMs while CPU is awake).
        private var wakeTimeoutAtUptimeMs: Long? = null

        var wakeHeld = false
            private set
        var wakeAcquireCount = 0
            private set
        var wakeReleaseCount = 0
            private set
        private var currentWakeStartElapsedMs: Long = -1L
        var maxObservedWakeHoldMs: Long = 0L
            private set

        var motionArmed = false
            private set
        var motionArmCount = 0
            private set
        var motionCancelCount = 0
            private set

        val scheduler: NetworkLocationScheduler = NetworkLocationScheduler(
            clock = object : NetworkLocationScheduler.Clock {
                override fun elapsedRealtimeMs(): Long = elapsedMs
            },
            alarmScheduler = object : NetworkLocationScheduler.AlarmScheduler {
                override fun scheduleWakeup(triggerAtElapsedMs: Long, windowMs: Long, lowPower: Boolean) {
                    activeAlarmTriggerAtElapsedMs = triggerAtElapsedMs
                    activeAlarmWindowMs = windowMs
                    alarmHistory += ScheduledAlarm(elapsedMs, triggerAtElapsedMs, windowMs, lowPower)
                }

                override fun cancel() {
                    if (activeAlarmTriggerAtElapsedMs != null) {
                        alarmCancelCount++
                    }
                    activeAlarmTriggerAtElapsedMs = null
                    activeAlarmWindowMs = 0L
                }
            },
            wakeController = object : NetworkLocationScheduler.WakeController {
                override fun acquire(timeoutMs: Long) {
                    if (!wakeHeld) {
                        wakeHeld = true
                        currentWakeStartElapsedMs = elapsedMs
                    }
                    wakeAcquireCount++
                }

                override fun release() {
                    if (wakeHeld) {
                        val heldMs = elapsedMs - currentWakeStartElapsedMs
                        if (heldMs > maxObservedWakeHoldMs) {
                            maxObservedWakeHoldMs = heldMs
                        }
                        wakeHeld = false
                        currentWakeStartElapsedMs = -1L
                        wakeReleaseCount++
                    }
                }
            },
            motionMonitor = object : NetworkLocationScheduler.MotionMonitor {
                override fun isAvailable(): Boolean = motionAvailable

                override fun arm(): Boolean {
                    motionArmCount++
                    if (!motionAvailable || !motionArmSuccess) return false
                    motionArmed = true
                    return true
                }

                override fun cancel() {
                    if (motionArmed) {
                        motionArmed = false
                        motionCancelCount++
                    }
                }
            },
            callbacks = object : NetworkLocationScheduler.Callbacks {
                override fun isWifiScanEnabled() = wifiEnabled

                override fun readCachedWifiResults(): List<WifiDetails> = cachedWifiResults

                override fun executeScan(plan: ScanPlan) {
                    executedScans += RecordedScan(elapsedMs, uptimeMs, plan)
                    onExecuteScan?.invoke(plan)
                }

                override fun scheduleWakeTimeout(delayMs: Long) {
                    wakeTimeoutAtUptimeMs = uptimeMs + delayMs
                }

                override fun cancelWakeTimeout() {
                    wakeTimeoutAtUptimeMs = null
                }
            },
        )

        /**
         * Simulates deep CPU suspend for [durationMs] of elapsed wall/boot time:
         * - While no wake lock is held, uptimeMillis is FROZEN (0 advance) and only ELAPSED_REALTIME_WAKEUP
         *   alarms can fire.
         * - While a wake lock is held (after an alarm wakes the CPU), both clocks advance until the wake
         *   lock is released or the wake timeout fires, after which deep sleep resumes.
         */
        fun deepSleep(durationMs: Long) {
            val endElapsed = elapsedMs + durationMs
            while (elapsedMs < endElapsed) {
                if (wakeHeld) {
                    // CPU stays awake until either wake timeout, next alarm, or endElapsed.
                    val nextWakeTimeoutDelta = wakeTimeoutAtUptimeMs?.let { (it - uptimeMs).coerceAtLeast(0L) } ?: Long.MAX_VALUE
                    val nextAlarmDelta = activeAlarmTriggerAtElapsedMs?.let { (it - elapsedMs).coerceAtLeast(0L) } ?: Long.MAX_VALUE
                    val remaining = endElapsed - elapsedMs
                    val step = minOf(remaining, nextWakeTimeoutDelta, nextAlarmDelta)
                    elapsedMs += step
                    uptimeMs += step
                    if (wakeTimeoutAtUptimeMs != null && uptimeMs >= wakeTimeoutAtUptimeMs!!) {
                        wakeTimeoutAtUptimeMs = null
                        scheduler.onWakeTimeout()
                    }
                    if (activeAlarmTriggerAtElapsedMs != null && elapsedMs >= activeAlarmTriggerAtElapsedMs!!) {
                        activeAlarmTriggerAtElapsedMs = null
                        scheduler.onAlarmFired()
                    }
                } else {
                    // Deep sleep: uptimeMillis STOPS advancing; only ELAPSED_REALTIME_WAKEUP alarm can fire.
                    val alarmAt = activeAlarmTriggerAtElapsedMs
                    if (alarmAt != null && alarmAt <= endElapsed) {
                        elapsedMs = maxOf(elapsedMs, alarmAt)
                        activeAlarmTriggerAtElapsedMs = null
                        scheduler.onAlarmFired()
                    } else {
                        elapsedMs = endElapsed
                    }
                }
            }
        }

        /** Advances both elapsedRealtimeMs and uptimeMs while CPU stays awake. */
        fun advanceAwake(durationMs: Long) {
            val endElapsed = elapsedMs + durationMs
            while (elapsedMs < endElapsed) {
                val nextWakeTimeoutDelta = wakeTimeoutAtUptimeMs?.let { (it - uptimeMs).coerceAtLeast(0L) } ?: Long.MAX_VALUE
                val nextAlarmDelta = activeAlarmTriggerAtElapsedMs?.let { (it - elapsedMs).coerceAtLeast(0L) } ?: Long.MAX_VALUE
                val remaining = endElapsed - elapsedMs
                val step = minOf(remaining, nextWakeTimeoutDelta, nextAlarmDelta)
                elapsedMs += step
                uptimeMs += step
                if (wakeTimeoutAtUptimeMs != null && uptimeMs >= wakeTimeoutAtUptimeMs!!) {
                    wakeTimeoutAtUptimeMs = null
                    scheduler.onWakeTimeout()
                }
                if (activeAlarmTriggerAtElapsedMs != null && elapsedMs >= activeAlarmTriggerAtElapsedMs!!) {
                    activeAlarmTriggerAtElapsedMs = null
                    scheduler.onAlarmFired()
                }
            }
        }

        fun triggerMotion() {
            assertTrue("Expected significant motion to be armed", motionArmed)
            motionArmed = false
            scheduler.onSignificantMotion()
        }
    }

    private fun wifiAp(
        bssid: String,
        elapsedMs: Long,
        ssid: String? = "TestNet",
        rssi: Int = -60,
    ): WifiDetails = WifiDetails(
        macAddress = bssid,
        ssid = ssid,
        signalStrength = rssi,
        timestamp = elapsedMs,
        elapsedRealtimeMillis = elapsedMs,
    )

    private fun homeWifis(elapsedMs: Long): List<WifiDetails> = listOf(
        wifiAp("aa:bb:cc:dd:ee:01", elapsedMs, "Home1"),
        wifiAp("aa:bb:cc:dd:ee:02", elapsedMs, "Home2"),
        wifiAp("aa:bb:cc:dd:ee:03", elapsedMs, "Home3"),
    )

    private fun officeWifis(elapsedMs: Long): List<WifiDetails> = listOf(
        wifiAp("11:22:33:44:55:01", elapsedMs, "Office1"),
        wifiAp("11:22:33:44:55:02", elapsedMs, "Office2"),
        wifiAp("11:22:33:44:55:03", elapsedMs, "Office3"),
    )

    @Test
    fun deepSleepAdvancesElapsedWhileUptimeStopsAndPeriodicGeofenceScansContinue() {
        val harness = FakeDeepSleepHarness(startElapsedMs = 10_000L)
        harness.scheduler.onPowerEnvironmentChanged(PowerEnvironment(screenOn = false, deviceIdle = false))

        // Simulate a PRIORITY_BALANCED_POWER_ACCURACY 60s geofence monitor (arrives as lowPower=true).
        harness.scheduler.updateDemand(ScanDemand(lowPowerIntervalMillis = 60_000L))
        assertEquals(1, harness.executedScans.size)
        assertEquals(10_000L, harness.executedScans[0].elapsedMs)
        assertFalse("Wake lock released after synchronous scan dispatch", harness.wakeHeld)

        // Compare against a Handler.postDelayed-style uptime timer scheduled for +60s uptime.
        val uptimeOnlyDeadline = harness.uptimeMs + 60_000L
        val uptimeBeforeSleep = harness.uptimeMs

        // Deep sleep for 5 minutes: elapsed advances by 300s while uptime stays frozen!
        harness.deepSleep(300_000L)

        assertEquals(310_000L, harness.elapsedMs)
        assertEquals("Uptime stays frozen during deep sleep with instant completion", uptimeBeforeSleep, harness.uptimeMs)
        assertTrue("Handler.postDelayed uptime timer would never fire while suspended", harness.uptimeMs < uptimeOnlyDeadline)

        // Initial scan at 10s + 5 periodic wakeups at 70s, 130s, 190s, 250s, 310s.
        assertEquals(6, harness.executedScans.size)
        assertEquals(
            listOf(10_000L, 70_000L, 130_000L, 190_000L, 250_000L, 310_000L),
            harness.executedScans.map { it.elapsedMs },
        )
        assertEquals(5, harness.scheduler.metrics().alarmWakeups)
        assertFalse(harness.wakeHeld)
    }

    @Test
    fun multipleRequestsCoalesceAndDeduplicateWithoutAlarmChurn() {
        val harness = FakeDeepSleepHarness(startElapsedMs = 10_000L)
        harness.scheduler.updateDemand(ScanDemand(lowPowerIntervalMillis = 60_000L))
        assertEquals(1, harness.executedScans.size)
        assertEquals(1, harness.alarmHistory.size)
        assertEquals(70_000L, harness.activeAlarmTriggerAtElapsedMs)

        // Redundant re-submission of the same interval does not churn AlarmManager.
        harness.advanceAwake(2_000L)
        harness.scheduler.updateDemand(ScanDemand(lowPowerIntervalMillis = 60_000L))
        assertEquals("Redundant update should coalesce without resetting alarm", 1, harness.alarmHistory.size)

        // Adding a faster high-power 20s request: high-power had never scanned yet,
        // so it runs immediately and schedules next at +20s.
        harness.scheduler.updateDemand(ScanDemand(highPowerIntervalMillis = 20_000L, lowPowerIntervalMillis = 60_000L))
        assertEquals(2, harness.executedScans.size)
        assertFalse(harness.executedScans.last().plan.lowPower)
        assertEquals(32_000L, harness.activeAlarmTriggerAtElapsedMs)

        // Removing the faster high-power request relaxes the alarm back to the 60s low-power schedule.
        harness.scheduler.updateDemand(ScanDemand(lowPowerIntervalMillis = 60_000L))
        assertEquals(72_000L, harness.activeAlarmTriggerAtElapsedMs)

        // Zero interval is clamped safely to MIN_SCAN_INTERVAL_MS (no infinite recursion).
        harness.scheduler.updateDemand(ScanDemand(highPowerIntervalMillis = 0L))
        assertEquals(NetworkLocationScheduler.MIN_SCAN_INTERVAL_MS, harness.scheduler.effectiveHighPowerIntervalMillis)
        assertEquals(harness.elapsedMs + NetworkLocationScheduler.MIN_SCAN_INTERVAL_MS, harness.activeAlarmTriggerAtElapsedMs)
    }

    @Test
    fun dualTierHighAndLowPowerPreservesScanCadence() {
        val harness = FakeDeepSleepHarness(startElapsedMs = 10_000L)
        // High-power every 180s, low-power every 60s.
        harness.scheduler.updateDemand(ScanDemand(highPowerIntervalMillis = 180_000L, lowPowerIntervalMillis = 60_000L))
        assertEquals(1, harness.executedScans.size)
        assertFalse("Initial scan runs high-power first", harness.executedScans[0].plan.lowPower)
        assertEquals(70_000L, harness.activeAlarmTriggerAtElapsedMs)

        harness.deepSleep(180_000L) // to 190_000L
        assertEquals(4, harness.executedScans.size)
        assertEquals(listOf(false, true, true, false), harness.executedScans.map { it.plan.lowPower })
        assertEquals(listOf(10_000L, 70_000L, 130_000L, 190_000L), harness.executedScans.map { it.elapsedMs })
    }

    @Test
    fun cancellationAndShutdownStopAlarmsDisarmMotionAndReleaseWakeImmediately() {
        val harness = FakeDeepSleepHarness(startElapsedMs = 10_000L)
        harness.scheduler.onPowerEnvironmentChanged(PowerEnvironment(screenOn = false, deviceIdle = true))
        var pendingWifiToken = 0L
        harness.onExecuteScan = {
            pendingWifiToken = harness.scheduler.beginAsyncWork(AsyncWorkKind.WIFI_SCAN)
        }

        harness.scheduler.updateDemand(ScanDemand(lowPowerIntervalMillis = 60_000L))
        assertTrue("Wake lock held while async Wi-Fi scan is in flight", harness.wakeHeld)
        assertTrue("Significant motion armed in Doze", harness.motionArmed)
        assertNotNull(harness.activeAlarmTriggerAtElapsedMs)
        assertTrue(pendingWifiToken != 0L)

        // Cancel all requests mid-scan.
        harness.scheduler.updateDemand(ScanDemand())
        assertFalse("Wake lock released immediately on cancellation", harness.wakeHeld)
        assertFalse("Motion sensor disarmed on cancellation", harness.motionArmed)
        assertNull("Alarm cancelled immediately", harness.activeAlarmTriggerAtElapsedMs)

        val scansBeforeSleep = harness.executedScans.size
        harness.deepSleep(3_600_000L) // 1 hour deep sleep
        assertEquals("Zero scans after cancellation", scansBeforeSleep, harness.executedScans.size)

        // Re-adding a request resumes cleanly.
        harness.onExecuteScan = null
        harness.scheduler.updateDemand(ScanDemand(lowPowerIntervalMillis = 60_000L))
        assertEquals(scansBeforeSleep + 1, harness.executedScans.size)
        assertNotNull(harness.activeAlarmTriggerAtElapsedMs)

        // Shutdown cleans everything and ignores late callbacks.
        harness.scheduler.shutdown()
        assertNull(harness.activeAlarmTriggerAtElapsedMs)
        assertFalse(harness.wakeHeld)
        assertFalse(harness.motionArmed)

        val scansAfterShutdown = harness.executedScans.size
        harness.scheduler.onAlarmFired()
        harness.scheduler.onSignificantMotion()
        harness.scheduler.updateDemand(ScanDemand(lowPowerIntervalMillis = 30_000L, geofencesOnly = true), forceNow = true)
        assertEquals(NetworkLocationScheduler.NO_TOKEN, harness.scheduler.beginAsyncWork(AsyncWorkKind.WIFI_LOOKUP))
        assertEquals(scansAfterShutdown, harness.executedScans.size)
        assertFalse(harness.wakeHeld)
        assertNull(harness.activeAlarmTriggerAtElapsedMs)
    }

    @Test
    fun boundedWakeHeldAcrossAsyncWorkAndReleasedPromptlyOnCompletion() {
        val harness = FakeDeepSleepHarness(startElapsedMs = 10_000L)
        harness.scheduler.onPowerEnvironmentChanged(PowerEnvironment(screenOn = false, deviceIdle = false))

        var wifiScanToken = 0L
        var cellScanToken = 0L
        harness.onExecuteScan = {
            wifiScanToken = harness.scheduler.beginAsyncWork(AsyncWorkKind.WIFI_SCAN)
            cellScanToken = harness.scheduler.beginAsyncWork(AsyncWorkKind.CELL_SCAN)
        }

        harness.scheduler.updateDemand(ScanDemand(lowPowerIntervalMillis = 60_000L))
        assertTrue(harness.wakeHeld)

        // Wi-Fi scan finishes at +2s and kicks off async lookup; cell scan finishes at +1s.
        harness.advanceAwake(1_000L)
        harness.scheduler.finishAsyncWork(cellScanToken)
        assertTrue("Wake remains held while Wi-Fi scan is still in flight", harness.wakeHeld)

        harness.advanceAwake(1_000L)
        val lookupToken = harness.scheduler.beginAsyncWork(AsyncWorkKind.WIFI_LOOKUP)
        harness.scheduler.finishAsyncWork(wifiScanToken)
        assertTrue("Wake remains held across async lookup", harness.wakeHeld)

        // Lookup completes at +1.5s and triggers a 5s debounce.
        harness.advanceAwake(1_500L)
        val debounceToken = harness.scheduler.beginAsyncWork(AsyncWorkKind.DEBOUNCE)
        harness.scheduler.finishAsyncWork(lookupToken)
        assertTrue("Wake remains held during debounce", harness.wakeHeld)

        // Debounce delivers at +5s -> total hold = 8.5s < 15s cap, released immediately!
        harness.advanceAwake(5_000L)
        harness.scheduler.finishAsyncWork(debounceToken)
        assertFalse("Wake released immediately once all async work finishes", harness.wakeHeld)
        assertEquals(8_500L, harness.maxObservedWakeHoldMs)
        assertEquals(0, harness.scheduler.metrics().wakeTimeouts)
    }

    @Test
    fun boundedWakeEnforcesTimeoutAndHardCapWhenAsyncCallbacksHang() {
        val harness = FakeDeepSleepHarness(startElapsedMs = 10_000L)
        harness.scheduler.onPowerEnvironmentChanged(PowerEnvironment(screenOn = false, deviceIdle = false))

        // Case 1: Radio scan hangs forever (never finishes).
        harness.onExecuteScan = {
            harness.scheduler.beginAsyncWork(AsyncWorkKind.WIFI_SCAN) // 8s timeout
        }
        harness.scheduler.updateDemand(ScanDemand(lowPowerIntervalMillis = 60_000L))
        assertTrue(harness.wakeHeld)

        // Deep sleep advances uptime while wake lock is held until the 8s timeout releases it,
        // then returns to deep sleep until the next 60s alarm!
        harness.deepSleep(20_000L)
        assertFalse("Hung radio scan wake must be released on timeout", harness.wakeHeld)
        assertEquals(NetworkLocationScheduler.WIFI_SCAN_TIMEOUT_MS, harness.maxObservedWakeHoldMs)
        assertEquals(1, harness.scheduler.metrics().wakeTimeouts)

        // Case 2: Chained async operations totaling > 15s are still hard-capped at MAX_WAKE_DURATION_MS (15s).
        harness.onExecuteScan = null
        harness.deepSleep(40_000L) // reaches t=70_000, fires 2nd scan synchronously
        assertEquals(2, harness.executedScans.size)
        assertFalse(harness.wakeHeld)

        val t1 = harness.scheduler.beginAsyncWork(AsyncWorkKind.WIFI_SCAN, timeoutMs = 8_000L)
        assertTrue(harness.wakeHeld)
        harness.advanceAwake(7_000L)
        val t2 = harness.scheduler.beginAsyncWork(AsyncWorkKind.WIFI_LOOKUP, timeoutMs = 8_000L)
        harness.scheduler.finishAsyncWork(t1)
        harness.advanceAwake(7_000L)
        val t3 = harness.scheduler.beginAsyncWork(AsyncWorkKind.DEBOUNCE, timeoutMs = 6_000L)
        harness.scheduler.finishAsyncWork(t2)
        assertTrue("Still within 15s hard cap at 14s", harness.wakeHeld)
        assertTrue(t3 != NetworkLocationScheduler.NO_TOKEN)

        // Advance 2s more -> hits 15s hard cap and forces cleanup!
        harness.advanceAwake(2_000L)
        assertFalse("Chained async ops must never exceed MAX_WAKE_DURATION_MS", harness.wakeHeld)
        assertEquals(NetworkLocationScheduler.MAX_WAKE_DURATION_MS, harness.maxObservedWakeHoldMs)
    }

    @Test
    fun stationaryScreenOffBacksOffWakesAndArmsSignificantMotion() {
        val harness = FakeDeepSleepHarness(startElapsedMs = 10_000L)
        harness.scheduler.onPowerEnvironmentChanged(PowerEnvironment(screenOn = false, deviceIdle = false))

        // On each active scan, simulate observing the same home Wi-Fi APs.
        harness.onExecuteScan = {
            harness.scheduler.onWifiObservation(homeWifis(harness.elapsedMs), passive = false, connectedBssid = "aa:bb:cc:dd:ee:01")
        }

        // Fast 30s request while screen is off.
        harness.scheduler.updateDemand(ScanDemand(lowPowerIntervalMillis = 30_000L, geofencesOnly = true))
        assertFalse(harness.scheduler.stationary)
        assertEquals(30_000L, harness.scheduler.effectiveLowPowerIntervalMillis)

        // Scan 2 at 40s (dwell 30s), scan 3 at 70s (dwell 60s, 2nd stable confirmation -> stationary!).
        harness.deepSleep(60_000L) // elapsed = 70_000L
        assertTrue("Should enter stationary after stable Wi-Fi observations over >=60s", harness.scheduler.stationary)
        assertEquals(NetworkLocationScheduler.STATIONARY_MIN_SCAN_INTERVAL_MS, harness.scheduler.effectiveLowPowerIntervalMillis)
        assertTrue("Significant motion should be armed when stationary", harness.motionArmed)
        assertEquals(70_000L + 180_000L, harness.activeAlarmTriggerAtElapsedMs)
        assertTrue("Stationary coalescing window should widen", harness.activeAlarmWindowMs >= 30_000L)

        // Deep sleep 15 minutes while stationary: only 5 wakes instead of 30!
        val scansAtStationaryEntry = harness.executedScans.size
        harness.deepSleep(900_000L)
        val stationaryScans = harness.executedScans.size - scansAtStationaryEntry
        assertEquals(5, stationaryScans)
        // Another app joins the request. Keep its cadence even with the same Wi-Fi observations.
        harness.scheduler.updateDemand(ScanDemand(lowPowerIntervalMillis = 30_000L))
        assertEquals(30_000L, harness.scheduler.effectiveLowPowerIntervalMillis)
        assertFalse(harness.motionArmed)
    }

    @Test
    fun dozeModeThrottlesWakesResumesOnExitAndHonorsBypass() {
        val harness = FakeDeepSleepHarness(startElapsedMs = 10_000L)
        harness.scheduler.onPowerEnvironmentChanged(PowerEnvironment(screenOn = false, deviceIdle = false))
        harness.scheduler.updateDemand(ScanDemand(lowPowerIntervalMillis = 60_000L))
        assertEquals(70_000L, harness.activeAlarmTriggerAtElapsedMs)

        // Enter Doze: alarm relaxes from 60s to 900s (15 minutes).
        harness.advanceAwake(10_000L) // t = 20_000
        harness.scheduler.onPowerEnvironmentChanged(PowerEnvironment(screenOn = false, deviceIdle = true))
        assertEquals(NetworkLocationScheduler.DOZE_MIN_SCAN_INTERVAL_MS, harness.scheduler.effectiveLowPowerIntervalMillis)
        assertEquals(10_000L + 900_000L, harness.activeAlarmTriggerAtElapsedMs)
        assertTrue(harness.motionArmed)

        // Sleep 2 minutes in Doze: zero scans!
        harness.deepSleep(120_000L) // t = 140_000
        assertEquals(1, harness.executedScans.size)

        // Exit Doze: scan is now overdue at 60s interval -> runs immediately!
        harness.scheduler.onPowerEnvironmentChanged(PowerEnvironment(screenOn = false, deviceIdle = false))
        assertEquals(2, harness.executedScans.size)
        assertEquals(140_000L, harness.executedScans.last().elapsedMs)

        // Re-enter Doze with bypass=true request: Doze floor is bypassed!
        harness.scheduler.onPowerEnvironmentChanged(PowerEnvironment(screenOn = false, deviceIdle = true))
        harness.scheduler.updateDemand(ScanDemand(highPowerIntervalMillis = 30_000L, hasBypass = true))
        assertEquals(30_000L, harness.scheduler.effectiveHighPowerIntervalMillis)
        assertFalse("Motion sensor not armed for bypass demand", harness.motionArmed)
    }

    @Test
    fun promptResumptionFromStationaryOnMotionScreenOnNetworkCellAndLocationChange() {
        fun setupStationaryHarness(): FakeDeepSleepHarness {
            val h = FakeDeepSleepHarness(startElapsedMs = 10_000L)
            h.scheduler.onPowerEnvironmentChanged(PowerEnvironment(screenOn = false, deviceIdle = false))
            h.onExecuteScan = {
                h.scheduler.onWifiObservation(homeWifis(h.elapsedMs), passive = false, connectedBssid = "aa:bb:cc:dd:ee:01")
            }
            h.scheduler.updateDemand(ScanDemand(lowPowerIntervalMillis = 30_000L, geofencesOnly = true))
            h.deepSleep(60_000L) // t = 70_000, now stationary (next alarm at 250_000)
            assertTrue(h.scheduler.stationary)
            assertEquals(250_000L, h.activeAlarmTriggerAtElapsedMs)
            h.onExecuteScan = null
            return h
        }

        // (a) Significant Motion resumes immediately when overdue at 30s normal interval.
        run {
            val h = setupStationaryHarness()
            h.deepSleep(40_000L) // t = 110_000 (> 70_000 + 30_000)
            val before = h.executedScans.size
            h.triggerMotion()
            assertFalse(h.scheduler.stationary)
            assertEquals(before + 1, h.executedScans.size)
            assertEquals(140_000L, h.activeAlarmTriggerAtElapsedMs)
        }

        // (b) Screen turning on clears stationary and catches up immediately.
        run {
            val h = setupStationaryHarness()
            h.deepSleep(40_000L) // t = 110_000
            val before = h.executedScans.size
            h.scheduler.onPowerEnvironmentChanged(PowerEnvironment(screenOn = true, deviceIdle = false))
            assertFalse(h.scheduler.stationary)
            assertFalse(h.motionArmed)
            assertEquals(before + 1, h.executedScans.size)
            assertEquals(140_000L, h.activeAlarmTriggerAtElapsedMs)
        }

        // (c) Wi-Fi disconnect / BSSID change clears stationary and scans promptly.
        run {
            val h = setupStationaryHarness()
            h.deepSleep(40_000L) // t = 110_000
            val before = h.executedScans.size
            h.scheduler.onNetworkChanged(connectedBssid = null)
            assertFalse(h.scheduler.stationary)
            assertEquals(before + 1, h.executedScans.size)
        }

        // (d) Passive Wi-Fi observation with disjoint BSSIDs immediately clears stationary & pulls alarm in.
        run {
            val h = setupStationaryHarness()
            h.deepSleep(40_000L) // t = 110_000
            val exited = h.scheduler.onWifiObservation(officeWifis(h.elapsedMs), passive = true)
            assertTrue(exited)
            assertFalse(h.scheduler.stationary)
            assertTrue(
                "Alarm pulled in from stationary 250s to prompt non-stationary schedule",
                (h.activeAlarmTriggerAtElapsedMs ?: Long.MAX_VALUE) <= 115_000L,
            )
        }

        // (e) Disjoint cell tower change clears stationary and scans promptly.
        run {
            val h = setupStationaryHarness()
            h.scheduler.onCellObservation(setOf("LTE:310:410:100:1"))
            h.deepSleep(40_000L) // t = 110_000
            val before = h.executedScans.size
            val exited = h.scheduler.onCellObservation(setOf("LTE:310:410:200:9"))
            assertTrue(exited)
            assertFalse(h.scheduler.stationary)
            assertEquals(before + 1, h.executedScans.size)
        }

        // (f) Resolved location jump > 100m clears stationary and resumes fast interval.
        run {
            val h = setupStationaryHarness()
            h.scheduler.onLocationResolved(LocationSample(70_000L, 37.7769, -122.4191, 20f))
            h.deepSleep(40_000L) // t = 110_000
            val before = h.executedScans.size
            // Move ~500m north.
            h.scheduler.onLocationResolved(LocationSample(110_000L, 37.7815, -122.4191, 20f))
            assertFalse(h.scheduler.stationary)
            assertEquals(before + 1, h.executedScans.size)
        }
    }

    @Test
    fun stationaryRecoveryWorksWhenSignificantMotionSensorUnavailableOrArmFails() {
        for (mode in listOf(false to true, true to false)) {
            val harness = FakeDeepSleepHarness(
                startElapsedMs = 10_000L,
                motionAvailable = mode.first,
                motionArmSuccess = mode.second,
            )
            harness.scheduler.onPowerEnvironmentChanged(PowerEnvironment(screenOn = false, deviceIdle = false))
            var moved = false
            harness.onExecuteScan = {
                val wifis = if (moved) officeWifis(harness.elapsedMs) else homeWifis(harness.elapsedMs)
                harness.scheduler.onWifiObservation(wifis, passive = false)
            }

            harness.scheduler.updateDemand(ScanDemand(lowPowerIntervalMillis = 30_000L, geofencesOnly = true))
            harness.deepSleep(60_000L) // t = 70_000 -> stationary
            assertTrue(harness.scheduler.stationary)
            assertFalse("Motion sensor unavailable/failed must not report armed", harness.motionArmed)
            assertEquals("No motion sensor keeps normal cadence", 100_000L, harness.activeAlarmTriggerAtElapsedMs)

            // User walks to office while phone is asleep with no motion sensor.
            moved = true
            harness.deepSleep(30_000L) // next ordinary scan detects the move
            assertFalse("Waking on bounded stationary alarm detects movement and clears stationary", harness.scheduler.stationary)
            assertEquals("Normal 30s interval restored immediately", 30_000L, harness.scheduler.effectiveLowPowerIntervalMillis)
            assertEquals(130_000L, harness.activeAlarmTriggerAtElapsedMs)
        }
    }

    @Test
    fun passiveWifiReuseRespectsPowerModeFreshnessCaps() {
        // 1. High-power 60s -> max reusable age = 15s.
        run {
            val h = FakeDeepSleepHarness(startElapsedMs = 100_000L)
            h.cachedWifiResults = homeWifis(elapsedMs = 85_000L) // age = 15s (exact boundary -> reusable)
            h.scheduler.updateDemand(ScanDemand(highPowerIntervalMillis = 60_000L))
            assertEquals(WifiScanAction.REUSE_PASSIVE, h.executedScans.last().plan.wifiAction)
            assertEquals(0, h.scheduler.metrics().activeWifiScans)
            assertEquals(1, h.scheduler.metrics().passiveWifiReuses)

            // Next scan at t=160_000 with cache at 143_999 (age 16_001ms > 15s) -> active scan!
            h.cachedWifiResults = homeWifis(elapsedMs = 143_999L)
            h.deepSleep(60_000L)
            assertEquals(WifiScanAction.ACTIVE_SCAN, h.executedScans.last().plan.wifiAction)
            assertEquals(1, h.scheduler.metrics().activeWifiScans)
        }

        // 2. Low-power 60s -> max reusable age = 30s.
        run {
            val h = FakeDeepSleepHarness(startElapsedMs = 100_000L)
            h.cachedWifiResults = homeWifis(elapsedMs = 70_000L) // age = 30s -> reusable
            h.scheduler.updateDemand(ScanDemand(lowPowerIntervalMillis = 60_000L))
            assertEquals(WifiScanAction.REUSE_PASSIVE, h.executedScans.last().plan.wifiAction)

            // Next scan at t=160_000 with cache at 129_000 (age 31s > 30s) -> active scan!
            h.cachedWifiResults = homeWifis(elapsedMs = 129_000L)
            h.deepSleep(60_000L)
            assertEquals(WifiScanAction.ACTIVE_SCAN, h.executedScans.last().plan.wifiAction)
        }

        // 3. Short 20s high-power -> capped at interval/2 = 10s.
        run {
            val h = FakeDeepSleepHarness(startElapsedMs = 100_000L)
            h.cachedWifiResults = homeWifis(elapsedMs = 90_000L) // age = 10s -> reusable
            h.scheduler.updateDemand(ScanDemand(highPowerIntervalMillis = 20_000L))
            assertEquals(WifiScanAction.REUSE_PASSIVE, h.executedScans.last().plan.wifiAction)

            h.cachedWifiResults = homeWifis(elapsedMs = 109_000L) // at t=120_000, age = 11s > 10s -> active!
            h.deepSleep(20_000L)
            assertEquals(WifiScanAction.ACTIVE_SCAN, h.executedScans.last().plan.wifiAction)
        }

        // 4. Stationary 180s -> max reusable age = 60s.
        run {
            val h = FakeDeepSleepHarness(startElapsedMs = 10_000L)
            h.scheduler.onPowerEnvironmentChanged(PowerEnvironment(screenOn = false, deviceIdle = false))
            h.onExecuteScan = {
                h.scheduler.onWifiObservation(homeWifis(h.elapsedMs), passive = false)
            }
            h.scheduler.updateDemand(ScanDemand(lowPowerIntervalMillis = 30_000L, geofencesOnly = true))
            h.deepSleep(60_000L) // t=70_000, stationary! Next alarm at t=250_000
            assertTrue(h.scheduler.stationary)
            h.onExecuteScan = null

            // Cached scan at 195_000 (age 55s <= 60s at t=250_000) -> REUSED!
            h.cachedWifiResults = homeWifis(elapsedMs = 195_000L)
            h.deepSleep(180_000L) // t=250_000
            assertEquals(WifiScanAction.REUSE_PASSIVE, h.executedScans.last().plan.wifiAction)

            // Cached scan at 365_000 (age 65s > 60s at t=430_000) -> ACTIVE!
            h.cachedWifiResults = homeWifis(elapsedMs = 365_000L)
            h.deepSleep(180_000L) // t=430_000
            assertEquals(WifiScanAction.ACTIVE_SCAN, h.executedScans.last().plan.wifiAction)
        }
    }

    @Test
    fun passiveWifiFilterDropsStaleAndUnusableApsInMixedCache() {
        val h = FakeDeepSleepHarness(startElapsedMs = 200_000L)
        h.cachedWifiResults = listOf(
            wifiAp("aa:aa:aa:aa:aa:01", elapsedMs = 195_000L, ssid = "MyHome_nomap"), // unusable (_nomap)
            wifiAp("aa:aa:aa:aa:aa:02", elapsedMs = 195_000L, ssid = ""),             // unusable (hidden)
            wifiAp("aa:aa:aa:aa:aa:03", elapsedMs = 50_000L, ssid = "OldAp"),         // stale (150s old)
            wifiAp("aa:aa:aa:aa:aa:04", elapsedMs = 192_000L, ssid = "FreshAp1"),     // fresh & usable
            wifiAp("aa:aa:aa:aa:aa:05", elapsedMs = 196_000L, ssid = "FreshAp2"),     // fresh & usable
        )

        h.scheduler.updateDemand(ScanDemand(lowPowerIntervalMillis = 60_000L))
        val plan = h.executedScans.last().plan
        assertEquals(WifiScanAction.REUSE_PASSIVE, plan.wifiAction)
        assertEquals(2, plan.reusableWifiDetails.size)
        assertEquals(setOf("aa:aa:aa:aa:aa:04", "aa:aa:aa:aa:aa:05"), plan.reusableWifiDetails.map { it.macAddress }.toSet())
        assertEquals(196_000L, plan.reusableWifiElapsedMs)

        // If cache contains only unusable or stale APs, must run active scan.
        h.cachedWifiResults = listOf(
            wifiAp("bb:bb:bb:bb:bb:01", elapsedMs = 258_000L, ssid = "Private_nomap"),
            wifiAp("bb:bb:bb:bb:bb:02", elapsedMs = 258_000L, ssid = ""),
            wifiAp("bb:bb:bb:bb:bb:03", elapsedMs = 100_000L, ssid = "TooOld"),
        )
        h.deepSleep(60_000L) // t=260_000
        assertEquals(WifiScanAction.ACTIVE_SCAN, h.executedScans.last().plan.wifiAction)
    }

    @Test
    fun passiveWifiInvalidatedByMovementNetworkChangeFailedLookupAndSingleConsumption() {
        // 1. Pre-motion passive observation MUST NOT be reused after Significant Motion.
        run {
            val h = FakeDeepSleepHarness(startElapsedMs = 10_000L)
            h.scheduler.onPowerEnvironmentChanged(PowerEnvironment(screenOn = false, deviceIdle = false))
            h.onExecuteScan = {
                h.scheduler.onWifiObservation(homeWifis(h.elapsedMs), passive = false)
            }
            h.scheduler.updateDemand(ScanDemand(lowPowerIntervalMillis = 30_000L, geofencesOnly = true))
            h.deepSleep(60_000L) // t=70_000, stationary
            h.onExecuteScan = null

            h.deepSleep(30_000L) // t=100_000
            h.cachedWifiResults = homeWifis(elapsedMs = 100_000L)
            h.deepSleep(5_000L) // t=105_000 (cached scan is only 5s old!)
            h.triggerMotion() // invalidates <= 105_000!
            assertEquals("Pre-motion scan must not be reused", WifiScanAction.ACTIVE_SCAN, h.executedScans.last().plan.wifiAction)
        }

        // 2. Pre-network-change passive observation MUST NOT be reused.
        run {
            val h = FakeDeepSleepHarness(startElapsedMs = 100_000L)
            h.scheduler.onPowerEnvironmentChanged(PowerEnvironment(screenOn = false, deviceIdle = false))
            h.cachedWifiResults = homeWifis(elapsedMs = 98_000L)
            h.scheduler.onNetworkChanged(connectedBssid = "11:22:33:44:55:66", force = true)
            h.scheduler.updateDemand(ScanDemand(lowPowerIntervalMillis = 60_000L))
            assertEquals("Pre-network-change scan must not be reused", WifiScanAction.ACTIVE_SCAN, h.executedScans.last().plan.wifiAction)
        }

        // 3. Same cached scan is never reused twice, and a failed-lookup scan is never reused.
        run {
            val h = FakeDeepSleepHarness(startElapsedMs = 100_000L)
            h.cachedWifiResults = homeWifis(elapsedMs = 95_000L)
            h.scheduler.updateDemand(ScanDemand(lowPowerIntervalMillis = 60_000L))
            assertEquals(WifiScanAction.REUSE_PASSIVE, h.executedScans.last().plan.wifiAction)

            // Force another scan 5s later with the exact same cached scan (still only 10s old) -> must active scan!
            h.advanceAwake(5_000L) // t=105_000
            h.scheduler.updateDemand(ScanDemand(lowPowerIntervalMillis = 60_000L), forceNow = true)
            assertEquals("Already-consumed scan must not be reused again", WifiScanAction.ACTIVE_SCAN, h.executedScans.last().plan.wifiAction)

            // New cached scan at 106_000 that fails lookup -> must not be reused at 108_000!
            h.advanceAwake(1_000L) // t=106_000
            h.cachedWifiResults = homeWifis(elapsedMs = 106_000L)
            h.scheduler.onWifiLocationFailed(106_000L)
            h.advanceAwake(2_000L) // t=108_000
            h.scheduler.updateDemand(ScanDemand(lowPowerIntervalMillis = 60_000L), forceNow = true)
            assertEquals("Failed-lookup scan must not be reused", WifiScanAction.ACTIVE_SCAN, h.executedScans.last().plan.wifiAction)
        }
    }

    @Test
    fun switchingToCellOnlyDoesNotLetCachedWifiCancelTheOnlyScan() {
        val h = FakeDeepSleepHarness(startElapsedMs = 100_000L)
        h.scheduler.updateDemand(ScanDemand(lowPowerIntervalMillis = 60_000L))
        h.scheduler.onWifiLocationResolved(100_000L, LocationSample(100_000L, 37.0, -122.0, 20f), false)
        h.deepSleep(55_000L)
        h.cachedWifiResults = homeWifis(h.elapsedMs)
        h.scheduler.onWifiObservation(h.cachedWifiResults, passive = true)
        h.wifiEnabled = false
        // An outstanding Wi-Fi lookup completing after the switch must not postpone cell service.
        h.scheduler.onWifiLocationResolved(h.elapsedMs, LocationSample(h.elapsedMs, 37.0, -122.0, 20f), true)
        assertEquals(160_000L, h.activeAlarmTriggerAtElapsedMs)
        h.deepSleep(5_000L)
        val plan = h.executedScans.last().plan
        assertEquals(2, h.executedScans.size)
        assertTrue("Cell-only mode must still scan even when cached Wi-Fi is recent", plan.runCellScan)
        assertEquals(WifiScanAction.DISABLED, plan.wifiAction)
        assertTrue(plan.reusableWifiDetails.isEmpty())
        assertEquals(0, h.scheduler.metrics().passiveWifiReuses)
    }

    @Test
    fun passiveWifiPushSatisfiesIntervalAndCachesCleanlyWhileIdle() {
        val h = FakeDeepSleepHarness(startElapsedMs = 10_000L)

        // Passive push arrives while NO requests are active: cached without acquiring wake lock.
        h.scheduler.onWifiObservation(homeWifis(elapsedMs = 10_000L), passive = true)
        assertFalse(h.wakeHeld)
        assertEquals(0, h.wakeAcquireCount)

        // 8s later, a 60s low-power request starts -> reuses the cached passive push!
        h.advanceAwake(8_000L) // t=18_000
        h.scheduler.updateDemand(ScanDemand(lowPowerIntervalMillis = 60_000L))
        assertEquals(1, h.executedScans.size)
        assertEquals(WifiScanAction.REUSE_PASSIVE, h.executedScans[0].plan.wifiAction)
        assertEquals(10_000L, h.executedScans[0].plan.reusableWifiElapsedMs)
        assertEquals(78_000L, h.activeAlarmTriggerAtElapsedMs)

        // At t=65_000 (13s before the 78s alarm), an OS passive Wi-Fi scan pushes in and resolves a location!
        h.deepSleep(47_000L) // t=65_000
        h.scheduler.onWifiObservation(homeWifis(elapsedMs = 65_000L), passive = true)
        h.scheduler.onWifiLocationResolved(
            scanElapsedMs = 65_000L,
            location = LocationSample(65_000L, 37.7769, -122.4191, 25f),
            fromPassivePush = true,
        )
        assertEquals("Next alarm deferred from 78s to 125s by passive push", 125_000L, h.activeAlarmTriggerAtElapsedMs)
        assertEquals(1, h.scheduler.metrics().passivePushSatisfied)

        // Deep sleep past 78_000 to 120_000: ZERO active scans and ZERO alarm wakeups!
        h.deepSleep(55_000L) // t=120_000
        assertEquals(1, h.executedScans.size)
        assertEquals(0, h.scheduler.metrics().alarmWakeups)
        assertEquals(0, h.scheduler.metrics().activeWifiScans)
    }
}
