/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import com.google.android.gms.cast.CastDevice
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.cast.protocol.CastConnectionPool
import org.microg.gms.cast.protocol.CastDeviceClient
import org.microg.gms.cast.protocol.CastDeviceKey
import org.microg.gms.cast.protocol.CastResult
import org.microg.gms.cast.protocol.CastTransportConfig
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/** [MirroringReceiver] with the connection that is used in production, to a receiver on this machine. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class PooledCastV2ChannelTest {
    private val receiver = FakeReceiver("tv", CastDevice.CAPABILITY_VIDEO_OUT, setOf(MIRRORING_APP_ID, MEDIA_APP_ID))
    private val device = testDevice(port = receiver.port)
    private val pool = CastConnectionPool(CastTransportConfig(reconnectDelaysMs = listOf(20, 100)))
    private val offer = MirroringOffer.create(video = true)

    @After
    fun tearDown() = receiver.close()

    private suspend fun await(what: String, condition: () -> Boolean) {
        repeat(1000) {
            if (condition()) return
            delay(10)
        }
        throw AssertionError("Timeout waiting for $what: ${receiver.received}")
    }

    /** @param block gets a receiver that runs the app */
    private fun mirror(launch: Boolean = true, block: suspend (MirroringReceiver) -> Unit) = runBlocking {
        withTimeout(30_000) {
            PooledCastV2Channel.Factory(pool).open(device).use { channel ->
                val mirroring = MirroringReceiver(channel)
                if (launch) mirroring.launch(MIRRORING_APP_ID)
                block(mirroring)
            }
            await("end of connection") { pool.connectionCount == 0 && receiver.connectionCount == 0 }
        }
    }

    @Test
    fun launchesNegotiatesAndStops() {
        mirror {
            assertEquals(2344, it.negotiate(offer).udpPort)
            it.stop()
        }
        val launch = receiver.received("LAUNCH").single()
        assertEquals(MIRRORING_APP_ID, launch.json.getString("appId"))
        assertEquals("[\"WEB\",\"ANDROID_TV\"]", launch.json.getJSONArray("supportedAppTypes").toString())
        assertTrue(launch.json.getString("language").isNotEmpty())
        assertEquals(offer.toJson().toString(), receiver.received("OFFER").single().json.toString())
        assertEquals("Was told to stop before the connection was closed", 1, receiver.received("STOP").size)
        assertNull(receiver.app)
        assertEquals("Everything on the same connection", setOf(1), receiver.received.map { it.connection }.toSet())
    }

    @Test
    fun launchesAgainWhatRuns() {
        val before = FakeReceiver.App(MIRRORING_APP_ID).also { receiver.app = it }
        mirror { assertFalse(receiver.app!!.sessionId == before.sessionId) }
    }

    @Test
    fun waitsForAppThatReplacesAnother() {
        receiver.app = FakeReceiver.App(MEDIA_APP_ID)
        receiver.launch = FakeReceiver.Launch.ANSWERS_EARLY
        mirror {
            it.negotiate(offer)
            assertEquals(receiver.app!!.transportId, receiver.received("OFFER").single().message.destinationId)
        }
    }

    @Test
    fun waitsForOwnerOfReceiver() {
        receiver.launch = FakeReceiver.Launch.ASKS_OWNER
        mirror { it.negotiate(offer) }
    }

    @Test
    fun failsIfAppDoesNotLaunch() = mirror(launch = false) {
        val e = assertThrows(MirroringException::class.java) { runBlocking { it.launch(AUDIO_MIRRORING_APP_ID) } }
        assertTrue(e.message, "2004" in e.message!!)
    }

    @Test
    fun failsIfItCanNotConnect() = runBlocking {
        receiver.close()
        assertThrows(IOException::class.java) { runBlocking { PooledCastV2Channel.Factory(pool).open(device) } }
        await("end of connection") { pool.connectionCount == 0 }
    }

    @Test
    fun endsWithTheApp() {
        mirror {
            receiver.endApp()
            it.awaitEnd()
        }
        mirror {
            receiver.closeApp()
            it.awaitEnd()
        }
    }

    @Test
    fun goesOnAfterInterruption() = mirror {
        receiver.dropConnections()
        // Also that the app is still there
        await("return") { receiver.received.any { it.connection == 2 && it.type == "GET_STATUS" } }
        await("return to the app") { receiver.received.any { it.connection == 2 && it.type == "CONNECT" && it.message.destinationId == receiver.app!!.transportId } }
        assertEquals(2344, it.negotiate(offer).udpPort)
    }

    @Test
    fun failsIfConnectionIsLost() = mirror {
        receiver.close()
        assertThrows(IOException::class.java) { runBlocking { it.awaitEnd() } }
        assertThrows(IOException::class.java) { it.stop() }
    }

    /** The answers to these are not reported, but have to keep it from being considered silent. */
    @Test
    fun leavesHeartbeatsToPool() = runBlocking {
        PooledCastV2Channel.Factory(pool).open(device).use { channel ->
            channel.send(CastV2Message("sender-0", "receiver-0", "urn:x-cast:com.google.cast.tp.heartbeat", "{\"type\":\"PING\"}"))
            val answer = withTimeout(10_000) { channel.messages.receive() }
            assertEquals("urn:x-cast:com.google.cast.tp.heartbeat", answer.namespace)
            assertEquals("{\"type\":\"PONG\"}", answer.payload)
        }
        assertEquals(0, receiver.received("PING").size)
    }

    @Test
    fun sharesConnection() = runBlocking {
        val other = pool.newClient(CastDeviceKey(device.deviceId, device.address, device.servicePort), "com.example", object : CastDeviceClient.Listener {})
        other.connect()
        await("connection") { other.isConnected }
        PooledCastV2Channel.Factory(pool).open(device).use { channel ->
            val mirroring = MirroringReceiver(channel)
            // Requests of others at the same time
            val launch = async { mirroring.launch(MIRRORING_APP_ID) }
            val requests = launch { repeat(20) { other.getStatus { } } }
            launch.await()
            requests.join()
            mirroring.negotiate(offer)
            assertEquals(1, receiver.connectionCount)
            assertNull("It only uses the same connection", other.currentApp)
            mirroring.stop()
        }
        await("end of app") { receiver.app == null }
        var answer: CastResult<*>? = null
        other.getStatus { answer = it }
        await("answer") { answer != null }
        assertTrue("The connection is still there for others", answer is CastResult.Success)
        assertEquals(setOf(1), receiver.received.map { it.connection }.toSet())
        other.disconnect()
        await("end of connection") { pool.connectionCount == 0 }
    }
}
