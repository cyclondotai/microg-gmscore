/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */

package org.microg.gms.location.manager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.microg.gms.location.manager.LocationPowerPolicy.Demand
import org.microg.gms.location.manager.LocationPowerPolicy.FixSample
import org.microg.gms.location.manager.LocationPowerPolicy.GpsMode

class LocationPowerPolicyTest {
    private val sfHome = 37.7769 to -122.4191
    private val sfMoved200m = 37.7787 to -122.4191

    @Test
    fun foregroundFastNavigationRunsContinuousGps() {
        val policy = LocationPowerPolicy()
        val plan = policy.evaluate(
            nowMs = 1_000L,
            demand = Demand(
                gpsRequestedIntervalMs = 1_000L,
                networkRequestedIntervalMs = 10_000L,
                hasFastBinderRequest = true,
                deviceOrientationActive = false,
                screenOn = true,
                deviceIdle = false,
            ),
        )
        assertEquals(GpsMode.CONTINUOUS, plan.mode)
        assertEquals(1_000L, plan.gpsIntervalMs)
        assertNull(plan.gpsDurationLimitMs)
        assertNull(plan.nextEvaluationDelayMs)
        assertFalse(plan.armSignificantMotion)
    }

    @Test
    fun screenOffNavigationAtLongRedLightStaysContinuous() {
        val policy = LocationPowerPolicy()
        val demand = Demand(
            gpsRequestedIntervalMs = 1_000L,
            networkRequestedIntervalMs = 10_000L,
            hasFastBinderRequest = true,
            deviceOrientationActive = false,
            screenOn = false,
            deviceIdle = false,
        )
        assertEquals(GpsMode.CONTINUOUS, policy.evaluate(10_000L, demand).mode)

        // 1 Hz accurate fixes at the exact same spot for 90s (long red light): must NOT pause GPS.
        for (sec in 1..90) {
            val t = 10_000L + sec * 1_000L
            policy.onGpsFix(FixSample(t, 6f, sfHome.first, sfHome.second), t, 1_000L, screenOn = false)
            val plan = policy.evaluate(t, demand)
            assertEquals("red light sec=$sec", GpsMode.CONTINUOUS, plan.mode)
            assertEquals(1_000L, plan.gpsIntervalMs)
            // Fresh <=10m GPS fix in CONTINUOUS suppresses redundant network scans.
            assertEquals(Long.MAX_VALUE, plan.networkIntervalMs)
        }
        assertFalse(policy.stationary)
    }

    @Test
    fun screenOffFastRequestIndoorsWithNoFixDropsOutOfContinuousAfter45s() {
        val policy = LocationPowerPolicy()
        val demand = Demand(
            gpsRequestedIntervalMs = 2_000L,
            networkRequestedIntervalMs = 10_000L,
            hasFastBinderRequest = true,
            deviceOrientationActive = false,
            screenOn = false,
            deviceIdle = false,
        )
        val start = policy.evaluate(10_000L, demand)
        assertEquals(GpsMode.CONTINUOUS, start.mode)
        assertEquals(45_000L, start.gpsDurationLimitMs)

        // 45s later indoors with zero GPS fixes: must stop continuous GPS and back off.
        val afterTimeout = policy.evaluate(55_000L, demand)
        assertEquals(GpsMode.DUTY_SLEEP, afterTimeout.mode)
        assertEquals(Long.MAX_VALUE, afterTimeout.gpsIntervalMs)
        assertEquals(1, policy.indoorFailures)
        assertTrue(afterTimeout.armSignificantMotion)
    }

