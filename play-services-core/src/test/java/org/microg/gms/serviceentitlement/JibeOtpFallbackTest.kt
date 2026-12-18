/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.nio.charset.StandardCharsets

class JibeOtpFallbackTest {
    private val acsBase = URI("https://config.rcs.mnc240.mcc310.jibecloud.net/")
    private val sampleDevice = JibeProvisioning.DeviceParams(
        simOperator = "310240",
        imsi = "310240123456789",
        gid1 = "6D38",
        vendor = "Google",
        model = "Pixel 7a",
        release = "16",
        instanceIdToken = "fcm-inst-tok",
        fullImsi = true,
        smsPort = "0",
        consentVersion = JibeOtpFallback.CONSENT_VERSION_DEFAULT_ON,
        supportedProvisioningTypes = "upi-mvp",
    )

    private val sampleConfigXml = """<wap-provisioningdoc version="1.1">
        <characteristic type="VERS"><parm name="version" value="1"/><parm name="validity" value="86400"/></characteristic>
        <characteristic type="APPLICATION">
          <parm name="AppID" value="ap2002"/>
          <parm name="UserPwd" value="secret-pass"/>
          <parm name="Public_User_Identity" value="sip:+15550101234@jibe.test"/>
        </characteristic>
        </wap-provisioningdoc>"""

    @Test fun initialQueryUrlBuildsExpectedImsiAndMsisdnParams() {
        val cfg = JibeOtpFallback.OtpProvisioningConfig(
            acsBase = acsBase,
            device = sampleDevice,
            msisdn = "+15550101234",
            msisdnSource = JibeOtpFallback.MsisdnSource.MANUAL_ENTRY,
            existingVersion = 0,
            rcsState = 0,
            smsPort = 37273,
            provisionId = "prov-99",
        )
        val imsiOnlyUrl = JibeOtpFallback.buildInitialQueryUrl(cfg, includeMsisdn = false)
        assertTrue(imsiOnlyUrl.startsWith("https://config.rcs.mnc240.mcc310.jibecloud.net/?"))
        assertTrue("vers=0" in imsiOnlyUrl)
        assertTrue("rcs_state=0" in imsiOnlyUrl)
        assertTrue("IMSI=310240123456789" in imsiOnlyUrl)
        assertTrue("GID1=6D38" in imsiOnlyUrl)
        assertTrue("instance_id_token=fcm-inst-tok" in imsiOnlyUrl)
        assertTrue("provision_id=prov-99" in imsiOnlyUrl)
        assertTrue("SMS_port=37273" in imsiOnlyUrl)
        assertTrue("token=" in imsiOnlyUrl)
        assertFalse("msisdn=" in imsiOnlyUrl)

        val msisdnUrl = JibeOtpFallback.buildInitialQueryUrl(cfg, includeMsisdn = true)
        assertTrue("msisdn=%2B15550101234" in msisdnUrl)
    }

    @Test fun cookieJarPreservesAndUpdatesJibeAcsCookieAndDropsExpired() {
        val now = 1_700_000_000_000L
        val jar1 = JibeOtpFallback.CookieJar.fromSetCookies(
            listOf(
                "JIBE_ACS_COOKIE=ck-step1-abc; Path=/; Max-Age=600; Secure; HttpOnly",
                "SID=sid-1; Max-Age=300",
                "DEAD=gone; Max-Age=0",
            ),
            nowMs = now,
        )
        assertEquals("ck-step1-abc", jar1.jibeAcsCookie(now))
        assertEquals("JIBE_ACS_COOKIE=ck-step1-abc; SID=sid-1", jar1.toCookieHeader(now))

        // After 301 seconds, SID expires while JIBE_ACS_COOKIE survives
        val later = now + 301_000L
        assertEquals("ck-step1-abc", jar1.jibeAcsCookie(later))
        assertEquals("JIBE_ACS_COOKIE=ck-step1-abc", jar1.toCookieHeader(later))

        // Merging updated cookie replaces value and keeps others
        val jar2 = jar1.merge(listOf("JIBE_ACS_COOKIE=ck-step2-xyz; Max-Age=600"), later)
        assertEquals("ck-step2-xyz", jar2.jibeAcsCookie(later))
    }

