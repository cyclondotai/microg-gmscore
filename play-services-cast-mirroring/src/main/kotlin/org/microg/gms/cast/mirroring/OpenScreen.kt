/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import android.util.Log
import java.io.Closeable
import java.io.IOException

private const val TAG = "CastMirroring"

/**
 * The native methods in `libcyclon_openscreen.so`, the Cast Streaming sender of Open Screen (see `src/main/cpp`).
 *
 * Sessions and senders are handles, which are negative on failure. Use [OpenScreenSession] instead of calling these.
 */
internal object OpenScreen {
    @JvmStatic external fun initializeNative(): Int
    @JvmStatic external fun shutdownNative()
    @JvmStatic external fun createSenderSessionNative(interfaceName: String, remoteIp: String, udpPort: Int): Int
    @JvmStatic external fun releaseSenderSessionNative(session: Int)
    @JvmStatic external fun createOpenScreenSender(session: Int, senderSsrc: Int, receiverSsrc: Int, timebase: Int, channels: Int, targetDelayMs: Int, aesKey: ByteArray, aesIvMask: ByteArray, payloadType: Int): Int
    @JvmStatic external fun releaseOpenScreenSender(sender: Int)
    @JvmStatic external fun enqueueFrame(sender: Int, frameId: Int, referencedFrameId: Int, rtpTimestamp: Long, referenceTimeMs: Long, isKeyFrame: Boolean, newPlayoutDelayMs: Int, captureBeginMs: Long, captureEndMs: Long, data: ByteArray): Int
    @JvmStatic external fun getNextFrameId(sender: Int): Int
    @JvmStatic external fun getSenderStatsNative(session: Int): ByteArray
    @JvmStatic external fun getEstimatedNetworkBandwidthNative(session: Int): Int
    @JvmStatic external fun getInFlightFrameCount(sender: Int): Int
    @JvmStatic external fun cancelInFlightData(sender: Int)
    @JvmStatic external fun needsKeyFrame(sender: Int): Boolean

    private var users = 0

    /** Whether the library is there for this device's ABI. */
    val isAvailable: Boolean by lazy {
        try {
            System.loadLibrary("cyclon_openscreen")
            true
        } catch (e: UnsatisfiedLinkError) {
            Log.e(TAG, "No Open Screen library, can not mirror", e)
            false
        }
    }

    /** Starts the threads of the library for the first user. */
    @Synchronized
    fun acquire() {
        if (!isAvailable) throw IOException("No Open Screen library")
        if (users == 0 && initializeNative() < 0) throw IOException("Open Screen did not start")
        users++
    }

    /** Stops them again after the last one. */
    @Synchronized
    fun release() {
        if (--users == 0) shutdownNative()
    }
}

/**
 * Sends frames to the UDP port of a receiver. Closing it closes its senders, whose methods then do nothing.
 */
internal class OpenScreenSession(remoteIp: String, udpPort: Int) : MirroringTransport {
    private val handle: Int
    private var closed = false

    init {
        OpenScreen.acquire()
        handle = OpenScreen.createSenderSessionNative("", remoteIp, udpPort)
        if (handle < 0) {
            OpenScreen.release()
            throw IOException("Can not send to port $udpPort")
        }
    }

    override val estimatedBandwidth: Int
        get() = ifOpen(0) { OpenScreen.getEstimatedNetworkBandwidthNative(handle) }

    override fun createSink(stream: MirroringStream, receiverSsrc: Int, offer: MirroringOffer): FrameSink {
        val sender = ifOpen(-1) {
            OpenScreen.createOpenScreenSender(handle, stream.ssrc, receiverSsrc, stream.timebase, stream.channels, stream.targetDelayMs, offer.aesKey, offer.aesIvMask, stream.payloadType)
        }
        if (sender < 0) throw IOException("Can not send ${stream.codecName} to $receiverSsrc")
        return Sender(sender)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        OpenScreen.releaseSenderSessionNative(handle)
        OpenScreen.release()
    }

    @Synchronized
    private fun <T> ifOpen(otherwise: T, block: () -> T): T = if (closed) otherwise else block()

    private inner class Sender(private val sender: Int) : FrameSink {
        override val nextFrameId: Int
            get() = ifOpen(0) { OpenScreen.getNextFrameId(sender) }
        override val needsKeyFrame: Boolean
            get() = ifOpen(false) { OpenScreen.needsKeyFrame(sender) }

        override fun enqueue(frameId: Int, referencedFrameId: Int, rtpTimestamp: Long, referenceTimeMs: Long, isKeyFrame: Boolean, data: ByteArray): Int =
            ifOpen(EnqueueResult.UNKNOWN_SENDER) { OpenScreen.enqueueFrame(sender, frameId, referencedFrameId, rtpTimestamp, referenceTimeMs, isKeyFrame, 0, 0, 0, data) }
    }
}

/** What [FrameSink.enqueue] returns. */
internal object EnqueueResult {
    const val OK = 0
    const val PAYLOAD_TOO_LARGE = 1
    const val REACHED_ID_SPAN_LIMIT = 2
    const val MAX_DURATION_IN_FLIGHT = 3
    const val UNKNOWN_SENDER = 10000
    const val INVALID_FRAME = 10001
}

/** Takes the encoded frames of one stream. */
internal interface FrameSink {
    /** The id the next frame has to have. */
    val nextFrameId: Int

    /** Whether the receiver lost a frame that later ones build on. */
    val needsKeyFrame: Boolean

    /** @return an [EnqueueResult] */
    fun enqueue(frameId: Int, referencedFrameId: Int, rtpTimestamp: Long, referenceTimeMs: Long, isKeyFrame: Boolean, data: ByteArray): Int
}

/** A connection to the UDP port of a receiver. */
internal interface MirroringTransport : Closeable {
    /** In bits per second, 0 if unknown. */
    val estimatedBandwidth: Int

    fun createSink(stream: MirroringStream, receiverSsrc: Int, offer: MirroringOffer): FrameSink
}
