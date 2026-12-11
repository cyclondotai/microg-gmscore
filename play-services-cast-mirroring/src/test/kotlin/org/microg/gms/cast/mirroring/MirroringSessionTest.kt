/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import com.google.android.gms.cast.CastDevice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.Collections

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class MirroringSessionTest {
    private val events: MutableList<String> = Collections.synchronizedList(mutableListOf<String>())
    private lateinit var fail: (Exception) -> Unit
    private var mediaError: Exception? = null

    private val media = object : MirroringMedia {
        private var isClosed = false

        override fun start(transport: MirroringTransport, offer: MirroringOffer, answer: MirroringAnswer, onError: (Exception) -> Unit): Int {
            events += "media started for " + offer.streams.joinToString { it.codecName }
            mediaError?.let { throw it }
            fail = onError
            return 5
        }

        override fun close() {
            if (!isClosed) events += "media closed"
            isClosed = true
        }
    }

    private fun session(channel: FakeChannel, device: CastDevice = testDevice()) = MirroringSession(device, media, { channel }, { ip, port ->
        object : MirroringTransport {
            override val estimatedBandwidth = 0
            override fun createSink(stream: MirroringStream, receiverSsrc: Int, offer: MirroringOffer) = FakeSink()
            override fun close() {
                events += "transport to $ip:$port closed"
            }
        }
    })

    /** Runs a session that [end]s once it started. */
    private fun run(channel: FakeChannel, device: CastDevice = testDevice(), end: () -> Unit) = runBlocking {
        withTimeout(10_000) {
            session(channel, device).run { displayId ->
                events += "started on display $displayId"
                end()
            }
        }
    }

    private val cleanedUp = listOf("media closed", "transport to 127.0.0.1:2344 closed")
    private val wholeRun = listOf("media started for aac, h264", "started on display 5") + cleanedUp

    @Test
    fun runsUntilReceiverEndsIt() {
        val channel = FakeChannel.willing()
        run(channel) { channel.receive("tp.connection", """{"type":"CLOSE"}""", "transport") }
        assertEquals(wholeRun, events)
        assertEquals("STOP", channel.sentTypes.last())
        assertTrue(channel.isClosed)
    }

    @Test
    fun cleansUpWhenCancelled() = runBlocking {
        val channel = FakeChannel.willing()
        val started = CompletableDeferred<Unit>()
        val job = launch { session(channel).run { events += "started on display $it"; started.complete(Unit) } }
        withTimeout(10_000) {
            started.await()
            yield()
            job.cancel()
            job.join()
        }
        assertTrue(job.isCancelled)
        assertEquals(wholeRun, events)
        assertEquals("STOP", channel.sentTypes.last())
        assertTrue(channel.isClosed)
    }

    @Test
    fun cleansUpWhenCancelledWhileItStarts() = runBlocking {
        val launched = CompletableDeferred<Unit>()
        val channel = FakeChannel { _, json -> if (json.getString("type") == "LAUNCH") launched.complete(Unit) }
        val job = async { session(channel).run { } }
        withTimeout(10_000) {
            launched.await()
            job.cancel()
            job.join()
        }
        assertEquals(listOf("media closed"), events)
        assertTrue(channel.isClosed)
    }

    @Test
    fun failsWhenEncoderFails() {
        val channel = FakeChannel.willing()
        val e = assertThrows(IllegalStateException::class.java) { run(channel) { fail(IllegalStateException("codec")) } }
        assertEquals("codec", e.message)
        assertEquals(wholeRun, events)
        assertEquals("STOP", channel.sentTypes.last())
    }

    @Test
    fun failsWhenMediaDoesNotStart() {
        val channel = FakeChannel.willing()
        mediaError = SecurityException("projection")
        assertThrows(SecurityException::class.java) { run(channel) { } }
        assertEquals(listOf("media started for aac, h264") + cleanedUp, events)
        assertEquals("STOP", channel.sentTypes.last())
        assertTrue(channel.isClosed)
    }

    @Test
    fun failsWhenConnectionIsLost() {
        val channel = FakeChannel.willing()
        assertThrows(IOException::class.java) { run(channel) { channel.messages.close(IOException("reset")) } }
        assertEquals(wholeRun, events)
        assertTrue(channel.isClosed)
    }

    @Test
    fun failsWhenItCanNotConnect() {
        assertThrows(IOException::class.java) {
            runBlocking { MirroringSession(testDevice(), media, { throw IOException("refused") }, { _, _ -> throw AssertionError() }).run { } }
        }
        assertEquals(listOf("media closed"), events)
    }

    @Test
    fun sendsOnlySoundToSpeaker() {
        val channel = FakeChannel.willing()
        run(channel, testDevice(capabilities = CastDevice.CAPABILITY_AUDIO_OUT)) { channel.receive("tp.connection", """{"type":"CLOSE"}""", "transport") }
        assertEquals("media started for aac", events.first())
        assertTrue(channel.sent.any { AUDIO_MIRRORING_APP_ID in it.payload })
    }
}
