/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import com.google.android.gms.cast.CastDevice
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.security.SecureRandom

/** The receiver does not do what mirroring needs. */
internal class MirroringException(message: String) : IOException(message)

/** The receiver app for mirroring the screen. */
internal const val MIRRORING_APP_ID = "674A0243"

/** The receiver app for devices that only have a speaker. */
internal const val AUDIO_MIRRORING_APP_ID = "8E6C866D"

/** Whether the device has a screen to mirror to, not just a speaker. */
internal fun CastDevice.canMirrorVideo() = hasCapability(CastDevice.CAPABILITY_VIDEO_OUT) || !hasCapability(CastDevice.CAPABILITY_AUDIO_OUT)

/** A stream that the sender offers to the receiver. */
internal sealed class MirroringStream(
    val type: String,
    val codecName: String,
    val ssrc: Int,
    val payloadType: Int,
    /** RTP timestamps per second. */
    val timebase: Int,
    val channels: Int,
    /** The time from the capture of a frame to its playout. */
    val targetDelayMs: Int,
) {
    class Audio(targetDelayMs: Int) : MirroringStream("audio_source", "aac", 1, 127, SAMPLE_RATE, CHANNELS, targetDelayMs)
    class Video(targetDelayMs: Int) : MirroringStream("video_source", "h264", 11, 96, 90000, 1, targetDelayMs)

    fun toJson(index: Int, aesKey: String, aesIvMask: String): JSONObject = JSONObject()
        .put("index", index)
        .put("type", type)
        .put("codecName", codecName)
        .put("ssrc", ssrc)
        .put("rtpPayloadType", payloadType)
        .put("rtpProfile", "cast")
        .put("rtpExtensions", JSONArray().put("adaptive_playout_delay"))
        .put("receiverRtcpEventLog", true)
        .put("targetDelay", targetDelayMs)
        .put("storeTime", targetDelayMs)
        .put("timeBase", "1/$timebase")
        .put("errorRecoveryMode", "castv2")
        .apply {
            when (this@MirroringStream) {
                is Audio -> put("channels", CHANNELS).put("bitRate", BIT_RATE).put("sampleRate", SAMPLE_RATE)
                is Video -> put("profile", "main").put("level", "4").put("maxBitRate", MAX_BIT_RATE).put("maxFrameRate", "60000/1001")
                    .put("resolutions", JSONArray().put(JSONObject().put("height", HEIGHT).put("width", WIDTH))).put("intraRefreshEnable", false)
            }
        }
        .put("aesKey", aesKey)
        .put("aesIvMask", aesIvMask)

    companion object {
        const val SAMPLE_RATE = 48000
        const val CHANNELS = 2
        const val BIT_RATE = 128_000

        const val WIDTH = 1280
        const val HEIGHT = 720
        const val MAX_FRAME_RATE = 60000f / 1001
        const val MAX_BIT_RATE = 6_000_000
    }
}

/**
 * The streams a sender offers and the key it encrypts them with. The offer goes over the authenticated connection to the
 * receiver, the streams over UDP.
 */
internal class MirroringOffer(val streams: List<MirroringStream>, val aesKey: ByteArray, val aesIvMask: ByteArray, val sequenceNumber: Int = 1) {
    val hasVideo get() = streams.any { it is MirroringStream.Video }
    val appId get() = if (hasVideo) MIRRORING_APP_ID else AUDIO_MIRRORING_APP_ID

    fun toJson(): JSONObject {
        val offers = JSONArray()
        streams.forEachIndexed { index, stream -> offers.put(stream.toJson(index, hex(aesKey), hex(aesIvMask))) }
        return JSONObject()
            .put("type", "OFFER")
            .put("seqNum", sequenceNumber)
            .put("offer", JSONObject().put("udpPort", 2346).put("castMode", "mirroring").put("supportedStreams", offers))
    }

    companion object {
        private const val DELAY_MS = 100
        private const val AUDIO_ONLY_DELAY_MS = 600

        /** An offer with a new key. */
        fun create(video: Boolean): MirroringOffer {
            val random = SecureRandom()
            val streams = if (video) listOf(MirroringStream.Audio(DELAY_MS), MirroringStream.Video(DELAY_MS)) else listOf(MirroringStream.Audio(AUDIO_ONLY_DELAY_MS))
            return MirroringOffer(streams, ByteArray(16).also(random::nextBytes), ByteArray(16).also(random::nextBytes))
        }

        private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    }
}

/** Which streams of an offer the receiver takes, and where. */
internal class MirroringAnswer(val udpPort: Int, private val receiverSsrcs: Map<MirroringStream, Int>) {
    /** The SSRC the receiver gave to a stream. `null` if it does not want the stream. */
    fun receiverSsrc(stream: MirroringStream): Int? = receiverSsrcs[stream]

    companion object {
        /** @throws MirroringException if the receiver rejects the offer or sends a malformed answer */
        fun parse(message: JSONObject, offer: MirroringOffer): MirroringAnswer {
            val answer = message.optJSONObject("answer")
            if (message.optString("result") == "error" || answer == null) {
                val error = message.optJSONObject("error")
                throw MirroringException("The receiver rejects the offer: ${error?.opt("code")} ${error?.opt("description")}")
            }
            try {
                val udpPort = answer.getInt("udpPort")
                if (udpPort !in 1..65535) throw MirroringException("The answer has port $udpPort")
                val indexes = answer.getJSONArray("sendIndexes")
                val ssrcs = answer.getJSONArray("ssrcs")
                if (indexes.length() != ssrcs.length()) throw MirroringException("The answer has ${indexes.length()} streams but ${ssrcs.length()} SSRCs")
                val receiverSsrcs = mutableMapOf<MirroringStream, Int>()
                for (i in 0 until indexes.length()) {
                    // An SSRC has 32 bits without a sign.
                    offer.streams.getOrNull(indexes.getInt(i))?.let { receiverSsrcs[it] = ssrcs.getLong(i).toInt() }
                }
                if (receiverSsrcs.isEmpty()) throw MirroringException("The receiver takes none of the streams")
                return MirroringAnswer(udpPort, receiverSsrcs)
            } catch (e: JSONException) {
                throw MirroringException("Malformed answer: ${e.message}")
            }
        }
    }
}
