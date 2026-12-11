/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast

import android.net.nsd.NsdServiceInfo
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.microg.gms.cast.protocol.CastFraming
import org.microg.gms.cast.protocol.CastMessage
import org.microg.gms.cast.protocol.CastNamespaces
import org.microg.gms.cast.protocol.DeviceAuthMessage
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

/** The default media receiver, which is the only app that receivers can run here. */
internal const val LAB_APP = "CC1AD845"

/** What the app understands apart from media. It answers what it is told, and in reverse if it is binary. */
internal const val LAB_NAMESPACE = "urn:x-cast:org.microg.lab"

/** A receiver as it is announced on the network. */
internal data class LabDevice(val id: String, val name: String, val model: String, val capabilities: Int, val port: Int) {
    val serviceName: String
        get() = "$model-$id"

    fun service(host: InetAddress = InetAddress.getByName("127.0.0.1")) = NsdServiceInfo().also { service ->
        service.serviceName = serviceName
        service.serviceType = "._googlecast._tcp"
        service.port = port
        service.host = host
        val records = mapOf(
            "id" to id, "cd" to "0011223344556677", "rm" to "", "ve" to "05", "md" to model, "ic" to "/setup/icon.png", "fn" to name,
            "ca" to "$capabilities", "st" to "0", "bs" to "FA8FCA000000", "nf" to "1", "rs" to ""
        )
        for ((key, value) in records) service.setAttribute(key, value)
    }
}

/** The receivers on the network: a TV, a speaker, a group of both, and a TV that can't run the app. */
internal class LabReceivers : Closeable {
    val tv = LabReceiver("c1a57000000000000000000000000001", "Living Room TV", "Chromecast", 4101)
    val speaker = LabReceiver("c1a57000000000000000000000000002", "Kitchen Speaker", "Nest-Audio", 4100)
    val group = LabReceiver("c1a57000000000000000000000000003", "Home Group", "Google-Cast-Group", 4132, preferredPort = 32123)
    val legacy = LabReceiver("c1a57000000000000000000000000004", "Legacy Display", "Chromecast-Audio", 4101, runsApp = false)
    val all = listOf(tv, speaker, group, legacy)

    override fun close() = all.forEach { it.close() }
}