    @Test
    fun repeatedFastBurstsCannotResetIndoorNoFixTimeoutIndefinitely() {
        val policy = LocationPowerPolicy()
        val slow = Demand(60_000L, 60_000L, hasFastBinderRequest = false, deviceOrientationActive = false, screenOn = false, deviceIdle = false)
        val burst = Demand(2_000L, 10_000L, hasFastBinderRequest = true, deviceOrientationActive = false, screenOn = false, deviceIdle = false)

        // Alternate 15s slow + 4s fast burst with no GPS fix (Life360 pattern): must trip by 45s.
        var t = 10_000L
        assertEquals(GpsMode.DUTY_ACQUIRE, policy.evaluate(t, slow).mode)
        t += 15_000L
        assertEquals(GpsMode.CONTINUOUS, policy.evaluate(t, burst).mode)
        t += 4_000L
        assertEquals(GpsMode.DUTY_ACQUIRE, policy.evaluate(t, slow).mode)
        t += 15_000L
        assertEquals(GpsMode.CONTINUOUS, policy.evaluate(t, burst).mode)
        t += 4_000L
        assertEquals(GpsMode.DUTY_ACQUIRE, policy.evaluate(t, slow).mode)
        // Total unfixed elapsed is now 38s -> remaining cap must be <= 7s, not a fresh 20s!
        t += 8_000L // 46s total unfixed
        val timedOut = policy.evaluate(t, slow)
        assertEquals(GpsMode.DUTY_SLEEP, timedOut.mode)
        assertEquals(Long.MAX_VALUE, timedOut.gpsIntervalMs)
        assertEquals(1, policy.indoorFailures)
    }

    @Test
    fun poorAccuracyGpsFixesDoNotResetIndoorBackoffOrWatchdog() {
        val policy = LocationPowerPolicy()
        val demand = Demand(
            gpsRequestedIntervalMs = 2_000L,
            networkRequestedIntervalMs = 10_000L,
            hasFastBinderRequest = true,
            deviceOrientationActive = false,
            screenOn = false,
            deviceIdle = false,
        )
        assertEquals(GpsMode.CONTINUOUS, policy.evaluate(10_000L, demand).mode)
        // Marginal 120m fix every 20s must NOT feed the 45s watchdog.
        policy.onGpsFix(FixSample(30_000L, 120f, sfHome.first, sfHome.second), 30_000L, 2_000L, screenOn = false)
        policy.onGpsFix(FixSample(50_000L, 120f, sfHome.first, sfHome.second), 50_000L, 2_000L, screenOn = false)
        val timedOut = policy.evaluate(55_000L, demand)
        assertEquals(GpsMode.DUTY_SLEEP, timedOut.mode)
        assertEquals(1, policy.indoorFailures)

        // Poor fix during later probe must NOT clear indoorFailures.
        policy.onGpsFix(FixSample(176_000L, 80f, sfHome.first, sfHome.second), 176_000L, 60_000L, screenOn = false)
        assertEquals(1, policy.indoorFailures)
    }

    @Test
    fun backgroundSixtySecondRequestDutyCyclesAndKeepsNetworkEnabledDuringSleepAndStationary() {
        val policy = LocationPowerPolicy()
        val demand = Demand(
            gpsRequestedIntervalMs = 60_000L,
            networkRequestedIntervalMs = 60_000L,
            hasFastBinderRequest = false,
            deviceOrientationActive = false,
            screenOn = false,
            deviceIdle = false,
        )
        val acquire = policy.evaluate(100_000L, demand)
        assertEquals(GpsMode.DUTY_ACQUIRE, acquire.mode)
        assertEquals(LocationPowerPolicy.GPS_ACQUIRE_INTERVAL_MS, acquire.gpsIntervalMs)
        assertEquals(LocationPowerPolicy.GPS_ACQUIRE_WINDOW_MS, acquire.gpsDurationLimitMs)

        // First accurate 5m GPS fix -> GPS immediately turns OFF for 60s, network stays ON (not Long.MAX_VALUE),
        // and Significant Motion is NOT armed during normal outdoor sleep.
        policy.onGpsFix(FixSample(103_000L, 5f, sfHome.first, sfHome.second), 103_000L, 60_000L, screenOn = false)
        val sleep1 = policy.evaluate(103_000L, demand)
        assertEquals(GpsMode.DUTY_SLEEP, sleep1.mode)
        assertEquals(Long.MAX_VALUE, sleep1.gpsIntervalMs)
        assertEquals(60_000L, sleep1.networkIntervalMs)
        assertFalse(sleep1.armSignificantMotion)

        // Two more still duty-cycle probes >= 60s apart -> enters STATIONARY_PAUSED while keeping network ON at 180s.
        assertEquals(GpsMode.DUTY_ACQUIRE, policy.evaluate(164_000L, demand).mode)
        policy.onGpsFix(FixSample(166_000L, 5f, sfHome.first, sfHome.second), 166_000L, 60_000L, screenOn = false)
        assertFalse(policy.stationary)
        assertEquals(GpsMode.DUTY_ACQUIRE, policy.evaluate(227_000L, demand).mode)
        policy.onGpsFix(FixSample(229_000L, 5f, sfHome.first, sfHome.second), 229_000L, 60_000L, screenOn = false)
        assertTrue(policy.stationary)
        val paused = policy.evaluate(229_000L, demand)
        assertEquals(GpsMode.STATIONARY_PAUSED, paused.mode)
        assertEquals(Long.MAX_VALUE, paused.gpsIntervalMs)
        assertEquals(LocationPowerPolicy.STATIONARY_NETWORK_MIN_INTERVAL_MS, paused.networkIntervalMs)
        assertTrue(paused.armSignificantMotion)
    }

