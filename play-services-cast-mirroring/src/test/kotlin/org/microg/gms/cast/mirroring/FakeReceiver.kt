/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import org.json.JSONArray
import org.json.JSONObject
import org.microg.gms.cast.protocol.CastFraming
import org.microg.gms.cast.protocol.CastMessage
import org.microg.gms.cast.protocol.CastNamespaces
import org.microg.gms.cast.protocol.DeviceAuthMessage
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

internal const val MEDIA_APP_ID = "CC1AD845"

/** A receiver on this machine that speaks CastV2 over TLS like a Chromecast, and takes whatever it is offered. */
internal class FakeReceiver(val id: String, val capabilities: Int, private val appIds: Set<String>) : Closeable {
    class Received(val connection: Int, val message: CastMessage) {
        val json = message.payloadUtf8?.let(::JSONObject) ?: JSONObject()
        val type: String = json.optString("type")
        override fun toString() = "#$connection ${message.sourceId}>${message.destinationId} ${message.payloadUtf8}"
    }

    class App(val id: String) {
        val sessionId = UUID.randomUUID().toString()
        val transportId = "web-$sessionId"
    }

    private inner class Connection(val id: Int, private val socket: SSLSocket) : Closeable {
        /** By what the sender called itself, and what it connected to. */
        val virtualConnections = CopyOnWriteArrayList<Pair<String, String>>()

        fun run() = use {
            try {
                socket.startHandshake()
                connections += this
                while (true) handle(this, CastMessage.decode(CastFraming.readFrame(socket.inputStream)))
            } catch (e: IOException) {
                // It is closed then.
            }
        }

        fun send(message: CastMessage) = try {
            synchronized(this) { socket.outputStream.write(CastFraming.frame(message.encode())) }
        } catch (e: IOException) {
            // It is closed then.
        }

        fun send(source: String, destination: String, namespace: String, json: JSONObject) = send(CastMessage(source, destination, namespace, json.toString()))

        fun reply(request: Received, json: JSONObject) = send(request.message.destinationId, request.message.sourceId, request.message.namespace, json)

        override fun close() {
            connections -= this
            socket.close()
        }
    }

    /** How it reacts to being told to launch an app. */
    enum class Launch {
        NORMAL,

        /** First tells what ran before. */
        ANSWERS_EARLY,

        /** Asks its owner, and then tells everyone about the app, but not as the answer. */
        ASKS_OWNER,
    }

    private val tls = TestTls.newServerContext()
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port = server.localPort
    private val connections = CopyOnWriteArrayList<Connection>()
    val connectionCount get() = connections.size
    val received = CopyOnWriteArrayList<Received>()

    @Volatile
    var launch = Launch.NORMAL

    @Volatile
    var app: App? = null

    init {
        thread(isDaemon = true) {
            try {
                var id = 0
                while (true) {
                    val socket = server.accept()
                    // Without a name of the peer, Conscrypt would look for it.
                    val connection = Connection(++id, (tls.socketFactory.createSocket(socket, "127.0.0.1", socket.port, true) as SSLSocket).apply { useClientMode = false })
                    thread(isDaemon = true) { connection.run() }
                }
            } catch (e: IOException) {
                // It is closed then.
            }
        }
    }

    fun received(type: String) = received.filter { it.type == type }

    /** The apps it was asked for. */
    val askedFor: Set<String>
        get() = received("GET_APP_AVAILABILITY").flatMapTo(mutableSetOf()) { it.json.getJSONArray("appId").values() }

    /** Someone or something on the receiver ends the app. */
    @Synchronized
    fun endApp() {
        app = null
        broadcastStatus()
    }

    /** The app ends the connection to who uses it, but still runs. */
    fun closeApp() = eachVirtualConnection(app!!.transportId) { connection, sender ->
        connection.send(app!!.transportId, sender, CastNamespaces.CONNECTION, JSONObject().put("type", "CLOSE"))
    }

    fun dropConnections() = connections.forEach { it.close() }

    override fun close() {
        server.close()
        dropConnections()
    }

