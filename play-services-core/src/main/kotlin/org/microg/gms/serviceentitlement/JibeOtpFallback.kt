/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

import java.net.HttpCookie
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/**
 * Pure-Kotlin Jibe ACS MSISDN / SMS-OTP fallback provisioning client matching decompiled Google
 * Messages (`etqe` RequestWithImsiState, `etqg` RequestWithMsisdnState, `etru` WaitingForOtpState,
 * `etrl` VerifyOtpState, `dtnl` / `dtnh` request builders, `dtti` / `dttk` / `dttm` / `esnl`
 * provisioning SMS parsers, and `dttx` / `etlx` cookie preservation).
 *
 * Used when TS.43 EAP-AKA temporary token acquisition is unavailable or rejected (for example,
 * Wi-Fi-only provisioning, non-default-data secondary SIMs, or carriers without a TS.43 server).
 */
internal object JibeOtpFallback {
    private const val MESSAGES_PACKAGE = "com.google.android.apps.messaging"
    private const val CLIENT_VENDOR = "Goog"
    private const val CLIENT_VERSION = "20261027-00.00"
    private const val SANITIZE_REGEX = """[:/?#\[\]@=;&$+!*'(),]"""
    const val JIBE_ACS_COOKIE_NAME = "JIBE_ACS_COOKIE"
    const val CONSENT_VERSION_DEFAULT_ON = "RCS_DEFAULT_ON_LEGAL_FYI_IN_SETTINGS"
    const val DEFAULT_OTP_TIMEOUT_MS = 180_000L

    /** Matches Google Messages `esnl` default `sms_ignore_pattern`. */
    const val DEFAULT_SMS_IGNORE_PATTERN =
        """Google is verifying your number for Chat features \d+|Google Chat features code [a-zA-Z0-9_-]+ \d+"""

    /** Matches Google Messages `dttm.a` network-initiated reconfiguration SMS suffixes (GSMA RCC.07). */
    val RECONFIG_SMS_SUFFIXES = listOf("-rcsconfiguration", "-rcscfg")

    private val BUILTIN_OTP_PATTERNS: List<Pair<String, Pattern>> = listOf(
        "google_chat_verifying" to Pattern.compile(
            """Google is verifying your number for Chat features\s+([A-Za-z0-9_-]{4,16})\b""",
            Pattern.CASE_INSENSITIVE,
        ),
        "google_chat_features_code" to Pattern.compile(
            """Google Chat features code\s+[A-Za-z0-9_-]+\s+([A-Za-z0-9_-]{4,16})\b""",
            Pattern.CASE_INSENSITIVE,
        ),
        "google_g_prefixed" to Pattern.compile(
            """(?:Google|Messenger|RCS|Chat features)[^\r\n]*?\bG-(\d{4,8})\b""",
            Pattern.CASE_INSENSITIVE,
        ),
        "generic_verification_code" to Pattern.compile(
            """(?:verification|confirmation|security|rcs|chat|one[- ]time)\s*(?:code|pin|passcode|password)?\s*(?:is|:|-)\s*(?:G-)?([A-Za-z0-9]{4,12})\b""",
            Pattern.CASE_INSENSITIVE,
        ),
        "generic_otp_label" to Pattern.compile(
            """\bOTP\s*(?:is|:|-)?\s*([A-Za-z0-9]{4,12})\b""",
            Pattern.CASE_INSENSITIVE,
        ),
        "leading_digits_verification" to Pattern.compile(
            """^\s*(\d{4,8})\s+is your (?:Google|RCS|Messenger|Chat|verification|confirmation)""",
            Pattern.CASE_INSENSITIVE,
        ),
    )

    /** Matches Google Messages `etqg` `msisdn_source` HTTP header values. */
    enum class MsisdnSource(val headerValue: String) {
        SIM("msisdn_source_sim"),
        MANUAL_ENTRY("msisdn_source_manual_entry"),
        UNKNOWN("msisdn_source_unknown"),
    }

    /** Serializable cookie entry matching Google Messages `etlx`. */
    data class CookieEntry(
        val name: String,
        val value: String,
        val maxAgeSeconds: Long = -1L,
        val createdAtMs: Long = 0L,
    ) {
        fun isExpired(nowMs: Long): Boolean {
            if (maxAgeSeconds == 0L) return true
            if (maxAgeSeconds > 0L && createdAtMs > 0L) {
                return (nowMs - createdAtMs) / 1000L > maxAgeSeconds
            }
            return false
        }

        fun toHeaderPair(): String = "$name=$value"
    }

