/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast

import android.os.Handler
import com.google.android.gms.cast.CastStatusCodes
import org.microg.gms.cast.protocol.CastDeviceClient
import org.microg.gms.cast.protocol.CastDeviceConnection
import org.microg.gms.cast.protocol.CastExecutors
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** What is going on with a receiver some app is connected to. This is a snapshot that does not change. */
data class CastSession(
    val deviceId: String,
    val host: String,
    val port: Int,
    val state: State,
    /** Between 0 and 1, or -1 if unknown. */
    val volume: Double,
    val isMuted: Boolean,
    /** The smallest possible change of the volume, or -1 if unknown. */
    val volumeStepInterval: Double,
    /** Whether the volume can't be changed. */
    val isVolumeFixed: Boolean,
    /** The app that runs on the receiver. */
    val appId: String?,
    val appName: String?,
    val appSessionId: String?,
    val statusText: String?,
    /** Whether the app on the receiver is in use from this device. */
    val hasJoinedApp: Boolean,
    /** The apps that are connected to the receiver. */
    val packageNames: List<String>
) {
    enum class State { CONNECTING, CONNECTED, SUSPENDED }

    val isConnected: Boolean
        get() = state == State.CONNECTED
}

/**
 * The receivers that are in use, by the id of the device.
 *
 * This allows to see and to control them without a connection of its own. All methods can be called from any thread and don't
 * block. Those that change something return `false` if there is no session with the device.
 */
object CastSessionRegistry {
    interface Listener {
        fun onSessionChanged(session: CastSession)
        fun onSessionEnded(deviceId: String)
    }

    private class Entry(val connection: CastDeviceConnection, val session: CastSession)

    private class Registration(val listener: Listener, val handler: Handler?)

    private val entries = ConcurrentHashMap<String, Entry>()
    private val registrations = CopyOnWriteArrayList<Registration>()

    @JvmStatic
    fun getSession(deviceId: String): CastSession? = entries[deviceId]?.session

    @JvmStatic
    fun getSessions(): List<CastSession> = entries.values.map { it.session }

    /** @param handler where to call the listener, otherwise it is called on a background thread on which it must not block */
    @JvmStatic
    @JvmOverloads
    fun addListener(listener: Listener, handler: Handler? = null) {
        registrations.add(Registration(listener, handler))
    }

    @JvmStatic
    fun removeListener(listener: Listener) {
        registrations.forEach { if (it.listener === listener) registrations.remove(it) }
    }

    /** @param level between 0 and 1 */
    @JvmStatic
    fun setVolume(deviceId: String, level: Double): Boolean = withClient(deviceId) { connection, client -> connection.volume.setLevel(client, level) }

    /** Changes the volume by [delta], which adds up if called several times in a row. */
    @JvmStatic
    fun adjustVolume(deviceId: String, delta: Double): Boolean =
        withClient(deviceId) { connection, client -> connection.volume.adjustLevel(client, delta) }

    @JvmStatic
    fun setMute(deviceId: String, muted: Boolean): Boolean = withClient(deviceId) { connection, client -> connection.volume.setMuted(client, muted) }

    /** Stops the app that runs on the receiver, which ends the session of every app that uses it. */
    @JvmStatic
    fun stopApp(deviceId: String): Boolean = withClient(deviceId) { connection, _ -> connection.stopApp() }

    /** Disconnects from the receiver, but keeps its app running. */
    @JvmStatic
    fun disconnect(deviceId: String): Boolean = withClient(deviceId) { connection, _ -> connection.disconnect(CastStatusCodes.SUCCESS) }

    private fun withClient(deviceId: String, block: (CastDeviceConnection, CastDeviceClient) -> Unit): Boolean {
        val connection = entries[deviceId]?.connection ?: return false
        CastExecutors.onControl { connection.anyClient?.let { block(connection, it) } }
        return true
    }

    internal fun publish(connection: CastDeviceConnection) {
        val deviceId = connection.key.deviceId
        val state = when (connection.state) {
            CastDeviceConnection.State.IDLE, CastDeviceConnection.State.CONNECTING -> CastSession.State.CONNECTING
            CastDeviceConnection.State.CONNECTED -> CastSession.State.CONNECTED
            CastDeviceConnection.State.SUSPENDED -> CastSession.State.SUSPENDED
            CastDeviceConnection.State.CLOSED -> {
                val entry = entries[deviceId]
                if (entry != null && entry.connection === connection) {
                    entries.remove(deviceId)
                    notifyListeners { it.onSessionEnded(deviceId) }
                }
                return
            }
        }
        val status = connection.effectiveStatus
        val app = status?.application
        val session = CastSession(
            deviceId = deviceId,
            host = connection.key.host,
            port = connection.key.port,
            state = state,
            volume = status?.volumeLevel ?: -1.0,
            isMuted = status?.isMuted ?: false,
            volumeStepInterval = status?.volumeStepInterval ?: -1.0,
            isVolumeFixed = status?.isVolumeFixed ?: false,
            appId = app?.publicAppId,
            appName = app?.displayName,
            appSessionId = app?.sessionId,
            statusText = app?.statusText,
            hasJoinedApp = connection.hasJoinedApp,
            packageNames = connection.packageNames
        )
        val previous = entries.put(deviceId, Entry(connection, session))
        if (previous?.session != session) notifyListeners { it.onSessionChanged(session) }
    }

    private fun notifyListeners(block: (Listener) -> Unit) = registrations.forEach { registration ->
        if (registration.handler != null) {
            registration.handler.post { block(registration.listener) }
        } else {
            block(registration.listener)
        }
    }
}
