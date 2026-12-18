/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.util.Locale

/**
 * The native client's single TS.43 operation (`ap2014` / `AcquireTemporaryToken` / `GetSubscriberInfo`).
 * Per-line MobileConfiguration TS.43 endpoint, realm and version from the authenticated system default-SMS
 * client are validated for HTTPS endpoint trust and take precedence over CarrierConfig and operator fallback;
 * app, operation, target and challenge handling remain fixed here.
 */
internal object RcsEntitlement {
    const val PACKAGE = "com.android.messaging"
    const val APP_NAME = "5852281688f5bba8ddab1a5c7a2a3c6b"
    const val DEFAULT_ENTITLEMENT_VERSION = "12.0"
    private const val APP = "ap2014"
    private const val TARGET = "GetSubscriberInfo"
    private const val TIMEOUT_SECONDS = 60

    /** Resolved per-line TS.43 request target and parameters. */
    data class Ts43Config(
        val server: URI,
        val eapAkaRealm: String = DEFAULT_EAP_AKA_REALM,
        val entitlementVersion: String = DEFAULT_ENTITLEMENT_VERSION,
    )

    /** Only status information crosses the native boundary. Never forward carrier bodies or request URLs. */
    class Failure(error: TemporaryTokenFailure, val method: String?) : Exception() {
        val statusCode = error.statusCode
        val httpStatus = error.httpStatus
        val stage = error.stage
        val retryAfterSeconds = error.retryAfter.trim().toLongOrNull()?.takeIf { it >= 0 }
    }

    /**
     * Resolves the TS.43 entitlement server URL with precedence:
     * 1. Per-line MobileConfiguration field 56 ([mobileConfigUrl])
     * 2. CarrierConfig (`KEY_ENTITLEMENT_SERVER_URL_STRING`, [carrierUrl])
     * 3. Built-in operator fallback (T-Mobile US / MVNOs whose Android entitlement URL may be empty)
     *
     * Fails closed (`null`) if the selected higher-precedence URL fails HTTPS endpoint trust validation.
     */
    @JvmOverloads
    fun server(operator: String?, carrierUrl: String?, mobileConfigUrl: String? = null): URI? {
        val rawUrl = when {
            !mobileConfigUrl.isNullOrBlank() -> mobileConfigUrl.trim()
            !carrierUrl.isNullOrBlank() -> carrierUrl.trim()
            else -> fallbackServerUrl(operator) ?: return null
        }
        return validateServerUrl(rawUrl)
    }

    /** Resolves the per-line TS.43 endpoint, EAP-AKA realm (field 57), and entitlement version (field 58). */
    @JvmOverloads
    fun resolveConfig(
        operator: String?,
        carrierUrl: String?,
        mobileConfigUrl: String? = null,
        mobileConfigRealm: String? = null,
        mobileConfigVersion: String? = null,
    ): Ts43Config? {
        val resolvedServer = server(operator, carrierUrl, mobileConfigUrl) ?: return null
        val resolvedRealm = validateRealm(mobileConfigRealm) ?: return null
        val resolvedVersion = validateEntitlementVersion(mobileConfigVersion) ?: return null
        return Ts43Config(
            server = resolvedServer,
            eapAkaRealm = resolvedRealm,
            entitlementVersion = resolvedVersion,
        )
    }

    private fun fallbackServerUrl(operator: String?): String? = when (operator) {
        // T-Mobile US & MVNOs (Tello, Mint, Metro) whose Android entitlement URL may be empty.
        "310160", "310200", "310210", "310220", "310230", "310240", "310250",
        "310260", "310270", "310310", "310490", "310580", "310660", "310800" ->
            "https://ts43.eas3.msg.t-mobile.com/ts43"
        else -> null
    }