    @Test
    fun missingSignificantMotionSensorSchedulesBoundedRecoveryProbe() {
        val policy = LocationPowerPolicy()
        val demand = Demand(
            gpsRequestedIntervalMs = 60_000L,
            networkRequestedIntervalMs = 60_000L,
            hasFastBinderRequest = false,
            deviceOrientationActive = false,
            screenOn = false,
            deviceIdle = false,
            significantMotionAvailable = false,
        )
        // Drive into stationary via 2 indoor timeouts.
        policy.evaluate(10_000L, demand)
        policy.evaluate(30_000L, demand)
        policy.evaluate(150_000L, demand)
        val paused = policy.evaluate(170_000L, demand)
        assertEquals(GpsMode.STATIONARY_PAUSED, paused.mode)
        assertEquals(LocationPowerPolicy.NO_MOTION_SENSOR_RECOVERY_MS, paused.nextEvaluationDelayMs)

        // When recovery timer fires 15 min later, policy probes GPS instead of stranding forever.
        val recovered = policy.evaluate(170_000L + LocationPowerPolicy.NO_MOTION_SENSOR_RECOVERY_MS, demand)
        assertEquals(GpsMode.DUTY_ACQUIRE, recovered.mode)
    }

    @Test
    fun freshOneShotRequestAcquiresGpsDuringStationaryPauseWhenNoFreshWifiFix() {
        val policy = LocationPowerPolicy()
        val bg = Demand(60_000L, 60_000L, hasFastBinderRequest = false, deviceOrientationActive = false, screenOn = false, deviceIdle = false)
        policy.evaluate(10_000L, bg)
        policy.evaluate(30_000L, bg)
        policy.evaluate(150_000L, bg)
        assertEquals(GpsMode.STATIONARY_PAUSED, policy.evaluate(170_000L, bg).mode)

        // Fresh 10s getCurrentLocation arrives with no fresh accurate Wi-Fi fix -> gets bounded GPS window.
        val oneShot = Demand(
            gpsRequestedIntervalMs = 1_000L,
            networkRequestedIntervalMs = 10_000L,
            hasFastBinderRequest = true,
            hasOneShotRequest = true,
            oneShotDurationMs = 10_000L,
            deviceOrientationActive = false,
            screenOn = false,
            deviceIdle = false,
        )
        val plan = policy.evaluate(200_000L, oneShot)
        assertEquals(GpsMode.DUTY_ACQUIRE, plan.mode)
        assertEquals(10_000L, plan.gpsDurationLimitMs)
    }

