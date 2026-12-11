/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.cast.mirroring.FakeChannel.Companion.ANSWER
import org.microg.gms.cast.mirroring.FakeChannel.Companion.status
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class MirroringReceiverTest {
    private val offer = MirroringOffer.create(video = true)

    private suspend fun assertFails(message: String? = null, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: IOException) {
            if (message != null) assertTrue(e.message, e.message!!.contains(message))
            return
        }
        fail("It did not fail")
    }

    private suspend fun launched(channel: FakeChannel) = MirroringReceiver(channel).also { it.launch(MIRRORING_APP_ID) }

    @Test
    fun launchesAndNegotiates() = runTest {
        val channel = FakeChannel.willing()
        val receiver = launched(channel)
        assertEquals(2344, receiver.negotiate(offer).udpPort)
        receiver.stop()
        assertEquals(listOf("CONNECT", "LAUNCH", "CONNECT", "OFFER", "STOP"), channel.sentTypes)
        assertEquals(listOf("receiver-0", "receiver-0", "transport", "transport", "receiver-0"), channel.sent.map { it.destination })
        assertEquals(
            listOf("tp.connection", "receiver", "tp.connection", "webrtc", "receiver").map { "urn:x-cast:com.google.cast.$it" },
            channel.sent.map { it.namespace }
        )
        val launch = JSONObject(channel.sent[1].payload)
        assertEquals("674A0243", launch.getString("appId"))
        assertEquals("[\"WEB\",\"ANDROID_TV\"]", launch.getJSONArray("supportedAppTypes").toString())
        assertEquals("session", JSONObject(channel.sent.last().payload).getString("sessionId"))
    }

    @Test
    fun ignoresStatusOfAppThatRanBefore() = runTest {
        val channel = FakeChannel { _, json ->
            if (json.getString("type") == "LAUNCH") {
                receive("receiver", status(sessionId = "old"))
                receive("receiver", """{"type":"RECEIVER_STATUS","requestId":1,"status":{"applications":[{"appId":"CC1AD845","sessionId":"s","transportId":"t"}]}}""")
                receive("receiver", """{"type":"RECEIVER_STATUS","requestId":1,"status":{"volume":{"level":1}}}""")
                receive("receiver", "not JSON")
                receive("receiver", status(sessionId = "new", requestId = 1))
            }
        }
        launched(channel).stop()
        assertEquals("new", JSONObject(channel.sent.last().payload).getString("sessionId"))
    }

    @Test
    fun waitsForOwnerOfReceiver() = runTest {
        val channel = FakeChannel { _, json ->
            if (json.getString("type") == "LAUNCH") receive("receiver", """{"type":"LAUNCH_STATUS","launchRequestId":1,"requestId":1,"status":"USER_PENDING_AUTHORIZATION"}""")
        }
        val launch = async { launched(channel) }
        advanceTimeBy(15_000)
        assertFalse(launch.isCompleted)
        channel.receive("receiver", """{"type":"LAUNCH_STATUS","launchRequestId":1,"requestId":1,"status":"USER_ALLOWED"}""")
        channel.receive("receiver", status(requestId = 0))
        launch.await()
    }

    @Test
    fun failsIfAppDoesNotLaunch() = runTest {
        val channel = FakeChannel { _, json ->
            if (json.getString("type") == "LAUNCH") receive("receiver", """{"type":"LAUNCH_ERROR","requestId":1,"reason":"NOT_ALLOWED"}""")
        }
        val receiver = MirroringReceiver(channel)
        assertFails("NOT_ALLOWED") { receiver.launch(MIRRORING_APP_ID) }
        receiver.stop()
        assertEquals("There is nothing to stop", listOf("CONNECT", "LAUNCH"), channel.sentTypes)
    }

    @Test
    fun takesTheAnswerToItsOffer() = runTest {
        val channel = FakeChannel { message, json ->
            when (json.getString("type")) {
                "LAUNCH" -> receive("receiver", status(requestId = 1))
                "OFFER" -> {
                    receive("webrtc", ANSWER.replace("2344", "1"), "someone else")
                    receive("webrtc", ANSWER.replace("2344", "2").replace("\"seqNum\":1", "\"seqNum\":0"), message.destination)
                    receive("webrtc", """{"type":"STATUS_RESPONSE","seqNum":1}""", message.destination)
                    receive("webrtc", ANSWER, message.destination)
                }
            }
        }
        assertEquals(2344, launched(channel).negotiate(offer).udpPort)
    }

    @Test
    fun answersHeartbeats() = runTest {
        val channel = FakeChannel.willing()
        val receiver = launched(channel)
        channel.receive("tp.heartbeat", """{"type":"PING"}""")
        receiver.negotiate(offer)
        assertTrue("PONG" in channel.sentTypes)
    }

    @Test
    fun sendsHeartbeats() = runTest {
        val channel = FakeChannel { _, _ -> }
        val keepAlive = launch { MirroringReceiver(channel).keepAlive() }
        advanceTimeBy(15_001)
        assertEquals(listOf("PING", "PING", "PING"), channel.sentTypes)
        keepAlive.cancel()
    }

    @Test
    fun endsWithTheApp() = runTest {
        for ((namespace, message) in listOf(
            "tp.connection" to """{"type":"CLOSE"}""",
            "receiver" to """{"type":"RECEIVER_STATUS","requestId":0,"status":{"applications":[{"appId":"CC1AD845","sessionId":"other","transportId":"t"}]}}""",
            "receiver" to """{"type":"RECEIVER_STATUS","requestId":0,"status":{}}""",
        )) {
            val channel = FakeChannel.willing()
            val receiver = launched(channel)
            val end = async { receiver.awaitEnd() }
            channel.receive("receiver", status())
            channel.receive("tp.connection", """{"type":"CLOSE"}""", "someone else")
            runCurrent()
            assertFalse(message, end.isCompleted)
            channel.receive(namespace, message)
            end.await()
        }
    }

    @Test
    fun failsIfConnectionIsLost() = runTest {
        val channel = FakeChannel.willing()
        val receiver = launched(channel)
        channel.messages.close(IOException("Connection reset"))
        assertFails("Connection reset") { receiver.awaitEnd() }
    }

    @Test
    fun failsIfReceiverIsSilent() = runTest {
        val channel = FakeChannel.willing()
        val receiver = launched(channel)
        val start = currentTime
        assertFails("silent") { receiver.awaitEnd() }
        assertEquals(20_000, currentTime - start)
    }
}
