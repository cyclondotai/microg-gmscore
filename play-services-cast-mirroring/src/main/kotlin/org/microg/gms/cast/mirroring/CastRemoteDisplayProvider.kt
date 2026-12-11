/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import android.content.Context
import com.android.media.remotedisplay.RemoteDisplay
import com.android.media.remotedisplay.RemoteDisplayProvider
import com.google.android.gms.cast.CastDevice

/** Lists the devices that can be mirrored to in the system's cast settings. */
internal class CastRemoteDisplayProvider(context: Context, private val controller: MirroringController) : RemoteDisplayProvider(context), MirroringController.Observer {
    private val devices = MirroringDevices(context, ::update)

    init {
        controller.observe(this)
        update()
    }

    fun close() {
        controller.unobserve(this)
        devices.stop()
    }

    override fun onDiscoveryModeChanged(mode: Int) {
        if (mode == DISCOVERY_MODE_NONE) devices.stop() else devices.discover(isActive = mode == DISCOVERY_MODE_ACTIVE)
        update()
    }

    override fun onConnect(display: RemoteDisplay) {
        if (display.id == controller.current?.device?.deviceId) return update()
        val device = devices.find(display.id) ?: return update()
        // Reports that it is connecting, within the 5 seconds that the system allows for that.
        controller.start(device)
    }

    override fun onDisconnect(display: RemoteDisplay) {
        if (display.id == controller.current?.device?.deviceId) controller.stop()
    }

    override fun onMirroringChanged(mirroring: Mirroring) = update()

    private fun update() {
        val mirroring = controller.current
        val shown = LinkedHashMap<String, CastDevice>()
        if (discoveryMode != DISCOVERY_MODE_NONE) devices.devices.associateByTo(shown) { it.deviceId }
        mirroring?.device?.let { shown[it.deviceId] = it }
        // The system rejects all displays if one lacks these.
        shown.values.removeAll { it.deviceId.isEmpty() || it.friendlyName.isEmpty() }

        for (display in displays.toList()) if (display.id !in shown) removeDisplay(display)
        for (device in shown.values) {
            val known = findRemoteDisplay(device.deviceId)
            val display = known ?: RemoteDisplay(device.deviceId, device.friendlyName)
            val isMirroring = mirroring?.device?.deviceId == device.deviceId
            display.name = device.friendlyName
            display.description = device.modelName
            display.status = when {
                !isMirroring -> RemoteDisplay.STATUS_AVAILABLE
                mirroring?.isConnected == true -> RemoteDisplay.STATUS_CONNECTED
                else -> RemoteDisplay.STATUS_CONNECTING
            }
            display.presentationDisplayId = if (isMirroring) mirroring?.displayId ?: -1 else -1
            if (known == null) addDisplay(display) else updateDisplay(display)
        }
    }
}
