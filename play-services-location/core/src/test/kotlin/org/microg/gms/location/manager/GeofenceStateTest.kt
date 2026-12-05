/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.location.manager
import org.junit.Test
import org.junit.Assert.*
class GeofenceStateTest {
    private fun step(state: GeofenceState, distance: Float, now: Long, initial: Int = 5, accuracy: Float = 5f) =
        geofenceStep(state, distance, accuracy, 100f, now, 7, initial, 30_000)
    @Test fun enterDwellExitAreEmittedOnce() {
        val entered = step(GeofenceState(), 10f, 1_000)
        assertEquals(listOf(1), entered.transitions)
        val before = step(entered.state, 10f, 30_999); assertTrue(before.transitions.isEmpty())
        val dwell = step(before.state, 10f, 31_000); assertEquals(listOf(4), dwell.transitions)
        assertTrue(step(dwell.state, 10f, 60_000).transitions.isEmpty())
        assertEquals(listOf(2), step(dwell.state, 200f, 61_000).transitions)
    }
    @Test fun uncertainBoundaryDoesNotFlipOrResetDwell() {
        val entered = step(GeofenceState(), 10f, 1_000)
        val uncertain = step(entered.state, 95f, 20_000, accuracy = 20f)
        assertEquals(entered.state, uncertain.state); assertTrue(uncertain.transitions.isEmpty())
    }
    @Test fun initialFlagsDoNotCreateUnrequestedTransitions() {
        val first = step(GeofenceState(), 10f, 1_000, initial = 0)
        assertTrue(first.transitions.isEmpty())
        assertTrue(step(first.state, 10f, 61_000, initial = 0).transitions.isEmpty())
        val exit = step(first.state, 200f, 62_000, initial = 0)
        val reenter = step(exit.state, 10f, 63_000, initial = 0)
        assertEquals(listOf(4), step(reenter.state, 10f, 93_000, initial = 0).transitions)
    }
    @Test fun invalidAccuracyDoesNotProduceEvents() {
        assertTrue(step(GeofenceState(), 0f, 0, accuracy = Float.NaN).transitions.isEmpty())
        assertTrue(step(GeofenceState(), 0f, 0, accuracy = -1f).transitions.isEmpty())
    }
    @Test fun samplingPlanUsesBalancedWhenFarOrComfortablyInsideAndBoundsByTravelSpeed() {
        val unknown = geofenceSamplingPlan(60_000L, null, null)
        assertEquals(com.google.android.gms.location.Priority.PRIORITY_HIGH_ACCURACY, unknown.priority)
        assertEquals(60_000L, unknown.intervalMs)

        // 5 km away: balanced at full 120s.
        val veryFar = geofenceSamplingPlan(60_000L, 5_000f, 15f)
        assertEquals(com.google.android.gms.location.Priority.PRIORITY_BALANCED_POWER_ACCURACY, veryFar.priority)
        assertEquals(120_000L, veryFar.intervalMs)

        // 550m away with 60s responsiveness: travel bound (~18s -> quantized 15s) overrides 60s so drive-through isn't missed!
        val mediumSlowResp = geofenceSamplingPlan(60_000L, 550f, 15f)
        assertEquals(com.google.android.gms.location.Priority.PRIORITY_BALANCED_POWER_ACCURACY, mediumSlowResp.priority)
        assertEquals(15_000L, mediumSlowResp.intervalMs)

        // Small 5m movement stays in the same 5s quantized bucket (no sampler churn per fix).
        val mediumMoved5m = geofenceSamplingPlan(60_000L, 545f, 15f)
        assertEquals(mediumSlowResp.intervalMs, mediumMoved5m.intervalMs)

        // 550m away with 5s responsiveness: same quantized 15s travel bound.
        val mediumFast = geofenceSamplingPlan(5_000L, 550f, 15f)
        assertEquals(com.google.android.gms.location.Priority.PRIORITY_BALANCED_POWER_ACCURACY, mediumFast.priority)
        assertEquals(15_000L, mediumFast.intervalMs)

        // 180m from boundary: travel bound is ~3.2s -> floored to 5s balanced so rapid crossing is caught.
        val inside = geofenceSamplingPlan(60_000L, 180f, 15f)
        assertEquals(com.google.android.gms.location.Priority.PRIORITY_BALANCED_POWER_ACCURACY, inside.priority)
        assertEquals(5_000L, inside.intervalMs)

        val nearBoundary = geofenceSamplingPlan(60_000L, 40f, 15f)
        assertEquals(com.google.android.gms.location.Priority.PRIORITY_HIGH_ACCURACY, nearBoundary.priority)
        assertEquals(60_000L, nearBoundary.intervalMs)

        // Hysteresis prevents flapping right at 105m.
        val staysHigh = geofenceSamplingPlan(60_000L, 110f, 15f, previousPriority = com.google.android.gms.location.Priority.PRIORITY_HIGH_ACCURACY)
        assertEquals(com.google.android.gms.location.Priority.PRIORITY_HIGH_ACCURACY, staysHigh.priority)
        val staysBalanced = geofenceSamplingPlan(60_000L, 90f, 15f, previousPriority = com.google.android.gms.location.Priority.PRIORITY_BALANCED_POWER_ACCURACY)
        assertEquals(com.google.android.gms.location.Priority.PRIORITY_BALANCED_POWER_ACCURACY, staysBalanced.priority)

        val fastFence = geofenceSamplingPlan(5_000L, 100f, 2f)
        assertEquals(com.google.android.gms.location.Priority.PRIORITY_HIGH_ACCURACY, fastFence.priority)
        assertEquals(5_000L, fastFence.intervalMs)
    }
    @Test fun tickerDelaySleepsUntilNearestDeadlineOrIdleCap() {
        assertEquals(60_000L, geofenceNextTickerDelayMs(10_000L, emptyList()))
        assertEquals(15_000L, geofenceNextTickerDelayMs(10_000L, listOf(25_000L, 90_000L)))
        assertEquals(1_000L, geofenceNextTickerDelayMs(10_000L, listOf(10_200L)))
    }
}
