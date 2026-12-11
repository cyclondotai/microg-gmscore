/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecProfileLevel.AACObjectLC
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Process
import java.io.Closeable
import java.io.IOException
import kotlin.concurrent.thread
import kotlin.math.abs

private const val SAMPLE_RATE = MirroringStream.SAMPLE_RATE
private const val CHANNELS = MirroringStream.CHANNELS

/** The samples per channel in a frame of AAC. */
private const val SAMPLES_PER_FRAME = 1024

/**
 * Takes the sound that apps play, which is silent on this device meanwhile, and encodes it.
 *
 * @param onFrame called on an own thread, as is [onError]
 */
internal class MirroringAudioCapture(private val onFrame: (EncodedFrame) -> Unit, private val onError: (Exception) -> Unit) : Closeable {
    private val record = createRecord()
    private val codec = try {
        createCodec()
    } catch (e: Exception) {
        record.release()
        throw e
    }
    private val clock = AudioClock(SAMPLE_RATE)

    @Volatile
    private var isRunning = true
    private val thread = thread(name = "CastMirroringAudio") { run() }

    private fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        try {
            codec.start()
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IOException("Can not record the sound of apps")
            val pcm = ByteArray(SAMPLES_PER_FRAME * CHANNELS * 2)
            while (isRunning) {
                val size = record.read(pcm, 0, pcm.size)
                if (size < 0) throw IOException("Recording failed: $size")
                val ptsUs = clock.next(size / (CHANNELS * 2), System.nanoTime() / 1000)
                val index = dequeueInput() ?: break
                codec.getInputBuffer(index)!!.put(pcm, 0, size)
                codec.queueInputBuffer(index, 0, size, ptsUs, 0)
                sendFrames()
            }
        } catch (e: Exception) {
            if (isRunning) onError(e)
        } finally {
            record.release()
            codec.release()
        }
    }

    private fun dequeueInput(): Int? {
        while (isRunning) {
            val index = codec.dequeueInputBuffer(10_000)
            if (index >= 0) return index
            sendFrames()
        }
        return null
    }

    private fun sendFrames() {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 0)
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return
            if (index < 0) continue
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                val frame = codec.getOutputBuffer(index)!!.bytes(info)
                onFrame(EncodedFrame(adtsHeader(frame.size) + frame, info.presentationTimeUs, true, clock.captureTimeMs(info.presentationTimeUs)))
            }
            codec.releaseOutputBuffer(index, false)
        }
    }

    override fun close() {
        isRunning = false
        runCatching { record.stop() }
        if (Thread.currentThread() != thread) thread.join(2000)
    }

    companion object {
        // Recording what apps play takes CAPTURE_AUDIO_OUTPUT instead of RECORD_AUDIO.
        @SuppressLint("MissingPermission")
        private fun createRecord(): AudioRecord {
            val channels = AudioFormat.CHANNEL_IN_STEREO
            val encoding = AudioFormat.ENCODING_PCM_16BIT
            val size = 2 * AudioRecord.getMinBufferSize(SAMPLE_RATE, channels, encoding)
            val record = AudioRecord(MediaRecorder.AudioSource.REMOTE_SUBMIX, SAMPLE_RATE, channels, encoding, size)
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                throw IOException("Can not record the sound of apps")
            }
            return record
        }

        private fun createCodec(): MediaCodec {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNELS)
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, AACObjectLC)
            format.setInteger(MediaFormat.KEY_BIT_RATE, MirroringStream.BIT_RATE)
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            try {
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (e: Exception) {
                codec.release()
                throw e
            }
            return codec
        }
    }
}

/**
 * Says when samples were captured.
 *
 * Samples play one after the other, so the time they play at is a count of samples. The time they were captured at follows
 * the clock of the device, which other streams use too, and the two clocks slowly drift apart. They only meet again after a
 * gap in the recording.
 */
internal class AudioClock(private val sampleRate: Int) {
    private var startUs = 0L
    private var samples = 0L
    private var isRunning = false

    @Volatile
    private var driftUs = 0.0

    /**
     * Counts samples that were just captured.
     *
     * @param nowUs the time after the last one
     * @return when the first one plays
     */
    fun next(count: Int, nowUs: Long): Long {
        val durationUs = count * 1_000_000L / sampleRate
        val errorUs = nowUs - durationUs - playTimeUs()
        if (!isRunning || abs(errorUs) > MAX_ERROR_US) {
            isRunning = true
            startUs = nowUs - durationUs
            samples = 0
            driftUs = 0.0
        } else {
            driftUs += (errorUs - driftUs) / SMOOTHING
        }
        return playTimeUs().also { samples += count }
    }

    /** When the sample that plays at [ptsUs] was captured. */
    fun captureTimeMs(ptsUs: Long): Long = (ptsUs + driftUs.toLong()) / 1000

    private fun playTimeUs() = startUs + samples * 1_000_000 / sampleRate

    companion object {
        private const val MAX_ERROR_US = 200_000
        private const val SMOOTHING = 64
    }
}

/** The ADTS header of a frame of AAC-LC (48 kHz, stereo). */
internal fun adtsHeader(frameSize: Int): ByteArray {
    val profile = AACObjectLC - 1
    val frequency = 3 // 48 kHz
    val size = frameSize + 7
    return byteArrayOf(
        0xff.toByte(),
        0xf1.toByte(), // MPEG-4, without checksum
        (profile shl 6 or (frequency shl 2) or (CHANNELS shr 2)).toByte(),
        (CHANNELS and 3 shl 6 or (size shr 11)).toByte(),
        (size shr 3).toByte(),
        (size and 7 shl 5 or 0x1f).toByte(),
        0xfc.toByte(),
    )
}
