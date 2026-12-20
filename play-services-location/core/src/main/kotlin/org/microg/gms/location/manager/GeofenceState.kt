/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.location.manager

import com.google.android.gms.location.Priority
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

private const val GEOFENCE_MAX_TRAVEL_SPEED_MPS = 25f
private const val GEOFENCE_DEFAULT_RESPONSIVENESS_MS = 60_000L
private const val GEOFENCE_MIN_INTERVAL_MS = 5_000L
private const val GEOFENCE_MAX_RESPONSIVENESS_MS = 300_000L

/**
 * Confident entry overlap threshold: 75% at every radius, so a larger fence is never harder to enter
 * than a smaller one at the same fix. Exits still need a disjoint uncertainty disk.
 */
internal const val GEOFENCE_ENTER_OVERLAP = 0.75f
internal const val GEOFENCE_VERY_COARSE_ACCURACY_M = 500f
internal const val GEOFENCE_COARSE_EXIT_ACCURACY_MULTIPLIER = 3f
internal const val GEOFENCE_INSIDE_SETTLE_MS = 60_000L
internal const val GEOFENCE_CONFIRMATION_DURATION_MS = 10_000L
/** Per fence: one ambiguous or approaching fence cannot spend the GPS budget of the owner's other fences. */
internal const val GEOFENCE_CONFIRMATION_COOLDOWN_MS = 600_000L

/** A second indoor fix confirms an entry no sooner than this after the first... */
internal const val GEOFENCE_INDOOR_CONFIRM_MIN_MS = 15_000L
/** ...and no later than this: an older first fix is stale evidence and the new fix starts over. */
internal const val GEOFENCE_INDOOR_CONFIRM_MAX_MS = 300_000L
/** Indoor evidence is coarse: a fix more precise than this fraction of the radius is a boundary reading. */
internal const val GEOFENCE_INDOOR_MIN_ACCURACY_RATIO = 0.5f
/** ...and no coarser than this multiple of the radius, or it says little about the fence at all. */
internal const val GEOFENCE_INDOOR_MAX_ACCURACY_RATIO = 2f
/**
 * ...nor coarser than this at any radius. A cell fix is centered on its tower, so for a large fence with a tower
 * inside it, every phone that tower serves would otherwise look indoors, every time, even from well outside.
 */
internal const val GEOFENCE_INDOOR_MAX_ACCURACY_M = 300f
/** Its center must be well inside the fence, not merely within the radius. */
internal const val GEOFENCE_INDOOR_MAX_DISTANCE_RATIO = 0.65f
/** An approach or a quick return can look like a contradiction. Recheck once before a long hold-off. */
internal const val GEOFENCE_INDOOR_RECHECK_MS = 120_000L
/** Repeated contradictions point to a biased access point. Outlast the ordinary probe cooldown. */
internal const val GEOFENCE_INDOOR_OUTSIDE_HOLDOFF_MS = 900_000L
/**
 * During this trial a measured outside fix contradicts an indoor entry. Afterward the user can
 * leave and return normally, unless a recent probe just contradicted continued indoor evidence.
 */
internal const val GEOFENCE_INDOOR_ENTRY_TRIAL_MS = 900_000L
/** GPS probe cooldown while indoor evidence keeps confirming a settled stay: GPS indoors rarely says more. */
internal const val GEOFENCE_INDOOR_STAY_PROBE_COOLDOWN_MS = 1_800_000L

/**
 * Transition state uses monotonic time; only measured fixes decide transitions.
 *
 * Indoor evidence (see [geofenceIndoorCandidate] and [geofenceStep]):
 * - [pendingInsideAtMs] is when an indoor fix was first seen while not inside, 0 when there is none (a real
 *   fix never has elapsed time 0). A second one in the confirmation window enters. Never restored after a
 *   restart: the outside fix that ends it is not worth a cache write of its own.
 * - [enteredViaIndoor]: the current stay was entered that way, not by a confident fix. For
 *   [GEOFENCE_INDOOR_ENTRY_TRIAL_MS] a confident outside fix contradicts that evidence ([indoorOnTrial]).
 * - [lastIndoorCandidateAtMs] remembers the last measured candidate even if jitter breaks the run.
 *   It can support a contradiction but can never confirm entry. It is never cached.
 * - [indoorSuppressedUntilMs]: until then indoor fixes confirm nothing, because a confident outside fix
 *   contradicted them; 0 when not suppressed.
 *
 * Only [inside], [enteredAt], [enteredViaIndoor], [dwelled] and [dwellArmed] are worth a write of their own ([durable]).
 */
