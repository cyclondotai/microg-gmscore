// SPDX-FileCopyrightText: 2026 Cyclon
// SPDX-License-Identifier: Apache-2.0
package org.microg.gms.location.manager

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToLong
import kotlin.math.sqrt

private const val METERS_PER_DEGREE = 6_371_000.0 * Math.PI / 180.0
private const val GPS_LEAD_MS = 8_000L
private const val NEAR_APPROACH_MS = 12_000L
internal const val GEOFENCE_APPROACH_LIFETIME_MS = 15_000L

internal data class GeofenceApproach(val intervalMs: Long, val probeTargetMs: Long?, val imminent: Boolean)

/** Local velocity from two accepted measurements. A projection only schedules observations. */
internal class GeofenceMotion private constructor(
    private val east: Double,
    private val north: Double,
    private val speed: Double,
    private val longitudeScale: Double,
    private val directionError: Double,
) {
    fun approach(fix: GeofenceFix<*>, fence: GeofenceSpec, nowMs: Long): GeofenceApproach? {
        val age = nowMs - fix.elapsedMs
        if (age !in 0 until GEOFENCE_APPROACH_LIFETIME_MS) return null
        val x = Math.IEEEremainder(fence.longitude - fix.longitude, 360.0) * longitudeScale
        val y = (fence.latitude - fix.latitude) * METERS_PER_DEGREE
        val along = x * east + y * north
        val across = abs(x * north - y * east)
        val radius = fence.radius.toDouble()
        if (along <= 0 || across + fix.accuracy >= radius) return null
        val edge = along - sqrt(radius * radius - across * across)
        val entryMs = (edge * 1000 / speed).roundToLong() - age
        val centerMs = (along * 1000 / speed).roundToLong() - age
        if (centerMs <= 0) return null
        // Short tracks amplify heading error. Require extra clearance before spending
        // power on the final approach, especially when passing alongside a fence.
        val margin = hypot(fix.accuracy.toDouble(), along * directionError)
        if (entryMs <= NEAR_APPROACH_MS && across + margin >= radius) return null

        // Approach conservatively, then aim one second ahead of closest approach to allow
        // for scan latency. For a large region keep targeting its near edge instead.
        val interval = if (centerMs <= NEAR_APPROACH_MS && entryMs <= GPS_LEAD_MS) {
            centerMs - 1_000L
        } else {
            val travel = ((edge - 100.0) * 1000 / (1.2 * speed)).toLong() - age
            travel / 5_000L * 5_000L
        }
        val target = if (edge > fix.accuracy && entryMs in 1..GPS_LEAD_MS && age <= 3_000L) {
            nowMs + minOf(centerMs, entryMs + 1_000L)
        } else null
        return GeofenceApproach(interval.coerceIn(5_000L, 120_000L), target, entryMs <= NEAR_APPROACH_MS)
    }

    companion object {
        fun between(previous: GeofenceFix<*>?, fix: GeofenceFix<*>): GeofenceMotion? {
            if (previous == null) return null
            val elapsed = fix.elapsedMs - previous.elapsedMs
            // Allow the normal 120 s far-field interval plus scan latency.
            if (elapsed !in 3_000L..130_000L || maxOf(previous.accuracy, fix.accuracy) > 50f) return null
            val scale = METERS_PER_DEGREE * cos(Math.toRadians(fix.latitude))
            val dx = Math.IEEEremainder(fix.longitude - previous.longitude, 360.0) * scale
            val dy = (fix.latitude - previous.latitude) * METERS_PER_DEGREE
            val travel = hypot(dx, dy)
            val speed = travel * 1000 / elapsed
            if (travel <= 1.5 * (previous.accuracy + fix.accuracy) || speed <= 10 || speed > 65) return null
            val directionError = hypot(previous.accuracy.toDouble(), fix.accuracy.toDouble()) / travel
            return GeofenceMotion(dx / travel, dy / travel, speed, scale, directionError)
        }
    }
}
