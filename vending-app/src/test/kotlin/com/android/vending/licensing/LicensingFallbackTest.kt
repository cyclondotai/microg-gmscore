/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.vending.licensing

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LicensingFallbackTest {

    @Test
    fun personalAccountLicensedSkipsAnonymousFallback() = runBlocking {
        var anonCalled = false
        val result = resolveLicenseWithAnonymousFallback(
            accounts = listOf("user@example.com"),
            purchaseFreeApps = true,
            checkAccount = { V2Response(LICENSED, "personal-jwt") },
            acquireFreeApp = { false },
            getAnonymousSession = {
                anonCalled = true
                "anon-session"
            },
            invalidateAnonymousSession = {},
            checkAnonymous = { ErrorResponse(NOT_LICENSED) },
            acquireAnonymousFreeApp = { false },
        )

        assertFalse(anonCalled)
        assertEquals(LICENSED, result?.result)
        assertEquals("personal-jwt", (result as V2Response).jwt)
    }

    @Test
    fun personalFailureFallsBackToAnonymousPurchaseAndRecheck() = runBlocking {
        var anonChecks = 0
        var anonAcquired = false
        val result = resolveLicenseWithAnonymousFallback(
            accounts = listOf("us-user@example.com"),
            purchaseFreeApps = true,
            checkAccount = { ErrorResponse(NOT_LICENSED) },
            acquireFreeApp = { false }, // e.g. HTTP 400 region restriction
            getAnonymousSession = { "anon-session" },
            invalidateAnonymousSession = {},
            checkAnonymous = {
                anonChecks++
                if (anonAcquired) V2Response(LICENSED, "anon-jwt") else ErrorResponse(NOT_LICENSED)
            },
            acquireAnonymousFreeApp = {
                anonAcquired = true
                true
            },
        )

        assertTrue(anonAcquired)
        assertEquals(2, anonChecks)
        assertEquals(LICENSED, result?.result)
        assertEquals("anon-jwt", (result as V2Response).jwt)
    }

    @Test
    fun noPersonalAccountsUsesAnonymousFallback() = runBlocking {
        val result = resolveLicenseWithAnonymousFallback<String, String>(
            accounts = emptyList(),
            purchaseFreeApps = true,
            checkAccount = { error("should not be called") },
            acquireFreeApp = { error("should not be called") },
            getAnonymousSession = { "anon-session" },
            invalidateAnonymousSession = {},
            checkAnonymous = { V2Response(LICENSED, "anon-no-acct-jwt") },
            acquireAnonymousFreeApp = { false },
        )

        assertEquals(LICENSED, result?.result)
        assertEquals("anon-no-acct-jwt", (result as V2Response).jwt)
    }

    @Test
    fun anonymous401InvalidatesAndRefreshesOnce() = runBlocking {
        val invalidated = mutableListOf<String>()
        val refreshFlags = mutableListOf<Boolean>()
        val result = resolveLicenseWithAnonymousFallback<String, String>(
            accounts = emptyList(),
            purchaseFreeApps = false,
            checkAccount = { error("unused") },
            acquireFreeApp = { error("unused") },
            getAnonymousSession = { forceRefresh ->
                refreshFlags.add(forceRefresh)
                if (forceRefresh) "fresh-session" else "stale-session"
            },
            invalidateAnonymousSession = { invalidated.add(it) },
            checkAnonymous = { session ->
                if (session == "stale-session") {
                    throw LicenseAuthExpiredException()
                }
                V2Response(LICENSED, "refreshed-jwt")
            },
            acquireAnonymousFreeApp = { false },
        )

        assertEquals(listOf(false, true), refreshFlags)
        assertEquals(listOf("stale-session"), invalidated)
        assertEquals(LICENSED, result?.result)
        assertEquals("refreshed-jwt", (result as V2Response).jwt)
    }

    @Test
    fun bothPersonalAndAnonymousFailReturnsNegativeResult() = runBlocking {
        val result = resolveLicenseWithAnonymousFallback(
            accounts = listOf("user@example.com"),
            purchaseFreeApps = true,
            checkAccount = { ErrorResponse(NOT_LICENSED) },
            acquireFreeApp = { false },
            getAnonymousSession = { "anon-session" },
            invalidateAnonymousSession = {},
            checkAnonymous = { ErrorResponse(NOT_LICENSED) },
            acquireAnonymousFreeApp = { false },
        )

        assertEquals(NOT_LICENSED, result?.result)
    }
}
