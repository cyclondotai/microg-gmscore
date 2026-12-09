/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class Ts43ClientTest {
    private val serverUrl = "https://es.example.test/ts43"
    private val parameters = Ts43Parameters(
        entitlementVersion = "12.0",
        terminalVendor = "Google",
        terminalModel = "Pixel 9 Pro Fold",
        terminalSoftwareVersion = "16",
        appName = "test-app-name",
        appIds = listOf("ap2014"),
        acceptContentType = CONTENT_TYPE_XML_CONNECTIVITY,
    )

    private fun client(sim: Ts43Sim, transport: Ts43Transport, server: Ts43Server = Ts43Server(serverUrl, clientTs43 = "CLIENT-TS43")) =
        Ts43Client(sim, server, transport, userAgentAppVersion = "26.1.0", languageTag = "en-US")

    private fun failure(block: () -> Unit) = assertThrows(Ts43Exception::class.java) { block() }

    @Test
    fun `full EAP-AKA authentication relays the challenge and returns the configuration`() {
        val sim = FakeSim()
        val transport = FakeTransport(
            eapRelay(AkaVectors.CHALLENGE, "JSESSIONID=abc123; Path=/; Domain=es.example.test; Secure", "route=r7"),
            xmlConfiguration(),
        )
        val response = client(sim, transport).queryEntitlementStatus(parameters)

        assertEquals(xmlConfiguration().body, response.body)
        assertEquals(listOf(AkaVectors.ICC_CHALLENGE), sim.challenges)
        val (first, second) = transport.requests
        assertEquals("GET", first.method)
        assertTrue(first.url.startsWith("$serverUrl?EAP_ID="))
        assertEquals(
            listOf(
                "EAP_ID" to AkaVectors.IDENTITY,
                "terminal_id" to "353627080000017",
                "GID1" to "6D38",
                "app_name" to "test-app-name",
                "app" to "ap2014",
                "terminal_vendor" to "Goog",
                "terminal_model" to "Pixel 9 Pr",
                "terminal_sw_version" to "16",
                "vers" to "0",
                "entitlement_version" to "12.0",
            ), queryOf(first.url)
        )
        assertEquals(CONTENT_TYPE_EAP_RELAY_JSON, first.header("Accept"))
        assertEquals("PRD-TS43 term-Goog/Pixel 9 Pr CLIENT-TS43/26.1.0 OS-Android/16", first.header("User-Agent"))
        assertEquals("en-US", first.header("Accept-Language"))
        assertNull(first.body)

        assertEquals("POST", second.method)
        assertEquals(serverUrl, second.url)
        assertEquals(CONTENT_TYPE_EAP_RELAY_JSON, second.header("Content-Type"))
        assertEquals("$CONTENT_TYPE_EAP_RELAY_JSON, $CONTENT_TYPE_XML_CONNECTIVITY", second.header("Accept"))
        assertEquals(listOf("JSESSIONID=abc123", "route=r7"), second.headers("Cookie"))
        assertEquals(AkaVectors.RESPONSE, JSONObject(second.body!!).getString("eap-relay-packet"))
        assertFalse(second.body!!.contains("\\/"))
    }

    @Test
    fun `cookies are sent in one header when the server needs them flattened`() {
        val transport = FakeTransport(eapRelay(AkaVectors.CHALLENGE, "a=1", "b=2"), xmlConfiguration())
        client(FakeSim(), transport, Ts43Server(serverUrl, preflattenCookies = true)).queryEntitlementStatus(parameters)
        assertEquals(listOf("a=1; b=2"), transport.requests[1].headers("Cookie"))
    }

    @Test
    fun `cookies go back as Play services sends them, RFC 2965 cookies quoted`() {
        val transport = FakeTransport(
            eapRelay(AkaVectors.CHALLENGE, "SESSION=s1; Max-Age=600; Path=/ts43", "LB=n2; Expires=Wed, 09 Jun 2027 10:18:14 GMT; Domain=es.example.test", "V=v3; Version=1; Path=/"),
            xmlConfiguration(),
        )
        client(FakeSim(), transport).queryEntitlementStatus(parameters)
        assertEquals(listOf("SESSION=\"s1\"", "LB=n2", "V=\"v3\""), transport.requests[1].headers("Cookie"))
    }

    @Test
    fun `HTTP POST mode sends the parameters as JSON`() {
        val transport = FakeTransport(eapRelay(AkaVectors.CHALLENGE), xmlConfiguration())
        val server = Ts43Server("https://es.example.test/ts43/", useHttpPost = true)
        client(FakeSim(), transport, server).queryEntitlementStatus(parameters.copy(appIds = listOf("ap2004", "ap2005")))

        val first = transport.requests[0]
        assertEquals("POST", first.method)
        assertEquals("https://es.example.test/ts43/", first.url)
        assertEquals(CONTENT_TYPE_JSON, first.header("Content-Type"))
        assertFalse(first.body!!.contains("\\/"))
        val body = JSONObject(first.body!!)
        assertEquals(AkaVectors.IDENTITY, body.getString("EAP_ID"))
        assertEquals("[ap2004,ap2005]", body.getString("app"))
        assertEquals("12.0", body.getString("entitlement_version"))
        assertEquals("0", body.getString("vers"))
    }

    @Test
    fun `a synchronization failure sends AUTS and answers the next challenge`() {
        val sim = FakeSim(iccAnswers = listOf(AkaVectors.ICC_SYNCHRONIZATION_FAILURE, AkaVectors.ICC_SUCCESS))
        val transport = FakeTransport(eapRelay(AkaVectors.CHALLENGE, "s=1"), eapRelay(AkaVectors.CHALLENGE), xmlConfiguration())
        val response = client(sim, transport).queryEntitlementStatus(parameters)

        assertEquals(xmlConfiguration().body, response.body)
        val sync = transport.requests[1]
        assertEquals(AkaVectors.SYNCHRONIZATION_FAILURE, JSONObject(sync.body!!).getString("eap-relay-packet"))
        assertEquals(CONTENT_TYPE_EAP_RELAY_JSON, sync.header("Accept"))
        assertEquals(listOf("s=1"), sync.headers("Cookie"))
        assertEquals(AkaVectors.RESPONSE, JSONObject(transport.requests[2].body!!).getString("eap-relay-packet"))
        assertEquals(listOf("s=1"), transport.requests[2].headers("Cookie"))
    }

    @Test
    fun `a server that keeps challenging fails after three more challenges`() {
        val sim = FakeSim(iccAnswers = List(4) { AkaVectors.ICC_SUCCESS })
        val transport = FakeTransport(*Array(5) { eapRelay(AkaVectors.CHALLENGE) })
        val e = failure { client(sim, transport).queryEntitlementStatus(parameters) }
        assertEquals(Ts43Error.EAP_AKA_FAILURE, e.error)
        assertEquals(5, transport.requests.size)
    }

    @Test
    fun `repeated synchronization failures fail`() {
        val sim = FakeSim(iccAnswers = List(4) { AkaVectors.ICC_SYNCHRONIZATION_FAILURE })
        val transport = FakeTransport(*Array(5) { eapRelay(AkaVectors.CHALLENGE) })
        val e = failure { client(sim, transport).queryEntitlementStatus(parameters) }
        assertEquals(Ts43Error.EAP_AKA_SYNCHRONIZATION_FAILURE, e.error)
    }

    @Test
    fun `an HTTP error keeps its status, Retry-After and body`() {
        val transport = FakeTransport(Ts43HttpResponse(503, "text/plain", "busy", retryAfter = "120"))
        val e = failure { client(FakeSim(), transport).queryEntitlementStatus(parameters) }
        assertEquals(Ts43Error.HTTP_STATUS_NOT_SUCCESS, e.error)
        assertEquals(503, e.httpStatus)
        assertEquals("120", e.retryAfter)
        assertEquals("busy", e.body)
    }

    @Test
    fun `a 403 on the challenge response is an HTTP failure`() {
        val transport = FakeTransport(eapRelay(AkaVectors.CHALLENGE), Ts43HttpResponse(403, CONTENT_TYPE_JSON, "{}"))
        val e = failure { client(FakeSim(), transport).queryEntitlementStatus(parameters) }
        assertEquals(Ts43Error.HTTP_STATUS_NOT_SUCCESS, e.error)
        assertEquals(403, e.httpStatus)
    }

    @Test
    fun `temporary redirects are followed with the original query`() {
        val transport = FakeTransport(
            Ts43HttpResponse(307, location = "https://es2.example.test/entitlement"),
            Ts43HttpResponse(308, location = "/v2/entitlement"),
            eapRelay(AkaVectors.CHALLENGE),
            xmlConfiguration(),
        )
        client(FakeSim(), transport).queryEntitlementStatus(parameters)
        val query = transport.requests[0].url.substringAfter('?')
        assertEquals("https://es2.example.test/entitlement?$query", transport.requests[1].url)
        assertEquals("https://es2.example.test/v2/entitlement?$query", transport.requests[2].url)
        assertEquals(transport.requests[0].headers, transport.requests[1].headers)
        assertEquals(serverUrl, transport.requests[3].url)
    }

    @Test
    fun `more than five redirects fail with the redirect status`() {
        val transport = FakeTransport(*Array(6) { Ts43HttpResponse(307, location = "https://es.example.test/loop") })
        val e = failure { client(FakeSim(), transport).queryEntitlementStatus(parameters) }
        assertEquals(Ts43Error.HTTP_STATUS_NOT_SUCCESS, e.error)
        assertEquals(307, e.httpStatus)
        assertEquals(6, transport.requests.size)
    }

    @Test
    fun `a 302 is success with an empty body`() {
        val transport = FakeTransport(Ts43HttpResponse(302, "text/html", "<html>moved</html>", location = "https://elsewhere.example.test/"))
        val response = client(FakeSim(), transport).queryEntitlementStatus(parameters.copy(authenticationToken = "t"))
        assertEquals(302, response.code)
        assertEquals("", response.body)
        assertEquals(1, transport.requests.size)
    }

    @Test
    fun `an unreachable server is not connectable`() {
        val e = failure { client(FakeSim(), FakeTransport(IOException("connection refused"))).queryEntitlementStatus(parameters) }
        assertEquals(Ts43Error.SERVER_NOT_CONNECTABLE, e.error)
        assertEquals(0, e.httpStatus)
    }

    @Test
    fun `no permission for the IMSI fails before any request`() {
        val sim = FakeSim().apply { denySubscriberId = true }
        val transport = FakeTransport()
        val e = failure { client(sim, transport).queryEntitlementStatus(parameters) }
        assertEquals(Ts43Error.PHONE_NOT_AVAILABLE, e.error)
        assertTrue(e.cause is SecurityException)
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun `no permission for SIM authentication is a SIM failure`() {
        val sim = FakeSim().apply { denyIccAuthentication = true }
        val e = failure { client(sim, FakeTransport(eapRelay(AkaVectors.CHALLENGE))).queryEntitlementStatus(parameters) }
        assertEquals(Ts43Error.ICC_AUTHENTICATION_NOT_AVAILABLE, e.error)
        assertTrue(e.cause is SecurityException)
    }

    @Test
    fun `a SIM that does not answer is a SIM failure`() {
        val sim = FakeSim(iccAnswers = listOf(null))
        val e = failure { client(sim, FakeTransport(eapRelay(AkaVectors.CHALLENGE))).queryEntitlementStatus(parameters) }
        assertEquals(Ts43Error.ICC_AUTHENTICATION_NOT_AVAILABLE, e.error)
    }

    @Test
    fun `a first response without a challenge is malformed`() {
        val e = failure { client(FakeSim(), FakeTransport(xmlConfiguration())).queryEntitlementStatus(parameters) }
        assertEquals(Ts43Error.MALFORMED_HTTP_RESPONSE, e.error)
        assertEquals(200, e.httpStatus)
    }

    @Test
    fun `an unknown content type is malformed`() {
        val e = failure { client(FakeSim(), FakeTransport(Ts43HttpResponse(200, "text/plain", "hello"))).queryEntitlementStatus(parameters) }
        assertEquals(Ts43Error.MALFORMED_HTTP_RESPONSE, e.error)
    }

    @Test
    fun `broken JSON is malformed`() {
        val e = failure { client(FakeSim(), FakeTransport(Ts43HttpResponse(200, CONTENT_TYPE_EAP_RELAY_JSON, "{\"eap-relay"))).queryEntitlementStatus(parameters) }
        assertEquals(Ts43Error.MALFORMED_HTTP_RESPONSE, e.error)
    }

    @Test
    fun `an ODSA operation with an authentication token uses IMSI and token`() {
        val transport = FakeTransport(Ts43HttpResponse(200, CONTENT_TYPE_JSON, """{"ap2014":{"TemporaryToken":"tt"}}"""))
        val operation = Ts43Operation(
            operation = "AcquireTemporaryToken",
            operationTargets = listOf("GetSubscriberInfo", "GetPhoneNumber"),
            terminalIccid = "8901260123456789012",
            targetTerminalIds = listOf("111", "222"),
        )
        val response = client(FakeSim(), transport)
            .performOdsaOperation(parameters.copy(authenticationToken = "auth-token-1", acceptContentType = CONTENT_TYPE_JSON), operation)

        assertEquals("""{"ap2014":{"TemporaryToken":"tt"}}""", response.body)
        val request = transport.requests.single()
        assertEquals(CONTENT_TYPE_JSON, request.header("Accept"))
        val query = queryOf(request.url)
        assertEquals(listOf("IMSI" to AkaVectors.IMSI, "token" to "auth-token-1"), query.take(2))
        assertEquals(
            listOf(
                "operation" to "AcquireTemporaryToken",
                "operation_targets" to "GetSubscriberInfo,GetPhoneNumber",
                "terminal_iccid" to "8901260123456789012",
                "target_terminal_imeis" to "111",
                "target_terminal_imeis" to "222",
            ), query.drop(query.indexOfFirst { it.first == "operation" })
        )
    }

    @Test
    fun `a temporary token authenticates without EAP-AKA or IMSI`() {
        val sim = FakeSim().apply { denySubscriberId = true }
        val transport = FakeTransport(xmlConfiguration())
        client(sim, transport).queryEntitlementStatus(parameters.copy(temporaryToken = "temp"))
        assertEquals("temporary_token" to "temp", queryOf(transport.requests.single().url).first())
    }

    @Test
    fun `optional device values come from the SIM's phone and are left out when unreadable`() {
        val transport = FakeTransport(xmlConfiguration())
        client(FakeSim().apply { denyImei = true; gid1Value = null }, transport).queryEntitlementStatus(parameters.copy(authenticationToken = "t"))
        val query = queryOf(transport.requests.single().url)
        assertTrue("terminal_id" to "" in query)
        assertFalse(query.any { it.first == "GID1" })

        val older = FakeTransport(xmlConfiguration())
        client(FakeSim(), older).queryEntitlementStatus(parameters.copy(authenticationToken = "t", entitlementVersion = "2.0", terminalId = "490154203237518"))
        val olderQuery = queryOf(older.requests.single().url)
        assertTrue("terminal_id" to "490154203237518" in olderQuery)
        assertFalse("the SIM's GID1 is read from version 12 on", olderQuery.any { it.first == "GID1" })
    }

    @Test
    fun `the caller's GID1 is sent at any entitlement version`() {
        for (version in listOf("2.0", "8", "12.0")) {
            val transport = FakeTransport(xmlConfiguration())
            client(FakeSim(), transport).queryEntitlementStatus(parameters.copy(authenticationToken = "t", entitlementVersion = version, gid1 = "BA01"))
            val gid1 = queryOf(transport.requests.single().url).filter { it.first == "GID1" }
            assertEquals("version $version", listOf("GID1" to "BA01"), gid1)
        }
    }

    @Test
    fun `query values are percent-encoded like android net Uri`() {
        assertEquals("a%20b%2Bc%40d.e_f-g~h!i'j(k)l*m%2F%3F%26%3D%C3%A9", Ts43Client.encode("a b+c@d.e_f-g~h!i'j(k)l*m/?&=é"))
        assertEquals("https://x.test/p?k=1&a=b", Ts43Client.withQuery("https://x.test/p?k=1", listOf("a" to "b")))
        assertEquals("https://x.test/p?a=b", Ts43Client.withQuery("https://x.test/p?", listOf("a" to "b")))
        assertEquals(12, Ts43Client.majorVersion("12.0"))
        assertEquals(0, Ts43Client.majorVersion(""))
    }

    @Test
    fun `a challenge with a tampered AT_MAC is rejected before sending AT_RES`() {
        val raw = java.util.Base64.getDecoder().decode(AkaVectors.CHALLENGE)
        val challenge = EapAka.parseChallenge(raw)
        val tampered = raw.copyOf().apply { this[challenge.macOffset] = (this[challenge.macOffset].toInt() xor 0x01).toByte() }
        val transport = FakeTransport(eapRelay(java.util.Base64.getEncoder().encodeToString(tampered)))
        val error = assertThrows(Ts43Exception::class.java) { client(FakeSim(), transport).queryEntitlementStatus(parameters) }
        assertEquals(Ts43Error.ICC_AUTHENTICATION_NOT_AVAILABLE, error.error)
        assertEquals("must not POST AT_RES when server AT_MAC fails", 1, transport.requests.size)
    }

    @Test
    fun `a failed POST upload still disconnects the HttpURLConnection`() {
        var disconnected = false
        val transport = UrlConnectionTransport { url ->
            object : java.net.HttpURLConnection(url) {
                override fun connect() {}
                override fun disconnect() { disconnected = true }
                override fun usingProxy() = false
                override fun getOutputStream(): java.io.OutputStream = object : java.io.OutputStream() {
                    override fun write(b: Int) { throw java.io.IOException("broken pipe") }
                    override fun write(b: ByteArray, off: Int, len: Int) { throw java.io.IOException("broken pipe") }
                }
            }
        }
        val error = assertThrows(Ts43Exception::class.java) {
            transport.execute(Ts43HttpRequest("POST", "https://es.example.test/ts43", emptyList(), body = "{}"))
        }
        assertEquals(Ts43Error.SERVER_NOT_CONNECTABLE, error.error)
        assertTrue("connection must disconnect after failed POST write", disconnected)
    }
}
