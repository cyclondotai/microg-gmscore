/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.Locale

/**
 * Starts the mirroring app of a receiver and agrees on the streams with it.
 * Its methods block while they send.
 *
 * Only [keepAlive] may run at the same time as another method.
 */
internal class MirroringReceiver(private val channel: CastV2Channel) {
    private class App(val sessionId: String, val transportId: String)

    private var app: App? = null

    /** @throws IOException if the app does not start */
    suspend fun launch(appId: String) {
        send(RECEIVER, NAMESPACE_CONNECTION, connect())
        send(
            RECEIVER, NAMESPACE_RECEIVER, JSONObject().put("type", "LAUNCH").put("requestId", LAUNCH_REQUEST).put("appId", appId)
                .put("language", Locale.getDefault().toLanguageTag()).put("supportedAppTypes", JSONArray().put("WEB").put("ANDROID_TV"))
        )
        // A receiver that asks its owner first, says so and later reports the app without the request.
        var isOwnerAsked = false
        val app = await { message, json ->
            val isReply = json.optInt("requestId") == LAUNCH_REQUEST
            when (json.optString("type").takeIf { message.namespace == NAMESPACE_RECEIVER }) {
                "LAUNCH_STATUS" -> {
                    isOwnerAsked = isOwnerAsked || isReply
                    null
                }
                "RECEIVER_STATUS" -> if (isReply || isOwnerAsked) findApp(json) { it.optString("appId") == appId } else null
                "LAUNCH_ERROR", "INVALID_REQUEST" -> if (isReply) throw MirroringException("The receiver does not start $appId: ${json.opt("reason")}") else null
                else -> null
            }
        }
        this.app = app
        send(app.transportId, NAMESPACE_CONNECTION, connect())
    }

    /** @throws IOException if the app does not accept the offer */
    suspend fun negotiate(offer: MirroringOffer): MirroringAnswer {
        val transportId = checkNotNull(app).transportId
        send(transportId, NAMESPACE_WEBRTC, offer.toJson())
        return await { message, json ->
            val isAnswer = message.namespace == NAMESPACE_WEBRTC && message.source == transportId && json.optString("type") == "ANSWER"
            if (isAnswer && json.optInt("seqNum", offer.sequenceNumber) == offer.sequenceNumber) MirroringAnswer.parse(json, offer) else null
        }
    }

    /**
     * Returns when the app ends, for example because someone cast something else to the receiver.
     *
     * @throws IOException if the connection to the receiver is lost
     */
    suspend fun awaitEnd() {
        try {
            await<Unit> { _, _ -> null }
        } catch (e: AppEndedException) {
            // This is what we waited for.
        }
    }

    /** Ends the app. */
    fun stop() {
        val app = app ?: return
        send(RECEIVER, NAMESPACE_RECEIVER, JSONObject().put("type", "STOP").put("requestId", STOP_REQUEST).put("sessionId", app.sessionId))
    }

    /** Tells the receiver that we are still here. Does not return. */
    suspend fun keepAlive() {
        while (true) {
            delay(PING_INTERVAL_MS)
            send(RECEIVER, NAMESPACE_HEARTBEAT, JSONObject().put("type", "PING"))
        }
    }

    /** Reads messages until [handle] returns a result for one. */
    private suspend fun <T : Any> await(handle: (CastV2Message, JSONObject) -> T?): T {
        while (true) {
            val message = withTimeoutOrNull(SILENCE_LIMIT_MS) { channel.messages.receive() } ?: throw IOException("The receiver is silent")
            val json = try {
                JSONObject(message.payload)
            } catch (e: JSONException) {
                continue
            }
            val type = json.optString("type")
            val app = app
            when {
                message.namespace == NAMESPACE_HEARTBEAT -> if (type == "PING") send(message.source, NAMESPACE_HEARTBEAT, JSONObject().put("type", "PONG"))
                message.namespace == NAMESPACE_CONNECTION -> if (type == "CLOSE" && (message.source == RECEIVER || message.source == app?.transportId)) throw AppEndedException()
                app != null && message.namespace == NAMESPACE_RECEIVER && type == "RECEIVER_STATUS" ->
                    if (findApp(json) { it.optString("sessionId") == app.sessionId } == null) throw AppEndedException()
                else -> handle(message, json)?.let { return it }
            }
        }
    }

    private fun findApp(status: JSONObject, matches: (JSONObject) -> Boolean): App? {
        val apps = status.optJSONObject("status")?.optJSONArray("applications") ?: return null
        val app = (0 until apps.length()).mapNotNull(apps::optJSONObject).find(matches) ?: return null
        val transportId = app.optString("transportId").ifEmpty { return null }
        return App(app.optString("sessionId"), transportId)
    }

    private fun send(destination: String, namespace: String, message: JSONObject) =
        channel.send(CastV2Message(SENDER, destination, namespace, message.toString()))

    private fun connect() = JSONObject().put("type", "CONNECT").put("origin", JSONObject())

    private class AppEndedException : IOException("The receiver ended the mirroring app")

    companion object {
        private const val SENDER = "sender-0"
        private const val RECEIVER = "receiver-0"
        private const val NAMESPACE_CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
        private const val NAMESPACE_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
        private const val NAMESPACE_RECEIVER = "urn:x-cast:com.google.cast.receiver"
        private const val NAMESPACE_WEBRTC = "urn:x-cast:com.google.cast.webrtc"
        private const val LAUNCH_REQUEST = 1
        private const val STOP_REQUEST = 2
        private const val PING_INTERVAL_MS = 5_000L
        private const val SILENCE_LIMIT_MS = 20_000L
    }
}
