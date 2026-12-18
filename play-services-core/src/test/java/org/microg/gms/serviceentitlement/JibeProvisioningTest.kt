/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class JibeProvisioningTest {
    @Test fun standardAcsOverrideIsBoundToTheCurrentSim() {
        val url = "https://config.rcs.mnc005.mcc208.pub.3gppnetwork.org/"
        assertEquals(URI(url), JibeProvisioning.overrideAcsUrl(url, "20805"))
        assertEquals(null, JibeProvisioning.overrideAcsUrl(url, "20806"))
        assertEquals(null, JibeProvisioning.overrideAcsUrl(url))
        for (bad in listOf(url + "other", url.replace("https:", "http:"),
                url.replace(".org/", ".org:8443/"), url.replace("config.", "other."))) {
            assertEquals(null, JibeProvisioning.overrideAcsUrl(bad, "20805"))
        }
    }

    @Test fun acsUrlDerivesJibeCloudHostFromSimOperator() {
        assertEquals(URI("https://rcs-acs-tmo-us.jibe.google.com/"), JibeProvisioning.acsUrl("310240"))
        assertEquals(URI("https://rcs-acs-tmo-us.jibe.google.com/"), JibeProvisioning.acsUrl("310260"))
        assertEquals(URI("https://acs-vzw-us.jibe.google.com/"), JibeProvisioning.acsUrl("311480"))
        assertEquals(URI("https://rcs-acs-att-us.jibe.google.com/"), JibeProvisioning.acsUrl("310410"))
        assertEquals(URI("https://config.rcs.mnc005.mcc208.jibecloud.net/"), JibeProvisioning.acsUrl("20805"))
    }

    @Test fun parseChallengeExtractsMethodChallengeNonceAndJibeCookie() {
        val xml = """<!-- Google Jibe ACS challenge --><client-authenticity-request xmlns="urn:gsma:params:xml:ns:cfg:clientauth:req">
            <method id="1" name="goog-droidguard"><param name="challenge">chal-uuid-1</param></method>
            <nonce>nonce-uuid-2</nonce>
            </client-authenticity-request>"""
        val parsed = JibeProvisioning.parseChallenge(
            xml,
            listOf("JIBE_ACS_COOKIE=cookie-val-xyz; Domain=config.rcs.mnc240.mcc310.jibecloud.net; Secure; HttpOnly"),
        )
        assertNotNull(parsed)
        assertEquals("1", parsed!!.methodId)
        assertEquals(null, JibeProvisioning.parseChallenge("<!DOCTYPE foo>$xml", emptyList()))
        assertEquals("chal-uuid-1", parsed.challenge)
        assertEquals("nonce-uuid-2", parsed.nonce)
        assertEquals("cookie-val-xyz", parsed.jibeCookieValue)
        assertEquals("JIBE_ACS_COOKIE=cookie-val-xyz", parsed.cookieHeader)
    }

    @Test fun v2ContentBindingUsesSha384AndEncodesExpectedProto() {
        val map = JibeProvisioning.droidGuardBindingMap(
            imsiParam = "310240000000000",
            iidToken = "iid-tok",
            jibeCookieValue = "cookie-1",
            sessionId = "sess-1",
            tempToken = "temp-1",
            challenge = "chal-1",
            salt = "salt-1",
        )
        assertEquals(JibeProvisioning.sha384Hex("salt-1"), map["DROIDGUARD_SALT"])
        assertEquals(JibeProvisioning.sha384Hex("com.google.android.apps.messaging" + "salt-1"), map["APP_NAME"])
        assertEquals(JibeProvisioning.sha384Hex("temp-1" + "salt-1"), map["SIM_AUTH_TEMP_TOKEN"])
        assertEquals(JibeProvisioning.sha384Hex("chal-1" + "salt-1"), map["DROIDGUARD_CHALLENGE"])
        assertEquals(96, map["DROIDGUARD_SALT"]!!.length)

        val proto = Base64.getDecoder().decode(JibeProvisioning.encodeAttestationProtoBase64("dg-res", "salt-1"))
        // tag 0x08 varint 2, tag 0x12 len 6 "dg-res", tag 0x1a len 6 "salt-1"
        val expected = byteArrayOf(0x08, 0x02, 0x12, 0x06) + "dg-res".toByteArray() + byteArrayOf(0x1a, 0x06) + "salt-1".toByteArray()
        assertEquals(expected.toList(), proto.toList())
    }

    @Test fun twoStepProvisioningSendsMultipartAndRedactsSecretsInSummary() {
        val challengeXml = """<client-authenticity-request xmlns="urn:gsma:params:xml:ns:cfg:clientauth:req">
            <method id="1" name="goog-droidguard"><param name="challenge">c-1</param></method>
            <nonce>n-1</nonce>
            </client-authenticity-request>"""
        val configXml = """<wap-provisioningdoc version="1.1">
            <characteristic type="VERS"><parm name="version" value="1"/><parm name="validity" value="86400"/></characteristic>
            <characteristic type="APPLICATION">
              <parm name="AppID" value="ap2002"/>
              <parm name="UserPwd" value="super-secret-pwd"/>
              <parm name="Public_User_Identity" value="sip:+15551234567@jibe.test"/>
              <parm name="AuthType" value="Digest"/>
            </characteristic></wap-provisioningdoc>"""
        val transport = FakeTransport(
            Ts43HttpResponse(200, "text/xml", challengeXml, listOf("JIBE_ACS_COOKIE=ck-1; Secure")),
            Ts43HttpResponse(200, "text/xml", configXml),
        )
        var capturedMap: Map<String, String>? = null
        val res = JibeProvisioning.provision(
            acsBase = URI("https://config.rcs.mnc240.mcc310.jibecloud.net/"),
            device = JibeProvisioning.DeviceParams("310240", "310240123456789", "6D38", "Google", "Pixel 7a", "16"),
            iidToken = "iid-1",
            transport = transport,
            acquireTempToken = { "ts43-temp-token" },
            runDroidGuard = { m -> capturedMap = m; "dg-result-token" },
            salt = "s1",
            sessionId = "sess1",
            boundary = "===b1",
        )
        assertEquals(200, res.step1Http)
        assertEquals(200, res.step2Http)
        assertTrue(res.hasChallenge)
        assertNotNull(capturedMap)
        assertEquals(2, transport.requests.size)
        val req2 = transport.requests[1]
        assertEquals("POST", req2.method)
        assertEquals("sess1", req2.header("rcs_engine_session_id"))
        assertEquals("JIBE_ACS_COOKIE=ck-1", req2.header("Cookie"))
        assertEquals("PUBLIC", req2.header("client_channel"))
        assertEquals("IM-client/OMA1.0 Google/Pixel_7a-16 Goog/messages.android_20261027_00_rc00", req2.header("User-Agent"))
        assertEquals("multipart/form-data; boundary=\"===b1\"", req2.header("Content-Type"))
        assertTrue(req2.body!!.contains("name=\"as_temp_token\"\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\nts43-temp-token\r\n"))
        assertTrue(req2.body!!.contains("name=\"client_authenticity_result_1\""))
        assertTrue(res.summary.contains("version=1"))
        assertTrue(res.summary.contains("AuthType=Digest"))
        assertFalse(res.summary.contains("super-secret-pwd"))
        assertFalse(res.summary.contains("15551234567"))
    }

    @Test fun twoStepProvisioningAttachesMlsParticipantKeyProofOnStep2() {
        val gen = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        val kp = gen.generateKeyPair()
        val mlsKey = JibeProvisioning.MlsParticipantKey(kp.public.encoded, kp.private.encoded)
        val challengeXml = """<client-authenticity-request xmlns="urn:gsma:params:xml:ns:cfg:clientauth:req">
            <method id="1" name="goog-droidguard"><param name="challenge">c-mls</param></method>
            <nonce>nonce-mls-123</nonce>
            </client-authenticity-request>"""
        val configXml = """<wap-provisioningdoc version="1.1">
            <characteristic type="VERS"><parm name="version" value="1"/><parm name="validity" value="86400"/></characteristic>
            </wap-provisioningdoc>"""
        val transport = FakeTransport(
            Ts43HttpResponse(200, "text/xml", challengeXml, listOf("JIBE_ACS_COOKIE=ck-mls; Secure")),
            Ts43HttpResponse(200, "text/xml", configXml),
        )
        val res = JibeProvisioning.provision(
            acsBase = URI("https://rcs-acs-tmo-us.jibe.google.com/"),
            device = JibeProvisioning.DeviceParams("310240", "310240123456789", "6D38", "Google", "Pixel 8a", "16"),
            iidToken = "iid-mls",
            transport = transport,
            acquireTempToken = { "ts43-temp-mls" },
            runDroidGuard = { "dg-mls" },
            mlsParticipantKey = mlsKey,
        )
        assertEquals(200, res.step2Http)
        assertTrue(res.diag.contains("mlsKey=true"))
        val req2Url = transport.requests[1].url
        val query = URI(req2Url).rawQuery.split("&").associate {
            val idx = it.indexOf('=')
            it.substring(0, idx) to it.substring(idx + 1)
        }
        assertEquals("2", query["home_kds"])
        val b64Url = Base64.getUrlDecoder()
        assertEquals(kp.public.encoded.toList(), b64Url.decode(query["participant_public_key"]!!).toList())
        val sigBytes = b64Url.decode(query["participant_key_signed_nonce"]!!)
        val verify = Signature.getInstance("SHA256withECDSA")
        verify.initVerify(kp.public)
        verify.update(
            JibeProvisioning.encodeMlsSignWithLabelContent(
                JibeProvisioning.MLS_ACS_PARTICIPANT_KEY_PROOF_LABEL,
                "nonce-mls-123".toByteArray(StandardCharsets.UTF_8),
            ),
        )
        assertTrue("RFC 9420 SignWithLabel ECDSA signature over nonce must verify", verify.verify(sigBytes))
        assertTrue(JibeProvisioning.mlsParticipantKeyHash(kp.public.encoded).length == 43)
    }
}
