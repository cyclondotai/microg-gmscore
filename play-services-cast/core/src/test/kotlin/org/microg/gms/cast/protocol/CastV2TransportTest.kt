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
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CastV2TransportTest {
    private class Recorder : CastV2Transport.Listener {
        val events = CopyOnWriteArrayList<String>()
        val messages = CopyOnWriteArrayList<CastMessage>()
        override fun onConnected() = add("connected")
        override fun onConnectionFailed(statusCode: Int) = add("failed $statusCode")
        override fun onSuspended(reason: Int) = add("suspended $reason")
        override fun onReconnected() = add("reconnected")
        override fun onDisconnected(reason: Int) = add("disconnected $reason")
        override fun onVirtualConnectionClosed(sourceId: String, destinationId: String) = add("closed $sourceId $destinationId")

        override fun onMessage(message: CastMessage) {
            messages.add(message)
        }

        private fun add(event: String) {
            events.add(event)
        }

        fun await(event: String, count: Int = 1) = eventually("$event in $events") { events.count { it == event } >= count }
    }

    private val receiver = FakeCastReceiver()
    private val recorder = Recorder()
    private val transports = ArrayList<CastV2Transport>()

    @After
    fun tearDown() {
        transports.forEach { it.close() }
        receiver.close()
    }

    private fun transport(config: CastTransportConfig = fastConfig(), port: Int = receiver.port): CastV2Transport =
        CastV2Transport(LOCALHOST, port, config, recorder).also {
            transports.add(it)
            it.connect()
        }

    private fun connected(config: CastTransportConfig = fastConfig()): CastV2Transport = transport(config).also { recorder.await("connected") }

    private fun CastV2Transport.open(sourceId: String = "s-1", destinationId: String = "receiver-0") =
        connectVirtual(sourceId, destinationId) { "{\"type\":\"CONNECT\"}" }

    private fun getStatus() = JSONObject().put("type", "GET_STATUS")

    @Test
    fun `defaults are those of Google Play Services`() {
        val config = CastTransportConfig()
        assertEquals(5_000L, config.heartbeatIntervalMs)
        assertEquals(15_000L, config.heartbeatTimeoutMs)
        assertEquals(listOf<Long>(500, 2_000, 5_000, 10_000, 15_000), config.reconnectDelaysMs)
        assertEquals(30_000L, config.launchTimeoutMs)
        assertEquals(CastDeviceAuthMode.LOG_ONLY, config.deviceAuthMode)
    }

    @Test
    fun `asks receiver to authenticate and accepts it anyway`() {
        val challenges = CopyOnWriteArrayList<DeviceAuthMessage.Challenge>()
        receiver.deviceAuth = { challenges.add(it); DeviceAuthMessage.Error(0).encode() }
        val transport = connected()
        val challenge = eventually { challenges.firstOrNull() }
        assertEquals(16, challenge.senderNonce.size)
        assertEquals(DeviceAuthMessage.HASH_SHA256, challenge.hashAlgorithm)
        Thread.sleep(200)
        assertEquals(CastV2Transport.State.CONNECTED, transport.state)
        assertEquals(listOf("connected"), recorder.events)
    }

    @Test
    fun `receiver that does not know device authentication is fine`() {
        receiver.deviceAuth = { null }
        connected()
        Unit
    }

    @Test
    fun `uncertified receiver is refused if certification is required`() {
        transport(fastConfig(CastDeviceAuthMode.REQUIRED))
        recorder.await("failed ${CastStatusCodes.AUTHENTICATION_FAILED}")
        assertEquals(1, recorder.events.size)
        eventually { receiver.openConnections.isEmpty() }
    }

    @Test
    fun `device authentication can be turned off`() {
        connected(fastConfig(CastDeviceAuthMode.OFF)).open()
        receiver.awaitReceived(CastNamespaces.CONNECTION, "CONNECT")
        assertTrue(receiver.received.none { it.message.namespace == CastNamespaces.DEVICE_AUTH })
    }

    @Test
    fun `unreachable receiver fails without retry`() {
        val transport = transport(port = unusedPort())
        recorder.await("failed ${CastSocketStatus.IO_ERROR}")
        Thread.sleep(200)
        assertEquals(1, recorder.events.size)
        assertEquals(CastV2Transport.State.CLOSED, transport.state)
    }

    @Test
    fun `receiver that accepts but does not respond times out`() = ServerSocket(0, 5, InetAddress.getByName(LOCALHOST)).use { silent ->
        transport(CastTransportConfig(tls = CastClientTls(handshakeTimeoutMs = 300)), silent.localPort)
        recorder.await("failed ${CastSocketStatus.CONNECT_TIMEOUT}")
        Unit
    }

    @Test
    fun `nothing blocks while connecting`() = ServerSocket(0, 5, InetAddress.getByName(LOCALHOST)).use { silent ->
        val started = System.nanoTime()
        val transport = transport(CastTransportConfig(tls = CastClientTls(handshakeTimeoutMs = 60_000)), silent.localPort)
        transport.open()
        val results = CopyOnWriteArrayList<Int>()
        transport.send(CastMessage("a", "b", "c", "d")) { results.add(it) }
        transport.request("a", "b", "c", JSONObject()) { results.add((it as CastResult.Failure).statusCode) }
        assertEquals(listOf(CastSocketStatus.SEND_FAILED, CastSocketStatus.SEND_FAILED), results)
        transport.close()
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 2_000)
        Thread.sleep(200)
        assertEquals(emptyList<String>(), recorder.events)
    }

    @Test
    fun `message larger than 64 KiB ends the connection`() {
        val transport = connected()
        val first = receiver.awaitConnection()
        // Of 2 GiB, which must not be allocated
        first.sendRaw(byteArrayOf(0x7f, -1, -1, -1) + ByteArray(1000))
        recorder.await("suspended ${CastSocketStatus.IO_ERROR}")
        recorder.await("reconnected")
        eventually { !first.isOpen }
        assertEquals(CastV2Transport.State.CONNECTED, transport.state)

        receiver.awaitConnection().sendRaw(CastFraming.frame(ByteArray(CastFraming.MAX_MESSAGE_LENGTH + 1)))
        recorder.await("suspended ${CastSocketStatus.IO_ERROR}", 2)
    }

    @Test
    fun `message of almost 64 KiB is received`() {
        connected()
        val text = "x".repeat(CastFraming.MAX_MESSAGE_LENGTH - 100)
        receiver.awaitConnection().send(CastMessage("app", "s-1", "urn:x-cast:test", text))
        assertEquals(text, eventually { recorder.messages.firstOrNull() }.payloadUtf8)
    }

    @Test
    fun `invalid message is ignored`() {
        connected()
        val connection = receiver.awaitConnection()
        connection.sendRaw(CastFraming.frame(byteArrayOf(1, 2, 3)))
        connection.send(CastMessage("app", "s-1", "urn:x-cast:test", "valid"))
        assertEquals("valid", eventually { recorder.messages.firstOrNull() }.payloadUtf8)
        assertEquals(listOf("connected"), recorder.events)
    }

    @Test
    fun `invalid JSON is ignored`() {
        val transport = connected()
        transport.open()
        val connection = receiver.awaitConnection()
        receiver.answerRequests = false
        var result: CastResult<JSONObject>? = null
        transport.request("s-1", "receiver-0", CastNamespaces.RECEIVER, getStatus()) { result = it }
        receiver.awaitReceived(CastNamespaces.RECEIVER, "GET_STATUS")
        // The parser is recursive
        val nested = "[".repeat(60_000)
        val invalid = listOf("", "null", "[]", "5", "{", "\"text\"", "{\"requestId\":", "{\"requestId\":{}}", "{\"requestId\":\"1e999\"}", nested, "{\"a\":$nested", "{\"requestId\":1,\"status\":$nested")
        for (namespace in listOf(CastNamespaces.RECEIVER, CastNamespaces.HEARTBEAT, CastNamespaces.CONNECTION, CastNamespaces.MULTIZONE)) {
            for (text in invalid) connection.send(CastMessage("receiver-0", "s-1", namespace, text))
        }
        eventually { recorder.messages.size == 2 * invalid.size }
        assertEquals(null, result)
        connection.send("receiver-0", "s-1", CastNamespaces.RECEIVER, JSONObject().put("type", "RECEIVER_STATUS").put("requestId", 1))
        eventually { result as? CastResult.Success }
        assertEquals(listOf("connected"), recorder.events)
    }

    @Test
    fun `invalid device authentication does not end the connection`() {
        val noise = java.util.Random(1)
        fun garbage(size: Int) = ByteArray(size).also { noise.nextBytes(it) }
        val valid = receiver.identity.certificate.encoded
        val responses = listOf(
            ByteArray(0), garbage(1), garbage(1000), DeviceAuthMessage.Response().encode(),
            DeviceAuthMessage.Response(signature = garbage(256), clientAuthCertificate = garbage(500)).encode(),
            DeviceAuthMessage.Response(signature = garbage(256), clientAuthCertificate = "-----BEGIN CERTIFICATE-----".toByteArray()).encode(),
            DeviceAuthMessage.Response(signature = garbage(256), clientAuthCertificate = valid.copyOf(valid.size - 5)).encode(),
            DeviceAuthMessage.Response(signature = ByteArray(0), clientAuthCertificate = valid, intermediateCertificates = listOf(ByteArray(0))).encode(),
            DeviceAuthMessage.Response(signature = garbage(3), clientAuthCertificate = valid, signatureAlgorithm = 99, hashAlgorithm = -1).encode()
        )
        connected()
        val connection = receiver.awaitConnection()
        for (response in responses) connection.send(CastMessage("receiver-0", "sender-0", CastNamespaces.DEVICE_AUTH, response))
        connection.send(CastMessage("receiver-0", "sender-0", CastNamespaces.DEVICE_AUTH, "text"))
        connection.send(CastMessage("app", "sender-0", "urn:x-cast:test", "still there"))
        eventually { recorder.messages.any { it.payloadUtf8 == "still there" } }
        assertEquals(listOf("connected"), recorder.events)
    }

    @Test
    fun `binary messages are received and sent`() {
        val transport = connected()
        receiver.awaitConnection().send(CastMessage("app", "s-1", "urn:x-cast:test", byteArrayOf(0, -1)))
        assertEquals(listOf<Byte>(0, -1), eventually { recorder.messages.firstOrNull() }.payloadBinary?.toList())
        transport.send(CastMessage("s-1", "app", "urn:x-cast:test", byteArrayOf(-128, 127)))
        assertEquals(listOf<Byte>(-128, 127), eventually { receiver.received.firstOrNull { it.message.namespace == "urn:x-cast:test" } }.message.payloadBinary?.toList())
    }

    // Heartbeat

    @Test
    fun `pings receiver and answers its pings`() {
        connected()
        val ping = receiver.awaitReceived(CastNamespaces.HEARTBEAT, "PING", 3)
        assertEquals("sender-0", ping.message.sourceId)
        assertEquals("receiver-0", ping.message.destinationId)

        receiver.awaitConnection().send("receiver-0", "s-1", CastNamespaces.HEARTBEAT, JSONObject().put("type", "PING"))
        val pong = receiver.awaitReceived(CastNamespaces.HEARTBEAT, "PONG")
        assertEquals("s-1", pong.message.sourceId)
        assertEquals("receiver-0", pong.message.destinationId)

        receiver.awaitConnection().send("Tr@n\$p0rt-0", "*", CastNamespaces.HEARTBEAT, JSONObject().put("type", "PING"))
        assertEquals("sender-0", receiver.awaitReceived(CastNamespaces.HEARTBEAT, "PONG", 2).message.sourceId)
    }

    @Test
    fun `dead receiver is found and reconnected to`() {
        receiver.answerPings = false
        receiver.deviceAuth = { null }
        val transport = connected(fastConfig(heartbeatIntervalMs = 100, heartbeatTimeoutMs = 1_000))
        val started = System.nanoTime()
        val dead = receiver.awaitConnection()
        recorder.await("suspended ${CastSocketStatus.HEARTBEAT_TIMEOUT}")
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        assertTrue("$elapsed ms", elapsed >= 900)
        receiver.answerPings = true
        recorder.await("reconnected")
        eventually { !dead.isOpen }
        Thread.sleep(1_500)
        assertEquals(CastV2Transport.State.CONNECTED, transport.state)
    }

    @Test
    fun `any message is a sign of life`() {
        receiver.answerPings = false
        connected(fastConfig(heartbeatIntervalMs = 200, heartbeatTimeoutMs = 1_000))
        val connection = receiver.awaitConnection()
        repeat(25) {
            connection.send(CastMessage("app", "*", "urn:x-cast:test", "hello"))
            Thread.sleep(100)
        }
        assertEquals(listOf("connected"), recorder.events)
    }

    // Reconnecting

    @Test
    fun `virtual connections are reestablished`() {
        val transport = connected()
        transport.open()
        transport.open("s-1", "app-1")
        transport.open("s-2")
        transport.open("s-2", "app-1")
        transport.closeVirtual("s-2", "app-1")
        receiver.awaitReceived(CastNamespaces.CONNECTION, "CLOSE")
        val first = receiver.awaitConnection()
        assertEquals(listOf("s-1" to "receiver-0", "s-1" to "app-1", "s-2" to "receiver-0"), first.virtualConnections)

        receiver.dropConnections()
        recorder.await("suspended ${CastSocketStatus.CHANNEL_CLOSED}")
        recorder.await("reconnected")
        val second = eventually { receiver.openConnections.firstOrNull { it.virtualConnections.size >= 3 } }
        assertNotSame(first, second)
        assertEquals(first.virtualConnections, second.virtualConnections)
    }

    @Test
    fun `virtual connection of suspended transport is established later`() {
        val transport = connected(fastConfig(reconnectDelaysMs = listOf(50, 100, 200, 1_000)))
        receiver.stop()
        recorder.await("suspended ${CastSocketStatus.CHANNEL_CLOSED}")
        transport.open("s-1")
        transport.open("s-2")
        transport.closeVirtual("s-2", "receiver-0")
        receiver.restart()
        recorder.await("reconnected")
        eventually { receiver.openConnections.firstOrNull()?.virtualConnections?.toList() == listOf("s-1" to "receiver-0") }
    }

    @Test
    fun `gives up after all attempts`() {
        val delays = listOf<Long>(20, 40, 80, 160, 320)
        val transport = connected(fastConfig(reconnectDelaysMs = delays))
        val started = System.nanoTime()
        receiver.refuse = true
        receiver.dropConnections()
        eventually { recorder.events.any { it.startsWith("disconnected ") } }
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        assertTrue("$elapsed ms", elapsed >= delays.sum() - 50)
        assertEquals(delays.size, receiver.refused.get())
        assertEquals(recorder.events.toString(), 3, recorder.events.size)
        assertEquals("suspended ${CastSocketStatus.CHANNEL_CLOSED}", recorder.events[1])
        assertEquals(CastV2Transport.State.CLOSED, transport.state)
    }

    @Test
    fun `closing ends attempts to reconnect`() {
        val transport = connected(fastConfig(reconnectDelaysMs = listOf(300, 300)))
        receiver.dropConnections()
        eventually { recorder.events.any { it.startsWith("suspended ") } }
        transport.close()
        Thread.sleep(700)
        assertEquals(2, recorder.events.size)
        assertEquals(0, receiver.openConnections.size)
    }

    @Test
    fun `closing closes virtual connections`() {
        val transport = connected()
        transport.open("s-1")
        transport.open("s-1", "app-1")
        val connection = eventually { receiver.openConnections.firstOrNull { it.virtualConnections.size == 2 } }
        transport.close()
        eventually { !connection.isOpen }
        // Only the one with the app. Receivers may end the whole connection if it is the one with the receiver.
        assertEquals(listOf("s-1" to "receiver-0"), connection.virtualConnections)
        assertEquals("app-1", receiver.received(CastNamespaces.CONNECTION, "CLOSE").single().message.destinationId)
        assertEquals(listOf("connected"), recorder.events)
    }

    @Test
    fun `virtual connection that was closed by receiver can be opened again`() {
        val transport = connected()
        transport.open("s-1", "app-1")
        transport.open("s-2", "app-1")
        receiver.awaitReceived(CastNamespaces.CONNECTION, "CONNECT", 2)
        receiver.awaitConnection().send("app-1", "s-1", CastNamespaces.CONNECTION, JSONObject().put("type", "CLOSE"))
        recorder.await("closed s-1 app-1")
        transport.open("s-1", "app-1")
        transport.open("s-2", "app-1")
        receiver.awaitReceived(CastNamespaces.CONNECTION, "CONNECT", 3)

        receiver.awaitConnection().send("app-1", "*", CastNamespaces.CONNECTION, JSONObject().put("type", "CLOSE"))
        recorder.await("closed s-1 app-1", 2)
        recorder.await("closed s-2 app-1")
    }

    // Requests

    private fun CastV2Transport.ask(
        namespace: String = CastNamespaces.RECEIVER, request: JSONObject = getStatus(), timeoutMs: Long = 5_000, destinationId: String = "receiver-0",
        accept: (JSONObject) -> Boolean = { true }
    ): () -> CastResult<JSONObject> {
        val results = CopyOnWriteArrayList<CastResult<JSONObject>>()
        request("s-1", destinationId, namespace, request, timeoutMs = timeoutMs, accept = accept) { results.add(it) }
        return {
            eventually("response") { results.firstOrNull() }
            Thread.sleep(50)
            results.single()
        }
    }

    private fun CastResult<JSONObject>.json() = (this as CastResult.Success).value
    private fun CastResult<*>.status() = (this as CastResult.Failure).statusCode

    @Test
    fun `responses belong to requests`() {
        val transport = connected()
        transport.open()
        val requests = (1..20).map { transport.ask() }
        val ids = requests.map { it().json().getInt("requestId") }
        assertEquals(20, ids.distinct().size)
        // They are reported as messages, too
        assertEquals(20, recorder.messages.size)
    }

    @Test
    fun `messages of apps are not responses to other requests`() {
        receiver.answerRequests = false
        val transport = connected()
        transport.open()
        val response = transport.ask()
        val request = receiver.awaitReceived(CastNamespaces.RECEIVER, "GET_STATUS")
        val id = request.json!!.getInt("requestId")
        val connection = receiver.awaitConnection()
        fun send(source: String, namespace: String, name: String) =
            connection.send(source, "s-1", namespace, JSONObject().put("type", "RECEIVER_STATUS").put("requestId", id).put("name", name))
        send("app-1", CastNamespaces.MEDIA, "app")
        send("receiver-0", "urn:x-cast:test", "other namespace")
        send("app-1", CastNamespaces.RECEIVER, "other source")
        send("receiver-0", CastNamespaces.RECEIVER, "response")
        assertEquals("response", response().json().getString("name"))
        assertEquals(4, recorder.messages.size)
    }

    @Test
    fun `request waits for final response`() {
        receiver.sendLaunchStatus = true
        val transport = connected()
        transport.open()
        val seen = CopyOnWriteArrayList<String>()
        val response = transport.ask(request = JSONObject().put("type", "LAUNCH").put("appId", "A")) {
            seen.add(it.getString("type"))
            it.getString("type") == "RECEIVER_STATUS"
        }
        assertEquals("RECEIVER_STATUS", response().json().getString("type"))
        assertEquals(listOf("LAUNCH_STATUS", "RECEIVER_STATUS"), seen)
    }

    @Test
    fun `request times out`() {
        receiver.answerRequests = false
        val transport = connected()
        transport.open()
        assertEquals(CastStatusCodes.TIMEOUT, transport.ask(timeoutMs = 100)().status())
    }

    @Test
    fun `request fails when connection is lost`() {
        receiver.answerRequests = false
        val transport = connected()
        transport.open()
        val response = transport.ask()
        receiver.awaitReceived(CastNamespaces.RECEIVER, "GET_STATUS")
        receiver.dropConnections()
        assertEquals(CastSocketStatus.CHANNEL_CLOSED, response().status())
        recorder.await("reconnected")
        val second = transport.ask()
        receiver.awaitReceived(CastNamespaces.RECEIVER, "GET_STATUS", 2)
        transport.close()
        assertEquals(CastStatusCodes.CANCELED, second().status())
    }

    // Sending

    private fun CastV2Transport.sendAndWait(message: CastMessage): Int {
        val results = CopyOnWriteArrayList<Int>()
        send(message) { results.add(it) }
        return eventually { results.firstOrNull() }
    }

    @Test
    fun `message that is too large is not sent`() {
        val transport = connected()
        val overhead = CastMessage("s-1", "app", "ns", "").encode().size + 2
        val limit = CastFraming.MAX_MESSAGE_LENGTH - overhead
        assertEquals(CastStatusCodes.SUCCESS, transport.sendAndWait(CastMessage("s-1", "app", "ns", ByteArray(limit))))
        assertEquals(CastStatusCodes.MESSAGE_TOO_LARGE, transport.sendAndWait(CastMessage("s-1", "app", "ns", ByteArray(limit + 1))))
        assertEquals(CastV2Transport.State.CONNECTED, transport.state)
    }

    @Test
    fun `receiver that does not read makes sending fail but not block`() {
        // Does the handshake, but then does not read
        val blocked = java.util.concurrent.CountDownLatch(1)
        receiver.deviceAuth = { blocked.await(20, TimeUnit.SECONDS); null }
        val transport = connected(fastConfig(heartbeatIntervalMs = 200, heartbeatTimeoutMs = 2_000, reconnectDelaysMs = emptyList()))
        val results = CopyOnWriteArrayList<Int>()
        val started = System.nanoTime()
        repeat(1000) { transport.send(CastMessage("s-1", "app", "ns", ByteArray(60_000))) { results.add(it) } }
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 2_000)
        assertTrue(results.contains(CastStatusCodes.MESSAGE_SEND_BUFFER_TOO_FULL))
        // The writer is stuck until the receiver is found to be dead
        recorder.await("disconnected ${CastSocketStatus.HEARTBEAT_TIMEOUT}")
        eventually { results.size == 1000 }
        blocked.countDown()
    }

    @Test
    fun `messages of many threads do not get mixed up`() {
        val transport = connected(fastConfig(maxQueuedBytes = Int.MAX_VALUE))
        val threads = 8
        val perThread = 100
        (0 until threads).map { thread ->
            Thread {
                repeat(perThread) { index ->
                    val fill = ('a' + thread).toString().repeat((index * 37) % 9000)
                    transport.send(CastMessage("s-$thread", "app", "urn:x-cast:test", JSONObject().put("type", "T").put("index", index).put("fill", fill).toString()))
                }
            }.apply { start() }
        }.forEach { it.join() }
        eventually(timeoutMs = 20_000) { receiver.received("urn:x-cast:test", "T").size == threads * perThread }
        for (thread in 0 until threads) {
            val messages = receiver.received("urn:x-cast:test", "T").filter { it.message.sourceId == "s-$thread" }
            assertEquals((0 until perThread).toList(), messages.map { it.json!!.getInt("index") })
            assertTrue(messages.all { m -> m.json!!.getString("fill").all { it == 'a' + thread } })
        }
        assertEquals(listOf("connected"), recorder.events)
    }

    @Test
    fun `supports ports other than 8009`() {
        assertFalse(receiver.port == 8009)
        connected()
        FakeCastReceiver().use { group ->
            assertFalse(group.port == receiver.port)
            transport(port = group.port)
            eventually { group.openConnections.size == 1 }
        }
    }
}
