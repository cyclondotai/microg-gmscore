/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.microg.gms.serviceentitlement.ServiceEntitlementStatusCodes as Codes

class ServiceEntitlementPolicyTest {
    private val own = "com.google.android.gms"

    private fun reject(
        callerAllowed: Boolean = true,
        justification: Int = 1,
        operation: String? = "AcquireTemporaryToken",
        targets: List<String>? = listOf("GetSubscriberInfo"),
        hasRequest: Boolean = true,
        active: Boolean = true,
        url: String? = "https://ts43.example.test/ts43",
    ): Int? {
        var askedForSubscription = false
        return ServiceEntitlementPolicy.rejectRawResponseRequest(callerAllowed, justification, operation, targets, hasRequest,
            { askedForSubscription = true; active }, url).also { if (it != null && it < Codes.INVALID_SUBSCRIPTION_ID) assertFalse(askedForSubscription) }
    }

    @Test
    fun `only Google-signed Messages and microG itself may call`() {
        assertTrue(ServiceEntitlementPolicy.isAllowedCaller("com.google.android.apps.messaging", true, own))
        assertFalse(ServiceEntitlementPolicy.isAllowedCaller("com.google.android.apps.messaging", false, own))
        assertTrue(ServiceEntitlementPolicy.isAllowedCaller(own, false, own))
        assertFalse(ServiceEntitlementPolicy.isAllowedCaller("com.example.other", true, own))
        assertFalse(ServiceEntitlementPolicy.isAllowedCaller(null, true, own))
    }

    @Test
    fun `a valid Messages request passes`() {
        assertNull(reject())
        assertNull(reject(justification = 0xF, targets = listOf("GetPhoneNumber", "VerifyPhoneNumber", "GetSubscriberInfo")))
        assertNull(reject(targets = emptyList()))
        assertNull(reject(url = "http://carrier.example.test:8080/es"))
    }

    @Test
    fun `requests are rejected in Play services' order`() {
        assertEquals(Codes.SERVICE_NOT_AVAILABLE, reject(callerAllowed = false, justification = 16, operation = "Other", active = false, url = ""))
        assertEquals(Codes.INVALID_JUSTIFICATION, reject(justification = 16, operation = "Other", active = false, url = ""))
        assertEquals(Codes.INVALID_JUSTIFICATION, reject(justification = -1))
        assertEquals(Codes.MALFORMED_REQUEST, reject(operation = "ManageSubscription", active = false, url = ""))
        assertEquals(Codes.MALFORMED_REQUEST, reject(operation = null))
        assertEquals(Codes.MALFORMED_REQUEST, reject(targets = listOf("GetSubscriberInfo", "ManageService")))
        assertEquals(Codes.MALFORMED_REQUEST, reject(hasRequest = false))
        assertEquals(Codes.INVALID_SUBSCRIPTION_ID, reject(active = false, url = ""))
        assertEquals(Codes.INVALID_ES_URL, reject(url = ""))
        assertEquals(Codes.INVALID_ES_URL, reject(url = null))
        assertEquals(Codes.INVALID_ES_URL, reject(url = "file:///data/local/tmp/es"))
        assertEquals(Codes.INVALID_ES_URL, reject(url = "https://"))
        assertEquals(Codes.INVALID_ES_URL, reject(url = "not a url"))
    }

    @Test
    fun `TS43 errors map to Play services' status codes`() {
        val expected = mapOf(
            Ts43Error.UNKNOWN to Codes.UNKNOWN,
            Ts43Error.PHONE_NOT_AVAILABLE to Codes.SERVICE_NOT_AVAILABLE,
            Ts43Error.ICC_AUTHENTICATION_NOT_AVAILABLE to Codes.SIM_NOT_RESPONDING,
            Ts43Error.EAP_AKA_SYNCHRONIZATION_FAILURE to Codes.EAP_AKA_SYNCHRONIZATION_FAILURE,
            Ts43Error.EAP_AKA_FAILURE to Codes.EAP_AKA_ATTEMPTS_EXHAUSTED,
            Ts43Error.SERVER_NOT_CONNECTABLE to Codes.SERVICE_NOT_AVAILABLE,
            Ts43Error.HTTP_STATUS_NOT_SUCCESS to Codes.HTTP_FAILURE_STATUS,
            Ts43Error.MALFORMED_HTTP_RESPONSE to Codes.MALFORMED_HTTP_RESPONSE,
            Ts43Error.EMPTY_AUTHENTICATION_TOKEN to Codes.MALFORMED_HTTP_RESPONSE,
        )
        for ((error, code) in expected) assertEquals("error $error", code, Codes.forTs43Error(error))
    }

    @Test
    fun `every status code has Play services' message`() {
        assertEquals("Service not available.", Codes.message(51503))
        assertEquals("Invalid ES URL.", Codes.message(51512))
        assertEquals("Justification flags are invalid.", Codes.message(51510))
        val messages = (51501..51512).map(Codes::message)
        assertEquals(12, messages.toSet().size)
        assertEquals("Unknown error.", Codes.message(51500))
    }
}
