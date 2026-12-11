/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.DatagramSocket

/** Wrong calls must not take the process down. Needs the library for this machine, see README.md. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class OpenScreenTest {
    private val key = ByteArray(16) { it.toByte() }

    /** Receives the packets but does not answer. */
    private var receiver = DatagramSocket()

    @Before
    fun setUp() {
        assumeTrue("Needs CAST_LOOPBACK_LIBRARY_DIR", System.getenv("CAST_LOOPBACK_LIBRARY_DIR") != null)
        assertTrue(OpenScreen.isAvailable)
        assertEquals(0, OpenScreen.initializeNative())
    }

    @After
    fun tearDown() {
        if (System.getenv("CAST_LOOPBACK_LIBRARY_DIR") != null) OpenScreen.shutdownNative()
        receiver.close()
    }

    private fun session(ip: String = "127.0.0.1", port: Int = receiver.localPort) = OpenScreen.createSenderSessionNative("", ip, port)

    private fun sender(session: Int, ssrc: Int = 11, remoteSsrc: Int = 12, timebase: Int = 90000, channels: Int = 1, delay: Int = 100, key: ByteArray = this.key, iv: ByteArray = this.key, type: Int = 96) =
        OpenScreen.createOpenScreenSender(session, ssrc, remoteSsrc, timebase, channels, delay, key, iv, type)

    private var timeMs = System::class.java.getMethod("nanoTime").invoke(null) as Long / 1_000_000

    private fun enqueue(sender: Int, id: Int, ref: Int = id, rtp: Long = id * 1500L + 1, key: Boolean = ref == id, delay: Int = 0, data: ByteArray = ByteArray(100)) =
        OpenScreen.enqueueFrame(sender, id, ref, rtp, timeMs + id * 16, key, delay, 0, 0, data)

    @Test
    fun acceptsFrames() {
        val sender = sender(session())
        assertEquals(0, OpenScreen.getNextFrameId(sender))
        assertEquals(EnqueueResult.OK, enqueue(sender, 0))
        assertEquals(EnqueueResult.OK, enqueue(sender, 1, ref = 0))
        assertEquals(EnqueueResult.OK, enqueue(sender, 2, ref = 1, delay = 200))
        assertEquals(3, OpenScreen.getNextFrameId(sender))
        assertEquals(3, OpenScreen.getInFlightFrameCount(sender))
        assertFalse(OpenScreen.needsKeyFrame(sender))
        OpenScreen.cancelInFlightData(sender)
    }

    @Test
    fun rejectsSessions() {
        for (ip in listOf("", "localhost", "127.0.0")) assertEquals(ip, -1, session(ip))
        for (port in listOf(-1, 0, 65536)) assertEquals(-1, session(port = port))
        assertTrue(session("::1") > 0)
    }

    @Test
    fun rejectsSenders() {
        val session = session()
        assertEquals(-1, sender(session + 1))
        assertEquals(-1, sender(session, ssrc = 0))
        assertEquals(-1, sender(session, remoteSsrc = 0))
        assertEquals(-1, sender(session, ssrc = 12))
        for (timebase in listOf(-1, 0)) assertEquals("timebase $timebase", -1, sender(session, timebase = timebase))
        for (channels in listOf(-1, 0)) assertEquals("channels $channels", -1, sender(session, channels = channels))
        for (delay in listOf(-1, 0, 65536)) assertEquals("delay $delay", -1, sender(session, delay = delay))
        for (type in listOf(-1, 0, 1, 95, 128, 352)) assertEquals("type $type", -1, sender(session, type = type))
        for (size in listOf(0, 15, 17)) {
            assertEquals(-1, sender(session, key = ByteArray(size)))
            assertEquals(-1, sender(session, iv = ByteArray(size)))
        }
        assertTrue(sender(session) > 0)
        assertEquals("The receiver would not know which is which", -1, sender(session, ssrc = 13))
        assertTrue(sender(session, ssrc = 1, remoteSsrc = 2, timebase = 48000, channels = 2, type = 127) > 0)
    }

    @Test
    fun rejectsFrames() {
        val sender = sender(session())
        assertEquals("starts with another frame", EnqueueResult.INVALID_FRAME, enqueue(sender, 0, ref = -1))
        assertEquals(EnqueueResult.INVALID_FRAME, enqueue(sender, 1))
        assertEquals(EnqueueResult.INVALID_FRAME, enqueue(sender, -1))
        assertEquals(EnqueueResult.OK, enqueue(sender, 0))
        assertEquals("sent before", EnqueueResult.INVALID_FRAME, enqueue(sender, 0))
        assertEquals("not the next", EnqueueResult.INVALID_FRAME, enqueue(sender, 2))
        assertEquals("refers to itself", EnqueueResult.INVALID_FRAME, enqueue(sender, 1, ref = 1, key = false))
        assertEquals("refers to a later one", EnqueueResult.INVALID_FRAME, enqueue(sender, 1, ref = 2))
        assertEquals("a key frame that refers to another", EnqueueResult.INVALID_FRAME, enqueue(sender, 1, ref = 0, key = true))
        assertEquals("not later", EnqueueResult.INVALID_FRAME, enqueue(sender, 1, ref = 0, rtp = 1))
        assertEquals("negative", EnqueueResult.INVALID_FRAME, enqueue(sender, 1, ref = 0, rtp = -5))
        assertEquals("empty", EnqueueResult.INVALID_FRAME, enqueue(sender, 1, ref = 0, data = ByteArray(0)))
        for (delay in listOf(-1, 65536)) assertEquals("delay $delay", EnqueueResult.INVALID_FRAME, enqueue(sender, 1, ref = 0, delay = delay))
        assertEquals(EnqueueResult.PAYLOAD_TOO_LARGE, enqueue(sender, 1, ref = 0, data = ByteArray(100_000_000)))
        assertEquals("It is not used up by a frame that was not accepted", EnqueueResult.OK, enqueue(sender, 1, ref = 0))
    }

    @Test
    fun rejectsMoreFramesThanTheReceiverAcknowledges() {
        val sender = sender(session())
        var id = 0
        while (id < 1000 && enqueue(sender, id, ref = maxOf(id - 1, 0)) == EnqueueResult.OK) id++
        assertTrue("$id", id in 5..120)
        val result = enqueue(sender, id, ref = id - 1)
        assertTrue("$result", result == EnqueueResult.REACHED_ID_SPAN_LIMIT || result == EnqueueResult.MAX_DURATION_IN_FLIGHT)
    }

    @Test
    fun survivesReleasedHandles() {
        val session = session()
        val sender = sender(session)
        OpenScreen.releaseSenderSessionNative(session)
        for (handle in listOf(sender, session, 0, -1, 12345)) {
            assertEquals(EnqueueResult.UNKNOWN_SENDER, enqueue(handle, 0))
            assertEquals(-1, OpenScreen.getNextFrameId(handle))
            assertEquals(0, OpenScreen.getInFlightFrameCount(handle))
            assertFalse(OpenScreen.needsKeyFrame(handle))
            assertEquals(0, OpenScreen.getEstimatedNetworkBandwidthNative(handle))
            assertEquals(0, OpenScreen.getSenderStatsNative(handle).size)
            OpenScreen.cancelInFlightData(handle)
            OpenScreen.releaseOpenScreenSender(handle)
            OpenScreen.releaseSenderSessionNative(handle)
        }
    }

    @Test
    fun survivesShutdown() {
        val sender = sender(session())
        enqueue(sender, 0)
        OpenScreen.shutdownNative()
        OpenScreen.shutdownNative()
        assertEquals(-1, session())
        assertEquals(EnqueueResult.UNKNOWN_SENDER, enqueue(sender, 1))
        assertFalse(OpenScreen.needsKeyFrame(sender))
        assertEquals(0, OpenScreen.initializeNative())
        assertEquals(0, OpenScreen.initializeNative())
        assertEquals("Not one of before", -1, OpenScreen.getNextFrameId(sender))
        assertTrue(sender(session()) > 0)
    }

    @Test
    fun survivesShutdownWhileSending() {
        repeat(20) {
            val session = OpenScreenSession("127.0.0.1", receiver.localPort)
            val offer = MirroringOffer.create(video = true)
            val sink = session.createSink(offer.streams[1], 12, offer)
            val threads = List(4) {
                kotlin.concurrent.thread {
                    repeat(200) {
                        sink.enqueue(sink.nextFrameId, sink.nextFrameId, timeMs * 90 + it * 1500, timeMs + it, true, ByteArray(50))
                        sink.needsKeyFrame
                        session.estimatedBandwidth
                    }
                }
            }
            Thread.sleep(2)
            session.close()
            session.close()
            threads.forEach(Thread::join)
            assertEquals(EnqueueResult.UNKNOWN_SENDER, sink.enqueue(0, 0, 1, timeMs, true, ByteArray(1)))
        }
    }
}
