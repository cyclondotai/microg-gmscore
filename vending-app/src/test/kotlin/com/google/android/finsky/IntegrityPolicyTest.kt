/* SPDX-License-Identifier: Apache-2.0 */
package com.google.android.finsky

import com.google.android.finsky.model.IntegrityErrorCode
import com.google.android.finsky.model.StandardIntegrityException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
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
        assertEquals(listOf("personal@gmail.com", "work@corp.com"), checked)
        assertEquals(listOf("personal@gmail.com"), acquired)
        assertEquals(listOf("personal@gmail.com"), cachedLicensed)
    }

    @Test fun existingLicenseOnSecondAccountWinsWithoutPurchasingOnFirst() = runBlocking {
        val checked = mutableListOf<String>()
        val acquired = mutableListOf<String>()

        val result = resolvePlayIntegrityAccount(
            accountNames = listOf("personal@gmail.com", "work@corp.com"),
            cachedLicensedAccounts = emptySet(),
            ensureLicense = true,
            isSkipCached = { false },
            fetchAuthToken = { "tok-$it" },
            checkLicensed = { name, _ -> checked += name; name == "work@corp.com" },
            acquireFreeLicense = { name -> acquired += name; true },
            onLicensed = {},
            onAcquireFailed = {},
        )

        assertEquals("work@corp.com", result.accountName)
        assertTrue(result.licensed)
        assertEquals(listOf("personal@gmail.com", "work@corp.com"), checked)
        assertTrue(acquired.isEmpty())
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

    @Test fun purchaseBackoffDoesNotSuppressEntitlementCheck() = runBlocking {
        val checked = mutableListOf<String>()
        val acquired = mutableListOf<String>()
        val licensed = mutableListOf<String>()

        val result = resolvePlayIntegrityAccount(
            accountNames = listOf("first@gmail.com", "second@gmail.com"),
            cachedLicensedAccounts = emptySet(),
            ensureLicense = true,
            isSkipCached = { it == "first@gmail.com" },
            fetchAuthToken = { "tok-$it" },
            checkLicensed = { name, _ -> checked += name; name == "first@gmail.com" },
            acquireFreeLicense = { name -> acquired += name; false },
            onLicensed = { licensed += it },
            onAcquireFailed = {},
        )

        assertEquals("first@gmail.com", result.accountName)
        assertTrue(result.licensed)
        assertEquals(listOf("first@gmail.com"), checked)
        assertTrue(acquired.isEmpty())
        assertEquals(listOf("first@gmail.com"), licensed)
    }

    @Test fun purchaseBackoffSkipsPurchaseAttemptAndFallsThroughToNextAccount() = runBlocking {
        val checked = mutableListOf<String>()
        val acquired = mutableListOf<String>()

        val result = resolvePlayIntegrityAccount(
            accountNames = listOf("first@gmail.com", "second@gmail.com"),
            cachedLicensedAccounts = emptySet(),
            ensureLicense = true,
            isSkipCached = { it == "first@gmail.com" },
            fetchAuthToken = { "tok-$it" },
            checkLicensed = { name, _ -> checked += name; false },
            acquireFreeLicense = { name -> acquired += name; name == "second@gmail.com" },
            onLicensed = {},
            onAcquireFailed = {},
        )

        assertEquals("second@gmail.com", result.accountName)
        assertTrue(result.licensed)
        assertEquals(listOf("first@gmail.com", "second@gmail.com"), checked)
        assertEquals(listOf("second@gmail.com"), acquired)
    }

    @Test fun allAccountsSkipCachedSkipsAllPurchasesAndFallsBack() = runBlocking {
        val checked = mutableListOf<String>()
        var acquireCalls = 0

        val result = resolvePlayIntegrityAccount(
            accountNames = listOf("first@gmail.com", "second@gmail.com"),
            cachedLicensedAccounts = emptySet(),
            ensureLicense = true,
            isSkipCached = { true },
            fetchAuthToken = { "tok-$it" },
            checkLicensed = { name, _ -> checked += name; false },
            acquireFreeLicense = { acquireCalls++; true },
            onLicensed = {},
            onAcquireFailed = {},
        )

        assertEquals("first@gmail.com", result.accountName)
        assertFalse(result.licensed)
        assertEquals(listOf("first@gmail.com", "second@gmail.com"), checked)
        assertEquals(0, acquireCalls)
    }

    @Test fun ensureLicenseFalseStillFindsLicensedWorkspaceWhenLicensingEnabled() = runBlocking {
        var acquireCalls = 0

        val result = resolvePlayIntegrityAccount(
            accountNames = listOf("work@corp.com", "personal@gmail.com"),
            cachedLicensedAccounts = emptySet(),
            ensureLicense = false,
            checkExistingLicense = true,
            isSkipCached = { false },
            fetchAuthToken = { "tok-$it" },
            checkLicensed = { name, _ -> name == "work@corp.com" },
            acquireFreeLicense = { acquireCalls++; true },
            onLicensed = {},
            onAcquireFailed = {},
        )

        assertEquals("work@corp.com", result.accountName)
        assertTrue(result.licensed)
        assertEquals(0, acquireCalls)
    }

    @Test fun licensingDisabledPreservesOriginalAccountOrderWithoutProbing() = runBlocking {
        var checkCalls = 0
        var acquireCalls = 0

        val result = resolvePlayIntegrityAccount(
            accountNames = listOf("work@corp.com", "personal@gmail.com"),
            cachedLicensedAccounts = emptySet(),
            ensureLicense = false,
            checkExistingLicense = false,
            isSkipCached = { false },
            fetchAuthToken = { "tok-$it" },
            checkLicensed = { _, _ -> checkCalls++; true },
            acquireFreeLicense = { acquireCalls++; true },
            onLicensed = {},
            onAcquireFailed = {},
        )

        assertEquals("work@corp.com", result.accountName)
        assertFalse(result.licensed)
        assertEquals(0, checkCalls)
        assertEquals(0, acquireCalls)
    }

    @Test fun missingAuthTokenSkipsFirstAccountAndUsesNext() = runBlocking {
        val result = resolvePlayIntegrityAccount(
            accountNames = listOf("broken@gmail.com", "working@gmail.com"),
            cachedLicensedAccounts = emptySet(),
            ensureLicense = true,
            isSkipCached = { false },
            fetchAuthToken = { if (it == "broken@gmail.com") null else "tok-$it" },
            checkLicensed = { _, _ -> true },
            acquireFreeLicense = { false },
            onLicensed = {},
            onAcquireFailed = {},
        )

        assertEquals("working@gmail.com", result.accountName)
        assertEquals("tok-working@gmail.com", result.authToken)
        assertTrue(result.licensed)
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

    @Test fun warmUpSessionBindingSelectsExactAccountWrapperWhenAccountAvailabilityChanges() {
        data class Wrapper(val account: String, val expired: Boolean, val tag: String)
        val store = WarmUpSessionStore()
        val key1 = WarmUpSessionKey("com.anthropic.claude", 123L, webViewRequestMode = 0, sessionId = 101L)
        val key2 = WarmUpSessionKey("com.anthropic.claude", 123L, webViewRequestMode = 0, sessionId = 202L)
        store.bind(key1, "accountA@gmail.com")
        // Account A's auth fails on warm-up 2, so warm-up 2 succeeds under B while A still has a fresh wrapper.
        store.bind(key2, "accountB@gmail.com")

        val candidates = listOf(
            Wrapper("accountA@gmail.com", expired = false, tag = "wrapper-A"),
            Wrapper("accountB@gmail.com", expired = false, tag = "wrapper-B"),
        )
        val preferredOrder = listOf("accountA@gmail.com", "accountB@gmail.com")

        val forSession2 = selectIntegrityRequestWrapper(
            candidates = candidates,
            preferredAccountNames = preferredOrder,
            accountNameOf = { it.account },
            isExpired = { it.expired },
            boundAccountName = store.lookup(key2),
        )
        assertEquals("wrapper-B", forSession2?.tag)

        val forSession1 = selectIntegrityRequestWrapper(
            candidates = candidates,
            preferredAccountNames = preferredOrder,
            accountNameOf = { it.account },
            isExpired = { it.expired },
            boundAccountName = store.lookup(key1),
        )
        assertEquals("wrapper-A", forSession1?.tag)

        // If the bound account's wrapper expired, do NOT silently switch to another account's wrapper.
        val boundExpired = selectIntegrityRequestWrapper(
            candidates = listOf(
                Wrapper("accountA@gmail.com", expired = false, tag = "wrapper-A"),
                Wrapper("accountB@gmail.com", expired = true, tag = "wrapper-B-expired"),
            ),
            preferredAccountNames = preferredOrder,
            accountNameOf = { it.account },
            isExpired = { it.expired },
            boundAccountName = store.lookup(key2),
        )
        assertEquals("wrapper-B-expired", boundExpired?.tag)
    }

    @Test fun cancelledAuthWaitReleasesPackageMutexForNextCaller() = runBlocking {
        val mutex = Mutex()
        val enteredLock = CompletableDeferred<Unit>()
        val futureCancelled = AtomicBoolean(false)

        val firstCaller = launch {
            mutex.withLock {
                enteredLock.complete(Unit)
                suspendCancellableCoroutine<String?> { continuation ->
                    continuation.invokeOnCancellation { futureCancelled.set(true) }
                }
            }
        }

        enteredLock.await()
        assertTrue(mutex.isLocked)

        val secondEntered = CompletableDeferred<Unit>()
        val secondCaller = launch {
            mutex.withLock {
                secondEntered.complete(Unit)
            }
        }

        firstCaller.cancel()
        withTimeout(2_000L) {
            secondEntered.await()
        }
        secondCaller.join()
        assertTrue(futureCancelled.get())
        assertFalse(mutex.isLocked)
    }
}