    /** Preserves ACS session cookies (`JIBE_ACS_COOKIE` and peers) across OTP provisioning steps. */
    data class CookieJar(val cookies: List<CookieEntry> = emptyList()) {
        fun activeCookies(nowMs: Long = System.currentTimeMillis()): List<CookieEntry> =
            cookies.filter { !it.isExpired(nowMs) && it.name.isNotBlank() && it.value.isNotBlank() }

        fun jibeAcsCookie(nowMs: Long = System.currentTimeMillis()): String =
            activeCookies(nowMs).firstOrNull { it.name == JIBE_ACS_COOKIE_NAME }?.value.orEmpty()

        fun toCookieHeader(nowMs: Long = System.currentTimeMillis()): String =
            activeCookies(nowMs).joinToString("; ") { it.toHeaderPair() }

        fun isEmpty(nowMs: Long = System.currentTimeMillis()): Boolean = activeCookies(nowMs).isEmpty()

        /** Parses `Set-Cookie` / `Set-Cookie2` headers (`dttx.b/c`) and merges into this jar. */
        fun merge(setCookieHeaders: List<String>, nowMs: Long = System.currentTimeMillis()): CookieJar {
            val byName = linkedMapOf<String, CookieEntry>()
            for (existing in activeCookies(nowMs)) {
                byName[existing.name] = existing
            }
            for (rawHeader in setCookieHeaders) {
                if (rawHeader.isBlank()) continue
                val parsed = runCatching { HttpCookie.parse(rawHeader) }.getOrDefault(emptyList())
                for (cookie in parsed) {
                    val name = cookie.name?.trim().orEmpty()
                    if (name.isEmpty()) continue
                    if (cookie.discard || cookie.hasExpired() || cookie.maxAge == 0L) {
                        byName.remove(name)
                    } else {
                        val value = cookie.value?.trim().orEmpty()
                        if (value.isNotEmpty()) {
                            byName[name] = CookieEntry(
                                name = name,
                                value = value,
                                maxAgeSeconds = cookie.maxAge,
                                createdAtMs = nowMs,
                            )
                        }
                    }
                }
            }
            return CookieJar(byName.values.toList())
        }

        companion object {
            fun fromSetCookies(setCookieHeaders: List<String>, nowMs: Long = System.currentTimeMillis()): CookieJar =
                CookieJar().merge(setCookieHeaders, nowMs)
        }
    }

    data class OtpProvisioningConfig(
        val acsBase: URI,
        val device: JibeProvisioning.DeviceParams,
        val msisdn: String = "",
        val msisdnSource: MsisdnSource = MsisdnSource.UNKNOWN,
        val existingToken: String = "",
        val existingVersion: Int = 0,
        val rcsState: Int = 0,
        val smsPort: Int = device.smsPort.toIntOrNull() ?: 0,
        val provisionId: String = "",
        val iidToken: String = "",
        val tachyonIdentityKeyBase64: String = "",
        val sessionId: String = UUID.randomUUID().toString(),
        val includeDroidGuard: Boolean = false,
        val salt: String = UUID.randomUUID().toString(),
    )

    sealed class Step1Outcome {
        data class Configured(
            val rawXml: String,
            val summary: String,
            val cookies: CookieJar,
        ) : Step1Outcome()

        data class WaitingForOtp(
            val cookies: CookieJar,
            val smsPort: Int,
            val sessionId: String,
        ) : Step1Outcome()

        data class NeedMsisdn(
            val cookies: CookieJar,
            val httpCode: Int = 403,
        ) : Step1Outcome()

        data class AuthRequired511(val httpCode: Int = 511) : Step1Outcome()
        data class Unauthorized401(val httpCode: Int = 401) : Step1Outcome()
        data class RetryLater(val httpCode: Int, val retryAfterSeconds: Long?) : Step1Outcome()
        data class Rejected(val httpCode: Int, val reason: String) : Step1Outcome()
    }

    sealed class OtpVerifyOutcome {
        data class Configured(
            val rawXml: String,
            val summary: String,
            val cookies: CookieJar,
        ) : OtpVerifyOutcome()

