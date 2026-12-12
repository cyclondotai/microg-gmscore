/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.protocol

import com.google.android.gms.cast.CastStatusCodes
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CastDeviceClientTest {
    private class Recorder : CastDeviceClient.Listener {
        val events = CopyOnWriteArrayList<String>()
        val statuses = CopyOnWriteArrayList<CastReceiverStatus>()

        override fun onConnected(reconnected: Boolean) = add(if (reconnected) "reconnected" else "connected")
        override fun onConnectionFailed(statusCode: Int) = add("failed $statusCode")
        override fun onSuspended(reason: Int) = add("suspended $reason")
        override fun onDisconnected(reason: Int) = add("disconnected $reason")
        override fun onAppDisconnected(reason: Int) = add("app disconnected $reason")
        override fun onAppConnectionClosed() = add("app connection closed")
        override fun onTextMessage(namespace: String, message: String) = add("$namespace: $message")
        override fun onBinaryMessage(namespace: String, message: ByteArray) = add("$namespace: ${message.toList()}")

        override fun onReceiverStatus(status: CastReceiverStatus) {
            statuses.add(status)
        }

        private fun add(event: String) {
            events.add(event)
        }

        fun await(event: String, count: Int = 1) = eventually("$event in $events") { events.count { it == event } >= count }
    }

    private val receiver = FakeCastReceiver()
    private var pool = CastConnectionPool(fastConfig())
    private val recorder = Recorder()
    private val clients = ArrayList<CastDeviceClient>()

    @After
    fun tearDown() {
        clients.forEach { it.disconnect() }
        receiver.close()
        eventually { pool.connectionCount == 0 }
    }

    private fun client(
        listener: CastDeviceClient.Listener = recorder, packageName: String = "org.example", port: Int = receiver.port, rejoinApp: Boolean = false, deviceId: String = "device"
    ): CastDeviceClient = pool.newClient(CastDeviceKey(deviceId, LOCALHOST, port), packageName, listener, rejoinApp).also {
        clients.add(it)
        it.connect()
    }

    private fun connected(rejoinApp: Boolean = false): CastDeviceClient = client(rejoinApp = rejoinApp).also { recorder.await("connected") }

    private fun <T> result(call: ((CastResult<T>) -> Unit) -> Unit): CastResult<T> {
        val results = CopyOnWriteArrayList<CastResult<T>>()
        call { results.add(it) }
        eventually("result") { results.firstOrNull() }
        Thread.sleep(20)
        return results.single()
    }

    private fun <T> value(call: ((CastResult<T>) -> Unit) -> Unit): T = when (val result = result(call)) {
        is CastResult.Success -> result.value
        is CastResult.Failure -> throw AssertionError("Failed: ${result.statusCode}")
    }

    private fun <T> failure(call: ((CastResult<T>) -> Unit) -> Unit): Int = (result(call) as CastResult.Failure).statusCode

    private fun CastDeviceClient.launch(appId: String = DEFAULT_MEDIA_RECEIVER, options: CastLaunchOptions = CastLaunchOptions()) =
        value<CastAppConnection> { launchApp(appId, options, it) }

    private fun launches() = receiver.received(CastNamespaces.RECEIVER, "LAUNCH")

    // Connections

    @Test
    fun `asks for status once connected`() {
        receiver.level = 0.25
        connected()
        val status = eventually { recorder.statuses.firstOrNull() }
        assertEquals(0.25, status.volumeLevel!!, 0.0)
        assertEquals(false, status.isMuted)
        assertEquals(0.05, status.volumeStepInterval!!, 0.0)
        assertEquals(true, status.isActiveInput)
        assertEquals(false, status.isStandBy)
        assertFalse(status.isVolumeFixed)
        assertNull(status.application)
    }

    @Test
    fun `identifies itself`() {
        connected()
        val connect = receiver.awaitReceived(CastNamespaces.CONNECTION, "CONNECT")
        assertTrue(connect.message.sourceId, connect.message.sourceId.matches(Regex("org\\.example-\\d+")))
        assertEquals("receiver-0", connect.message.destinationId)
        assertEquals("org.example", connect.json!!.getJSONObject("origin").getString("package"))
        assertTrue(connect.json.getString("userAgent").startsWith("Android CastSDK,"))
        assertEquals(1, connect.json.getJSONObject("senderInfo").getInt("platform"))
        assertEquals(3, connect.json.getInt("protocolVersion"))
        assertFalse(connect.json.getBoolean("multiplexed"))
        assertFalse(connect.json.has("connType"))
    }

    @Test
    fun `unreachable receiver`() {
        client(port = unusedPort())
        recorder.await("failed ${CastSocketStatus.IO_ERROR}")
        eventually { pool.connectionCount == 0 }
        assertEquals(1, recorder.events.size)
    }

    @Test
    fun `can connect again after failure`() {
        receiver.stop()
        val client = client()
        recorder.await("failed ${CastSocketStatus.IO_ERROR}")
        receiver.restart()
        client.connect()
        recorder.await("connected")
        assertEquals(CastStatusCodes.NETWORK_ERROR, failure { clients.first().apply { disconnect() }.getStatus(it) })
    }

    @Test
    fun `clients of the same receiver share a connection`() {
        val first = connected()
        val recorder2 = Recorder()
        val second = client(recorder2, "com.example.other")
        recorder2.await("connected")
        eventually { recorder2.statuses.isNotEmpty() }
        assertEquals(1, pool.connectionCount)
        assertEquals(1, receiver.connections.size)
        assertNotEquals(first.sourceId, second.sourceId)
        eventually { receiver.awaitConnection().virtualConnections.size >= 2 }
        assertEquals(listOf(first.sourceId, second.sourceId), receiver.awaitConnection().virtualConnections.map { it.first })

        // Both see what the other does, but only one uses the app
        assertTrue(first.launch().wasLaunched)
        eventually { recorder2.statuses.any { it.application?.appId == DEFAULT_MEDIA_RECEIVER } }
        assertNull(second.currentApp)
        second.setVolume(0.75)
        eventually { recorder.statuses.any { it.volumeLevel == 0.75 } }

        // Messages only get to those who are connected to the app
        val transportId = first.currentApp!!.transportId
        val connection = receiver.awaitConnection()
        eventually { connection.virtualConnections.contains(first.sourceId to transportId) }
        connection.send(CastMessage(transportId, "*", "urn:x-cast:test", "to all"))
        connection.send(CastMessage(transportId, first.sourceId, "urn:x-cast:test", "to first"))
        connection.send(CastMessage(transportId, second.sourceId, "urn:x-cast:test", "to second"))
        recorder.await("urn:x-cast:test: to first")
        assertEquals(listOf("connected", "urn:x-cast:test: to all", "urn:x-cast:test: to first"), recorder.events)
        assertEquals(listOf("connected"), recorder2.events)

        val joined = value<CastAppConnection> { second.joinApp(DEFAULT_MEDIA_RECEIVER, null, callback = it) }
        assertEquals(transportId, joined.app.transportId)
        eventually { connection.virtualConnections.contains(second.sourceId to transportId) }
        connection.send(CastMessage(transportId, "*", "urn:x-cast:test", "to both"))
        recorder.await("urn:x-cast:test: to both")
        recorder2.await("urn:x-cast:test: to both")

        // The connection lasts as long as anyone uses it
        first.disconnect()
        eventually { connection.virtualConnections.none { it == first.sourceId to transportId } }
        assertEquals(listOf(second.sourceId to "receiver-0", second.sourceId to transportId), connection.virtualConnections.filter { it.first == second.sourceId })
        assertTrue(connection.isOpen)
        value<CastReceiverStatus> { second.getStatus(it) }
        second.disconnect()
        eventually { !connection.isOpen }
        assertEquals(0, pool.connectionCount)
        assertEquals(emptyList<Any>(), connection.virtualConnections.filter { it.second == transportId })
        assertEquals("App keeps running", DEFAULT_MEDIA_RECEIVER, receiver.app?.getString("appId"))
    }

    @Test
    fun `different receivers do not share a connection`() = FakeCastReceiver().use { group ->
        connected()
        val recorder2 = Recorder()
        val client2 = client(recorder2, port = group.port, deviceId = "group")
        recorder2.await("connected")
        assertEquals(2, pool.connectionCount)
        assertEquals(1, group.connections.size)
        client2.disconnect()
        eventually { pool.connectionCount == 1 }
        eventually { group.openConnections.isEmpty() }
        Unit
    }

    @Test
    fun `client that joins app itself after reconnecting`() {
        val client = connected()
        client.launch()
        receiver.dropConnections()
        recorder.await("suspended ${CastSocketStatus.CHANNEL_CLOSED}")
        recorder.await("reconnected")
        assertNull(client.currentApp)
        val session = receiver.app!!.getString("sessionId")
        val connection = value<CastAppConnection> { client.joinApp(DEFAULT_MEDIA_RECEIVER, session, callback = it) }
        assertFalse(connection.wasLaunched)
        assertEquals(1, launches().size)
        assertEquals(listOf("connected", "suspended ${CastSocketStatus.CHANNEL_CLOSED}", "reconnected"), recorder.events)
    }

    @Test
    fun `client that is joined to app again after reconnecting`() {
        val client = connected(rejoinApp = true)
        client.launch()
        receiver.dropConnections()
        recorder.await("reconnected")
        val transportId = receiver.app!!.getString("transportId")
        eventually { receiver.awaitConnection().virtualConnections.contains(client.sourceId to transportId) }
        assertEquals(transportId, client.currentApp?.transportId)

        // Unless it is gone
        receiver.app = null
        receiver.dropConnections()
        recorder.await("reconnected", 2)
        recorder.await("app disconnected ${CastDeviceClient.APP_ENDED}")
        assertNull(client.currentApp)
    }

    @Test
    fun `connection that is lost for good`() {
        pool = CastConnectionPool(fastConfig(reconnectDelaysMs = listOf(10, 20, 30, 40, 50)))
        val client = connected()
        client.launch()
        receiver.stop()
        recorder.await("disconnected ${CastSocketStatus.IO_ERROR}")
        assertEquals(listOf("connected", "suspended ${CastSocketStatus.CHANNEL_CLOSED}", "disconnected ${CastSocketStatus.IO_ERROR}"), recorder.events)
        assertEquals(0, pool.connectionCount)
        assertFalse(client.isConnected)
        receiver.restart()
        client.connect()
        recorder.await("connected", 2)
    }

    // Apps

    @Test
    fun `asks for available apps`() {
        receiver.availableApps.add("233637DE")
        val client = connected()
        val availability = value<Map<String, Boolean>> { client.getAppAvailability(listOf(DEFAULT_MEDIA_RECEIVER, "233637DE", "NOPE"), it) }
        assertEquals(mapOf(DEFAULT_MEDIA_RECEIVER to true, "233637DE" to true, "NOPE" to false), availability)
    }

    @Test
    fun `launches app`() {
        val client = connected()
        val connection = client.launch(options = CastLaunchOptions(language = "de-DE"))
        assertTrue(connection.wasLaunched)
        assertEquals(DEFAULT_MEDIA_RECEIVER, connection.app.appId)
        assertEquals(receiver.app!!.getString("sessionId"), connection.app.sessionId)
        val launch = launches().single().json!!
        assertEquals(DEFAULT_MEDIA_RECEIVER, launch.getString("appId"))
        assertEquals("de-DE", launch.getString("language"))
        assertEquals("[\"WEB\"]", launch.getJSONArray("supportedAppTypes").toString())
        assertFalse(launch.has("appParams"))

        val connect = receiver.awaitReceived(CastNamespaces.CONNECTION, "CONNECT", 2)
        assertEquals(connection.app.transportId, connect.message.destinationId)
        assertEquals(0, connect.json!!.getInt("connType"))
        Thread.sleep(50)
        assertEquals(listOf("connected"), recorder.events)
    }

    @Test
    fun `launches Android TV app with credentials`() {
        val client = connected()
        client.launch(options = CastLaunchOptions(androidReceiverCompatible = true, credentials = "{\"user\":1}", credentialsType = "android"))
        val launch = launches().single().json!!
        assertEquals("[\"WEB\",\"ANDROID_TV\"]", launch.getJSONArray("supportedAppTypes").toString())
        val credentials = launch.getJSONObject("appParams").getJSONObject("launchCheckerParams").getJSONObject("credentialsData")
        assertEquals("{\"user\":1}", credentials.getString("credentials"))
        assertEquals("android", credentials.getString("credentialsType"))
    }

    @Test
    fun `launch that takes long`() {
        pool = CastConnectionPool(fastConfig(requestTimeoutMs = 200, launchTimeoutMs = 5_000))
        receiver.sendLaunchStatus = true
        receiver.launchDelayMs = 700
        assertTrue(connected().launch().wasLaunched)
        assertEquals(1, launches().size)
    }

    @Test
    fun `launch that takes too long`() {
        pool = CastConnectionPool(fastConfig(launchTimeoutMs = 200))
        receiver.sendLaunchStatus = true
        receiver.launchDelayMs = 60_000
        val client = connected()
        assertEquals(CastStatusCodes.TIMEOUT, failure<CastAppConnection> { client.launchApp("A", callback = it) })
        assertNull(client.currentApp)
    }

    @Test
    fun `launch that the owner of the receiver has to allow`() {
        receiver.sendLaunchStatus = true
        receiver.launchDelayMs = 200
        receiver.answerLaunch = false
        val client = connected()
        assertTrue(client.launch().wasLaunched)
        assertEquals(receiver.app!!.getString("transportId"), client.currentApp?.transportId)
    }

    @Test
    fun `launch whose response comes before the app`() {
        receiver.answerLaunchEarly = true
        receiver.launchDelayMs = 200
        val client = connected()
        assertTrue(client.launch().wasLaunched)
        assertEquals(receiver.app!!.getString("transportId"), client.currentApp?.transportId)
    }

    @Test
    fun `launch that fails`() {
        val client = connected()
        mapOf(
            JSONObject().put("reason", "NOT_FOUND") to CastStatusCodes.APPLICATION_NOT_FOUND,
            JSONObject().put("reason", "BAD_PARAMETER") to 2471,
            JSONObject().put("reason", "CANCELLED") to 2472,
            JSONObject().put("reason", "CAST_INIT_TIMEOUT") to 2473,
            JSONObject().put("reason", "NOT_ALLOWED") to 2474,
            JSONObject().put("reason", "SYSTEM_ERROR") to 2475,
            JSONObject().put("reason", "SOMETHING") to 2476,
            JSONObject().put("reason", "NOT_ALLOWED").put("extendedError", "USER_NOT_ALLOWED") to 2019
        ).forEach { (error, statusCode) ->
            receiver.launchError = error
            assertEquals(error.toString(), statusCode, failure<CastAppConnection> { client.launchApp("A", callback = it) })
        }
        assertNull(client.currentApp)
    }

    @Test
    fun `app that is already running is not launched again`() {
        val app = receiver.startApp(DEFAULT_MEDIA_RECEIVER)
        val client = connected()
        val connection = client.launch()
        assertFalse(connection.wasLaunched)
        assertEquals(app.getString("sessionId"), connection.app.sessionId)
        assertEquals(0, launches().size)
    }

    @Test
    fun `app that is already running is launched again if wanted`() {
        val client = connected()
        val first = client.launch()
        val second = client.launch(options = CastLaunchOptions(relaunchIfRunning = true))
        assertTrue(second.wasLaunched)
        assertNotEquals(first.app.sessionId, second.app.sessionId)
        assertEquals(second.app.transportId, client.currentApp?.transportId)
        eventually { receiver.awaitConnection().virtualConnections.map { it.second } == listOf("receiver-0", second.app.transportId) }
        assertEquals(listOf("connected"), recorder.events)
    }

    @Test
    fun `launches app in place of the running one`() {
        receiver.startApp("OTHER")
        val connection = connected().launch()
        assertTrue(connection.wasLaunched)
        assertEquals(DEFAULT_MEDIA_RECEIVER, connection.app.appId)
    }

    @Test
    fun `joins app by id`() {
        val app = receiver.startApp(DEFAULT_MEDIA_RECEIVER)
        val client = connected()
        val connection = value<CastAppConnection> { client.joinApp(DEFAULT_MEDIA_RECEIVER, app.getString("sessionId"), 2, it) }
        assertFalse(connection.wasLaunched)
        assertEquals(app.getString("transportId"), client.currentApp?.transportId)
        assertEquals(2, receiver.awaitReceived(CastNamespaces.CONNECTION, "CONNECT", 2).json!!.getInt("connType"))
        assertEquals(0, launches().size)
    }

    @Test
    fun `joins app by universal id`() {
        receiver.startApp("TV_APP", universalAppId = "UNIVERSAL")
        val client = connected()
        val connection = value<CastAppConnection> { client.joinApp("UNIVERSAL", null, callback = it) }
        assertEquals("TV_APP", connection.app.appId)
        assertEquals("UNIVERSAL", connection.app.publicAppId)
        assertEquals("TV_APP", value<CastAppConnection> { client.joinApp("TV_APP", null, callback = it) }.app.appId)
    }

    @Test
    fun `joins any app`() {
        receiver.startApp("WHATEVER")
        val client = connected()
        assertEquals("WHATEVER", value<CastAppConnection> { client.joinApp(null, null, callback = it) }.app.appId)
        assertEquals("WHATEVER", value<CastAppConnection> { client.joinApp("", "", callback = it) }.app.appId)
        receiver.startApp("IDLE").put("isIdleScreen", true)
        assertEquals(CastStatusCodes.APPLICATION_NOT_FOUND, failure<CastAppConnection> { client.joinApp(null, null, callback = it) })
    }

    @Test
    fun `app that is not running can not be joined`() {
        val client = connected()
        assertEquals(CastStatusCodes.APPLICATION_NOT_FOUND, failure<CastAppConnection> { client.joinApp(DEFAULT_MEDIA_RECEIVER, null, callback = it) })
        receiver.startApp("OTHER", universalAppId = "OTHER_UNIVERSAL")
        assertEquals(CastStatusCodes.APPLICATION_NOT_FOUND, failure<CastAppConnection> { client.joinApp(DEFAULT_MEDIA_RECEIVER, null, callback = it) })
        receiver.startApp(DEFAULT_MEDIA_RECEIVER)
        assertEquals(CastStatusCodes.APPLICATION_NOT_FOUND, failure<CastAppConnection> { client.joinApp(DEFAULT_MEDIA_RECEIVER, "other session", callback = it) })
        assertEquals("Never launches", 0, launches().size)
        assertNull(client.currentApp)
    }

    @Test
    fun `launches app that stands in for another`() {
        receiver.standIns["UNIVERSAL"] = "TV_APP"
        val client = connected()
        assertEquals("TV_APP", client.launch("UNIVERSAL").app.appId)
        assertFalse("Already running", client.launch("UNIVERSAL").wasLaunched)
    }

    @Test
    fun `stops app`() {
        val client = connected()
        val connection = client.launch()
        value<Unit> { client.stopApp(connection.app.sessionId, it) }
        assertNull(receiver.app)
        assertNull(client.currentApp)
        eventually { receiver.awaitConnection().virtualConnections.map { it.second } == listOf("receiver-0") }
        Thread.sleep(50)
        assertEquals("Not reported as having ended on its own", listOf("connected"), recorder.events)
        assertEquals(CastStatusCodes.INVALID_REQUEST, failure<Unit> { client.stopApp(connection.app.sessionId, it) })
        assertEquals(CastStatusCodes.INVALID_REQUEST, failure<Unit> { client.stopApp(null, it) })
    }

    @Test
    fun `leaves app`() {
        val client = connected()
        client.launch()
        value<Unit> { client.leaveApp(callback = it) }
        eventually { receiver.awaitConnection().virtualConnections.map { it.second } == listOf("receiver-0") }
        assertNull(client.currentApp)
        assertEquals(DEFAULT_MEDIA_RECEIVER, receiver.app?.getString("appId"))
        assertEquals(CastStatusCodes.INVALID_REQUEST, failure<Unit> { client.leaveApp(callback = it) })
    }

    @Test
    fun `app that ends on its own`() {
        val client = connected()
        client.launch()
        receiver.startApp("OTHER")
        receiver.broadcastStatus()
        recorder.await("app disconnected ${CastDeviceClient.APP_ENDED}")
        assertNull(client.currentApp)
        assertEquals(CastStatusCodes.INVALID_REQUEST, failure<Unit> { client.sendAppMessage(null, "urn:x-cast:test", "hello", it) })
    }

    @Test
    fun `app that closes the connection but keeps running`() {
        val client = connected()
        val app = client.launch().app
        val connection = receiver.awaitConnection()
        connection.send(app.transportId, client.sourceId, CastNamespaces.CONNECTION, JSONObject().put("type", "CLOSE"))
        receiver.awaitReceived(CastNamespaces.RECEIVER, "GET_STATUS", 3)
        Thread.sleep(50)
        assertEquals(listOf("connected", "app connection closed"), recorder.events)
        value<Unit> { client.sendAppMessage(null, "urn:x-cast:test", "{\"type\":\"HELLO\"}", it) }
        receiver.awaitReceived("urn:x-cast:test", "HELLO")
        assertEquals(3, receiver.received(CastNamespaces.CONNECTION, "CONNECT").size)
    }

    // Messages

    @Test
    fun `exchanges messages with app`() {
        val client = connected()
        val app = client.launch().app
        value<Unit> { client.sendAppMessage(app.transportId, "urn:x-cast:test", "{\"type\":\"HELLO\"}", it) }
        val text = receiver.awaitReceived("urn:x-cast:test", "HELLO")
        assertEquals(client.sourceId, text.message.sourceId)
        assertEquals(app.transportId, text.message.destinationId)
        value<Unit> { client.sendBinaryAppMessage(null, "urn:x-cast:test", byteArrayOf(0, -1), it) }
        eventually { receiver.received.any { it.message.payloadBinary?.toList() == listOf<Byte>(0, -1) && it.message.destinationId == app.transportId } }

        receiver.awaitConnection().send(CastMessage(app.transportId, client.sourceId, "urn:x-cast:test", "ä"))
        receiver.awaitConnection().send(CastMessage(app.transportId, "*", "urn:x-cast:test", byteArrayOf(1)))
        receiver.awaitConnection().send(CastMessage("other app", "*", "urn:x-cast:test", "ignored"))
        recorder.await("urn:x-cast:test: ä")
        recorder.await("urn:x-cast:test: [1]")
        assertEquals(3, recorder.events.size)
    }

    @Test
    fun `ids of apps do not get mixed up with those of requests`() {
        val client = connected()
        val app = client.launch().app
        receiver.volumeDelayMs = 300
        client.setVolume(0.9)
        val request = receiver.awaitReceived(CastNamespaces.RECEIVER, "SET_VOLUME")
        // Claims to be the response
        receiver.awaitConnection().send(
            app.transportId, client.sourceId, CastNamespaces.MEDIA, JSONObject().put("type", "INVALID_REQUEST").put("requestId", request.json!!.getInt("requestId"))
        )
        eventually { recorder.events.any { it.startsWith(CastNamespaces.MEDIA) } }
        eventually { recorder.statuses.lastOrNull()?.volumeLevel == 0.9 }
    }

    // Volume

    private fun volumes() = receiver.received(CastNamespaces.RECEIVER, "SET_VOLUME").map { it.json!!.getJSONObject("volume") }

    @Test
    fun `changes volume and mute`() {
        val client = connected()
        eventually { recorder.statuses.isNotEmpty() }
        client.setVolume(0.35)
        eventually { receiver.level == 0.35 }
        val request = receiver.received(CastNamespaces.RECEIVER, "SET_VOLUME").single().json!!
        assertEquals(0.5, request.getJSONObject("expectedVolume").getDouble("level"), 0.0)
        assertEquals(false, request.getJSONObject("expectedVolume").getBoolean("muted"))
        eventually { recorder.statuses.last().volumeLevel == 0.35 }
        client.setMute(true)
        eventually { recorder.statuses.last().isMuted == true }
        assertEquals(listOf("{\"level\":0.35}", "{\"muted\":true}"), volumes().map { it.toString() })
        client.setVolume(7.0)
        eventually { receiver.level == 1.0 }
        client.setVolume(-1.0)
        eventually { receiver.level == 0.0 }
        client.setVolume(Double.NaN)
        value<CastReceiverStatus> { client.getStatus(it) }
        assertEquals(0.0, receiver.level, 0.0)
    }

    @Test
    fun `rapid changes of volume are combined`() {
        receiver.volumeDelayMs = 300
        val client = connected()
        eventually { recorder.statuses.isNotEmpty() }
        val before = recorder.statuses.size
        for (step in 1..12) client.setVolume(0.5 + step * 0.025)
        eventually { receiver.level == 0.8 }
        Thread.sleep(200)
        assertEquals(listOf(0.525, 0.8), volumes().map { it.getDouble("level") })
        // Does not jump back and forth meanwhile
        assertEquals(listOf(0.8), recorder.statuses.drop(before).map { it.volumeLevel }.distinct())
    }

    @Test
    fun `held volume key arrives at the end`() {
        receiver.volumeDelayMs = 50
        val client = connected()
        eventually { recorder.statuses.isNotEmpty() }
        for (step in 1..12) {
            client.setVolume(0.5 - step * 0.025)
            Thread.sleep(15)
        }
        client.setMute(true)
        eventually { receiver.level < 0.201 && receiver.muted }
        val volumes = volumes()
        assertTrue(volumes.toString(), volumes.size in 2..9)
        val levels = volumes.filter { it.has("level") }.map { it.getDouble("level") }
        assertEquals(levels.sortedDescending(), levels)
    }

    @Test
    fun `volume builds on the previous change`() {
        val client = connected()
        eventually { recorder.statuses.isNotEmpty() }
        receiver.volumeDelayMs = 50
        client.setVolume(0.35)
        client.setMute(true)
        eventually { receiver.level == 0.35 && receiver.muted }
        client.setVolume(0.4)
        client.setMute(false)
        eventually { receiver.level == 0.4 && !receiver.muted }
        assertEquals(
            listOf("0.5 false", "0.35 false", "0.35 true", "0.4 true"),
            receiver.received(CastNamespaces.RECEIVER, "SET_VOLUME").map { it.json!!.getJSONObject("expectedVolume") }.map { "${it.get("level")} ${it.get("muted")}" }
        )
    }

    @Test
    fun `receiver that does not respond to volume`() {
        pool = CastConnectionPool(CastTransportConfig(volumeTimeoutMs = 100))
        val client = connected()
        eventually { recorder.statuses.isNotEmpty() }
        receiver.answerRequests = false
        client.setVolume(0.1)
        client.setVolume(0.2)
        client.setVolume(0.3)
        eventually { volumes().size == 2 }
        receiver.answerRequests = true
        eventually { volumes().last().getDouble("level") == 0.3 }
        client.setVolume(0.4)
        eventually { receiver.level == 0.4 }
    }

    @Test
    fun `pending volume is forgotten when connection is lost`() {
        receiver.volumeDelayMs = 60_000
        val client = connected()
        eventually { recorder.statuses.isNotEmpty() }
        client.setVolume(0.1)
        client.setVolume(0.2)
        receiver.awaitReceived(CastNamespaces.RECEIVER, "SET_VOLUME")
        receiver.dropConnections()
        recorder.await("reconnected")
        receiver.volumeDelayMs = 0
        client.setVolume(0.9)
        eventually { receiver.level == 0.9 }
        assertEquals(listOf(0.1, 0.9), volumes().map { it.getDouble("level") })
    }

    @Test
    fun `changes equalizer`() {
        val client = connected()
        value<Unit> { client.setEqualizer(CastReceiverStatus.EqualizerBand(150f, -1f, 3f), null, it) }
        val equalizer = receiver.received(CastNamespaces.RECEIVER, "SET_USER_EQ").single().json!!.getJSONObject("userEq")
        assertEquals(3.0, equalizer.getJSONObject("low_shelf").getDouble("gain_db"), 0.0)
        assertEquals(150.0, equalizer.getJSONObject("low_shelf").getDouble("frequency"), 0.0)
        assertFalse(equalizer.getJSONObject("low_shelf").has("quality"))
        assertFalse(equalizer.has("high_shelf"))
    }

    // Groups

    @Test
    fun `controls speaker group`() = FakeCastReceiver().use { group ->
        group.isGroup = true
        assertNotEquals(8009, group.port)
        val client = client(port = group.port, deviceId = "group")
        recorder.await("connected")
        val session = client.launch().app.sessionId

        val status = value<CastMultizoneStatus> { client.getMultizoneStatus(it) }
        val device = status.devices.single()
        assertEquals("speaker-1", device.deviceId)
        assertEquals("Kitchen", device.name)
        assertEquals(4, device.capabilities)
        assertEquals(0.25, device.volumeLevel!!, 0.0)
        assertEquals(true, device.isMuted)
        assertFalse(status.isMultichannel)

        value<JSONObject> {
            client.setPlaybackDevices(
                listOf(CastDeviceClient.PlaybackDevice("speaker-1"), CastDeviceClient.PlaybackDevice("speaker-2", "192.168.1.2", 8009)), "Kitchen", it
            )
        }
        val request = group.received(CastNamespaces.MULTIZONE, "SET_PLAYBACK_DEVICES").single().json!!
        assertEquals(session, request.getString("sessionId"))
        assertEquals("Kitchen", request.getString("sessionName"))
        val devices = request.getJSONArray("deviceList")
        assertEquals("{\"deviceId\":\"speaker-1\"}", devices.getJSONObject(0).toString())
        assertEquals("192.168.1.2", devices.getJSONObject(1).getString("ipAddress"))
        assertEquals(8009, devices.getJSONObject(1).getInt("port"))
    }

    @Test
    fun `device that is not a speaker group`() {
        val client = connected()
        assertEquals(2355, failure<CastMultizoneStatus> { client.getMultizoneStatus(it) })
        assertEquals(2355, failure<JSONObject> { client.setPlaybackDevices(emptyList(), callback = it) })
    }
}
