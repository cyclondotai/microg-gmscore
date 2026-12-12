/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import com.google.android.gms.cast.CastDevice
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class MirroringOfferAnswerTest {
    private val key = ByteArray(16) { it.toByte() }
    private val ivMask = ByteArray(16) { (0xf0 + it).toByte() }
    private val keys = """"aesKey":"000102030405060708090a0b0c0d0e0f","aesIvMask":"f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff""""

    private fun audio(delay: Int) = """{"index":0,"type":"audio_source","codecName":"aac","ssrc":1,"rtpPayloadType":127,"rtpProfile":"cast","rtpExtensions":["adaptive_playout_delay"],"receiverRtcpEventLog":true,"targetDelay":$delay,"storeTime":$delay,"timeBase":"1/48000","errorRecoveryMode":"castv2","channels":2,"bitRate":128000,"sampleRate":48000,$keys}"""
    private val video = """{"index":1,"type":"video_source","codecName":"h264","ssrc":11,"rtpPayloadType":96,"rtpProfile":"cast","rtpExtensions":["adaptive_playout_delay"],"receiverRtcpEventLog":true,"targetDelay":100,"storeTime":100,"timeBase":"1/90000","errorRecoveryMode":"castv2","profile":"main","level":"4","maxBitRate":6000000,"maxFrameRate":"60000/1001","resolutions":[{"height":720,"width":1280}],"intraRefreshEnable":false,$keys}"""
    private fun offer(streams: String) = """{"type":"OFFER","seqNum":1,"offer":{"udpPort":2346,"castMode":"mirroring","supportedStreams":[$streams]}}"""

    private fun withTestKeys(offer: MirroringOffer) = MirroringOffer(offer.streams, key, ivMask)

    /** [JSONObject] escapes slashes. */
    private fun text(json: JSONObject) = json.toString().replace("\\/", "/")

    @Test
    fun offersSoundAndPicture() {
        val offer = withTestKeys(MirroringOffer.create(video = true))
        assertEquals("674A0243", offer.appId)
        assertEquals(offer(audio(100) + "," + video), text(offer.toJson()))
    }

    @Test
    fun offersSoundToSpeaker() {
        val offer = withTestKeys(MirroringOffer.create(video = false))
        assertEquals("8E6C866D", offer.appId)
        assertEquals(offer(audio(600)), text(offer.toJson()))
    }

    @Test
    fun eachOfferHasANewKey() {
        val offers = List(2) { MirroringOffer.create(video = true) }
        val keys = offers.flatMap { listOf(it.aesKey, it.aesIvMask) }
        assertTrue(keys.all { it.size == 16 })
        assertEquals(4, keys.map { it.toList() }.toSet().size)
    }

    @Test
    fun onlySpeakersGetNoPicture() {
        assertTrue(testDevice(capabilities = CastDevice.CAPABILITY_VIDEO_OUT or CastDevice.CAPABILITY_AUDIO_OUT).canMirrorVideo())
        assertFalse(testDevice(capabilities = CastDevice.CAPABILITY_AUDIO_OUT).canMirrorVideo())
        assertTrue(testDevice(capabilities = 0).canMirrorVideo())
    }

    private val offer = MirroringOffer.create(video = true)
    private val audioStream = offer.streams[0]
    private val videoStream = offer.streams[1]

    private fun parse(json: String) = MirroringAnswer.parse(JSONObject(json), offer)
    private fun answer(sendIndexes: String, ssrcs: String) = """{"answer":{"sendIndexes":$sendIndexes,"ssrcs":$ssrcs,"udpPort":2344},"result":"ok","seqNum":1,"type":"ANSWER"}"""

    @Test
    fun readsMinimalAnswer() {
        val answer = parse(answer("[0,1]", "[2,12]"))
        assertEquals(2344, answer.udpPort)
        assertEquals(2, answer.receiverSsrc(audioStream))
        assertEquals(12, answer.receiverSsrc(videoStream))
    }

    @Test
    fun readsAnswerWithOptionalFields() {
        val answer = parse(
            """{"answer":{"castMode":"mirroring","constraints":{"audio":{"maxBitRate":320000,"maxChannels":2,"maxSampleRate":48000}},
                "display":{"aspectRatio":"16:9","dimensions":{"frameRate":"60","height":1080,"width":1920},"scaling":"sender"},
                "receiverGetStatus":true,"receiverRtcpEventLog":[0,1],"rtpExtensions":[["adaptive_playout_delay"],["adaptive_playout_delay"]],
                "sendIndexes":[1,0],"ssrcs":[12,2],"udpPort":51234},"result":"ok","seqNum":1,"sessionId":7,"type":"ANSWER"}"""
        )
        assertEquals(51234, answer.udpPort)
        assertEquals(2, answer.receiverSsrc(audioStream))
        assertEquals(12, answer.receiverSsrc(videoStream))
    }

    @Test
    fun receiverMayTakeOneStream() {
        val answer = parse(answer("[1]", "[12]"))
        assertNull(answer.receiverSsrc(audioStream))
        assertEquals(12, answer.receiverSsrc(videoStream))
    }

    @Test
    fun ignoresStreamsItDidNotOffer() {
        assertEquals(12, parse(answer("[5,-1,1]", "[3,4,12]")).receiverSsrc(videoStream))
    }

    @Test
    fun ssrcHasNoSign() {
        assertEquals(0xfffffffe.toInt(), parse(answer("[0]", "[4294967294]")).receiverSsrc(audioStream))
    }

    @Test
    fun saysWhyReceiverRejects() {
        val e = assertThrows(MirroringException::class.java) {
            parse("""{"error":{"code":103,"description":"Unsupported codec"},"result":"error","seqNum":1,"type":"ANSWER"}""")
        }
        assertTrue(e.message, e.message!!.contains("103") && e.message!!.contains("Unsupported codec"))
    }

    @Test
    fun rejectsMalformedAnswers() {
        val malformed = listOf(
            """{"result":"ok","seqNum":1,"type":"ANSWER"}""",
            """{"result":"error","seqNum":1,"type":"ANSWER"}""",
            """{"answer":{"sendIndexes":[0,1],"ssrcs":[2,12]},"result":"ok","seqNum":1,"type":"ANSWER"}""",
            """{"answer":{"sendIndexes":[0,1],"ssrcs":[2,12],"udpPort":0},"result":"ok","seqNum":1,"type":"ANSWER"}""",
            """{"answer":{"sendIndexes":[0,1],"ssrcs":[2,12],"udpPort":65536},"result":"ok","seqNum":1,"type":"ANSWER"}""",
            """{"answer":{"ssrcs":[2,12],"udpPort":2344},"result":"ok","seqNum":1,"type":"ANSWER"}""",
            answer("[0,1]", "[2]"),
            answer("[\"x\"]", "[2]"),
            answer("[]", "[]"),
            answer("[9]", "[2]"),
        )
        for (json in malformed) assertThrows(json, MirroringException::class.java) { parse(json) }
    }
}
