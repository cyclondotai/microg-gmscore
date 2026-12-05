/* SPDX-License-Identifier: Apache-2.0 */
package com.google.android.finsky

import com.google.android.finsky.model.IntegrityErrorCode
import com.google.android.finsky.model.StandardIntegrityException
import kotlinx.coroutines.runBlocking
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class IntegrityPolicyTest {
    private val now = 1_791_288_000L
    private fun refresh(age: Long, sinceRefresh: Long = 601, hasToken: Boolean = true) =
        shouldRefreshDeviceIntegrity(now, now - age, now - sinceRefresh, 432000, 100800, 600, hasToken)

    @Test fun freshCachedTokenSurvivesWarmUp() { assertFalse(refresh(60)) }
    @Test fun softExpirationHonorsRefreshInterval() {
        assertFalse(refresh(100800, 599))
        assertTrue(refresh(100800, 600))
    }
    @Test fun hardExpirationCannotBePostponedByRecentRefresh() { assertTrue(refresh(432000, 1)) }
    @Test fun missingTokenOrTimestampRequiresRefresh() {
        assertTrue(refresh(0, hasToken = false))
        assertTrue(refresh(now))
    }
    @Test fun clockRollbackInvalidatesFutureCache() { assertTrue(refresh(-1)) }
    @Test fun specificClassicErrorsRemainActionable() {
        for (code in listOf(IntegrityErrorCode.NONCE_TOO_SHORT, IntegrityErrorCode.API_NOT_AVAILABLE, IntegrityErrorCode.TOO_MANY_REQUESTS)) {
            assertEquals(code, StandardIntegrityException(code, "test").classicIntegrityErrorCode())
        }
        assertEquals(IntegrityErrorCode.NETWORK_ERROR, IOException("offline").classicIntegrityErrorCode())
        assertEquals(IntegrityErrorCode.INTERNAL_ERROR, IllegalStateException().classicIntegrityErrorCode())
    }

    @Test fun consumerAccountDetectionHandlesDomainsAndCase() {
        assertTrue(isConsumerGoogleAccount("alice@gmail.com"))
        assertTrue(isConsumerGoogleAccount("ALICE@GOOGLEMAIL.COM"))
        assertFalse(isConsumerGoogleAccount("jacob@riff.dk"))
        assertFalse(isConsumerGoogleAccount("not-an-email"))
        assertFalse(isConsumerGoogleAccount("alice@"))
    }

    @Test fun accountOrderingPrefersLicensedThenConsumerThenWorkspace() {
        val ordered = orderPlayIntegrityAccountNames(
            accountNames = listOf("work@corp.com", "alt@gmail.com", "corp-licensed@corp.com", "main@gmail.com", "work@corp.com"),
            licensedAccounts = setOf("corp-licensed@corp.com", "main@gmail.com"),
        )
        assertEquals(
            listOf("main@gmail.com", "corp-licensed@corp.com", "alt@gmail.com", "work@corp.com"),
            ordered,
        )
    }

    @Test fun workspaceFirstPrefersConsumerGmailForIntegrityAndAcquiresFreeLicense() = runBlocking {
        val checked = mutableListOf<String>()
        val acquired = mutableListOf<String>()
        val cachedLicensed = mutableListOf<String>()

        val result = resolvePlayIntegrityAccount(
            accountNames = listOf("work@corp.com", "personal@gmail.com"),
            cachedLicensedAccounts = emptySet(),
            ensureLicense = true,
            isSkipCached = { false },
            fetchAuthToken = { "tok-$it" },
            checkLicensed = { name, _ -> checked += name; false },
            acquireFreeLicense = { name -> acquired += name; name == "personal@gmail.com" },
            onLicensed = { cachedLicensed += it },
            onAcquireFailed = {},
        )

        assertEquals("personal@gmail.com", result.accountName)
        assertEquals("tok-personal@gmail.com", result.authToken)
        assertTrue(result.licensed)
        assertEquals(listOf("personal@gmail.com"), checked)
        assertEquals(listOf("personal@gmail.com"), acquired)
        assertEquals(listOf("personal@gmail.com"), cachedLicensed)
    }

    @Test fun fallsThroughToSecondAccountWhenFirstCannotAcquireLicense() = runBlocking {
        val failed = mutableListOf<String>()
        val licensed = mutableListOf<String>()

        val result = resolvePlayIntegrityAccount(
            accountNames = listOf("first@gmail.com", "second@gmail.com"),
            cachedLicensedAccounts = emptySet(),
            ensureLicense = true,
            isSkipCached = { false },
            fetchAuthToken = { "tok-$it" },
            checkLicensed = { _, _ -> false },
            acquireFreeLicense = { it == "second@gmail.com" },
            onLicensed = { licensed += it },
            onAcquireFailed = { failed += it },
        )

        assertEquals("second@gmail.com", result.accountName)
        assertTrue(result.licensed)
        assertEquals(listOf("first@gmail.com"), failed)
        assertEquals(listOf("second@gmail.com"), licensed)
    }

    @Test fun singleWorkspaceAccountStillAcquiresFreeLicense() = runBlocking {
        val result = resolvePlayIntegrityAccount(
            accountNames = listOf("jacob@riff.dk"),
            cachedLicensedAccounts = emptySet(),
            ensureLicense = true,
            isSkipCached = { false },
            fetchAuthToken = { "tok-$it" },
            checkLicensed = { _, _ -> false },
            acquireFreeLicense = { true },
            onLicensed = {},
            onAcquireFailed = {},
        )

        assertEquals("jacob@riff.dk", result.accountName)
        assertTrue(result.licensed)
    }

    @Test fun cachedLicensedAccountSkipsNetworkLicenseCalls() = runBlocking {
        var checkCalls = 0
        var acquireCalls = 0

        val result = resolvePlayIntegrityAccount(
            accountNames = listOf("work@corp.com", "personal@gmail.com"),
            cachedLicensedAccounts = setOf("personal@gmail.com"),
            ensureLicense = true,
            isSkipCached = { false },
            fetchAuthToken = { "tok-$it" },
            checkLicensed = { _, _ -> checkCalls++; false },
            acquireFreeLicense = { acquireCalls++; false },
            onLicensed = {},
            onAcquireFailed = {},
        )

        assertEquals("personal@gmail.com", result.accountName)
        assertTrue(result.licensed)
        assertEquals(0, checkCalls)
        assertEquals(0, acquireCalls)
    }

    @Test fun paidOrUnavailableAppFallsBackCleanlyToFirstOrderedAccount() = runBlocking {
        val result = resolvePlayIntegrityAccount(
            accountNames = listOf("work@corp.com", "personal@gmail.com"),
            cachedLicensedAccounts = emptySet(),
            ensureLicense = true,
            isSkipCached = { false },
            fetchAuthToken = { "tok-$it" },
            checkLicensed = { _, _ -> false },
            acquireFreeLicense = { false },
            onLicensed = {},
            onAcquireFailed = {},
        )

        assertEquals("personal@gmail.com", result.accountName)
        assertEquals("tok-personal@gmail.com", result.authToken)
        assertFalse(result.licensed)
    }

    @Test fun skipCachedAccountDefersToNextAccount() = runBlocking {
        val checked = mutableListOf<String>()

        val result = resolvePlayIntegrityAccount(
            accountNames = listOf("first@gmail.com", "second@gmail.com"),
            cachedLicensedAccounts = emptySet(),
            ensureLicense = true,
            isSkipCached = { it == "first@gmail.com" },
            fetchAuthToken = { "tok-$it" },
            checkLicensed = { name, _ -> checked += name; true },
            acquireFreeLicense = { false },
            onLicensed = {},
            onAcquireFailed = {},
        )

        assertEquals("second@gmail.com", result.accountName)
        assertTrue(result.licensed)
        assertEquals(listOf("second@gmail.com"), checked)
    }

    @Test fun noAccountsReturnsUnauth() = runBlocking {
        val result = resolvePlayIntegrityAccount(
            accountNames = emptyList(),
            cachedLicensedAccounts = emptySet(),
            ensureLicense = true,
            isSkipCached = { false },
            fetchAuthToken = { null },
            checkLicensed = { _, _ -> false },
            acquireFreeLicense = { false },
            onLicensed = {},
            onAcquireFailed = {},
        )

        assertEquals(RESULT_UN_AUTH, result.accountName)
        assertEquals("", result.authToken)
        assertFalse(result.licensed)
    }

    @Test fun cacheFreshnessChecksTtlAndClockRollback() {
        val ttl = 1000L
        assertFalse(isCacheEntryFresh(cachedAtMs = 0L, nowMs = 500L, ttlMs = ttl))
        assertTrue(isCacheEntryFresh(cachedAtMs = 100L, nowMs = 1099L, ttlMs = ttl))
        assertFalse(isCacheEntryFresh(cachedAtMs = 100L, nowMs = 1100L, ttlMs = ttl))
        assertFalse(isCacheEntryFresh(cachedAtMs = 2000L, nowMs = 1000L, ttlMs = ttl))
    }

    @Test fun wrapperSelectionSkipsExpiredWrapperWhenFreshFallbackExists() {
        data class Wrapper(val account: String, val expired: Boolean)
        val selected = selectIntegrityRequestWrapper(
            candidates = listOf(Wrapper("old@gmail.com", expired = true), Wrapper("fresh@gmail.com", expired = false)),
            preferredAccountNames = listOf("old@gmail.com", "fresh@gmail.com"),
            accountNameOf = { it.account },
            isExpired = { it.expired },
        )
        assertEquals("fresh@gmail.com", selected?.account)

        val allExpired = selectIntegrityRequestWrapper(
            candidates = listOf(Wrapper("old@gmail.com", expired = true)),
            preferredAccountNames = listOf("old@gmail.com"),
            accountNameOf = { it.account },
            isExpired = { it.expired },
        )
        assertEquals("old@gmail.com", allExpired?.account)
    }
}