    @Test fun step1ClassifiesHttp200Xml200Otp403511401And503() {
        val cfg = JibeOtpFallback.OtpProvisioningConfig(
            acsBase = acsBase,
            device = sampleDevice,
            msisdn = "+15550101234",
            msisdnSource = JibeOtpFallback.MsisdnSource.SIM,
            sessionId = "sess-42",
        )

        // 200 with empty body + JIBE_ACS_COOKIE -> WaitingForOtp
        val tWait = FakeTransport(
            Ts43HttpResponse(200, "text/plain", "", listOf("JIBE_ACS_COOKIE=otp-ck-1; Secure")),
        )
        val outWait = JibeOtpFallback.requestChallengeOrConfig(cfg, tWait, includeMsisdn = true)
        assertTrue(outWait is JibeOtpFallback.Step1Outcome.WaitingForOtp)
        val waiting = outWait as JibeOtpFallback.Step1Outcome.WaitingForOtp
        assertEquals("otp-ck-1", waiting.cookies.jibeAcsCookie())
        assertEquals("msisdn_source_sim", tWait.requests[0].header("msisdn_source"))
        assertEquals("3", tWait.requests[0].header("rcs-pe-version"))
        assertEquals("sess-42", tWait.requests[0].header("rcs_engine_session_id"))

        // 200 with wap-provisioningdoc XML -> Configured directly
        val tCfg = FakeTransport(Ts43HttpResponse(200, "text/xml", sampleConfigXml))
        val outCfg = JibeOtpFallback.requestChallengeOrConfig(cfg, tCfg, includeMsisdn = false)
        assertTrue(outCfg is JibeOtpFallback.Step1Outcome.Configured)
        assertFalse((outCfg as JibeOtpFallback.Step1Outcome.Configured).summary.contains("secret-pass"))

        // 403 on IMSI-only -> NeedMsisdn; 403 on MSISDN -> Rejected
        val t403a = FakeTransport(Ts43HttpResponse(403))
        assertTrue(JibeOtpFallback.requestChallengeOrConfig(cfg, t403a, includeMsisdn = false) is JibeOtpFallback.Step1Outcome.NeedMsisdn)
        val t403b = FakeTransport(Ts43HttpResponse(403))
        assertTrue(JibeOtpFallback.requestChallengeOrConfig(cfg, t403b, includeMsisdn = true) is JibeOtpFallback.Step1Outcome.Rejected)

        // 511 -> AuthRequired511; 401 -> Unauthorized401; 503 with Retry-After -> RetryLater
        assertTrue(JibeOtpFallback.requestChallengeOrConfig(cfg, FakeTransport(Ts43HttpResponse(511)), false) is JibeOtpFallback.Step1Outcome.AuthRequired511)
        assertTrue(JibeOtpFallback.requestChallengeOrConfig(cfg, FakeTransport(Ts43HttpResponse(401)), false) is JibeOtpFallback.Step1Outcome.Unauthorized401)
        val out503 = JibeOtpFallback.requestChallengeOrConfig(cfg, FakeTransport(Ts43HttpResponse(503, retryAfter = "120")), false)
        assertTrue(out503 is JibeOtpFallback.Step1Outcome.RetryLater)
        assertEquals(120L, (out503 as JibeOtpFallback.Step1Outcome.RetryLater).retryAfterSeconds)
    }

