/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.protocol

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.fail
import java.io.Closeable
import java.io.DataInputStream
import java.net.BindException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.Principal
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

const val LOCALHOST = "127.0.0.1"
const val DEFAULT_MEDIA_RECEIVER = "CC1AD845"

/** Waits until [block] returns something other than `null` or `false`. */
fun <T : Any> eventually(what: String = "condition", timeoutMs: Long = 10_000, block: () -> T?): T {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (true) {
        val result = block()
        if (result != null && result != false) return result
        if (System.nanoTime() > deadline) fail("Timeout waiting for $what")
        Thread.sleep(5)
    }
}

/** A receiver that speaks CastV2 over TLS like a Chromecast. */
class FakeCastReceiver(port: Int = 0) : Closeable {
    class Received(val connection: Connection, val message: CastMessage) {
        val json: JSONObject? = message.payloadUtf8?.let { JSONObject(it) }
        val type: String? = json?.optString("type")
        override fun toString() = "#${connection.id} $message ${message.payloadUtf8.orEmpty()}"
    }

    inner class Connection(val id: Int, private val socket: SSLSocket) {
        /** By what the sender called itself, and what it connected to. */
        val virtualConnections = CopyOnWriteArrayList<Pair<String, String>>()
        var clientCertificate: X509Certificate? = null

        @Volatile
        var isOpen = true

        internal fun run() {
            try {
                socket.startHandshake()
                clientCertificate = try {
                    socket.session.peerCertificates.first() as X509Certificate
                } catch (e: Exception) {
                    null
                }
                connections.add(this)
                val input = DataInputStream(socket.inputStream)
                while (true) handle(this, CastMessage.decode(CastFraming.readFrame(input)))
            } catch (e: Exception) {
                // Closed
            } finally {
                isOpen = false
                close()
                accepted.remove(this)
            }
        }

        fun send(message: CastMessage) = sendRaw(CastFraming.frame(message.encode()))

        fun send(source: String, destination: String, namespace: String, json: JSONObject) = send(CastMessage(source, destination, namespace, json.toString()))

        @Synchronized
        fun sendRaw(data: ByteArray) {
            try {
                socket.outputStream.write(data)
                socket.outputStream.flush()
            } catch (e: Exception) {
                // Closed
            }
        }

        fun close() {
            try {
                socket.close()
            } catch (e: Exception) {
                // Closed already
            }
        }
    }

    internal val identity = CastClientCertificate.generate(System.currentTimeMillis(), "fake receiver")
    private val sslContext = SSLContext.getInstance("TLS").apply { init(arrayOf(ServerKeyManager(identity)), arrayOf(TrustAll), null) }
    private lateinit var server: ServerSocket
    private lateinit var acceptor: Thread
    val port: Int
    private val delayed = Executors.newScheduledThreadPool(1, CastExecutors.daemonThreads("FakeReceiver"))

    /** All connections there ever were. */
    val connections = CopyOnWriteArrayList<Connection>()

    /** Also those that are not established yet, even though the sender may consider them to be. */
    private val accepted = CopyOnWriteArrayList<Connection>()
    val received = CopyOnWriteArrayList<Received>()

    // Behavior
    /** Accept connections only to close them right away. */
    @Volatile var refuse = false
    val refused = AtomicInteger()
    @Volatile var answerPings = true
    @Volatile var deviceAuth: (DeviceAuthMessage.Challenge) -> ByteArray? = { DeviceAuthMessage.Error(0).encode() }
    @Volatile var answerRequests = true
    @Volatile var sendLaunchStatus = false
    @Volatile var launchDelayMs = 0L
    @Volatile var launchError: JSONObject? = null

    /** Answer the launch with the status before the launch. */
    @Volatile var answerLaunchEarly = false

    /** Otherwise only the status that everyone gets tells about the app. */
    @Volatile var answerLaunch = true
    @Volatile var volumeDelayMs = 0L
    @Volatile var eurekaVersion = 12
    @Volatile var tosAccepted = true
    @Volatile var isGroup = false
    val availableApps = CopyOnWriteArrayList(listOf(DEFAULT_MEDIA_RECEIVER))

    /** What to start instead of some app. */
    val standIns = HashMap<String, String>()

    // State
    @Volatile var app: JSONObject? = null
    @Volatile var level = 0.5
    @Volatile var muted = false

    init {
        listen(port)
        this.port = server.localPort
    }

    val openConnections: List<Connection>
        get() = connections.filter { it.isOpen }

    fun received(namespace: String, type: String): List<Received> = received.filter { it.message.namespace == namespace && it.type == type }

    fun awaitReceived(namespace: String, type: String, count: Int = 1): Received =
        eventually("$count times $type on $namespace") { received(namespace, type).takeIf { it.size >= count } }[count - 1]

    /** The only connection there is. */
    fun awaitConnection(): Connection = eventually("connection") { openConnections.singleOrNull() }

    fun dropConnections() = accepted.forEach { it.close() }

