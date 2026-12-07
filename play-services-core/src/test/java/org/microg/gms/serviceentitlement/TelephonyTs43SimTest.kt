/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

import android.telephony.TelephonyManager
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** [TelephonyTs43Sim] against Robolectric's TelephonyManager, and EAP-AKA through it. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class TelephonyTs43SimTest {
    private lateinit var telephony: TelephonyManager

    @Before
    fun setUp() {
        telephony = RuntimeEnvironment.getApplication().getSystemService(TelephonyManager::class.java)
        shadowOf(telephony).apply {
            setReadPhoneStatePermission(true)
            setSubscriberId(AkaVectors.IMSI)
            setSimOperator(AkaVectors.SIM_OPERATOR)
            setImei("353627080000017")
            setGroupIdLevel1("6D38")
            setIccAuthentication(AkaVectors.ICC_SUCCESS)
        }
    }

    @Test
    fun `reads the SIM through TelephonyManager`() {
        val sim = TelephonyTs43Sim(telephony)
        assertEquals(AkaVectors.IMSI, sim.subscriberId())
        assertEquals(AkaVectors.SIM_OPERATOR, sim.simOperator())
        assertEquals("353627080000017", sim.imei())
        assertEquals("6D38", sim.groupIdLevel1())
        assertEquals(AkaVectors.ICC_SUCCESS, sim.iccAuthenticate(AkaVectors.ICC_CHALLENGE))
    }

    @Test
    fun `EAP-AKA runs through TelephonyManager`() {
        val transport = FakeTransport(eapRelay(AkaVectors.CHALLENGE), xmlConfiguration())
        val client = Ts43Client(TelephonyTs43Sim(telephony), Ts43Server("https://es.example.test/ts43"), transport, "26.1.0", "en-US")
        val response = client.queryEntitlementStatus(Ts43Parameters(entitlementVersion = "12.0", appIds = listOf("ap2014")))
        assertEquals("auth-token-1", Ts43ResponseParser.authenticationToken(response.body))
        assertEquals(AkaVectors.RESPONSE, JSONObject(transport.requests[1].body!!).getString("eap-relay-packet"))
        assertEquals("GID1" to "6D38", queryOf(transport.requests[0].url).first { it.first == "GID1" })
    }

    @Test
    fun `without phone permissions the IMSI fails and optional values are left out`() {
        shadowOf(telephony).setReadPhoneStatePermission(false)
        val sim = TelephonyTs43Sim(telephony)
        assertThrows(SecurityException::class.java) { sim.subscriberId() }
        assertNull(sim.imei())
        assertNull(sim.groupIdLevel1())
        val e = assertThrows(Ts43Exception::class.java) {
            Ts43Client(sim, Ts43Server("https://es.example.test/ts43"), FakeTransport(), "26.1.0").queryEntitlementStatus(Ts43Parameters())
        }
        assertEquals(Ts43Error.PHONE_NOT_AVAILABLE, e.error)
    }

    @Test
    fun `a SIM without an answer is a SIM failure`() {
        shadowOf(telephony).setIccAuthentication(null)
        val client = Ts43Client(TelephonyTs43Sim(telephony), Ts43Server("https://es.example.test/ts43"), FakeTransport(eapRelay(AkaVectors.CHALLENGE)), "26.1.0")
        val e = assertThrows(Ts43Exception::class.java) { client.queryEntitlementStatus(Ts43Parameters(appIds = listOf("ap2014"))) }
        assertEquals(Ts43Error.ICC_AUTHENTICATION_NOT_AVAILABLE, e.error)
    }
}