    @Synchronized
    private fun handle(connection: Connection, message: CastMessage) {
        if (message.namespace == CastNamespaces.DEVICE_AUTH) {
            return connection.send(CastMessage(message.destinationId, message.sourceId, message.namespace, DeviceAuthMessage.Error(0).encode()))
        }
        val request = Received(connection.id, message).also { received += it }
        val virtualConnection = message.sourceId to message.destinationId
        when (message.namespace) {
            CastNamespaces.CONNECTION -> if (request.type == "CONNECT") connection.virtualConnections += virtualConnection else connection.virtualConnections -= virtualConnection
            CastNamespaces.HEARTBEAT -> connection.reply(request, JSONObject().put("type", "PONG"))
            // Ignores everyone who did not connect first
            else -> if (virtualConnection in connection.virtualConnections) when (message.destinationId) {
                PLATFORM -> handlePlatform(connection, request)
                app?.transportId -> if (request.type == "OFFER") connection.reply(request, answer(request.json))
            }
        }
    }

    private fun handlePlatform(connection: Connection, request: Received) {
        fun reply(json: JSONObject) = connection.reply(request, json.put("requestId", request.json.optInt("requestId")).putOpt("request_id", request.json.opt("request_id")))
        when (request.type) {
            "eureka_info" -> reply(JSONObject().put("type", "eureka_info").put("response_code", 200).put("data", JSONObject().put("version", 4)))
            "GET_STATUS" -> reply(status())
            "GET_APP_AVAILABILITY" -> {
                val availability = JSONObject()
                for (appId in request.json.getJSONArray("appId").values()) availability.put(appId, if (appId in appIds) "APP_AVAILABLE" else "APP_UNAVAILABLE")
                reply(JSONObject().put("type", request.type).put("responseType", request.type).put("availability", availability))
            }
            "LAUNCH" -> {
                val appId = request.json.getString("appId")
                if (appId !in appIds) return reply(JSONObject().put("type", "LAUNCH_ERROR").put("reason", "NOT_FOUND"))
                when (launch) {
                    Launch.NORMAL -> {}
                    Launch.ANSWERS_EARLY -> reply(status())
                    Launch.ASKS_OWNER -> reply(JSONObject().put("type", "LAUNCH_STATUS").put("status", "USER_PENDING_AUTHORIZATION"))
                }
                app = App(appId)
                if (launch == Launch.NORMAL) reply(status())
                broadcastStatus()
            }
            "STOP" -> if (request.json.getString("sessionId") == app?.sessionId) {
                app = null
                reply(status())
                broadcastStatus()
            }
        }
    }

    /** Takes all streams. */
    private fun answer(request: JSONObject): JSONObject {
        val streams = request.getJSONObject("offer").getJSONArray("supportedStreams")
        val offers = (0 until streams.length()).map(streams::getJSONObject)
        val answer = JSONObject().put("udpPort", 2344).put("sendIndexes", JSONArray(offers.map { it.getInt("index") })).put("ssrcs", JSONArray(offers.map { it.getInt("ssrc") + 1 }))
        return JSONObject().put("type", "ANSWER").put("seqNum", request.getInt("seqNum")).put("result", "ok").put("answer", answer)
    }

    private fun status(): JSONObject {
        val status = JSONObject().put("volume", JSONObject().put("level", 0.5).put("muted", false))
        app?.let { status.put("applications", JSONArray().put(JSONObject().put("appId", it.id).put("sessionId", it.sessionId).put("transportId", it.transportId))) }
        return JSONObject().put("type", "RECEIVER_STATUS").put("status", status)
    }

    private fun broadcastStatus() = eachVirtualConnection(PLATFORM) { connection, _ ->
        connection.send(PLATFORM, "*", CastNamespaces.RECEIVER, status().put("requestId", 0))
    }

    private fun eachVirtualConnection(to: String, block: (Connection, String) -> Unit) {
        for (connection in connections) for ((sender, destination) in connection.virtualConnections) if (destination == to) block(connection, sender)
    }

    private fun JSONArray.values() = (0 until length()).map(::getString)

    companion object {
        private const val PLATFORM = "receiver-0"
    }
}
