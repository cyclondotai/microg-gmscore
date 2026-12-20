// SPDX-FileCopyrightText: 2026 Cyclon
// SPDX-License-Identifier: Apache-2.0
package org.microg.gms.location.manager

import android.location.Location
import android.os.Binder
import com.google.android.gms.location.*
import com.google.android.gms.location.internal.ClientIdentity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.microg.gms.location.isInterpolated

/** Use the same Android ellipsoid distance for stopping a probe and deciding a transition. */
internal fun geofenceDistanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
    val distances = FloatArray(1)
    Location.distanceBetween(lat1, lon1, lat2, lon2, distances)
    return distances[0]
}

/** Keep the balanced subscription in place. A failed probe must never cancel monitoring. */
internal suspend fun LocationManager.confirmGeofenceLocation(
    owner: ClientIdentity,
    durationMs: Long,
    highAccuracy: Boolean = true,
    targetElapsedMs: Long? = null,
    ambiguousFences: List<GeofenceSpec> = emptyList(),
    onIntermediate: (Location) -> Unit = {},
): Location? {
    val binder = Binder()
    val fix = CompletableDeferred<Location?>()
    val callback = object : ILocationCallback.Stub() {
        override fun onLocationResult(result: LocationResult?) {
            val location = result?.lastLocation ?: return
            if (location.isInterpolated || !location.hasAccuracy() || fix.isCompleted) return
            // An early fused fix can still be outside. Keep acquisition alive through the
            // projected entry, while the balanced subscription continues receiving fixes.
            if (targetElapsedMs != null && location.elapsedRealtimeNanos / 1_000_000L < targetElapsedMs) return
            // Priority requests GPS, but the first fused callback can still be another Wi-Fi
            // observation or a warming GPS fix. Keep the original deadline until uncertainty clears.
            val unresolved = ambiguousFences.any { fence ->
                if (!geofenceCanRefine(location.accuracy, fence.radius)) return@any false
                val distance = geofenceDistanceMeters(location.latitude, location.longitude, fence.latitude, fence.longitude)
                geofenceClassify(distance, location.accuracy, fence.radius) == GeofenceClassification.AMBIGUOUS
            }
            if (unresolved) {
                onIntermediate(location)
                return
            }
            fix.complete(location)
        }
        override fun onLocationAvailability(availability: LocationAvailability?) = Unit
        override fun cancel() { fix.complete(null) }
    }
    val priority = if (highAccuracy) Priority.PRIORITY_HIGH_ACCURACY else Priority.PRIORITY_BALANCED_POWER_ACCURACY
    val request = LocationRequest.Builder(priority, 1_000L)
        .setGranularity(Granularity.GRANULARITY_FINE)
        .setMaxUpdateAgeMillis(0)
        .setDurationMillis(durationMs)
        .setMinUpdateIntervalMillis(0)
        .build()
    return try {
        withTimeoutOrNull(durationMs) {
            addBinderRequest(owner, binder, callback, request, isCurrentLocation = true, isInternalSampler = true)
            fix.await()
        }
    } finally {
        withContext(NonCancellable) { removeBinderRequest(binder) }
    }
}
