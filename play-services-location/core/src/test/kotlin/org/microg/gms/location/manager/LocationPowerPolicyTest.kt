/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */

package org.microg.gms.location.manager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        assertNull(plan.nextEvaluationDelayMs)
        assertFalse(plan.armSignificantMotion)
    }

    @Test
    fun screenOffMovingNavigationStaysContinuousWhileFixesArrive() {
        val policy = LocationPowerPolicy()
        val demand = Demand(
            gpsRequestedIntervalMs = 1_000L,
            networkRequestedIntervalMs = 10_000L,
            hasFastBinderRequest = true,
            deviceOrientationActive = false,
            screenOn = false,
            deviceIdle = false,
        )
        val p1 = policy.evaluate(10_000L, demand)
        assertEquals(GpsMode.CONTINUOUS, p1.mode)
        assertEquals(1_000L, p1.gpsIntervalMs)

        // Fresh GPS fixes arrive while cycling outdoors.
        policy.onGpsFix(FixSample(35_000L, 6f, sfHome.first, sfHome.second), 35_000L, 1_000L, screenOn = false)
        val p2 = policy.evaluate(70_000L, demand)
        assertEquals(GpsMode.CONTINUOUS, p2.mode)
        assertEquals(1_000L, p2.gpsIntervalMs)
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

        // 45s later indoors with zero GPS fixes: must stop continuous GPS and back off.
        val afterTimeout = policy.evaluate(55_000L, demand)
        assertEquals(GpsMode.DUTY_SLEEP, afterTimeout.mode)
        assertEquals(Long.MAX_VALUE, afterTimeout.gpsIntervalMs)
        assertEquals(1, policy.indoorFailures)
        assertTrue(afterTimeout.armSignificantMotion)
    }

    @Test
    fun backgroundSixtySecondRequestDutyCyclesAndShutsGpsOffOnFix() {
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
        assertEquals(LocationPowerPolicy.GPS_ACQUIRE_WINDOW_MS, acquire.nextEvaluationDelayMs)

        // Good GPS fix arrives 3s later -> GPS immediately turns OFF for 60s.
        policy.onGpsFix(FixSample(103_000L, 8f, sfHome.first, sfHome.second), 103_000L, 60_000L, screenOn = false)
        val sleep = policy.evaluate(103_000L, demand)
        assertEquals(GpsMode.DUTY_SLEEP, sleep.mode)
        assertEquals(Long.MAX_VALUE, sleep.gpsIntervalMs)
        assertEquals(60_000L, sleep.nextEvaluationDelayMs)
        assertTrue(sleep.armSignificantMotion)

        // 60s later -> next acquire window opens.
        val nextAcquire = policy.evaluate(163_000L, demand)
        assertEquals(GpsMode.DUTY_ACQUIRE, nextAcquire.mode)
    }

    @Test
    fun indoorFailuresBackOffAndPauseUntilSignificantMotion() {
        val policy = LocationPowerPolicy()
        val demand = Demand(
            gpsRequestedIntervalMs = 60_000L,
            networkRequestedIntervalMs = 60_000L,
            hasFastBinderRequest = false,
            deviceOrientationActive = false,
            screenOn = false,
            deviceIdle = false,
        )
        // First 20s indoor window times out -> 2 min backoff.
        assertEquals(GpsMode.DUTY_ACQUIRE, policy.evaluate(10_000L, demand).mode)
        policy.onNetworkFix(FixSample(25_000L, 8f, sfHome.first, sfHome.second), 25_000L)
        val fail1 = policy.evaluate(30_000L, demand)
        assertEquals(1, policy.indoorFailures)
        assertEquals(GpsMode.INDOOR_WIFI, fail1.mode)
        assertEquals(Long.MAX_VALUE, fail1.gpsIntervalMs)
        assertEquals(120_000L, fail1.nextEvaluationDelayMs)

        // Life360's 2s screen-off heartbeat burst indoors must NOT wake GPS while indoorFailures > 0.
        val burst = policy.evaluate(
            50_000L,
            demand.copy(gpsRequestedIntervalMs = 2_000L, hasFastBinderRequest = true),
        )
        assertEquals(GpsMode.INDOOR_WIFI, burst.mode)
        assertEquals(Long.MAX_VALUE, burst.gpsIntervalMs)

        // Second 20s indoor window times out -> stationary pause + Significant Motion armed.
        assertEquals(GpsMode.DUTY_ACQUIRE, policy.evaluate(150_000L, demand).mode)
        val fail2 = policy.evaluate(170_000L, demand)
        assertEquals(2, policy.indoorFailures)
        assertTrue(policy.stationary)
        assertEquals(GpsMode.STATIONARY_PAUSED, fail2.mode)
        assertEquals(Long.MAX_VALUE, fail2.gpsIntervalMs)
        assertEquals(LocationPowerPolicy.STATIONARY_NETWORK_MIN_INTERVAL_MS, fail2.networkIntervalMs)
        assertNull(fail2.nextEvaluationDelayMs)
        assertTrue(fail2.armSignificantMotion)

        // Significant motion fires -> immediately clears stationary/backoff and probes GPS.
        policy.onSignificantMotion(500_000L)
        assertFalse(policy.stationary)
        assertEquals(0, policy.indoorFailures)
        val resumed = policy.evaluate(500_000L, demand)
        assertEquals(GpsMode.DUTY_ACQUIRE, resumed.mode)
        assertEquals(60_000L, resumed.networkIntervalMs)
    }

    @Test
    fun networkMovementWakesFromStationary() {
        val policy = LocationPowerPolicy()
        val demand = Demand(
            gpsRequestedIntervalMs = 60_000L,
            networkRequestedIntervalMs = 60_000L,
            hasFastBinderRequest = false,
            deviceOrientationActive = false,
            screenOn = false,
            deviceIdle = false,
        )
        policy.onNetworkFix(FixSample(10_000L, 10f, sfHome.first, sfHome.second), 10_000L)
        policy.onDeviceIdleChanged(true, 20_000L)
        policy.onDeviceIdleChanged(false, 30_000L)
        assertEquals(GpsMode.STATIONARY_PAUSED, policy.evaluate(30_000L, demand).mode)

        // Network fix jumps 200m -> wakes policy.
        val moved = policy.onNetworkFix(FixSample(60_000L, 15f, sfMoved200m.first, sfMoved200m.second), 60_000L)
        assertTrue(moved)
        assertFalse(policy.stationary)
        assertEquals(GpsMode.DUTY_ACQUIRE, policy.evaluate(60_000L, demand).mode)
    }

    @Test
    fun dozePausesGpsAndThrottlesNetwork() {
        val policy = LocationPowerPolicy()
        val plan = policy.evaluate(
            nowMs = 10_000L,
            demand = Demand(
                gpsRequestedIntervalMs = 60_000L,
                networkRequestedIntervalMs = 60_000L,
                hasFastBinderRequest = false,
                deviceOrientationActive = false,
                screenOn = false,
                deviceIdle = true,
            ),
        )
        assertEquals(GpsMode.DOZE_PAUSED, plan.mode)
        assertEquals(Long.MAX_VALUE, plan.gpsIntervalMs)
        assertEquals(LocationPowerPolicy.DOZE_NETWORK_MIN_INTERVAL_MS, plan.networkIntervalMs)
        assertTrue(plan.armSignificantMotion)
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
