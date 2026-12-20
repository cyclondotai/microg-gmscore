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

        // 200m fence uses the same 75%: concentric 240m accuracy gives (200/240)^2 = 69.4% -> ambiguous.
        val largeAmbiguous = step(GeofenceState(), 0f, 1_000, accuracy = 240f, radius = 200f)
        assertNull(largeAmbiguous.state.inside)
        assertTrue(largeAmbiguous.transitions.isEmpty())

        // Concentric 220m accuracy on 200m fence gives (200/220)^2 = 82.6% >= 75% -> confident entry (was 85% before).
        val largeEnter = step(GeofenceState(), 0f, 2_000, accuracy = 220f, radius = 200f)
        assertEquals(true, largeEnter.state.inside)
        assertEquals(listOf(1), largeEnter.transitions)
    }

    @Test
    fun aLargerFenceIsNeverHarderToEnterThanASmallerOne() {
        for (radius in listOf(25f, 50f, 100f, 100.1f, 101f, 125f, 150f, 200f, 500f)) {
            assertEquals(0.75f, geofenceEnterOverlapThreshold(radius), 0f)
        }
        // Whatever confidently enters a 100m fence also enters a 101..150m fence with the same center.
        for (d in 0..200 step 5) for (a in 5..300 step 5) {
            if (geofenceClassify(d.toFloat(), a.toFloat(), 100f) != GeofenceClassification.INSIDE) continue
            for (radius in listOf(101f, 110f, 125f, 150f)) {
                assertEquals("d=$d a=$a r=$radius", GeofenceClassification.INSIDE, geofenceClassify(d.toFloat(), a.toFloat(), radius))
            }
        }
        // The 100m/101m cliff is gone: concentric 80% overlap enters both.
        assertEquals(listOf(1), step(GeofenceState(), 0f, 1_000, accuracy = 111.8f, radius = 100f).transitions)
        assertEquals(listOf(1), step(GeofenceState(), 0f, 1_000, accuracy = 112.9f, radius = 101f).transitions)
        assertEquals(listOf(1), step(GeofenceState(), 0f, 1_000, accuracy = 167.7f, radius = 150f).transitions)
    }

    // An indoor fix that is too coarse for the overlap test but centered in the fence (#4444).
    private fun indoor(state: GeofenceState, now: Long, distance: Float = 40f, accuracy: Float = 200f, radius: Float = 150f,
                       initial: Int = 5, transitions: Int = 7, dwell: Int = 30_000) =
        step(state, distance, now, initial, accuracy, radius, transitions, dwell)

    @Test
    fun secondCenterInsideFixAfterFifteenSecondsConfirmsAnIndoorEntry() {
        // 150m fence, Wi-Fi 200m at 40m from the center: ~55% overlap, ambiguous on its own.
        assertEquals(GeofenceClassification.AMBIGUOUS, geofenceClassify(40f, 200f, 150f))
        val first = indoor(GeofenceState(), 100_000)
        assertTrue(first.transitions.isEmpty())
        assertNull(first.state.inside)
        assertEquals(100_000L, first.state.pendingInsideAtMs)
        // Too soon: still pending from the first fix, not re-armed.
        val soon = indoor(first.state, 110_000)
        assertTrue(soon.transitions.isEmpty())
        assertEquals(first.state, soon.state)
        assertTrue(indoor(soon.state, 114_999).transitions.isEmpty())
        // 15s after the first one: enter with the initial mask, and the dwell clock starts at this fix.
        val confirmed = indoor(soon.state, 115_000)
        assertEquals(listOf(1), confirmed.transitions)
        assertEquals(GeofenceState(inside = true, enteredAt = 115_000, dwellArmed = true), confirmed.state)
        // DWELL still needs a confident fix after the delay, as for any other entry.
        val ambiguousStay = indoor(confirmed.state, 145_000)
        assertTrue(ambiguousStay.transitions.isEmpty())
        assertEquals(confirmed.state, ambiguousStay.state)
        assertTrue(step(confirmed.state, 10f, 144_999, accuracy = 10f, radius = 150f).transitions.isEmpty())
        val dwell = step(ambiguousStay.state, 10f, 150_000, accuracy = 10f, radius = 150f)
        assertEquals(listOf(4), dwell.transitions)
        // Still inside at the end of the window: nothing more, and a center-outside ambiguous fix does not exit.
        assertTrue(indoor(dwell.state, 600_000).transitions.isEmpty())
        val drift = indoor(dwell.state, 610_000, distance = 160f)
        assertEquals(dwell.state, drift.state)
        assertTrue(drift.transitions.isEmpty())
        // Only a disjoint fix exits.
        assertEquals(listOf(2), indoor(dwell.state, 620_000, distance = 400f, accuracy = 30f).transitions)
    }

    @Test
    fun indoorConfirmationUsesTheFenceMaskAfterTheBaselineAndTheInitialMaskBeforeIt() {
        // Known outside: the second fix reports ENTER under the fence's own mask, whatever the initial mask.
        val outside = step(GeofenceState(), 400f, 1_000, initial = 0, accuracy = 20f, radius = 150f)
        assertEquals(false, outside.state.inside)
        val armed = indoor(outside.state, 20_000, initial = 0)
        assertEquals(20_000L, armed.state.pendingInsideAtMs)
        assertEquals(false, armed.state.inside)
        assertEquals(listOf(1), indoor(armed.state, 40_000, initial = 0).transitions)
        assertTrue(indoor(armed.state, 40_000, initial = 0, transitions = 6).transitions.isEmpty())
        // Unknown side: the initial mask decides, and dwell is still earned by the stay.
        for (initial in listOf(0, 2, 4)) {
            val first = indoor(GeofenceState(), 1_000, initial = initial)
            val entered = indoor(first.state, 16_000, initial = initial)
            assertTrue("initial=$initial", entered.transitions.isEmpty())
            assertEquals(true, entered.state.inside)
            assertEquals(listOf(4), step(entered.state, 10f, 46_000, initial = initial, accuracy = 10f, radius = 150f).transitions)
        }
        // Zero dwell delay reports ENTER and DWELL together on the confirming fix.
        val zero = indoor(indoor(GeofenceState(), 1_000, dwell = 0).state, 16_000, dwell = 0)
        assertEquals(listOf(1, 4), zero.transitions)
    }

    @Test
    fun aSingleMultipathSpikeNeverEnters() {
        val outside = step(GeofenceState(), 400f, 1_000, accuracy = 30f, radius = 150f)
        val spike = indoor(outside.state, 10_000)
        assertEquals(10_000L, spike.state.pendingInsideAtMs)
        // The next fix is back outside: a disjoint fix clears it...
        val back = step(spike.state, 400f, 30_000, accuracy = 30f, radius = 150f)
        assertEquals(GeofenceState(inside = false), back.state)
        // ...and so does an ambiguous one whose center is outside the fence.
        val edge = indoor(spike.state, 30_000, distance = 160f)
        assertEquals(0L, edge.state.pendingInsideAtMs)
        assertTrue(edge.transitions.isEmpty())
        // The next center-inside fix starts over instead of confirming.
        val again = indoor(edge.state, 45_000)
        assertTrue(again.transitions.isEmpty())
        assertEquals(45_000L, again.state.pendingInsideAtMs)
        assertEquals(listOf(1), indoor(again.state, 60_000).transitions)
    }

    @Test
    fun tooCoarseOrStaleEvidenceDoesNotConfirm() {
        // Accuracy limit: max(2 * radius, 250m).
        assertTrue(geofenceCenterInside(40f, 300f, 150f))
        assertFalse(geofenceCenterInside(40f, 301f, 150f))
        assertTrue(geofenceCenterInside(10f, 250f, 50f))
        assertFalse(geofenceCenterInside(10f, 251f, 50f))
        assertFalse(geofenceCenterInside(150.1f, 200f, 150f))
        assertTrue(geofenceCenterInside(150f, 200f, 150f))
        for (bad in listOf(Float.NaN, -1f, Float.POSITIVE_INFINITY)) {
            assertFalse(geofenceCenterInside(bad, 200f, 150f))
            assertFalse(geofenceCenterInside(40f, bad, 150f))
            assertFalse(geofenceCenterInside(40f, 200f, bad))
        }
        // A too coarse fix (cell, 400m) neither arms nor keeps a pending confirmation.
        assertEquals(0L, indoor(GeofenceState(), 1_000, accuracy = 400f).state.pendingInsideAtMs)
        val armed = indoor(GeofenceState(), 1_000)
        val coarse = indoor(armed.state, 20_000, accuracy = 400f)
        assertEquals(0L, coarse.state.pendingInsideAtMs)
        assertTrue(coarse.transitions.isEmpty())
        // Past the window the first fix is stale: the new one arms a fresh window instead of confirming.
        val stale = indoor(armed.state, 1_000 + GEOFENCE_INDOOR_CONFIRM_MAX_MS + 1)
        assertTrue(stale.transitions.isEmpty())
        assertEquals(1_000 + GEOFENCE_INDOOR_CONFIRM_MAX_MS + 1, stale.state.pendingInsideAtMs)
        assertEquals(listOf(1), indoor(stale.state, 1_000 + GEOFENCE_INDOOR_CONFIRM_MAX_MS + 1 + GEOFENCE_INDOOR_CONFIRM_MIN_MS).transitions)
        // The last moment of the window still confirms; an earlier timestamp re-arms.
        assertEquals(listOf(1), indoor(armed.state, 1_000 + GEOFENCE_INDOOR_CONFIRM_MAX_MS).transitions)
        assertEquals(500L, indoor(armed.state, 500).state.pendingInsideAtMs)
        // A confident fix enters at once and leaves nothing pending.
        val confident = step(armed.state, 10f, 2_000, accuracy = 10f, radius = 150f)
        assertEquals(listOf(1), confident.transitions)
        assertEquals(0L, confident.state.pendingInsideAtMs)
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
        // Indoor at the center of a large fence the fix stays ambiguous, so a probe can still help.
        assertTrue(geofenceNeedsConfirmation(40f, 200f, 150f, GeofenceState()))
    }

    @Test
    fun probeBudgetIsPerFenceWithAnOwnerWideCap() {
        val budget = GeofenceProbeBudget()
        assertTrue(budget.tryAcquire(0L, listOf("home")))
        // The same fence waits out its own 10 minute cooldown.
        assertFalse(budget.tryAcquire(120_000L, listOf("home")))
        // Another fence is not starved by it, but probes stay at least a minute apart.
        assertFalse(budget.tryAcquire(59_999L, listOf("work")))
        assertTrue(budget.tryAcquire(60_000L, listOf("home", "work")))
        // Only "work" was charged by that probe: "home" was still cooling down.
        assertFalse(budget.fenceReady(600_000L, "work"))
        assertTrue(budget.fenceReady(600_000L, "home"))
        assertTrue(budget.tryAcquire(120_000L, listOf("gym")))
        // Three per 10 minutes, whatever the fences.
        assertFalse(budget.tryAcquire(300_000L, listOf("store")))
        assertTrue(budget.fenceReady(300_000L, "store"))
        assertTrue(budget.tryAcquire(600_000L, listOf("store")))
        assertFalse(budget.tryAcquire(600_000L, listOf("cafe")))
        assertTrue(budget.tryAcquire(660_000L, listOf("cafe")))
        // Nothing to probe spends nothing.
        assertFalse(budget.tryAcquire(2_000_000L, emptyList()))
        assertTrue(budget.ownerReady(2_000_000L))
        // Forgetting removed fences resets their cooldown.
        budget.retain(setOf("home"))
        assertTrue(budget.fenceReady(661_000L, "cafe"))
    }

    @Test
    fun statsFieldsLeaveUnknownValuesOut() {
        assertEquals(mapOf("ambiguousCount" to 0, "pendingConfirm" to false), GeofenceDiagnostics().statsFields(null))
        val full = GeofenceDiagnostics(ambiguousCount = 3, lastAccuracyM = 18.5f, lastDistanceM = 240.25f,
            lastFixAtMs = 1_800_000_000_000L, pendingConfirm = true).statsFields(false)
        assertEquals(mapOf("ambiguousCount" to 3, "lastAccuracyM" to 18.5f, "lastDistanceM" to 240.25f,
            "lastFixAt" to 1_800_000_000_000L, "pendingConfirm" to true, "inside" to false), full)
        assertEquals(Int::class.javaObjectType, full.getValue("ambiguousCount").javaClass)
        assertEquals(Float::class.javaObjectType, full.getValue("lastAccuracyM").javaClass)
        assertEquals(Long::class.javaObjectType, full.getValue("lastFixAt").javaClass)
        val nonFinite = GeofenceDiagnostics(lastAccuracyM = Float.NaN, lastDistanceM = Float.POSITIVE_INFINITY, lastFixAtMs = -1L)
        assertEquals(mapOf("ambiguousCount" to 0, "pendingConfirm" to false, "inside" to true), nonFinite.statsFields(true))
    }
}
