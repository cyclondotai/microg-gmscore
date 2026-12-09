/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.constellation

import android.os.Bundle
import com.google.android.gms.asterism.AsterismClient
import com.google.android.gms.asterism.GetAsterismConsentRequest
import com.google.android.gms.asterism.SetAsterismConsentRequest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/** Asterism consents: Play services 26.45's argument checks, what is stored and what callers get back. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class AsterismConsentsTest {
    private val registrar = FakeRegistrar()
    private val operations = AsterismOperations(ConstellationIidTokens(testPrefs(), registrar), AsterismConsentStore(testPrefs()) { 99L })

    /** The phone number verification consent as Google Messages sends it. */
    private fun pnvConsent(
        client: Int = AsterismClient.MESSAGES, value: Int = 1, consentType: Int = 0, consentIds: IntArray? = intArrayOf(0),
        messageId: String? = null, field11: String? = null, account: String? = null, source: String? = null, pkg: String? = "pkg-test",
        field17: Int = 0,
    ) = SetAsterismConsentRequest(
        5, client, 2, consentIds, 1_700_000_000_000L, value,
        Bundle().apply {
            putBoolean(EXTRA_IS_PNV_CONSENT, true)
            putString(EXTRA_PNV_CONSENT_SOURCE, "AM_PROFILES")
            putString(EXTRA_PNV_CONSENT_VERSION, "PHONE_VERIFICATION_INTL_SMS_CALLS")
        },
        consentType, "messages.android_20261113_00_RC05", messageId, field11, null, null, account, source, pkg, field17, 0, 0
    )

    @Test
    fun argumentChecks() {
        assertNull(asterismProblemWith(pnvConsent()))
        assertNotNull(asterismProblemWith(pnvConsent(client = 3)))
        assertNotNull(asterismProblemWith(pnvConsent(value = 0)))
        assertNotNull(asterismProblemWith(pnvConsent(value = 4)))
        assertNull(asterismProblemWith(pnvConsent(value = 3)))
        assertNotNull(asterismProblemWith(pnvConsent(consentIds = intArrayOf())))
        assertNotNull(asterismProblemWith(pnvConsent(consentIds = null)))
        // Consent types 1 and 2 need fields 10 and 11, except for client 2 with field 17 of 2, 3 or 5.
        assertNotNull(asterismProblemWith(pnvConsent(consentType = 1)))
        assertNull(asterismProblemWith(pnvConsent(consentType = 1, messageId = "m", field11 = "x")))
        assertNull(asterismProblemWith(pnvConsent(consentType = 2, client = AsterismClient.CLIENT_2, field17 = 3)))
        assertNotNull(asterismProblemWith(pnvConsent(consentType = 2, client = AsterismClient.CLIENT_2, field17 = 4)))
        // The account consent (Messages' terms path) needs fields 10, 11, 14, 15 and 16.
        assertNotNull(asterismProblemWith(pnvConsent(consentType = 3, messageId = "m", field11 = "x", source = "am-profiles-pnvr")))
        assertNull(asterismProblemWith(pnvConsent(consentType = 3, messageId = "m", field11 = "x", account = "owner@example.com", source = "am-profiles-pnvr")))
        assertNotNull(asterismProblemWith(null as SetAsterismConsentRequest?))
        assertNotNull(asterismProblemWith(GetAsterismConsentRequest(1, 0)))
        assertNull(asterismProblemWith(GetAsterismConsentRequest(1, AsterismClient.CLIENT_2)))
    }

    @Test
    fun consentIsStoredAndReadBackWithTheAsterismToken() = runBlocking {
        val before = operations.getConsent(GetAsterismConsentRequest(1, AsterismClient.MESSAGES))
        assertEquals(AsterismClient.CONSENT_UNKNOWN, before.second!!.consentValue)

        val (setStatus, setResponse) = operations.setConsent(pnvConsent())
        assertTrue(setStatus.isSuccess)
        assertEquals(5, setResponse!!.requestCode)
        assertTrue(setResponse.iidToken!!.startsWith("${setResponse.instanceId}:"))
        assertEquals(ConstellationProjects.DEFAULT.toString(), registrar.registrations.first().first)

        val (getStatus, getResponse) = operations.getConsent(GetAsterismConsentRequest(9, AsterismClient.MESSAGES))
        assertTrue(getStatus.isSuccess)
        assertEquals(9, getResponse!!.requestCode)
        assertEquals(AsterismClient.CONSENT_CONSENTED, getResponse.consentValue)
        assertEquals(setResponse.iidToken, getResponse.iidToken)
        assertEquals(AsterismClient.CONSENT_UNKNOWN, operations.getConsent(GetAsterismConsentRequest(1, AsterismClient.CLIENT_2)).second!!.consentValue)
    }

    @Test
    fun decliningIsStoredAsNotConsented() = runBlocking {
        operations.setConsent(pnvConsent(value = 3))
        assertEquals(AsterismClient.CONSENT_NOT_CONSENTED, operations.getConsent(GetAsterismConsentRequest(1, 1)).second!!.consentValue)
    }

    @Test
    fun storedConsentRecordsTimeAndSource() {
        val store = AsterismConsentStore(testPrefs()) { 99L }
        val stored = store.record(pnvConsent())
        assertEquals(StoredConsent(AsterismClient.CONSENT_CONSENTED, 0, 1_700_000_000_000L, "AM_PROFILES"), stored)
        assertEquals(stored, store.get(AsterismClient.MESSAGES))
    }

    @Test
    fun invalidArgumentIs34502() = runBlocking {
        val (status, response) = operations.setConsent(pnvConsent(client = 7))
        assertEquals(AsterismStatusCodes.INVALID_ARGUMENT, status.statusCode)
        assertNull(response)
    }

    @Test
    fun consentIsKeptWhenNoTokenCanBeMade() = runBlocking {
        registrar.failure = IOException("no network")
        val (status, response) = operations.setConsent(pnvConsent())
        assertTrue(status.isSuccess)
        assertNull(response!!.iidToken)
        assertEquals(AsterismClient.CONSENT_CONSENTED, operations.getConsent(GetAsterismConsentRequest(1, 1)).second!!.consentValue)
    }

    @Test
    fun pnvrConstellationDeviceIsDisabled() {
        val (status, isDevice) = operations.isPnvrConstellationDevice()
        assertEquals(AsterismStatusCodes.API_DISABLED, status.statusCode)
        assertFalse(isDevice)
    }
}
