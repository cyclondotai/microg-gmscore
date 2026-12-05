/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.location.manager

import com.google.android.gms.location.Priority
import kotlin.math.abs
import kotlin.math.max

/** Transition state uses monotonic time; an inaccurate boundary reading never invents an enter/exit. */
internal data class GeofenceState(val inside: Boolean? = null, val enteredAt: Long = 0, val dwelled: Boolean = false, val dwellArmed: Boolean = false)
internal data class GeofenceStep(val state: GeofenceState, val transitions: List<Int>)
internal data class GeofenceSamplingPlan(val priority: Int, val intervalMs: Long)

internal fun geofenceStep(state: GeofenceState, distance: Float, accuracy: Float, radius: Float, now: Long,
    transitions: Int, initial: Int, dwell: Int): GeofenceStep {
    if (!distance.isFinite() || !accuracy.isFinite() || accuracy < 0 || radius <= 0) return GeofenceStep(state, emptyList())
    val inside = when {
        distance + accuracy <= radius -> true
        distance - accuracy > radius -> false
        else -> return GeofenceStep(state, emptyList())
    }
    val changed = state.inside != inside
    val entered = if (inside && changed) now else state.enteredAt
    var dwelled = if (changed) false else state.dwelled
    val result = mutableListOf<Int>()
    if (changed) {
        val transition = if (inside) 1 else 2
        if (transitions and transition != 0 && (state.inside != null || initial and transition != 0)) result += transition
    }
    // Without INITIAL_TRIGGER_DWELL, an initially-inside registration must wait for a later re-entry.
    val dwellEligible = if (changed) inside && (state.inside != null || initial and 4 != 0) else state.dwellArmed
    if (inside && !dwelled && dwellEligible && transitions and 4 != 0 && now - entered >= dwell.coerceAtLeast(0)) {
        result += 4; dwelled = true
    }
    return GeofenceStep(GeofenceState(inside, entered, dwelled, dwellEligible), result)
}

/**
 * Chooses Play-Services-style adaptive geofence sampling: uses balanced (Wi-Fi/cell) location when
 * comfortably inside or far outside all fences, and escalates to high accuracy only near a boundary
 * or before an accurate fix is known.
 */
internal fun geofenceSamplingPlan(
    responsivenessMs: Long,
    minEdgeDistanceM: Float?,
    accuracyM: Float?,
): GeofenceSamplingPlan {
    val base = responsivenessMs.coerceIn(5_000L, 300_000L)
    if (minEdgeDistanceM == null || accuracyM == null || !minEdgeDistanceM.isFinite() || !accuracyM.isFinite() || accuracyM < 0f) {
        return GeofenceSamplingPlan(Priority.PRIORITY_HIGH_ACCURACY, base)
    }
    val edge = abs(minEdgeDistanceM)
    val farMargin = max(500f, accuracyM * 2f)
    val boundaryMargin = max(100f, accuracyM * 1.5f)
    if (base < 30_000L && edge <= farMargin) {
        return GeofenceSamplingPlan(Priority.PRIORITY_HIGH_ACCURACY, base)
    }
    return when {
        edge > farMargin -> GeofenceSamplingPlan(Priority.PRIORITY_BALANCED_POWER_ACCURACY, max(base, 120_000L))
        edge > boundaryMargin -> GeofenceSamplingPlan(Priority.PRIORITY_BALANCED_POWER_ACCURACY, max(base, 60_000L))
        else -> GeofenceSamplingPlan(Priority.PRIORITY_HIGH_ACCURACY, base)
    }
}

internal fun geofenceNextTickerDelayMs(nowMs: Long, pendingDeadlinesMs: Iterable<Long>): Long {
    var nearest = 60_000L
    for (deadline in pendingDeadlinesMs) {
        val remaining = (deadline - nowMs).coerceAtLeast(1_000L)
        if (remaining < nearest) nearest = remaining
    }
    return nearest.coerceIn(1_000L, 60_000L)
}