        data class MissingCookies(val reason: String = "Missing JIBE_ACS_COOKIE from challenge step") : OtpVerifyOutcome()
        data class InvalidOtp(val httpCode: Int) : OtpVerifyOutcome()
        data class AuthRequired511(val httpCode: Int = 511) : OtpVerifyOutcome()
        data class Unauthorized401(val httpCode: Int = 401) : OtpVerifyOutcome()
        data class RetryLater(val httpCode: Int, val retryAfterSeconds: Long?) : OtpVerifyOutcome()
        data class Failed(val httpCode: Int, val reason: String) : OtpVerifyOutcome()
    }

    sealed class IncomingSmsClassification {
        data class OtpCode(val otp: String, val matchedPattern: String) : IncomingSmsClassification()
        data class ReconfigurationTrigger(val targetIdentity: String, val suffix: String) : IncomingSmsClassification()
        object IgnoredProvisioningSms : IncomingSmsClassification()
        object NotProvisioningSms : IncomingSmsClassification()
    }

    sealed class FlowResult {
        data class Provisioned(
            val rawXml: String,
            val summary: String,
            val cookies: CookieJar,
            val usedOtp: Boolean,
        ) : FlowResult()

        data class NeedsRetry(val httpCode: Int, val retryAfterSeconds: Long?, val reason: String) : FlowResult()
        data class Failed(val httpCode: Int, val reason: String) : FlowResult()
    }

    /**
     * Builds the Jibe ACS GET URL for `RequestWithImsiState` (`includeMsisdn = false`) or
     * `RequestWithMsisdnState` (`includeMsisdn = true`), matching `dtnl.f()` and `dtnl.e()`.
     */
    fun buildInitialQueryUrl(config: OtpProvisioningConfig, includeMsisdn: Boolean): String {
        val device = config.device
        val sanitize = Regex(SANITIZE_REGEX)
        val params = buildList {
            add("vers" to maxOf(0, config.existingVersion).toString())
            add("rcs_state" to config.rcsState.toString())
            if (device.instanceIdToken.isNotEmpty()) add("instance_id_token" to device.instanceIdToken)
            val imsiVal = JibeProvisioning.imsiParam(device)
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
            if (config.provisionId.isNotEmpty()) add("provision_id" to config.provisionId)
            if (includeMsisdn && config.msisdn.isNotEmpty()) add("msisdn" to config.msisdn)
            add("token" to config.existingToken)
            add("SMS_port" to config.smsPort.toString())
        }
        return appendQuery(config.acsBase, params)
    }

    /**
     * Builds the Jibe ACS GET URL for `VerifyOtpState` (`etrl.G()`).
     * Note the exact uppercase `"OTP"` query parameter name used by Google Messages.
     */
    fun buildVerifyOtpUrl(
        acsBase: URI,
        otp: String,
        provisionId: String = "",
        kdsParams: Map<String, String> = emptyMap(),
    ): String {
        val params = buildList {
            if (provisionId.isNotEmpty()) add("provision_id" to provisionId)
            add("OTP" to otp)
            for ((k, v) in kdsParams) {
                if (k.isNotEmpty() && v.isNotEmpty()) add(k to v)
            }
        }
        return appendQuery(acsBase, params)
    }

    /**
     * Builds DroidGuard content-binding map matching Google Messages `dryd.o()` for IMSI/MSISDN/OTP steps.
     * Supports both V1 (`version = 1`, plain `APP_NAME`) and V2 (`version = 2`, salted `APP_NAME` + salt/version keys).
     */
    fun droidGuardOtpBindingMap(
        imsiParam: String,
        msisdn: String,
        iidToken: String,
        jibeCookieValue: String,
        sessionId: String,
        salt: String,
        imei: String = "",
        version: Int = 2,
        appName: String = MESSAGES_PACKAGE,
    ): Map<String, String> {
        fun hash(value: String) = JibeProvisioning.sha384Hex(value + salt)
        return buildMap {
            put("APP_NAME", if (version >= 2) hash(appName) else appName)
            if (imsiParam.isNotEmpty()) put("IMSI", hash(imsiParam))
            if (imei.isNotEmpty()) put("IMEI", hash(imei))
            if (msisdn.isNotEmpty()) put("MSISDN", hash(msisdn))
            if (iidToken.isNotEmpty()) put("GMSCORE_IID_TOKEN", hash(iidToken))
            if (jibeCookieValue.isNotEmpty()) put(JIBE_ACS_COOKIE_NAME, hash(jibeCookieValue))
            put("PROVISIONING_SESSION_ID", hash(sessionId.ifEmpty { "unknown" }))
            if (version >= 2) {
                put("DROIDGUARD_SALT", JibeProvisioning.sha384Hex(salt))
                put("DROIDGUARD_CONTENT_BINDING_VERSION", hash(version.toString()))
            }
        }
    }

