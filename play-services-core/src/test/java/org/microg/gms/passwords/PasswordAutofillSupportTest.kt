/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PasswordAutofillSupportTest {
    @Test fun excludesCyclonAndGmsPackagesFromAutofill() {
        assertTrue(isAutofillExcludedPackage("com.cyclon.app"))
        assertTrue(isAutofillExcludedPackage("ai.cyclon.core"))
        assertTrue(isAutofillExcludedPackage("com.google.android.gms"))
        assertFalse(isAutofillExcludedPackage("com.spotify.music"))
        assertFalse(isAutofillExcludedPackage("com.android.chrome"))
        assertFalse(isAutofillExcludedPackage(null))
    }

    @Test fun formatsAndroidRealmToAppLabelOrPackageNeverRawHash() {
        val realm = "android://Q-HawtpRBKjWocvpG8e9BDKclxSzVq1b3waoukHIFI@com.example.shop/"
        assertEquals("com.example.shop", autofillPackageFromRealm(realm))
        assertEquals(
            "Example Shop",
            formatAutofillTarget(realm, "com.example.shop") { pkg ->
                if (pkg == "com.example.shop") "Example Shop" else null
            },
        )
        assertEquals(
            "com.example.shop",
            formatAutofillTarget(realm, "com.example.shop") { null },
        )
        assertEquals(
            "com.example.shop",
            formatAutofillTarget(realm, null) { throw IllegalStateException("uninstalled") },
        )
    }

    @Test fun formatsWebRealmToHost() {
        assertNull(autofillPackageFromRealm("https://accounts.example/", "com.android.chrome"))
        assertEquals("accounts.example", formatAutofillTarget("https://accounts.example/"))
        assertEquals("login.example.co.uk", formatAutofillTarget("https://login.example.co.uk:8443/signin"))
    }

    @Test fun formatsSaveDescriptionWithAndWithoutDestination() {
        assertEquals(
            "Spotify · alice@gmail.com",
            formatAutofillSaveDescription("Spotify", "alice@gmail.com"),
        )
        assertEquals(
            "Spotify · On this device",
            formatAutofillSaveDescription("Spotify", "On this device"),
        )
        assertEquals("Spotify", formatAutofillSaveDescription("Spotify", null))
        assertEquals("Spotify", formatAutofillSaveDescription("Spotify", "   "))
    }

    @Test fun formatsFillPresentationWithUsernameAndVaultSubtitle() {
        assertEquals(
            "alice@example.com" to "Spotify",
            formatAutofillFillPresentation(
                username = "alice@example.com",
                targetLabel = "Spotify",
                fallbackLabel = "Use saved password",
                accountName = null,
                onDeviceLabel = "On this device",
                multipleVaults = false,
            ),
        )
        assertEquals(
            "Spotify" to null,
            formatAutofillFillPresentation(
                username = "",
                targetLabel = "Spotify",
                fallbackLabel = "Use saved password",
                accountName = null,
                onDeviceLabel = "On this device",
                multipleVaults = false,
            ),
        )
        assertEquals(
            "alice@example.com" to "alice@gmail.com",
            formatAutofillFillPresentation(
                username = "alice@example.com",
                targetLabel = "Spotify",
                fallbackLabel = "Use saved password",
                accountName = "alice@gmail.com",
                onDeviceLabel = "On this device",
                multipleVaults = true,
            ),
        )
        assertEquals(
            "alice@example.com" to "On this device",
            formatAutofillFillPresentation(
                username = "alice@example.com",
                targetLabel = "Spotify",
                fallbackLabel = "Use saved password",
                accountName = null,
                onDeviceLabel = "On this device",
                multipleVaults = true,
            ),
        )
    }

    @Test fun choosesDirectSaveWhenOnlyDeviceVaultIsEligible() {
        val decision = chooseAutofillSaveVault(
            listOf(SaveVaultCandidate(accountName = null, hasExistingMatch = false))
        )
        assertEquals(AutofillSaveDecision.Direct(null), decision)
    }

    @Test fun choosesDirectSaveToSingleSyncedGoogleAccountOverDeviceVault() {
        val decision = chooseAutofillSaveVault(
            listOf(
                SaveVaultCandidate(accountName = null, hasExistingMatch = false),
                SaveVaultCandidate(accountName = "alice@gmail.com", hasExistingMatch = false),
            )
        )
        assertEquals(AutofillSaveDecision.Direct("alice@gmail.com"), decision)
    }

    @Test fun updatesExistingVaultDirectlyEvenWhenAnotherAccountExists() {
        assertEquals(
            AutofillSaveDecision.Direct(null),
            chooseAutofillSaveVault(
                listOf(
                    SaveVaultCandidate(accountName = null, hasExistingMatch = true),
                    SaveVaultCandidate(accountName = "alice@gmail.com", hasExistingMatch = false),
                )
            ),
        )
        assertEquals(
            AutofillSaveDecision.Direct("bob@gmail.com"),
            chooseAutofillSaveVault(
                listOf(
                    SaveVaultCandidate(accountName = null, hasExistingMatch = false),
                    SaveVaultCandidate(accountName = "alice@gmail.com", hasExistingMatch = false),
                    SaveVaultCandidate(accountName = "bob@gmail.com", hasExistingMatch = true),
                )
            ),
        )
    }

    @Test fun asksToChooseOnlyWhenMultipleGoogleAccountsAreEligibleOrMultipleMatch() {
        assertEquals(
            AutofillSaveDecision.Choose(listOf("alice@gmail.com", "bob@gmail.com", null)),
            chooseAutofillSaveVault(
                listOf(
                    SaveVaultCandidate(accountName = null, hasExistingMatch = false),
                    SaveVaultCandidate(accountName = "alice@gmail.com", hasExistingMatch = false),
                    SaveVaultCandidate(accountName = "bob@gmail.com", hasExistingMatch = false),
                )
            ),
        )
        assertEquals(
            AutofillSaveDecision.Choose(listOf("alice@gmail.com", null)),
            chooseAutofillSaveVault(
                listOf(
                    SaveVaultCandidate(accountName = null, hasExistingMatch = true),
                    SaveVaultCandidate(accountName = "alice@gmail.com", hasExistingMatch = true),
                )
            ),
        )
    }

    @Test fun returnsNoneWhenNoVaultIsEligible() {
        assertEquals(AutofillSaveDecision.None, chooseAutofillSaveVault(emptyList()))
    }
}
