/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.URI

/** The native client's single TS.43 operation. No caller-supplied URL, app, challenge or operation. */
internal object RcsEntitlement {
    const val PACKAGE = "com.android.messaging"
    private const val APP = "ap2014"
    private const val TARGET = "GetSubscriberInfo"

    fun server(operator: String?, carrierUrl: String?): URI? {
        val url = carrierUrl?.trim()?.takeIf { it.isNotEmpty() } ?: when (operator) {
            // T-Mobile US also serves the Tello line whose Android entitlement URL is empty.
            "310240", "310260" -> "https://ts43.eas3.msg.t-mobile.com/ts43"
            else -> return null
        }
        return runCatching { URI(url) }.getOrNull()?.takeIf {
            it.scheme.equals("https", true) && !it.host.isNullOrBlank() && it.userInfo == null &&
                    it.fragment == null && it.rawQuery == null
        }
    }

    fun acquire(
        sim: Ts43Sim, server: URI, transport: Ts43Transport, vendor: String, model: String, software: String,
    ): String? {
        val carrier = Ts43Transport { request ->
            // The common engine follows 307/308. Keep every step on the selected carrier origin.
            val uri = URI(request.url)
            if (!uri.scheme.equals("https", true) || uri.userInfo != null ||
                !server.host.equals(uri.host, true) || server.port != uri.port
            ) throw IOException("Invalid carrier redirect")
            transport.execute(request)
        }
        val client = Ts43Client(sim, Ts43Server(server.toString(), clientTs43 = "Cyclon"), carrier, "1.0")
        val parameters = Ts43Parameters(
            entitlementVersion = "12.0", terminalVendor = vendor, terminalModel = model,
            terminalSoftwareVersion = software, appName = PACKAGE, appIds = listOf(APP),
            acceptContentType = CONTENT_TYPE_JSON,
        )
        val operation = Ts43Operation("AcquireTemporaryToken", operationTargets = listOf(TARGET))
        return temporaryToken(TemporaryTokenFlow.run(client, parameters, operation).rawResponse)
    }

    // Only the operation's temporary token belongs in the RCC.14 form. Never return TOKEN/token.
    private fun temporaryToken(body: String): String? {
        val app = if (body.trimStart().startsWith("<")) {
            val fields = Ts43ResponseParser.parseXml(body)?.get(listOf("APPLICATION")) ?: return null
            if (fields["AppID"] != APP) return null
            JSONObject(fields)
        } else {
            try {
                JSONObject(body).optJSONObject(APP) ?: return null
            } catch (_: JSONException) {
                return null
            }
        }
        if (app.has("OperationResult") && app.optString("OperationResult") != "1") return null
        if (app.has("OperationTargets") && app.optString("OperationTargets").split(',').none { it.trim() == TARGET }) return null
        return (app.opt("TemporaryToken") as? String)?.takeIf { it.length in 1..8192 && it.all { c -> c in '!'..'~' } }
    }
}