internal data class GeofenceState(
    val inside: Boolean? = null,
    val enteredAt: Long = 0,
    val dwelled: Boolean = false,
    val dwellArmed: Boolean = false,
    val pendingInsideAtMs: Long = 0L,
    val enteredViaIndoor: Boolean = false,
    val lastIndoorCandidateAtMs: Long = 0L,
    val indoorSuppressedUntilMs: Long = 0L,
) {
    /** The part of the state that decides transitions; the rest is evidence that may be lost on a restart. */
    fun durable(): GeofenceState =
        copy(pendingInsideAtMs = 0L, lastIndoorCandidateAtMs = 0L, indoorSuppressedUntilMs = 0L)

    fun indoorSuppressed(nowMs: Long): Boolean = nowMs < indoorSuppressedUntilMs

    /** A pending indoor fix that a second one at [nowMs] could still confirm, suppressed or not. */
    fun indoorPendingFresh(nowMs: Long): Boolean =
        pendingInsideAtMs > 0L && nowMs - pendingInsideAtMs in 0L..GEOFENCE_INDOOR_CONFIRM_MAX_MS

    /** A stay entered on indoor evidence that GPS has not yet had its chance to contradict. */
    fun indoorOnTrial(nowMs: Long): Boolean =
        inside == true && enteredViaIndoor && nowMs - enteredAt in 0L until GEOFENCE_INDOOR_ENTRY_TRIAL_MS
}
internal data class GeofenceStep(val state: GeofenceState, val transitions: List<Int>)
internal data class GeofenceSamplingPlan(val priority: Int, val intervalMs: Long)

internal enum class GeofenceClassification {
    /** Uncertainty disk overlaps the geofence by at least the confident-entry threshold. */
    INSIDE,
    /** Uncertainty disk is disjoint from the geofence with sufficient reliability to conclude outside. */
    OUTSIDE,
    /** Uncertainty disk straddles the boundary or is too coarse to confirm a state change. */
    AMBIGUOUS,
}

/**
 * Fraction of the location uncertainty disk (radius [accuracy]) that lies inside the geofence
 * disk (radius [radius]) at center-to-center [distance], respecting the exact requested radius.
 * Returns [Float.NaN] for non-finite or out-of-range inputs.
 */
internal fun geofenceOverlapFraction(distance: Float, accuracy: Float, radius: Float): Float {
    val overlap = geofenceOverlapFractionDouble(distance, accuracy, radius)
    return if (overlap.isNaN()) Float.NaN else overlap.toFloat()
}

private fun geofenceOverlapFractionDouble(distance: Float, accuracy: Float, radius: Float): Double {
    if (!distance.isFinite() || distance < 0f || !accuracy.isFinite() || accuracy < 0f || !radius.isFinite() || radius <= 0f) {
        return Double.NaN
    }
    if (accuracy == 0f) return if (distance <= radius) 1.0 else 0.0
    val d = distance.toDouble()
    val a = accuracy.toDouble()
    val r = radius.toDouble()
    if (d >= r + a) return 0.0
    if (d + a <= r) return 1.0
    if (d + r <= a) return ((r * r) / (a * a)).coerceIn(0.0, 1.0)

    // Half-angle circular segment formulation avoids catastrophic cancellation when radius >> accuracy.
    val sinHalfAlphaSq = (((a - d + r) * (a + d - r)) / (4.0 * d * r)).coerceIn(0.0, 1.0)
    val sinHalfBetaSq = (((r - d + a) * (r + d - a)) / (4.0 * d * a)).coerceIn(0.0, 1.0)
    val alpha = 2.0 * asin(sqrt(sinHalfAlphaSq))
    val beta = 2.0 * asin(sqrt(sinHalfBetaSq))
    val intersectionArea = circularSegmentArea(r, alpha) + circularSegmentArea(a, beta)
    val uncertaintyArea = PI * a * a
    return (intersectionArea / uncertaintyArea).coerceIn(0.0, 1.0)
}

private fun circularSegmentArea(radius: Double, halfAngle: Double): Double {
    val factor = if (halfAngle < 1e-3) {
        val a2 = halfAngle * halfAngle
        halfAngle * a2 * (2.0 / 3.0 - (2.0 / 15.0) * a2)
    } else {
        halfAngle - 0.5 * sin(2.0 * halfAngle)
    }
    return radius * radius * factor
}