    fun buildRequestHeaders(
        config: OtpProvisioningConfig,
        cookies: CookieJar,
        includeMsisdnSource: Boolean,
        droidGuardToken: String = "",
        droidGuardSalt: String = "",
        nowMs: Long = System.currentTimeMillis(),
    ): List<Pair<String, String>> = buildList {
        add("User-Agent" to JibeProvisioning.userAgent(config.device))
        add("Accept-Language" to Locale.getDefault().toLanguageTag())
        add("client_channel" to "PUBLIC")
        add("rcs-pe-version" to "3")
        add("rcs-pe-location" to "3")
        if (config.sessionId.isNotEmpty()) add("rcs_engine_session_id" to config.sessionId)
        if (config.device.consentVersion.isNotEmpty()) add("consent_version" to config.device.consentVersion)
        if (config.device.supportedProvisioningTypes.isNotEmpty()) {
            add("supported_provisioning_types" to config.device.supportedProvisioningTypes)
        }
        if (config.iidToken.isNotEmpty()) add("gmscore_instance_id_token" to config.iidToken)
        if (config.tachyonIdentityKeyBase64.isNotEmpty()) add("tachyon_identity_key" to config.tachyonIdentityKeyBase64)
        if (includeMsisdnSource) add("msisdn_source" to config.msisdnSource.headerValue)
        val cookieHeader = cookies.toCookieHeader(nowMs)
        if (cookieHeader.isNotEmpty()) add("Cookie" to cookieHeader)
        if (droidGuardToken.isNotEmpty()) {
            add("Droid-Guard" to droidGuardToken)
            if (droidGuardSalt.isNotEmpty()) add("Droid-Guard-Salt" to droidGuardSalt)
        }
    }

    fun parseRetryAfterSeconds(raw: String?): Long? =
        raw?.trim()?.takeIf { it.isNotEmpty() }?.toLongOrNull()?.takeIf { it >= 0L }

