/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import android.content.Context
import com.google.android.gms.cast.CastDevice
import com.google.android.gms.cast.CastStatusCodes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import org.json.JSONArray
import org.json.JSONObject
import org.microg.gms.cast.protocol.CastAppConnection
import org.microg.gms.cast.protocol.CastConnectionPool
import org.microg.gms.cast.protocol.CastDeviceClient
import org.microg.gms.cast.protocol.CastDeviceKey
import org.microg.gms.cast.protocol.CastLaunchOptions
import org.microg.gms.cast.protocol.CastNamespaces
import org.microg.gms.cast.protocol.CastReceiverApp
import org.microg.gms.cast.protocol.CastReceiverStatus
import org.microg.gms.cast.protocol.CastResult
import org.microg.gms.cast.protocol.CastV2Transport
import java.io.IOException

/**
 * Uses the connection to the receiver that everyone who casts shares, see [CastConnectionPool].
 *
 * The pool opens the connection, keeps it alive and gives each request an id that is unique on it. So what a [MirroringReceiver]
 * sends for that is not sent as it is, but done and answered by the pool.
 */
internal class PooledCastV2Channel private constructor(pool: CastConnectionPool, device: CastDevice) : CastV2Channel, CastDeviceClient.Listener {
    // Joins the app again, so that mirroring goes on after a short interruption
    private val client = pool.newClient(CastDeviceKey(device.deviceId, device.address, device.servicePort), PACKAGE_NAME, this, rejoinApp = true)
    private val connected = CompletableDeferred<Unit>()
    private val received = Channel<CastV2Message>(Channel.UNLIMITED)
    override val messages get() = received

    @Volatile
    private var failure: IOException? = null

    /** A launch that was answered before the app runs. Only used on the thread of the pool, like everything the pool calls. */
    private var pendingLaunch: PendingLaunch? = null

    private class PendingLaunch(val appId: String, val requestId: Int)

    override fun send(message: CastV2Message) {
        failure?.let { throw IOException(it.message, it) }
        when (message.namespace) {
            CastNamespaces.CONNECTION -> {
                // Is connected by the pool, as soon as it knows what to connect to
            }
            CastNamespaces.HEARTBEAT -> if (client.isConnected) receive(CastNamespaces.HEARTBEAT, JSONObject().put("type", "PONG"))
            CastNamespaces.RECEIVER -> request(JSONObject(message.payload))
            else -> client.sendAppMessage(message.destination, message.namespace, message.payload) { if (it is CastResult.Failure) fail(it.statusCode) }
        }
    }

    private fun request(request: JSONObject) {
        when (val type = request.getString("type")) {
            "LAUNCH" -> {
                val launch = PendingLaunch(request.getString("appId"), request.getInt("requestId"))
                // What runs already mirrors something else
                val options = CastLaunchOptions(relaunchIfRunning = true, language = request.optString("language"), androidReceiverCompatible = true)
                client.launchApp(launch.appId, options) { onLaunched(launch, it) }
            }
            "STOP" -> client.stopApp(request.getString("sessionId")) { }
            else -> throw IllegalArgumentException(type)
        }
    }

    private fun onLaunched(launch: PendingLaunch, result: CastResult<CastAppConnection>) {
        when (result) {
            is CastResult.Success -> {
                val app = result.value.app
                // May also be what ran before
                if (app.matches(launch.appId)) receive(CastNamespaces.RECEIVER, statusOf(app, launch)) else pendingLaunch = launch
            }
            is CastResult.Failure -> receive(
                CastNamespaces.RECEIVER, JSONObject().put("type", "LAUNCH_ERROR").put("requestId", launch.requestId).put("reason", result.statusCode)
            )
        }
    }

    private fun statusOf(app: CastReceiverApp, launch: PendingLaunch): JSONObject {
        val application = JSONObject().put("appId", launch.appId).put("sessionId", app.sessionId).put("transportId", app.transportId)
        return JSONObject().put("type", "RECEIVER_STATUS").put("requestId", launch.requestId).put("status", JSONObject().put("applications", JSONArray().put(application)))
    }

    private fun receive(namespace: String, message: JSONObject) = receive(CastV2Transport.PLATFORM_RECEIVER, namespace, message.toString())

    private fun receive(source: String, namespace: String, message: String) {
        received.trySend(CastV2Message(source, client.sourceId, namespace, message))
    }

    private fun fail(statusCode: Int) {
        val e = IOException("No connection to the receiver: $statusCode")
        failure = e
        connected.completeExceptionally(e)
        received.close(e)
    }

    override fun close() {
        client.disconnect()
        fail(CastStatusCodes.CANCELED)
    }

    // Called by the pool

    override fun onConnected(reconnected: Boolean) {
        connected.complete(Unit)
    }

    override fun onConnectionFailed(statusCode: Int) = fail(statusCode)

    override fun onDisconnected(reason: Int) = fail(reason)

    override fun onReceiverStatus(status: CastReceiverStatus) {
        val launch = pendingLaunch ?: return
        if (status.applications.none { it.matches(launch.appId) }) return
        pendingLaunch = null
        client.joinApp(launch.appId, null) { onLaunched(launch, it) }
    }

    override fun onTextMessage(namespace: String, message: String) = receive(client.currentApp?.transportId.orEmpty(), namespace, message)

    override fun onAppDisconnected(reason: Int) = onAppConnectionClosed()

    override fun onAppConnectionClosed() {
        // Otherwise it is about what ran before
        if (pendingLaunch == null) receive(CastNamespaces.CONNECTION, JSONObject().put("type", "CLOSE"))
    }

    class Factory(private val pool: CastConnectionPool) : CastV2Channel.Factory {
        constructor(context: Context) : this(CastConnectionPool.getInstance(context))

        override suspend fun open(device: CastDevice): CastV2Channel {
            val channel = PooledCastV2Channel(pool, device)
            try {
                channel.client.connect()
                channel.connected.await()
            } catch (e: Throwable) {
                channel.close()
                throw e
            }
            return channel
        }
    }

    companion object {
        /** What the receiver gets to know as the app that connects. */
        private const val PACKAGE_NAME = "gms_cast_mirroring"
    }
}
