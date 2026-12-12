/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MirroringFrameSenderTest {
    private val sink = FakeSink()
    private var keyFrameRequests = 0
    private val bitRates = mutableListOf<Int>()
    private var nowMs = 0L
    private var retry: (() -> Unit)? = null
    private val encoder = object : VideoFrameSender.Encoder {
        override fun requestKeyFrame() {
            keyFrameRequests++
        }

        override fun setBitRate(bitRate: Int) {
            bitRates += bitRate
        }
    }
    private val sender = VideoFrameSender(sink, 90000, MirroringRateController { nowMs }, encoder, bandwidth = { 0 }, retryLater = { retry = it })
    private var ptsUs = 5_000_000L

    private fun video(isKeyFrame: Boolean = false, stepUs: Long = 16_683) {
        sender.onFrame(EncodedFrame(byteArrayOf(sink.sent.size.toByte()), ptsUs, isKeyFrame))
        ptsUs += stepUs
    }

    private fun retry() = retry!!.let {
        retry = null
        it()
    }

    @Test
    fun rtpTimestampsCountFromOne() {
        assertEquals(1, rtpTimestamp(5_000_000, 5_000_000, 90000))
        assertEquals(90001, rtpTimestamp(6_000_000, 5_000_000, 90000))
        assertEquals(1502, rtpTimestamp(5_016_683, 5_000_000, 90000))
        assertEquals(48001, rtpTimestamp(6_000_000, 5_000_000, 48000))
        // 24 hours, for which 32 bits are not enough.
        assertEquals(7_776_000_001, rtpTimestamp(86_405_000_000, 5_000_000, 90000))
    }

    @Test
    fun keyFramesReferToThemselvesAndOthersToTheFrameBefore() {
        video(isKeyFrame = true)
        video()
        video()
        video(isKeyFrame = true)
        video()
        assertEquals(listOf(0, 1, 2, 3, 4), sink.sent.map { it.id })
        assertEquals(listOf(0, 0, 1, 3, 3), sink.sent.map { it.referencedId })
        assertEquals(listOf(true, false, false, true, false), sink.sent.map { it.isKeyFrame })
        assertEquals(listOf(1L, 1502L, 3003L, 4505L, 6006L), sink.sent.map { it.rtpTimestamp })
        assertEquals(listOf(5000L, 5016L, 5033L, 5050L, 5066L), sink.sent.map { it.referenceTimeMs })
    }

    @Test
    fun startsWithKeyFrame() {
        video()
        assertTrue(sink.sent.isEmpty())
        assertEquals(1, keyFrameRequests)
        video(isKeyFrame = true)
        video()
        assertEquals(listOf(true, false), sink.sent.map { it.isKeyFrame })
    }

    @Test
    fun retriesFramesInOrder() {
        video(isKeyFrame = true)
        sink.result = { EnqueueResult.MAX_DURATION_IN_FLIGHT }
        video()
        video()
        assertEquals(1, sink.sent.size)
        retry()
        assertEquals(1, sink.sent.size)
        sink.result = { EnqueueResult.OK }
        retry()
        assertEquals(listOf(1L, 1502L, 3003L), sink.sent.map { it.rtpTimestamp })
        assertEquals(null, retry)
        assertEquals(0, keyFrameRequests)
    }

    @Test
    fun skipsToKeyFrameWhenNetworkIsTooSlow() {
        video(isKeyFrame = true)
        sink.result = { EnqueueResult.REACHED_ID_SPAN_LIMIT }
        repeat(7) { video() }
        assertEquals(0, keyFrameRequests)
        video()
        assertEquals(1, keyFrameRequests)
        sink.result = { EnqueueResult.OK }
        retry()
        video()
        assertEquals("The frames after the gap build on ones that were skipped", 1, sink.sent.size)
        video(isKeyFrame = true)
        video()
        assertEquals(listOf(true, true, false), sink.sent.map { it.isKeyFrame })
        assertEquals(listOf(0, 1, 2), sink.sent.map { it.id })
        assertEquals(listOf(0, 1, 1), sink.sent.map { it.referencedId })
    }

    @Test
    fun keyFrameReplacesWaitingFrames() {
        video(isKeyFrame = true)
        sink.result = { EnqueueResult.MAX_DURATION_IN_FLIGHT }
        repeat(7) { video() }
        video(isKeyFrame = true)
        sink.result = { EnqueueResult.OK }
        retry()
        assertEquals(listOf(true, true), sink.sent.map { it.isKeyFrame })
        assertEquals(0, keyFrameRequests)
    }

    @Test
    fun keepsFramesWhileKeyFrameCanNotBeRequested() {
        sink.needsKeyFrame = true
        video(isKeyFrame = true)
        sink.needsKeyFrame = false
        assertEquals(1, keyFrameRequests)
        sink.result = { EnqueueResult.MAX_DURATION_IN_FLIGHT }
        repeat(20) { video() }
        assertEquals(1, keyFrameRequests)
        nowMs += 1000
        video()
        assertEquals(2, keyFrameRequests)
        sink.result = { EnqueueResult.OK }
        retry()
        assertEquals(1, sink.sent.size)
    }

    @Test
    fun requestsKeyFrameOncePerSecondWhenReceiverNeedsOne() {
        video(isKeyFrame = true)
        sink.needsKeyFrame = true
        repeat(60) { video() }
        assertEquals(1, keyFrameRequests)
        nowMs += 999
        video()
        assertEquals(1, keyFrameRequests)
        nowMs += 1
        video()
        assertEquals(2, keyFrameRequests)
        assertEquals("The frames are sent meanwhile", 63, sink.sent.size)
    }

    @Test
    fun skipsFrameThatIsTooLarge() {
        video(isKeyFrame = true)
        sink.result = { EnqueueResult.PAYLOAD_TOO_LARGE }
        video()
        sink.result = { EnqueueResult.OK }
        video()
        assertEquals(1, sink.sent.size)
        assertEquals(1, keyFrameRequests)
        video(isKeyFrame = true)
        assertEquals(2, sink.sent.size)
    }

    @Test
    fun skipsFrameThatDoesNotAdvance() {
        video(isKeyFrame = true, stepUs = 0)
        video()
        assertEquals(1, sink.sent.size)
        video(isKeyFrame = true)
        assertEquals(listOf(1L, 1502L), sink.sent.map { it.rtpTimestamp })
    }

    @Test
    fun stopsWhenSessionIsClosed() {
        video(isKeyFrame = true)
        sink.result = { EnqueueResult.UNKNOWN_SENDER }
        repeat(100) { video() }
        assertEquals(1, sink.sent.size)
        assertEquals(1, keyFrameRequests)
        assertEquals(null, retry)
    }

    @Test
    fun lowersBitRateAfterDrops() {
        video(isKeyFrame = true)
        sink.result = { EnqueueResult.MAX_DURATION_IN_FLIGHT }
        repeat(29) { video() }
        assertEquals(listOf(4_200_000), bitRates)
    }

    @Test
    fun audioFramesAreKeyFrames() {
        val audio = AudioFrameSender(sink, 48000)
        repeat(3) { audio.onFrame(EncodedFrame(byteArrayOf(1), 1_000_000 + it * 1024 * 1_000_000L / 48000, true, captureTimeMs = 77)) }
        assertEquals(listOf(0, 1, 2), sink.sent.map { it.referencedId })
        assertTrue(sink.sent.all { it.isKeyFrame })
        assertEquals(listOf(1L, 1024L, 2048L), sink.sent.map { it.rtpTimestamp })
        assertEquals(listOf(77L, 77L, 77L), sink.sent.map { it.referenceTimeMs })
    }

    @Test
    fun audioSkipsOldestFrames() {
        val audio = AudioFrameSender(sink, 48000)
        sink.result = { EnqueueResult.MAX_DURATION_IN_FLIGHT }
        repeat(25) { audio.onFrame(EncodedFrame(byteArrayOf(it.toByte()), it * 20_000L, true)) }
        sink.result = { EnqueueResult.OK }
        audio.onFrame(EncodedFrame(byteArrayOf(25), 25 * 20_000L, true))
        assertEquals((16..25).map { it.toByte() }, sink.sent.map { it.data.single() })
    }

    @Test
    fun findsParameterSets() {
        val slice = byteArrayOf(0, 0, 0, 1, 0x65, 1, 2)
        val parameterSets = byteArrayOf(0, 0, 0, 1, 0x67, 1, 2, 0, 0, 1, 0x68, 3)
        assertTrue(hasParameterSets(parameterSets + slice))
        assertTrue(hasParameterSets(byteArrayOf(0, 0, 1, 0x27)))
        assertFalse(hasParameterSets(slice))
        assertFalse(hasParameterSets(byteArrayOf(0, 0, 1)))
        assertFalse(hasParameterSets(byteArrayOf()))
    }
}