/**
 * Classifies a location fix against a circular geofence using uncertainty-disk overlap for
 * confident entry and disjointness for exit, while guarding confirmed-inside and unknown states
 * against false exits caused by very coarse (e.g. cell-tower) fixes.
 */
internal fun geofenceClassify(
    distance: Float,
    accuracy: Float,
    radius: Float,
    previousInside: Boolean? = null,
): GeofenceClassification {
    val overlap = geofenceOverlapFractionDouble(distance, accuracy, radius)
    if (overlap.isNaN()) return GeofenceClassification.AMBIGUOUS

    if (overlap >= GEOFENCE_ENTER_OVERLAP) return GeofenceClassification.INSIDE

    val d = distance.toDouble()
    val a = accuracy.toDouble()
    val r = radius.toDouble()
    if (d - a > r) {
        if (accuracy < GEOFENCE_VERY_COARSE_ACCURACY_M) return GeofenceClassification.OUTSIDE
        if (d - r > a * GEOFENCE_COARSE_EXIT_ACCURACY_MULTIPLIER) return GeofenceClassification.OUTSIDE
        if (previousInside == false) return GeofenceClassification.OUTSIDE
        return GeofenceClassification.AMBIGUOUS
    }
    return GeofenceClassification.AMBIGUOUS
}

internal fun geofenceCanRefine(accuracy: Float, radius: Float): Boolean =
    accuracy > (radius * 0.15f).coerceIn(5f, 10f)

/**
 * A second fix cannot usefully sharpen an already precise boundary reading. Nor is GPS spent on an indoor
 * fix while indoor evidence is suppressed at [nowMs]: GPS has just contradicted it, and once the hold-off ends
 * the first indoor fix probes again before a second one could confirm anything.
 */
internal fun geofenceNeedsConfirmation(distance: Float, accuracy: Float, radius: Float, state: GeofenceState, nowMs: Long): Boolean =
    geofenceCanRefine(accuracy, radius) &&
        geofenceClassify(distance, accuracy, radius, state.inside) == GeofenceClassification.AMBIGUOUS &&
        !(state.inside != true && state.indoorSuppressed(nowMs) && geofenceIndoorCandidate(distance, accuracy, radius))

/** Per-fence cooldown for high-accuracy probes; the owner's overall cap is [GeofenceProbeBudget]. */
internal fun geofenceCanProbe(nowMs: Long, lastProbeMs: Long?, cooldownMs: Long = GEOFENCE_CONFIRMATION_COOLDOWN_MS): Boolean =
    lastProbeMs == null || nowMs - lastProbeMs >= cooldownMs

/**
 * How long a fence that needs confirmation waits between GPS probes. A settled stay that indoor evidence keeps
 * confirming probes only every [GEOFENCE_INDOOR_STAY_PROBE_COOLDOWN_MS]: indoors GPS mostly comes back ambiguous,
 * and leaving ends the indoor evidence first. A stay still on trial keeps the ordinary cooldown, so GPS gets its
 * chance to contradict the evidence it was entered on.
 */
internal fun geofenceProbeCooldownMs(distance: Float, accuracy: Float, radius: Float, state: GeofenceState, nowMs: Long): Long =
    if (state.inside == true && !state.indoorOnTrial(nowMs) && geofenceIndoorCandidate(distance, accuracy, radius))
        GEOFENCE_INDOOR_STAY_PROBE_COOLDOWN_MS else GEOFENCE_CONFIRMATION_COOLDOWN_MS

/**
 * Indoor evidence for being inside: a fix too coarse for the overlap test (accuracy above half the radius, at
 * most twice it and at most [GEOFENCE_INDOOR_MAX_ACCURACY_M]) whose center lies well inside the fence. A
 * precise fix near the boundary is a boundary reading, not indoor evidence, so jitter across the edge never
 * enters this way. The source does not matter: by the time a fix reaches the engine it is fused, so on a small
 * fence a poor GPS fix can be indoor evidence too; it still needs a second one in the confirmation window.
 */
internal fun geofenceIndoorCandidate(distance: Float, accuracy: Float, radius: Float): Boolean =
    distance.isFinite() && distance >= 0f && accuracy.isFinite() && radius.isFinite() && radius > 0f &&
        accuracy > radius * GEOFENCE_INDOOR_MIN_ACCURACY_RATIO && accuracy <= radius * GEOFENCE_INDOOR_MAX_ACCURACY_RATIO &&
        accuracy <= GEOFENCE_INDOOR_MAX_ACCURACY_M && distance <= radius * GEOFENCE_INDOOR_MAX_DISTANCE_RATIO

