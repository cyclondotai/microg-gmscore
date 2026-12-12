/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.protocol

import android.content.Context
import com.google.android.gms.cast.CastStatusCodes
import org.json.JSONObject
import org.microg.gms.cast.CastSessionRegistry
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Makes everyone who uses the same receiver share a single connection to it. */
class CastConnectionPool(val config: CastTransportConfig = CastTransportConfig()) {
    private val connections = ConcurrentHashMap<CastDeviceKey, CastDeviceConnection>()
    private val nextSourceId = AtomicInteger(1)

    /** How many connections are open, or are about to be. */
    val connectionCount: Int
        get() = connections.size

    /**
     * @param rejoinApp whether the client connects to the app on the receiver again after the connection was lost. Otherwise it
     *                  is up to the listener to do so.
     */
    @JvmOverloads
    fun newClient(key: CastDeviceKey, packageName: String, listener: CastDeviceClient.Listener, rejoinApp: Boolean = false): CastDeviceClient =
        CastDeviceClient(this, key, packageName, rejoinApp, listener)

    internal fun newSourceId(packageName: String): String = "$packageName-${nextSourceId.getAndIncrement()}"

    /** Call [CastDeviceConnection.attach] for a connection to stay open. */
    internal fun acquire(key: CastDeviceKey): CastDeviceConnection = connections[key] ?: CastDeviceConnection(this, key).also { connections[key] = it }

    internal fun remove(connection: CastDeviceConnection) {
        if (connections[connection.key] === connection) connections.remove(connection.key)
    }

    companion object {
        @Volatile
        private var instance: CastConnectionPool? = null

        @JvmStatic
        fun getInstance(context: Context): CastConnectionPool = instance ?: synchronized(this) {
            instance ?: CastConnectionPool(CastTransportConfig(tls = CastClientTls(networks = CastLocalNetworkSelector(context)))).also { instance = it }
        }
    }
}

/** The shared connection to a receiver. Only used on [CastExecutors.control]. */
internal class CastDeviceConnection(private val pool: CastConnectionPool, val key: CastDeviceKey) : CastV2Transport.Listener {
    enum class State { IDLE, CONNECTING, CONNECTED, SUSPENDED, CLOSED }

    val transport = CastV2Transport(key.host, key.port, pool.config, this)
    val volume = CastVolumeController(this, pool.config.volumeTimeoutMs)
    private val clients = LinkedHashSet<CastDeviceClient>()
    private var status: CastReceiverStatus? = null

    var state = State.IDLE
        private set

    val isConnected: Boolean
        get() = state == State.CONNECTED

    val packageNames: List<String>
        get() = clients.map { it.packageName }

    val hasJoinedApp: Boolean
        get() = clients.any { it.currentApp != null }

    /** The status, as it is going to be when all pending changes are done. */
    val effectiveStatus: CastReceiverStatus?
        get() = status?.let { volume.applyTo(it) }

    /** Any of the clients, for requests that are not on behalf of a certain one. */
    val anyClient: CastDeviceClient?
        get() = clients.firstOrNull()

    val reportedStatus: CastReceiverStatus?
        get() = status

    fun attach(client: CastDeviceClient) {
        clients.add(client)
        connectVirtual(client, CastV2Transport.PLATFORM_RECEIVER)
        when (state) {
            State.IDLE -> {
                state = State.CONNECTING
                transport.connect()
            }

            State.CONNECTED -> {
                client.handleConnected()
                effectiveStatus?.let { client.handleStatus(it) } ?: client.getStatus { }
            }

            else -> {}
        }
        publish()
    }

    fun detach(client: CastDeviceClient) {
        if (!clients.remove(client)) return
        if (clients.isEmpty()) {
            transport.close()
            shutdown()
        } else {
            client.destinations.forEach { transport.closeVirtual(client.sourceId, it) }
            publish()
        }
    }

    /** Ends the connection for all clients. */
    fun disconnect(reason: Int) {
        if (state == State.CLOSED) return
        transport.close()
        shutdown().forEach { it.handleDisconnected(reason) }
    }

    /** Stops the app. All clients that are connected to it are going to notice. */
    fun stopApp() {
        val sessionId = status?.application?.sessionId ?: return
        anyClient?.receiverRequest(JSONObject().put("type", "STOP").put("sessionId", sessionId)) { }
    }

    fun connectVirtual(client: CastDeviceClient, destinationId: String, connectionType: Int = CastDeviceClient.CONNECTION_TYPE_STRONG) {
        client.destinations.add(destinationId)
        transport.connectVirtual(client.sourceId, destinationId) {
            CastDeviceClient.connectPayload(client.packageName, connectionType.takeIf { destinationId != CastV2Transport.PLATFORM_RECEIVER })
        }
    }

    fun closeVirtual(client: CastDeviceClient, destinationId: String) {
        client.destinations.remove(destinationId)
        transport.closeVirtual(client.sourceId, destinationId)
    }

    /** Lets others know about changes to this connection. */
    fun publish() = CastSessionRegistry.publish(this)

    private fun shutdown(): List<CastDeviceClient> {
        state = State.CLOSED
        volume.reset()
        pool.remove(this)
        val remaining = clients.toList()
        clients.clear()
        publish()
        return remaining
    }

    override fun onConnected() = onControl { handleConnected() }

