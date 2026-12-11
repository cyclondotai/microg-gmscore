/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import com.google.android.gms.cast.CastDevice
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import java.net.InetAddress

internal fun testDevice(id: String = "tv", capabilities: Int = CastDevice.CAPABILITY_VIDEO_OUT or CastDevice.CAPABILITY_AUDIO_OUT, port: Int = 8009) =
    CastDevice(id, "service-$id", InetAddress.getByName("127.0.0.1"), port, "5", "Name of $id", "Model of $id", null, 0, capabilities)

/** A receiver that reacts to messages. */
internal class FakeChannel(private val respond: FakeChannel.(CastV2Message, JSONObject) -> Unit) : CastV2Channel {
    override val messages = Channel<CastV2Message>(Channel.UNLIMITED)
    val sent = mutableListOf<CastV2Message>()
    val sentTypes get() = sent.map { JSONObject(it.payload).getString("type") }
    var isClosed = false

    override fun send(message: CastV2Message) {
        sent += message
        respond(message, JSONObject(message.payload))
    }

    fun receive(namespace: String, payload: String, source: String = "receiver-0") {
        messages.trySend(CastV2Message(source, "sender-0", "urn:x-cast:com.google.cast.$namespace", payload))
    }

    override fun close() {
        isClosed = true
    }

    companion object {
        fun status(sessionId: String = "session", appId: String = MIRRORING_APP_ID, requestId: Int = 0) =
            """{"type":"RECEIVER_STATUS","requestId":$requestId,"status":{"applications":[{"appId":"$appId","sessionId":"$sessionId","transportId":"transport"}]}}"""

        const val ANSWER = """{"type":"ANSWER","seqNum":1,"result":"ok","answer":{"udpPort":2344,"sendIndexes":[0,1],"ssrcs":[2,12]}}"""

        /** One that does what it should. */
        fun willing() = FakeChannel { _, json ->
            when (json.getString("type")) {
                "LAUNCH" -> receive("receiver", status(appId = json.getString("appId"), requestId = json.getInt("requestId")))
                "OFFER" -> receive("webrtc", ANSWER, "transport")
            }
        }
    }
}

/** Accepts frames, unless told otherwise. */
internal class FakeSink : FrameSink {
    class Sent(val id: Int, val referencedId: Int, val rtpTimestamp: Long, val referenceTimeMs: Long, val isKeyFrame: Boolean, val data: ByteArray)

    val sent = mutableListOf<Sent>()
    var result: (ByteArray) -> Int = { EnqueueResult.OK }
    override var needsKeyFrame = false
    override val nextFrameId get() = sent.size

    override fun enqueue(frameId: Int, referencedFrameId: Int, rtpTimestamp: Long, referenceTimeMs: Long, isKeyFrame: Boolean, data: ByteArray): Int =
        result(data).also { if (it == EnqueueResult.OK) sent += Sent(frameId, referencedFrameId, rtpTimestamp, referenceTimeMs, isKeyFrame, data) }
}