/** Whether [state] holds a temporal confirmation that a second indoor fix at [nowMs] could still complete. */
internal fun geofenceIndoorPending(state: GeofenceState, nowMs: Long): Boolean =
    state.inside != true && !state.indoorSuppressed(nowMs) && state.indoorPendingFresh(nowMs)

internal fun geofenceStep(
    state: GeofenceState,
    distance: Float,
    accuracy: Float,
    radius: Float,
    now: Long,
    transitions: Int,
    initial: Int,
    dwell: Int,
    measured: Boolean = true,
    recentStayProbe: Boolean = false,
    deferForRecheck: Boolean = false,
): GeofenceStep {
    // Interpolation repeats old evidence. Even a geometrically disjoint blend cannot end a trial.
    if (!measured) return GeofenceStep(state, emptyList())
    // A very coarse fix can preserve an outside baseline by hysteresis, but cannot contradict
    // indoor observations unless it would also establish outside from an unknown baseline.
    val classification = geofenceClassify(distance, accuracy, radius)
    val inside = when (classification) {
        GeofenceClassification.INSIDE -> true
        GeofenceClassification.OUTSIDE -> false
        GeofenceClassification.AMBIGUOUS -> {
            val candidate = geofenceIndoorCandidate(distance, accuracy, radius)
            // Inside already: only a disjoint fix exits, so the exit hysteresis is unchanged. Indoor evidence
            // that the stay goes on earns DWELL after the loitering delay like a confident fix would, unless
            // the stay is still on trial: then GPS gets its chance to contradict it first.
            if (state.inside == true) {
                if (candidate && !state.dwelled && state.dwellArmed && transitions and 4 != 0 &&
                    now - state.enteredAt >= dwell.coerceAtLeast(0) && !state.indoorOnTrial(now)) {
                    return GeofenceStep(state.copy(dwelled = true), listOf(4))
                }
                return GeofenceStep(state, emptyList())
            }
            // Any other ambiguous fix breaks the run: one multipath spike or boundary jitter never enters.
            if (!candidate) return GeofenceStep(state.copy(pendingInsideAtMs = 0L), emptyList())
            // Track continued bias during a pause, but start a fresh pair when the recheck can run.
            if (state.indoorSuppressed(now) || deferForRecheck) {
                return GeofenceStep(state.copy(pendingInsideAtMs = 0L, lastIndoorCandidateAtMs = now), emptyList())
            }
            val pending = state.pendingInsideAtMs
            val waited = now - pending
            when {
                // The first one, or the previous one is stale: start the confirmation window here.
                pending == 0L || waited !in 0L..GEOFENCE_INDOOR_CONFIRM_MAX_MS ->
                    return GeofenceStep(state.copy(pendingInsideAtMs = now, lastIndoorCandidateAtMs = now), emptyList())
                waited < GEOFENCE_INDOOR_CONFIRM_MIN_MS -> return GeofenceStep(state.copy(lastIndoorCandidateAtMs = now), emptyList())
                // A second, later center-inside fix: enter like a confident fix, with the same masks.
                else -> true
            }
        }
    }
    val changed = state.inside != inside
    val entered = if (inside && changed) now else state.enteredAt
    var dwelled = if (changed) false else state.dwelled
    val result = mutableListOf<Int>()
    if (changed) {
        val transition = if (inside) 1 else 2
        // The stock client uses the request's initial mask independently of subsequent transitions.
        val requested = if (state.inside == null) initial else transitions
        if (requested and transition != 0) result += transition
    }
    // A new stay can earn DWELL after the delay even with no initial notifications.
    // Keep the existing initial flag check for a zero-delay notification at registration.
    val dwellEligible = if (changed) inside && transitions and 4 != 0 &&
        (state.inside != null || dwell > 0 || initial and 4 != 0) else state.dwellArmed
    if (inside && !dwelled && dwellEligible && transitions and 4 != 0 && now - entered >= dwell.coerceAtLeast(0)) {
        result += 4
        dwelled = true
    }
    val next = GeofenceState(inside, entered, dwelled, dwellEligible)
    return GeofenceStep(when {
        classification == GeofenceClassification.INSIDE -> next
        classification == GeofenceClassification.OUTSIDE -> {
            val recentCandidate = state.lastIndoorCandidateAtMs > 0L &&
                now - state.lastIndoorCandidateAtMs in 0L..GEOFENCE_INDOOR_CONFIRM_MAX_MS
            // Leave the last two minutes of a pause fixed so repeated readings on the
            // approach cannot skip the recheck. Only fresh evidence after that deadline
            // can escalate a short pause. Persistent bias can still renew a long pause.
            val until = state.indoorSuppressedUntilMs
            val renewLong = until - now > GEOFENCE_INDOOR_RECHECK_MS
            val contradicted = (recentCandidate && (renewLong || state.lastIndoorCandidateAtMs >= until)) ||
                state.indoorOnTrial(now) || recentStayProbe
            val repeated = renewLong || (until > 0L && now - until in 0L..GEOFENCE_INDOOR_CONFIRM_MAX_MS)
            val pause = if (repeated) GEOFENCE_INDOOR_OUTSIDE_HOLDOFF_MS else GEOFENCE_INDOOR_RECHECK_MS
            next.copy(indoorSuppressedUntilMs = when {
                contradicted -> if (now > Long.MAX_VALUE - pause) Long.MAX_VALUE else now + pause
                state.indoorSuppressed(now) -> until
                else -> 0L
            })
        }
        // A second indoor fix confirmed the entry.
        else -> next.copy(enteredViaIndoor = true)
    }, result)
}