    @Test
    fun indoorFailuresBackOffPauseAndRateLimitMotionReprobes() {
        val policy = LocationPowerPolicy()
        val demand = Demand(
            gpsRequestedIntervalMs = 60_000L,
            networkRequestedIntervalMs = 60_000L,
            hasFastBinderRequest = false,
            deviceOrientationActive = false,
            screenOn = false,
            deviceIdle = false,
        )
        // First 20s indoor window times out -> 2 min backoff + INDOOR_WIFI when accurate Wi-Fi exists.
        assertEquals(GpsMode.DUTY_ACQUIRE, policy.evaluate(10_000L, demand).mode)
        policy.onNetworkFix(FixSample(25_000L, 8f, sfHome.first, sfHome.second), 25_000L)
        val fail1 = policy.evaluate(30_000L, demand)
        assertEquals(1, policy.indoorFailures)
        assertEquals(GpsMode.INDOOR_WIFI, fail1.mode)
        assertEquals(Long.MAX_VALUE, fail1.gpsIntervalMs)
        assertEquals(120_000L, fail1.nextEvaluationDelayMs)

        // Life360's 2s screen-off heartbeat burst indoors must NOT wake GPS while indoorFailures > 0.
        val burst = policy.evaluate(50_000L, demand.copy(gpsRequestedIntervalMs = 2_000L, hasFastBinderRequest = true))
        assertEquals(GpsMode.INDOOR_WIFI, burst.mode)
        assertEquals(Long.MAX_VALUE, burst.gpsIntervalMs)

        // Second 20s indoor window times out -> stationary pause + Significant Motion armed.
        assertEquals(GpsMode.DUTY_ACQUIRE, policy.evaluate(150_000L, demand).mode)
        val fail2 = policy.evaluate(170_000L, demand)
        assertEquals(2, policy.indoorFailures)
        assertTrue(policy.stationary)
        assertEquals(GpsMode.STATIONARY_PAUSED, fail2.mode)
        assertNull(fail2.nextEvaluationDelayMs)

        // Motion 10s after failed probe (walking inside a building) is rate-limited to MIN_MOTION_REPROBE_GAP_MS.
        policy.onSignificantMotion(180_000L)
        assertFalse(policy.stationary)
        val rateLimited = policy.evaluate(180_000L, demand)
        assertNotEquals(GpsMode.DUTY_ACQUIRE, rateLimited.mode)
        assertEquals(Long.MAX_VALUE, rateLimited.gpsIntervalMs)

        // After MIN_MOTION_REPROBE_GAP_MS (120s since 170s = 290s), GPS probes again.
        val resumed = policy.evaluate(290_000L, demand)
        assertEquals(GpsMode.DUTY_ACQUIRE, resumed.mode)
    }

    @Test
    fun screenOnCapsIndoorBackoffAndRespectsTwentySecondInterval() {
        val policy = LocationPowerPolicy()
        val bg = Demand(60_000L, 60_000L, hasFastBinderRequest = false, deviceOrientationActive = false, screenOn = false, deviceIdle = false)
        // Build up 2 indoor failures -> 5m backoff + stationary.
        policy.evaluate(10_000L, bg)
        policy.evaluate(30_000L, bg)
        policy.evaluate(150_000L, bg)
        policy.evaluate(170_000L, bg)
        assertTrue(policy.stationary)

        // User turns screen on 10s later with a 20s screen-on request -> probes immediately, then sleeps 20s (not 60s).
        policy.onScreenChanged(true, 180_000L)
        val fg20s = Demand(20_000L, 20_000L, hasFastBinderRequest = false, deviceOrientationActive = false, screenOn = true, deviceIdle = false)
        assertEquals(GpsMode.DUTY_ACQUIRE, policy.evaluate(180_000L, fg20s).mode)
        policy.onGpsFix(FixSample(183_000L, 6f, sfHome.first, sfHome.second), 183_000L, 20_000L, screenOn = true)
        val sleep = policy.evaluate(183_000L, fg20s)
        assertEquals(GpsMode.DUTY_SLEEP, sleep.mode)
        assertEquals(20_000L, sleep.nextEvaluationDelayMs)
    }

