/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

/**
 * An encoded frame.
 *
 * @param ptsUs when it plays in its stream, in microseconds
 * @param captureTimeMs when it was captured, in the milliseconds of [System.nanoTime]
 */
internal class EncodedFrame(val data: ByteArray, val ptsUs: Long, val isKeyFrame: Boolean, val captureTimeMs: Long = ptsUs / 1000)

/** The RTP timestamp of a frame. The first one of a stream has 1. */
internal fun rtpTimestamp(ptsUs: Long, firstPtsUs: Long, timebase: Int): Long = (ptsUs - firstPtsUs) * timebase / 1_000_000 + 1

/** Numbers the frames of a stream and gives them to a [FrameSink]. */
internal class FrameNumbering(private val sink: FrameSink, private val timebase: Int) {
    private var firstPtsUs: Long? = null
    private var lastRtpTimestamp = 0L

    /** @return an [EnqueueResult] */
    fun enqueue(frame: EncodedFrame): Int {
        val rtpTimestamp = rtpTimestamp(frame.ptsUs, firstPtsUs ?: frame.ptsUs, timebase)
        if (rtpTimestamp <= lastRtpTimestamp) return EnqueueResult.INVALID_FRAME
        val id = sink.nextFrameId
        val result = sink.enqueue(id, if (frame.isKeyFrame) id else id - 1, rtpTimestamp, frame.captureTimeMs, frame.isKeyFrame, frame.data)
        if (result == EnqueueResult.OK) {
            firstPtsUs = firstPtsUs ?: frame.ptsUs
            lastRtpTimestamp = rtpTimestamp
        }
        return result
    }
}

/** Whether the frame can be sent once the receiver has acknowledged earlier ones. */
private fun isWorthRetrying(result: Int) = result == EnqueueResult.REACHED_ID_SPAN_LIMIT || result == EnqueueResult.MAX_DURATION_IN_FLIGHT

/**
 * Sends the frames of a video encoder. When the network is too slow for them, it skips to a new key frame and lowers the bit
 * rate. Not thread-safe.
 *
 * @param bandwidth the estimated bandwidth of the network in bits per second, 0 if unknown
 * @param retryLater runs a function after a millisecond
 */
internal class VideoFrameSender(
    private val sink: FrameSink,
    timebase: Int,
    private val rate: MirroringRateController,
    private val encoder: Encoder,
    private val bandwidth: () -> Int,
    private val retryLater: (() -> Unit) -> Unit,
) {
    interface Encoder {
        fun requestKeyFrame()
        fun setBitRate(bitRate: Int)
    }

    private val numbering = FrameNumbering(sink, timebase)
    private val pending = ArrayDeque<EncodedFrame>()
    private var waitsForKeyFrame = true
    private var retries = false

    fun onFrame(frame: EncodedFrame) {
        if (sink.needsKeyFrame) requestKeyFrame()
        val isBackedUp = pending.size > MAX_PENDING
        val sends = when {
            frame.isKeyFrame -> {
                if (isBackedUp) pending.clear()
                true
            }
            waitsForKeyFrame -> {
                requestKeyFrame()
                false
            }
            isBackedUp && requestKeyFrame() -> {
                pending.clear()
                false
            }
            else -> true
        }
        waitsForKeyFrame = !sends
        if (sends) {
            pending += frame
            send()
        }
        rate.onFrame(!sends, bandwidth())?.let(encoder::setBitRate)
    }

    private fun send() {
        while (pending.isNotEmpty()) {
            val result = numbering.enqueue(pending.first())
            if (result == EnqueueResult.OK) {
                pending.removeFirst()
            } else if (isWorthRetrying(result)) {
                if (retries) return
                retries = true
                retryLater {
                    retries = false
                    send()
                }
                return
            } else {
                // The frames after it build on it.
                pending.clear()
                waitsForKeyFrame = true
                requestKeyFrame()
            }
        }
    }

    private fun requestKeyFrame(): Boolean = rate.mayRequestKeyFrame().also { if (it) encoder.requestKeyFrame() }

    companion object {
        private const val MAX_PENDING = 6
    }
}

/** Sends the frames of an audio encoder, of which each is a key frame. When the network is too slow, it skips the oldest ones. */
internal class AudioFrameSender(sink: FrameSink, timebase: Int) {
    private val numbering = FrameNumbering(sink, timebase)
    private val pending = ArrayDeque<EncodedFrame>()

    fun onFrame(frame: EncodedFrame) {
        pending += frame
        if (pending.size > MAX_PENDING) pending.removeFirst()
        while (pending.isNotEmpty() && !isWorthRetrying(numbering.enqueue(pending.first()))) pending.removeFirst()
    }

    companion object {
        /** A fifth of a second. */
        private const val MAX_PENDING = 10
    }
}
