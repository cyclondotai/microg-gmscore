/* SPDX-License-Identifier: Apache-2.0 */
package com.google.android.finsky

import android.accounts.Account
import android.accounts.AccountManager
import android.content.Context
import com.android.vending.licensing.ERROR_CONTACTING_SERVER
import com.android.vending.licensing.ErrorResponse
import com.android.vending.licensing.LICENSED
import com.android.vending.licensing.NOT_LICENSED
import com.android.vending.licensing.V2Response
import com.android.vending.licensing.resolveLicenseAcrossAccounts
import com.android.vending.makeTimestamp
import com.google.android.finsky.expressintegrityservice.DeviceIntegrity
import com.google.android.finsky.expressintegrityservice.DeviceIntegrityResponse
import com.google.android.finsky.expressintegrityservice.ExpressIntegritySession
import com.google.android.finsky.expressintegrityservice.IntermediateIntegrity
import com.google.android.finsky.expressintegrityservice.IntermediateIntegrityResponseData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.io.IOException
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.vending.billing.DEFAULT_ACCOUNT_TYPE
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class IntegritySessionRobolectricTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun resetState() {
        expressWarmUpSessionStore.clear()
        context.getSharedPreferences(PLAY_INTEGRITY_LICENSE_CACHE_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        File(context.filesDir, "finsky/shared/express_integrity_valuestore.pb").delete()
    }

    private suspend fun writeWrapper(packageName: String, cloudProject: Long, accountName: String, tokenText: String) {
        val now = makeTimestamp(System.currentTimeMillis())
        val clientKey = ClientKey(generated = now, keySetHandle = "key-$accountName".encodeUtf8())
        val responseData = IntermediateIntegrityResponseData(
            intermediateIntegrity = IntermediateIntegrity(
                packageName = packageName,
                cloudProjectNumber = cloudProject,
                accountName = accountName,
                callerKey = clientKey,
                intermediateToken = tokenText.encodeUtf8(),
                serverGenerated = now,
                webViewRequestMode = 0,
                testErrorCode = null,
                integrityAdvice = null,
            ),
            callerKeyMd5 = "md5",
            appVersionCode = 1,
            deviceIntegrityResponse = DeviceIntegrityResponse(
                deviceIntegrity = DeviceIntegrity(clientKey, null, now, now),
                attemptedDroidGuardTokenRefresh = false,
                deviceKeyMd5 = "dmd5",
                expiredDeviceKey = null,
            ),
            appAccessRiskVerdictEnabled = false,
        )
        updateLocalExpressFilePB(context, responseData)
    }

    @Test
    fun standardIntegrityBindsWarmUpSessionToWarmedAccountAcrossTwoFreshWrappers() = runBlocking {
        val pkg = "com.anthropic.claude"
        val cloudProject = 99887766L
        val accountA = "accountA@gmail.com"
        val accountB = "accountB@gmail.com"
        val am = AccountManager.get(context)
        shadowOf(am).addAccount(Account(accountA, DEFAULT_ACCOUNT_TYPE))
        shadowOf(am).addAccount(Account(accountB, DEFAULT_ACCOUNT_TYPE))

        // Account A is cached as licensed so orderedIntegrityAccountNames prefers A first.
        context.getSharedPreferences(PLAY_INTEGRITY_LICENSE_CACHE_PREFS, Context.MODE_PRIVATE).edit()
            .putLong("$PLAY_INTEGRITY_LICENSED_AT_PREFIX$accountA|$pkg", System.currentTimeMillis())
            .commit()

        // Warm-up 1 succeeds under A; warm-up 2 falls back to B when A's auth fails.
        writeWrapper(pkg, cloudProject, accountA, "token-A")
        val warmUp1 = ExpressIntegritySession(pkg, cloudProject, sessionId = 101L, requestHash = null, originatingWarmUpSessionId = 0L, verdictOptOut = null, webViewRequestMode = 0)
        recordExpressWarmUpSession(context, warmUp1, accountA)

        writeWrapper(pkg, cloudProject, accountB, "token-B")
        val warmUp2 = ExpressIntegritySession(pkg, cloudProject, sessionId = 202L, requestHash = null, originatingWarmUpSessionId = 0L, verdictOptOut = null, webViewRequestMode = 0)
        recordExpressWarmUpSession(context, warmUp2, accountB)

        // Token request referencing warm-up 2 MUST pick B's wrapper even though A is fresh and ordered first.
        val req2 = ExpressIntegritySession(pkg, cloudProject, sessionId = 303L, requestHash = "h", originatingWarmUpSessionId = 202L, verdictOptOut = null, webViewRequestMode = 0)
        val wrapper2 = getIntegrityRequestWrapper(
            context = context,
            expressIntegritySession = req2,
            preferredAccountNames = preferredIntegrityAccountNamesForRequest(context, req2),
            boundAccountName = lookupExpressWarmUpAccount(req2),
        )
        assertEquals(accountB, wrapper2?.accountName)
        assertEquals("token-B", wrapper2?.deviceIntegrityWrapper?.deviceIntegrityToken?.utf8())

        // Token request referencing warm-up 1 still picks A's wrapper.
        val req1 = ExpressIntegritySession(pkg, cloudProject, sessionId = 304L, requestHash = "h", originatingWarmUpSessionId = 101L, verdictOptOut = null, webViewRequestMode = 0)
        val wrapper1 = getIntegrityRequestWrapper(
            context = context,
            expressIntegritySession = req1,
            preferredAccountNames = preferredIntegrityAccountNamesForRequest(context, req1),
            boundAccountName = lookupExpressWarmUpAccount(req1),
        )
        assertEquals(accountA, wrapper1?.accountName)
        assertEquals("token-A", wrapper1?.deviceIntegrityWrapper?.deviceIntegrityToken?.utf8())

        // After process restart (in-memory session map cleared), persisted last-warmed account still prefers B.
        expressWarmUpSessionStore.clear()
        val afterRestart = getIntegrityRequestWrapper(
            context = context,
            expressIntegritySession = req2,
            preferredAccountNames = preferredIntegrityAccountNamesForRequest(context, req2),
            boundAccountName = lookupExpressWarmUpAccount(req2),
        )
        assertEquals(accountB, afterRestart?.accountName)
    }

    @Test
    fun orderedIntegrityAccountNamesHonorsLicensedTtlAndDeduplicatesUnauth() {
        val pkg = "com.anthropic.claude"
        val am = AccountManager.get(context)
        shadowOf(am).addAccount(Account("work@corp.com", DEFAULT_ACCOUNT_TYPE))
        shadowOf(am).addAccount(Account("personal@gmail.com", DEFAULT_ACCOUNT_TYPE))

        val prefs = context.getSharedPreferences(PLAY_INTEGRITY_LICENSE_CACHE_PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        // Fresh licensed cache on work@corp.com puts it first.
        prefs.edit().putLong("$PLAY_INTEGRITY_LICENSED_AT_PREFIX" + "work@corp.com|$pkg", now - 60_000L).commit()
        assertEquals(listOf("work@corp.com", "personal@gmail.com"), orderedIntegrityAccountNames(context, pkg))

        // Expired (> 7 days) licensed cache falls back to consumer-first order.
        prefs.edit().putLong("$PLAY_INTEGRITY_LICENSED_AT_PREFIX" + "work@corp.com|$pkg", now - PLAY_INTEGRITY_LICENSED_TTL_MS - 1_000L).commit()
        assertEquals(listOf("personal@gmail.com", "work@corp.com"), orderedIntegrityAccountNames(context, pkg))
    }

    @Test
    fun resolveLicenseAcrossAccountsContinuesPastPerAccountErrorsAndPropagatesCancellation() = runBlocking {
        val checked = mutableListOf<String>()
        val result = resolveLicenseAcrossAccounts(
            accounts = listOf("broken@gmail.com", "entitled@corp.com"),
            purchaseFreeApps = false,
            checkAccount = { account ->
                checked += account
                if (account == "broken@gmail.com") throw IOException("token fetch failed")
                V2Response(LICENSED, "jwt-token")
            },
            acquireFreeApp = { false },
        )
        assertEquals(LICENSED, result.result)
        assertEquals(listOf("broken@gmail.com", "entitled@corp.com"), checked)

        val acquired = mutableListOf<String>()
        val acquireFallback = resolveLicenseAcrossAccounts(
            accounts = listOf("broken@gmail.com", "fallback@corp.com"),
            purchaseFreeApps = true,
            checkAccount = { account ->
                if (account == "fallback@corp.com" && "fallback@corp.com" in acquired) {
                    V2Response(LICENSED, "jwt-after-purchase")
                } else {
                    ErrorResponse(NOT_LICENSED)
                }
            },
            acquireFreeApp = { account ->
                if (account == "broken@gmail.com") throw IllegalStateException("auth timed out")
                acquired += account
                true
            },
        )
        assertEquals(LICENSED, acquireFallback.result)
        assertEquals(listOf("fallback@corp.com"), acquired)

        var cancellationPropagated = false
        try {
            resolveLicenseAcrossAccounts(
                accounts = listOf("a@gmail.com", "b@gmail.com"),
                purchaseFreeApps = true,
                checkAccount = { throw CancellationException("cancelled") },
                acquireFreeApp = { false },
            )
        } catch (_: CancellationException) {
            cancellationPropagated = true
        }
        assertTrue(cancellationPropagated)

        val allError = resolveLicenseAcrossAccounts(
            accounts = listOf("broken@gmail.com"),
            purchaseFreeApps = false,
            checkAccount = { throw IOException("offline") },
            acquireFreeApp = { false },
        )
        assertEquals(ERROR_CONTACTING_SERVER, allError.result)
    }
}
