/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.location.manager

import com.google.android.gms.location.Priority
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

/** Deterministic tracks with synthetic network fixes and optional one-shot GPS responses. */
class GeofenceTrajectoryTest {
    private data class SimFence(
        val id: String,
        val xM: Double,
        val yM: Double,
        val radiusM: Float,
        val transitions: Int = 7,
        val initial: Int = 5,
        val dwellMs: Int = 30_000,
        val responsivenessMs: Long = 60_000L,
    )

    private data class SimFix(
        val xM: Double,
        val yM: Double,
        val accuracyM: Float,
        val elapsedMs: Long,
    )

    private data class TransitionEvent(
        val fenceId: String,
        val transition: Int,
        val atMs: Long,
    )

    private data class SimResult(
        val events: List<TransitionEvent>,
        val finalStates: Map<String, GeofenceState>,
        val totalHighAccuracyMs: Long,
        val maxSingleHighAccuracySpanMs: Long,
        val highAccuracyBursts: Int,
        val highAccuracyIntervals: List<LongRange>,
        val balancedIntervals: List<Pair<Long, Long>>, // (atMs, intervalMs)
        val ongoingPlanAlwaysBalanced: Boolean,
    ) {
        fun highAccuracyMsAfter(startMs: Long): Long {
            var total = 0L
            for (range in highAccuracyIntervals) {
                val lo = maxOf(range.first, startMs)
                val hi = range.last
                if (hi > lo) total += hi - lo
            }
            return total
        }

        fun transitionsFor(fenceId: String): List<Int> =
            events.filter { it.fenceId == fenceId }.map { it.transition }
    }

    private fun runTrajectory(
        fences: List<SimFence>,
        durationMs: Long,
        positionAt: (Long) -> Pair<Double, Double>,
        fixModel: (nowMs: Long, priority: Int, trueX: Double, trueY: Double) -> SimFix?,
        gpsTtffMs: Long = 3_000L,
        startMs: Long = 0L,
    ): SimResult {
        val states = fences.associate { it.id to GeofenceState() }.toMutableMap()
        val events = mutableListOf<TransitionEvent>()
        val high = mutableListOf<LongRange>()
        val balanced = mutableListOf<Pair<Long, Long>>()
        val budget = GeofenceProbeBudget()
        var now = startMs
        var alwaysBalanced = true
        while (now <= durationMs) {
            val (x, y) = positionAt(now)
            val fix = fixModel(now, Priority.PRIORITY_BALANCED_POWER_ACCURACY, x, y)
            if (fix == null) {
                now += 60_000L
                continue
            }
            fun distance(f: SimFence, sample: SimFix) = hypot(sample.xM - f.xM, sample.yM - f.yM).toFloat()
            fun accept(sample: SimFix) {
                for (f in fences) {
                    val step = geofenceStep(states.getValue(f.id), distance(f, sample), sample.accuracyM,
                        f.radiusM, sample.elapsedMs, f.transitions, f.initial, f.dwellMs)
                    states[f.id] = step.state
                    step.transitions.forEach { events += TransitionEvent(f.id, it, sample.elapsedMs) }
                }
            }
            accept(fix)
            var current = fix
            val ambiguous = fences.filter {
                geofenceNeedsConfirmation(distance(it, fix), fix.accuracyM, it.radiusM, states.getValue(it.id), fix.elapsedMs)
            }.map { it.id }
            val charge = budget.tryAcquire(now, ambiguous) { id ->
                val fence = fences.first { it.id == id }
                val state = states.getValue(id)
                val d = distance(fence, fix)
                if (budget.canRecheck(id, state, now) && geofenceIndoorCandidate(d, fix.accuracyM, fence.radiusM)) 0L
                else geofenceProbeCooldownMs(d, fix.accuracyM, fence.radiusM, state, now)
            }
            if (charge != null) {
                val due = now + gpsTtffMs
                val (gx, gy) = positionAt(due)
                val response = if (due <= durationMs && gpsTtffMs <= GEOFENCE_CONFIRMATION_DURATION_MS)
                    fixModel(due, Priority.PRIORITY_HIGH_ACCURACY, gx, gy) else null
                high += now..minOf(durationMs, if (response == null) now + GEOFENCE_CONFIRMATION_DURATION_MS else due)
                if (response != null) {
                    accept(response)
                    current = response
                }
            }
            val interval = fences.minOf {
                val d = distance(it, current)
                alwaysBalanced = alwaysBalanced && geofenceSamplingPlan(it.responsivenessMs,
                    kotlin.math.abs(d - it.radiusM), current.accuracyM).priority == Priority.PRIORITY_BALANCED_POWER_ACCURACY
                geofenceIntervalForFix(it.responsivenessMs, d, current.accuracyM, it.radiusM,
                    states.getValue(it.id), current.elapsedMs)
            }
            // No other app is supplying opportunistic fixes in this simulation.
            val scheduled = maxOf(interval, LocationManager.MAX_FINE_UPDATE_INTERVAL)
            balanced += current.elapsedMs to scheduled
            now = current.elapsedMs + scheduled
        }
        return SimResult(events, states, high.sumOf { it.last - it.first },
            high.maxOfOrNull { it.last - it.first } ?: 0L, high.size, high, balanced, alwaysBalanced)
    }

