/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.auth.folsom

import android.net.Uri
import android.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The recovery page URL and its `kdi` exactly as GMS 26.45.31 builds them. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class FolsomRecoveryUrlTest {
    private fun kdi(url: String): ByteArray =
        Base64.decode(Uri.parse(url).getQueryParameter("kdi"), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun ascii(value: String) = value.toByteArray(Charsets.US_ASCII)

    @Test fun keyRetrievalCarriesDomainResetAndSession() {
        val url = FolsomRecoveryUrl.build(FolsomRecoveryRequest(1, "chromesync", "session-1", offerReset = true), "de-DE", darkMode = false)
        val expected = byteArrayOf(0x08, 0x01, 0x12, 0x0e, 0x0a, 0x0a) + ascii("chromesync") + byteArrayOf(0x10, 0x01) +
            byteArrayOf(0x32, 0x09) + ascii("session-1")
        assertArrayEquals(expected, kdi(url))
        val uri = Uri.parse(url)
        assertEquals("https://accounts.google.com/encryption/unlock/android", url.substringBefore('?'))
        assertEquals("de-DE", uri.getQueryParameter("hl"))
        assertEquals("mn", uri.getQueryParameter("theme"))
        assertNull("light theme has no color_scheme", uri.getQueryParameter("color_scheme"))
        assertEquals(listOf("kdi", "hl", "theme"), uri.queryParameterNames.toList())
    }

    @Test fun keyRetrievalWithoutResetStillWritesTheFlag() {
        val bytes = FolsomRecoveryUrl.keyDeliveryInfoBytes(FolsomRecoveryRequest(1, "hw_protected", "s"))
        // GMS sets the reset flag's presence bit, so false is written too.
        val expected = byteArrayOf(0x08, 0x01, 0x12, 0x10, 0x0a, 0x0c) + ascii("hw_protected") + byteArrayOf(0x10, 0x00) +
            byteArrayOf(0x32, 0x01) + ascii("s")
        assertArrayEquals(expected, bytes)
    }

    @Test fun degradedFixSendsLocalKeyAvailability() {
        val url = FolsomRecoveryUrl.build(FolsomRecoveryRequest(2, "chromesync", "s", localKeyAvailable = true), "en", darkMode = true)
        val expected = byteArrayOf(0x08, 0x02, 0x1a, 0x0e, 0x0a, 0x0a) + ascii("chromesync") + byteArrayOf(0x10, 0x01) +
            byteArrayOf(0x32, 0x01) + ascii("s")
        assertArrayEquals(expected, kdi(url))
        assertEquals("dark", Uri.parse(url).getQueryParameter("color_scheme"))
    }

    @Test fun enrollmentOfAnotherDomainIsAnLskfConsentAddMember() {
        val bytes = kdi(FolsomRecoveryUrl.build(FolsomRecoveryRequest(4, "hw_protected", "s"), null, darkMode = false))
        // operation LSKF_CONSENT (4); field 5 {operation ADD_MEMBER (3), domain}; session
        val expected = byteArrayOf(0x08, 0x04, 0x2a, 0x10, 0x08, 0x03, 0x12, 0x0c) + ascii("hw_protected") +
            byteArrayOf(0x32, 0x01) + ascii("s")
        assertArrayEquals(expected, bytes)
    }

    @Test fun chromesyncEnrollmentOpensThePasswordManagerPage() {
        val url = FolsomRecoveryUrl.build(FolsomRecoveryRequest(4, "chromesync", "s", inlineLskfConsentPossible = true,
            utmSource = "chrome", utmMedium = "settings", utmCampaign = "enroll"), "fr", darkMode = true)
        val uri = Uri.parse(url)
        assertEquals("https://passwords.google.com/embedded/encryption/enroll/intro", url.substringBefore('?'))
        assertEquals(listOf("hl", "ilcp", "utm_source", "utm_medium", "utm_campaign", "color_scheme"), uri.queryParameterNames.toList())
        assertEquals("true", uri.getQueryParameter("ilcp"))
        assertEquals("chrome", uri.getQueryParameter("utm_source"))
        assertNull("no kdi on the enrollment page", uri.getQueryParameter("kdi"))
        assertNull("no theme on the enrollment page", uri.getQueryParameter("theme"))
    }

    @Test fun enrollmentDropsIncompleteCampaignParameters() {
        val uri = Uri.parse(FolsomRecoveryUrl.build(FolsomRecoveryRequest(4, "chromesync", "s", utmSource = "chrome"), null, darkMode = false))
        assertEquals(listOf("ilcp"), uri.queryParameterNames.toList())
        assertEquals("false", uri.getQueryParameter("ilcp"))
    }

    @Test fun decodesBackToTheSameRequest() {
        val bytes = FolsomRecoveryUrl.keyDeliveryInfoBytes(FolsomRecoveryRequest(1, "chromesync", "s", offerReset = true))
        assertEquals(FolsomRecoveryUrl.keyDeliveryInfo(FolsomRecoveryRequest(1, "chromesync", "s", offerReset = true)), KeyDeliveryInfo.ADAPTER.decode(bytes))
    }

    @Test fun unknownOperationsStillCarryTheSession() {
        assertArrayEquals(byteArrayOf(0x32, 0x01) + ascii("s"), FolsomRecoveryUrl.keyDeliveryInfoBytes(FolsomRecoveryRequest(9, "chromesync", "s")))
    }
}
