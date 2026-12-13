/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.location.manager

import com.google.android.gms.location.Priority
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeofenceStateTest {
    private fun step(
        state: GeofenceState,
        distance: Float,
        now: Long,
        initial: Int = 5,
        accuracy: Float = 5f,
        radius: Float = 100f,
        transitions: Int = 7,
        dwell: Int = 30_000,
    ) = geofenceStep(state, distance, accuracy, radius, now, transitions, initial, dwell)

    @Test
    fun enterDwellExitAreEmittedOnce() {
        val entered = step(GeofenceState(), 10f, 1_000)
        assertEquals(listOf(1), entered.transitions)
        val before = step(entered.state, 10f, 30_999)
        assertTrue(before.transitions.isEmpty())
        val dwell = step(before.state, 10f, 31_000)
        assertEquals(listOf(4), dwell.transitions)
        assertTrue(step(dwell.state, 10f, 60_000).transitions.isEmpty())
        assertEquals(listOf(2), step(dwell.state, 200f, 61_000).transitions)
    }

    @Test
    fun uncertainBoundaryDoesNotFlipOrResetDwell() {
        val entered = step(GeofenceState(), 10f, 1_000)
        // d = 95, r = 100, a = 20 -> ~63.7% overlap (< 75%), not disjoint -> ambiguous.
        val uncertain = step(entered.state, 95f, 20_000, accuracy = 20f)
        assertEquals(entered.state, uncertain.state)
        assertTrue(uncertain.transitions.isEmpty())
        // Ambiguous fix past dwell time does not emit dwell or clear enteredAt; next confident fix does.
        val overdueUncertain = step(uncertain.state, 95f, 35_000, accuracy = 20f)
        assertEquals(entered.state, overdueUncertain.state)
        assertTrue(overdueUncertain.transitions.isEmpty())
        val dwelled = step(overdueUncertain.state, 20f, 36_000, accuracy = 15f)
        assertEquals(listOf(4), dwelled.transitions)
        assertTrue(dwelled.state.dwelled)
    }

    @Test
    fun overlapAllowsConfidentEntryWithoutStrictContainment() {
        // 100m fence with 25m Wi-Fi fix at d = 80m: d + a = 105 > 100, yet ~88% of uncertainty disk is inside (>= 75%).
        val smallEnter = step(GeofenceState(), 80f, 1_000, accuracy = 25f, radius = 100f)
        assertEquals(true, smallEnter.state.inside)
        assertEquals(listOf(1), smallEnter.transitions)

        // 200m fence requires >= 85% overlap: concentric 220m accuracy gives (200/220)^2 = 82.6% -> still ambiguous.
        val largeAmbiguous = step(GeofenceState(), 0f, 1_000, accuracy = 220f, radius = 200f)
        assertNull(largeAmbiguous.state.inside)
        assertTrue(largeAmbiguous.transitions.isEmpty())

        // Concentric 210m accuracy on 200m fence gives (200/210)^2 = 90.7% >= 85% -> confident entry.
        val largeEnter = step(largeAmbiguous.state, 0f, 2_000, accuracy = 210f, radius = 200f)
        assertEquals(true, largeEnter.state.inside)
        assertEquals(listOf(1), largeEnter.transitions)
    }

    @Test
    fun veryCoarseFixDoesNotCauseFalseExitFromConfirmedInside() {
        val entered = step(GeofenceState(), 5f, 1_000, accuracy = 10f, radius = 100f)
        assertEquals(true, entered.state.inside)

        // Cell tower jump: d = 1500m, accuracy = 1000m -> geometrically disjoint, but very coarse (< 3x accuracy beyond edge).
        val coarseGlitch = step(entered.state, 1_500f, 10_000, accuracy = 1_000f, radius = 100f)
        assertEquals(entered.state, coarseGlitch.state)
        assertTrue(coarseGlitch.transitions.isEmpty())

        // Genuinely far away even on a coarse cell fix (d = 5000m, accuracy = 1000m -> 4900m > 3*1000m) still exits.
        val genuinelyFar = step(coarseGlitch.state, 5_000f, 20_000, accuracy = 1_000f, radius = 100f)
        assertEquals(false, genuinelyFar.state.inside)
        assertEquals(listOf(2), genuinelyFar.transitions)
    }

    @Test
    fun requestedSmallRadiusIsRespected() {
        // 35m fence is not inflated to 100m: inside at 10m (acc 10m), exits at 50m (acc 10m -> 50 - 10 > 35).
        val entered = step(GeofenceState(), 10f, 1_000, accuracy = 10f, radius = 35f)
        assertEquals(true, entered.state.inside)
        assertEquals(listOf(1), entered.transitions)
        val exited = step(entered.state, 50f, 5_000, accuracy = 10f, radius = 35f)
        assertEquals(false, exited.state.inside)
        assertEquals(listOf(2), exited.transitions)
    }

    @Test
    fun positiveDwellFollowsTheStayEvenWithInitialNotificationsDisabled() {
        val first = step(GeofenceState(), 10f, 1_000, initial = 0)
        assertTrue(first.transitions.isEmpty())
        assertTrue(step(first.state, 10f, 30_999, initial = 0).transitions.isEmpty())
        assertEquals(listOf(4), step(first.state, 10f, 31_000, initial = 0).transitions)
        val exit = step(first.state, 200f, 62_000, initial = 0)
        assertEquals(listOf(2), exit.transitions)
        val reenter = step(exit.state, 10f, 63_000, initial = 0)
        assertEquals(listOf(1), reenter.transitions)
        assertEquals(listOf(4), step(reenter.state, 10f, 93_000, initial = 0).transitions)

        // INITIAL_TRIGGER_EXIT fires on initial outside, but not when omitted.
        val initExit = step(GeofenceState(), 300f, 1_000, initial = 2)
        assertEquals(listOf(2), initExit.transitions)
        val noInitExit = step(GeofenceState(), 300f, 1_000, initial = 5)
        assertTrue(noInitExit.transitions.isEmpty())
        assertEquals(false, noInitExit.state.inside)

        // INITIAL_TRIGGER_DWELL without INITIAL_TRIGGER_ENTER arms dwell silently.
        val initDwellOnly = step(GeofenceState(), 10f, 1_000, initial = 4)
        assertTrue(initDwellOnly.transitions.isEmpty())
        assertEquals(listOf(4), step(initDwellOnly.state, 10f, 31_000, initial = 4).transitions)
    }

    // Matches CompatibilityLab's initialDwellFlags on the Google Play API 36 image.
    @Test
    fun initialCallbacksUseTheRequestMaskAndLaterCallbacksUseTheFenceMask() {
        for (mask in listOf(0, 1, 2, 4)) for (transitions in listOf(7, 4)) {
            val first = step(GeofenceState(), 10f, 1_000, initial = mask, transitions = transitions)
            assertEquals(if (mask == 1) listOf(1) else emptyList<Int>(), first.transitions)
            val stay = step(first.state, 10f, 31_000, initial = mask, transitions = transitions)
            assertEquals(listOf(4), stay.transitions)
            val left = step(stay.state, 300f, 32_000, initial = mask, transitions = transitions)
            assertEquals(if (transitions == 7) listOf(2) else emptyList<Int>(), left.transitions)
        }
        assertEquals(listOf(1), step(GeofenceState(), 10f, 1_000, initial = 1, transitions = 2).transitions)
        for (transitions in listOf(1, 4)) {
            assertEquals(listOf(2), step(GeofenceState(), 300f, 1_000, initial = 2, transitions = transitions).transitions)
        }
    }

    @Test
    fun invalidInputsDoNotProduceEvents() {
        assertTrue(step(GeofenceState(), 0f, 0, accuracy = Float.NaN).transitions.isEmpty())
        assertTrue(step(GeofenceState(), 0f, 0, accuracy = -1f).transitions.isEmpty())
        assertTrue(step(GeofenceState(), Float.NaN, 0, accuracy = 5f).transitions.isEmpty())
        assertTrue(step(GeofenceState(), -5f, 0, accuracy = 5f).transitions.isEmpty())
        assertTrue(step(GeofenceState(), 0f, 0, accuracy = 5f, radius = 0f).transitions.isEmpty())
        assertTrue(step(GeofenceState(), 0f, 0, accuracy = 5f, radius = -10f).transitions.isEmpty())
    }

    @Test
    fun samplingPlanStaysBalancedAndBoundsByTravelSpeedWithoutStickyHighAccuracy() {
        // Unknown location starts balanced at requested responsiveness (no blind GPS spin).
        val unknown = geofenceSamplingPlan(60_000L, null, null)
        assertEquals(Priority.PRIORITY_BALANCED_POWER_ACCURACY, unknown.priority)
        assertEquals(60_000L, unknown.intervalMs)

        // 5 km away: balanced at full 120s.
        val veryFar = geofenceSamplingPlan(60_000L, 5_000f, 15f)
        assertEquals(Priority.PRIORITY_BALANCED_POWER_ACCURACY, veryFar.priority)
        assertEquals(120_000L, veryFar.intervalMs)

        // 550m away with 60s responsiveness: travel bound (~18s -> quantized 15s) overrides 60s.
        val mediumSlowResp = geofenceSamplingPlan(60_000L, 550f, 15f)
        assertEquals(Priority.PRIORITY_BALANCED_POWER_ACCURACY, mediumSlowResp.priority)
        assertEquals(15_000L, mediumSlowResp.intervalMs)

        // Small 5m movement stays in the same 5s quantized bucket (no sampler churn per fix).
        val mediumMoved5m = geofenceSamplingPlan(60_000L, 545f, 15f)
        assertEquals(mediumSlowResp.intervalMs, mediumMoved5m.intervalMs)

        // 550m away with 5s responsiveness: same quantized 15s travel bound.
        val mediumFast = geofenceSamplingPlan(5_000L, 550f, 15f)
        assertEquals(Priority.PRIORITY_BALANCED_POWER_ACCURACY, mediumFast.priority)
        assertEquals(15_000L, mediumFast.intervalMs)

        // 180m from boundary: travel bound is ~3.2s -> floored to 5s balanced.
        val approaching = geofenceSamplingPlan(60_000L, 180f, 15f)
        assertEquals(Priority.PRIORITY_BALANCED_POWER_ACCURACY, approaching.priority)
        assertEquals(5_000L, approaching.intervalMs)

        // Near boundary and center of 100m fence remain balanced even if previous priority was high accuracy.
        val nearBoundary = geofenceSamplingPlan(60_000L, 40f, 15f, previousPriority = Priority.PRIORITY_HIGH_ACCURACY)
        assertEquals(Priority.PRIORITY_BALANCED_POWER_ACCURACY, nearBoundary.priority)
        assertEquals(5_000L, nearBoundary.intervalMs)

        val centerOf100m = geofenceSamplingPlan(60_000L, 100f, 15f, previousPriority = Priority.PRIORITY_HIGH_ACCURACY)
        assertEquals(Priority.PRIORITY_BALANCED_POWER_ACCURACY, centerOf100m.priority)

        val fastFence = geofenceSamplingPlan(5_000L, 100f, 2f, previousPriority = Priority.PRIORITY_HIGH_ACCURACY)
        assertEquals(Priority.PRIORITY_BALANCED_POWER_ACCURACY, fastFence.priority)
        assertEquals(5_000L, fastFence.intervalMs)
    }

    @Test fun onlyImprovableAmbiguityCanStartARateLimitedProbe() {
        assertTrue(geofenceNeedsConfirmation(100f, 30f, 100f, GeofenceState()))
        assertFalse(geofenceNeedsConfirmation(100f, 5f, 100f, GeofenceState()))
        assertFalse(geofenceNeedsConfirmation(0f, 30f, 100f, GeofenceState()))
        assertTrue(geofenceCanProbe(0L, null))
        assertFalse(geofenceCanProbe(599_999L, 0L))
        assertTrue(geofenceCanProbe(600_000L, 0L))
    }
}