    @Test
    fun walkingApproachEntryDwellAndStationaryAtCenterHasZeroStickyHighAccuracy() {
        val fence = SimFence(id = "home", xM = 0.0, yM = 0.0, radiusM = 100f, dwellMs = 30_000, responsivenessMs = 60_000L)
        // Walk from x = 350m toward center (0, 0) at 1.4 m/s (arrives at x = 0 at t = 250s),
        // then sit stationary at the exact center for 1 full hour (t = 250s..3850s).
        val arrivalAtCenterMs = 250_000L
        val result = runTrajectory(
            fences = listOf(fence),
            durationMs = arrivalAtCenterMs + 3_600_000L,
            positionAt = { t ->
                val x = (350.0 - (t / 1000.0) * 1.4).coerceAtLeast(0.0)
                x to 0.0
            },
            fixModel = { nowMs, priority, tx, ty ->
                if (priority == Priority.PRIORITY_HIGH_ACCURACY) {
                    SimFix(tx, ty, accuracyM = 6f, elapsedMs = nowMs)
                } else {
                    SimFix(tx, ty, accuracyM = 25f, elapsedMs = nowMs)
                }
            },
        )

        assertEquals(listOf(1, 4), result.transitionsFor("home"))
        assertEquals(true, result.finalStates.getValue("home").inside)
        assertTrue(result.finalStates.getValue("home").dwelled)
        assertTrue(result.ongoingPlanAlwaysBalanced)

        // Power assertions: brief confirmation at boundary only, zero sticky high accuracy at center.
        assertTrue("Expected max burst <= 10s, was ${result.maxSingleHighAccuracySpanMs}", result.maxSingleHighAccuracySpanMs <= GEOFENCE_CONFIRMATION_DURATION_MS)
        assertEquals(
            "Must have 0ms high accuracy while stationary at center after arrival",
            0L,
            result.highAccuracyMsAfter(arrivalAtCenterMs + 5_000L),
        )
        // Once settled at center, balanced polling relaxes to requested 60s responsiveness (not 5s).
        val postArrivalIntervals = result.balancedIntervals.filter { it.first >= arrivalAtCenterMs + 60_000L }.map { it.second }
        assertTrue(postArrivalIntervals.isNotEmpty())
        assertTrue("Expected calm 60s balanced polling at center, got $postArrivalIntervals", postArrivalIntervals.all { it == 60_000L })
    }

    @Test
    fun drivingPathFromFarAwayThroughFenceCatchesEntryAndExitWithLowPower() {
        val fence = SimFence(id = "store", xM = 0.0, yM = 0.0, radiusM = 100f, dwellMs = 30_000, responsivenessMs = 60_000L)
        // Drive at 20 m/s from x = -3500m straight through (0, 0) (at t = 175s) to x = +2000m (at t = 275s).
        val result = runTrajectory(
            fences = listOf(fence),
            durationMs = 285_000L,
            positionAt = { t -> (-3_500.0 + (t / 1000.0) * 20.0) to 0.0 },
            fixModel = { nowMs, priority, tx, ty ->
                if (priority == Priority.PRIORITY_HIGH_ACCURACY) {
                    SimFix(tx, ty, accuracyM = 8f, elapsedMs = nowMs)
                } else {
                    SimFix(tx, ty, accuracyM = 20f, elapsedMs = nowMs)
                }
            },
            gpsTtffMs = 2_000L,
        )

        // Drive-through is ~10s inside -> ENTER then EXIT, no false DWELL.
        assertEquals(listOf(1, 2), result.transitionsFor("store"))
        assertEquals(false, result.finalStates.getValue("store").inside)
        assertTrue(result.ongoingPlanAlwaysBalanced)

        // Started far away at 120s balanced, tightened approaching fence, minimal GPS.
        assertTrue("Expected initial far balanced interval of 120s", result.balancedIntervals.any { it.second == 120_000L })
        assertTrue("Expected tightened approaching balanced interval <= 15s", result.balancedIntervals.any { it.second <= 15_000L })
        assertTrue("Expected bounded high-accuracy usage <= 10s, was ${result.totalHighAccuracyMs}", result.totalHighAccuracyMs <= GEOFENCE_CONFIRMATION_DURATION_MS)
    }

