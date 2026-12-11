/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.protocol

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** An app that runs on a receiver. */
data class CastReceiverApp(
    val appId: String,
    /** The id of the app that senders know, when the app that runs is e.g. an Android TV app that stands in for it. */
    val universalAppId: String?,
    val sessionId: String,
    val transportId: String,
    val displayName: String?,
    val statusText: String?,
    val iconUrl: String?,
    val appType: String?,
    val namespaces: List<String>,
    val senderApps: List<SenderApp>,
    val senderConnected: Boolean?,
    val launchedFromCloud: Boolean?,
    val isIdleScreen: Boolean
) {
    data class SenderApp(val platform: Int, val packageName: String?, val url: String?)

    /** The id senders know the app by. */
    val publicAppId: String
        get() = universalAppId ?: appId

    fun matches(applicationId: String): Boolean = applicationId == appId || applicationId == universalAppId

    companion object {
        /** Returns `null` if it is not possible to connect to the app. */
        fun parse(json: JSONObject): CastReceiverApp? {
            val sessionId = json.string("sessionId") ?: return null
            return CastReceiverApp(
                appId = json.string("appId") ?: return null,
                universalAppId = json.string("universalAppId"),
                sessionId = sessionId,
                transportId = json.string("transportId") ?: sessionId,
                displayName = json.string("displayName"),
                statusText = json.string("statusText"),
                iconUrl = json.string("iconUrl"),
                appType = json.string("appType"),
                namespaces = json.optJSONArray("namespaces").objects().mapNotNull { it.string("name") },
                senderApps = json.optJSONArray("senderApps").objects().map {
                    SenderApp(it.optInt("platform", 0), it.string("package"), it.string("url"))
                },
                senderConnected = json.boolean("senderConnected"),
                launchedFromCloud = json.boolean("launchedFromCloud"),
                isIdleScreen = json.optBoolean("isIdleScreen", false)
            )
        }
    }
}

/** The status of a receiver. Values are `null` if the receiver does not report them. */
data class CastReceiverStatus(
    val applications: List<CastReceiverApp> = emptyList(),
    val volumeLevel: Double? = null,
    val isMuted: Boolean? = null,
    val volumeStepInterval: Double? = null,
    val volumeControlType: String? = null,
    val isActiveInput: Boolean? = null,
    val isStandBy: Boolean? = null,
    val lowShelf: EqualizerBand? = null,
    val highShelf: EqualizerBand? = null
) {
    data class EqualizerBand(val frequency: Float, val quality: Float, val gainDb: Float)

    /** The app that is in front. */
    val application: CastReceiverApp?
        get() = applications.firstOrNull()

    val isVolumeFixed: Boolean
        get() = volumeControlType == "fixed"

    companion object {
        /** @param json the `status` object of a `RECEIVER_STATUS` message */
        fun parse(json: JSONObject): CastReceiverStatus {
            val volume = json.optJSONObject("volume")
            val equalizer = json.optJSONObject("userEq")
            return CastReceiverStatus(
                applications = json.optJSONArray("applications").objects().mapNotNull { CastReceiverApp.parse(it) },
                volumeLevel = volume?.number("level"),
                isMuted = volume?.boolean("muted"),
                volumeStepInterval = volume?.number("stepInterval"),
                volumeControlType = volume?.string("controlType"),
                isActiveInput = json.boolean("isActiveInput"),
                isStandBy = json.boolean("isStandBy"),
                lowShelf = equalizer?.optJSONObject("low_shelf")?.let { parseBand(it) },
                highShelf = equalizer?.optJSONObject("high_shelf")?.let { parseBand(it) }
            )
        }

        private fun parseBand(json: JSONObject): EqualizerBand? = json.number("gain_db")?.let { gain ->
            EqualizerBand((json.number("frequency") ?: -1.0).toFloat(), (json.number("quality") ?: -1.0).toFloat(), gain.toFloat())
        }
    }
}

/** The devices of a speaker group. */
data class CastMultizoneStatus(val devices: List<Device>, val isMultichannel: Boolean) {
    data class Device(val deviceId: String, val name: String?, val capabilities: Int, val volumeLevel: Double?, val isMuted: Boolean?)

    companion object {
        /** @param json the `status` object of a `MULTIZONE_STATUS` message */
        fun parse(json: JSONObject): CastMultizoneStatus = CastMultizoneStatus(
            devices = json.optJSONArray("devices").objects().mapNotNull { device ->
                val volume = device.optJSONObject("volume")
                device.string("deviceId")?.let {
                    Device(it, device.string("name"), device.optInt("capabilities", 0), volume?.number("level"), volume?.boolean("muted"))
                }
            },
            isMultichannel = json.optBoolean("isMultichannel", false)
        )
    }
}

/** Returns `null` if this is not a JSON object. */
internal fun parseJsonObject(text: String): JSONObject? = try {
    JSONObject(text)
} catch (e: JSONException) {
    null
} catch (e: StackOverflowError) {
    // The parser is recursive, and there is no limit to how deep JSON may be nested
    null
}

internal fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

/** `null` instead of an empty string, or the string `"null"` that [JSONObject.optString] returns for a JSON null. */
internal fun JSONObject.string(name: String): String? = if (isNull(name)) null else optString(name).takeIf { it.isNotEmpty() }

internal fun JSONObject.boolean(name: String): Boolean? = if (isNull(name)) null else opt(name) as? Boolean

internal fun JSONObject.number(name: String): Double? = if (isNull(name)) null else optDouble(name).takeIf { !it.isNaN() && !it.isInfinite() }