    @Test
    fun cumulativeSmallNetworkStepsWakeFromStationaryAndDozeExitClearsDozeStationary() {
        val policy = LocationPowerPolicy()
        val demand = Demand(60_000L, 60_000L, hasFastBinderRequest = false, deviceOrientationActive = false, screenOn = false, deviceIdle = false)

        // Enter stationary via indoor failures with anchor at sfHome.
        policy.onNetworkFix(FixSample(5_000L, 10f, sfHome.first, sfHome.second), 5_000L)
        policy.evaluate(10_000L, demand)
        policy.evaluate(30_000L, demand)
        policy.evaluate(150_000L, demand)
        assertEquals(GpsMode.STATIONARY_PAUSED, policy.evaluate(170_000L, demand).mode)

        // Walk 3 small ~60m steps northward (each < 100m consecutive, total ~180m from anchor) -> wakes policy!
        var woke = false
        for (step in 1..3) {
            val lat = sfHome.first + step * 0.00055 // ~61m per step
            if (policy.onNetworkFix(FixSample(200_000L + step * 60_000L, 10f, lat, sfHome.second), 200_000L + step * 60_000L)) {
                woke = true
                break
            }
        }
        assertTrue("cumulative network movement from anchor must wake stationary", woke)
        assertFalse(policy.stationary)
        assertEquals(GpsMode.DUTY_ACQUIRE, policy.evaluate(400_000L, demand).mode)

        // Entering and exiting Doze when not previously stationary must not leave stationary latched.
        policy.onDeviceIdleChanged(true, 410_000L)
        assertEquals(GpsMode.DOZE_PAUSED, policy.evaluate(410_000L, demand.copy(deviceIdle = true)).mode)
        policy.onDeviceIdleChanged(false, 420_000L)
        assertFalse(policy.stationary)
    }

    @Test
    fun highAccuracyCheckDelayAvoidsOneSecondSpinForInfiniteRequests() {
        assertEquals(
            LocationRequestManager.HIGH_ACCURACY_CHECK_SCREEN_ON_MS,
            LocationRequestManager.highAccuracyCheckDelayMs(screenOn = true, nearestFiniteRemainingMs = null),
        )
        assertEquals(
            LocationRequestManager.HIGH_ACCURACY_CHECK_SCREEN_OFF_MS,
            LocationRequestManager.highAccuracyCheckDelayMs(screenOn = false, nearestFiniteRemainingMs = null),
        )
        assertEquals(
            5_000L,
            LocationRequestManager.highAccuracyCheckDelayMs(screenOn = false, nearestFiniteRemainingMs = 5_000L),
        )
        assertEquals(
            LocationRequestManager.HIGH_ACCURACY_CHECK_MIN_MS,
            LocationRequestManager.highAccuracyCheckDelayMs(screenOn = true, nearestFiniteRemainingMs = 10L),
        )
    }

    @Test
    fun foregroundScreenOnReusesRecentGpsFixWhenDroppingToBackground() {
        val policy = LocationPowerPolicy()
        val fg = Demand(1_000L, 10_000L, hasFastBinderRequest = true, deviceOrientationActive = false, screenOn = true, deviceIdle = false)
        assertEquals(GpsMode.CONTINUOUS, policy.evaluate(10_000L, fg).mode)
        policy.onGpsFix(FixSample(12_000L, 5f, sfHome.first, sfHome.second), 12_000L, 1_000L, screenOn = true)

        // Foreground app closes 3s later, leaving 60s background app -> sleeps for remaining 57s.
        val bg = Demand(60_000L, 60_000L, hasFastBinderRequest = false, deviceOrientationActive = false, screenOn = false, deviceIdle = false)
        val plan = policy.evaluate(15_000L, bg)
        assertEquals(GpsMode.DUTY_SLEEP, plan.mode)
        assertEquals(Long.MAX_VALUE, plan.gpsIntervalMs)
        assertNotNull(plan.nextEvaluationDelayMs)
        assertEquals(57_000L, plan.nextEvaluationDelayMs)
    }
}
