/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

import org.w3c.dom.Element
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.net.HttpCookie
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.UUID
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Google Jibe ACS 2-step provisioning (DroidGuard attestation challenge + TS.43 temporary token multipart POST).
 */
internal object JibeProvisioning {
    private const val MESSAGES_PACKAGE = "com.google.android.apps.messaging"
    private const val CLIENT_VENDOR = "Goog"
    private const val CLIENT_VERSION = "20261027-00.00"
    private const val CLIENT_UA_VERSION = "messages.android_20261027_00_rc00"
    private const val RCS_PROFILE = "UP_T"
    private const val RCS_VERSION = "5.1B"
    private const val SANITIZE_REGEX = """[:/?#\[\]@=;&$+!*'(),]"""

    private val REDACT_PARM_NAMES = setOf(
        "userpwd", "username", "password", "pwd", "token", "public_user_identity",
        "private_user_identity", "msisdn", "imsi", "imei", "fthttpcsuser", "fthttpcspwd",
        "enduserconfreqid", "authorization", "cookie",
    )

    data class Challenge(
        val methodId: String,
        val challenge: String,
        val nonce: String,
        val cookieHeader: String,
        val jibeCookieValue: String,
    )

    data class DeviceParams(
        val simOperator: String,
        val imsi: String,
        val gid1: String,
        val vendor: String,
        val model: String,
        val release: String,
        val imei: String = "",
        val instanceIdToken: String = "",
        val fullImsi: Boolean = false,
        val imsiMode: String = "",
        val smsPort: String = "0",
        val rcsProfile: String = RCS_PROFILE,
        val rcsVersion: String = RCS_VERSION,
        val consentVersion: String = "",
        val supportedProvisioningTypes: String = "",
        val dgPackage: String = MESSAGES_PACKAGE,
        val currentVersion: Int = 0,
        val provisioningToken: String = "",
    )

    data class Result(
        val step1Http: Int,
        val step2Http: Int,
        val hasChallenge: Boolean,
        val summary: String,
        val rawXml: String = "",
        val diag: String = "",
    )

    fun acsUrl(simOperator: String?): URI? {
        if (simOperator == null || simOperator.length !in 5..6 || simOperator.any { it !in '0'..'9' }) return null
        val mcc = simOperator.take(3)
        if (mcc == "000") return null
        val mnc = simOperator.drop(3).padStart(3, '0')
        if (mcc == "310" && mnc in setOf("160", "200", "210", "220", "230", "240", "250", "260", "270", "310", "490", "580", "660", "800")) {
            return URI("https://rcs-acs-tmo-us.jibe.google.com/")
        }
        if ((mcc == "311" && mnc == "480") || (mcc == "310" && mnc == "012")) {
            return URI("https://acs-vzw-us.jibe.google.com/")
        }
        if (mcc == "310" && mnc in setOf("150", "170", "280", "380", "410", "560", "680")) {
            return URI("https://rcs-acs-att-us.jibe.google.com/")
        }
        return URI("https://config.rcs.mnc$mnc.mcc$mcc.jibecloud.net/")
    }

    fun overrideAcsUrl(raw: String?): URI? {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val uri = runCatching { URI(if (text.endsWith("/")) text else "$text/") }.getOrNull() ?: return null
        val host = uri.host?.lowercase(Locale.US) ?: return null
        if (!uri.scheme.equals("https", true) || uri.userInfo != null || uri.rawQuery != null || uri.fragment != null) return null
        if (!host.endsWith(".jibe.google.com") && !host.endsWith(".jibecloud.net")) return null
        return uri
    }

    fun imsiPrefix(imsi: String): String =
        if (imsi.isEmpty()) "" else imsi.take(6).padEnd(15, '0')

    fun imsiParam(device: DeviceParams): String = when (device.imsiMode.lowercase(Locale.US)) {
        "empty", "none" -> ""
        "full" -> device.imsi
        "prefix" -> imsiPrefix(device.imsi)
        else -> if (device.fullImsi) device.imsi else imsiPrefix(device.imsi)
    }

