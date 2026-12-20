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
        assertEquals(0.75f, GEOFENCE_ENTER_OVERLAP, 0f)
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
        assertEquals(first.state.copy(lastIndoorCandidateAtMs = 110_000), soon.state)
        assertTrue(indoor(soon.state, 114_999).transitions.isEmpty())
        // 15s after the first one: enter with the initial mask, and the dwell clock starts at this fix.
        val confirmed = indoor(soon.state, 115_000)
        assertEquals(listOf(1), confirmed.transitions)
        assertEquals(GeofenceState(inside = true, enteredAt = 115_000, dwellArmed = true, enteredViaIndoor = true), confirmed.state)
        // Indoor evidence alone earns no DWELL while the stay is on trial; a confident fix after the delay does.
        val ambiguousStay = indoor(confirmed.state, 145_000)
        assertTrue(ambiguousStay.transitions.isEmpty())
        assertEquals(confirmed.state, ambiguousStay.state)
        assertTrue(step(confirmed.state, 10f, 144_999, accuracy = 10f, radius = 150f).transitions.isEmpty())
        val dwell = step(ambiguousStay.state, 10f, 150_000, accuracy = 10f, radius = 150f)
        assertEquals(listOf(4), dwell.transitions)
        // A confident fix also settles how the stay began.
        assertFalse(dwell.state.enteredViaIndoor)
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
        assertEquals(GeofenceState(inside = false), outside.state)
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
        // The next fix is back outside: it contradicts the spike, so indoor evidence is suppressed for a while.
        val back = step(spike.state, 400f, 30_000, accuracy = 30f, radius = 150f)
        assertEquals(GeofenceState(inside = false, indoorSuppressedUntilMs = 30_000 + GEOFENCE_INDOOR_RECHECK_MS), back.state)
        // An ambiguous fix whose center is outside the fence, or near its edge, also breaks the run.
        for (distance in listOf(160f, 100f)) {
            val edge = indoor(spike.state, 30_000, distance = distance)
            assertEquals(0L, edge.state.pendingInsideAtMs)
            assertTrue(edge.transitions.isEmpty())
        }
        val edge = indoor(spike.state, 30_000, distance = 160f)
        // The next indoor fix starts over instead of confirming.
        val again = indoor(edge.state, 45_000)
        assertTrue(again.transitions.isEmpty())
        assertEquals(45_000L, again.state.pendingInsideAtMs)
        assertEquals(listOf(1), indoor(again.state, 60_000).transitions)
    }

    @Test
    fun anArrivalFromOutdoorsConfirmsIndoorsWithinSeconds() {
        // Walking outdoors, GPS puts the phone outside a 150m fence. 30s later it is inside the venue: GPS has no
        // lock there, and the venue's Wi-Fi gives coarse fixes near the center. Nothing contradicted them.
        val outdoors = step(GeofenceState(), 300f, 1_000, accuracy = 8f, radius = 150f)
        assertEquals(GeofenceState(inside = false), outdoors.state)
        val first = indoor(outdoors.state, 31_000)
        assertTrue(first.transitions.isEmpty())
        assertEquals(31_000L, first.state.pendingInsideAtMs)
        val confirmed = indoor(first.state, 51_000)
        assertEquals(listOf(1), confirmed.transitions)
        assertTrue(confirmed.state.enteredViaIndoor)
        assertEquals(51_000L, confirmed.state.enteredAt)
    }

    @Test
    fun boundaryJitterNeverEntersThroughIndoorConfirmation() {
        // 100m fence, GPS at 5m alternating 99m and 101m from the center: ambiguous every time, and never indoor evidence.
        assertEquals(GeofenceClassification.AMBIGUOUS, geofenceClassify(99f, 5f, 100f))
        assertFalse(geofenceIndoorCandidate(99f, 5f, 100f))
        var state = GeofenceState()
        for (i in 0 until 60) {
            val result = step(state, if (i % 2 == 0) 99f else 101f, 1_000L + i * 20_000L, accuracy = 5f)
            assertTrue("fix $i", result.transitions.isEmpty())
            assertEquals(0L, result.state.pendingInsideAtMs)
            state = result.state
        }
        assertNull(state.inside)
        // The same with a coarse fix whose center sits near the edge: a boundary reading, not indoor evidence.
        state = GeofenceState()
        for (i in 0 until 60) {
            val result = step(state, if (i % 2 == 0) 90f else 80f, 1_000L + i * 20_000L, accuracy = 60f)
            assertTrue("fix $i", result.transitions.isEmpty())
            state = result.state
        }
        assertNull(state.inside)
    }

    // Stationary 150m from the center of a 100m fence. A biased access point puts it 40m from the center
    // (120m accuracy: ambiguous, and indoor evidence); GPS puts it where it is.
    private fun biasedWifi(state: GeofenceState, now: Long) = step(state, 40f, now, accuracy = 120f)
    private fun gps(state: GeofenceState, now: Long) = step(state, 150f, now, accuracy = 8f)

    @Test
    fun gpsContradictingIndoorEvidenceSuppressesItWhileItKeepsComing() {
        assertTrue(geofenceIndoorCandidate(40f, 120f, 100f))
        // A bias that puts the center beyond 65% of the radius never counts as indoor evidence at all.
        assertFalse(geofenceIndoorCandidate(80f, 120f, 100f))
        val outside = GeofenceState(inside = false)
        assertTrue(geofenceNeedsConfirmation(40f, 120f, 100f, outside, 10_000))
        val armed = biasedWifi(outside, 10_000)
        assertEquals(10_000L, armed.state.pendingInsideAtMs)
        // The GPS probe that fix asked for answers within 10s, before a second fix could confirm anything.
        val contradicted = gps(armed.state, 15_000)
        assertTrue(contradicted.transitions.isEmpty())
        assertEquals(GeofenceState(inside = false, indoorSuppressedUntilMs = 15_000 + GEOFENCE_INDOOR_RECHECK_MS),
            contradicted.state)
        // While suppressed, the access point's fixes confirm nothing, and no longer ask for GPS...
        var state = contradicted.state
        for (t in 30_000L until 110_000L step 20_000L) {
            val result = biasedWifi(state, t)
            assertTrue("t=$t", result.transitions.isEmpty())
            assertEquals(0L, result.state.pendingInsideAtMs)
            assertFalse(geofenceIndoorPending(result.state, t))
            state = result.state
        }
        assertTrue(state.lastIndoorCandidateAtMs > 0L)
        assertFalse(geofenceNeedsConfirmation(40f, 120f, 100f, state, 110_000))
        // ...though a boundary reading still may.
        assertTrue(geofenceNeedsConfirmation(100f, 30f, 100f, state, 110_000))
        // Additional outside readings during the short pause cannot preempt its recheck.
        assertEquals(0L, gps(state, 136_000).state.indoorSuppressedUntilMs)
        val early = gps(state, 120_000)
        assertEquals(135_000L, early.state.indoorSuppressedUntilMs)
        val recheck = biasedWifi(early.state, 135_000)
        val renewed = gps(recheck.state, 138_000)
        val end = 138_000 + GEOFENCE_INDOOR_OUTSIDE_HOLDOFF_MS
        assertEquals(end, renewed.state.indoorSuppressedUntilMs)
        assertEquals(0L, renewed.state.lastIndoorCandidateAtMs)
        val persistent = gps(biasedWifi(renewed.state, 200_000).state, 210_000)
        assertEquals(210_000L + GEOFENCE_INDOOR_OUTSIDE_HOLDOFF_MS, persistent.state.indoorSuppressedUntilMs)
        // With nothing indoor in between, GPS keeps the deadline without extending it.
        val kept = gps(renewed.state, 800_000)
        assertEquals(end, kept.state.indoorSuppressedUntilMs)
        // ...and once it ends, the next indoor fix arms (and asks for GPS) again.
        assertEquals(0L, biasedWifi(kept.state, end - 1).state.pendingInsideAtMs)
        assertTrue(geofenceNeedsConfirmation(40f, 120f, 100f, kept.state, end))
        assertEquals(end, biasedWifi(kept.state, end).state.pendingInsideAtMs)
        // An outside fix after it ended, with nothing to contradict, leaves no hold-off behind.
        assertEquals(0L, gps(kept.state, end).state.indoorSuppressedUntilMs)
    }

    @Test
    fun aStayEnteredOnIndoorEvidenceThatGpsContradictsLocksTheEvidenceOut() {
        // Without a GPS answer (the fence's probe was on cooldown) the access point's fixes enter.
        val entered = biasedWifi(biasedWifi(GeofenceState(inside = false), 10_000).state, 30_000)
        assertEquals(listOf(1), entered.transitions)
        assertTrue(entered.state.enteredViaIndoor)
        // The next GPS fix exits, and the access point cannot enter again while the hold-off lasts.
        val exited = gps(entered.state, 600_000)
        assertEquals(listOf(2), exited.transitions)
        assertFalse(exited.state.enteredViaIndoor)
        assertEquals(600_000 + GEOFENCE_INDOOR_RECHECK_MS, exited.state.indoorSuppressedUntilMs)
        var state = exited.state
        for (t in 620_000L until 600_000L + GEOFENCE_INDOOR_RECHECK_MS step 20_000L) {
            val result = biasedWifi(state, t)
            assertTrue("t=$t", result.transitions.isEmpty())
            state = result.state
        }
        // A stay entered on a confident fix exits without any hold-off.
        val confident = step(GeofenceState(inside = false), 10f, 10_000, accuracy = 8f)
        assertEquals(listOf(1), confident.transitions)
        assertFalse(confident.state.enteredViaIndoor)
        val left = gps(confident.state, 20_000)
        assertEquals(listOf(2), left.transitions)
        assertEquals(0L, left.state.indoorSuppressedUntilMs)
    }

    @Test
    fun aConfidentInsideFixClearsTheSuppression() {
        val suppressed = gps(biasedWifi(GeofenceState(inside = false), 10_000).state, 15_000).state
        assertTrue(suppressed.indoorSuppressed(20_000))
        // The phone really is inside, and a precise fix says so: that ends the hold-off at once.
        val inside = step(suppressed, 10f, 60_000, accuracy = 8f)
        assertEquals(listOf(1), inside.transitions)
        assertEquals(GeofenceState(inside = true, enteredAt = 60_000, dwellArmed = true), inside.state)
        // After an ordinary exit, the next arrival indoors confirms within seconds again.
        val out = gps(inside.state, 120_000)
        assertEquals(listOf(2), out.transitions)
        assertEquals(0L, out.state.indoorSuppressedUntilMs)
        val armed = biasedWifi(out.state, 150_000)
        assertEquals(150_000L, armed.state.pendingInsideAtMs)
        assertEquals(listOf(1), biasedWifi(armed.state, 170_000).transitions)
    }

    @Test
    fun anInterpolatedFixNeitherStartsNorCompletesAConfirmation() {
        fun blend(state: GeofenceState, now: Long) = geofenceStep(state, 40f, 200f, 150f, now, 7, 5, 30_000, measured = false)
        val unarmed = blend(GeofenceState(), 1_000)
        assertEquals(GeofenceState(), unarmed.state)
        assertTrue(unarmed.transitions.isEmpty())
        val armed = indoor(GeofenceState(), 1_000)
        val blended = blend(armed.state, 20_000)
        assertTrue(blended.transitions.isEmpty())
        // The measured run is kept: the next measured fix still confirms it.
        assertEquals(armed.state, blended.state)
        assertEquals(listOf(1), indoor(blended.state, 30_000).transitions)
        // Even a blend centered on the fence is synthetic.
        assertTrue(geofenceStep(GeofenceState(), 5f, 5f, 150f, 1_000, 7, 5, 30_000, measured = false).transitions.isEmpty())
    }

    @Test
    fun aBlendNeverBreaksNorContradictsAPendingIndoorFix() {
        fun blend(state: GeofenceState, now: Long, distance: Float, accuracy: Float) =
            geofenceStep(state, distance, accuracy, 150f, now, 7, 5, 30_000, measured = false)
        val armed = indoor(GeofenceState(inside = false), 1_000).state
        // Drifting towards a cell fix: ambiguous, but its center is too far out to be indoor evidence itself.
        assertFalse(geofenceIndoorCandidate(110f, 200f, 150f))
        val drift = blend(armed, 10_000, 110f, 200f)
        assertTrue(drift.transitions.isEmpty())
        assertEquals(armed, drift.state)
        // Disjoint from the fence: it says outside, but contradicts nothing and starts no hold-off.
        assertEquals(GeofenceClassification.OUTSIDE, geofenceClassify(600f, 200f, 150f, false))
        val away = blend(drift.state, 12_000, 600f, 200f)
        assertTrue(away.transitions.isEmpty())
        assertEquals(armed, away.state)
        // The next measured Wi-Fi fix confirms the run, as if the blends had never been.
        assertEquals(listOf(1), indoor(away.state, 20_000).transitions)
        // The same fixes measured would have broken the run, or contradicted it.
        assertEquals(0L, indoor(armed, 10_000, distance = 110f).state.pendingInsideAtMs)
        assertTrue(indoor(armed, 12_000, distance = 600f).state.indoorSuppressed(12_000))
        // A blend cannot erase the trial before a measured contradiction.
        val entered = indoor(armed, 20_000).state
        val left = blend(entered, 30_000, 600f, 200f)
        assertTrue(left.transitions.isEmpty())
        assertEquals(entered, left.state)
        assertTrue(gps(left.state, 35_000).state.indoorSuppressed(35_000))
    }

    @Test
    fun onlyAConfirmationStillPendingIsContradicted() {
        val armed = biasedWifi(GeofenceState(inside = false), 10_000).state
        // Within the confirmation window an outside fix contradicts the pending fix...
        assertTrue(gps(armed, 10_000 + GEOFENCE_INDOOR_CONFIRM_MAX_MS).state.indoorSuppressed(10_000 + GEOFENCE_INDOOR_CONFIRM_MAX_MS))
        // ...but once the pending fix is stale there is nothing left to contradict: no hold-off.
        val late = gps(armed, 10_001 + GEOFENCE_INDOOR_CONFIRM_MAX_MS)
        assertEquals(GeofenceState(inside = false), late.state)
        // So an hours-old indoor fix cannot hold up an arrival: the venue's Wi-Fi confirms within seconds.
        val stale = gps(armed, 3_600_000).state
        assertEquals(listOf(1), biasedWifi(biasedWifi(stale, 3_630_000).state, 3_650_000).transitions)
    }

    @Test
    fun leavingAStayThatOutlivedItsTrialStartsNoHoldOff() {
        val entered = indoor(indoor(GeofenceState(inside = false), 10_000).state, 30_000).state
        assertTrue(entered.indoorOnTrial(30_000))
        assertTrue(entered.indoorOnTrial(30_000 + GEOFENCE_INDOOR_ENTRY_TRIAL_MS - 1))
        assertFalse(entered.indoorOnTrial(30_000 + GEOFENCE_INDOOR_ENTRY_TRIAL_MS))
        // An hour at home on Wi-Fi alone, then out the door: GPS sees the phone outside.
        var state = entered
        for (t in 60_000L until 3_600_000L step 60_000L) state = indoor(state, t).state
        assertTrue(state.enteredViaIndoor)
        val out = step(state, 400f, 3_600_000, accuracy = 8f, radius = 150f)
        assertEquals(listOf(2), out.transitions)
        assertEquals(0L, out.state.indoorSuppressedUntilMs)
        // Back three minutes later: the Wi-Fi confirms within seconds, not fifteen minutes later.
        val back = indoor(indoor(out.state, 3_780_000).state, 3_800_000)
        assertEquals(listOf(1), back.transitions)
        // Within the trial the same exit still contradicts the evidence the stay was entered on.
        val early = step(entered, 400f, 30_000 + GEOFENCE_INDOOR_ENTRY_TRIAL_MS - 1, accuracy = 8f, radius = 150f)
        assertEquals(listOf(2), early.transitions)
        assertTrue(early.state.indoorSuppressed(30_000 + GEOFENCE_INDOOR_ENTRY_TRIAL_MS))
        val late = step(entered, 400f, 30_000 + GEOFENCE_INDOOR_ENTRY_TRIAL_MS, accuracy = 8f, radius = 150f)
        assertEquals(0L, late.state.indoorSuppressedUntilMs)
    }

    @Test
    fun indoorEvidenceEarnsDwellOnceTheStayIsOffTrial() {
        // Entered on a confident fix, then indoors on Wi-Fi alone: the first indoor fix past the delay earns DWELL.
        val confident = step(GeofenceState(inside = false), 10f, 10_000, accuracy = 8f, radius = 150f).state
        assertTrue(indoor(confident, 39_999).transitions.isEmpty())
        val dwelled = indoor(confident, 40_000)
        assertEquals(listOf(4), dwelled.transitions)
        assertEquals(confident.copy(dwelled = true), dwelled.state)
        assertTrue(indoor(dwelled.state, 70_000).transitions.isEmpty())
        // Neither a blend nor a boundary reading counts.
        assertTrue(geofenceStep(confident, 40f, 200f, 150f, 40_000, 7, 5, 30_000, measured = false).transitions.isEmpty())
        assertTrue(indoor(confident, 40_000, distance = 140f, accuracy = 60f).transitions.isEmpty())
        // A stay entered on indoor evidence waits out its trial: GPS may still show it was never inside.
        val entered = indoor(indoor(GeofenceState(inside = false), 10_000).state, 30_000).state
        val trialEnd = 30_000 + GEOFENCE_INDOOR_ENTRY_TRIAL_MS
        assertTrue(indoor(entered, trialEnd - 1).transitions.isEmpty())
        assertEquals(listOf(4), indoor(entered, trialEnd).transitions)
        // No DWELL without the DWELL mask.
        assertTrue(indoor(confident, 40_000, transitions = 3).transitions.isEmpty())
    }

    @Test
    fun aCellSizedFixIsNeverIndoorEvidenceEvenForALargeFence() {
        // A 400m fence: 300m is within 0.5r..2r and still counts, a 350m cell fix around a tower inside does not.
        assertTrue(geofenceIndoorCandidate(100f, GEOFENCE_INDOOR_MAX_ACCURACY_M, 400f))
        assertFalse(geofenceIndoorCandidate(100f, 350f, 400f))
        assertFalse(geofenceIndoorCandidate(100f, 800f, 1_000f))
        val cell = step(GeofenceState(inside = false), 100f, 10_000, accuracy = 350f, radius = 400f)
        assertEquals(0L, cell.state.pendingInsideAtMs)
        assertTrue(step(cell.state, 100f, 30_000, accuracy = 350f, radius = 400f).transitions.isEmpty())
    }

    @Test
    fun indoorEvidenceThatKeepsConfirmingASettledStayRelaxesSamplingAndProbing() {
        val confident = step(GeofenceState(inside = false), 10f, 10_000, accuracy = 8f, radius = 150f).state
        // Before the stay settles, and for a boundary reading, nothing changes.
        assertEquals(GEOFENCE_CONFIRMATION_COOLDOWN_MS, geofenceProbeCooldownMs(140f, 60f, 150f, confident, 600_000))
        assertTrue(geofenceIntervalForFix(60_000, 40f, 200f, 150f, confident, 20_000) < 60_000)
        // Settled, indoor evidence samples at the fence's responsiveness, and probes GPS half-hourly.
        assertEquals(60_000L, geofenceIntervalForFix(60_000, 40f, 200f, 150f, confident, 70_000))
        assertEquals(GEOFENCE_INDOOR_STAY_PROBE_COOLDOWN_MS, geofenceProbeCooldownMs(40f, 200f, 150f, confident, 70_000))
        // A stay on trial keeps both, so the GPS probe that may contradict it comes on time.
        val entered = indoor(indoor(GeofenceState(inside = false), 10_000).state, 30_000).state
        val onTrial = 30_000 + GEOFENCE_INDOOR_ENTRY_TRIAL_MS - 1
        assertTrue(geofenceIntervalForFix(60_000, 40f, 200f, 150f, entered, onTrial) < 60_000)
        assertEquals(GEOFENCE_CONFIRMATION_COOLDOWN_MS, geofenceProbeCooldownMs(40f, 200f, 150f, entered, onTrial))
        assertEquals(60_000L, geofenceIntervalForFix(60_000, 40f, 200f, 150f, entered, onTrial + 1))
        assertEquals(GEOFENCE_INDOOR_STAY_PROBE_COOLDOWN_MS, geofenceProbeCooldownMs(40f, 200f, 150f, entered, onTrial + 1))
        // Outside, the ordinary cooldown.
        assertEquals(GEOFENCE_CONFIRMATION_COOLDOWN_MS, geofenceProbeCooldownMs(40f, 200f, 150f, GeofenceState(inside = false), 70_000))
    }

    @Test
    fun anExpiredConfirmationIsNoLongerPending() {
        val armed = indoor(GeofenceState(), 1_000).state
        assertTrue(geofenceIndoorPending(armed, 1_000))
        assertTrue(geofenceIndoorPending(armed, 1_000 + GEOFENCE_INDOOR_CONFIRM_MAX_MS))
        assertFalse(geofenceIndoorPending(armed, 1_000 + GEOFENCE_INDOOR_CONFIRM_MAX_MS + 1))
        assertFalse(geofenceIndoorPending(armed, 999))
        assertFalse(geofenceIndoorPending(GeofenceState(), 1_000))
        assertFalse(geofenceIndoorPending(armed.copy(inside = true), 1_000))
        // Nor while indoor evidence is suppressed.
        assertFalse(geofenceIndoorPending(armed.copy(indoorSuppressedUntilMs = 2_000), 1_999))
        assertTrue(geofenceIndoorPending(armed.copy(indoorSuppressedUntilMs = 2_000), 2_000))
    }

    @Test
    fun tooCoarseOrStaleEvidenceDoesNotConfirm() {
        // Indoor evidence: accuracy above half the radius and at most twice it, center within 65% of the radius.
        assertTrue(geofenceIndoorCandidate(40f, 300f, 150f))
        assertFalse(geofenceIndoorCandidate(40f, 301f, 150f))
        assertTrue(geofenceIndoorCandidate(40f, 75.1f, 150f))
        assertFalse(geofenceIndoorCandidate(40f, 75f, 150f))
        // No accuracy floor: a 50m fence takes at most 100m.
        assertTrue(geofenceIndoorCandidate(10f, 100f, 50f))
        assertFalse(geofenceIndoorCandidate(10f, 101f, 50f))
        assertTrue(geofenceIndoorCandidate(97f, 200f, 150f))
        assertFalse(geofenceIndoorCandidate(98f, 200f, 150f))
        assertFalse(geofenceIndoorCandidate(150f, 200f, 150f))
        for (bad in listOf(Float.NaN, -1f, Float.POSITIVE_INFINITY)) {
            assertFalse(geofenceIndoorCandidate(bad, 200f, 150f))
            assertFalse(geofenceIndoorCandidate(40f, bad, 150f))
            assertFalse(geofenceIndoorCandidate(40f, 200f, bad))
        }
        assertFalse(geofenceIndoorCandidate(0f, 1f, 0f))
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
        assertTrue(geofenceNeedsConfirmation(100f, 30f, 100f, GeofenceState(), 1_000))
        assertFalse(geofenceNeedsConfirmation(100f, 5f, 100f, GeofenceState(), 1_000))
        assertFalse(geofenceNeedsConfirmation(0f, 30f, 100f, GeofenceState(), 1_000))
        assertTrue(geofenceCanProbe(0L, null))
        assertFalse(geofenceCanProbe(599_999L, 0L))
        assertTrue(geofenceCanProbe(600_000L, 0L))
        // Indoor at the center of a large fence the fix stays ambiguous, so a probe can still help.
        assertTrue(geofenceNeedsConfirmation(40f, 200f, 150f, GeofenceState(), 1_000))
        // Inside, an indoor fix still asks for GPS even if indoor evidence was suppressed before the entry.
        assertTrue(geofenceNeedsConfirmation(40f, 200f, 150f, GeofenceState(inside = true, indoorSuppressedUntilMs = 2_000), 1_000))
    }

    @Test
    fun probeBudgetIsPerFenceWithAnOwnerWideCap() {
        val budget = GeofenceProbeBudget()
        assertNotNull(budget.tryAcquire(0L, listOf("home")))
        // The same fence waits out its own 10 minute cooldown.
        assertNull(budget.tryAcquire(120_000L, listOf("home")))
        // Another fence is not starved by it, but probes stay at least a minute apart.
        assertNull(budget.tryAcquire(59_999L, listOf("work")))
        val both = budget.tryAcquire(60_000L, listOf("home", "work"))
        // Every fence the probe is for is charged: the one fix it returns is judged against each of them.
        assertEquals(GeofenceProbeCharge(60_000L, mapOf("home" to 0L, "work" to null)), both)
        assertFalse(budget.fenceReady(600_000L, "work"))
        assertFalse(budget.fenceReady(600_000L, "home"))
        assertTrue(budget.fenceReady(660_000L, "home"))
        assertNotNull(budget.tryAcquire(120_000L, listOf("gym")))
        // Three per 10 minutes, whatever the fences.
        assertNull(budget.tryAcquire(300_000L, listOf("store")))
        assertTrue(budget.fenceReady(300_000L, "store"))
        assertNotNull(budget.tryAcquire(600_000L, listOf("store")))
        assertNull(budget.tryAcquire(600_000L, listOf("cafe")))
        assertNotNull(budget.tryAcquire(660_000L, listOf("cafe")))
        // Forgetting removed fences resets their cooldown, but not the owner-wide history.
        budget.retain(setOf("home"))
        assertTrue(budget.fenceReady(661_000L, "cafe"))
        assertFalse(budget.ownerReady(700_000L))
        budget.retain(emptySet())
        assertFalse(budget.ownerReady(700_000L))
        assertFalse(budget.isIdle(700_000L))
        // Nothing to probe spends nothing.
        assertNull(budget.tryAcquire(1_000_000L, emptyList()))
        // Once the last probe is out of the window nothing limits a probe any more.
        assertFalse(budget.isIdle(1_259_999L))
        assertTrue(budget.isIdle(1_260_000L))
        assertTrue(budget.ownerReady(1_260_000L))
    }

    @Test
    fun aReleasedProbeSpendsNoBudget() {
        val budget = GeofenceProbeBudget()
        val charge = budget.tryAcquire(0L, listOf("home", "work"))!!
        budget.release(charge)
        // Neither the fences' cooldowns nor the owner's spacing or cap were spent.
        assertTrue(budget.fenceReady(1_000L, "home"))
        assertTrue(budget.fenceReady(1_000L, "work"))
        assertTrue(budget.ownerReady(1_000L))
        assertTrue(budget.isIdle(1_000L))
        // A fence's earlier charge comes back when a later one is released.
        budget.tryAcquire(1_000L, listOf("home"))!!
        val later = budget.tryAcquire(61_000L, listOf("home", "work"))!!
        budget.release(later)
        assertFalse(budget.fenceReady(600_000L, "home"))
        assertTrue(budget.fenceReady(601_000L, "home"))
        assertTrue(budget.fenceReady(61_000L, "work"))
        assertFalse(budget.ownerReady(60_999L))
        assertTrue(budget.ownerReady(61_000L))
        for (t in listOf(61_000L, 121_000L)) assertNotNull(budget.tryAcquire(t, listOf("t$t")))
        assertNull(budget.tryAcquire(181_000L, listOf("other")))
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