    @Test fun smsOtpExtractorHandlesGoogleCarrierAndBinaryFormats() {
        // 1. Google Messages default formats (matching esnl sms_ignore_pattern)
        val g1 = JibeOtpFallback.classifyIncomingSms(textBody = "Google is verifying your number for Chat features 482910")
        assertEquals("482910", (g1 as JibeOtpFallback.IncomingSmsClassification.OtpCode).otp)

        val g2 = JibeOtpFallback.classifyIncomingSms(textBody = "Google Chat features code ab_9X 918273")
        assertEquals("918273", (g2 as JibeOtpFallback.IncomingSmsClassification.OtpCode).otp)

        val g3 = JibeOtpFallback.classifyIncomingSms(textBody = "Your Google verification code is G-654321")
        assertEquals("654321", (g3 as JibeOtpFallback.IncomingSmsClassification.OtpCode).otp)

        // 2. Generic carrier formats
        val c1 = JibeOtpFallback.classifyIncomingSms(textBody = "Carrier RCS: OTP: 771122 (valid 5 min)")
        assertEquals("771122", (c1 as JibeOtpFallback.IncomingSmsClassification.OtpCode).otp)

        val c2 = JibeOtpFallback.classifyIncomingSms(textBody = "334455 is your verification code for Chat.")
        assertEquals("334455", (c2 as JibeOtpFallback.IncomingSmsClassification.OtpCode).otp)

        // 3. Carrier-supplied regex with multiple alternation capture groups (exact dtti behavior)
        val carrierRegex = """(?:Code:\s*(\d{6})|Token=([A-Z0-9]{8}))"""
        val m1 = JibeOtpFallback.extractOtpFromText("Msg Token=AB12CD34 end", carrierRegex)
        assertNotNull(m1)
        assertEquals("AB12CD34", m1!!.first)
        val m2 = JibeOtpFallback.extractOtpFromText("Msg Code: 908172 end", carrierRegex)
        assertEquals("908172", m2!!.first)

        // Malformed carrier regex fails safely without throwing
        assertNull(JibeOtpFallback.extractOtpFromText("Code: 123456", "[unclosed("))

        // 4. Binary DATA SMS on port 37273 encoded in UTF-16 (matching dtti.java:146)
        val utf16Bytes = "998877".toByteArray(StandardCharsets.UTF_16)
        val bin = JibeOtpFallback.classifyIncomingSms(binaryUserData = utf16Bytes, smsPort = 37273)
        assertEquals("998877", (bin as JibeOtpFallback.IncomingSmsClassification.OtpCode).otp)

        // Binary DATA SMS plain ASCII fallback
        val asciiBin = JibeOtpFallback.classifyIncomingSms(
            binaryUserData = "OTP-445566".toByteArray(StandardCharsets.UTF_8),
            smsPort = 37273,
            carrierOtpPattern = """OTP-(\d{6})""",
        )
        assertEquals("445566", (asciiBin as JibeOtpFallback.IncomingSmsClassification.OtpCode).otp)

        // 5. GSMA RCC.07 network-initiated reconfiguration SMS (dttm.a)
        val reconfig = JibeOtpFallback.classifyIncomingSms(
            textBody = "310240123456789-rcscfg",
            expectedImsi = "310240123456789",
        )
        assertTrue(reconfig is JibeOtpFallback.IncomingSmsClassification.ReconfigurationTrigger)
        assertEquals("-rcscfg", (reconfig as JibeOtpFallback.IncomingSmsClassification.ReconfigurationTrigger).suffix)

        // 6. Normal user SMS is untouched
        val normal = JibeOtpFallback.classifyIncomingSms(textBody = "Hey are we still meeting at 6pm?")
        assertTrue(normal is JibeOtpFallback.IncomingSmsClassification.NotProvisioningSms)
    }

