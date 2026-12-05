/* SPDX-License-Identifier: Apache-2.0 */
package com.google.android.finsky

import android.accounts.Account
import android.accounts.AccountManager
import android.accounts.AccountManagerFuture
import android.content.Context
import android.os.Bundle
import com.android.vending.licensing.ERROR_CONTACTING_SERVER
import com.android.vending.licensing.ERROR_NOT_MARKET_MANAGED
import com.android.vending.licensing.ErrorResponse
import com.android.vending.licensing.LICENSED
import com.android.vending.licensing.LICENSED_OLD_KEY
import com.android.vending.licensing.NOT_LICENSED
import com.android.vending.licensing.V1Response
import com.android.vending.licensing.V2Response
import com.android.vending.licensing.resolveLicenseAcrossAccounts
import com.android.vending.makeTimestamp
import com.google.android.finsky.expressintegrityservice.DeviceIntegrity
import com.google.android.finsky.expressintegrityservice.DeviceIntegrityResponse
import com.google.android.finsky.expressintegrityservice.ExpressIntegritySession
import com.google.android.finsky.expressintegrityservice.IntermediateIntegrity
import com.google.android.finsky.expressintegrityservice.IntermediateIntegrityResponseData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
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
        val wrapper2 = resolveIntegrityRequestWrapperForSession(context, req2)
        assertEquals(accountB, wrapper2?.accountName)
        assertEquals("token-B", wrapper2?.deviceIntegrityWrapper?.deviceIntegrityToken?.utf8())

        // Token request referencing warm-up 1 still picks A's wrapper.
        val req1 = ExpressIntegritySession(pkg, cloudProject, sessionId = 304L, requestHash = "h", originatingWarmUpSessionId = 101L, verdictOptOut = null, webViewRequestMode = 0)
        val wrapper1 = resolveIntegrityRequestWrapperForSession(context, req1)
        assertEquals(accountA, wrapper1?.accountName)
        assertEquals("token-A", wrapper1?.deviceIntegrityWrapper?.deviceIntegrityToken?.utf8())

        // After process restart (in-memory session map cleared), persisted per-session bindings keep BOTH A and B distinct.
        expressWarmUpSessionStore.clear()
        val aAfterRestart = resolveIntegrityRequestWrapperForSession(context, req1)
        val bAfterRestart = resolveIntegrityRequestWrapperForSession(context, req2)
        assertEquals(accountA, aAfterRestart?.accountName)
        assertEquals(accountB, bAfterRestart?.accountName)

        // Unknown / evicted warm-up session ID must invalidate instead of switching accounts.
        val unknownReq = ExpressIntegritySession(pkg, cloudProject, sessionId = 305L, requestHash = "h", originatingWarmUpSessionId = 999L, verdictOptOut = null, webViewRequestMode = 0)
        assertNull(resolveIntegrityRequestWrapperForSession(context, unknownReq))

        // Removing the bound Google account must invalidate its provider even while its wrapper is unexpired.
        am.removeAccountExplicitly(Account(accountA, DEFAULT_ACCOUNT_TYPE))
        assertNull(resolveIntegrityRequestWrapperForSession(context, req1))
        assertEquals(accountB, resolveIntegrityRequestWrapperForSession(context, req2)?.accountName)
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

        // Signed LICENSED_OLD_KEY must survive a later account's error and skip free-app acquisition.
        var acquireCallsForOldKey = 0
        val oldKeyResult = resolveLicenseAcrossAccounts(
            accounts = listOf("consumer@gmail.com", "work@corp.com"),
            purchaseFreeApps = true,
            checkAccount = { account ->
                if (account == "consumer@gmail.com") {
                    V1Response(LICENSED_OLD_KEY, "signed-data", "sig")
                } else {
                    ErrorResponse(ERROR_CONTACTING_SERVER)
                }
            },
            acquireFreeApp = { acquireCallsForOldKey++; true },
        )
        assertEquals(LICENSED_OLD_KEY, oldKeyResult.result)
        assertEquals(0, acquireCallsForOldKey)

        // Acquisition returning a definitive server code stops acquiring on remaining accounts.
        var acquireAttempts = 0
        val notManaged = resolveLicenseAcrossAccounts(
            accounts = listOf("first@gmail.com", "second@gmail.com"),
            purchaseFreeApps = true,
            checkAccount = {
                if (acquireAttempts > 0) ErrorResponse(ERROR_NOT_MARKET_MANAGED) else ErrorResponse(NOT_LICENSED)
            },
            acquireFreeApp = { acquireAttempts++; true },
        )
        assertEquals(ERROR_NOT_MARKET_MANAGED, notManaged.result)
        assertEquals(1, acquireAttempts)
    }

    @Test
    fun awaitAuthTokenFutureCancelsPendingFutureOnTimeoutAndCallerCancellation() {
        class PendingFuture : AccountManagerFuture<Bundle> {
            val cancelled = AtomicBoolean(false)
            override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
                cancelled.set(true)
                return true
            }
            override fun isCancelled(): Boolean = cancelled.get()
            override fun isDone(): Boolean = cancelled.get()
            override fun getResult(): Bundle = error("pending")
            override fun getResult(timeout: Long, unit: TimeUnit?): Bundle = error("pending")
        }

        // 1. Timeout returns null and cancels the pending AccountManagerFuture.
        val timeoutFuture = PendingFuture()
        val timedOutResult = runBlocking {
            awaitAuthTokenFuture(timeoutMs = 50L) { timeoutFuture }
        }
        assertNull(timedOutResult)
        assertTrue(timeoutFuture.cancelled.get())

        // 2. Caller cancellation inside the package mutex cancels the future and releases the lock for the next caller.
        val mutex = Mutex()
        val cancelFuture = PendingFuture()
        val enteredLock = CountDownLatch(1)
        val firstJob = AtomicReference<Job>()
        val firstFinished = CountDownLatch(1)

        val caller1 = Thread {
            try {
                runBlocking {
                    firstJob.set(coroutineContext[Job])
                    mutex.withLock {
                        enteredLock.countDown()
                        awaitAuthTokenFuture(timeoutMs = 15_000L) { cancelFuture }
                    }
                }
            } catch (_: CancellationException) {
                // expected
            } finally {
                firstFinished.countDown()
            }
        }
        caller1.start()
        assertTrue(enteredLock.await(2, TimeUnit.SECONDS))
        assertTrue(mutex.isLocked)

        firstJob.get().cancel()
        assertTrue(firstFinished.await(2, TimeUnit.SECONDS))
        assertTrue(cancelFuture.cancelled.get())
        assertFalse(mutex.isLocked)

        val secondAcquired = runBlocking {
            mutex.withLock { true }
        }
        assertTrue(secondAcquired)

        // 3. Successful callback delivers the auth token string.
        val delivered = runBlocking {
            awaitAuthTokenFuture(timeoutMs = 2_000L) { callback ->
                val doneFuture = object : AccountManagerFuture<Bundle> {
                    override fun cancel(mayInterruptIfRunning: Boolean): Boolean = false
                    override fun isCancelled(): Boolean = false
                    override fun isDone(): Boolean = true
                    override fun getResult(): Bundle = Bundle().apply {
                        putString(AccountManager.KEY_AUTHTOKEN, "live-token")
                    }
                    override fun getResult(timeout: Long, unit: TimeUnit?): Bundle = getResult()
                }
                callback.run(doneFuture)
                doneFuture
            }
        }
        assertEquals("live-token", delivered)
    }

    @Test
    fun standardIntegrityIsolatesOverlappingRotatedAnonymousWarmUpsAndOrdersBeforeUnauth() = runBlocking {
        val pkg = "com.anthropic.claude"
        val cloudProject = 90637372055L
        val anonA = anonymousIntegrityAccountName("anona@gmail.com")
        val anonB = anonymousIntegrityAccountName("anonb@gmail.com")

        // Zero user Google accounts: preferred order MUST put anonymous ahead of RESULT_UN_AUTH.
        val zeroAccountReq = ExpressIntegritySession(pkg, cloudProject, 0L, null, 0L, null, webViewRequestMode = 0)
        assertEquals(
            listOf(anonB, RESULT_AURORA_ANON, RESULT_UN_AUTH),
            preferredIntegrityAccountNamesForRequest(context, zeroAccountReq, activeAnonymousAccountName = anonB),
        )

        // Two overlapping warm-ups under rotated anonymous accounts keep distinct wrappers.
        writeWrapper(pkg, cloudProject, anonA, "token-anon-A")
        recordExpressWarmUpSession(
            context,
            ExpressIntegritySession(pkg, cloudProject, 424201L, null, 0L, null, webViewRequestMode = 0),
            anonA,
        )
        writeWrapper(pkg, cloudProject, anonB, "token-anon-B")
        recordExpressWarmUpSession(
            context,
            ExpressIntegritySession(pkg, cloudProject, 424202L, null, 0L, null, webViewRequestMode = 0),
            anonB,
        )

        val resolvedA = resolveIntegrityRequestWrapperForSession(
            context,
            ExpressIntegritySession(pkg, cloudProject, 0L, null, 424201L, null, webViewRequestMode = 0),
        )
        val resolvedB = resolveIntegrityRequestWrapperForSession(
            context,
            ExpressIntegritySession(pkg, cloudProject, 0L, null, 424202L, null, webViewRequestMode = 0),
        )
        assertEquals(anonA, resolvedA?.accountName)
        assertEquals("token-anon-A", resolvedA?.deviceIntegrityWrapper?.deviceIntegrityToken?.utf8())
        assertEquals(anonB, resolvedB?.accountName)
        assertEquals("token-anon-B", resolvedB?.deviceIntegrityWrapper?.deviceIntegrityToken?.utf8())

        // Once a user Google account is added, it ranks ahead of anonymous and RESULT_UN_AUTH.
        val am = AccountManager.get(context)
        shadowOf(am).addAccount(Account("personal@gmail.com", DEFAULT_ACCOUNT_TYPE))
        assertEquals(
            listOf("personal@gmail.com", anonB, RESULT_AURORA_ANON, RESULT_UN_AUTH),
            preferredIntegrityAccountNamesForRequest(context, zeroAccountReq, activeAnonymousAccountName = anonB),
        )
    }
}
