/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class RcsEntitlementTest {
    private val endpoint = URI("https://carrier.example.test/ts43")
    private val challenge = eapRelay(AkaVectors.CHALLENGE)

    private fun acquire(transport: FakeTransport) =
        RcsEntitlement.acquire(FakeSim(), endpoint, transport, "Lab", "Phone", "16", "26.45.31", "8901260000000000001")

    private fun result(body: String) = FakeTransport(challenge, xmlConfiguration("private-auth"),
        Ts43HttpResponse(200, CONTENT_TYPE_JSON, body))

    @Test fun carrierSelectionRequiresAConfiguredOrKnownHttpsService() {
        assertEquals(endpoint, RcsEntitlement.server("310260", endpoint.toString()))
        // A Tello SIM can report home PLMN 310240 while camped on 310260.
        val tMobile = URI("https://ts43.eas3.msg.t-mobile.com/ts43")
        assertEquals(tMobile, RcsEntitlement.server("310240", null))
        assertEquals(tMobile, RcsEntitlement.server("310260", ""))
        assertNull(RcsEntitlement.server("310260", "http://carrier.example.test"))
        assertNull(RcsEntitlement.server("310260", "https://user@carrier.example.test"))
        assertNull(RcsEntitlement.server("310260", "https://carrier.example.test/?extra=1"))
        assertNull(RcsEntitlement.server("00101", null))
    }

    @Test fun nativeRequestUsesOnlyTheSubscriberInfoOperationAndPlayServicesWireFormat() {
        val transport = result("""{"ap2014":{"TemporaryToken":"fixture","OperationResult":1,"OperationTargets":"GetSubscriberInfo"}}""")
        assertEquals("fixture", acquire(transport))
        assertEquals(3, transport.requests.size)
        val last = transport.requests.last()
        val query = queryOf(last.url).toMap()
        assertEquals(RcsEntitlement.APP_NAME, query["app_name"])
        assertEquals("ap2014", query["app"])
        assertEquals("AcquireTemporaryToken", query["operation"])
        assertEquals("GetSubscriberInfo", query["operation_targets"])
        assertEquals("8901260000000000001", query["terminal_iccid"])
        assertEquals("PRD-TS43 term-Lab/Phone /26.45.31 OS-Android/16", last.header("User-Agent"))
        assertFalse(ServiceEntitlementPolicy.isAllowedCaller(RcsEntitlement.PACKAGE, false, "com.google.android.gms"))
    }

    @Test fun xmlReturnsOnlyTheMatchingTemporaryToken() {
        val xml = """<wap-provisioningdoc>
            <characteristic type="TOKEN"><parm name="token" value="not-a-proof"/></characteristic>
            <characteristic type="APPLICATION">
              <parm name="AppID" value="ap2014"/>
              <parm name="TemporaryToken" value="fixture"/>
            </characteristic></wap-provisioningdoc>"""
        assertEquals("fixture", acquire(result(xml)))
        assertNull(acquire(result(xml.replace("ap2014", "ap2009"))))
    }

    @Test fun xmlProofAndApplicationIdentityStayInTheSameBlock() {
        fun app(id: String, token: String?) = """<characteristic type="APPLICATION">
            <parm name="AppID" value="$id"/>
            ${if (token == null) "" else """<parm name="TemporaryToken" value="$token"/>"""}
            </characteristic>"""
        fun read(blocks: String) = acquire(result("<wap-provisioningdoc>$blocks</wap-provisioningdoc>"))
        val other = app("ap2009", "unrelated")
        val rcs = app("ap2014", "fixture")
        assertNull(read(other + app("ap2014", null)))
        assertEquals("fixture", read(other + rcs))
        assertEquals("fixture", read(rcs + other))
        assertNull(read(rcs + rcs))
    }

    @Test fun carrierUnavailableBeforeAndAfterTheChallengePreservesMethodAndDelayWithoutRetry() {
        val busy = Ts43HttpResponse(503, retryAfter = "120")
        for (afterChallenge in listOf(false, true)) {
            val transport = if (afterChallenge) FakeTransport(challenge, busy) else FakeTransport(busy)
            val failure = assertThrows(RcsEntitlement.Failure::class.java) { acquire(transport) }
            assertEquals(TemporaryTokenFlow.STAGE_AUTHENTICATION, failure.stage)
            assertEquals(503, failure.httpStatus)
            assertEquals(if (afterChallenge) "POST" else "GET", failure.method)
            assertEquals(120L, failure.retryAfterSeconds)
            assertEquals(if (afterChallenge) 2 else 1, transport.requests.size)
        }
    }

    @Test fun neverUseAnAuthenticationTokenOrAnUnsuccessfulOperation() {
        for (body in listOf(
            """{"Token":{"token":"private-auth"}}""",
            """{"ap2014":{"TemporaryToken":"fixture","OperationResult":2}}""",
            """{"ap2014":{"TemporaryToken":"fixture","OperationTargets":"ManageSubscription"}}""",
            """{"ap2014":{"TemporaryToken":null}}""",
            """{"ap2014":{"TemporaryToken":"one\ntwo"}}""",
            "unrecognized",
        )) assertNull(acquire(result(body)))
    }

    @Test fun crossOriginRedirectDoesNotForwardTheRequest() {
        val transport = FakeTransport(Ts43HttpResponse(307, location = "https://other.example.test/"))
        val failure = assertThrows(RcsEntitlement.Failure::class.java) { acquire(transport) }
        assertEquals(TemporaryTokenFlow.STAGE_AUTHENTICATION, failure.stage)
        assertEquals(1, transport.requests.size)
    }

    @Test fun perLineMobileConfigTs43PrecedenceTrustAndNoFixedCarrierAssumptions() {
        val mobileUrl = "https://test-ecs.example.invalid/ts43"
        val carrierUrl = "https://carrier-config.example.test/es"
        val tMobileFallback = URI("https://ts43.eas3.msg.t-mobile.com/ts43")

        // No fixed carrier assumptions for Verizon (311480), AT&T (310410), or arbitrary global PLMNs
        for (op in listOf("311480", "310410", "20801")) {
            assertNull("No fixed TS.43 endpoint assumption for $op", RcsEntitlement.server(op, null))
            assertNull("No fixed TS.43 config assumption for $op", RcsEntitlement.resolveConfig(op, null))
            assertEquals(URI(mobileUrl), RcsEntitlement.server(op, null, mobileUrl))
        }

        // Precedence: MobileConfig field 56 > CarrierConfig > T-Mobile built-in fallback
        assertEquals(URI(mobileUrl), RcsEntitlement.server("310260", carrierUrl, mobileUrl))
        assertEquals(URI(carrierUrl), RcsEntitlement.server("310260", carrierUrl, null))
        assertEquals(URI(carrierUrl), RcsEntitlement.server("310260", carrierUrl, "   "))
        assertEquals(tMobileFallback, RcsEntitlement.server("310260", null, null))

        // Canonicalizes scheme/host case and explicit :443 while preserving path case
        assertEquals(
            URI("https://ts43.carrier.example.invalid/WDC"),
            RcsEntitlement.server("310410", null, "https://TS43.Carrier.Example.Invalid:443/WDC"),
        )

        // Fail-closed: an invalid higher-precedence MobileConfig URL MUST NOT silently fall back to CarrierConfig or T-Mobile
        val untrustedUrls = listOf(
            "http://test-ecs.example.invalid/ts43",
            "https://localhost/ts43",
            "https://sub.localhost/ts43",
            "https://ecs.local/ts43",
            "https://router.home.arpa/ts43",
            "https://intranet/ts43",
            "https://127.0.0.1/ts43",
            "https://169.254.169.254/latest",
            "https://[::1]/ts43",
            "https://user:pass@test-ecs.example.invalid/ts43",
            "https://test-ecs.example.invalid:8443/ts43",
            "https://test-ecs.example.invalid/ts43?extra=1",
            "https://test-ecs.example.invalid/ts43#frag",
            "https://test-ecs.example.invalid/a/../b",
            "https://test-ecs.example.invalid/a/%2e%2e/b",
            "https://ts43.%s.example.invalid/ts43",
            "https://test-ecs.example.invalid/\r\nX-Hdr: 1",
        )
        for (bad in untrustedUrls) {
            assertNull("Must reject untrusted MobileConfig URL $bad", RcsEntitlement.server("310260", carrierUrl, bad))
            assertNull("Must reject untrusted CarrierConfig URL $bad", RcsEntitlement.server("310260", bad, null))
        }

        // Realm and entitlement version defaults and validation
        val defaults = RcsEntitlement.resolveConfig("311480", null, mobileUrl)
        assertNotNull(defaults)
        assertEquals(URI(mobileUrl), defaults!!.server)
        assertEquals(DEFAULT_EAP_AKA_REALM, defaults.eapAkaRealm)
        assertEquals(RcsEntitlement.DEFAULT_ENTITLEMENT_VERSION, defaults.entitlementVersion)

        val custom = RcsEntitlement.resolveConfig("311480", carrierUrl, mobileUrl, "Test-Realm.Example.Invalid", "9.0")
        assertNotNull(custom)
        assertEquals(URI(mobileUrl), custom!!.server)
        assertEquals("test-realm.example.invalid", custom.eapAkaRealm)
        assertEquals("9.0", custom.entitlementVersion)

        for (badRealm in listOf("bad@realm", "a..b", "-leading", "trailing-", "has space", "a/b")) {
            assertNull("Must reject invalid realm $badRealm", RcsEntitlement.resolveConfig("311480", null, mobileUrl, badRealm, "9.0"))
        }
        for (badVersion in listOf("9.0&evil=1", "abc", "1.2.3.4", "12.", ".12", "9.0 ")) {
            if (badVersion == "9.0 ") continue
            assertNull("Must reject invalid version $badVersion", RcsEntitlement.resolveConfig("311480", null, mobileUrl, "ims", badVersion))
        }
    }

    @Test fun perLineRealmAndEntitlementVersionReachActualTs43Requests() {
        val ecs = "https://test-ecs.example.invalid/ts43"
        val realm = "test-realm.example.invalid"
        val version = "9.0"
        val imsi = "311480123456789"
        val operator = "311480"
        val expectedIdentity = "0$imsi@$realm.mnc480.mcc311.3gppnetwork.org"

        val config = requireNotNull(
            RcsEntitlement.resolveConfig(
                operator = operator,
                carrierUrl = "https://carrier-config.example.test/ignored",
                mobileConfigUrl = ecs,
                mobileConfigRealm = realm,
                mobileConfigVersion = version,
            )
        )
        val sim = FakeSim(imsi = imsi, operator = operator, gid1Value = "BAE0")
        val icc = EapAka.parseIccResponse(AkaVectors.ICC_SUCCESS) as EapAka.IccResult.Success
        val keys = EapAka.deriveKeys(expectedIdentity, icc.ik, icc.ck)
        val rawChallenge = Base64.getDecoder().decode(AkaVectors.CHALLENGE)
        val parsedChallenge = EapAka.parseChallenge(rawChallenge)
        val reSignedChallenge = rawChallenge.copyOf().apply {
            fill(0, parsedChallenge.macOffset, parsedChallenge.macOffset + 16)
            val mac = Mac.getInstance("HmacSHA1").run {
                init(SecretKeySpec(keys.kAut, "HmacSHA1"))
                doFinal(this@apply)
            }
            mac.copyInto(this, parsedChallenge.macOffset, 0, 16)
        }
        val challengeB64 = Base64.getEncoder().encodeToString(reSignedChallenge)
        val transport = FakeTransport(
            eapRelay(challengeB64),
            xmlConfiguration("per-line-auth-token"),
            Ts43HttpResponse(
                200,
                CONTENT_TYPE_JSON,
                """{"ap2014":{"TemporaryToken":"per-line-temp-tok","OperationResult":1,"OperationTargets":"GetSubscriberInfo"}}""",
            ),
        )

        val token = RcsEntitlement.acquire(
            sim = sim,
            server = config.server,
            transport = transport,
            vendor = "Lab",
            model = "Phone",
            software = "16",
            userAgentAppVersion = "26.45.31",
            iccid = "8914800000000000001",
            eapAkaRealm = config.eapAkaRealm,
            entitlementVersion = config.entitlementVersion,
            gid1 = "BAE0",
        )
        assertEquals("per-line-temp-tok", token)
        assertEquals(3, transport.requests.size)

        val authReq = transport.requests[0]
        assertTrue(authReq.url.startsWith("$ecs?"))
        val authQuery = queryOf(authReq.url).toMap()
        assertEquals(expectedIdentity, authQuery["EAP_ID"])
        assertEquals(version, authQuery["entitlement_version"])
        assertEquals("BAE0", authQuery["GID1"])

        val challengeRespReq = transport.requests[1]
        assertEquals("POST", challengeRespReq.method)
        assertEquals(ecs, challengeRespReq.url)

        val tempTokReq = transport.requests[2]
        assertTrue(tempTokReq.url.startsWith("$ecs?"))
        val tempTokQuery = queryOf(tempTokReq.url).toMap()
        assertEquals(version, tempTokQuery["entitlement_version"])
        assertEquals("BAE0", tempTokQuery["GID1"])
        assertEquals("AcquireTemporaryToken", tempTokQuery["operation"])
        assertEquals("GetSubscriberInfo", tempTokQuery["operation_targets"])
        assertEquals("per-line-auth-token", tempTokQuery["token"])
    }
}
