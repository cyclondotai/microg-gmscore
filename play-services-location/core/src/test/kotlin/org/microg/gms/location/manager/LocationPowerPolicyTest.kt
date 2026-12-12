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
    fun screenOnFastPendingIntentRunsContinuousWithoutThrashing() {
        val policy = LocationPowerPolicy()
        val demand = Demand(
            gpsRequestedIntervalMs = 1_000L,
            networkRequestedIntervalMs = 10_000L,
            hasFastBinderRequest = false,
            deviceOrientationActive = false,
            screenOn = true,
            deviceIdle = false,
        )
        val plan = policy.evaluate(10_000L, demand)
        assertEquals(GpsMode.CONTINUOUS, plan.mode)
        assertEquals(1_000L, plan.gpsIntervalMs)
        policy.onGpsFix(FixSample(11_000L, 5f, sfHome.first, sfHome.second), 11_000L, 1_000L, screenOn = true)
        val next = policy.evaluate(11_000L, demand)
        assertEquals(GpsMode.CONTINUOUS, next.mode)
        assertEquals(Long.MAX_VALUE, next.networkIntervalMs)
        // Must schedule re-evaluation when 5s network suppression expires in case GPS drops.
        assertEquals(LocationPowerPolicy.NETWORK_OFF_GPS_AGE_MS, next.nextEvaluationDelayMs)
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
    fun burstWithGoodFixFollowedBySlowDoesNotRecordPhantomIndoorFailure() {
        val policy = LocationPowerPolicy()
        val burst = Demand(2_000L, 10_000L, hasFastBinderRequest = true, deviceOrientationActive = false, screenOn = false, deviceIdle = false)
        val slow = Demand(60_000L, 60_000L, hasFastBinderRequest = false, deviceOrientationActive = false, screenOn = false, deviceIdle = false)

        // Screen-off fast burst gets a good fix at t=15s, then drops back to 60s background.
        assertEquals(GpsMode.CONTINUOUS, policy.evaluate(10_000L, burst).mode)
        policy.onGpsFix(FixSample(15_000L, 5f, sfHome.first, sfHome.second), 15_000L, 2_000L, screenOn = false)
        assertEquals(GpsMode.CONTINUOUS, policy.evaluate(15_000L, burst).mode)

        val sleep = policy.evaluate(16_000L, slow)
        assertEquals(GpsMode.DUTY_SLEEP, sleep.mode)
        assertEquals(0, policy.indoorFailures)

        // 60s after fix (t=75s), next duty probe must actually acquire GPS, never record a phantom failure!
        val acquire = policy.evaluate(75_000L, slow)
        assertEquals(GpsMode.DUTY_ACQUIRE, acquire.mode)
        assertEquals(0, policy.indoorFailures)
        assertEquals(LocationPowerPolicy.GPS_ACQUIRE_WINDOW_MS, acquire.gpsDurationLimitMs)
    }

    @Test
    fun longDemandAbsenceClearsStaleUnfixedTimerOnReturn() {
        val policy = LocationPowerPolicy()
        val fast = Demand(2_000L, 10_000L, hasFastBinderRequest = true, deviceOrientationActive = false, screenOn = false, deviceIdle = false)
        val none = Demand(Long.MAX_VALUE, Long.MAX_VALUE, hasFastBinderRequest = false, deviceOrientationActive = false, screenOn = false, deviceIdle = false)

        // Start unfixed for 20s, then demand disappears completely.
        assertEquals(GpsMode.CONTINUOUS, policy.evaluate(10_000L, fast).mode)
        assertEquals(GpsMode.OFF, policy.evaluate(30_000L, none).mode)

        // 1 hour later, new session starts -> must get full 45s continuous window, not immediate failure!
        val resumed = policy.evaluate(3_630_000L, fast)
        assertEquals(GpsMode.CONTINUOUS, resumed.mode)
        assertEquals(LocationPowerPolicy.CONTINUOUS_NO_FIX_TIMEOUT_MS, resumed.gpsDurationLimitMs)
        assertEquals(0, policy.indoorFailures)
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
        // Total unfixed elapsed is now 38s -> remaining cap must be <= 7s!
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
    fun backgroundSixtySecondRequestDutyCyclesAndShortensSleepWhenFasterRequestArrives() {
        val policy = LocationPowerPolicy()
        val demand30m = Demand(
            gpsRequestedIntervalMs = 1_800_000L,
            networkRequestedIntervalMs = 1_800_000L,
            hasFastBinderRequest = false,
            deviceOrientationActive = false,
            screenOn = false,
            deviceIdle = false,
        )
        // Cold start gets 30s acquire window.
        val acquire = policy.evaluate(100_000L, demand30m)
        assertEquals(GpsMode.DUTY_ACQUIRE, acquire.mode)
        assertEquals(LocationPowerPolicy.GPS_ACQUIRE_INTERVAL_MS, acquire.gpsIntervalMs)
        assertEquals(LocationPowerPolicy.GPS_COLD_ACQUIRE_WINDOW_MS, acquire.gpsDurationLimitMs)

        // Accurate 5m fix -> sleeps for 30m, network stays ON, Significant Motion NOT armed.
        policy.onGpsFix(FixSample(103_000L, 5f, sfHome.first, sfHome.second), 103_000L, 1_800_000L, screenOn = false)
        val sleep30m = policy.evaluate(103_000L, demand30m)
        assertEquals(GpsMode.DUTY_SLEEP, sleep30m.mode)
        assertEquals(1_800_000L, sleep30m.nextEvaluationDelayMs)
        assertEquals(1_800_000L, sleep30m.networkIntervalMs)
        assertFalse(sleep30m.armSignificantMotion)

        // 61s later, a 60s request arrives -> must wake immediately instead of sleeping 29 min!
        val demand60s = demand30m.copy(gpsRequestedIntervalMs = 60_000L, networkRequestedIntervalMs = 60_000L)
        val acquire2 = policy.evaluate(164_000L, demand60s)
        assertEquals(GpsMode.DUTY_ACQUIRE, acquire2.mode)
        // Warm probe uses 20s window.
        assertEquals(LocationPowerPolicy.GPS_ACQUIRE_WINDOW_MS, acquire2.gpsDurationLimitMs)

        // Two more still duty-cycle probes >= 60s apart -> enters STATIONARY_PAUSED with network ON at 180s.
        policy.onGpsFix(FixSample(166_000L, 5f, sfHome.first, sfHome.second), 166_000L, 60_000L, screenOn = false)
        assertFalse(policy.stationary)
        assertEquals(GpsMode.DUTY_ACQUIRE, policy.evaluate(227_000L, demand60s).mode)
        policy.onGpsFix(FixSample(229_000L, 5f, sfHome.first, sfHome.second), 229_000L, 60_000L, screenOn = false)
        assertTrue(policy.stationary)
        val paused = policy.evaluate(229_000L, demand60s)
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
        // Drive into stationary via 2 indoor timeouts (30s cold + 20s warm).
        policy.evaluate(10_000L, demand)
        policy.evaluate(40_000L, demand)
        policy.evaluate(160_000L, demand)
        val paused = policy.evaluate(180_000L, demand)
        assertEquals(GpsMode.STATIONARY_PAUSED, paused.mode)
        assertEquals(LocationPowerPolicy.NO_MOTION_SENSOR_RECOVERY_MS, paused.nextEvaluationDelayMs)

        // When recovery timer fires 15 min later, policy probes GPS instead of stranding forever.
        val recovered = policy.evaluate(180_000L + LocationPowerPolicy.NO_MOTION_SENSOR_RECOVERY_MS, demand)
        assertEquals(GpsMode.DUTY_ACQUIRE, recovered.mode)
    }

    @Test
    fun defaultCurrentLocationWithZeroMaxAgeAcquiresDuringStationaryAndShortExpiryDoesNotPoisonBackoff() {
        val policy = LocationPowerPolicy()
        val bg = Demand(60_000L, 60_000L, hasFastBinderRequest = false, deviceOrientationActive = false, screenOn = false, deviceIdle = false)
        policy.onNetworkFix(FixSample(190_000L, 12f, sfHome.first, sfHome.second), 190_000L)
        policy.evaluate(10_000L, bg)
        policy.evaluate(40_000L, bg)
        policy.evaluate(160_000L, bg)
        assertEquals(GpsMode.STATIONARY_PAUSED, policy.evaluate(180_000L, bg).mode)

        // Default getCurrentLocation (oneShotDeadlineElapsedMs=Long.MAX_VALUE, maxUpdateAgeMs=0) arrives while
        // stationary with a 10s-old Wi-Fi fix: must NOT be suppressed by cached Wi-Fi and must acquire GPS!
        val defaultOneShot = Demand(
            gpsRequestedIntervalMs = 1_000L,
            networkRequestedIntervalMs = 10_000L,
            hasFastBinderRequest = false,
            hasOneShotRequest = true,
            oneShotDeadlineElapsedMs = Long.MAX_VALUE,
            oneShotMaxUpdateAgeMs = 0L,
            deviceOrientationActive = false,
            screenOn = false,
            deviceIdle = false,
        )
        val plan = policy.evaluate(200_000L, defaultOneShot)
        assertEquals(GpsMode.DUTY_ACQUIRE, plan.mode)
        assertEquals(LocationPowerPolicy.GPS_ACQUIRE_WINDOW_MS, plan.gpsDurationLimitMs)

        // Fresh policy: a short 5s one-shot expiring must NOT increment indoorFailures or disrupt coexisting nav!
        val policy2 = LocationPowerPolicy()
        val shortOneShot = defaultOneShot.copy(oneShotDeadlineElapsedMs = 15_000L)
        assertEquals(GpsMode.DUTY_ACQUIRE, policy2.evaluate(10_000L, shortOneShot).mode)
        policy2.evaluate(15_000L, shortOneShot)
        assertEquals(0, policy2.indoorFailures)
        assertFalse(policy2.stationary)

        // Coexisting screen-off navigation + one-shot keeps navigation in CONTINUOUS.
        val navPlusOneShot = shortOneShot.copy(hasFastBinderRequest = true)
        assertEquals(GpsMode.CONTINUOUS, policy2.evaluate(20_000L, navPlusOneShot).mode)

        // Screen-on standalone one-shot stays bounded in DUTY_ACQUIRE, not unbounded CONTINUOUS.
        val policy3 = LocationPowerPolicy()
        val screenOnOneShot = defaultOneShot.copy(screenOn = true, oneShotDeadlineElapsedMs = 40_000L)
        val fgPlan = policy3.evaluate(10_000L, screenOnOneShot)
        assertEquals(GpsMode.DUTY_ACQUIRE, fgPlan.mode)
        assertEquals(30_000L, fgPlan.gpsDurationLimitMs)
    }

    @Test
    fun serialCancelledShortOneShotsCannotDefeatIndoorBackoffAndAbsoluteDeadlineDoesNotDoubleShrink() {
        val policy = LocationPowerPolicy()
        val none = Demand(Long.MAX_VALUE, Long.MAX_VALUE, hasFastBinderRequest = false, deviceOrientationActive = false, screenOn = false, deviceIdle = false)

        // 10 serial 5s one-shots cancelled right before expiry with 1s gaps -> must hit 45s cumulative indoor cap!
        var t = 10_000L
        var tripped = false
        for (i in 0 until 12) {
            val shot = Demand(
                gpsRequestedIntervalMs = 1_000L,
                networkRequestedIntervalMs = 10_000L,
                hasFastBinderRequest = false,
                hasOneShotRequest = true,
                oneShotDeadlineElapsedMs = t + 5_000L,
                oneShotMaxUpdateAgeMs = 0L,
                deviceOrientationActive = false,
                screenOn = false,
                deviceIdle = false,
            )
            val startPlan = policy.evaluate(t, shot)
            if (startPlan.mode != GpsMode.DUTY_ACQUIRE) {
                tripped = true
                break
            }
            t += 4_500L
            val midPlan = policy.evaluate(t, shot)
            if (midPlan.mode != GpsMode.DUTY_ACQUIRE) {
                tripped = true
                break
            }
            t += 500L
            policy.evaluate(t, none)
            t += 1_000L
        }
        assertTrue("serial cancelled 5s one-shots must trip indoor backoff", tripped)
        assertTrue(policy.indoorFailures >= 1)

        // Absolute deadline: mid-window re-evaluation at t=12s on a 30s one-shot keeps full 18s remaining (not shrunk twice).
        val policy2 = LocationPowerPolicy()
        val thirtySecShot = Demand(
            gpsRequestedIntervalMs = 1_000L,
            networkRequestedIntervalMs = 10_000L,
            hasFastBinderRequest = false,
            hasOneShotRequest = true,
            oneShotDeadlineElapsedMs = 40_000L,
            oneShotMaxUpdateAgeMs = 0L,
            deviceOrientationActive = false,
            screenOn = false,
            deviceIdle = false,
        )
        assertEquals(30_000L, policy2.evaluate(10_000L, thirtySecShot).gpsDurationLimitMs)
        assertEquals(18_000L, policy2.evaluate(22_000L, thirtySecShot).gpsDurationLimitMs)
        assertEquals(1_000L, policy2.evaluate(39_000L, thirtySecShot).gpsDurationLimitMs)
    }

    @Test
    fun slowIndoorRequestRespectsIntervalUnderMotionAndWatchdogTripsAt45sNot90s() {
        // 600s indoor request with frequent hardware motion must not retry every 120s.
        val policy = LocationPowerPolicy()
        val slow10m = Demand(600_000L, 600_000L, hasFastBinderRequest = false, deviceOrientationActive = false, screenOn = false, deviceIdle = false)
        assertEquals(GpsMode.DUTY_ACQUIRE, policy.evaluate(10_000L, slow10m).mode)
        assertEquals(GpsMode.DUTY_SLEEP, policy.evaluate(40_000L, slow10m).mode)
        policy.onSignificantMotion(170_000L)
        val afterMotion = policy.evaluate(170_000L, slow10m)
        assertEquals(GpsMode.DUTY_SLEEP, afterMotion.mode)
        assertEquals(Long.MAX_VALUE, afterMotion.gpsIntervalMs)
        // Must wait until lastFailed (40s) + 600s = 640s -> remaining 470s.
        assertEquals(470_000L, afterMotion.nextEvaluationDelayMs)

        // Screen-off continuous watchdog trips at 45s after last good fix (not 90s), and a trailing >50m fix
        // does not erase lastGoodGpsFix.
        val policy2 = LocationPowerPolicy()
        val nav = Demand(1_000L, 10_000L, hasFastBinderRequest = true, deviceOrientationActive = false, screenOn = false, deviceIdle = false)
        assertEquals(GpsMode.CONTINUOUS, policy2.evaluate(10_000L, nav).mode)
        policy2.onGpsFix(FixSample(20_000L, 6f, sfHome.first, sfHome.second), 20_000L, 1_000L, screenOn = false)
        assertEquals(GpsMode.CONTINUOUS, policy2.evaluate(20_000L, nav).mode)
        // Trailing 120m fix at t=30s must not erase the good fix at t=20s.
        policy2.onGpsFix(FixSample(30_000L, 120f, sfHome.first, sfHome.second), 30_000L, 1_000L, screenOn = false)
        assertEquals(GpsMode.CONTINUOUS, policy2.evaluate(30_000L, nav).mode)
        // Exactly 45s after the last good fix (t=65s): must trip immediately, not wait until t=110s!
        val tripped = policy2.evaluate(65_000L, nav)
        assertEquals(GpsMode.DUTY_SLEEP, tripped.mode)
        assertEquals(1, policy2.indoorFailures)
    }

    @Test
    fun staleGoodFixFromEarlierSessionAndImmediateScreenOffNavStillGetFull45sGrace() {
        val policy = LocationPowerPolicy()
        val navScreenOff = Demand(1_000L, 10_000L, hasFastBinderRequest = true, deviceOrientationActive = false, screenOn = false, deviceIdle = false)
        val navScreenOn = navScreenOff.copy(screenOn = true)
        val none = Demand(Long.MAX_VALUE, Long.MAX_VALUE, hasFastBinderRequest = false, deviceOrientationActive = false, screenOn = false, deviceIdle = false)

        // Session 1 gets a good fix at t=20s, then stops.
        assertEquals(GpsMode.CONTINUOUS, policy.evaluate(10_000L, navScreenOff).mode)
        policy.onGpsFix(FixSample(20_000L, 5f, sfHome.first, sfHome.second), 20_000L, 1_000L, screenOn = false)
        assertEquals(GpsMode.CONTINUOUS, policy.evaluate(20_000L, navScreenOff).mode)
        assertEquals(GpsMode.OFF, policy.evaluate(30_000L, none).mode)

        // 1 hour later, new screen-off session starts and receives a coarse 80m fix at t+5s: must stay CONTINUOUS!
        val t1 = 3_630_000L
        assertEquals(GpsMode.CONTINUOUS, policy.evaluate(t1, navScreenOff).mode)
        policy.onGpsFix(FixSample(t1 + 5_000L, 80f, sfHome.first, sfHome.second), t1 + 5_000L, 1_000L, screenOn = false)
        val afterCoarse = policy.evaluate(t1 + 5_000L, navScreenOff)
        assertEquals(GpsMode.CONTINUOUS, afterCoarse.mode)
        assertEquals(40_000L, afterCoarse.gpsDurationLimitMs)
        assertEquals(0, policy.indoorFailures)

        // Screen-on nav starts with a 2-hour-old stale good fix, then user locks screen immediately: must get full 45s grace!
        val t2 = 7_230_000L
        policy.onScreenChanged(true, t2)
        assertEquals(GpsMode.CONTINUOUS, policy.evaluate(t2, navScreenOn).mode)
        policy.onScreenChanged(false, t2 + 2_000L)
        val afterLock = policy.evaluate(t2 + 2_000L, navScreenOff)
        assertEquals(GpsMode.CONTINUOUS, afterLock.mode)
        assertEquals(45_000L, afterLock.gpsDurationLimitMs)
        assertEquals(0, policy.indoorFailures)
    }

    @Test
    fun cancelledOneShotsAlongsideStanding60sRequestStillTripBackoffAndDoNotDowngradeForegroundPendingIntent() {
        val policy = LocationPowerPolicy()
        val bg60 = Demand(60_000L, 60_000L, hasFastBinderRequest = false, deviceOrientationActive = false, screenOn = false, deviceIdle = false)

        // Drive standing 60s request into STATIONARY_PAUSED.
        policy.evaluate(10_000L, bg60)
        policy.evaluate(40_000L, bg60)
        policy.evaluate(160_000L, bg60)
        assertEquals(GpsMode.STATIONARY_PAUSED, policy.evaluate(180_000L, bg60).mode)
        val failuresBefore = policy.indoorFailures

        // Replay 16 cancelled 5s one-shots alongside the standing 60s request (returning to STATIONARY_PAUSED between each).
        var t = 200_000L
        var gpsOnMs = 0L
        for (i in 0 until 16) {
            val withOneShot = bg60.copy(
                gpsRequestedIntervalMs = 1_000L,
                networkRequestedIntervalMs = 10_000L,
                hasOneShotRequest = true,
                oneShotDeadlineElapsedMs = t + 5_000L,
                oneShotMaxUpdateAgeMs = 0L,
            )
            val start = policy.evaluate(t, withOneShot)
            if (start.mode == GpsMode.DUTY_ACQUIRE) {
                gpsOnMs += 4_500L
                val mid = policy.evaluate(t + 4_500L, withOneShot)
                if (mid.mode != GpsMode.DUTY_ACQUIRE) break
            }
            t += 4_500L
            // Cancelled -> back to standing 60s request (STATIONARY_PAUSED).
            assertEquals(GpsMode.STATIONARY_PAUSED, policy.evaluate(t, bg60).mode)
            t += 1_000L
        }
        assertTrue("standing 60s + cancelled 5s one-shots must record another indoor failure (gpsOnMs=$gpsOnMs)", policy.indoorFailures > failuresBefore)
        assertTrue("cumulative GPS on-time must stay bounded (was ${gpsOnMs}ms)", gpsOnMs <= 50_000L)

        // Foreground fast PendingIntent + coexisting one-shot stays CONTINUOUS.
        val policy2 = LocationPowerPolicy()
        val fgPendingPlusOneShot = Demand(
            gpsRequestedIntervalMs = 1_000L,
            networkRequestedIntervalMs = 10_000L,
            hasFastBinderRequest = false,
            hasNonOneShotFastRequest = true,
            hasOneShotRequest = true,
            oneShotDeadlineElapsedMs = 30_000L,
            deviceOrientationActive = false,
            screenOn = true,
            deviceIdle = false,
        )
        assertEquals(GpsMode.CONTINUOUS, policy2.evaluate(10_000L, fgPendingPlusOneShot).mode)
    }

    @Test
    fun indoorFailuresBackOffPauseAndKeepFastRequestsDutyCycledAfterHardwareMotion() {
        val policy = LocationPowerPolicy()
        val demand = Demand(
            gpsRequestedIntervalMs = 60_000L,
            networkRequestedIntervalMs = 60_000L,
            hasFastBinderRequest = false,
            deviceOrientationActive = false,
            screenOn = false,
            deviceIdle = false,
        )
        // First 30s cold indoor window times out -> 2 min backoff + INDOOR_WIFI when accurate Wi-Fi exists.
        assertEquals(GpsMode.DUTY_ACQUIRE, policy.evaluate(10_000L, demand).mode)
        policy.onNetworkFix(FixSample(35_000L, 8f, sfHome.first, sfHome.second), 35_000L)
        val fail1 = policy.evaluate(40_000L, demand)
        assertEquals(1, policy.indoorFailures)
        assertEquals(GpsMode.INDOOR_WIFI, fail1.mode)
        assertEquals(Long.MAX_VALUE, fail1.gpsIntervalMs)
        assertEquals(120_000L, fail1.nextEvaluationDelayMs)

        // Life360's 2s screen-off heartbeat burst indoors must NOT wake GPS while indoorFailures > 0.
        val fastDemand = demand.copy(gpsRequestedIntervalMs = 2_000L, hasFastBinderRequest = true)
        val burst = policy.evaluate(50_000L, fastDemand)
        assertEquals(GpsMode.INDOOR_WIFI, burst.mode)
        assertEquals(Long.MAX_VALUE, burst.gpsIntervalMs)

        // Second 20s indoor window times out -> stationary pause + Significant Motion armed.
        assertEquals(GpsMode.DUTY_ACQUIRE, policy.evaluate(160_000L, demand).mode)
        val fail2 = policy.evaluate(180_000L, demand)
        assertEquals(2, policy.indoorFailures)
        assertTrue(policy.stationary)
        assertEquals(GpsMode.STATIONARY_PAUSED, fail2.mode)
        assertNull(fail2.nextEvaluationDelayMs)

        // Hardware motion 10s after failed probe (walking inside a building) keeps indoorFailures >= 1
        // and enforces MIN_MOTION_REPROBE_GAP_MS even for fast screen-off requests!
        policy.onSignificantMotion(190_000L)
        assertFalse(policy.stationary)
        assertTrue(policy.indoorFailures >= 1)
        val rateLimitedFast = policy.evaluate(190_000L, fastDemand)
        assertNotEquals(GpsMode.CONTINUOUS, rateLimitedFast.mode)
        assertEquals(Long.MAX_VALUE, rateLimitedFast.gpsIntervalMs)

        // After MIN_MOTION_REPROBE_GAP_MS (120s since 180s = 300s), GPS runs a bounded DUTY_ACQUIRE probe,
        // NOT unbounded CONTINUOUS, until a real good GPS fix arrives.
        val resumed = policy.evaluate(300_000L, fastDemand)
        assertEquals(GpsMode.DUTY_ACQUIRE, resumed.mode)
        assertEquals(LocationPowerPolicy.GPS_ACQUIRE_WINDOW_MS, resumed.gpsDurationLimitMs)
    }

    @Test
    fun screenOnCapsIndoorBackoffEvenWhileScreenStaysOnAndRespectsTwentySecondInterval() {
        val policy = LocationPowerPolicy()
        val fg20s = Demand(20_000L, 20_000L, hasFastBinderRequest = false, deviceOrientationActive = false, screenOn = true, deviceIdle = false)

        // Repeated indoor failures while screen stays on must stay capped at SCREEN_ON_MAX_BACKOFF_MS (3m), not 30m.
        var t = 10_000L
        for (attempt in 1..5) {
            val acq = policy.evaluate(t, fg20s)
            assertEquals(GpsMode.DUTY_ACQUIRE, acq.mode)
            t += acq.gpsDurationLimitMs!!
            val sleep = policy.evaluate(t, fg20s)
            assertEquals(GpsMode.DUTY_SLEEP, sleep.mode)
            assertTrue("screen-on backoff attempt=$attempt was ${sleep.nextEvaluationDelayMs}", sleep.nextEvaluationDelayMs!! <= LocationPowerPolicy.SCREEN_ON_MAX_BACKOFF_MS)
            t += sleep.nextEvaluationDelayMs!!
        }

        // Once a fix arrives, 20s screen-on request sleeps 20s (not 60s).
        assertEquals(GpsMode.DUTY_ACQUIRE, policy.evaluate(t, fg20s).mode)
        policy.onGpsFix(FixSample(t + 3_000L, 6f, sfHome.first, sfHome.second), t + 3_000L, 20_000L, screenOn = true)
        val sleep = policy.evaluate(t + 3_000L, fg20s)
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
        policy.evaluate(40_000L, demand)
        policy.evaluate(160_000L, demand)
        assertEquals(GpsMode.STATIONARY_PAUSED, policy.evaluate(180_000L, demand).mode)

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