    /**
     * Step 1: Executes `RequestWithImsiState` (`includeMsisdn = false`) or `RequestWithMsisdnState`
     * (`includeMsisdn = true`) against Jibe ACS.
     *
     * Matching `etqe.e()` & `etqg.e()`:
     * - HTTP 200 with `<wap-provisioningdoc>` XML -> [Step1Outcome.Configured]
     * - HTTP 200 with empty/non-XML body -> saves `Set-Cookie` (`JIBE_ACS_COOKIE`) -> [Step1Outcome.WaitingForOtp]
     * - HTTP 403 on IMSI request -> [Step1Outcome.NeedMsisdn]; on MSISDN request -> [Step1Outcome.Rejected]
     * - HTTP 511 -> [Step1Outcome.AuthRequired511] (clear token & re-authenticate)
     * - HTTP 401 -> [Step1Outcome.Unauthorized401] (refresh IID token)
     * - HTTP 503 / 429 -> [Step1Outcome.RetryLater] with parsed `Retry-After`
     */
    fun requestChallengeOrConfig(
        config: OtpProvisioningConfig,
        transport: Ts43Transport,
        includeMsisdn: Boolean = config.msisdn.isNotEmpty(),
        initialCookies: CookieJar = CookieJar(),
        runDroidGuard: ((Map<String, String>) -> String)? = null,
        nowMs: () -> Long = System::currentTimeMillis,
        requestSalt: String = UUID.randomUUID().toString(),
    ): Step1Outcome {
        val now = nowMs()
        val effectiveSalt = requestSalt.ifEmpty { config.salt }
        val dgToken = if (config.includeDroidGuard && runDroidGuard != null) {
            val binding = droidGuardOtpBindingMap(
                imsiParam = JibeProvisioning.imsiParam(config.device),
                msisdn = if (includeMsisdn) config.msisdn else "",
                iidToken = config.iidToken,
                jibeCookieValue = initialCookies.jibeAcsCookie(now),
                sessionId = config.sessionId,
                salt = effectiveSalt,
                imei = config.device.imei,
                appName = config.device.dgPackage,
            )
            runDroidGuard(binding)
        } else ""

        val url = buildInitialQueryUrl(config, includeMsisdn = includeMsisdn)
        val headers = buildRequestHeaders(
            config = config,
            cookies = initialCookies,
            includeMsisdnSource = includeMsisdn,
            droidGuardToken = dgToken,
            droidGuardSalt = if (dgToken.isNotEmpty()) effectiveSalt else "",
            nowMs = now,
        )
        val resp = transport.execute(Ts43HttpRequest("GET", url, headers, null, 30))
        val mergedCookies = initialCookies.merge(resp.setCookies, nowMs())

        return when (resp.code) {
            200 -> {
                if (isProvisioningDocXml(resp.body)) {
                    Step1Outcome.Configured(resp.body, JibeProvisioning.summarizeXml(resp.body), mergedCookies)
                } else {
                    // Empty 200 OK (or non-config body) means Jibe ACS dispatched an SMS OTP and set JIBE_ACS_COOKIE.
                    Step1Outcome.WaitingForOtp(mergedCookies, config.smsPort, config.sessionId)
                }
            }
            403 -> if (!includeMsisdn) {
                Step1Outcome.NeedMsisdn(mergedCookies, 403)
            } else {
                Step1Outcome.Rejected(403, "ACS rejected MSISDN provisioning request")
            }
            511 -> Step1Outcome.AuthRequired511(511)
            401 -> Step1Outcome.Unauthorized401(401)
            503, 429 -> Step1Outcome.RetryLater(resp.code, parseRetryAfterSeconds(resp.retryAfter))
            else -> Step1Outcome.Rejected(resp.code, "Unexpected ACS HTTP ${resp.code}")
        }
    }

    /**
     * Step 2 (`VerifyOtpState`, `etrl.G()`): submits `?OTP=<otp>` with the preserved `Cookie` header
     * (including `JIBE_ACS_COOKIE`) and optional DroidGuard headers.
     */
    fun submitOtp(
        config: OtpProvisioningConfig,
        otp: String,
        cookies: CookieJar,
        transport: Ts43Transport,
        runDroidGuard: ((Map<String, String>) -> String)? = null,
        kdsParams: Map<String, String> = emptyMap(),
        nowMs: () -> Long = System::currentTimeMillis,
        requestSalt: String = UUID.randomUUID().toString(),
    ): OtpVerifyOutcome {
        val cleanOtp = otp.trim()
        if (cleanOtp.isEmpty() || cleanOtp.any { it.isISOControl() }) {
            return OtpVerifyOutcome.InvalidOtp(400)
        }
        val now = nowMs()
        if (cookies.isEmpty(now)) {
            // Exact match to `etrl.java` lines 89-94: refusing OTP verify when saved cookies are empty.
            return OtpVerifyOutcome.MissingCookies()
        }
        val effectiveSalt = requestSalt.ifEmpty { config.salt }
        val dgToken = if (config.includeDroidGuard && runDroidGuard != null) {
            // Exact match to GM `etrl.java:89-92`: VerifyOtp binds ONLY PROVISIONING_SESSION_ID & JIBE_ACS_COOKIE (not GMSCORE_IID_TOKEN).
            val binding = droidGuardOtpBindingMap(
                imsiParam = "",
                msisdn = "",
                iidToken = "",
                jibeCookieValue = cookies.jibeAcsCookie(now),
                sessionId = config.sessionId,
                salt = effectiveSalt,
                appName = config.device.dgPackage,
            )
            runDroidGuard(binding)
        } else ""

        val url = buildVerifyOtpUrl(config.acsBase, cleanOtp, config.provisionId, kdsParams)
        val headers = buildRequestHeaders(
            config = config,
            cookies = cookies,
            includeMsisdnSource = false,
            droidGuardToken = dgToken,
            droidGuardSalt = if (dgToken.isNotEmpty()) effectiveSalt else "",
            nowMs = now,
        )
        val resp = transport.execute(Ts43HttpRequest("GET", url, headers, null, 30))
        val mergedCookies = cookies.merge(resp.setCookies, nowMs())

        return when (resp.code) {
            200 -> {
                if (isProvisioningDocXml(resp.body)) {
                    OtpVerifyOutcome.Configured(resp.body, JibeProvisioning.summarizeXml(resp.body), mergedCookies)
                } else {
                    OtpVerifyOutcome.Failed(200, "OTP verify returned HTTP 200 without wap-provisioningdoc")
                }
            }
            400, 403 -> OtpVerifyOutcome.InvalidOtp(resp.code)
            511 -> OtpVerifyOutcome.AuthRequired511(511)
            401 -> OtpVerifyOutcome.Unauthorized401(401)
            503, 429 -> OtpVerifyOutcome.RetryLater(resp.code, parseRetryAfterSeconds(resp.retryAfter))
            else -> OtpVerifyOutcome.Failed(resp.code, "OTP verify HTTP ${resp.code}")
        }
    }