    @Test
    fun stationaryIndoorDriftAndNoGpsLockPreserveConfirmedStateAndEnforceRateLimits() {
        val fence = SimFence(id = "office", xM = 0.0, yM = 0.0, radiusM = 100f, dwellMs = 30_000, responsivenessMs = 60_000L)
        // Initial accurate Wi-Fi fix inside at t = 0 and dwell confirmation by t = 35s, then 1 full hour
        // (t = 40s..3640s) of continuous ambiguous Wi-Fi boundary drift (d = 95..107m, accuracy = 30m)
        // indoors where GPS returns NO fixes at all (null).
        var driftCounter = 0
        val result = runTrajectory(
            fences = listOf(fence),
            durationMs = 3_640_000L,
            positionAt = { 0.0 to 0.0 },
            fixModel = { nowMs, priority, _, _ ->
                if (priority == Priority.PRIORITY_HIGH_ACCURACY) {
                    null // Indoors: GPS cannot lock, ticker must terminate each burst at 15s!
                } else if (nowMs < 40_000L) {
                    SimFix(10.0, 0.0, accuracyM = 15f, elapsedMs = nowMs)
                } else {
                    val driftX = 95.0 + (driftCounter++ % 4) * 4.0 // 95, 99, 103, 107m (all ambiguous with 30m acc)
                    SimFix(driftX, 0.0, accuracyM = 30f, elapsedMs = nowMs)
                }
            },
        )

        // Confirmed inside + dwell preserved with ZERO false exits.
        assertEquals(listOf(1, 4), result.transitionsFor("office"))
        assertEquals(true, result.finalStates.getValue("office").inside)
        assertTrue(result.finalStates.getValue("office").dwelled)
        assertTrue(result.ongoingPlanAlwaysBalanced)

        // Power assertions under 1-hour adversarial indoor boundary drift with zero GPS fixes:
        assertTrue("Expected at least 1 confirmation attempt", result.highAccuracyBursts >= 1)
        assertTrue(
            "Hourly burst cap exceeded: ${result.highAccuracyBursts} > 6",
            result.highAccuracyBursts <= 6,
        )
        // Verify sliding 1-hour window cap holds from every burst start.
        for (range in result.highAccuracyIntervals) {
            val windowEnd = range.first + 3_600_000L
            val countInWindow = result.highAccuracyIntervals.count { it.first >= range.first && it.first < windowEnd }
            assertTrue(
                "Sliding 1h window starting at ${range.first}ms had $countInWindow bursts",
                countInWindow <= 6,
            )
        }
        assertTrue(
            "A burst outlived its 15s ceiling: ${result.maxSingleHighAccuracySpanMs}ms",
            result.maxSingleHighAccuracySpanMs <= GEOFENCE_CONFIRMATION_DURATION_MS,
        )
        val maxAllowedHighMs = 6 * GEOFENCE_CONFIRMATION_DURATION_MS
        assertTrue(
            "Total high-accuracy time ${result.totalHighAccuracyMs}ms exceeded cap ${maxAllowedHighMs}ms",
            result.totalHighAccuracyMs <= maxAllowedHighMs,
        )
    }

