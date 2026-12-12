/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpCookie
import java.net.URI
import java.util.Base64
import java.util.Locale

const val CONTENT_TYPE_EAP_RELAY_JSON = "application/vnd.gsma.eap-relay.v1.0+json"
const val CONTENT_TYPE_JSON = "application/json"
const val CONTENT_TYPE_XML_CONNECTIVITY = "text/vnd.wap.connectivity-xml"

/** What the TS.43 client needs from the SIM. [TelephonyTs43Sim] answers it with `TelephonyManager`. */
interface Ts43Sim {
    /** The IMSI. Throws [SecurityException] without READ_PRIVILEGED_PHONE_STATE. */
    fun subscriberId(): String?

    /** The SIM's MCC and MNC (`getSimOperator`). */
    fun simOperator(): String?

    /** The IMEI of the SIM's slot, or null when it cannot be read. */
    fun imei(): String?

    /** The SIM's GID1, or null when it cannot be read. */
    fun groupIdLevel1(): String?

    /**
     * USIM EAP-AKA authentication: `getIccAuthentication(APPTYPE_USIM, AUTHTYPE_EAP_AKA, challenge)`, base64 in and out.
     * Throws [SecurityException] without READ_PRIVILEGED_PHONE_STATE.
     */
    fun iccAuthenticate(challenge: String): String?
}

/**
 * A GSMA TS.43 entitlement client for one SIM and one entitlement server: the entitlement configuration request and
 * ODSA operations, authenticated by EAP-AKA relayed over HTTP, by an authentication token, or by a temporary token.
 *
 * Requests send the parameters as a query string, or as a JSON body when [Ts43Server.useHttpPost] is set. Redirects
 * 307 and 308 are followed five times; any status but 200 fails, except that 302 is taken as success with an empty
 * body, as Play services does.
 */
