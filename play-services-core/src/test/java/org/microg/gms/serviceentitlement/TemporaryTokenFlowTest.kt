/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The two exchanges behind Google Messages' `requestRawResponseForGetPhoneNumberWithJustification`. */
class TemporaryTokenFlowTest {
    // What Google Messages sends (PEv2 GetTempToken), with synthetic device values.
    private val parameters = Ts43Parameters(
        entitlementVersion = "12.0",
        terminalId = "353627080000017",
        terminalVendor = "Google",
        terminalModel = "Pixel 8a",
        terminalSoftwareVersion = "16",
        appName = "messages-ts43-app-name",
        appIds = listOf("ap2014"),
        acceptContentType = CONTENT_TYPE_JSON,
        gid1 = "6D38",
    )
    private val operation = Ts43Operation(
        operation = "AcquireTemporaryToken",
        operationTargets = listOf("GetSubscriberInfo"),
        terminalIccid = "8901260123456789012",
    )
    private val temporaryTokenBody = """{"ap2014":{"TemporaryToken":"temp-token-1","TemporaryTokenExpiry":"2099-01-01T00:00:00Z"}}"""

    private fun run(transport: FakeTransport, sim: FakeSim = FakeSim(), clock: () -> Long = ticking()) =
        TemporaryTokenFlow.run(Ts43Client(sim, Ts43Server("https://es.example.test/ts43"), transport, "26.1.0", "en-US"), parameters, operation, clock)

    private fun ticking(): () -> Long {
        val times = ArrayDeque(listOf(1_000L, 1_250L, 1_300L, 1_420L))
        return { times.removeFirst() }
    }

    private fun failure(block: () -> Unit) = assertThrows(TemporaryTokenFailure::class.java) { block() }

    @Test
    fun `authenticates with EAP-AKA, then acquires the temporary token with the authentication token`() {
        val transport = FakeTransport(
            eapRelay(AkaVectors.CHALLENGE, "JSESSIONID=s1"),
            xmlConfiguration("auth-token-1"),
            Ts43HttpResponse(200, CONTENT_TYPE_JSON, temporaryTokenBody),
        )
        val result = run(transport)

        assertEquals(temporaryTokenBody, result.rawResponse)
        assertEquals(250, result.authenticationMillis)
        assertEquals(120, result.temporaryTokenMillis)

        val (challenge, answer, token) = transport.requests
        val first = queryOf(challenge.url)
        assertEquals("EAP_ID" to AkaVectors.IDENTITY, first.first())
        assertTrue("app" to "ap2014" in first)
        assertTrue(first.none { it.first == "operation" })
        assertEquals("$CONTENT_TYPE_EAP_RELAY_JSON, $CONTENT_TYPE_XML_CONNECTIVITY", answer.header("Accept"))

        val second = queryOf(token.url)
        assertEquals(listOf("IMSI" to AkaVectors.IMSI, "token" to "auth-token-1"), second.take(2))
        assertTrue("app" to "ap2014" in second)
        assertTrue("terminal_id" to "353627080000017" in second)
        assertTrue("GID1" to "6D38" in second)
        assertEquals(
            listOf("operation" to "AcquireTemporaryToken", "operation_targets" to "GetSubscriberInfo", "terminal_iccid" to "8901260123456789012"),
            second.takeLast(3)
        )
        assertEquals(CONTENT_TYPE_JSON, token.header("Accept"))
    }

    @Test
    fun `a configuration without a token fails in the authentication stage`() {
        val empty = Ts43HttpResponse(200, CONTENT_TYPE_XML_CONNECTIVITY, "<wap-provisioningdoc/>", retryAfter = "120")
        val e = failure { run(FakeTransport(eapRelay(AkaVectors.CHALLENGE), empty)) }
        assertEquals(ServiceEntitlementStatusCodes.MALFORMED_HTTP_RESPONSE, e.statusCode)
        assertEquals(TemporaryTokenFlow.STAGE_AUTHENTICATION, e.stage)
        // No HTTP failure, as Play services reports it: Messages' ineligible-status list must not see the 200.
        assertEquals(-1, e.httpStatus)
        assertEquals("", e.retryAfter)
        assertEquals("<wap-provisioningdoc/>", e.body)
        assertEquals("Empty authentication token", e.message)
    }

    @Test
    fun `a refused authentication keeps the server's HTTP status for Messages' eligibility check`() {
        val e = failure { run(FakeTransport(eapRelay(AkaVectors.CHALLENGE), Ts43HttpResponse(403, "text/plain", "forbidden", retryAfter = "60"))) }
        assertEquals(ServiceEntitlementStatusCodes.HTTP_FAILURE_STATUS, e.statusCode)
        assertEquals(TemporaryTokenFlow.STAGE_AUTHENTICATION, e.stage)
        assertEquals(403, e.httpStatus)
        assertEquals("60", e.retryAfter)
    }

    @Test
    fun `a refused temporary token fails in the temporary-token stage`() {
        val transport = FakeTransport(eapRelay(AkaVectors.CHALLENGE), xmlConfiguration(), Ts43HttpResponse(500, CONTENT_TYPE_JSON, "{}"))
        val e = failure { run(transport) }
        assertEquals(ServiceEntitlementStatusCodes.HTTP_FAILURE_STATUS, e.statusCode)
        assertEquals(TemporaryTokenFlow.STAGE_TEMPORARY_TOKEN, e.stage)
        assertEquals(500, e.httpStatus)
    }

    @Test
    fun `without the privileged phone permission the request fails as service not available`() {
        val sim = FakeSim().apply { denySubscriberId = true }
        val e = failure { run(FakeTransport(), sim) }
        assertEquals(ServiceEntitlementStatusCodes.SERVICE_NOT_AVAILABLE, e.statusCode)
        assertEquals(TemporaryTokenFlow.STAGE_AUTHENTICATION, e.stage)
        assertEquals(-1, e.httpStatus)
    }

    @Test
    fun `a SIM that cannot authenticate is reported as such`() {
        val sim = FakeSim().apply { denyIccAuthentication = true }
        val e = failure { run(FakeTransport(eapRelay(AkaVectors.CHALLENGE)), sim) }
        assertEquals(ServiceEntitlementStatusCodes.SIM_NOT_RESPONDING, e.statusCode)
        assertEquals(-1, e.httpStatus)
    }

    @Test
    fun `a JSON configuration token is accepted`() {
        val json = Ts43HttpResponse(200, CONTENT_TYPE_JSON, """{"Token":{"token":"json-token"}}""")
        val transport = FakeTransport(eapRelay(AkaVectors.CHALLENGE), json, Ts43HttpResponse(200, CONTENT_TYPE_JSON, temporaryTokenBody))
        run(transport)
        assertTrue("token" to "json-token" in queryOf(transport.requests[2].url))
    }
}