    @Test
    fun veryCoarseCellGlitchesAvoidFalseExitButGenuineFarTravelStillExits() {
        val fence = SimFence(id = "home", xM = 0.0, yM = 0.0, radiusM = 100f, dwellMs = 60_000, responsivenessMs = 60_000L)
        // t = 0..10s: enters inside at d = 5m (acc 15m).
        // t = 10s..120s: alternating coarse cell glitches (d = 1400..2500m, acc = 1000..1500m) and Wi-Fi at home.
        // t = 200s..400s: user genuinely drives 6 km away, only 1000m cell fixes available.
        var tick = 0
        val result = runTrajectory(
            fences = listOf(fence),
            durationMs = 420_000L,
            positionAt = { t ->
                if (t < 200_000L) 5.0 to 0.0 else 6_000.0 to 0.0
            },
            fixModel = { nowMs, priority, tx, ty ->
                if (priority == Priority.PRIORITY_HIGH_ACCURACY) {
                    null // Indoors / no GPS
                } else if (nowMs == 0L) {
                    SimFix(5.0, 0.0, accuracyM = 15f, elapsedMs = nowMs)
                } else if (nowMs < 200_000L) {
                    val i = tick++
                    when {
                        i % 3 == 0 -> SimFix(1_600.0, 0.0, accuracyM = 1_000f, elapsedMs = nowMs)
                        i % 3 == 1 -> SimFix(2_800.0, 0.0, accuracyM = 1_500f, elapsedMs = nowMs)
                        else -> SimFix(10.0, 0.0, accuracyM = 20f, elapsedMs = nowMs)
                    }
                } else {
                    SimFix(tx, ty, accuracyM = 1_000f, elapsedMs = nowMs)
                }
            },
        )

        // Must enter, dwell (unbroken by coarse glitches), and exit ONLY after genuinely moving 6 km away!
        assertEquals(listOf(1, 4, 2), result.transitionsFor("home"))
        val exitEvent = result.events.single { it.transition == 2 }
        assertTrue("Exit fired prematurely at ${exitEvent.atMs}ms before leaving home at 200s", exitEvent.atMs >= 200_000L)
        assertTrue(result.maxSingleHighAccuracySpanMs <= GEOFENCE_CONFIRMATION_DURATION_MS)
        assertTrue(result.ongoingPlanAlwaysBalanced)
    }

    @Test
    fun initialFlagsAndEarnedDwellFollowTheStockClient() {
        // 1. Initial inside with initial = 0: no initial enter, but a long stay earns dwell.
        val silentInit = runTrajectory(
            fences = listOf(SimFence("f", 0.0, 0.0, 100f, transitions = 7, initial = 0, dwellMs = 30_000, responsivenessMs = 10_000L)),
            durationMs = 150_000L,
            positionAt = { t ->
                when {
                    t < 50_000L -> 0.0 to 0.0       // stays inside 50s (> 30s dwell) -> emits DWELL only
                    t < 75_000L -> 250.0 to 0.0     // exits -> emits EXIT
                    else -> 0.0 to 0.0              // re-enters and stays > 30s -> emits ENTER then DWELL
                }
            },
            fixModel = { nowMs, _, tx, ty -> SimFix(tx, ty, accuracyM = 15f, elapsedMs = nowMs) },
        )
        assertEquals(listOf(4, 2, 1, 4), silentInit.transitionsFor("f"))
        assertEquals(0L, silentInit.totalHighAccuracyMs)

        // 2. Initial outside with INITIAL_TRIGGER_EXIT (2): emits EXIT immediately, then ENTER on arrival.
        val initExit = runTrajectory(
            fences = listOf(SimFence("f", 0.0, 0.0, 100f, transitions = 7, initial = 2, dwellMs = 30_000, responsivenessMs = 10_000L)),
            durationMs = 90_000L,
            positionAt = { t -> if (t < 30_000L) 300.0 to 0.0 else 0.0 to 0.0 },
            fixModel = { nowMs, _, tx, ty -> SimFix(tx, ty, accuracyM = 15f, elapsedMs = nowMs) },
        )
        assertEquals(listOf(2, 1, 4), initExit.transitionsFor("f"))
        assertEquals(0L, initExit.events.first().atMs)

        // 3. Initial outside with default initial = 5 (ENTER | DWELL): no initial EXIT, emits ENTER + DWELL on arrival.
        val defaultOutside = runTrajectory(
            fences = listOf(SimFence("f", 0.0, 0.0, 100f, transitions = 7, initial = 5, dwellMs = 30_000, responsivenessMs = 10_000L)),
            durationMs = 90_000L,
            positionAt = { t -> if (t < 30_000L) 300.0 to 0.0 else 0.0 to 0.0 },
            fixModel = { nowMs, _, tx, ty -> SimFix(tx, ty, accuracyM = 15f, elapsedMs = nowMs) },
        )
        assertEquals(listOf(1, 4), defaultOutside.transitionsFor("f"))
        assertTrue(defaultOutside.events.first().atMs >= 30_000L)
    }