/**
 * Chooses ongoing balanced geofence sampling: always uses [Priority.PRIORITY_BALANCED_POWER_ACCURACY]
 * (never sticky high accuracy), caps the interval by plausible travel time to the nearest boundary
 * quantized to 5s buckets, and leaves brief high-accuracy confirmation to [geofenceNeedsConfirmation].
 */
internal fun geofenceSamplingPlan(
    responsivenessMs: Long,
    minEdgeDistanceM: Float?,
    accuracyM: Float?,
    @Suppress("UNUSED_PARAMETER") previousPriority: Int? = null,
): GeofenceSamplingPlan {
    val base = normalizeResponsivenessMs(responsivenessMs)
    if (minEdgeDistanceM == null || accuracyM == null || !minEdgeDistanceM.isFinite() || !accuracyM.isFinite() || accuracyM < 0f) {
        return GeofenceSamplingPlan(Priority.PRIORITY_BALANCED_POWER_ACCURACY, base)
    }
    val edge = abs(minEdgeDistanceM)
    val farMargin = max(500f, accuracyM * 2f)
    val boundaryBase = max(100f, accuracyM * 1.5f)
    val rawTravelBoundMs = (((edge - boundaryBase).coerceAtLeast(0f) / GEOFENCE_MAX_TRAVEL_SPEED_MPS) * 1000f).toLong()
    val travelBoundMs = ((rawTravelBoundMs / 5_000L) * 5_000L).coerceAtLeast(GEOFENCE_MIN_INTERVAL_MS)
    val targetMax = if (edge > farMargin) max(base, 120_000L) else max(base, 60_000L)
    val bounded = min(targetMax, travelBoundMs)
    return GeofenceSamplingPlan(Priority.PRIORITY_BALANCED_POWER_ACCURACY, bounded)
}

/**
 * Relax inside a settled fence, but keep checking for an exit during a drive-through. Indoor evidence settles a
 * stay like a confident fix (a coarse fix is otherwise read as sitting on the boundary), except while the stay
 * is on trial, so the GPS probe that may contradict it is not held up.
 */
internal fun geofenceIntervalForFix(
    responsivenessMs: Long, distance: Float, accuracy: Float, radius: Float, state: GeofenceState, nowMs: Long,
): Long {
    val raw = geofenceSamplingPlan(responsivenessMs, abs(distance - radius), accuracy).intervalMs
    val settled = state.inside == true && (state.dwelled || nowMs - state.enteredAt >= GEOFENCE_INSIDE_SETTLE_MS)
    val confirms = when (geofenceClassify(distance, accuracy, radius, state.inside)) {
        GeofenceClassification.INSIDE -> true
        GeofenceClassification.AMBIGUOUS -> !state.indoorOnTrial(nowMs) && geofenceIndoorCandidate(distance, accuracy, radius)
        GeofenceClassification.OUTSIDE -> false
    }
    return if (settled && confirms) max(normalizeResponsivenessMs(responsivenessMs), raw) else raw
}

private fun effectiveResponsivenessMs(responsivenessMs: Long): Long =
    if (responsivenessMs <= 0L) GEOFENCE_DEFAULT_RESPONSIVENESS_MS else responsivenessMs

private fun normalizeResponsivenessMs(responsivenessMs: Long): Long =
    effectiveResponsivenessMs(responsivenessMs).coerceIn(GEOFENCE_MIN_INTERVAL_MS, GEOFENCE_MAX_RESPONSIVENESS_MS)