    fun queryUrl(base: URI, device: DeviceParams, includeDroidGuardSupport: Boolean): String {
        val sanitize = Regex(SANITIZE_REGEX)
        val params = buildList {
            if (includeDroidGuardSupport) add("client_authenticity_support" to "goog-droidguard")
            add("vers" to device.currentVersion.coerceAtLeast(0).toString())
            add("rcs_state" to "0")
            if (device.instanceIdToken.isNotEmpty()) add("instance_id_token" to device.instanceIdToken)
            val imsiVal = imsiParam(device)
            if (imsiVal.isNotEmpty()) add("IMSI" to imsiVal)
            if (device.imei.isNotEmpty()) add("IMEI" to device.imei)
            if (device.gid1.isNotEmpty()) add("GID1" to device.gid1)
            add("device_type" to "phone")
            add("terminal_model" to device.model.replace(sanitize, "").take(10))
            add("terminal_vendor" to device.vendor.replace(sanitize, "").take(4))
            add("terminal_sw_version" to device.release.replace(sanitize, "").take(10))
            add("client_vendor" to CLIENT_VENDOR)
            add("client_version" to CLIENT_VERSION)
            add("rcs_profile" to device.rcsProfile)
            add("rcs_version" to device.rcsVersion)
            add("token" to device.provisioningToken)
            add("SMS_port" to device.smsPort)
        }
        val query = params.joinToString("&") { (k, v) ->
            "$k=${URLEncoder.encode(v, "UTF-8").replace("+", "%20")}"
        }
        return "$base?$query"
    }

    fun parseChallenge(xml: String, setCookies: List<String>): Challenge? {
        val root = parseXml(xml) ?: return null
        val methods = root.getElementsByTagName("method")
        var methodId: String? = null
        var challenge: String? = null
        for (i in 0 until methods.length) {
            val el = methods.item(i) as? Element ?: continue
            if (el.getAttribute("name") == "goog-droidguard") {
                methodId = el.getAttribute("id").takeIf { it.isNotBlank() }
                val params = el.getElementsByTagName("param")
                for (j in 0 until params.length) {
                    val p = params.item(j) as? Element ?: continue
                    if (p.getAttribute("name") == "challenge") {
                        challenge = p.textContent?.trim()?.takeIf { it.isNotEmpty() }
                        break
                    }
                }
                break
            }
        }
        val nonces = root.getElementsByTagName("nonce")
        val nonce = if (nonces.length > 0) nonces.item(0).textContent?.trim().orEmpty() else ""
        if (methodId == null || challenge == null || nonce.isEmpty()) return null

        val parsedCookies = setCookies.flatMap { runCatching { HttpCookie.parse(it) }.getOrDefault(emptyList()) }
            .filter { !it.hasExpired() && !it.value.isNullOrBlank() }
        val cookieHeader = parsedCookies.joinToString("; ") { "${it.name}=${it.value}" }
        val jibeCookie = parsedCookies.firstOrNull { it.name == "JIBE_ACS_COOKIE" }?.value.orEmpty()
        return Challenge(methodId, challenge, nonce, cookieHeader, jibeCookie)
    }