/** A receiver that speaks CastV2 over TLS like a Chromecast, with an app that plays media. */
internal class LabReceiver(
    id: String, name: String, model: String, capabilities: Int, preferredPort: Int = 0, private val runsApp: Boolean = true
) : Closeable {
    class Received(val connection: Int, val message: CastMessage) {
        val json: JSONObject? = message.payloadUtf8?.let {
            try {
                JSONObject(it)
            } catch (e: JSONException) {
                null
            }
        }
        val type: String = json?.optString("type").orEmpty()

        override fun toString() = "#$connection ${message.sourceId}>${message.destinationId} ${message.namespace.substringAfterLast(':')} ${message.payloadUtf8}"
    }

    class App {
        val sessionId = UUID.randomUUID().toString()
        val transportId = "web-$sessionId"
        var media: JSONObject? = null
    }

    inner class Connection(val id: Int, private val socket: SSLSocket) {
        /** By what the sender called itself, and what it connected to. */
        val virtualConnections = CopyOnWriteArrayList<Pair<String, String>>()

        fun run() {
            try {
                socket.startHandshake()
                connections.add(this)
                while (true) handle(this, CastMessage.decode(CastFraming.readFrame(socket.inputStream)))
            } catch (e: IOException) {
                // Closed
            } finally {
                close()
            }
        }

        fun send(message: CastMessage) = sendRaw(CastFraming.frame(message.encode()))

        @Synchronized
        fun sendRaw(data: ByteArray) {
            try {
                socket.outputStream.write(data)
                socket.outputStream.flush()
            } catch (e: IOException) {
                // Closed
            }
        }

        fun close() {
            connections.remove(this)
            try {
                socket.close()
            } catch (e: IOException) {
                // Closed already
            }
        }
    }

    private val tls = LabTls.newServerContext()
    private val server: ServerSocket = try {
        ServerSocket(preferredPort, 50, InetAddress.getByName("127.0.0.1"))
    } catch (e: IOException) {
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    }
    private val delayed = Executors.newSingleThreadScheduledExecutor { Thread(it).apply { isDaemon = true } }
    val device = LabDevice(id, name, model, capabilities, server.localPort)

    /** Those that are open. */
    val connections = CopyOnWriteArrayList<Connection>()

    /** Everything that arrived. */
    val received = CopyOnWriteArrayList<Received>()

    @Volatile
    var app: App? = null

    @Volatile
    var level = 0.5

    @Volatile
    var isMuted = false

    @Volatile
    var launchDelayMs = 0L

    /** Says what it is doing during a launch that takes some time. */
    @Volatile
    var sendsLaunchStatus = false

    /** How long it takes to find out whether it can run an app. */
    @Volatile
    var availabilityDelayMs = 0L

    init {
        thread {
            var id = 0
            try {
                while (true) {
                    val socket = server.accept()
                    // Conscrypt would look up the name of the peer if it was not given, and it fails to do so on desktops
                    val ssl = tls.socketFactory.createSocket(socket, "127.0.0.1", socket.port, true) as SSLSocket
                    ssl.useClientMode = false
                    val connection = Connection(++id, ssl)
                    thread { connection.run() }
                }
            } catch (e: IOException) {
                // Closed
            }
        }
    }

    private fun thread(block: () -> Unit) = Thread(block, "LabReceiver").apply { isDaemon = true }.start()

    fun received(type: String): List<Received> = received.filter { it.type == type }

    fun dropConnections() = connections.forEach { it.close() }

    /** Far more than a receiver may ever send at once. */
    fun sendOversizedFrame(length: Int) = connections.forEach { it.sendRaw(ByteBuffer.allocate(4 + length).putInt(length).array()) }

    /** Someone else starts the app. */
    @Synchronized
    fun launch(): App = App().also {
        endApp()
        app = it
        broadcastStatus()
    }

    override fun close() {
        server.close()
        dropConnections()
        delayed.shutdownNow()
    }

    @Synchronized
    private fun handle(connection: Connection, message: CastMessage) {
        val request = Received(connection.id, message).also { received.add(it) }
        val virtualConnection = message.sourceId to message.destinationId
        when (message.namespace) {
            CastNamespaces.CONNECTION -> when (request.type) {
                "CONNECT" -> connection.virtualConnections.add(virtualConnection)
                "CLOSE" -> {
                    connection.virtualConnections.remove(virtualConnection)
                    // There are receivers that consider this the end of the whole connection
                    if (message.destinationId == PLATFORM) connection.close()
                }
            }

            CastNamespaces.HEARTBEAT -> if (request.type == "PING") connection.reply(request, JSONObject().put("type", "PONG"))
            CastNamespaces.DEVICE_AUTH ->
                connection.send(CastMessage(message.destinationId, message.sourceId, message.namespace, DeviceAuthMessage.Error(0).encode()))

            // Ignores everyone who did not connect first
            else -> if (virtualConnection in connection.virtualConnections) when (message.destinationId) {
                PLATFORM -> handlePlatform(connection, request)
                app?.transportId -> handleApp(connection, request)
            }
        }
    }

    private fun Connection.reply(request: Received, json: JSONObject) {
        for (id in listOf("requestId", "request_id")) if (request.json?.has(id) == true) json.put(id, request.json.get(id))
        send(CastMessage(request.message.destinationId, request.message.sourceId, request.message.namespace, json.toString()))
    }

    private fun handlePlatform(connection: Connection, request: Received) {
        val json = request.json ?: return
        when (request.type) {
            "GET_STATUS" -> connection.reply(request, status())
            "GET_APP_AVAILABILITY" -> {
                val availability = JSONObject()
                json.getJSONArray("appId").let { ids -> (0 until ids.length()).map { ids.getString(it) } }
                    .forEach { availability.put(it, if (runsApp && it == LAB_APP) "APP_AVAILABLE" else "APP_UNAVAILABLE") }
                val reply = JSONObject().put("type", request.type).put("responseType", request.type).put("availability", availability)
                delayed.schedule({ connection.reply(request, reply) }, availabilityDelayMs, TimeUnit.MILLISECONDS)
            }

            "LAUNCH" -> if (!runsApp) {
                connection.reply(request, JSONObject().put("type", "LAUNCH_ERROR").put("reason", "NOT_FOUND"))
            } else {
                if (sendsLaunchStatus) connection.reply(request, JSONObject().put("type", "LAUNCH_STATUS").put("status", "USER_ALLOWED"))
                delayed.schedule({
                    launch()
                    connection.reply(request, status())
                }, launchDelayMs, TimeUnit.MILLISECONDS)
            }

            "STOP" -> if (json.optString("sessionId") == app?.sessionId) {
                endApp()
                connection.reply(request, status())
                broadcastStatus()
            } else {
                connection.reply(request, JSONObject().put("type", "INVALID_REQUEST").put("reason", "INVALID_SESSION_ID"))
            }

            "SET_VOLUME" -> {
                val volume = json.getJSONObject("volume")
                if (volume.has("level")) level = volume.getDouble("level")
                if (volume.has("muted")) isMuted = volume.getBoolean("muted")
                connection.reply(request, status())
                broadcastStatus()
            }

            "eureka_info" -> connection.reply(
                request, JSONObject().put("type", "eureka_info").put("response_code", 200)
                    .put("data", JSONObject().put("version", 12).put("name", device.name).put("device_info", JSONObject().put("ssdp_udn", device.id)))
            )

            "GET_DEVICE_INFO" -> connection.reply(
                request, JSONObject().put("type", "DEVICE_INFO").put("deviceId", device.id).put("deviceModel", device.model)
                    .put("friendlyName", device.name).put("deviceCapabilities", "${device.capabilities}")
            )
        }
    }

    private fun handleApp(connection: Connection, request: Received) {
        val app = app ?: return
        when (request.message.namespace) {
            CastNamespaces.MEDIA -> {
                val json = request.json ?: return
                when (request.type) {
                    "LOAD" -> app.media = JSONObject().put("mediaSessionId", 1).put("playerState", "PLAYING").put("playbackRate", 1)
                        .put("currentTime", json.optDouble("currentTime", 0.0)).put("supportedMediaCommands", 15).put("media", json.getJSONObject("media"))

                    "PLAY" -> app.media?.put("playerState", "PLAYING")
                    "PAUSE" -> app.media?.put("playerState", "PAUSED")
                    "SEEK" -> app.media?.put("currentTime", json.getDouble("currentTime"))
                }
                connection.reply(request, app.mediaStatus())
                if (request.type != "GET_STATUS") broadcast(app.transportId, CastNamespaces.MEDIA, app.mediaStatus())
            }

            LAB_NAMESPACE -> connection.send(
                if (request.message.payloadUtf8 != null) {
                    CastMessage(app.transportId, request.message.sourceId, LAB_NAMESPACE, "echo of ${request.message.payloadUtf8}")
                } else {
                    CastMessage(app.transportId, request.message.sourceId, LAB_NAMESPACE, request.message.payloadBinary!!.reversedArray())
                }
            )
        }
    }

    private fun endApp() {
        val transportId = app?.transportId ?: return
        app = null
        for (connection in connections) for ((sender, destination) in connection.virtualConnections) if (destination == transportId) {
            connection.send(CastMessage(transportId, sender, CastNamespaces.CONNECTION, JSONObject().put("type", "CLOSE").toString()))
        }
    }

    private fun App.mediaStatus() = JSONObject().put("type", "MEDIA_STATUS").put("status", JSONArray().apply { media?.let { put(JSONObject(it.toString())) } })

    private fun status() = JSONObject().put("type", "RECEIVER_STATUS").put("status", JSONObject().apply {
        put("isActiveInput", true)
        put("isStandBy", false)
        put("volume", JSONObject().put("controlType", "attenuation").put("level", level).put("muted", isMuted).put("stepInterval", 0.05))
        app?.let { app ->
            put(
                "applications", JSONArray().put(
                    JSONObject().put("appId", LAB_APP).put("displayName", "Default Media Receiver").put("sessionId", app.sessionId)
                        .put("transportId", app.transportId).put("statusText", "Ready To Cast").put("isIdleScreen", false)
                        .put("namespaces", JSONArray(listOf(CastNamespaces.MEDIA, LAB_NAMESPACE).map { JSONObject().put("name", it) }))
                )
            )
        }
    })

    private fun broadcastStatus() = broadcast(PLATFORM, CastNamespaces.RECEIVER, status())

    private fun broadcast(source: String, namespace: String, json: JSONObject) {
        val message = CastMessage(source, "*", namespace, json.put("requestId", 0).toString())
        for (connection in connections) if (connection.virtualConnections.any { it.second == source }) connection.send(message)
    }

    private companion object {
        private const val PLATFORM = "receiver-0"
    }
}