    /** Refuses new connections, and drops those that exist. */
    fun stop() {
        server.close()
        // Only then nobody can connect anymore
        acceptor.join()
        dropConnections()
    }

    /** After [stop]. */
    fun restart() = listen(port)

    override fun close() {
        stop()
        delayed.shutdownNow()
    }

    private fun listen(port: Int) {
        // It may take a moment until the port is free after the previous server was closed
        server = eventually("port $port") {
            try {
                ServerSocket(port, 50, InetAddress.getByName(LOCALHOST))
            } catch (e: BindException) {
                null
            }
        }
        val server = server
        acceptor = Thread {
            var id = 0
            try {
                while (true) {
                    val socket = server.accept()
                    if (refuse) {
                        refused.incrementAndGet()
                        socket.close()
                        continue
                    }
                    // Conscrypt would look up the name of the peer if it was not given, and it fails to do so on desktops
                    val tls = sslContext.socketFactory.createSocket(socket, LOCALHOST, socket.port, true) as SSLSocket
                    tls.useClientMode = false
                    tls.wantClientAuth = true
                    val connection = Connection(++id, tls)
                    accepted.add(connection)
                    // Accepted while this was stopped
                    if (server.isClosed) connection.close()
                    Thread { connection.run() }.apply { isDaemon = true }.start()
                }
            } catch (e: Exception) {
                // Stopped
            }
        }.apply { isDaemon = true; start() }
    }

    private fun handle(connection: Connection, message: CastMessage) {
        val received = Received(connection, message)
        this.received.add(received)
        val virtualConnection = message.sourceId to message.destinationId
        when (message.namespace) {
            CastNamespaces.CONNECTION -> when (received.type) {
                "CONNECT" -> connection.virtualConnections.add(virtualConnection)
                "CLOSE" -> {
                    connection.virtualConnections.remove(virtualConnection)
                    // There are receivers that consider this the end of the whole connection
                    if (message.destinationId == "receiver-0") connection.close()
                }
            }

            CastNamespaces.HEARTBEAT -> if (received.type == "PING" && answerPings) {
                connection.send(message.destinationId, message.sourceId, CastNamespaces.HEARTBEAT, JSONObject().put("type", "PONG"))
            }

            CastNamespaces.DEVICE_AUTH -> deviceAuth(DeviceAuthMessage.decode(message.payloadBinary!!) as DeviceAuthMessage.Challenge)?.let {
                connection.send(CastMessage(message.destinationId, message.sourceId, CastNamespaces.DEVICE_AUTH, it))
            }

            // Like a real receiver, ignore everyone who did not connect first
            else -> if (virtualConnection in connection.virtualConnections && answerRequests) handleRequest(received)
        }
    }

    private fun Received.answer(json: JSONObject, idField: String = "requestId") {
        json.put(idField, this.json!!.getLong(idField))
        connection.send(message.destinationId, message.sourceId, message.namespace, json)
    }

    private fun handleRequest(request: Received) {
        val json = request.json ?: return
        when (request.message.namespace) {
            CastNamespaces.RECEIVER -> when (request.type) {
                "GET_STATUS" -> request.answer(status())
                "GET_APP_AVAILABILITY" -> {
                    val availability = JSONObject()
                    val ids = json.getJSONArray("appId")
                    for (i in 0 until ids.length()) availability.put(ids.getString(i), if (ids.getString(i) in availableApps) "APP_AVAILABLE" else "APP_UNAVAILABLE")
                    request.answer(JSONObject().put("type", "GET_APP_AVAILABILITY").put("responseType", "GET_APP_AVAILABILITY").put("availability", availability))
                }

                "LAUNCH" -> launch(request)
                "STOP" -> if (json.getString("sessionId") == app?.getString("sessionId")) {
                    app = null
                    request.answer(status())
                    broadcastStatus()
                } else {
                    request.answer(JSONObject().put("type", "INVALID_REQUEST").put("reason", "INVALID_SESSION_ID"))
                }

                "SET_VOLUME" -> delay(volumeDelayMs) {
                    json.getJSONObject("volume").let { volume ->
                        if (volume.has("level")) level = volume.getDouble("level")
                        if (volume.has("muted")) muted = volume.getBoolean("muted")
                    }
                    request.answer(status())
                    broadcastStatus()
                }

                "SET_USER_EQ" -> request.answer(status())
                else -> request.answer(JSONObject().put("type", "INVALID_REQUEST").put("reason", "INVALID_COMMAND"))
            }

            CastNamespaces.SETUP -> request.answer(
                JSONObject().put("type", "eureka_info").put("response_code", 200).put(
                    "data", JSONObject().put("version", eurekaVersion).put("name", "Living Room").put("tos_accepted", tosAccepted)
                        .put("multizone", JSONObject())
                        .put("device_info", JSONObject().put("ssdp_udn", "c1a57000-0000-0000-0000-000000000001").put("manufacturer", "Google Inc.").put("product_name", "sabrina").put("capabilities", JSONObject().put("multiplexed_connections_supported", true)))
                        .put("build_info", JSONObject().put("build_type", "user").put("cast_build_revision", "3.72").put("system_build_number", "99"))
                ), "request_id"
            )

            CastNamespaces.RECEIVER_DISCOVERY -> request.answer(
                JSONObject().put("type", "DEVICE_INFO").put("deviceCapabilities", "4101").put("deviceId", "c1a57000000000000000000000000001")
                    .put("deviceModel", "Chromecast").put("friendlyName", "Living Room").put("deviceIconUrl", "/setup/icon.png")
            )

            CastNamespaces.MULTIZONE -> when {
                !isGroup -> request.answer(JSONObject().put("type", "INVALID_REQUEST").put("reason", "NOT_GROUP"))
                request.type == "GET_STATUS" -> request.answer(
                    JSONObject().put("type", "MULTIZONE_STATUS").put(
                        "status", JSONObject().put("isMultichannel", false).put(
                            "devices", JSONArray().put(
                                JSONObject().put("deviceId", "speaker-1").put("name", "Kitchen").put("capabilities", 4).put("volume", JSONObject().put("level", 0.25).put("muted", true))
                            )
                        )
                    )
                )

                else -> request.answer(JSONObject().put("type", "PLAYBACK_SESSION_UPDATED"))
            }
        }
    }

