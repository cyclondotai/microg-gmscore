/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
import android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.util.Log
import android.view.Surface
import java.io.Closeable
import java.nio.ByteBuffer

private const val TAG = "CastMirroring"

/**
 * Encodes what is drawn on a surface.
 *
 * @param handler for the thread that [onFrame] and [onError] are called on
 */
internal class MirroringVideoEncoder(
    handler: Handler,
    private val onFrame: (EncodedFrame) -> Unit,
    private val onError: (Exception) -> Unit,
) : VideoFrameSender.Encoder, Closeable {
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    private var parameterSets: ByteArray? = null

    /** What is drawn here is encoded. */
    val surface: Surface

    init {
        try {
            val format = format()
            try {
                codec.setCallback(Callback(), handler)
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "The encoder does not repeat the parameter sets", e)
                codec.reset()
                codec.setCallback(Callback(), handler)
                format.removeKey(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES)
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            surface = codec.createInputSurface()
        } catch (e: Exception) {
            codec.release()
            throw e
        }
    }

    fun start() = codec.start()

    override fun requestKeyFrame() = set(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)

    override fun setBitRate(bitRate: Int) = set(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitRate)

    private fun set(key: String, value: Int) {
        try {
            codec.setParameters(Bundle().apply { putInt(key, value) })
        } catch (e: IllegalStateException) {
            Log.w(TAG, "The encoder does not take $key", e)
        }
    }

    override fun close() {
        codec.release()
        surface.release()
    }

    private inner class Callback : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            try {
                val data = codec.getOutputBuffer(index)?.bytes(info) ?: return
                codec.releaseOutputBuffer(index, false)
                val isKeyFrame = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                val parameterSets = parameterSets
                when {
                    info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 -> this@MirroringVideoEncoder.parameterSets = data
                    data.isEmpty() -> Unit
                    // The receiver needs them with each key frame, as it can start with any.
                    isKeyFrame && parameterSets != null && !hasParameterSets(data) -> onFrame(EncodedFrame(parameterSets + data, info.presentationTimeUs, true))
                    else -> onFrame(EncodedFrame(data, info.presentationTimeUs, isKeyFrame))
                }
            } catch (e: IllegalStateException) {
                onError(e)
            }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) = this@MirroringVideoEncoder.onError(e)

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) = Unit
    }

    companion object {
        fun format(): MediaFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, MirroringStream.WIDTH, MirroringStream.HEIGHT).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, MirroringStream.MAX_BIT_RATE)
            setInteger(MediaFormat.KEY_BITRATE_MODE, BITRATE_MODE_CBR)
            setInteger(MediaFormat.KEY_FRAME_RATE, MirroringStream.MAX_FRAME_RATE.toInt())
            setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, MirroringStream.MAX_FRAME_RATE)
            // Key frames are only needed when the receiver asks for one.
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 60)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            // While the screen does not change, in microseconds.
            setInteger(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 70_000)
            setInteger(MediaFormat.KEY_MAX_PTS_GAP_TO_ENCODER, 33_333)
            setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
        }
    }
}

internal fun ByteBuffer.bytes(info: MediaCodec.BufferInfo): ByteArray {
    position(info.offset)
    limit(info.offset + info.size)
    return ByteArray(info.size).also { get(it) }
}

/** Whether an H.264 access unit has a sequence parameter set (NAL unit type 7). */
internal fun hasParameterSets(data: ByteArray): Boolean {
    for (i in 0 until data.size - 3) {
        if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1 && data[i + 3].toInt() and 0x1f == 7) return true
    }
    return false
}