    /**
     * Full multi-step fallback orchestrator:
     * 1. Attempts IMSI-only request (`RequestWithImsiState`) unless MSISDN is already forced.
     * 2. On HTTP 403 (`NeedMsisdn`), resolves MSISDN (from config or [obtainMsisdn]) and sends
     *    `RequestWithMsisdnState` with `msisdn` + `msisdn_source`.
     * 3. On HTTP 200 `WaitingForOtp`, awaits OTP via [awaitOtp] and submits Step 2 (`VerifyOtpState`)
     *    preserving `JIBE_ACS_COOKIE`.
     */
    fun provisionWithOtpFallback(
        config: OtpProvisioningConfig,
        transport: Ts43Transport,
        obtainMsisdn: () -> Pair<String, MsisdnSource>? = {
            config.msisdn.takeIf { it.isNotEmpty() }?.let { it to config.msisdnSource }
        },
        awaitOtp: (smsPort: Int, sessionId: String) -> String?,
        runDroidGuard: ((Map<String, String>) -> String)? = null,
        startWithMsisdn: Boolean = false,
        nowMs: () -> Long = System::currentTimeMillis,
    ): FlowResult {
        var activeConfig = config
        var step1 = requestChallengeOrConfig(
            config = activeConfig,
            transport = transport,
            includeMsisdn = startWithMsisdn && activeConfig.msisdn.isNotEmpty(),
            runDroidGuard = runDroidGuard,
            nowMs = nowMs,
        )

        if (step1 is Step1Outcome.NeedMsisdn) {
            val resolved = obtainMsisdn()
                ?: return FlowResult.Failed(403, "IMSI lookup rejected and no MSISDN available")
            activeConfig = activeConfig.copy(msisdn = resolved.first, msisdnSource = resolved.second)
            step1 = requestChallengeOrConfig(
                config = activeConfig,
                transport = transport,
                includeMsisdn = true,
                initialCookies = step1.cookies,
                runDroidGuard = runDroidGuard,
                nowMs = nowMs,
            )
        }

        return when (step1) {
            is Step1Outcome.Configured -> FlowResult.Provisioned(step1.rawXml, step1.summary, step1.cookies, usedOtp = false)
            is Step1Outcome.WaitingForOtp -> {
                val otp = awaitOtp(step1.smsPort, step1.sessionId)?.trim()
                if (otp.isNullOrEmpty()) {
                    return FlowResult.NeedsRetry(200, null, "Timed out waiting for OTP SMS")
                }
                when (val verify = submitOtp(activeConfig, otp, step1.cookies, transport, runDroidGuard, nowMs = nowMs)) {
                    is OtpVerifyOutcome.Configured ->
                        FlowResult.Provisioned(verify.rawXml, verify.summary, verify.cookies, usedOtp = true)
                    is OtpVerifyOutcome.RetryLater ->
                        FlowResult.NeedsRetry(verify.httpCode, verify.retryAfterSeconds, "ACS unavailable during OTP verify")
                    is OtpVerifyOutcome.AuthRequired511 ->
                        FlowResult.NeedsRetry(511, null, "ACS returned 511 during OTP verify")
                    is OtpVerifyOutcome.Unauthorized401 ->
                        FlowResult.NeedsRetry(401, null, "IID token unauthorized during OTP verify")
                    is OtpVerifyOutcome.MissingCookies ->
                        FlowResult.NeedsRetry(0, null, verify.reason)
                    is OtpVerifyOutcome.InvalidOtp ->
                        FlowResult.Failed(verify.httpCode, "OTP rejected with HTTP ${verify.httpCode}")
                    is OtpVerifyOutcome.Failed ->
                        FlowResult.Failed(verify.httpCode, verify.reason)
                }
            }
            is Step1Outcome.AuthRequired511 -> FlowResult.NeedsRetry(511, null, "ACS returned HTTP 511 auth required")
            is Step1Outcome.Unauthorized401 -> FlowResult.NeedsRetry(401, null, "ACS returned HTTP 401 unauthorized")
            is Step1Outcome.RetryLater -> FlowResult.NeedsRetry(step1.httpCode, step1.retryAfterSeconds, "ACS Retry-After")
            is Step1Outcome.NeedMsisdn -> FlowResult.Failed(step1.httpCode, "ACS requires MSISDN")
            is Step1Outcome.Rejected -> FlowResult.Failed(step1.httpCode, step1.reason)
        }
    }