    override fun onReconnected() = onControl { handleConnected() }

    private fun handleConnected() {
        state = State.CONNECTED
        clients.toList().forEach { it.handleConnected() }
        publish()
        anyClient?.getStatus { }
    }

    override fun onConnectionFailed(statusCode: Int) = onControl {
        shutdown().forEach { it.handleConnectionFailed(statusCode) }
    }

    override fun onSuspended(reason: Int) = onControl {
        state = State.SUSPENDED
        volume.reset()
        clients.toList().forEach { it.handleSuspended(reason) }
        publish()
    }

    override fun onDisconnected(reason: Int) = onControl {
        shutdown().forEach { it.handleDisconnected(reason) }
    }

    override fun onMessage(message: CastMessage) = onControl {
        if (message.sourceId == CastV2Transport.PLATFORM_RECEIVER) {
            if (message.namespace == CastNamespaces.RECEIVER) handleReceiverMessage(message.payloadUtf8)
        } else {
            clients.filter {
                message.sourceId in it.destinations && (message.destinationId == CastV2Transport.BROADCAST || message.destinationId == it.sourceId)
            }.forEach { it.handleMessage(message) }
        }
    }

    override fun onVirtualConnectionClosed(sourceId: String, destinationId: String) = onControl {
        clients.firstOrNull { it.sourceId == sourceId }?.let { client ->
            client.destinations.remove(destinationId)
            client.handleVirtualConnectionClosed(destinationId)
        }
    }

    private fun handleReceiverMessage(payload: String?) {
        if (!updateStatus(parseJsonObject(payload ?: return) ?: return)) return
        effectiveStatus?.let { effective -> clients.toList().forEach { it.handleStatus(effective) } }
        publish()
    }

    /** Takes note of the status, without letting others know about it. Returns `false` if this is not about the status. */
    fun updateStatus(message: JSONObject): Boolean {
        if (message.string("type") != "RECEIVER_STATUS") return false
        val previous = status
        var status = CastReceiverStatus.parse(message.optJSONObject("status") ?: return false)
        if (previous != null && status.volumeLevel == null && status.isMuted == null) {
            status = status.copy(
                volumeLevel = previous.volumeLevel, isMuted = previous.isMuted,
                volumeStepInterval = previous.volumeStepInterval, volumeControlType = previous.volumeControlType
            )
        }
        this.status = status
        return true
    }

    /** Events may still arrive after the connection was closed, and must not be reported then. */
    private fun onControl(block: () -> Unit) = CastExecutors.onControl { if (state != State.CLOSED) block() }
}

/**
 * Changes the volume of a receiver. There is only one change at a time, everything that is asked for meanwhile is combined, so
 * that a held volume key neither floods the receiver nor lags behind. Only used on [CastExecutors.control].
 */
internal class CastVolumeController(private val connection: CastDeviceConnection, private val timeoutMs: Long) {
    private var busy = false
    private var generation = 0
    private var level: Double? = null
    private var muted: Boolean? = null
    private var pendingLevel: Double? = null
    private var pendingMuted: Boolean? = null

    fun setLevel(client: CastDeviceClient, value: Double) {
        if (value.isNaN()) return
        pendingLevel = value.coerceIn(0.0, 1.0)
        pump(client)
    }

    fun adjustLevel(client: CastDeviceClient, delta: Double) {
        val current = connection.effectiveStatus?.volumeLevel ?: return
        setLevel(client, current + delta)
    }

    fun setMuted(client: CastDeviceClient, value: Boolean) {
        pendingMuted = value
        pump(client)
    }

    fun applyTo(status: CastReceiverStatus): CastReceiverStatus {
        val level = pendingLevel ?: level
        val muted = pendingMuted ?: muted
        return if (level == null && muted == null) status
        else status.copy(volumeLevel = level ?: status.volumeLevel, isMuted = muted ?: status.isMuted)
    }

    fun reset() {
        generation++
        busy = false
        level = null
        muted = null
        pendingLevel = null
        pendingMuted = null
    }

    private fun pump(client: CastDeviceClient) {
        if (busy) return
        val volume = JSONObject()
        level = pendingLevel
        muted = if (level == null) pendingMuted else null
        if (level != null) {
            pendingLevel = null
            volume.put("level", level)
        } else if (muted != null) {
            pendingMuted = null
            volume.put("muted", muted)
        } else {
            return
        }
        val request = JSONObject().put("type", "SET_VOLUME").put("volume", volume)
        connection.reportedStatus?.let { status ->
            val expected = JSONObject().putOpt("level", status.volumeLevel).putOpt("muted", status.isMuted)
            if (expected.length() > 0) request.put("expectedVolume", expected)
        }
        busy = true
        val generation = generation
        client.receiverRequest(request, timeoutMs) { result ->
            if (generation == this.generation) {
                busy = false
                level = null
                muted = null
                // The response is reported as any other message only after this, but what is next builds on it
                if (result is CastResult.Success) connection.updateStatus(result.value)
                // The client that asked for what is pending may be another one, but that is not important to the receiver
                val next = connection.anyClient
                if (pendingLevel == null && pendingMuted == null) {
                    if (result is CastResult.Failure && result.statusCode != CastStatusCodes.CANCELED) next?.getStatus { }
                } else if (next != null) {
                    pump(next)
                }
            }
        }
    }
}
