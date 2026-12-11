/*
 * SPDX-FileCopyrightText: 2017 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast

import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.mediarouter.media.MediaRouteProvider
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.CastDevice
import org.microg.gms.cast.protocol.CastConnectionPool
import org.microg.gms.cast.protocol.CastDeviceClient
import org.microg.gms.cast.protocol.CastDeviceKey
import org.microg.gms.cast.protocol.CastExecutors
import org.microg.gms.cast.protocol.CastReceiverStatus

private const val TAG = "GmsCastMediaRoute"

/**
 * Controls a receiver for those who only see it as a media route. Apps that use the Cast SDK do so with
 * [CastDeviceControllerImpl] instead, which shares the connection with this.
 *
 * Everything happens on the main thread.
 */
class CastMediaRouteController internal constructor(
    private val provider: CastMediaRouteProvider,
    private val device: CastDevice,
    private val connectionPool: () -> CastConnectionPool
) : MediaRouteProvider.RouteController() {
    private val mainHandler = Handler(Looper.getMainLooper())
    internal val deviceId: String = device.deviceId
    private val volumeMax = CastMediaRouteProvider.volumeMax(device)
    private var connection: Connection? = null

    // What to do once the volume is known
    private var pendingLevel: Double? = null
    private var pendingDelta = 0.0

    override fun onSelect() {
        connect()
        provider.onRouteSelected()
    }

    override fun onUnselect() = onUnselect(MediaRouter.UNSELECT_REASON_UNKNOWN)

    override fun onUnselect(reason: Int) {
        // MediaRouter2 always passes UNSELECT_REASON_STOPPED on release, even when a Cast SDK app
        // called endCurrentSession(stopCasting = false); SDK apps stop via ICastDeviceController.stopApplication.
        disconnect()
    }

    override fun onRelease() = disconnect()

    override fun onSetVolume(volume: Int) {
        val target = volume.coerceIn(0, volumeMax)
        provider.showVolume(deviceId, target)
        pendingLevel = target.toDouble() / volumeMax
        pendingDelta = 0.0
        applyVolume()
    }

    override fun onUpdateVolume(delta: Int) {
        if (delta == 0) return
        var current = provider.getVolume(deviceId)
        // What is shown while muted is not where it continues when it is made louder
        if (delta > 0) CastSessionRegistry.getSession(deviceId)?.takeIf { it.isMuted }?.let { current = maxOf(current, CastMediaRouteProvider.scaleVolume(device, it.volume)) }
        provider.showVolume(deviceId, (current + delta).coerceIn(0, volumeMax))
        pendingDelta += delta.toDouble() / volumeMax
        applyVolume()
    }

    private fun applyVolume() {
        val level = pendingLevel
        val delta = pendingDelta
        if (level == null && delta == 0.0) return
        val session = CastSessionRegistry.getSession(deviceId)
        if (session == null || !session.isConnected || session.volume < 0) return connect()
        pendingLevel = null
        pendingDelta = 0.0
        if (level != null) {
            CastSessionRegistry.setVolume(deviceId, (level + delta).coerceIn(0.0, 1.0))
        } else {
            CastSessionRegistry.adjustVolume(deviceId, delta)
        }
        if (session.isMuted && (level ?: 0.0) + delta > 0) CastSessionRegistry.setMute(deviceId, false)
    }

    private fun connect() {
        if (connection != null) return
        val device = provider.getDevice(deviceId) ?: device
        connection = Connection(CastDeviceKey(deviceId, device.address, device.servicePort)).also { it.client.connect() }
        provider.onControllerConnected(this)
    }

    private fun disconnect() {
        pendingLevel = null
        pendingDelta = 0.0
        val connection = connection ?: return
        this.connection = null
        connection.client.disconnect()
        provider.onControllerDisconnected(this)
    }

    private inner class Connection(key: CastDeviceKey) : CastDeviceClient.Listener {
        val client: CastDeviceClient = connectionPool().newClient(key, PACKAGE_NAME, this)

        override fun onConnectionFailed(statusCode: Int) = onClosed(statusCode)
        override fun onDisconnected(reason: Int) = onClosed(reason)

        // The registry gets to know the status right after this
        override fun onReceiverStatus(status: CastReceiverStatus) = CastExecutors.onControl { post { applyVolume() } }

        private fun onClosed(reason: Int) {
            Log.d(TAG, "Not connected anymore: $reason")
            post { this@CastMediaRouteController.disconnect() }
        }

        private fun post(block: () -> Unit) {
            mainHandler.post { if (connection === this) block() }
        }
    }

    companion object {
        /** What the receiver gets to know as the app that connects. */
        private const val PACKAGE_NAME = "gms_cast_mrp"
    }
}