    // --- OTP SMS Parsing & Classification (matches Google Messages `dtti` / `dttk` / `dttm` / `esnl`) ---

    /**
     * Decodes binary DATA SMS userData (`smsPort > 0`).
     * Google Messages `dtti.java:146` decodes DATA SMS payloads as `UTF_16`; falls back to `UTF_8`
     * when the payload is odd-length or contains pure printable ASCII bytes.
     */
    fun decodeBinaryDataSms(userData: ByteArray): String {
        if (userData.isEmpty()) return ""
        val hasUtf16Bom = userData.size >= 2 && (
            (userData[0] == 0xFE.toByte() && userData[1] == 0xFF.toByte()) ||
                (userData[0] == 0xFF.toByte() && userData[1] == 0xFE.toByte())
            )
        val looksUtf16BeAscii = !hasUtf16Bom && userData.size % 2 == 0 &&
            (0 until userData.size step 2).all { userData[it] == 0.toByte() }
        val looksUtf16LeAscii = !hasUtf16Bom && userData.size % 2 == 0 &&
            (1 until userData.size step 2).all { userData[it] == 0.toByte() }
        val decoded = when {
            hasUtf16Bom || looksUtf16BeAscii -> String(userData, StandardCharsets.UTF_16)
            looksUtf16LeAscii -> String(userData, StandardCharsets.UTF_16LE)
            userData.all { b -> val c = b.toInt() and 0xFF; c in 0x20..0x7E || c == 0x0A || c == 0x0D || c == 0x09 } ->
                String(userData, StandardCharsets.UTF_8)
            else -> String(userData, StandardCharsets.UTF_16)
        }
        return decoded.trim('\u0000', '\uFEFF', ' ', '\r', '\n', '\t')
    }

    /**
     * Extracts an OTP code from an SMS body.
     *
     * When [carrierOtpPattern] is provided (from MobileConfiguration `gpfs.k`), compiles it safely
     * (`dttk.c`) and returns the first non-empty capture group `1..groupCount` (`dtti.java:240-252`),
     * falling back to `group(0)` if the pattern defines no capture groups.
     * When [carrierOtpPattern] is null/blank, tests Google/Jibe and common carrier OTP formats.
     */
    fun extractOtpFromText(body: String, carrierOtpPattern: String? = null): Pair<String, String>? {
        val text = body.trim()
        if (text.isEmpty()) return null

        if (!carrierOtpPattern.isNullOrBlank()) {
            val compiled = compilePatternSafe(carrierOtpPattern)
            if (compiled != null) {
                val m = compiled.matcher(text)
                if (m.find()) {
                    val count = m.groupCount()
                    if (count > 0) {
                        for (g in 1..count) {
                            val value = m.group(g)?.trim()
                            if (!value.isNullOrEmpty()) return value to "carrier_pattern"
                        }
                    } else {
                        val full = m.group(0)?.trim()
                        if (!full.isNullOrEmpty()) return full to "carrier_pattern"
                    }
                }
            }
            return null
        }

        for ((name, pattern) in BUILTIN_OTP_PATTERNS) {
            val m = pattern.matcher(text)
            if (m.find()) {
                val count = m.groupCount()
                for (g in 1..count) {
                    val value = m.group(g)?.trim()
                    if (!value.isNullOrEmpty()) return value to name
                }
            }
        }
        return null
    }

