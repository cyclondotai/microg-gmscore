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

    private fun fillText(username: String, accountName: String?, multipleVaults: Boolean, targetLabel: String = "Spotify") =
        formatAutofillFillText(
            username = username,
            targetLabel = targetLabel,
            fallbackLabel = "Use saved password",
            accountName = accountName,
            onDeviceLabel = "On this device",
            multipleVaults = multipleVaults,
        )

    @Test fun fillChipWithOneVaultShowsOnlyTheUsername() {
        // The app's name is already on screen: one vault means no subtitle at all.
        assertEquals(AutofillFillText("alice@example.com", null), fillText("alice@example.com", null, multipleVaults = false))
        assertEquals(AutofillFillText("alice@example.com", null), fillText("  alice@example.com ", "alice@gmail.com", multipleVaults = false))
    }

    @Test fun fillChipWithoutUsernameFallsBackToAppThenGenericLabel() {
        assertEquals(AutofillFillText("Spotify", null), fillText("", null, multipleVaults = false))
        assertEquals(AutofillFillText("Spotify", null), fillText("   ", null, multipleVaults = false))
        assertEquals(AutofillFillText("Use saved password", null), fillText("", null, multipleVaults = false, targetLabel = " "))
    }

    @Test fun fillChipWithSeveralVaultsNamesTheVault() {
        assertEquals(AutofillFillText("alice@example.com", "alice@gmail.com"), fillText("alice@example.com", "alice@gmail.com", multipleVaults = true))
        assertEquals(AutofillFillText("alice@example.com", "On this device"), fillText("alice@example.com", null, multipleVaults = true))
        assertEquals(AutofillFillText("alice@example.com", "On this device"), fillText("alice@example.com", "  ", multipleVaults = true))
        assertEquals(AutofillFillText("Spotify", "work@corp.example"), fillText("", "work@corp.example", multipleVaults = true))
    }

    /** What Android's FillUi and InlineFillUi do with a dataset filter: lowercase the typed text, then matches(). */
    private fun keepsShowing(filter: java.util.regex.Pattern, typed: String) =
        typed.isEmpty() || filter.matcher(typed.lowercase()).matches()

    @Test fun prefixFilterIsNullForBlankUsername() {
        assertNull(buildUsernamePrefixFilter(""))
        assertNull(buildUsernamePrefixFilter("   "))
    }

    @Test fun prefixFilterMatchesEveryPrefixOfTheUsername() {
        val filter = buildUsernamePrefixFilter("alex@gmail.com")!!
        for (end in 0.."alex@gmail.com".length) {
            assertTrue("prefix of length $end", keepsShowing(filter, "alex@gmail.com".substring(0, end)))
        }
        assertTrue(filter.matcher("").matches())
    }

    @Test fun prefixFilterRejectsTextThatIsNotAPrefix() {
        val filter = buildUsernamePrefixFilter("alex@gmail.com")!!
        assertFalse(keepsShowing(filter, "b"))
        assertFalse(keepsShowing(filter, "alx"))
        assertFalse(keepsShowing(filter, "lex"))
        assertFalse(keepsShowing(filter, "alex@gmail.comm"))
        assertFalse(keepsShowing(filter, "alex@gmail.com "))
    }

    @Test fun prefixFilterIgnoresCase() {
        val filter = buildUsernamePrefixFilter("Alex.Smith@Example.COM")!!
        assertTrue(keepsShowing(filter, "ALEX.S"))
        assertTrue(keepsShowing(filter, "alex.smith@example.com"))
        // Case-insensitive even when matched without Android's own lowercasing.
        assertTrue(filter.matcher("ALEX.SMITH@EXAMPLE").matches())
        assertTrue(buildUsernamePrefixFilter("ÉLODIE")!!.matcher("él").matches())
    }

    @Test fun prefixFilterTreatsRegexCharactersLiterally() {
        val filter = buildUsernamePrefixFilter("a.b+c*(d)?[e]\\E\\Q|^$")!!
        assertTrue(keepsShowing(filter, "a.b+c*(d)?[e]\\E\\Q|^$"))
        assertTrue(keepsShowing(filter, "a.b+"))
        assertFalse(keepsShowing(filter, "axb"))
        assertFalse(keepsShowing(filter, "a.bbc"))
        val plus = buildUsernamePrefixFilter("me+news@mail.example")!!
        assertTrue(keepsShowing(plus, "me+n"))
        assertFalse(keepsShowing(plus, "meen"))
    }

    @Test fun prefixFilterKeepsSurrogatePairsWhole() {
        val filter = buildUsernamePrefixFilter("a\uD83D\uDE00b")!!
        assertTrue(keepsShowing(filter, "a\uD83D\uDE00"))
        assertTrue(keepsShowing(filter, "a\uD83D\uDE00b"))
        assertFalse(keepsShowing(filter, "a\uD83D"))
    }

    @Test fun prefixFilterIsCappedAtSixtyFourCharacters() {
        val long = "x".repeat(50) + "@" + "y".repeat(40) + ".example"
        val filter = buildUsernamePrefixFilter(long)!!
        assertTrue(keepsShowing(filter, long.substring(0, AUTOFILL_PREFIX_FILTER_MAX_CHARS)))
        assertFalse(keepsShowing(filter, long.substring(0, AUTOFILL_PREFIX_FILTER_MAX_CHARS + 1)))
        assertFalse(keepsShowing(filter, long))
    }

    @Test fun prioritizesExactRealmThenNewestKeepingVaultOrderOtherwise() {
        data class Login(val name: String, val exact: Boolean, val micros: Long)
        val logins = listOf(
            Login("affiliated-new", exact = false, micros = 900),
            Login("exact-old", exact = true, micros = 100),
            Login("exact-new", exact = true, micros = 500),
            Login("affiliated-old", exact = false, micros = 200),
            Login("exact-new-second", exact = true, micros = 500),
        )
        assertEquals(
            listOf("exact-new", "exact-new-second", "exact-old", "affiliated-new", "affiliated-old"),
            prioritizeAutofillChoices(logins) { AutofillChoiceRank(it.exact, it.micros) }.map { it.name },
        )
        assertTrue(prioritizeAutofillChoices(emptyList<Login>()) { AutofillChoiceRank(it.exact, it.micros) }.isEmpty())
    }

    private fun destination(decision: AutofillSaveDecision, googleAccounts: Int) = formatAutofillSaveDestination(
        decision = decision,
        googleAccountCount = googleAccounts,
        onDeviceLabel = "On this device",
        syncedLabel = "Synced to Google",
        chooseLabel = "Choose account on next step",
    )

    @Test fun saveDestinationNamesWhereThePasswordGoes() {
        assertEquals("On this device", destination(AutofillSaveDecision.Direct(null), googleAccounts = 0))
        assertEquals("On this device", destination(AutofillSaveDecision.Direct(null), googleAccounts = 2))
        assertEquals("Synced to Google", destination(AutofillSaveDecision.Direct("alice@gmail.com"), googleAccounts = 1))
        assertEquals("bob@gmail.com", destination(AutofillSaveDecision.Direct("bob@gmail.com"), googleAccounts = 2))
        assertEquals(
            "Choose account on next step",
            destination(AutofillSaveDecision.Choose(listOf("alice@gmail.com", "bob@gmail.com", null)), googleAccounts = 2),
        )
        assertNull(destination(AutofillSaveDecision.None, googleAccounts = 1))
    }

    @Test fun saveCardLineJoinsUsernameAndDestination() {
        assertEquals("alex@gmail.com · On this device", formatAutofillSaveCardLine("alex@gmail.com", "On this device"))
        assertEquals("alex@gmail.com · Synced to Google", formatAutofillSaveCardLine("  alex@gmail.com  ", "Synced to Google"))
        assertEquals("Alex Smith · Choose account on next step", formatAutofillSaveCardLine("Alex Smith", "Choose account on next step"))
    }

    @Test fun saveCardLineWithoutUsernameIsTheDestinationAloneWithoutAMiddot() {
        assertEquals("On this device", formatAutofillSaveCardLine("", "On this device"))
        assertEquals("On this device", formatAutofillSaveCardLine("   ", "On this device"))
        assertEquals("On this device", formatAutofillSaveCardLine(null, " On this device "))
        assertEquals("Synced to Google", formatAutofillSaveCardLine("line\nbreak", "Synced to Google"))
    }

    @Test fun saveCardReplacementQuotesDestinationGroupReferences() {
        // A "$" or "\\" in an account name must not be read as a group reference by Android's replaceAll.
        assertEquals("alex · pay\$1@x\\y", formatAutofillSaveCardLine("alex", "pay\$1@x\\y"))
        val matcher = AUTOFILL_SAVE_USERNAME_PATTERN.matcher("alex")
        assertTrue(matcher.find())
        assertEquals("alex · On this device", matcher.replaceAll(autofillSaveCardReplacement("On this device")))
        assertFalse(AUTOFILL_SAVE_USERNAME_PATTERN.matcher("").find())
    }

    @Test fun monogramLetterSkipsWwwAndPunctuation() {
        assertEquals("E", autofillMonogramLetter("www.example.com"))
        assertEquals("A", autofillMonogramLetter("accounts.google.com"))
        assertEquals("S", autofillMonogramLetter("  spotify"))
        assertEquals("1", autofillMonogramLetter("1password.com"))
        assertEquals("É", autofillMonogramLetter("élan.fr"))
        assertEquals("?", autofillMonogramLetter(""))
        assertEquals("?", autofillMonogramLetter("--"))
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

    @Test fun reconcilesDirectSaveWithPromisedDestination() {
        val candidates = listOf(
            SaveVaultCandidate(accountName = null, hasExistingMatch = true),
            SaveVaultCandidate(accountName = "alice@gmail.com", hasExistingMatch = false),
        )
        // Save sheet promised Google ("Synced to Google"), but save-time matching found an existing local entry:
        // open the chooser instead of silently updating the device vault.
        assertEquals(
            AutofillSaveDecision.Choose(listOf("alice@gmail.com", null)),
            reconcileAutofillSaveDecision(
                decision = chooseAutofillSaveVault(candidates),
                candidates = candidates,
                hasPromisedDirect = true,
                promisedAccount = "alice@gmail.com",
            ),
        )
        // When the promised destination matches the save-time vault, keep saving directly without a second sheet.
        assertEquals(
            AutofillSaveDecision.Direct("alice@gmail.com"),
            reconcileAutofillSaveDecision(
                decision = AutofillSaveDecision.Direct("alice@gmail.com"),
                candidates = candidates,
                hasPromisedDirect = true,
                promisedAccount = "alice@gmail.com",
            ),
        )
        assertEquals(
            AutofillSaveDecision.Direct(null),
            reconcileAutofillSaveDecision(
                decision = AutofillSaveDecision.Direct(null),
                candidates = candidates,
                hasPromisedDirect = true,
                promisedAccount = null,
            ),
        )
        // Promised Google, but Google became ineligible leaving only the device vault: ask instead of silently switching.
        val localOnly = listOf(SaveVaultCandidate(accountName = null, hasExistingMatch = false))
        assertEquals(
            AutofillSaveDecision.Choose(listOf(null)),
            reconcileAutofillSaveDecision(
                decision = AutofillSaveDecision.Direct(null),
                candidates = localOnly,
                hasPromisedDirect = true,
                promisedAccount = "alice@gmail.com",
            ),
        )
        // Promised "Choose account on next step", but a vault locked leaving only one eligible vault: still ask.
        assertEquals(
            AutofillSaveDecision.Choose(listOf(null)),
            reconcileAutofillSaveDecision(
                decision = AutofillSaveDecision.Direct(null),
                candidates = localOnly,
                hasPromisedDirect = false,
                promisedAccount = null,
                hasPromisedChoose = true,
            ),
        )
        // Without a promised direct or choose state (e.g. no clientState), keep the decision.
        assertEquals(
            AutofillSaveDecision.Direct(null),
            reconcileAutofillSaveDecision(
                decision = AutofillSaveDecision.Direct(null),
                candidates = candidates,
                hasPromisedDirect = false,
                promisedAccount = "alice@gmail.com",
            ),
        )
    }

    @Test fun usesInlineSuggestionsOnlyWhenEveryDatasetFitsWithinKeyboardLimit() {
        assertFalse(shouldUseAutofillInlineSuggestions(datasetCount = 0, inlineLimit = 10))
        assertFalse(shouldUseAutofillInlineSuggestions(datasetCount = 1, inlineLimit = 0))
        assertTrue(shouldUseAutofillInlineSuggestions(datasetCount = 1, inlineLimit = 10))
        assertTrue(shouldUseAutofillInlineSuggestions(datasetCount = 10, inlineLimit = 10))
        assertFalse(shouldUseAutofillInlineSuggestions(datasetCount = 11, inlineLimit = 10))
    }

    @Test fun prefixFilterMatchesTurkishDottedCapitalI() {
        val turkish = java.util.Locale("tr", "TR")
        val filter = buildUsernamePrefixFilter("İpek", locale = turkish)!!
        assertTrue(filter.matcher("i".lowercase(turkish)).matches())
        assertTrue(filter.matcher("ip".lowercase(turkish)).matches())
        assertTrue(filter.matcher("İp".lowercase(turkish)).matches())
        assertTrue(filter.matcher("İpek".lowercase(turkish)).matches())
    }
}
