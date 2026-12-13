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
    const val APP_NAME = "5852281688f5bba8ddab1a5c7a2a3c6b"
    private const val APP = "ap2014"
    private const val TARGET = "GetSubscriberInfo"
    private const val TIMEOUT_SECONDS = 60

    /** Only status information crosses the native boundary. Never forward carrier bodies or request URLs. */
    class Failure(error: TemporaryTokenFailure, val method: String?) : Exception() {
        val statusCode = error.statusCode
        val httpStatus = error.httpStatus
        val stage = error.stage
        val retryAfterSeconds = error.retryAfter.trim().toLongOrNull()?.takeIf { it >= 0 }
    }

    fun server(operator: String?, carrierUrl: String?): URI? {
        val url = carrierUrl?.trim()?.takeIf { it.isNotEmpty() } ?: when (operator) {
            // T-Mobile US & MVNOs (Tello, Mint, Metro) whose Android entitlement URL may be empty.
            "310160", "310200", "310210", "310220", "310230", "310240", "310250",
            "310260", "310270", "310310", "310490", "310580", "310660", "310800" ->
                "https://ts43.eas3.msg.t-mobile.com/ts43"
            else -> return null
        }
        return runCatching { URI(url) }.getOrNull()?.takeIf {
            it.scheme.equals("https", true) && !it.host.isNullOrBlank() && it.userInfo == null &&
                    it.fragment == null && it.rawQuery == null
        }
    }

    fun acquire(
        sim: Ts43Sim,
        server: URI,
        transport: Ts43Transport,
        vendor: String,
        model: String,
        software: String,
        userAgentAppVersion: String = "",
        iccid: String = "",
    ): String? {
        var method: String? = null
        val carrier = Ts43Transport { request ->
            // The common engine follows 307/308. Keep every step on the selected carrier origin.
            val uri = URI(request.url)
            if (!uri.scheme.equals("https", true) || uri.userInfo != null ||
                !server.host.equals(uri.host, true) || server.port != uri.port
            ) throw IOException("Invalid carrier redirect")
            method = request.method
            transport.execute(request)
        }
        // Match Play services' TS.43 wire format (clientTs43="", own GMS version, hashed app_name, ICCID).
        val client = Ts43Client(
            sim,
            Ts43Server(server.toString(), clientTs43 = "", timeoutSeconds = TIMEOUT_SECONDS),
            carrier,
            userAgentAppVersion,
        )
        val parameters = Ts43Parameters(
            entitlementVersion = "12.0", terminalVendor = vendor, terminalModel = model,
            terminalSoftwareVersion = software, appName = APP_NAME, appIds = listOf(APP),
            acceptContentType = CONTENT_TYPE_JSON,
        )
        val operation = Ts43Operation("AcquireTemporaryToken", operationTargets = listOf(TARGET), terminalIccid = iccid)
        return try {
            temporaryToken(TemporaryTokenFlow.run(client, parameters, operation).rawResponse)
        } catch (failure: TemporaryTokenFailure) {
            throw Failure(failure, method)
        }
    }

    // Only the operation's temporary token belongs in the RCC.14 form. Never return TOKEN/token.
    private fun temporaryToken(body: String): String? {
        val app = if (body.trimStart().startsWith("<")) {
            val fields = Ts43ResponseParser.application(body, APP) ?: return null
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