    @Test fun otpVerifyRequestRequiresCookieAndSendsExactUppercaseOtpParam() {
        val cfg = JibeOtpFallback.OtpProvisioningConfig(
            acsBase = acsBase,
            device = sampleDevice,
            iidToken = "iid-abc",
            sessionId = "sess-otp-1",
            includeDroidGuard = true,
            salt = "salt-99",
        )

        // Missing cookies refused before network call (matching etrl.java:89-94)
        val emptyTransport = FakeTransport()
        val missing = JibeOtpFallback.submitOtp(cfg, "123456", JibeOtpFallback.CookieJar(), emptyTransport)
        assertTrue(missing is JibeOtpFallback.OtpVerifyOutcome.MissingCookies)
        assertEquals(0, emptyTransport.requests.size)

        // Valid cookies + DroidGuard + KDS params
        val cookies = JibeOtpFallback.CookieJar.fromSetCookies(listOf("JIBE_ACS_COOKIE=ck-live-9; Max-Age=600"))
        val transport = FakeTransport(Ts43HttpResponse(200, "text/xml", sampleConfigXml))
        var dgBinding: Map<String, String>? = null
        val verified = JibeOtpFallback.submitOtp(
            config = cfg,
            otp = "482910",
            cookies = cookies,
            transport = transport,
            runDroidGuard = { m -> dgBinding = m; "dg-tok-xyz" },
            kdsParams = linkedMapOf("home_kds" to "1"),
            requestSalt = "salt-99",
        )
        assertTrue(verified is JibeOtpFallback.OtpVerifyOutcome.Configured)
        val req = transport.requests.single()
        assertEquals("GET", req.method)
        assertTrue(req.url.contains("OTP=482910"))
        assertTrue(req.url.contains("home_kds=1"))
        assertEquals("JIBE_ACS_COOKIE=ck-live-9", req.header("Cookie"))
        assertEquals("dg-tok-xyz", req.header("Droid-Guard"))
        assertEquals("salt-99", req.header("Droid-Guard-Salt"))
        assertEquals("iid-abc", req.header("gmscore_instance_id_token"))
        assertNotNull(dgBinding)
        assertEquals(JibeProvisioning.sha384Hex("ck-live-9" + "salt-99"), dgBinding!!["JIBE_ACS_COOKIE"])
        assertEquals(JibeProvisioning.sha384Hex("sess-otp-1" + "salt-99"), dgBinding!!["PROVISIONING_SESSION_ID"])
        assertNull(dgBinding!!["GMSCORE_IID_TOKEN"])
    }

    @Test fun fullFallbackFlowHandlesImsi403ToMsisdnToOtpVerifyEndToEnd() {
        val transport = FakeTransport(
            // Step 1A (IMSI only) -> 403 triggers RequestWithMsisdnState
            Ts43HttpResponse(403, setCookies = listOf("PRE_CK=p1; Max-Age=600")),
            // Step 1B (MSISDN) -> 200 empty body + JIBE_ACS_COOKIE triggers WaitingForOtpState
            Ts43HttpResponse(200, "text/plain", "", listOf("JIBE_ACS_COOKIE=otp-session-cookie; Max-Age=600")),
            // Step 2 (VerifyOtp) -> 200 XML config
            Ts43HttpResponse(200, "text/xml", sampleConfigXml),
        )
        val cfg = JibeOtpFallback.OtpProvisioningConfig(
            acsBase = acsBase,
            device = sampleDevice,
            sessionId = "sess-e2e",
        )
        val res = JibeOtpFallback.provisionWithOtpFallback(
            config = cfg,
            transport = transport,
            obtainMsisdn = { "+15550101234" to JibeOtpFallback.MsisdnSource.MANUAL_ENTRY },
            awaitOtp = { port, sess ->
                assertEquals(0, port)
                assertEquals("sess-e2e", sess)
                "654321"
            },
        )
        assertTrue(res is JibeOtpFallback.FlowResult.Provisioned)
        val prov = res as JibeOtpFallback.FlowResult.Provisioned
        assertTrue(prov.usedOtp)
        assertEquals("otp-session-cookie", prov.cookies.jibeAcsCookie())
        assertEquals(3, transport.requests.size)

        // Verify Step 1A had no msisdn
        assertFalse(transport.requests[0].url.contains("msisdn="))
        // Verify Step 1B carried msisdn + msisdn_source_manual_entry + preserved PRE_CK
        assertTrue(transport.requests[1].url.contains("msisdn=%2B15550101234"))
        assertEquals("msisdn_source_manual_entry", transport.requests[1].header("msisdn_source"))
        assertEquals("PRE_CK=p1", transport.requests[1].header("Cookie"))
        // Verify Step 2 carried ?OTP=654321 + both preserved cookies including JIBE_ACS_COOKIE
        assertTrue(transport.requests[2].url.contains("OTP=654321"))
        assertTrue(transport.requests[2].header("Cookie")!!.contains("JIBE_ACS_COOKIE=otp-session-cookie"))
        assertTrue(transport.requests[2].header("Cookie")!!.contains("PRE_CK=p1"))
    }
}