    private fun launch(request: Received) {
        val appId = request.json!!.getString("appId")
        if (sendLaunchStatus) request.answer(JSONObject().put("type", "LAUNCH_STATUS").put("status", "USER_PENDING_AUTHORIZATION"))
        launchError?.let {
            request.answer(JSONObject(it.toString()).put("type", "LAUNCH_ERROR"))
            return
        }
        if (answerLaunchEarly) request.answer(status())
        delay(launchDelayMs) {
            startApp(standIns[appId] ?: appId, universalAppId = appId.takeIf { it in standIns })
            if (!answerLaunchEarly && answerLaunch) request.answer(status())
            broadcastStatus()
        }
    }

    fun startApp(appId: String, universalAppId: String? = null, vararg namespaces: String = arrayOf(CastNamespaces.MEDIA, "urn:x-cast:test")): JSONObject {
        val id = UUID.randomUUID().toString()
        return JSONObject().put("appId", appId).put("displayName", "App $appId").put("sessionId", id).put("transportId", "pid-$id").put("statusText", "Ready")
            .put("isIdleScreen", false).put("launchedFromCloud", false).put("senderConnected", true).put("iconUrl", "http://example.org/icon.png")
            .put("namespaces", JSONArray(namespaces.map { JSONObject().put("name", it) }))
            .putOpt("universalAppId", universalAppId).putOpt("appType", universalAppId?.let { "ANDROID_TV" })
            .put("senderApps", JSONArray().put(JSONObject().put("platform", 1).put("package", "org.example.sender").put("url", "example://app")))
            .also { app = it }
    }

    fun broadcastStatus() = openConnections.forEach { it.send("receiver-0", "*", CastNamespaces.RECEIVER, status().put("requestId", 0)) }

    private fun status(): JSONObject = JSONObject().put("type", "RECEIVER_STATUS").put(
        "status", JSONObject()
            .put("isActiveInput", true).put("isStandBy", false)
            .put("volume", JSONObject().put("controlType", "attenuation").put("level", level).put("muted", muted).put("stepInterval", 0.05))
            .apply { app?.let { put("applications", JSONArray().put(it)) } }
    )

    private fun delay(ms: Long, block: () -> Unit) {
        if (ms > 0) delayed.schedule(block, ms, TimeUnit.MILLISECONDS) else block()
    }

    private object TrustAll : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private class ServerKeyManager(private val identity: CastClientCertificate.Identity) : X509ExtendedKeyManager() {
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf("server")
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = "server"
        override fun getCertificateChain(alias: String?) = arrayOf(identity.certificate)
        override fun getPrivateKey(alias: String?) = identity.privateKey
    }
}

/** With everything that takes time being much faster. */
fun fastConfig(
    deviceAuthMode: CastDeviceAuthMode = CastDeviceAuthMode.LOG_ONLY,
    heartbeatIntervalMs: Long = 100,
    heartbeatTimeoutMs: Long = 10_000,
    reconnectDelaysMs: List<Long> = listOf(20, 50, 100, 200, 300),
    requestTimeoutMs: Long = 5_000,
    launchTimeoutMs: Long = 5_000,
    maxQueuedBytes: Int = 512 * 1024
) = CastTransportConfig(
    tls = CastClientTls(),
    deviceAuthMode = deviceAuthMode,
    heartbeatIntervalMs = heartbeatIntervalMs,
    heartbeatTimeoutMs = heartbeatTimeoutMs,
    reconnectDelaysMs = reconnectDelaysMs,
    requestTimeoutMs = requestTimeoutMs,
    launchTimeoutMs = launchTimeoutMs,
    maxQueuedBytes = maxQueuedBytes
)

/** A port nobody listens on. */
fun unusedPort(): Int = java.net.ServerSocket(0, 1, InetAddress.getByName(LOCALHOST)).use { it.localPort }
