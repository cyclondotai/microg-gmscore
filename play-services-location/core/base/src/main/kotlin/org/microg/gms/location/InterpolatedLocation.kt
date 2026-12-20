// SPDX-FileCopyrightText: 2026 Cyclon
// SPDX-License-Identifier: Apache-2.0
package org.microg.gms.location

import android.location.Location
import android.os.Bundle

/**
 * Marks a location that microG blended from two real fixes rather than measured. Internal to microG:
 * the geofence engine reads it, and it is removed before a location reaches an app.
 */
const val EXTRA_INTERPOLATED = "org.microg.gms.location.interpolated"

val Location.isInterpolated: Boolean
    get() = extras?.getBoolean(EXTRA_INTERPOLATED, false) == true

/** This location without microG's internal extras: itself when it has none. */
fun Location.withoutInternalExtras(): Location {
    if (extras?.containsKey(EXTRA_INTERPOLATED) != true) return this
    return Location(this).apply {
        extras = extras?.let(::Bundle)?.apply { remove(EXTRA_INTERPOLATED) }?.takeUnless { it.isEmpty }
    }
}

/**
 * The network provider's location while it moves from an older Wi-Fi fix [old] towards a newer cell fix
 * [new]: [old] until they are [startMs] apart, [new] from [endMs] apart, and a linear blend of both in
 * between. A blend is marked [EXTRA_INTERPOLATED]: it repeats evidence it was made from, so it never
 * counts as a fix of its own.
 */
fun interpolateCliffLocation(old: Location?, new: Location?, startMs: Long, endMs: Long): Location? {
    if (old == null) return new
    if (new == null) return old
    val diff = new.elapsedMillis - old.elapsedMillis
    if (diff < startMs) return old
    if (diff > endMs) return new
    val pct = (diff - startMs).toDouble() / (endMs - startMs).toDouble()
    return Location(old).apply {
        provider = "cliff"
        latitude = old.latitude * (1.0 - pct) + new.latitude * pct
        longitude = old.longitude * (1.0 - pct) + new.longitude * pct
        accuracy = (old.accuracy * (1.0 - pct) + new.accuracy * pct).toFloat()
        altitude = old.altitude * (1.0 - pct) + new.altitude * pct
        time = (old.time.toDouble() * (1.0 - pct) + new.time.toDouble() * pct).toLong()
        elapsedRealtimeNanos = (old.elapsedRealtimeNanos.toDouble() * (1.0 - pct) + new.elapsedRealtimeNanos.toDouble() * pct).toLong()
        extras = (extras?.let(::Bundle) ?: Bundle()).apply { putBoolean(EXTRA_INTERPOLATED, true) }
    }
}