    internal fun validateServerUrl(raw: String): URI? {
        if (raw.isEmpty() || raw.length > 2048) return null
        if (raw.any { it.isWhitespace() || it.code < 0x21 || it.code > 0x7E }) return null
        if ('{' in raw || '}' in raw || "%s" in raw) return null
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", true)) return null
        if (uri.userInfo != null || uri.fragment != null || uri.rawQuery != null) return null
        if (uri.port != -1 && uri.port != 443) return null
        val rawAuthority = uri.rawAuthority.orEmpty()
        if ('[' in rawAuthority || ']' in rawAuthority) return null
        val host = uri.host?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() } ?: return null
        if (host == "localhost" || host.endsWith(".localhost") ||
            host.endsWith(".local") || host.endsWith(".home.arpa")
        ) return null
        val labels = host.split('.')
        if (labels.size < 2 || labels.any { lbl ->
                lbl.isEmpty() || lbl.length > 63 || lbl.startsWith('-') || lbl.endsWith('-') ||
                    lbl.any { c -> c !in 'a'..'z' && c !in '0'..'9' && c != '-' }
            }
        ) return null
        if (labels.last().all { it in '0'..'9' }) return null
        val rawPath = uri.rawPath.orEmpty()
        if ('\\' in rawPath || rawPath.contains("%5c", ignoreCase = true) ||
            rawPath.split('/').any { seg ->
                seg == ".." || seg.equals("%2e%2e", ignoreCase = true) ||
                    seg.equals(".%2e", ignoreCase = true) || seg.equals("%2e.", ignoreCase = true)
            }
        ) return null
        return runCatching { URI("https://$host$rawPath") }.getOrNull()
    }

    internal fun validateRealm(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return DEFAULT_EAP_AKA_REALM
        if (text.length > 253) return null
        val lower = text.lowercase(Locale.US)
        val labels = lower.split('.')
        if (labels.isEmpty() || labels.any { lbl ->
                lbl.isEmpty() || lbl.length > 63 || lbl.startsWith('-') || lbl.endsWith('-') ||
                    lbl.any { c -> c !in 'a'..'z' && c !in '0'..'9' && c != '-' }
            }
        ) return null
        return lower
    }

    internal fun validateEntitlementVersion(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return DEFAULT_ENTITLEMENT_VERSION
        if (text.length > 16) return null
        val parts = text.split('.')
        if (parts.size !in 1..3 || parts.any { p -> p.isEmpty() || p.length > 3 || p.any { it !in '0'..'9' } }) {
            return null
        }
        return text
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
        eapAkaRealm: String = DEFAULT_EAP_AKA_REALM,
        entitlementVersion: String = DEFAULT_ENTITLEMENT_VERSION,
        gid1: String = "",
    ): String? {
        val resolvedRealm = validateRealm(eapAkaRealm)
            ?: throw IllegalArgumentException("Invalid TS.43 EAP-AKA realm")
        val resolvedVersion = validateEntitlementVersion(entitlementVersion)
            ?: throw IllegalArgumentException("Invalid TS.43 entitlement version")
        val expectedPort = if (server.port == -1) 443 else server.port
        var method: String? = null
        val carrier = Ts43Transport { request ->
            // The common engine follows 307/308. Keep every step on the selected carrier origin.
            val uri = URI(request.url)
            val actualPort = if (uri.port == -1) 443 else uri.port
            if (!uri.scheme.equals("https", true) || uri.userInfo != null ||
                !server.host.equals(uri.host, true) || expectedPort != actualPort
            ) throw IOException("Invalid carrier redirect")
            method = request.method
            transport.execute(request)
        }
        // Match Play services' TS.43 wire format (clientTs43="", own GMS version, hashed app_name, ICCID).
        val client = Ts43Client(
            sim,
            Ts43Server(
                server.toString(),
                clientTs43 = "",
                timeoutSeconds = TIMEOUT_SECONDS,
                eapAkaRealm = resolvedRealm,
            ),
            carrier,
            userAgentAppVersion,
        )
        val parameters = Ts43Parameters(
            entitlementVersion = resolvedVersion, terminalVendor = vendor, terminalModel = model,
            terminalSoftwareVersion = software, appName = APP_NAME, appIds = listOf(APP),
            acceptContentType = CONTENT_TYPE_JSON, gid1 = gid1,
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