    fun sha384Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-384").digest(input.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { String.format(Locale.US, "%02x", it.toInt() and 0xFF) }
    }

    /** V2 content-binding map matching Google Messages `dryd.o()` with SHA-384 (`gfja`). */
    fun droidGuardBindingMap(
        imsiParam: String,
        iidToken: String,
        jibeCookieValue: String,
        sessionId: String,
        tempToken: String,
        challenge: String,
        salt: String,
        imei: String = "",
        appName: String = MESSAGES_PACKAGE,
    ): Map<String, String> {
        fun hash(value: String) = sha384Hex(value + salt)
        return buildMap {
            put("APP_NAME", hash(appName))
            if (imsiParam.isNotEmpty()) put("IMSI", hash(imsiParam))
            if (imei.isNotEmpty()) put("IMEI", hash(imei))
            if (iidToken.isNotEmpty()) put("GMSCORE_IID_TOKEN", hash(iidToken))
            if (jibeCookieValue.isNotEmpty()) put("JIBE_ACS_COOKIE", hash(jibeCookieValue))
            put("PROVISIONING_SESSION_ID", hash(sessionId.ifEmpty { "unknown" }))
            put("DROIDGUARD_SALT", sha384Hex(salt))
            put("DROIDGUARD_CONTENT_BINDING_VERSION", hash("2"))
            if (tempToken.isNotEmpty()) put("SIM_AUTH_TEMP_TOKEN", hash(tempToken))
            if (challenge.isNotEmpty()) put("DROIDGUARD_CHALLENGE", hash(challenge))
        }
    }

    /** Encodes Google Messages' `gkdz` V2 protobuf (field 1=version(2), field 2=dgResult, field 3=salt) as Base64 NO_WRAP. */
    fun encodeAttestationProtoBase64(droidGuardResult: String, salt: String): String {
        val out = ByteArrayOutputStream()
        // field 1: varint 2
        out.write(0x08)
        out.write(0x02)
        // field 2: length-delimited string droidGuardResult
        writeLengthDelimited(out, 2, droidGuardResult.toByteArray(StandardCharsets.UTF_8))
        // field 3: length-delimited string salt
        writeLengthDelimited(out, 3, salt.toByteArray(StandardCharsets.UTF_8))
        return Base64.getEncoder().encodeToString(out.toByteArray())
    }

    private fun writeLengthDelimited(out: ByteArrayOutputStream, fieldNumber: Int, bytes: ByteArray) {
        out.write((fieldNumber shl 3) or 2)
        var len = bytes.size
        while ((len and 0x7F.inv()) != 0) {
            out.write((len and 0x7F) or 0x80)
            len = len ushr 7
        }
        out.write(len)
        out.write(bytes)
    }

    fun userAgent(device: DeviceParams): String {
        fun clean(s: String) = s.replace(' ', '_')
        return "IM-client/OMA1.0 ${clean(device.vendor)}/${clean(device.model)}-${clean(device.release)} $CLIENT_VENDOR/$CLIENT_UA_VERSION"
    }

    fun buildMultipartBody(boundary: String, parts: List<Pair<String, String>>): String = buildString {
        for ((name, value) in parts) {
            append("--").append(boundary).append("\r\n")
            append("Content-Disposition: form-data; name=\"").append(name).append("\"\r\n")
            append("Content-Type: text/plain; charset=UTF-8\r\n")
            append("\r\n")
            append(value).append("\r\n")
        }
        append("--").append(boundary).append("--\r\n")
    }

    fun provision(
        acsBase: URI,
        device: DeviceParams,
        iidToken: String,
        transport: Ts43Transport,
        acquireTempToken: () -> String,
        runDroidGuard: (Map<String, String>) -> String,
        salt: String = UUID.randomUUID().toString(),
        sessionId: String = UUID.randomUUID().toString(),
        boundary: String = "===" + UUID.randomUUID().toString(),
        includeIidOnStep1: Boolean = false,
        includeIidOnStep2: Boolean = false,
    ): Result {
        val baseHeaders = buildList {
            add("User-Agent" to userAgent(device))
            add("Accept-Language" to Locale.getDefault().toLanguageTag())
            add("client_channel" to "PUBLIC")
            add("rcs-pe-version" to "3")
            add("rcs-pe-location" to "3")
            if (sessionId.isNotEmpty()) add("rcs_engine_session_id" to sessionId)
            if (device.consentVersion.isNotEmpty()) add("consent_version" to device.consentVersion)
            if (device.supportedProvisioningTypes.isNotEmpty()) add("supported_provisioning_types" to device.supportedProvisioningTypes)
        }
        val step1Headers = buildList {
            addAll(baseHeaders)
            if (includeIidOnStep1 && iidToken.isNotEmpty()) add("gmscore_instance_id_token" to iidToken)
        }
        val step1Url = queryUrl(acsBase, device, includeDroidGuardSupport = true)
        val step1 = transport.execute(Ts43HttpRequest("GET", step1Url, step1Headers, null, 30))
        if (step1.code != 200) {
            return Result(step1.code, -1, false, "step1_http=${step1.code}")
        }
        val challenge = parseChallenge(step1.body, step1.setCookies)
            ?: return Result(step1.code, -1, false, "step1_no_challenge: ${summarizeXml(step1.body)}")

        val tempToken = acquireTempToken()
        val binding = droidGuardBindingMap(
            imsiParam = imsiParam(device),
            iidToken = if (includeIidOnStep2) iidToken else "",
            jibeCookieValue = challenge.jibeCookieValue,
            sessionId = sessionId,
            tempToken = tempToken,
            challenge = challenge.challenge,
            salt = salt,
            imei = device.imei,
            appName = device.dgPackage,
        )
        val dgResult = runDroidGuard(binding)
        val encodedAuth = encodeAttestationProtoBase64(dgResult, salt)

        val body = buildMultipartBody(boundary, listOf(
            "as_temp_token" to tempToken,
            "client_authenticity_result_${challenge.methodId}" to encodedAuth,
        ))
        val step2Headers = buildList {
            addAll(baseHeaders)
            if (includeIidOnStep2 && iidToken.isNotEmpty()) add("gmscore_instance_id_token" to iidToken)
            if (challenge.cookieHeader.isNotEmpty()) add("Cookie" to challenge.cookieHeader)
            add("Content-Type" to "multipart/form-data; boundary=\"$boundary\"")
        }
        val step2Url = queryUrl(acsBase, device, includeDroidGuardSupport = false)
        val step2 = transport.execute(Ts43HttpRequest("POST", step2Url, step2Headers, body, 30))
        val summary = if (step2.code == 200) summarizeXml(step2.body) else "step2_http=${step2.code}"
        val diag = "acs=${acsBase.host} op=${device.simOperator} gid1=${device.gid1} imsiMode=${device.imsiMode.ifEmpty { if (device.fullImsi) "full" else "prefix" }} imsiLen=${imsiParam(device).length} hasImei=${device.imei.isNotEmpty()} hasInstId=${device.instanceIdToken.isNotEmpty()} hasIid=${iidToken.isNotEmpty()} iidS1=$includeIidOnStep1 iidS2=$includeIidOnStep2 profile=${device.rcsProfile}/${device.rcsVersion} port=${device.smsPort} cookieLen=${challenge.jibeCookieValue.length} tempTokLen=${tempToken.length} dgLen=${dgResult.length} dgPkg=${device.dgPackage}"
        return Result(step1.code, step2.code, true, summary, if (step2.code == 200) step2.body else "", diag)
    }

    /** Produces a credential-redacted structural summary of a Jibe `<wap-provisioningdoc>` XML response. */
    fun summarizeXml(xml: String): String {
        val root = parseXml(xml) ?: return "unparseable_xml(len=${xml.length})"
        val lines = mutableListOf<String>()
        lines += "root=${root.tagName}"
        fun walk(el: Element, path: String) {
            val children = el.childNodes
            for (i in 0 until children.length) {
                val child = children.item(i) as? Element ?: continue
                when (child.tagName.lowercase(Locale.US)) {
                    "characteristic" -> {
                        val type = child.getAttribute("type")
                        val next = if (path.isEmpty()) type else "$path/$type"
                        lines += "[$next]"
                        walk(child, next)
                    }
                    "parm" -> {
                        val name = child.getAttribute("name")
                        val rawVal = child.getAttribute("value")
                        val low = name.lowercase(Locale.US)
                        val redacted = low in REDACT_PARM_NAMES ||
                            low.contains("pwd") || low.contains("pass") || low.contains("token") ||
                            low.contains("secret") || low.contains("user") || low.contains("msisdn") ||
                            low.contains("imsi") || low.contains("identity")
                        val shown = if (redacted) "<REDACTED(len=${rawVal.length})>" else rawVal.take(120)
                        lines += "  $name=$shown"
                    }
                }
            }
        }
        walk(root, "")
        return lines.joinToString("\n")
    }

    private fun parseXml(xml: String): Element? {
        if (xml.isBlank() || '\u0000' in xml) return null
        val upper = xml.uppercase(Locale.US)
        if ("<!DOCTYPE" in upper || "<!ENTITY" in upper) return null
        return try {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isExpandEntityReferences = false
            }
            factory.newDocumentBuilder().apply { setErrorHandler(DefaultHandler()) }
                .parse(InputSource(StringReader(xml))).documentElement
        } catch (_: Exception) {
            null
        }
    }
}