    @Test
    fun exitAndReentryCycleEmitsCleanSequenceWithBoundedPower() {
        val fence = SimFence("gym", 0.0, 0.0, 100f, transitions = 7, initial = 5, dwellMs = 30_000, responsivenessMs = 10_000L)
        // Start inside -> dwell -> walk out to 250m -> walk back to center -> dwell -> walk out to 250m.
        val result = runTrajectory(
            fences = listOf(fence),
            durationMs = 600_000L,
            positionAt = { t ->
                val s = t / 1000.0
                val x = when {
                    s < 60.0 -> 0.0
                    s < 210.0 -> ((s - 60.0) * 1.8).coerceAtMost(250.0)
                    s < 360.0 -> (250.0 - (s - 210.0) * 1.8).coerceAtLeast(0.0)
                    s < 450.0 -> 0.0
                    else -> ((s - 450.0) * 2.0).coerceAtMost(250.0)
                }
                x to 0.0
            },
            fixModel = { nowMs, priority, tx, ty ->
                val acc = if (priority == Priority.PRIORITY_HIGH_ACCURACY) 6f else 25f
                SimFix(tx, ty, accuracyM = acc, elapsedMs = nowMs)
            },
        )

        assertEquals(listOf(1, 4, 2, 1, 4, 2), result.transitionsFor("gym"))
        assertEquals(false, result.finalStates.getValue("gym").inside)
        assertTrue(result.ongoingPlanAlwaysBalanced)
        assertTrue("Expected bounded high accuracy across 2 cycles, was ${result.totalHighAccuracyMs}ms", result.totalHighAccuracyMs <= 30_000L)
    }

    @Test
    fun requestedSmallAndLargeRadiiShareOneEntryThreshold() {
        // Small 40m radius: enters at center with 25m Wi-Fi, exits promptly at 75m (75 - 25 = 50 > 40).
        val smallResult = runTrajectory(
            fences = listOf(SimFence("cafe", 0.0, 0.0, radiusM = 40f, dwellMs = 20_000, responsivenessMs = 10_000L)),
            durationMs = 90_000L,
            positionAt = { t -> if (t < 40_000L) 0.0 to 0.0 else 75.0 to 0.0 },
            fixModel = { nowMs, _, tx, ty -> SimFix(tx, ty, accuracyM = 25f, elapsedMs = nowMs) },
        )
        assertEquals(listOf(1, 4, 2), smallResult.transitionsFor("cafe"))
        assertEquals(0L, smallResult.totalHighAccuracyMs)

        // Side-by-side concentric 80% overlap check: the same 75% threshold enters both at once.
        // At d = 0, accuracy = 111.8m on 100m fence -> overlap 80% (>= 75% -> ENTER).
        // At d = 0, accuracy = 223.6m on 200m fence -> overlap 80% (>= 75% -> ENTER; the old 85% kept it ambiguous).
        val small80 = geofenceStep(GeofenceState(), 0f, 111.8f, 100f, 1_000L, 7, 5, 30_000)
        assertEquals(listOf(1), small80.transitions)
        val large80 = geofenceStep(GeofenceState(), 0f, 223.6f, 200f, 1_000L, 7, 5, 30_000)
        assertEquals(listOf(1), large80.transitions)
        assertEquals(true, large80.state.inside)
    }

    @Test
    fun indoorAtHomeWithCoarseWifiAndNoGpsEntersAfterTwoFixesAndStaysCalm() {
        // 150m home fence, sitting 40m from its center indoors for an hour: Wi-Fi only (180..220m), GPS never locks.
        // Every fix is ambiguous on its own (overlap 46..69%), but its center is always inside the fence.
        val fence = SimFence("home", 0.0, 0.0, radiusM = 150f, transitions = 3, initial = 3, responsivenessMs = 60_000L)
        var tick = 0
        val result = runTrajectory(
            fences = listOf(fence),
            durationMs = 3_590_000L,
            positionAt = { 40.0 to 0.0 },
            fixModel = { nowMs, priority, tx, ty ->
                if (priority == Priority.PRIORITY_HIGH_ACCURACY) null
                else SimFix(tx + (tick % 3 - 1) * 15.0, ty, accuracyM = 180f + (tick++ % 3) * 20f, elapsedMs = nowMs)
            },
        )
        assertEquals(listOf(1), result.transitionsFor("home"))
        val enter = result.events.single()
        assertTrue("Entered at ${enter.atMs}", enter.atMs in GEOFENCE_INDOOR_CONFIRM_MIN_MS..60_000L)
        assertEquals(true, result.finalStates.getValue("home").inside)
        assertTrue(result.ongoingPlanAlwaysBalanced)
        // The fence keeps probing only within its own 10 minute cooldown while ambiguous.
        assertTrue("bursts=${result.highAccuracyBursts}", result.highAccuracyBursts in 1..6)
        assertTrue(result.maxSingleHighAccuracySpanMs <= GEOFENCE_CONFIRMATION_DURATION_MS)
    }

