/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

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
}
