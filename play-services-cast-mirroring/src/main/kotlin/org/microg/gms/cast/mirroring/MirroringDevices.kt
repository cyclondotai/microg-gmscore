/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.MainThread
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.CastDevice
import com.google.android.gms.cast.CastMediaControlIntent

/** Finds the devices that can be mirrored to: those that the route provider for Cast has routes for. */
@MainThread
internal class MirroringDevices(context: Context, private val onChanged: () -> Unit) {
    private val router = MediaRouter.getInstance(context)
    private val selector = MediaRouteSelector.Builder()
        .addControlCategory(CastMediaControlIntent.categoryForCast(MIRRORING_APP_ID))
        .addControlCategory(CastMediaControlIntent.categoryForCast(AUDIO_MIRRORING_APP_ID))
        .build()
    private val callback = object : MediaRouter.Callback() {
        override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) = onChanged()
        override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = onChanged()
        override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) = onChanged()
    }

    val devices: List<CastDevice>
        get() = router.routes.filter { it.isEnabled && it.matchesSelector(selector) }.mapNotNull { it.extras?.let(CastDevice::getFromBundle) }

    fun find(deviceId: String): CastDevice? = devices.find { it.deviceId == deviceId }

    fun discover(isActive: Boolean) {
        val activeScan = if (isActive) MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN else 0
        router.addCallback(selector, callback, MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY or activeScan)
    }

    fun stop() = router.removeCallback(callback)

    companion object {
        private const val SEARCH_TIME_MS = 5_000L

        /** Searches a device for a while. */
        fun find(context: Context, deviceId: String, onResult: (CastDevice?) -> Unit) {
            val handler = Handler(Looper.getMainLooper())
            var isDone = false
            lateinit var devices: MirroringDevices
            fun finish(device: CastDevice?) {
                if (isDone) return
                isDone = true
                handler.removeCallbacksAndMessages(null)
                devices.stop()
                onResult(device)
            }
            devices = MirroringDevices(context) { devices.find(deviceId)?.let(::finish) }
            devices.find(deviceId)?.let { return finish(it) }
            devices.discover(isActive = true)
            handler.postDelayed({ finish(null) }, SEARCH_TIME_MS)
        }
    }
}