    @Test
    fun oneMultipathSpikeNearAFenceNeverEnters() {
        // Outside a 100m fence at 400m with good Wi-Fi; every fifth fix jumps into the fence with 150m accuracy.
        val fence = SimFence("office", 0.0, 0.0, radiusM = 100f, transitions = 3, initial = 3, responsivenessMs = 10_000L)
        var tick = 0
        val result = runTrajectory(
            fences = listOf(fence),
            durationMs = 1_800_000L,
            positionAt = { 400.0 to 0.0 },
            fixModel = { nowMs, priority, tx, ty ->
                when {
                    priority == Priority.PRIORITY_HIGH_ACCURACY -> SimFix(tx, ty, accuracyM = 8f, elapsedMs = nowMs)
                    tick++ % 5 == 4 -> SimFix(50.0, 0.0, accuracyM = 150f, elapsedMs = nowMs)
                    else -> SimFix(tx, ty, accuracyM = 25f, elapsedMs = nowMs)
                }
            },
        )
        // Only the initial EXIT: no spike ever turns into an ENTER.
        assertEquals(listOf(2), result.transitionsFor("office"))
        assertEquals(false, result.finalStates.getValue("office").inside)
    }

    // Stationary 150m from the center of a 100m fence. A biased access point puts the phone 40m from the center
    // (120m accuracy: ambiguous, and indoor evidence), while GPS, when it answers, puts it where it is.
    private fun biasedAccessPoint(gpsFromMs: Long) = runTrajectory(
        fences = listOf(SimFence("office", 0.0, 0.0, radiusM = 100f, transitions = 3, initial = 3, responsivenessMs = 60_000L)),
        durationMs = 7_200_000L,
        positionAt = { 150.0 to 0.0 },
        fixModel = { nowMs, priority, tx, ty ->
            when {
                priority != Priority.PRIORITY_HIGH_ACCURACY -> SimFix(40.0, 0.0, accuracyM = 120f, elapsedMs = nowMs)
                nowMs < gpsFromMs -> null
                else -> SimFix(tx, ty, accuracyM = 8f, elapsedMs = nowMs)
            }
        },
        startMs = 1_000L,
    )

    @Test
    fun aBiasedAccessPointOutsideTheFenceNeverEntersWhenGpsAnswers() {
        val result = biasedAccessPoint(gpsFromMs = 0L)
        // The first access point fix asks for GPS, whose answer contradicts it before a second fix could confirm
        // anything. Only the initial EXIT, in two hours.
        assertEquals(listOf(2), result.transitionsFor("office"))
        assertEquals(false, result.finalStates.getValue("office").inside)
        // One short recheck, then the full hold-off for repeated contradictions.
        assertTrue("bursts=${result.highAccuracyBursts}", result.highAccuracyBursts in 8..10)
        val starts = result.highAccuracyIntervals.map { it.first }
        assertTrue("starts=$starts", starts.drop(1).zipWithNext().all { (a, b) -> b - a >= GEOFENCE_INDOOR_OUTSIDE_HOLDOFF_MS })
    }

    @Test
    fun aBiasedAccessPointThatEnteredWithoutGpsIsLockedOutOnceGpsContradictsIt() {
        // No GPS answer for the first 5 minutes: the access point's fixes enter once. The fence's next probe,
        // 10 minutes after the first, exits, and from then on the access point never enters again.
        val result = biasedAccessPoint(gpsFromMs = 300_000L)
        assertEquals(listOf(1, 2), result.transitionsFor("office"))
        val exit = result.events.single { it.transition == 2 }
        assertTrue("exit at ${exit.atMs}", exit.atMs in 600_000L..700_000L)
        assertEquals(false, result.finalStates.getValue("office").inside)
        assertTrue("bursts=${result.highAccuracyBursts}", result.highAccuracyBursts in 7..10)
    }

