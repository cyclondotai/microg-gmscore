/* SPDX-License-Identifier: Apache-2.0 */
package com.google.android.finsky

import android.os.Bundle
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.vending.billing.core.AuthData
import org.microg.vending.billing.fillMissingDeviceIdentity
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class AuroraAnonymousAuthTest {
    private fun anonData(email: String, token: String) = AuthData(
        email = email,
        authToken = token,
        gsfId = "30065cbb74468a24",
        deviceConfigToken = "cfg",
        dfeCookie = "cookie",
    )

    @Test
    fun parseDispenserAuthJsonHandlesFullAndMinimalTwoFieldPayloadsAndDeviceIdentityFill() {
        assertNull(parseDispenserAuthJson(""))
        assertNull(parseDispenserAuthJson("not-json"))
        assertNull(parseDispenserAuthJson("""{"email":"a@gmail.com","authToken":""}"""))

        // Minimal two-field payload ({email, auth}) as returned by Aurora-compatible dispensers.
        val minimal = parseDispenserAuthJson("""{"email":"anon@gmail.com","auth":"ya29.minimal"}""")
        assertNotNull(minimal)
        assertEquals("anon@gmail.com", minimal!!.email)
        assertEquals("ya29.minimal", minimal.authToken)
        assertEquals("", minimal.gsfId)

        val hydrated = fillMissingDeviceIdentity(
            authData = minimal,
            fallbackGsfId = "31d50f7f237a1b30",
            fallbackConsistencyToken = "consistency-tok",
        )
        assertEquals("31d50f7f237a1b30", hydrated.gsfId)
        assertEquals("consistency-tok", hydrated.deviceCheckInConsistencyToken)

        // Full payload preserves its own gsfId.
        val full = parseDispenserAuthJson(
            """{"email":"anon@gmail.com","authToken":"ya29.abc","gsfId":"deadbeef","deviceConfigToken":"cfg1","dfeCookie":"ck1"}"""
        )
        assertNotNull(full)
        assertEquals("deadbeef", full!!.gsfId)
        assertEquals("deadbeef", fillMissingDeviceIdentity(full, "other", "tok").gsfId)
    }

    @Test
    fun parseAuroraProviderBundleValidatesTokensAndRateLimit() {
        assertEquals(AuroraProviderFetchResult.Unavailable, parseAuroraProviderBundle(null, nowMs = 10_000L))
        assertEquals(AuroraProviderFetchResult.Unavailable, parseAuroraProviderBundle(Bundle(), nowMs = 10_000L))

        val rlBundle = Bundle().apply {
            putBoolean("rateLimited", true)
            putLong("retryAfterMs", 75_000L)
        }
        val rl = parseAuroraProviderBundle(rlBundle, nowMs = 10_000L)
        assertEquals(AuroraProviderFetchResult.RateLimited(75_000L), rl)

        val okBundle = Bundle().apply {
            putString("email", "anon@gmail.com")
            putString("authToken", "ya29.from-aurora")
            putString("gsfId", "1234abcd")
            putString("deviceConfigToken", "cfg-a")
            putLong("fetchedAtMs", 9_000L)
            putBoolean("fromCache", true)
        }
        val parsed = parseAuroraProviderBundle(okBundle, nowMs = 10_000L) as AuroraProviderFetchResult.Session
        assertEquals("anon@gmail.com", parsed.session.authData.email)
        assertEquals("ya29.from-aurora", parsed.session.authData.authToken)
        assertEquals(9_000L, parsed.session.fetchedAtMs)
        assertTrue(parsed.session.fromAuroraCache)
    }

    @Test
    fun parseRetryAfterMsClampsAndDefaults() {
        assertEquals(DISPENSER_DEFAULT_RETRY_AFTER_MS, parseRetryAfterMs(null))
        assertEquals(DISPENSER_DEFAULT_RETRY_AFTER_MS, parseRetryAfterMs("0"))
        assertEquals(DISPENSER_DEFAULT_RETRY_AFTER_MS, parseRetryAfterMs("invalid"))
        assertEquals(15_000L, parseRetryAfterMs("15"))
        assertEquals(DISPENSER_MAX_RETRY_AFTER_MS, parseRetryAfterMs("9999"))
    }

    @Test
    fun clientPrefersAuroraProviderCaches45MinAndFallsBackToDispenser() = runBlocking {
        var now = 1_000_000L
        var auroraCalls = 0
        var dispenserCalls = 0
        var auroraAvailable = true

        val client = AuroraAnonymousAuthClient(
            clock = { now },
            fetchFromAuroraProvider = { force ->
                auroraCalls++
                if (!auroraAvailable) {
                    AuroraProviderFetchResult.Unavailable
                } else {
                    AuroraProviderFetchResult.Session(
                        AuroraAnonymousSession(
                            authData = anonData("aurora@gmail.com", if (force) "tok-refreshed" else "tok-aurora"),
                            fetchedAtMs = now,
                            fromAuroraCache = !force,
                        )
                    )
                }
            },
            fetchFromDispenser = {
                dispenserCalls++
                DispenserFetchResult.Success(anonData("disp@gmail.com", "tok-disp"))
            },
        )

        val first = client.getSession(forceRefresh = false)
        assertEquals("tok-aurora", first?.authData?.authToken)
        assertEquals(1, auroraCalls)
        assertEquals(0, dispenserCalls)

        // Cached within 45 min
        now += 30L * 60L * 1000L
        val cached = client.getSession(forceRefresh = false)
        assertEquals("tok-aurora", cached?.authData?.authToken)
        assertEquals(1, auroraCalls)

        // forceRefresh bypasses cache
        val forced = client.getSession(forceRefresh = true)
        assertEquals("tok-refreshed", forced?.authData?.authToken)
        assertEquals(2, auroraCalls)

        // Expire cache and simulate Aurora provider unavailable -> direct dispenser
        now += ANONYMOUS_TOKEN_TTL_MS + 1L
        auroraAvailable = false
        val fromDispenser = client.getSession(forceRefresh = false)
        assertEquals("tok-disp", fromDispenser?.authData?.authToken)
        assertEquals(3, auroraCalls)
        assertEquals(1, dispenserCalls)
    }

    @Test
    fun provider429SuppressesDirectDispenserUntilRetryWindowPasses() = runBlocking {
        var now = 1_000_000L
        var dispenserCalls = 0
        var providerMode = "rate_limited"

        val client = AuroraAnonymousAuthClient(
            clock = { now },
            fetchFromAuroraProvider = {
                if (providerMode == "rate_limited") AuroraProviderFetchResult.RateLimited(60_000L)
                else AuroraProviderFetchResult.Unavailable
            },
            fetchFromDispenser = {
                dispenserCalls++
                DispenserFetchResult.Success(anonData("disp@gmail.com", "tok-after"))
            },
        )

        // Aurora returns 429 -> direct dispenser MUST NOT be hit immediately
        assertNull(client.getSession())
        assertEquals(0, dispenserCalls)

        // Even if Aurora becomes unavailable inside the 60s window, direct dispenser stays suppressed
        providerMode = "unavailable"
        now += 59_000L
        assertNull(client.getSession())
        assertEquals(0, dispenserCalls)

        // Once retry window passes, direct dispenser succeeds
        now += 2_000L
        val recovered = client.getSession()
        assertEquals("tok-after", recovered?.authData?.authToken)
        assertEquals(1, dispenserCalls)
    }

    @Test
    fun clientHonorsDirectDispenser429Backoff() = runBlocking {
        var now = 1_000_000L
        var dispenserCalls = 0
        val client = AuroraAnonymousAuthClient(
            clock = { now },
            fetchFromAuroraProvider = { AuroraProviderFetchResult.Unavailable },
            fetchFromDispenser = {
                dispenserCalls++
                if (dispenserCalls == 1) DispenserFetchResult.RateLimited(60_000L)
                else DispenserFetchResult.Success(anonData("disp@gmail.com", "tok-after"))
            },
        )

        assertNull(client.getSession())
        assertEquals(1, dispenserCalls)

        now += 59_000L
        assertNull(client.getSession())
        assertEquals(1, dispenserCalls)

        now += 2_000L
        val recovered = client.getSession()
        assertEquals("tok-after", recovered?.authData?.authToken)
        assertEquals(2, dispenserCalls)
    }

    @Test
    fun anonymousFallbackRefreshesOnceOn401HandlesErrorsSkipAndBlankEmail() = runBlocking {
        val staleSession = AuroraAnonymousSession(
            authData = anonData("stale@gmail.com", "tok-stale"),
            fetchedAtMs = 1000L,
            fromAuroraCache = true,
        )
        val freshSession = AuroraAnonymousSession(
            authData = anonData("fresh@gmail.com", "tok-fresh"),
            fetchedAtMs = 2000L,
            fromAuroraCache = false,
        )
        val invalidated = mutableListOf<String>()
        val cachedKeys = mutableSetOf<String>()
        val purchased = mutableListOf<String>()

        // 1. 401 on stale token -> invalidates once, refreshes, purchases, returns per-email anon identity
        val result = resolveAnonymousFallbackLicense(
            packageName = "com.anthropic.claude",
            ensureLicense = true,
            getSession = { force -> if (force) freshSession else staleSession },
            invalidateSession = { invalidated += it.authData.authToken },
            isSkipCached = { false },
            checkLicensed = { tok ->
                when (tok) {
                    "tok-stale" -> AnonymousLicenseCheckOutcome.AUTH_EXPIRED
                    "tok-fresh" -> AnonymousLicenseCheckOutcome.UNLICENSED
                    else -> AnonymousLicenseCheckOutcome.ERROR
                }
            },
            acquireFreeLicense = { data ->
                purchased += data.email
                true
            },
            onLicensed = { cachedKeys += it },
            onAcquireFailed = {},
        )
        assertNotNull(result)
        assertEquals(anonymousIntegrityAccountName("fresh@gmail.com"), result!!.accountName)
        assertEquals("tok-fresh", result.authToken)
        assertTrue(result.licensed)
        assertEquals(listOf("tok-stale"), invalidated)
        assertEquals(listOf("fresh@gmail.com"), purchased)
        assertTrue(anonymousLicenseCacheKey("fresh@gmail.com", "com.anthropic.claude") in cachedKeys)
        assertFalse(anonymousLicenseCacheKey("other@gmail.com", "com.anthropic.claude") in cachedKeys)

        // 2. Second consecutive 401 returns null cleanly (no infinite loop)
        var second401Checks = 0
        val doubleExpired = resolveAnonymousFallbackLicense(
            packageName = "com.anthropic.claude",
            ensureLicense = true,
            getSession = { force -> if (force) freshSession else staleSession },
            invalidateSession = {},
            isSkipCached = { false },
            checkLicensed = { second401Checks++; AnonymousLicenseCheckOutcome.AUTH_EXPIRED },
            acquireFreeLicense = { true },
            onLicensed = {},
            onAcquireFailed = {},
        )
        assertNull(doubleExpired)
        assertEquals(2, second401Checks)

        // 3. Skip-cached email suppresses purchase attempt
        var skippedPurchaseCalled = false
        val skipped = resolveAnonymousFallbackLicense(
            packageName = "com.example.app",
            ensureLicense = true,
            getSession = { freshSession },
            invalidateSession = {},
            isSkipCached = { it == anonymousLicenseCacheKey("fresh@gmail.com", "com.example.app") },
            checkLicensed = { AnonymousLicenseCheckOutcome.UNLICENSED },
            acquireFreeLicense = { skippedPurchaseCalled = true; true },
            onLicensed = {},
            onAcquireFailed = {},
        )
        assertNull(skipped)
        assertFalse(skippedPurchaseCalled)

        // 4. ERROR outcome returns null without purchase
        var errorPurchaseCalled = false
        val errored = resolveAnonymousFallbackLicense(
            packageName = "com.example.app",
            ensureLicense = true,
            getSession = { freshSession },
            invalidateSession = {},
            isSkipCached = { false },
            checkLicensed = { AnonymousLicenseCheckOutcome.ERROR },
            acquireFreeLicense = { errorPurchaseCalled = true; true },
            onLicensed = {},
            onAcquireFailed = {},
        )
        assertNull(errored)
        assertFalse(errorPurchaseCalled)

        // 5. Blank email still works and returns RESULT_AURORA_ANON without writing empty cache keys
        val blankEmailSession = AuroraAnonymousSession(
            authData = anonData("", "tok-no-email"),
            fetchedAtMs = 3000L,
            fromAuroraCache = false,
        )
        var blankKeyWritten = false
        val blankRes = resolveAnonymousFallbackLicense(
            packageName = "com.anthropic.claude",
            ensureLicense = true,
            getSession = { blankEmailSession },
            invalidateSession = {},
            isSkipCached = { false },
            checkLicensed = { AnonymousLicenseCheckOutcome.LICENSED },
            acquireFreeLicense = { false },
            onLicensed = { blankKeyWritten = true },
            onAcquireFailed = {},
        )
        assertEquals(RESULT_AURORA_ANON, blankRes?.accountName)
        assertFalse(blankKeyWritten)
    }

    @Test
    fun deviceIntegrityIdentityChangeForcesRegeneration() {
        val markerA = deviceIntegrityIdentityMarker("user@gmail.com", "digest-1")
        assertFalse(shouldRegenerateDeviceIntegrityForIdentity(markerA, "user@gmail.com", "digest-1"))
        // Mismatched token digest (e.g., partial write across crash) forces regeneration
        assertTrue(shouldRegenerateDeviceIntegrityForIdentity(markerA, "user@gmail.com", "digest-2"))
        assertTrue(shouldRegenerateDeviceIntegrityForIdentity(null, "user@gmail.com", "digest-1"))
        assertTrue(shouldRegenerateDeviceIntegrityForIdentity(deviceIntegrityIdentityMarker("<AURORA_ANON>:a@gmail.com", "digest-1"), "user@gmail.com", "digest-1"))
        assertTrue(shouldRegenerateDeviceIntegrityForIdentity(deviceIntegrityIdentityMarker("<AURORA_ANON>:a@gmail.com", "digest-1"), "<AURORA_ANON>:b@gmail.com", "digest-1"))
    }

    @Test
    fun anonymousFallbackDoesNotPurchaseWhenEnsureLicenseFalse() = runBlocking {
        var purchaseCalled = false
        val session = AuroraAnonymousSession(
            authData = anonData("anon@gmail.com", "tok-anon"),
            fetchedAtMs = 1000L,
            fromAuroraCache = false,
        )
        val result = resolveAnonymousFallbackLicense(
            packageName = "com.example.app",
            ensureLicense = false,
            getSession = { session },
            invalidateSession = {},
            isSkipCached = { false },
            checkLicensed = { AnonymousLicenseCheckOutcome.UNLICENSED },
            acquireFreeLicense = { purchaseCalled = true; true },
            onLicensed = {},
            onAcquireFailed = {},
        )
        assertNull(result)
        assertFalse(purchaseCalled)
    }

    @Test
    fun resolvePlayIntegrityAccountUsesAnonymousFallbackOnlyAsLastResort() = runBlocking {
        var anonCalls = 0
        val zeroAccountResult = resolvePlayIntegrityAccount(
            accountNames = emptyList(),
            cachedLicensedAccounts = emptySet(),
            ensureLicense = true,
            isSkipCached = { false },
            fetchAuthToken = { null },
            checkLicensed = { _, _ -> false },
            acquireFreeLicense = { false },
            onLicensed = {},
            onAcquireFailed = {},
            fallbackAnonymous = {
                anonCalls++
                PlayIntegrityAccountResolution("<AURORA_ANON>:pool@gmail.com", "tok-anon", licensed = true)
            },
        )
        assertEquals("<AURORA_ANON>:pool@gmail.com", zeroAccountResult.accountName)
        assertTrue(zeroAccountResult.licensed)
        assertEquals(1, anonCalls)

        anonCalls = 0
        val workingWorkspaceResult = resolvePlayIntegrityAccount(
            accountNames = listOf("thomas@cyclon.ai"),
            cachedLicensedAccounts = emptySet(),
            ensureLicense = true,
            isSkipCached = { false },
            fetchAuthToken = { "tok-cyclon" },
            checkLicensed = { _, _ -> false },
            acquireFreeLicense = { true },
            onLicensed = {},
            onAcquireFailed = {},
            fallbackAnonymous = {
                anonCalls++
                PlayIntegrityAccountResolution("<AURORA_ANON>:pool@gmail.com", "tok-anon", licensed = true)
            },
        )
        assertEquals("thomas@cyclon.ai", workingWorkspaceResult.accountName)
        assertEquals(0, anonCalls)

        anonCalls = 0
        val disabledResult = resolvePlayIntegrityAccount(
            accountNames = emptyList(),
            cachedLicensedAccounts = emptySet(),
            ensureLicense = false,
            checkExistingLicense = false,
            isSkipCached = { false },
            fetchAuthToken = { null },
            checkLicensed = { _, _ -> false },
            acquireFreeLicense = { false },
            onLicensed = {},
            onAcquireFailed = {},
            fallbackAnonymous = {
                anonCalls++
                PlayIntegrityAccountResolution("<AURORA_ANON>:pool@gmail.com", "tok-anon", licensed = true)
            },
        )
        assertEquals(RESULT_UN_AUTH, disabledResult.accountName)
        assertEquals(0, anonCalls)
    }
}