    /**
     * Classifies an incoming SMS (text or binary data SMS) into OTP extraction, network-initiated
     * reconfiguration trigger (`-rcscfg` / `-rcsconfiguration`), ignored provisioning SMS, or regular SMS.
     */
    fun classifyIncomingSms(
        textBody: String? = null,
        binaryUserData: ByteArray? = null,
        smsPort: Int = 0,
        carrierOtpPattern: String? = null,
        smsIgnorePattern: String = DEFAULT_SMS_IGNORE_PATTERN,
        expectedImsi: String? = null,
        expectedMsisdn: String? = null,
    ): IncomingSmsClassification {
        val payload = when {
            smsPort > 0 && binaryUserData != null -> decodeBinaryDataSms(binaryUserData)
            smsPort > 0 && binaryUserData == null -> return IncomingSmsClassification.NotProvisioningSms
            else -> textBody?.trim().orEmpty()
        }
        if (payload.isEmpty()) return IncomingSmsClassification.NotProvisioningSms

        // 1. Check GSMA RCC.07 reconfiguration SMS suffixes (`dttm.a`: -rcsconfiguration, -rcscfg)
        for (suffix in RECONFIG_SMS_SUFFIXES) {
            if (payload.endsWith(suffix, ignoreCase = false)) {
                val prefix = payload.removeSuffix(suffix).trim()
                if (prefix.isNotEmpty()) {
                    val matchesKnown = (expectedImsi.isNullOrEmpty() && expectedMsisdn.isNullOrEmpty()) ||
                        prefix == expectedImsi ||
                        (!expectedMsisdn.isNullOrEmpty() && prefix.equals(expectedMsisdn, ignoreCase = true))
                    if (matchesKnown) {
                        return IncomingSmsClassification.ReconfigurationTrigger(prefix, suffix)
                    }
                }
            }
        }

        // 2. Binary DATA SMS on configured port (`smsPort > 0`): extract via carrier pattern if set, else raw token
        if (smsPort > 0) {
            if (!carrierOtpPattern.isNullOrBlank()) {
                extractOtpFromText(payload, carrierOtpPattern)?.let { (otp, pat) ->
                    return IncomingSmsClassification.OtpCode(otp, pat)
                }
            }
            if (payload.length <= 128 && payload.none { it.isISOControl() }) {
                return IncomingSmsClassification.OtpCode(payload, "binary_data_sms")
            }
            return IncomingSmsClassification.NotProvisioningSms
        }

        // 3. Standard TEXT SMS (`smsPort == 0`): match carrier pattern or built-in Jibe/carrier patterns
        extractOtpFromText(payload, carrierOtpPattern)?.let { (otp, pat) ->
            return IncomingSmsClassification.OtpCode(otp, pat)
        }

        // 4. Suppress known provisioning SMS from user inbox even if no code matched (`esnl.j`)
        val ignoreRegex = compilePatternSafe(smsIgnorePattern)
        if (ignoreRegex != null && ignoreRegex.matcher(payload).find()) {
            return IncomingSmsClassification.IgnoredProvisioningSms
        }

        return IncomingSmsClassification.NotProvisioningSms
    }

    private fun compilePatternSafe(regex: String): Pattern? = try {
        if (regex.isBlank()) null else Pattern.compile(regex)
    } catch (_: PatternSyntaxException) {
        null
    }

    private fun appendQuery(base: URI, params: List<Pair<String, String>>): String {
        val query = params.joinToString("&") { (k, v) ->
            "$k=${URLEncoder.encode(v, "UTF-8").replace("+", "%20")}"
        }
        val baseStr = base.toString()
        val sep = if ('?' in baseStr) "&" else "?"
        return "$baseStr$sep$query"
    }

    private fun isProvisioningDocXml(body: String): Boolean {
        val trimmed = body.trim()
        if (trimmed.isEmpty() || '\u0000' in trimmed) return false
        val upper = trimmed.uppercase(Locale.US)
        if ("<!DOCTYPE" in upper || "<!ENTITY" in upper) return false
        return "<wap-provisioningdoc" in trimmed.lowercase(Locale.US)
    }
}
