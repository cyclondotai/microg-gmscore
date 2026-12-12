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

/** Keep the balanced subscription in place. A failed probe must never cancel monitoring. */
internal suspend fun LocationManager.confirmGeofenceLocation(
    owner: ClientIdentity,
    durationMs: Long,
    highAccuracy: Boolean = true,
    targetElapsedMs: Long? = null,
): Location? {
    val binder = Binder()
    val fix = CompletableDeferred<Location?>()
    val callback = object : ILocationCallback.Stub() {
        override fun onLocationResult(result: LocationResult?) {
            val location = result?.lastLocation
            // An early fused fix can still be outside. Keep acquisition alive through the
            // projected entry, while the balanced subscription continues receiving fixes.
            if (targetElapsedMs != null) {
                if (location == null || location.elapsedRealtimeNanos / 1_000_000L < targetElapsedMs) return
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
        .setMaxUpdates(if (targetElapsedMs == null) 1 else Int.MAX_VALUE)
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