    @Test
    fun anAmbiguousCoreFenceDoesNotStarveTheOthers() {
        // Two Core fences of one owner. Indoors at home the home fence stays ambiguous for an hour (no GPS lock
        // indoors); a later errand to the pharmacy edge must still get its own GPS confirmation.
        val home = SimFence("home", 0.0, 0.0, 100f, transitions = 3, initial = 3, responsivenessMs = 60_000L)
        val pharmacy = SimFence("pharmacy", 3_000.0, 0.0, 100f, transitions = 3, initial = 3, responsivenessMs = 60_000L)
        var gpsAt = Long.MIN_VALUE
        val result = runTrajectory(
            fences = listOf(home, pharmacy),
            durationMs = 400_000L,
            // Home edge drift until 240s, then at the pharmacy door.
            positionAt = { t -> if (t < 240_000L) 100.0 to 0.0 else 2_910.0 to 0.0 },
            fixModel = { nowMs, priority, tx, ty ->
                when {
                    priority != Priority.PRIORITY_HIGH_ACCURACY -> SimFix(tx, ty, accuracyM = 30f, elapsedMs = nowMs)
                    tx < 1_000.0 -> null // Indoors at home: no lock.
                    else -> SimFix(tx + 10.0, ty, accuracyM = 6f, elapsedMs = nowMs).also { gpsAt = nowMs }
                }
            },
        )
        assertEquals(listOf(2, 1), result.transitionsFor("pharmacy"))
        // The pharmacy entry came from its own GPS probe, while home's 10 minute cooldown was still running.
        val entry = result.events.single { it.fenceId == "pharmacy" && it.transition == 1 }
        assertEquals(gpsAt, entry.atMs)
        assertTrue(entry.atMs < 600_000L)
        assertEquals(2, result.highAccuracyBursts)
    }

    @Test
    fun multiFenceHomeAndWorkStaysCalmAtHomeAndTransitionsSmoothlyOnCommute() {
        val home = SimFence("home", 0.0, 0.0, 100f, dwellMs = 30_000, responsivenessMs = 60_000L)
        val work = SimFence("work", 5_000.0, 0.0, 100f, dwellMs = 30_000, responsivenessMs = 60_000L)
        // t = 0..1800s (30 min): stationary at Home (0, 0).
        // t = 1800..2050s: drive at 20 m/s from Home (0, 0) to Work (5000, 0).
        // t = 2050..3850s (30 min): stationary at Work (5000, 0).
        val result = runTrajectory(
            fences = listOf(home, work),
            durationMs = 3_850_000L,
            positionAt = { t ->
                val x = when {
                    t < 1_800_000L -> 0.0
                    t < 2_050_000L -> ((t - 1_800_000L) / 1000.0) * 20.0
                    else -> 5_000.0
                }
                x to 0.0
            },
            fixModel = { nowMs, priority, tx, ty ->
                val acc = if (priority == Priority.PRIORITY_HIGH_ACCURACY) 6f else 20f
                SimFix(tx, ty, accuracyM = acc, elapsedMs = nowMs)
            },
        )

        assertEquals(listOf(1, 4, 2), result.transitionsFor("home"))
        assertEquals(listOf(1, 4), result.transitionsFor("work"))
        assertEquals(false, result.finalStates.getValue("home").inside)
        assertEquals(true, result.finalStates.getValue("work").inside)
        assertTrue(result.ongoingPlanAlwaysBalanced)

        // While stationary at Home (0..1800s) and stationary at Work (2100s..3850s): 0ms GPS and calm 60s balanced polling!
        val homeStationaryHigh = result.highAccuracyIntervals.filter { it.first < 1_800_000L }
        assertTrue("Expected zero high accuracy while stationary at home, got $homeStationaryHigh", homeStationaryHigh.isEmpty())
        assertEquals("Expected zero high accuracy while stationary at work", 0L, result.highAccuracyMsAfter(2_100_000L))

        val homeBalanced = result.balancedIntervals.filter { it.first in 60_000L..1_750_000L }.map { it.second }
        assertTrue(homeBalanced.isNotEmpty() && homeBalanced.all { it == 60_000L })
        val workBalanced = result.balancedIntervals.filter { it.first >= 2_150_000L }.map { it.second }
        assertTrue(workBalanced.isNotEmpty() && workBalanced.all { it == 60_000L })
    }
}
