/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import com.google.android.gms.cast.CastDevice
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.cast.protocol.CastConnectionPool
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/**
 * Sends recorded streams to a Cast receiver on this machine, with everything but the capture and the encoders. See README.md.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class MirroringLoopbackTest {
    private fun setting(name: String) = System.getenv("CAST_LOOPBACK_$name").also { assumeTrue("Needs CAST_LOOPBACK_$name", it != null) }!!

    /** Splits H.264 at its access unit delimiters (NAL unit type 9). */
    private fun accessUnits(stream: ByteArray): List<ByteArray> {
        val starts = (0 until stream.size - 4).filter { i -> (0..2).all { stream[i + it].toInt() == 0 } && stream[i + 3].toInt() == 1 && stream[i + 4].toInt() and 0x1f == 9 }
        return (starts + stream.size).zipWithNext { start, end -> stream.copyOfRange(start, end) }
    }

    /** Splits AAC at its ADTS headers, which this removes. */
    private fun aacFrames(stream: ByteArray): List<ByteArray> {
        val frames = mutableListOf<ByteArray>()
        var position = 0
        while (position + 7 <= stream.size) {
            fun byte(i: Int) = stream[position + i].toInt() and 0xff
            val size = byte(3) and 3 shl 11 or (byte(4) shl 3) or (byte(5) shr 5)
            frames += stream.copyOfRange(position + 7, position + size)
            position += size
        }
        return frames
    }

    /** Robolectric replaces calls of [System.nanoTime] by its own clock. */
    private class Clock {
        private val nanoTime = System::class.java.getMethod("nanoTime")
        fun nowUs() = nanoTime.invoke(null) as Long / 1000
    }

    private class Recording(private val video: List<ByteArray>, private val audio: List<ByteArray>, private val onEnd: () -> Unit) : MirroringMedia {
        private val threads = mutableListOf<Thread>()
        private val clock = Clock()
        private var startUs = 0L

        /** What was sent to an SSRC. */
        val sent = mutableMapOf<Int, ByteArrayOutputStream>()

        private fun recording(sink: FrameSink, to: ByteArrayOutputStream) = object : FrameSink by sink {
            override fun enqueue(frameId: Int, referencedFrameId: Int, rtpTimestamp: Long, referenceTimeMs: Long, isKeyFrame: Boolean, data: ByteArray): Int =
                sink.enqueue(frameId, referencedFrameId, rtpTimestamp, referenceTimeMs, isKeyFrame, data).also { if (it == EnqueueResult.OK) to.write(data) }
        }

        private fun play(frames: List<ByteArray>, durationUs: (Int) -> Long, send: (ByteArray, Long) -> Unit) {
            frames.forEachIndexed { i, frame ->
                val ptsUs = startUs + durationUs(i)
                while (clock.nowUs() < ptsUs) Thread.sleep(1)
                send(frame, ptsUs)
            }
        }

        override fun start(transport: MirroringTransport, offer: MirroringOffer, answer: MirroringAnswer, onError: (Exception) -> Unit): Int {
            startUs = clock.nowUs()
            for (stream in offer.streams) {
                val ssrc = answer.receiverSsrc(stream) ?: continue
                val sink = recording(transport.createSink(stream, ssrc, offer), sent.getOrPut(ssrc) { ByteArrayOutputStream() })
                threads += thread {
                    if (stream is MirroringStream.Video) {
                        val encoder = object : VideoFrameSender.Encoder {
                            override fun requestKeyFrame() = Unit
                            override fun setBitRate(bitRate: Int) = Unit
                        }
                        val retries = LinkedBlockingQueue<() -> Unit>()
                        val sender = VideoFrameSender(sink, stream.timebase, MirroringRateController { 0 }, encoder, { transport.estimatedBandwidth }, { retries += it })
                        play(video, { it * 1_001_000L / 60 }) { frame, ptsUs ->
                            generateSequence { retries.poll() }.forEach { it() }
                            sender.onFrame(EncodedFrame(frame, ptsUs, hasParameterSets(frame)))
                        }
                    } else {
                        val sender = AudioFrameSender(sink, stream.timebase)
                        play(audio, { it * 1024 * 1_000_000L / 48000 }) { frame, ptsUs -> sender.onFrame(EncodedFrame(adtsHeader(frame.size) + frame, ptsUs, true)) }
                    }
                }
            }
            thread {
                threads.forEach(Thread::join)
                Thread.sleep(1500)
                onEnd()
            }
            return -1
        }

        override fun close() = Unit
    }

    /** Plays until the end and says what was sent and received, by SSRC. */
    private fun play(capabilities: Int): Map<Int, Pair<ByteArray, ByteArray>> = runBlocking {
        val port = setting("PORT").toInt()
        val dump = File(setting("DUMP_DIR"))
        val media = File(setting("MEDIA_DIR"))
        dump.listFiles()!!.forEach(File::delete)
        var hasStarted = false
        lateinit var session: Job
        val recording = Recording(accessUnits(File(media, "v.h264").readBytes()), aacFrames(File(media, "a.aac").readBytes())) { session.cancel() }
        withTimeout(60_000) {
            session = launch { MirroringSession(testDevice(capabilities = capabilities, port = port), recording, PooledCastV2Channel.Factory(CastConnectionPool())).run { hasStarted = true } }
        }
        assertTrue(hasStarted)
        recording.sent.mapValues { (ssrc, sent) -> sent.toByteArray() to File(dump, "ssrc-$ssrc.bin").readBytes() }
    }

    private fun assertReceived(file: String, streams: Pair<ByteArray, ByteArray>) {
        println("$file: sent ${streams.first.size} bytes, received ${streams.second.size}")
        assertEquals(File(setting("MEDIA_DIR"), file).length(), streams.first.size.toLong())
        assertArrayEquals(streams.first, streams.second)
    }

    @Test
    fun receiverGetsSoundAndPicture() {
        val streams = play(CastDevice.CAPABILITY_VIDEO_OUT or CastDevice.CAPABILITY_AUDIO_OUT)
        assertEquals(setOf(2, 12), streams.keys)
        assertReceived("a.aac", streams.getValue(2))
        assertReceived("v.h264", streams.getValue(12))
    }

    @Test
    fun speakerGetsSound() {
        val streams = play(CastDevice.CAPABILITY_AUDIO_OUT)
        assertEquals(setOf(2), streams.keys)
        assertReceived("a.aac", streams.getValue(2))
    }
}