class Ts43Client(
    private val sim: Ts43Sim,
    private val server: Ts43Server,
    private val transport: Ts43Transport,
    /** The version in the `User-Agent` after [Ts43Server.clientTs43]: Play services sends its own version name. */
    private val userAgentAppVersion: String,
    private val languageTag: String = Locale.getDefault().toLanguageTag(),
) {
    /** The entitlement configuration request for [Ts43Parameters.appIds]. */
    fun queryEntitlementStatus(parameters: Ts43Parameters): Ts43HttpResponse = exchange(parameters, null)

    /** An ODSA operation such as `AcquireTemporaryToken`. */
    fun performOdsaOperation(parameters: Ts43Parameters, operation: Ts43Operation): Ts43HttpResponse = exchange(parameters, operation)

    private fun exchange(parameters: Ts43Parameters, operation: Ts43Operation?): Ts43HttpResponse {
        val fullAuthentication = parameters.authenticationToken.isEmpty() && parameters.temporaryToken.isEmpty()
        val identity = if (fullAuthentication) EapAka.identity(imsi(), sim.simOperator().orEmpty(), server.eapAkaRealm) else null
        val query = authenticationParameters(parameters, identity) + entitlementParameters(parameters) +
                operation?.let(::operationParameters).orEmpty()
        if (identity == null) return send(firstRequest(query, parameters, parameters.acceptContentType))
        val first = send(firstRequest(query, parameters, CONTENT_TYPE_EAP_RELAY_JSON))
        val challenge = eapRelayPacket(first) ?: throw malformed("Failed to parse EAP-AKA challenge", first)
        return answerChallenges(identity, challenge, cookies(first.setCookies), parameters)
    }

    private fun answerChallenges(identity: String, firstChallenge: String, cookies: List<String>, parameters: Ts43Parameters): Ts43HttpResponse {
        var packet = firstChallenge
        var remainingChallenges = MAX_EXTRA_CHALLENGES
        while (true) {
            val challenge = EapAka.parseChallenge(decodeEapRelayPacket(packet))
            val iccResponse = try {
                sim.iccAuthenticate(EapAka.iccChallenge(challenge))
            } catch (e: SecurityException) {
                throw Ts43Exception(Ts43Error.ICC_AUTHENTICATION_NOT_AVAILABLE, "No permission for SIM authentication", cause = e)
            }
            when (val result = EapAka.parseIccResponse(iccResponse)) {
                is EapAka.IccResult.Success -> {
                    val keys = EapAka.deriveKeys(identity, result.ik, result.ck)
                    EapAka.verifyChallengeMac(challenge, keys.kAut)
                    val accept = listOf(CONTENT_TYPE_EAP_RELAY_JSON, parameters.acceptContentType).filter { it.isNotEmpty() }.joinToString(", ")
                    val response = postEapRelay(EapAka.challengeResponse(challenge.identifier, result.res, keys.kAut), cookies, parameters, accept)
                    // No further challenge: the response is the requested configuration.
                    packet = eapRelayPacket(response) ?: return response
                    if (remainingChallenges-- == 0) {
                        throw Ts43Exception(Ts43Error.EAP_AKA_FAILURE, "Unable to EAP-AKA authenticate", response.code, response.retryAfter, response.body)
                    }
                }
                is EapAka.IccResult.SynchronizationFailure -> {
                    val response = postEapRelay(EapAka.synchronizationFailure(challenge.identifier, result.auts), cookies, parameters, CONTENT_TYPE_EAP_RELAY_JSON)
                    packet = eapRelayPacket(response) ?: throw malformed("Failed to parse EAP-AKA challenge", response)
                    if (remainingChallenges-- == 0) {
                        throw Ts43Exception(Ts43Error.EAP_AKA_SYNCHRONIZATION_FAILURE, "Unable to recover from EAP-AKA synchronization failure",
                            response.code, response.retryAfter, response.body)
                    }
                }
            }
        }
    }

    private fun imsi(): String = try {
        sim.subscriberId()
    } catch (e: SecurityException) {
        throw Ts43Exception(Ts43Error.PHONE_NOT_AVAILABLE, "No permission to read the IMSI", cause = e)
    }.takeUnless { it.isNullOrEmpty() } ?: throw Ts43Exception(Ts43Error.PHONE_NOT_AVAILABLE, "IMSI not available")

    private fun authenticationParameters(parameters: Ts43Parameters, identity: String?): List<Pair<String, String>> = when {
        parameters.authenticationToken.isNotEmpty() -> listOf("IMSI" to imsi(), "token" to parameters.authenticationToken)
        parameters.temporaryToken.isNotEmpty() -> listOf("temporary_token" to parameters.temporaryToken)
        else -> listOf("EAP_ID" to identity!!)
    }

    private fun entitlementParameters(parameters: Ts43Parameters): List<Pair<String, String>> = buildList {
        add("terminal_id" to parameters.terminalId.ifEmpty { optional(sim::imei) })
        // The caller's GID1 at any entitlement version (Google Messages passes its own SIM read, which tells MVNOs
        // apart on a shared entitlement server); the SIM's own only from version 12, as Play services does.
        when {
            parameters.gid1.isNotEmpty() -> add("GID1" to parameters.gid1)
            majorVersion(parameters.entitlementVersion) >= 12 ->
                optional(sim::groupIdLevel1).takeIf { it.isNotEmpty() }?.let { add("GID1" to it) }
        }
        addIfNotEmpty("app_version", parameters.appVersion)
        addIfNotEmpty("app_name", parameters.appName)
        addIfNotEmpty("boost_type", parameters.boostType)
        parameters.appIds.forEach { add("app" to it) }
        add("terminal_vendor" to parameters.terminalVendor.take(4))
        add("terminal_model" to parameters.terminalModel.take(10))
        add("terminal_sw_version" to parameters.terminalSoftwareVersion.take(20))
        add("vers" to parameters.configurationVersion.toString())
        add("entitlement_version" to parameters.entitlementVersion)
    }

    private fun operationParameters(operation: Ts43Operation): List<Pair<String, String>> = buildList {
        add("operation" to operation.operation)
        if (operation.operationType != -1) add("operation_type" to operation.operationType.toString())
        addIfNotEmpty("operation_targets", operation.operationTargets.joinToString(","))
        addIfNotEmpty("companion_terminal_id", operation.companionTerminalId)
        addIfNotEmpty("companion_terminal_vendor", operation.companionTerminalVendor)
        addIfNotEmpty("companion_terminal_model", operation.companionTerminalModel)
        addIfNotEmpty("companion_terminal_sw_version", operation.companionTerminalSoftwareVersion)
        addIfNotEmpty("companion_terminal_friendly_name", operation.companionTerminalFriendlyName)
        addIfNotEmpty("companion_terminal_service", operation.companionTerminalService)
        addIfNotEmpty("companion_terminal_iccid", operation.companionTerminalIccid)
        addIfNotEmpty("companion_terminal_eid", operation.companionTerminalEid)
        addIfNotEmpty("terminal_iccid", operation.terminalIccid)
        addIfNotEmpty("terminal_eid", operation.terminalEid)
        addIfNotEmpty("target_terminal_id", operation.targetTerminalId)
        operation.targetTerminalIds.forEach { addIfNotEmpty("target_terminal_imeis", it) }
        addIfNotEmpty("target_terminal_iccid", operation.targetTerminalIccid)
        addIfNotEmpty("target_terminal_eid", operation.targetTerminalEid)
        addIfNotEmpty("target_terminal_sn", operation.targetTerminalSerialNumber)
        addIfNotEmpty("target_terminal_model", operation.targetTerminalModel)
        addIfNotEmpty("old_terminal_iccid", operation.oldTerminalIccid)
        addIfNotEmpty("old_terminal_id", operation.oldTerminalId)
        addIfNotEmpty("MSG_response", operation.messageResponse)
        addIfNotEmpty("MSG_btn", operation.messageButton)
    }

    private fun firstRequest(query: List<Pair<String, String>>, parameters: Ts43Parameters, accept: String): Ts43HttpRequest =
        if (server.useHttpPost) {
            val body = JSONObject()
            query.groupBy({ it.first }, { it.second }).forEach { (name, values) ->
                body.put(name, values.singleOrNull() ?: values.joinToString(",", "[", "]"))
            }
            Ts43HttpRequest("POST", server.url, headers(parameters, accept) + ("Content-Type" to CONTENT_TYPE_JSON), jsonText(body), timeoutSeconds())
        } else {
            Ts43HttpRequest("GET", withQuery(server.url, query), headers(parameters, accept), null, timeoutSeconds())
        }

    private fun postEapRelay(packet: ByteArray, cookies: List<String>, parameters: Ts43Parameters, accept: String): Ts43HttpResponse {
        val body = JSONObject().put(EAP_RELAY_PACKET, Base64.getEncoder().encodeToString(packet))
        val cookieHeaders = when {
            cookies.isEmpty() -> emptyList()
            server.preflattenCookies -> listOf("Cookie" to cookies.joinToString("; "))
            else -> cookies.map { "Cookie" to it }
        }
        val headers = headers(parameters, accept) + ("Content-Type" to CONTENT_TYPE_EAP_RELAY_JSON) + cookieHeaders
        return send(Ts43HttpRequest("POST", server.url, headers, jsonText(body), timeoutSeconds()))
    }

    private fun headers(parameters: Ts43Parameters, accept: String) = buildList {
        val userAgent = "PRD-TS43 term-${parameters.terminalVendor.take(4)}/${parameters.terminalModel.take(10)} " +
                "${server.clientTs43}/$userAgentAppVersion OS-Android/${parameters.terminalSoftwareVersion.take(20)}"
        add("User-Agent" to userAgent)
        add("Accept-Language" to languageTag)
        if (accept.isNotEmpty()) add("Accept" to accept)
    }

    private fun send(request: Ts43HttpRequest): Ts43HttpResponse {
        var current = request
        for (redirect in 0..MAX_REDIRECTS) {
            val response = try {
                transport.execute(current)
            } catch (e: IOException) {
                throw Ts43Exception(Ts43Error.SERVER_NOT_CONNECTABLE, "Unable to connect to the entitlement server", cause = e)
            }
            when (response.code) {
                HTTP_OK -> return response
                HTTP_FOUND -> return response.copy(body = "")
                HTTP_TEMPORARY_REDIRECT, HTTP_PERMANENT_REDIRECT -> {
                    val location = response.location
                    if (!location.isNullOrEmpty() && redirect < MAX_REDIRECTS) {
                        current = current.copy(url = redirectUrl(current.url, location, request.url))
                        continue
                    }
                }
            }
            throw Ts43Exception(Ts43Error.HTTP_STATUS_NOT_SUCCESS, "Entitlement server answered HTTP ${response.code}",
                response.code, response.retryAfter, response.body)
        }
        throw IllegalStateException("unreachable")
    }

    /** The relayed EAP packet in a JSON response, or null when the response is the requested configuration. */
    private fun eapRelayPacket(response: Ts43HttpResponse): String? {
        val body = response.body.trim()
        val contentType = response.contentType.lowercase(Locale.ROOT)
        val json = when {
            "xml" in contentType || contentType.startsWith("text/vnd.wap.connectivity") -> false
            "json" in contentType -> true
            body.startsWith("{") -> true
            body.startsWith("<") -> false
            else -> throw malformed("Unknown HTTP content type", response)
        }
        if (!json || body.isEmpty()) return null
        return try {
            JSONObject(body).optString(EAP_RELAY_PACKET).takeIf { it.isNotEmpty() }
        } catch (e: JSONException) {
            throw malformed("Failed to parse JSON", response)
        }
    }

    private fun decodeEapRelayPacket(packet: String): ByteArray = try {
        Base64.getMimeDecoder().decode(packet)
    } catch (e: IllegalArgumentException) {
        throw Ts43Exception(Ts43Error.ICC_AUTHENTICATION_NOT_AVAILABLE, "EAP-AKA challenge is not base64", cause = e)
    }

    /**
     * The `Cookie` values for the server's `Set-Cookie` headers, as Play services sends them: the cookie without its
     * domain, path and port, in its own syntax (`name=value`, or `name="value"` for an RFC 2965 cookie, which
     * `HttpCookie` assumes when the header has `Max-Age` or `Version` and no `Expires`).
     */
    private fun cookies(setCookies: List<String>): List<String> = setCookies.flatMap { header ->
        try {
            HttpCookie.parse(header).map { cookie ->
                cookie.domain = null
                cookie.path = null
                cookie.portlist = null
                cookie.toString()
            }
        } catch (e: IllegalArgumentException) {
            emptyList()
        }
    }

    private fun timeoutSeconds() = server.timeoutSeconds.takeIf { it > 0 } ?: DEFAULT_TIMEOUT_SECONDS

    private fun malformed(message: String, response: Ts43HttpResponse) =
        Ts43Exception(Ts43Error.MALFORMED_HTTP_RESPONSE, message, response.code, response.retryAfter, response.body)

    private fun optional(read: () -> String?): String = try {
        read().orEmpty()
    } catch (e: SecurityException) {
        ""
    }

    private fun MutableList<Pair<String, String>>.addIfNotEmpty(name: String, value: String) {
        if (value.isNotEmpty()) add(name to value)
    }

    companion object {
        private const val EAP_RELAY_PACKET = "eap-relay-packet"
        /** Challenges answered after the first before giving up; Play services allows three. */
        private const val MAX_EXTRA_CHALLENGES = 3
        private const val MAX_REDIRECTS = 5
        private const val HTTP_OK = 200
        private const val HTTP_FOUND = 302
        private const val HTTP_TEMPORARY_REDIRECT = 307
        private const val HTTP_PERMANENT_REDIRECT = 308
        private const val URI_UNRESERVED = "_-!.~'()*"

        internal fun majorVersion(version: String) = version.substringBefore('.').trim().toIntOrNull() ?: 0

        internal fun withQuery(url: String, query: List<Pair<String, String>>): String {
            if (query.isEmpty()) return url
            val separator = when {
                '?' !in url -> "?"
                url.endsWith("?") || url.endsWith("&") -> ""
                else -> "&"
            }
            return url + separator + query.joinToString("&") { (name, value) -> "${encode(name)}=${encode(value)}" }
        }

        /** Percent-encodes like `android.net.Uri.encode`: letters, digits and `_-!.~'()*` stay. */
        internal fun encode(value: String): String = buildString {
            for (byte in value.toByteArray(Charsets.UTF_8)) {
                val c = byte.toInt() and 0xFF
                if (c < 0x80 && (c.toChar().isLetterOrDigit() || c.toChar() in URI_UNRESERVED)) {
                    append(c.toChar())
                } else {
                    append('%').append("0123456789ABCDEF"[c shr 4]).append("0123456789ABCDEF"[c and 0xF])
                }
            }
        }

        /** Resolves a redirect and keeps the original request's query when the new location has none. */
        internal fun redirectUrl(current: String, location: String, original: String): String {
            val resolved = try {
                URI(current).resolve(location.trim()).toString()
            } catch (e: Exception) {
                throw Ts43Exception(Ts43Error.SERVER_NOT_CONNECTABLE, "Invalid redirect location", cause = e)
            }
            val originalQuery = original.substringAfter('?', "")
            return if (originalQuery.isNotEmpty() && '?' !in resolved) "$resolved?$originalQuery" else resolved
        }

        /** org.json escapes `/` as `\/`; entitlement servers expect it plain. */
        private fun jsonText(json: JSONObject) = json.toString().replace("\\/", "/")
    }
}
