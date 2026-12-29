/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.auth.credentials.provider

import android.Manifest
import android.accounts.Account
import android.app.Application
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.content.res.Resources
import android.os.Binder
import android.os.Bundle
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.android.gms.auth.api.credentials.credman.service.GcpmCredentialProviderEventsService
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.fido.fido2.api.common.PublicKeyCredentialCreationOptions
import com.google.android.gms.fido.fido2.api.common.RequestOptions
import com.google.android.gms.identitycredentials.CallingAppInfoParcelable
import com.google.android.gms.identitycredentials.CreateCredentialHandle
import com.google.android.gms.identitycredentials.CreateCredentialRequest
import com.google.android.gms.identitycredentials.CreateCredentialResponse
import com.google.android.gms.identitycredentials.internal.IIdentityCredentialCallbacks
import com.google.android.gms.identitycredentials.provider.ICreateCredentialCallbacks
import com.google.android.gms.identitycredentials.provider.ICredentialProviderService
import com.upokecenter.cbor.CBORObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.identitycredentials.ConditionalCreateClient
import org.microg.gms.identitycredentials.CredentialProviderDiscovery
import org.microg.gms.identitycredentials.CredentialProviderInfo
import org.microg.gms.identitycredentials.IdentityCredentialApiServiceImpl
import org.microg.gms.passwords.AccountCreationHistory
import org.microg.gms.passwords.ExcludedCredentialExistsException
import org.microg.gms.passwords.PasskeySecret
import org.microg.gms.passwords.PasswordData
import org.microg.gms.passwords.Proto
import org.microg.gms.passwords.SyncedPasskeyManagerActivity
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class GcpmConditionalCreateTest {
    private lateinit var app: Application

    private val account = Account("user@example.com", "com.google")
    private val defaultCaller = ConditionalCallerContext(
        packageName = "com.android.chrome",
        origin = "https://signin.ebay.com",
        realms = setOf("https://signin.ebay.com/"),
        isBrowser = true,
    )

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        installSignedPackage("com.android.chrome")
        AccountCreationHistory.clearAllForTest(app)
        AccountCreationHistory.clearCacheForTest()
    }

    @Test
    fun operationSucceedsAndDefersNotificationUntilDeliveryCallback() = runBlocking {
        val backend = FakeConditionalCreateBackend(
            caller = defaultCaller,
            lookupResult = ConditionalAccountLookup.Found(
                ConditionalPasswordCandidate(account, "gaia-1", automaticPasskeyUpgradesEnabled = true, recentPasswordTimestampMillis = 999_000L),
            ),
            createdJson = """{"id":"pk-123","type":"public-key","authenticatorAttachment":"platform"}""",
        )
        val outcome = ConditionalCreateOperation(backend, clockMillis = { 1_000_000L })
            .execute(buildRequest(validConditionalJson()))

        assertTrue(outcome is ConditionalCreateOutcome.Success)
        val success = outcome as ConditionalCreateOutcome.Success
        assertEquals(ConditionalCreateOperation.TYPE_PUBLIC_KEY_CREDENTIAL, success.response.type)
        assertEquals(
            """{"id":"pk-123","type":"public-key","authenticatorAttachment":"platform"}""",
            success.response.data.getString(ConditionalCreateOperation.BUNDLE_KEY_REGISTRATION_RESPONSE_JSON),
        )
        assertEquals("Notification must not fire before delivery callback", 0, backend.notifyCount)
        assertEquals(0, backend.recordHistoryCount)
        assertEquals(1_000_000L - TimeUnit.MINUTES.toMillis(5), backend.lastCutoffMillis)

        success.onDelivered()
        assertEquals(1, backend.notifyCount)
        assertEquals(1, backend.recordHistoryCount)
    }

    @Test
    fun operationRejectsMissingOrDiscouragedResidentKeyAndAcceptsPreferredOrRequired() = runBlocking {
        val backend = FakeConditionalCreateBackend(
            caller = defaultCaller,
            lookupResult = ConditionalAccountLookup.Found(
                ConditionalPasswordCandidate(account, "gaia-1", true, 999_000L),
            ),
        )
        val op = ConditionalCreateOperation(backend, clockMillis = { 1_000_000L })

        val noSelection = op.execute(buildRequest(validConditionalJson(authSelectionJson = null)))
        assertFailure(noSelection, ConditionalCreateOperation.TYPE_CREATE_DOM_NOT_ALLOWED, "[50180] The request is not valid for creating passkey.")

        val discouraged = op.execute(buildRequest(validConditionalJson(authSelectionJson = """{"residentKey":"discouraged"}""")))
        assertFailure(discouraged, ConditionalCreateOperation.TYPE_CREATE_DOM_NOT_ALLOWED, "[50180] The request is not valid for creating passkey.")

        val requireFalse = op.execute(buildRequest(validConditionalJson(authSelectionJson = """{"requireResidentKey":false}""")))
        assertFailure(requireFalse, ConditionalCreateOperation.TYPE_CREATE_DOM_NOT_ALLOWED, "[50180] The request is not valid for creating passkey.")

        assertTrue(op.execute(buildRequest(validConditionalJson(authSelectionJson = """{"residentKey":"preferred"}"""))) is ConditionalCreateOutcome.Success)
        assertTrue(op.execute(buildRequest(validConditionalJson(authSelectionJson = """{"residentKey":"required"}"""))) is ConditionalCreateOutcome.Success)
        assertTrue(op.execute(buildRequest(validConditionalJson(authSelectionJson = """{"requireResidentKey":true}"""))) is ConditionalCreateOutcome.Success)
    }

    @Test
    fun tableDrivenGms264531ProviderExceptionTypesAndPrefixedMessages() = runBlocking {
        data class Case(
            val label: String,
            val request: CreateCredentialRequest,
            val backend: FakeConditionalCreateBackend,
            val expectedType: String,
            val expectedMessage: String,
        )

        val validCand = ConditionalPasswordCandidate(account, "gaia-1", true, 999_000L)
        val cases = listOf(
            Case(
                label = "missing subtype",
                request = CreateCredentialRequest(ConditionalCreateOperation.TYPE_PUBLIC_KEY_CREDENTIAL, Bundle(), Bundle(), null, null, null),
                backend = FakeConditionalCreateBackend(caller = defaultCaller, lookupResult = ConditionalAccountLookup.Found(validCand)),
                expectedType = ConditionalCreateOperation.TYPE_CREATE_UNKNOWN,
                expectedMessage = "Request could not be constructed",
            ),
            Case(
                label = "invalid conditional request (50180)",
                request = buildRequest(validConditionalJson(authSelectionJson = """{"residentKey":"discouraged"}""")),
                backend = FakeConditionalCreateBackend(caller = defaultCaller, lookupResult = ConditionalAccountLookup.Found(validCand)),
                expectedType = ConditionalCreateOperation.TYPE_CREATE_DOM_NOT_ALLOWED,
                expectedMessage = "[50180] The request is not valid for creating passkey.",
            ),
            Case(
                label = "invalid calling package (28442)",
                request = buildRequest(validConditionalJson()),
                backend = FakeConditionalCreateBackend(
                    caller = defaultCaller,
                    lookupResult = ConditionalAccountLookup.Found(validCand),
                    resolveCallerError = SecurityException("untrusted"),
                ),
                expectedType = ConditionalCreateOperation.TYPE_CREATE_GPM_CUSTOM,
                expectedMessage = "[28442] Invalid calling package.",
            ),
            Case(
                label = "no accounts (50184)",
                request = buildRequest(validConditionalJson()),
                backend = FakeConditionalCreateBackend(
                    caller = defaultCaller,
                    lookupResult = ConditionalAccountLookup.NotEligible(ConditionalCreateErrors.CODE_NO_ACCOUNT),
                ),
                expectedType = ConditionalCreateOperation.TYPE_CREATE_DOM_NOT_ALLOWED,
                expectedMessage = "[50184] Conditions are not met to create a passkey.",
            ),
            Case(
                label = "no passwords (50185)",
                request = buildRequest(validConditionalJson()),
                backend = FakeConditionalCreateBackend(
                    caller = defaultCaller,
                    lookupResult = ConditionalAccountLookup.NotEligible(ConditionalCreateErrors.CODE_NO_PASSWORDS),
                ),
                expectedType = ConditionalCreateOperation.TYPE_CREATE_DOM_NOT_ALLOWED,
                expectedMessage = "[50185] Conditions are not met to create a passkey.",
            ),
            Case(
                label = "no matching username (50186)",
                request = buildRequest(validConditionalJson()),
                backend = FakeConditionalCreateBackend(
                    caller = defaultCaller,
                    lookupResult = ConditionalAccountLookup.NotEligible(ConditionalCreateErrors.CODE_NO_MATCHING_USERNAME),
                ),
                expectedType = ConditionalCreateOperation.TYPE_CREATE_DOM_NOT_ALLOWED,
                expectedMessage = "[50186] Conditions are not met to create a passkey.",
            ),
            Case(
                label = "no recent password (50187)",
                request = buildRequest(validConditionalJson()),
                backend = FakeConditionalCreateBackend(
                    caller = defaultCaller,
                    lookupResult = ConditionalAccountLookup.NotEligible(ConditionalCreateErrors.CODE_NO_RECENT_PASSWORD),
                ),
                expectedType = ConditionalCreateOperation.TYPE_CREATE_DOM_NOT_ALLOWED,
                expectedMessage = "[50187] Conditions are not met to create a passkey.",
            ),
            Case(
                label = "automatic upgrades disabled (50181)",
                request = buildRequest(validConditionalJson()),
                backend = FakeConditionalCreateBackend(
                    caller = defaultCaller,
                    lookupResult = ConditionalAccountLookup.Found(
                        ConditionalPasswordCandidate(account, "gaia-1", automaticPasskeyUpgradesEnabled = false, recentPasswordTimestampMillis = 999_000L),
                    ),
                ),
                expectedType = ConditionalCreateOperation.TYPE_CREATE_DOM_NOT_ALLOWED,
                expectedMessage = "[50181] Conditions are not met to create a passkey.",
            ),
            Case(
                label = "RP ID validation failed (50152)",
                request = buildRequest(validConditionalJson()),
                backend = FakeConditionalCreateBackend(
                    caller = defaultCaller,
                    lookupResult = ConditionalAccountLookup.Found(validCand),
                    rpValidationError = SecurityException("rp mismatch"),
                ),
                expectedType = ConditionalCreateOperation.TYPE_CREATE_DOM_DATA,
                expectedMessage = "[50152] RP ID cannot be validated.",
            ),
            Case(
                label = "screen lock missing (50166)",
                request = buildRequest(validConditionalJson()),
                backend = FakeConditionalCreateBackend(
                    caller = defaultCaller,
                    lookupResult = ConditionalAccountLookup.Found(validCand),
                    deviceSecure = false,
                ),
                expectedType = ConditionalCreateOperation.TYPE_CREATE_DOM_CONSTRAINT,
                expectedMessage = "[50166] Screen lock is missing.",
            ),
            Case(
                label = "vault not ready (50188)",
                request = buildRequest(validConditionalJson()),
                backend = FakeConditionalCreateBackend(
                    caller = defaultCaller,
                    lookupResult = ConditionalAccountLookup.Found(validCand),
                    vaultReady = false,
                ),
                expectedType = ConditionalCreateOperation.TYPE_CREATE_DOM_INVALID_STATE,
                expectedMessage = "[50188] Conditions are not met to create a passkey.",
            ),
            Case(
                label = "excluded credential exists (50157)",
                request = buildRequest(validConditionalJson()),
                backend = FakeConditionalCreateBackend(
                    caller = defaultCaller,
                    lookupResult = ConditionalAccountLookup.Found(validCand),
                    excludedExists = true,
                ),
                expectedType = ConditionalCreateOperation.TYPE_CREATE_DOM_INVALID_STATE,
                expectedMessage = "[50157] One of the excluded credentials exists on the local device.",
            ),
            Case(
                label = "excluded credential race during authoritative create check (50157)",
                request = buildRequest(validConditionalJson()),
                backend = FakeConditionalCreateBackend(
                    caller = defaultCaller,
                    lookupResult = ConditionalAccountLookup.Found(validCand),
                    excludedExists = false,
                    onCreateSyncedPasskey = { _, _, _, _, _, _, _ -> throw ExcludedCredentialExistsException() },
                ),
                expectedType = ConditionalCreateOperation.TYPE_CREATE_DOM_INVALID_STATE,
                expectedMessage = "[50157] One of the excluded credentials exists on the local device.",
            ),
        )

        for (case in cases) {
            val outcome = ConditionalCreateOperation(case.backend, clockMillis = { 1_000_000L }).execute(case.request)
            assertTrue("${case.label}: expected failure, got $outcome", outcome is ConditionalCreateOutcome.Failure)
            val failure = outcome as ConditionalCreateOutcome.Failure
            assertEquals("${case.label}: errorType", case.expectedType, failure.errorType)
            assertEquals("${case.label}: errorMessage", case.expectedMessage, failure.errorMessage)
        }
    }

    @Test
    fun multiAccountRankingPrefersCreationHistoryPreservesInputOrderOnTiesAndSurvivesCrossProcessReopen() {
        val accountZ = Account("z-first-input@example.com", "com.google")
        val accountA = Account("a-newer-fill@example.com", "com.google")
        val accountB = Account("b-preferred-creation@example.com", "com.google")

        val candZ = ConditionalPasswordCandidate(accountZ, "gaia-z", true, recentPasswordTimestampMillis = 800_000L)
        val candA = ConditionalPasswordCandidate(accountA, "gaia-a", true, recentPasswordTimestampMillis = 999_000L)
        val candB = ConditionalPasswordCandidate(accountB, "gaia-b", true, recentPasswordTimestampMillis = 900_000L)

        // 1. Equal creation timestamps (all 0L): preserves input order matching GMS apzv.java:110-123
        // (neither newer password fill nor alphabetical order overrides input order).
        val tied = ConditionalCreateOperation.selectPreferredCandidate(listOf(candZ, candA, candB)) { acc ->
            AccountCreationHistory.getTimestamp(app, acc.name)
        }
        assertEquals(accountZ, tied?.account)

        // 2. Account B has older fill (still within 5-minute cutoff) but newer creation history -> B wins!
        AccountCreationHistory.recordCreation(app, accountA.name, 100_000L)
        AccountCreationHistory.recordCreation(app, accountB.name, 500_000L)
        // Reopen DB from scratch (simulating default process reading write committed by :ui process).
        AccountCreationHistory.clearCacheForTest()
        val selected = ConditionalCreateOperation.selectPreferredCandidate(listOf(candZ, candA, candB)) { acc ->
            AccountCreationHistory.getTimestamp(app, acc.name)
        }
        assertEquals(accountB, selected?.account)

        // 3. After Account A records a newer passkey creation, reopened DB ranks Account A first.
        AccountCreationHistory.recordCreation(app, accountA.name, 600_000L)
        AccountCreationHistory.clearCacheForTest()
        val afterUpdate = ConditionalCreateOperation.selectPreferredCandidate(listOf(candZ, candA, candB)) { acc ->
            AccountCreationHistory.getTimestamp(app, acc.name)
        }
        assertEquals(accountA, afterUpdate?.account)
    }

    @Test
    fun strictFiveMinuteBoundaryExercisesProductionPredicate() {
        val nowMillis = 1_700_000_300_000L
        val cutoffMillis = nowMillis - TimeUnit.MINUTES.toMillis(5)

        val atCutoffFill = PasswordData.create("https://signin.ebay.com/", "https://signin.ebay.com/", "user@example.com", "pw", 1L)
            .withLastFilled(cutoffMillis)
        assertNull(
            "exact cutoff must not satisfy strict > cutoff",
            ConditionalCreateOperation.recentEligibleTimestampMillis(atCutoffFill, cutoffMillis),
        )

        val justInsideFill = atCutoffFill.withLastFilled(cutoffMillis + 1L)
        assertEquals(
            cutoffMillis + 1L,
            ConditionalCreateOperation.recentEligibleTimestampMillis(justInsideFill, cutoffMillis),
        )

        val atCutoffUsed = PasswordData.create("https://signin.ebay.com/", "https://signin.ebay.com/", "user@example.com", "pw", 1L)
            .withLastUsed(cutoffMillis)
        assertNull(ConditionalCreateOperation.recentEligibleTimestampMillis(atCutoffUsed, cutoffMillis))

        val justInsideUsed = atCutoffUsed.withLastUsed(cutoffMillis + 1L)
        assertEquals(
            cutoffMillis + 1L,
            ConditionalCreateOperation.recentEligibleTimestampMillis(justInsideUsed, cutoffMillis),
        )
    }

    @Test
    fun delayedAuthorizationPastDeadlineAbortsBeforeCreateAndNeverNotifies() {
        val elapsedMs = AtomicLong(10_000L)
        val createPersisted = AtomicBoolean(false)
        val callbackInvoked = AtomicBoolean(false)
        val backend = FakeConditionalCreateBackend(
            caller = defaultCaller,
            lookupResult = ConditionalAccountLookup.Found(
                ConditionalPasswordCandidate(account, "gaia-1", true, 999_000L),
            ),
            onCreateSyncedPasskey = { _, _, _, _, _, checkActive, _ ->
                // Simulate 6-second DroidGuard / device-key delay exceeding 5s monotonic deadline.
                elapsedMs.addAndGet(6_000L)
                checkActive()
                createPersisted.set(true)
                """{"id":"should-not-persist"}"""
            },
        )
        val eventsService = Robolectric.buildService(TestGcpmEventsService::class.java).create().get()
        eventsService.injectedBackend = backend
        eventsService.elapsedClock = elapsedMs::get
        val binder = ICredentialProviderService.Stub.asInterface(
            eventsService.onBind(
                Intent(CredentialProviderDiscovery.EVENTS_SERVICE_ACTION)
                    .putExtra(
                        CredentialProviderDiscovery.EVENTS_SERVICE_PROVIDER_KEY,
                        CredentialProviderDiscovery.EVENTS_SERVICE_PROVIDER_VALUE,
                    ),
            ),
        )

        val req = buildRequest(validConditionalJson(), deadlineElapsedMs = 15_000L)
        binder.onCreateCredentialRequest(
            req,
            CallingAppInfoParcelable("com.android.chrome", listOf(ByteArray(32) { 1 }), "https://signin.ebay.com"),
            object : ICreateCredentialCallbacks.Stub() {
                override fun onSuccess() { callbackInvoked.set(true) }
                override fun onFailure(errorType: String?, errorMessage: String?) { callbackInvoked.set(true) }
                override fun onSuccessV2(response: CreateCredentialResponse?, pendingIntent: android.app.PendingIntent?) {
                    callbackInvoked.set(true)
                }
            },
        )

        assertFalse("Delayed auth past deadline must abort before persisting passkey", createPersisted.get())
        assertFalse("Timed-out request must not invoke late callback", callbackInvoked.get())
        assertEquals("Timed-out request must never post notification", 0, backend.notifyCount)
        assertEquals("Timed-out request must not update creation history", 0, backend.recordHistoryCount)
    }

    @Test
    fun delayedPersistencePastDeadlineSuppressesCallbackAndNotification() {
        val elapsedMs = AtomicLong(10_000L)
        val callbackInvoked = AtomicBoolean(false)
        val backend = FakeConditionalCreateBackend(
            caller = defaultCaller,
            lookupResult = ConditionalAccountLookup.Found(
                ConditionalPasswordCandidate(account, "gaia-1", true, 999_000L),
            ),
            onCreateSyncedPasskey = { _, _, _, _, _, checkActive, _ ->
                checkActive() // still within deadline right before launch
                // Simulate remote create RPC taking 6s and returning after deadline.
                elapsedMs.addAndGet(6_000L)
                """{"id":"late-commit"}"""
            },
        )
        val eventsService = Robolectric.buildService(TestGcpmEventsService::class.java).create().get()
        eventsService.injectedBackend = backend
        eventsService.elapsedClock = elapsedMs::get
        val binder = ICredentialProviderService.Stub.asInterface(
            eventsService.onBind(
                Intent(CredentialProviderDiscovery.EVENTS_SERVICE_ACTION)
                    .putExtra(
                        CredentialProviderDiscovery.EVENTS_SERVICE_PROVIDER_KEY,
                        CredentialProviderDiscovery.EVENTS_SERVICE_PROVIDER_VALUE,
                    ),
            ),
        )

        binder.onCreateCredentialRequest(
            buildRequest(validConditionalJson(), deadlineElapsedMs = 15_000L),
            CallingAppInfoParcelable("com.android.chrome", listOf(ByteArray(32) { 1 }), "https://signin.ebay.com"),
            object : ICreateCredentialCallbacks.Stub() {
                override fun onSuccess() { callbackInvoked.set(true) }
                override fun onFailure(errorType: String?, errorMessage: String?) { callbackInvoked.set(true) }
                override fun onSuccessV2(response: CreateCredentialResponse?, pendingIntent: android.app.PendingIntent?) {
                    callbackInvoked.set(true)
                }
            },
        )

        assertFalse("Late commit past deadline must not deliver onSuccessV2", callbackInvoked.get())
        assertEquals("Late commit past deadline must not post notification", 0, backend.notifyCount)
        assertEquals("Late commit past deadline must not record creation history", 0, backend.recordHistoryCount)
    }

    @Test
    fun onUnbindCancelsInFlightRequestBeforePersistenceAndSuppressesNotification() {
        val enteredCreate = CountDownLatch(1)
        val allowResume = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val persisted = AtomicBoolean(false)
        val callbackInvoked = AtomicBoolean(false)
        val backend = FakeConditionalCreateBackend(
            caller = defaultCaller,
            lookupResult = ConditionalAccountLookup.Found(
                ConditionalPasswordCandidate(account, "gaia-1", true, 999_000L),
            ),
            onCreateSyncedPasskey = { _, _, _, _, _, checkActive, _ ->
                enteredCreate.countDown()
                assertTrue("test unbind latch timed out", allowResume.await(5, TimeUnit.SECONDS))
                try {
                    checkActive()
                    persisted.set(true)
                    """{"id":"should-not-persist"}"""
                } finally {
                    finished.countDown()
                }
            },
        )
        val eventsService = Robolectric.buildService(TestGcpmEventsService::class.java).create().get()
        eventsService.injectedBackend = backend
        eventsService.dispatcherOverride = Dispatchers.IO
        val bindIntent = Intent(CredentialProviderDiscovery.EVENTS_SERVICE_ACTION)
            .putExtra(
                CredentialProviderDiscovery.EVENTS_SERVICE_PROVIDER_KEY,
                CredentialProviderDiscovery.EVENTS_SERVICE_PROVIDER_VALUE,
            )
        val binder = ICredentialProviderService.Stub.asInterface(eventsService.onBind(bindIntent))

        binder.onCreateCredentialRequest(
            buildRequest(validConditionalJson(), deadlineElapsedMs = 60_000L),
            CallingAppInfoParcelable("com.android.chrome", listOf(ByteArray(32) { 1 }), "https://signin.ebay.com"),
            object : ICreateCredentialCallbacks.Stub() {
                override fun onSuccess() { callbackInvoked.set(true) }
                override fun onFailure(errorType: String?, errorMessage: String?) { callbackInvoked.set(true) }
                override fun onSuccessV2(response: CreateCredentialResponse?, pendingIntent: android.app.PendingIntent?) {
                    callbackInvoked.set(true)
                }
            },
        )

        assertTrue("worker never entered createSyncedPasskey", enteredCreate.await(5, TimeUnit.SECONDS))
        eventsService.onUnbind(bindIntent)
        allowResume.countDown()
        assertTrue("worker did not exit after unbind", finished.await(5, TimeUnit.SECONDS))

        assertFalse("onUnbind must cancel before persisting passkey", persisted.get())
        assertFalse("Cancelled request must not invoke callback", callbackInvoked.get())
        assertEquals("Cancelled request must not post notification", 0, backend.notifyCount)
    }

    @Test
    fun notificationFiresOnlyAfterSuccessfulCallbackDeliveryAndIsSkippedOnDeliveryError() {
        val events = mutableListOf<String>()
        val backend = FakeConditionalCreateBackend(
            caller = defaultCaller,
            lookupResult = ConditionalAccountLookup.Found(
                ConditionalPasswordCandidate(account, "gaia-1", true, 999_000L),
            ),
            onNotify = { events.add("notify") },
        )
        val eventsService = Robolectric.buildService(TestGcpmEventsService::class.java).create().get()
        eventsService.injectedBackend = backend
        val binder = ICredentialProviderService.Stub.asInterface(
            eventsService.onBind(
                Intent(CredentialProviderDiscovery.EVENTS_SERVICE_ACTION)
                    .putExtra(
                        CredentialProviderDiscovery.EVENTS_SERVICE_PROVIDER_KEY,
                        CredentialProviderDiscovery.EVENTS_SERVICE_PROVIDER_VALUE,
                    ),
            ),
        )

        // 1. Successful delivery: onSuccessV2 happens strictly BEFORE notify.
        binder.onCreateCredentialRequest(
            buildRequest(validConditionalJson()),
            CallingAppInfoParcelable("com.android.chrome", listOf(ByteArray(32) { 1 }), "https://signin.ebay.com"),
            object : ICreateCredentialCallbacks.Stub() {
                override fun onSuccess() = Unit
                override fun onFailure(errorType: String?, errorMessage: String?) = Unit
                override fun onSuccessV2(response: CreateCredentialResponse?, pendingIntent: android.app.PendingIntent?) {
                    events.add("callback")
                }
            },
        )
        assertEquals(listOf("callback", "notify"), events)

        // 2. Callback delivery throws RemoteException -> notification is NOT posted.
        events.clear()
        binder.onCreateCredentialRequest(
            buildRequest(validConditionalJson()),
            CallingAppInfoParcelable("com.android.chrome", listOf(ByteArray(32) { 1 }), "https://signin.ebay.com"),
            object : ICreateCredentialCallbacks.Stub() {
                override fun onSuccess() = Unit
                override fun onFailure(errorType: String?, errorMessage: String?) = Unit
                override fun onSuccessV2(response: CreateCredentialResponse?, pendingIntent: android.app.PendingIntent?) {
                    throw RemoteException("client died")
                }
            },
        )
        assertTrue("Notification must not be posted when onSuccessV2 fails", events.isEmpty())
    }

    @Test
    fun prfFailureBeforePersistencePreventsVaultCreate() {
        val prfRequestJson = validConditionalJson(
            extensionsJson = """{"prf":{"eval":{"first":"AQIDBAUGBwgJCgsMDQ4PEA"}},"credProps":true}""",
        )
        val prfReq = SyncedPasskeyRequestSupport.prf(prfRequestJson, true)!!
        val keyPair = KeyPairGenerator.getInstance("EC").run {
            initialize(ECGenParameterSpec("secp256r1"))
            generateKeyPair()
        }
        val credentialId = ByteArray(16) { (it + 10).toByte() }
        val clientData = """{"type":"webauthn.create","challenge":"Y2hhbGxlbmdlLTEyMzQ","origin":"https://signin.ebay.com"}""".toByteArray()
        // Secret missing field 2 (hmacSecret) causes PRF evaluation to fail BEFORE vault persistence.
        val secretWithoutHmac = PasskeySecret(keyPair.private.encoded, Proto.field(1, keyPair.private.encoded))
        val persistCalled = AtomicBoolean(false)
        secretWithoutHmac.use { secret ->
            assertThrows(Exception::class.java) {
                ConditionalCreateOperation.buildConditionalRegistrationResponseJson(
                    rpId = "ebay.com",
                    credentialId = credentialId,
                    publicKey = keyPair.public as ECPublicKey,
                    clientDataJson = clientData,
                    requestJson = prfRequestJson,
                    prfRequest = prfReq,
                    passkeySecret = secret,
                    blobCreate = null,
                )
                persistCalled.set(true)
            }
        }
        assertFalse("Persistence must never run when PRF evaluation fails", persistCalled.get())
    }

    @Test
    fun notificationFailureNeverBreaksSuccessfulPasskeyReturn() = runBlocking {
        val backend = FakeConditionalCreateBackend(
            caller = defaultCaller,
            lookupResult = ConditionalAccountLookup.Found(
                ConditionalPasswordCandidate(account, "gaia-1", true, 999_000L),
            ),
            notifyError = SecurityException("notifications blocked"),
        )
        val outcome = ConditionalCreateOperation(backend, clockMillis = { 1_000_000L })
            .execute(buildRequest(validConditionalJson()))
        assertTrue(outcome is ConditionalCreateOutcome.Success)
        // onDelivered must also swallow notification exceptions cleanly.
        (outcome as ConditionalCreateOutcome.Success).onDelivered()
    }

    @Test
    fun successNotificationDeepLinksToSyncedPasskeyManagerActivity() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val baseResources = app.resources
        @Suppress("DEPRECATION")
        val stubResources = object : Resources(baseResources.assets, baseResources.displayMetrics, baseResources.configuration) {
            override fun getText(id: Int): CharSequence = "str-$id"
            override fun getString(id: Int): String = "str-$id"
            override fun getString(id: Int, vararg formatArgs: Any?): String =
                "str-$id:${formatArgs.joinToString(",")}"
        }
        val resourceContext = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getResources(): Resources = stubResources
        }
        val backend = AndroidConditionalCreateBackend(resourceContext)
        val candidate = ConditionalPasswordCandidate(account, "gaia-notify-1", true, 999_000L)

        backend.notifyPasskeyCreated(candidate, "ebay.com", defaultCaller)

        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val posted = shadowOf(nm).allNotifications
        assertEquals(1, posted.size)
        val notification = posted.single()
        val contentPending = requireNotNull(notification.contentIntent)
        val savedIntent = shadowOf(contentPending).savedIntent
        assertEquals(SyncedPasskeyManagerActivity::class.java.name, savedIntent.component?.className)
        assertEquals(account.name, savedIntent.getStringExtra("account"))
        assertEquals("gaia-notify-1", savedIntent.getStringExtra("google_user_id"))
        assertEquals(1, notification.actions?.size ?: 0)
        val actionIntent = shadowOf(notification.actions[0].actionIntent).savedIntent
        assertEquals(SyncedPasskeyManagerActivity::class.java.name, actionIntent.component?.className)
        assertEquals(account.name, actionIntent.getStringExtra("account"))
        assertEquals("gaia-notify-1", actionIntent.getStringExtra("google_user_id"))
    }

    @Test
    fun eventsServiceOnBindValidatesProviderKey() {
        val service = Robolectric.buildService(GcpmCredentialProviderEventsService::class.java).create().get()
        assertNull(service.onBind(Intent(CredentialProviderDiscovery.EVENTS_SERVICE_ACTION)))
        assertNull(
            service.onBind(
                Intent(CredentialProviderDiscovery.EVENTS_SERVICE_ACTION)
                    .putExtra(CredentialProviderDiscovery.EVENTS_SERVICE_PROVIDER_KEY, "wrong.provider"),
            ),
        )
        assertNotNull(
            service.onBind(
                Intent(CredentialProviderDiscovery.EVENTS_SERVICE_ACTION)
                    .putExtra(
                        CredentialProviderDiscovery.EVENTS_SERVICE_PROVIDER_KEY,
                        CredentialProviderDiscovery.EVENTS_SERVICE_PROVIDER_VALUE,
                    ),
            ),
        )
    }

    @Test
    fun endToEndIdentityCredentialApiServiceToGcpmEventsServiceBuildsChromiumValidResponseAndParcelRoundTrips() {
        val requestJson = validConditionalJson(
            extensionsJson = """{"prf":{"eval":{"first":"AQIDBAUGBwgJCgsMDQ4PEA"}},"credProps":true}""",
        )
        val keyPair = KeyPairGenerator.getInstance("EC").run {
            initialize(ECGenParameterSpec("secp256r1"))
            generateKeyPair()
        }
        val expectedCredentialId = ByteArray(16) { (it + 31).toByte() }
        val expectedClientData = """{"type":"webauthn.create","challenge":"Y2hhbGxlbmdlLTEyMzQ","origin":"https://signin.ebay.com"}""".toByteArray(Charsets.UTF_8)
        val hmacSecret = ByteArray(32) { (it + 7).toByte() }
        val persistedCount = AtomicInteger(0)

        val fakeBackend = FakeConditionalCreateBackend(
            caller = defaultCaller,
            lookupResult = ConditionalAccountLookup.Found(
                ConditionalPasswordCandidate(account, "gaia-1", true, System.currentTimeMillis()),
            ),
            onCreateSyncedPasskey = { _, base, _, reqJson, _, checkActive, _ ->
                val prfReq = SyncedPasskeyRequestSupport.prf(reqJson, true)
                val blobCreate = SyncedPasskeyBlobReads.create(reqJson)
                try {
                    val pkcs8 = keyPair.private.encoded
                    val encryptedSecret = Proto.field(1, pkcs8) + Proto.field(2, hmacSecret)
                    val builtJson = PasskeySecret(pkcs8.copyOf(), encryptedSecret).use { secret ->
                        checkActive()
                        ConditionalCreateOperation.buildConditionalRegistrationResponseJson(
                            rpId = base.rp.id,
                            credentialId = expectedCredentialId,
                            publicKey = keyPair.public as ECPublicKey,
                            clientDataJson = expectedClientData,
                            requestJson = reqJson,
                            prfRequest = prfReq,
                            passkeySecret = secret,
                            blobCreate = blobCreate,
                        )
                    }
                    checkActive()
                    persistedCount.incrementAndGet()
                    builtJson
                } finally {
                    blobCreate?.close()
                }
            },
        )
        val eventsService = Robolectric.buildService(TestGcpmEventsService::class.java).create().get()
        eventsService.injectedBackend = fakeBackend

        val gcpmEventsComponent = ComponentName(
            app.packageName,
            "com.google.android.gms.auth.api.credentials.credman.service.GcpmCredentialProviderEventsService",
        )
        val gcpmProvider = CredentialProviderInfo(
            serviceComponent = ComponentName(
                app.packageName,
                "com.google.android.gms.auth.api.credentials.credman.service.PasswordAndPasskeyService",
            ),
            capabilities = listOf(
                CredentialProviderDiscovery.TYPE_PASSWORD_CREDENTIAL,
                CredentialProviderDiscovery.TYPE_PUBLIC_KEY_CREDENTIAL,
            ),
            eventsServiceComponent = gcpmEventsComponent,
            deviceSetupServiceComponent = null,
            isPrimary = true,
        )

        val owner = object : LifecycleOwner {
            private val reg = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            override val lifecycle: Lifecycle get() = reg
        }
        var boundIntent: Intent? = null
        val unbindCount = AtomicInteger(0)
        val apiService = IdentityCredentialApiServiceImpl(
            context = app,
            clientPackageName = "com.android.chrome",
            lifecycle = owner.lifecycle,
            conditionalCreateClient = ConditionalCreateClient(
                context = app,
                providerLookup = { gcpmProvider },
                bindServiceFn = { _, intent, conn, _ ->
                    boundIntent = intent
                    val binder = eventsService.onBind(intent) ?: return@ConditionalCreateClient false
                    conn.onServiceConnected(gcpmEventsComponent, binder)
                    true
                },
                unbindServiceFn = { _, _ ->
                    unbindCount.incrementAndGet()
                    eventsService.onUnbind(boundIntent)
                },
            ),
        )

        val latch = CountDownLatch(1)
        var resultStatus: Status? = null
        var resultHandle: CreateCredentialHandle? = null
        apiService.createCredential(
            object : IIdentityCredentialCallbacks.Stub() {
                override fun onCreateCredential(status: Status, handle: CreateCredentialHandle?, apiMetadata: ApiMetadata?) {
                    resultStatus = status
                    resultHandle = handle
                    latch.countDown()
                }
                override fun onGetCredential(status: Status?, handle: com.google.android.gms.identitycredentials.PendingGetCredentialHandle?, apiMetadata: ApiMetadata?) = Unit
                override fun onRegister(status: Status?, response: com.google.android.gms.identitycredentials.RegistrationResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onClearRegistry(status: Status?, response: com.google.android.gms.identitycredentials.ClearRegistryResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onImportCredentials(status: Status?, handle: com.google.android.gms.identitycredentials.PendingImportCredentialsHandle?, apiMetadata: ApiMetadata?) = Unit
                override fun onRegisterExport(status: Status?, response: com.google.android.gms.identitycredentials.RegisterExportResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onCreateCredentialLegacy(status: Status?, response: CreateCredentialResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onRegisterCreationOptions(status: Status?, response: com.google.android.gms.identitycredentials.RegisterCreationOptionsResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onClearCredentialState(status: Status?, response: com.google.android.gms.identitycredentials.ClearCredentialStateResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onSignalCredentialState(status: Status?, response: com.google.android.gms.identitycredentials.SignalCredentialStateResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onClearExport(status: Status?, response: com.google.android.gms.identitycredentials.ClearExportResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onImportCredentialsForDeviceSetup(status: Status?, response: com.google.android.gms.identitycredentials.ImportCredentialsForDeviceSetupResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onExportCredentialsToDeviceSetup(status: Status?, response: com.google.android.gms.identitycredentials.ExportCredentialsToDeviceSetupResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onGetCredentialTransferCapabilities(status: Status?, capabilities: com.google.android.gms.identitycredentials.CredentialTransferCapabilities?, apiMetadata: ApiMetadata?) = Unit
                override fun onClearCreationOptions(status: Status?, response: com.google.android.gms.identitycredentials.ClearCreationOptionsResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onGetCredentialInformation(status: Status?, response: com.google.android.gms.identitycredentials.CredentialInformationResponse?) = Unit
            },
            buildRequest(requestJson),
            ApiMetadata.SKIP,
        )

        assertTrue("Timed out waiting for end-to-end conditional create callback", latch.await(5, TimeUnit.SECONDS))
        assertEquals(CommonStatusCodes.SUCCESS, resultStatus?.statusCode)
        assertEquals(1, persistedCount.get())
        assertEquals(1, unbindCount.get())
        assertEquals(1, fakeBackend.notifyCount)
        assertEquals(1, fakeBackend.recordHistoryCount)

        // Verify Parcel round-trip of CreateCredentialHandle as Chrome receives it over Binder.
        val parcel = Parcel.obtain()
        val roundTripped = try {
            requireNotNull(resultHandle).writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            CreateCredentialHandle.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
        assertNull(roundTripped.pendingIntent)
        val response = requireNotNull(roundTripped.createCredentialResponse)
        assertEquals(ConditionalCreateOperation.TYPE_PUBLIC_KEY_CREDENTIAL, response.type)
        val json = JSONObject(requireNotNull(response.data.getString(ConditionalCreateOperation.BUNDLE_KEY_REGISTRATION_RESPONSE_JSON)))

        // Chromium components/webauthn/json/value_conversions.cc required fields & consistency:
        val expectedIdB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(expectedCredentialId)
        assertEquals(expectedIdB64, json.getString("id"))
        assertEquals(expectedIdB64, json.getString("rawId"))
        assertEquals("public-key", json.getString("type"))
        assertEquals("platform", json.getString("authenticatorAttachment"))

        val respObj = json.getJSONObject("response")
        val decodedClientData = Base64.getUrlDecoder().decode(respObj.getString("clientDataJSON"))
        assertArrayEquals(expectedClientData, decodedClientData)
        assertEquals(-7, respObj.getInt("publicKeyAlgorithm"))
        assertTrue(respObj.getString("publicKey").isNotBlank())
        val transports = respObj.getJSONArray("transports")
        val transportList = (0 until transports.length()).map { transports.getString(it) }
        assertTrue(transportList.contains("internal"))
        assertTrue(transportList.contains("hybrid"))

        // Decode CBOR attestationObject and verify fmt="none", empty attStmt, and WebAuthn authData.
        val attestationBytes = Base64.getUrlDecoder().decode(respObj.getString("attestationObject"))
        val attestationCbor = CBORObject.DecodeFromBytes(attestationBytes)
        assertEquals("none", attestationCbor["fmt"].AsString())
        assertEquals(0, attestationCbor["attStmt"].size())
        val authData = attestationCbor["authData"].GetByteString()
        assertArrayEquals(
            MessageDigest.getInstance("SHA-256").digest("ebay.com".toByteArray(Charsets.UTF_8)),
            authData.copyOfRange(0, 32),
        )
        // Flags byte: AT (0x40) | BS (0x10) | BE (0x08) = 0x58, UP=0, UV=0.
        assertEquals(0x58, authData[32].toInt() and 0xff)
        // AuthenticatorData in response.authenticatorData must match attestationObject.authData.
        assertArrayEquals(authData, Base64.getUrlDecoder().decode(respObj.getString("authenticatorData")))
        // Credential ID embedded at offset 55 (32 rpIdHash + 1 flags + 4 signCount + 16 AAGUID + 2 credIdLen).
        val credIdLen = ((authData[53].toInt() and 0xff) shl 8) or (authData[54].toInt() and 0xff)
        assertEquals(expectedCredentialId.size, credIdLen)
        assertArrayEquals(expectedCredentialId, authData.copyOfRange(55, 55 + credIdLen))

        // Verify COSE ES256 public key in authData matches generated EC public key.
        val coseKey = CBORObject.DecodeFromBytes(authData.copyOfRange(55 + credIdLen, authData.size))
        assertEquals(2, coseKey[CBORObject.FromObject(1)].AsInt32()) // kty=EC2
        assertEquals(-7, coseKey[CBORObject.FromObject(3)].AsInt32()) // alg=ES256
        assertEquals(1, coseKey[CBORObject.FromObject(-1)].AsInt32()) // crv=P-256
        assertEquals(32, coseKey[CBORObject.FromObject(-2)].GetByteString().size)
        assertEquals(32, coseKey[CBORObject.FromObject(-3)].GetByteString().size)

        // Verify clientExtensionResults (credProps + PRF output).
        val ext = json.getJSONObject("clientExtensionResults")
        assertTrue(ext.getJSONObject("credProps").getBoolean("rk"))
        val prfExt = ext.getJSONObject("prf")
        assertTrue(prfExt.getBoolean("enabled"))
        val prfFirst = Base64.getUrlDecoder().decode(prfExt.getJSONObject("results").getString("first"))
        assertEquals(32, prfFirst.size)
    }

    @Test
    fun downstreamChromeCallbackFailureOrPriorTimeoutSuppressesNotificationThroughRealClient() {
        val gcpmEventsComponent = ComponentName(
            app.packageName,
            "com.google.android.gms.auth.api.credentials.credman.service.GcpmCredentialProviderEventsService",
        )
        val gcpmProvider = CredentialProviderInfo(
            serviceComponent = ComponentName(
                app.packageName,
                "com.google.android.gms.auth.api.credentials.credman.service.PasswordAndPasskeyService",
            ),
            capabilities = listOf(CredentialProviderDiscovery.TYPE_PUBLIC_KEY_CREDENTIAL),
            eventsServiceComponent = gcpmEventsComponent,
            deviceSetupServiceComponent = null,
            isPrimary = true,
        )
        val owner = object : LifecycleOwner {
            private val reg = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            override val lifecycle: Lifecycle get() = reg
        }

        // 1. Chrome's IIdentityCredentialCallbacks.onCreateCredential throws RemoteException ->
        // ConditionalCreateClient rejects onSuccessV2 so GcpmCredentialProviderEventsService skips notify & history.
        val backend1 = FakeConditionalCreateBackend(
            caller = defaultCaller,
            lookupResult = ConditionalAccountLookup.Found(
                ConditionalPasswordCandidate(account, "gaia-1", true, System.currentTimeMillis()),
            ),
        )
        val service1 = Robolectric.buildService(TestGcpmEventsService::class.java).create().get()
        service1.injectedBackend = backend1
        var boundIntent1: Intent? = null
        val api1 = IdentityCredentialApiServiceImpl(
            context = app,
            clientPackageName = "com.android.chrome",
            lifecycle = owner.lifecycle,
            conditionalCreateClient = ConditionalCreateClient(
                context = app,
                providerLookup = { gcpmProvider },
                bindServiceFn = { _, intent, conn, _ ->
                    boundIntent1 = intent
                    val binder = service1.onBind(intent) ?: return@ConditionalCreateClient false
                    conn.onServiceConnected(gcpmEventsComponent, binder)
                    true
                },
                unbindServiceFn = { _, _ -> service1.onUnbind(boundIntent1) },
            ),
        )
        api1.createCredential(
            object : IIdentityCredentialCallbacks.Stub() {
                override fun onCreateCredential(status: Status, handle: CreateCredentialHandle?, apiMetadata: ApiMetadata?) {
                    throw RemoteException("Chrome process died before receiving passkey")
                }
                override fun onGetCredential(status: Status?, handle: com.google.android.gms.identitycredentials.PendingGetCredentialHandle?, apiMetadata: ApiMetadata?) = Unit
                override fun onRegister(status: Status?, response: com.google.android.gms.identitycredentials.RegistrationResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onClearRegistry(status: Status?, response: com.google.android.gms.identitycredentials.ClearRegistryResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onImportCredentials(status: Status?, handle: com.google.android.gms.identitycredentials.PendingImportCredentialsHandle?, apiMetadata: ApiMetadata?) = Unit
                override fun onRegisterExport(status: Status?, response: com.google.android.gms.identitycredentials.RegisterExportResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onCreateCredentialLegacy(status: Status?, response: CreateCredentialResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onRegisterCreationOptions(status: Status?, response: com.google.android.gms.identitycredentials.RegisterCreationOptionsResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onClearCredentialState(status: Status?, response: com.google.android.gms.identitycredentials.ClearCredentialStateResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onSignalCredentialState(status: Status?, response: com.google.android.gms.identitycredentials.SignalCredentialStateResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onClearExport(status: Status?, response: com.google.android.gms.identitycredentials.ClearExportResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onImportCredentialsForDeviceSetup(status: Status?, response: com.google.android.gms.identitycredentials.ImportCredentialsForDeviceSetupResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onExportCredentialsToDeviceSetup(status: Status?, response: com.google.android.gms.identitycredentials.ExportCredentialsToDeviceSetupResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onGetCredentialTransferCapabilities(status: Status?, capabilities: com.google.android.gms.identitycredentials.CredentialTransferCapabilities?, apiMetadata: ApiMetadata?) = Unit
                override fun onClearCreationOptions(status: Status?, response: com.google.android.gms.identitycredentials.ClearCreationOptionsResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onGetCredentialInformation(status: Status?, response: com.google.android.gms.identitycredentials.CredentialInformationResponse?) = Unit
            },
            buildRequest(validConditionalJson()),
            ApiMetadata.SKIP,
        )
        assertEquals("Failed downstream Chrome callback must suppress notification", 0, backend1.notifyCount)
        assertEquals("Failed downstream Chrome callback must not record creation history", 0, backend1.recordHistoryCount)

        // 2. Client already settled via timeout before provider calls onSuccessV2:
        // Strip lifecycle cancel hook so the late worker actually invokes onSuccessV2 against the
        // already-settled ConditionalCreateClient, and verify ConditionalCreateClient throws
        // IllegalStateException so GcpmCredentialProviderEventsService suppresses notification & history.
        val allowFinish = CountDownLatch(1)
        val workerDone = CountDownLatch(1)
        val lateOnSuccessV2Attempted = AtomicBoolean(false)
        val lateOnSuccessV2Rejected = AtomicBoolean(false)
        val backend2 = FakeConditionalCreateBackend(
            caller = defaultCaller,
            lookupResult = ConditionalAccountLookup.Found(
                ConditionalPasswordCandidate(account, "gaia-1", true, System.currentTimeMillis()),
            ),
            onCreateSyncedPasskey = { _, _, _, _, _, _, _ ->
                assertTrue(allowFinish.await(5, TimeUnit.SECONDS))
                """{"id":"late"}"""
            },
        )
        val service2 = Robolectric.buildService(TestGcpmEventsService::class.java).create().get()
        service2.injectedBackend = backend2
        service2.dispatcherOverride = Dispatchers.IO
        service2.onRequestFinished = { workerDone.countDown() }
        // Keep service clock behind deadline so onSuccessV2 is actually attempted against the already-settled client.
        service2.elapsedClock = { 0L }
        val timeoutDelivered = CountDownLatch(1)
        var capturedStatus: Status? = null
        val api2 = IdentityCredentialApiServiceImpl(
            context = app,
            clientPackageName = "com.android.chrome",
            lifecycle = owner.lifecycle,
            conditionalCreateClient = ConditionalCreateClient(
                context = app,
                providerLookup = { gcpmProvider },
                bindServiceFn = { _, intent, conn, _ ->
                    val realBinder = ICredentialProviderService.Stub.asInterface(
                        service2.onBind(intent) ?: return@ConditionalCreateClient false,
                    )
                    // Forward to real service without the cancel hook and wrap callback to observe late onSuccessV2.
                    val interceptingBinder = object : ICredentialProviderService.Stub() {
                        override fun onCreateCredentialRequest(
                            request: CreateCredentialRequest,
                            callingAppInfo: CallingAppInfoParcelable,
                            callback: ICreateCredentialCallbacks,
                        ) {
                            val strippedQuery = Bundle(request.candidateQueryData).apply {
                                remove(CredentialProviderDiscovery.EXTRA_CONDITIONAL_CREATE_REQUEST_LIFECYCLE)
                            }
                            val strippedRequest = CreateCredentialRequest(
                                request.type,
                                request.credentialData,
                                strippedQuery,
                                request.origin,
                                request.requestJson,
                                request.resultReceiver,
                            )
                            val observingCallback = object : ICreateCredentialCallbacks.Stub() {
                                override fun onSuccess() = callback.onSuccess()
                                override fun onFailure(errorType: String?, errorMessage: String?) =
                                    callback.onFailure(errorType, errorMessage)
                                override fun onSuccessV2(
                                    response: CreateCredentialResponse?,
                                    pendingIntent: android.app.PendingIntent?,
                                ) {
                                    lateOnSuccessV2Attempted.set(true)
                                    try {
                                        callback.onSuccessV2(response, pendingIntent)
                                    } catch (e: IllegalStateException) {
                                        lateOnSuccessV2Rejected.set(true)
                                        throw e
                                    }
                                }
                            }
                            realBinder.onCreateCredentialRequest(strippedRequest, callingAppInfo, observingCallback)
                        }
                        override fun onSignalCredentialStateRequest(
                            request: com.google.android.gms.identitycredentials.SignalCredentialStateRequest?,
                            callingAppInfo: CallingAppInfoParcelable?,
                            callback: com.google.android.gms.identitycredentials.provider.ISignalCredentialStateCallbacks?,
                        ) = realBinder.onSignalCredentialStateRequest(request, callingAppInfo, callback)
                    }
                    conn.onServiceConnected(gcpmEventsComponent, interceptingBinder)
                    true
                },
                // Deliberately skip onUnbind here so the late onSuccessV2 path runs against the settled client.
                unbindServiceFn = { _, _ -> },
                timeoutMs = 30L,
            ),
        )
        api2.createCredential(
            object : IIdentityCredentialCallbacks.Stub() {
                override fun onCreateCredential(status: Status, handle: CreateCredentialHandle?, apiMetadata: ApiMetadata?) {
                    capturedStatus = status
                    timeoutDelivered.countDown()
                }
                override fun onGetCredential(status: Status?, handle: com.google.android.gms.identitycredentials.PendingGetCredentialHandle?, apiMetadata: ApiMetadata?) = Unit
                override fun onRegister(status: Status?, response: com.google.android.gms.identitycredentials.RegistrationResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onClearRegistry(status: Status?, response: com.google.android.gms.identitycredentials.ClearRegistryResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onImportCredentials(status: Status?, handle: com.google.android.gms.identitycredentials.PendingImportCredentialsHandle?, apiMetadata: ApiMetadata?) = Unit
                override fun onRegisterExport(status: Status?, response: com.google.android.gms.identitycredentials.RegisterExportResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onCreateCredentialLegacy(status: Status?, response: CreateCredentialResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onRegisterCreationOptions(status: Status?, response: com.google.android.gms.identitycredentials.RegisterCreationOptionsResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onClearCredentialState(status: Status?, response: com.google.android.gms.identitycredentials.ClearCredentialStateResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onSignalCredentialState(status: Status?, response: com.google.android.gms.identitycredentials.SignalCredentialStateResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onClearExport(status: Status?, response: com.google.android.gms.identitycredentials.ClearExportResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onImportCredentialsForDeviceSetup(status: Status?, response: com.google.android.gms.identitycredentials.ImportCredentialsForDeviceSetupResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onExportCredentialsToDeviceSetup(status: Status?, response: com.google.android.gms.identitycredentials.ExportCredentialsToDeviceSetupResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onGetCredentialTransferCapabilities(status: Status?, capabilities: com.google.android.gms.identitycredentials.CredentialTransferCapabilities?, apiMetadata: ApiMetadata?) = Unit
                override fun onClearCreationOptions(status: Status?, response: com.google.android.gms.identitycredentials.ClearCreationOptionsResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onGetCredentialInformation(status: Status?, response: com.google.android.gms.identitycredentials.CredentialInformationResponse?) = Unit
            },
            buildRequest(validConditionalJson()),
            ApiMetadata.SKIP,
        )
        Thread.sleep(80L)
        org.robolectric.shadows.ShadowLooper.idleMainLooper(100L, TimeUnit.MILLISECONDS)
        assertTrue("Expected timeout callback", timeoutDelivered.await(5, TimeUnit.SECONDS))
        assertEquals(CommonStatusCodes.INTERNAL_ERROR, capturedStatus?.statusCode)
        allowFinish.countDown()
        assertTrue("Timed out waiting for late worker completion", workerDone.await(5, TimeUnit.SECONDS))
        assertTrue("Expected late worker to attempt onSuccessV2", lateOnSuccessV2Attempted.get())
        assertTrue("Expected already-settled client to reject late onSuccessV2", lateOnSuccessV2Rejected.get())
        assertEquals("Already-settled client must reject late onSuccessV2 and suppress notification", 0, backend2.notifyCount)
        assertEquals("Already-settled client must not record creation history", 0, backend2.recordHistoryCount)
    }

    @Test
    fun linkToDeathFailureAbortsBeforeBindingAndCallerDeathCancelsPerRequestEvenWithConcurrentBinding() {
        val gcpmEventsComponent = ComponentName(
            app.packageName,
            "com.google.android.gms.auth.api.credentials.credman.service.GcpmCredentialProviderEventsService",
        )
        val gcpmProvider = CredentialProviderInfo(
            serviceComponent = ComponentName(
                app.packageName,
                "com.google.android.gms.auth.api.credentials.credman.service.PasswordAndPasskeyService",
            ),
            capabilities = listOf(CredentialProviderDiscovery.TYPE_PUBLIC_KEY_CREDENTIAL),
            eventsServiceComponent = gcpmEventsComponent,
            deviceSetupServiceComponent = null,
            isPrimary = true,
        )
        val owner = object : LifecycleOwner {
            private val reg = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            override val lifecycle: Lifecycle get() = reg
        }

        // 1. Dead caller binder: linkToDeath throws DeadObjectException -> must NOT call bindServiceFn.
        val bindAttempts = AtomicInteger(0)
        val deadStatus = AtomicInteger(-1)
        val deadApi = IdentityCredentialApiServiceImpl(
            context = app,
            clientPackageName = "com.android.chrome",
            lifecycle = owner.lifecycle,
            conditionalCreateClient = ConditionalCreateClient(
                context = app,
                providerLookup = { gcpmProvider },
                bindServiceFn = { _, _, _, _ -> bindAttempts.incrementAndGet(); true },
                unbindServiceFn = { _, _ -> },
            ),
        )
        val deadBinder = object : Binder() {
            override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
                throw DeadObjectException("caller already dead")
            }
        }
        val deadCallback = object : IIdentityCredentialCallbacks {
            override fun asBinder(): IBinder = deadBinder
            override fun onCreateCredential(status: Status, handle: CreateCredentialHandle?, apiMetadata: ApiMetadata?) {
                deadStatus.set(status.statusCode)
            }
            override fun onGetCredential(status: Status?, handle: com.google.android.gms.identitycredentials.PendingGetCredentialHandle?, apiMetadata: ApiMetadata?) = Unit
            override fun onRegister(status: Status?, response: com.google.android.gms.identitycredentials.RegistrationResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onClearRegistry(status: Status?, response: com.google.android.gms.identitycredentials.ClearRegistryResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onImportCredentials(status: Status?, handle: com.google.android.gms.identitycredentials.PendingImportCredentialsHandle?, apiMetadata: ApiMetadata?) = Unit
            override fun onRegisterExport(status: Status?, response: com.google.android.gms.identitycredentials.RegisterExportResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onCreateCredentialLegacy(status: Status?, response: CreateCredentialResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onRegisterCreationOptions(status: Status?, response: com.google.android.gms.identitycredentials.RegisterCreationOptionsResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onClearCredentialState(status: Status?, response: com.google.android.gms.identitycredentials.ClearCredentialStateResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onSignalCredentialState(status: Status?, response: com.google.android.gms.identitycredentials.SignalCredentialStateResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onClearExport(status: Status?, response: com.google.android.gms.identitycredentials.ClearExportResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onImportCredentialsForDeviceSetup(status: Status?, response: com.google.android.gms.identitycredentials.ImportCredentialsForDeviceSetupResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onExportCredentialsToDeviceSetup(status: Status?, response: com.google.android.gms.identitycredentials.ExportCredentialsToDeviceSetupResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onGetCredentialTransferCapabilities(status: Status?, capabilities: com.google.android.gms.identitycredentials.CredentialTransferCapabilities?, apiMetadata: ApiMetadata?) = Unit
            override fun onClearCreationOptions(status: Status?, response: com.google.android.gms.identitycredentials.ClearCreationOptionsResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onGetCredentialInformation(status: Status?, response: com.google.android.gms.identitycredentials.CredentialInformationResponse?) = Unit
        }
        deadApi.createCredential(deadCallback, buildRequest(validConditionalJson()), ApiMetadata.SKIP)
        assertEquals("Failed linkToDeath must abort before binding provider", 0, bindAttempts.get())
        assertEquals(CommonStatusCodes.INTERNAL_ERROR, deadStatus.get())

        // 2. Concurrent active bindings: Request 1 dies while Request 2 keeps service bound (onUnbind NEVER fires).
        // Per-request cancel hook must still cancel Request 1 before persistence while Request 2 succeeds.
        val req1Entered = CountDownLatch(1)
        val req1Resume = CountDownLatch(1)
        val req1Done = CountDownLatch(1)
        val req1Persisted = AtomicBoolean(false)
        val req2Done = CountDownLatch(1)
        val req2WorkerDone = CountDownLatch(1)
        val req2Status = AtomicInteger(-1)
        val reqIndex = AtomicInteger(0)

        val sharedBackend = FakeConditionalCreateBackend(
            caller = defaultCaller,
            lookupResult = ConditionalAccountLookup.Found(
                ConditionalPasswordCandidate(account, "gaia-1", true, System.currentTimeMillis()),
            ),
            onCreateSyncedPasskey = { _, _, _, _, _, checkActive, remainingMillis ->
                assertNotNull("remainingMillis must be propagated", remainingMillis())
                val id = reqIndex.incrementAndGet()
                if (id == 1) {
                    req1Entered.countDown()
                    assertTrue(req1Resume.await(5, TimeUnit.SECONDS))
                    checkActive()
                    req1Persisted.set(true)
                    """{"id":"req-1-should-not-persist"}"""
                } else {
                    checkActive()
                    """{"id":"req-2-ok","type":"public-key"}"""
                }
            },
        )
        val sharedService = Robolectric.buildService(TestGcpmEventsService::class.java).create().get()
        sharedService.injectedBackend = sharedBackend
        sharedService.dispatcherOverride = Dispatchers.IO
        val completedCount = AtomicInteger(0)
        sharedService.onRequestFinished = {
            when (completedCount.incrementAndGet()) {
                1 -> req1Done.countDown()
                2 -> req2WorkerDone.countDown()
            }
        }

        // Simulate ref-counted service binding: activeBindings > 0 keeps service bound (onUnbind not called).
        val activeBindings = AtomicInteger(0)
        val sharedApi = IdentityCredentialApiServiceImpl(
            context = app,
            clientPackageName = "com.android.chrome",
            lifecycle = owner.lifecycle,
            conditionalCreateClient = ConditionalCreateClient(
                context = app,
                providerLookup = { gcpmProvider },
                bindServiceFn = { _, intent, conn, _ ->
                    activeBindings.incrementAndGet()
                    val binder = sharedService.onBind(intent) ?: return@ConditionalCreateClient false
                    conn.onServiceConnected(gcpmEventsComponent, binder)
                    true
                },
                unbindServiceFn = { _, _ ->
                    // Because activeBindings stays > 0 while Request 2 is held, onUnbind is NOT invoked.
                    activeBindings.decrementAndGet()
                },
            ),
        )
        // Simulate another active binding holding the service open.
        activeBindings.incrementAndGet()

        var req1DeathRecipient: IBinder.DeathRecipient? = null
        val req1Binder = object : Binder() {
            override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
                req1DeathRecipient = recipient
            }
        }
        val req1Callback = object : IIdentityCredentialCallbacks {
            override fun asBinder(): IBinder = req1Binder
            override fun onCreateCredential(status: Status, handle: CreateCredentialHandle?, apiMetadata: ApiMetadata?) = Unit
            override fun onGetCredential(status: Status?, handle: com.google.android.gms.identitycredentials.PendingGetCredentialHandle?, apiMetadata: ApiMetadata?) = Unit
            override fun onRegister(status: Status?, response: com.google.android.gms.identitycredentials.RegistrationResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onClearRegistry(status: Status?, response: com.google.android.gms.identitycredentials.ClearRegistryResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onImportCredentials(status: Status?, handle: com.google.android.gms.identitycredentials.PendingImportCredentialsHandle?, apiMetadata: ApiMetadata?) = Unit
            override fun onRegisterExport(status: Status?, response: com.google.android.gms.identitycredentials.RegisterExportResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onCreateCredentialLegacy(status: Status?, response: CreateCredentialResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onRegisterCreationOptions(status: Status?, response: com.google.android.gms.identitycredentials.RegisterCreationOptionsResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onClearCredentialState(status: Status?, response: com.google.android.gms.identitycredentials.ClearCredentialStateResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onSignalCredentialState(status: Status?, response: com.google.android.gms.identitycredentials.SignalCredentialStateResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onClearExport(status: Status?, response: com.google.android.gms.identitycredentials.ClearExportResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onImportCredentialsForDeviceSetup(status: Status?, response: com.google.android.gms.identitycredentials.ImportCredentialsForDeviceSetupResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onExportCredentialsToDeviceSetup(status: Status?, response: com.google.android.gms.identitycredentials.ExportCredentialsToDeviceSetupResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onGetCredentialTransferCapabilities(status: Status?, capabilities: com.google.android.gms.identitycredentials.CredentialTransferCapabilities?, apiMetadata: ApiMetadata?) = Unit
            override fun onClearCreationOptions(status: Status?, response: com.google.android.gms.identitycredentials.ClearCreationOptionsResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onGetCredentialInformation(status: Status?, response: com.google.android.gms.identitycredentials.CredentialInformationResponse?) = Unit
        }
        sharedApi.createCredential(req1Callback, buildRequest(validConditionalJson()), ApiMetadata.SKIP)
        assertTrue("Request 1 did not reach createSyncedPasskey", req1Entered.await(5, TimeUnit.SECONDS))

        // Caller 1 dies while service remains bound by sibling binding -> per-request cancel hook fires!
        requireNotNull(req1DeathRecipient).binderDied()
        req1Resume.countDown()
        assertTrue("Request 1 did not finish after caller death", req1Done.await(5, TimeUnit.SECONDS))
        assertFalse("Request 1 must cancel before persistence even without onUnbind", req1Persisted.get())
        assertEquals("Cancelled Request 1 must not notify", 0, sharedBackend.notifyCount)

        // Request 2 on the same bound service still succeeds cleanly!
        sharedApi.createCredential(
            object : IIdentityCredentialCallbacks.Stub() {
                override fun onCreateCredential(status: Status, handle: CreateCredentialHandle?, apiMetadata: ApiMetadata?) {
                    req2Status.set(status.statusCode)
                    req2Done.countDown()
                }
                override fun onGetCredential(status: Status?, handle: com.google.android.gms.identitycredentials.PendingGetCredentialHandle?, apiMetadata: ApiMetadata?) = Unit
                override fun onRegister(status: Status?, response: com.google.android.gms.identitycredentials.RegistrationResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onClearRegistry(status: Status?, response: com.google.android.gms.identitycredentials.ClearRegistryResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onImportCredentials(status: Status?, handle: com.google.android.gms.identitycredentials.PendingImportCredentialsHandle?, apiMetadata: ApiMetadata?) = Unit
                override fun onRegisterExport(status: Status?, response: com.google.android.gms.identitycredentials.RegisterExportResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onCreateCredentialLegacy(status: Status?, response: CreateCredentialResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onRegisterCreationOptions(status: Status?, response: com.google.android.gms.identitycredentials.RegisterCreationOptionsResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onClearCredentialState(status: Status?, response: com.google.android.gms.identitycredentials.ClearCredentialStateResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onSignalCredentialState(status: Status?, response: com.google.android.gms.identitycredentials.SignalCredentialStateResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onClearExport(status: Status?, response: com.google.android.gms.identitycredentials.ClearExportResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onImportCredentialsForDeviceSetup(status: Status?, response: com.google.android.gms.identitycredentials.ImportCredentialsForDeviceSetupResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onExportCredentialsToDeviceSetup(status: Status?, response: com.google.android.gms.identitycredentials.ExportCredentialsToDeviceSetupResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onGetCredentialTransferCapabilities(status: Status?, capabilities: com.google.android.gms.identitycredentials.CredentialTransferCapabilities?, apiMetadata: ApiMetadata?) = Unit
                override fun onClearCreationOptions(status: Status?, response: com.google.android.gms.identitycredentials.ClearCreationOptionsResponse?, apiMetadata: ApiMetadata?) = Unit
                override fun onGetCredentialInformation(status: Status?, response: com.google.android.gms.identitycredentials.CredentialInformationResponse?) = Unit
            },
            buildRequest(validConditionalJson()),
            ApiMetadata.SKIP,
        )
        assertTrue("Request 2 did not finish", req2Done.await(5, TimeUnit.SECONDS))
        assertTrue("Request 2 worker did not complete", req2WorkerDone.await(5, TimeUnit.SECONDS))
        assertEquals(CommonStatusCodes.SUCCESS, req2Status.get())
        assertEquals(1, sharedBackend.notifyCount)
    }

    @Test
    fun callerDeathDuringBindUnbindsAfterBindCompletesAndScopeCancellationCleansUp() {
        val gcpmEventsComponent = ComponentName(
            app.packageName,
            "com.google.android.gms.auth.api.credentials.credman.service.GcpmCredentialProviderEventsService",
        )
        val gcpmProvider = CredentialProviderInfo(
            serviceComponent = ComponentName(
                app.packageName,
                "com.google.android.gms.auth.api.credentials.credman.service.PasswordAndPasskeyService",
            ),
            capabilities = listOf(CredentialProviderDiscovery.TYPE_PUBLIC_KEY_CREDENTIAL),
            eventsServiceComponent = gcpmEventsComponent,
            deviceSetupServiceComponent = null,
            isPrimary = true,
        )

        // 1. Caller dies DURING bindServiceFn before Android finishes registering the connection:
        // unbindServiceFn must NOT run prematurely during bindServiceFn, and MUST run exactly once after bind returns true.
        val bindReturned = AtomicBoolean(false)
        val unbindBeforeBindReturned = AtomicBoolean(false)
        val unbindCount1 = AtomicInteger(0)
        var capturedDeathRecipient: IBinder.DeathRecipient? = null
        val deathDuringBindBinder = object : Binder() {
            override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
                capturedDeathRecipient = recipient
            }
        }
        val deathDuringBindCallback = object : IIdentityCredentialCallbacks {
            override fun asBinder(): IBinder = deathDuringBindBinder
            override fun onCreateCredential(status: Status, handle: CreateCredentialHandle?, apiMetadata: ApiMetadata?) = Unit
            override fun onGetCredential(status: Status?, handle: com.google.android.gms.identitycredentials.PendingGetCredentialHandle?, apiMetadata: ApiMetadata?) = Unit
            override fun onRegister(status: Status?, response: com.google.android.gms.identitycredentials.RegistrationResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onClearRegistry(status: Status?, response: com.google.android.gms.identitycredentials.ClearRegistryResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onImportCredentials(status: Status?, handle: com.google.android.gms.identitycredentials.PendingImportCredentialsHandle?, apiMetadata: ApiMetadata?) = Unit
            override fun onRegisterExport(status: Status?, response: com.google.android.gms.identitycredentials.RegisterExportResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onCreateCredentialLegacy(status: Status?, response: CreateCredentialResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onRegisterCreationOptions(status: Status?, response: com.google.android.gms.identitycredentials.RegisterCreationOptionsResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onClearCredentialState(status: Status?, response: com.google.android.gms.identitycredentials.ClearCredentialStateResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onSignalCredentialState(status: Status?, response: com.google.android.gms.identitycredentials.SignalCredentialStateResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onClearExport(status: Status?, response: com.google.android.gms.identitycredentials.ClearExportResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onImportCredentialsForDeviceSetup(status: Status?, response: com.google.android.gms.identitycredentials.ImportCredentialsForDeviceSetupResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onExportCredentialsToDeviceSetup(status: Status?, response: com.google.android.gms.identitycredentials.ExportCredentialsToDeviceSetupResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onGetCredentialTransferCapabilities(status: Status?, capabilities: com.google.android.gms.identitycredentials.CredentialTransferCapabilities?, apiMetadata: ApiMetadata?) = Unit
            override fun onClearCreationOptions(status: Status?, response: com.google.android.gms.identitycredentials.ClearCreationOptionsResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onGetCredentialInformation(status: Status?, response: com.google.android.gms.identitycredentials.CredentialInformationResponse?) = Unit
        }
        val owner1 = object : LifecycleOwner {
            private val reg = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            override val lifecycle: Lifecycle get() = reg
        }
        val api1 = IdentityCredentialApiServiceImpl(
            context = app,
            clientPackageName = "com.android.chrome",
            lifecycle = owner1.lifecycle,
            conditionalCreateClient = ConditionalCreateClient(
                context = app,
                providerLookup = { gcpmProvider },
                bindServiceFn = { _, _, _, _ ->
                    // Caller dies mid-bind before bindService returns true.
                    requireNotNull(capturedDeathRecipient).binderDied()
                    bindReturned.set(true)
                    true
                },
                unbindServiceFn = { _, _ ->
                    if (!bindReturned.get()) unbindBeforeBindReturned.set(true)
                    unbindCount1.incrementAndGet()
                },
            ),
        )
        api1.createCredential(deathDuringBindCallback, buildRequest(validConditionalJson()), ApiMetadata.SKIP)
        assertFalse("unbindService must not run before bindService returns", unbindBeforeBindReturned.get())
        assertEquals("Binding must be unbound exactly once after bindService completes", 1, unbindCount1.get())

        // 2. Lifecycle scope destruction while request is in flight must settle, unlink death recipient,
        // fire per-request cancel hook, and unbind cleanly.
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val workerDone = CountDownLatch(1)
        val persisted = AtomicBoolean(false)
        val unlinked = AtomicBoolean(false)
        val unbindCount2 = AtomicInteger(0)
        val scopeStatus = AtomicInteger(-1)
        val backend2 = FakeConditionalCreateBackend(
            caller = defaultCaller,
            lookupResult = ConditionalAccountLookup.Found(
                ConditionalPasswordCandidate(account, "gaia-1", true, System.currentTimeMillis()),
            ),
            onCreateSyncedPasskey = { _, _, _, _, _, checkActive, _ ->
                entered.countDown()
                assertTrue(resume.await(5, TimeUnit.SECONDS))
                checkActive()
                persisted.set(true)
                """{"id":"should-not-persist"}"""
            },
        )
        val service2 = Robolectric.buildService(TestGcpmEventsService::class.java).create().get()
        service2.injectedBackend = backend2
        service2.dispatcherOverride = Dispatchers.IO
        service2.onRequestFinished = { workerDone.countDown() }

        val lifecycleOwner2 = object : LifecycleOwner {
            val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            override val lifecycle: Lifecycle get() = registry
        }
        val scopeBinder = object : Binder() {
            override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) = Unit
            override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean {
                unlinked.set(true)
                return true
            }
        }
        val scopeCallback = object : IIdentityCredentialCallbacks {
            override fun asBinder(): IBinder = scopeBinder
            override fun onCreateCredential(status: Status, handle: CreateCredentialHandle?, apiMetadata: ApiMetadata?) {
                scopeStatus.set(status.statusCode)
            }
            override fun onGetCredential(status: Status?, handle: com.google.android.gms.identitycredentials.PendingGetCredentialHandle?, apiMetadata: ApiMetadata?) = Unit
            override fun onRegister(status: Status?, response: com.google.android.gms.identitycredentials.RegistrationResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onClearRegistry(status: Status?, response: com.google.android.gms.identitycredentials.ClearRegistryResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onImportCredentials(status: Status?, handle: com.google.android.gms.identitycredentials.PendingImportCredentialsHandle?, apiMetadata: ApiMetadata?) = Unit
            override fun onRegisterExport(status: Status?, response: com.google.android.gms.identitycredentials.RegisterExportResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onCreateCredentialLegacy(status: Status?, response: CreateCredentialResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onRegisterCreationOptions(status: Status?, response: com.google.android.gms.identitycredentials.RegisterCreationOptionsResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onClearCredentialState(status: Status?, response: com.google.android.gms.identitycredentials.ClearCredentialStateResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onSignalCredentialState(status: Status?, response: com.google.android.gms.identitycredentials.SignalCredentialStateResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onClearExport(status: Status?, response: com.google.android.gms.identitycredentials.ClearExportResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onImportCredentialsForDeviceSetup(status: Status?, response: com.google.android.gms.identitycredentials.ImportCredentialsForDeviceSetupResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onExportCredentialsToDeviceSetup(status: Status?, response: com.google.android.gms.identitycredentials.ExportCredentialsToDeviceSetupResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onGetCredentialTransferCapabilities(status: Status?, capabilities: com.google.android.gms.identitycredentials.CredentialTransferCapabilities?, apiMetadata: ApiMetadata?) = Unit
            override fun onClearCreationOptions(status: Status?, response: com.google.android.gms.identitycredentials.ClearCreationOptionsResponse?, apiMetadata: ApiMetadata?) = Unit
            override fun onGetCredentialInformation(status: Status?, response: com.google.android.gms.identitycredentials.CredentialInformationResponse?) = Unit
        }
        val api2 = IdentityCredentialApiServiceImpl(
            context = app,
            clientPackageName = "com.android.chrome",
            lifecycle = lifecycleOwner2.lifecycle,
            conditionalCreateClient = ConditionalCreateClient(
                context = app,
                providerLookup = { gcpmProvider },
                bindServiceFn = { _, intent, conn, _ ->
                    val binder = service2.onBind(intent) ?: return@ConditionalCreateClient false
                    conn.onServiceConnected(gcpmEventsComponent, binder)
                    true
                },
                // Do not call service2.onUnbind so this asserts per-request cancel hook + unbind directly.
                unbindServiceFn = { _, _ -> unbindCount2.incrementAndGet() },
                timeoutMs = 5_000L,
            ),
        )
        api2.createCredential(scopeCallback, buildRequest(validConditionalJson()), ApiMetadata.SKIP)
        assertTrue("Worker did not enter createSyncedPasskey", entered.await(5, TimeUnit.SECONDS))

        // Destroy the API service lifecycle -> cancels lifecycleScope timeout job!
        lifecycleOwner2.registry.currentState = Lifecycle.State.DESTROYED
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        resume.countDown()
        assertTrue("Worker did not finish after lifecycle destruction", workerDone.await(5, TimeUnit.SECONDS))
        assertEquals(CommonStatusCodes.INTERNAL_ERROR, scopeStatus.get())
        assertTrue("Lifecycle cancellation must unlink caller death recipient", unlinked.get())
        assertEquals("Lifecycle cancellation must unbind provider service once", 1, unbindCount2.get())
        assertFalse("Lifecycle cancellation must abort worker before persistence", persisted.get())
        assertEquals(0, backend2.notifyCount)
    }

    @Test
    fun concurrentWorkerRemovalDuringOnUnbindAndOnDestroyNeverThrows() {
        val service = Robolectric.buildService(TestGcpmEventsService::class.java).create().get()
        service.dispatcherOverride = Dispatchers.IO
        val bindIntent = Intent().putExtra(
            "androidx.credentials.providerevents.service.EVENTS_SERVICE_PROVIDER_KEY",
            "androidx.credentials.providerevents.playservices.CredentialEventsProviderPlayServices",
        )
        val binder = ICredentialProviderService.Stub.asInterface(requireNotNull(service.onBind(bindIntent)))
        val callingApp = CallingAppInfoParcelable("com.android.chrome", listOf(ByteArray(32) { 1 }), "https://signin.ebay.com")

        repeat(25) {
            val done = CountDownLatch(1)
            service.onRequestFinished = { done.countDown() }
            service.injectedBackend = FakeConditionalCreateBackend(
                caller = defaultCaller,
                lookupResult = ConditionalAccountLookup.NotEligible(ConditionalCreateErrors.CODE_NO_RECENT_PASSWORD),
            )
            binder.onCreateCredentialRequest(
                buildRequest(validConditionalJson()),
                callingApp,
                object : ICreateCredentialCallbacks.Stub() {
                    override fun onSuccess() = Unit
                    override fun onFailure(errorType: String?, errorMessage: String?) = Unit
                    override fun onSuccessV2(response: CreateCredentialResponse?, pendingIntent: android.app.PendingIntent?) = Unit
                },
            )
            service.onUnbind(bindIntent)
            assertTrue(done.await(5, TimeUnit.SECONDS))
        }
        service.onDestroy()
    }

    private fun assertFailure(outcome: ConditionalCreateOutcome, expectedType: String, expectedMessage: String) {
        assertTrue("Expected failure but got $outcome", outcome is ConditionalCreateOutcome.Failure)
        val failure = outcome as ConditionalCreateOutcome.Failure
        assertEquals(expectedType, failure.errorType)
        assertEquals(expectedMessage, failure.errorMessage)
    }

    private fun validConditionalJson(
        authSelectionJson: String? = """{"residentKey":"required","userVerification":"preferred"}""",
        extensionsJson: String? = null,
    ): String {
        val selectionPart = if (authSelectionJson != null) ""","authenticatorSelection":$authSelectionJson""" else ""
        val extPart = if (extensionsJson != null) ""","extensions":$extensionsJson""" else ""
        return """
            {
              "rp": {"id": "ebay.com", "name": "eBay"},
              "user": {"id": "dXNlci0x", "name": "user@example.com", "displayName": "User"},
              "challenge": "Y2hhbGxlbmdlLTEyMzQ",
              "pubKeyCredParams": [{"type": "public-key", "alg": -7}]
              $selectionPart
              $extPart
            }
        """.trimIndent()
    }

    private fun buildRequest(
        requestJson: String,
        deadlineElapsedMs: Long? = null,
    ): CreateCredentialRequest = CreateCredentialRequest(
        ConditionalCreateOperation.TYPE_PUBLIC_KEY_CREDENTIAL,
        Bundle().apply {
            putString(
                ConditionalCreateOperation.BUNDLE_KEY_SUBTYPE,
                ConditionalCreateOperation.BUNDLE_VALUE_SUBTYPE_CREATE_PUBLIC_KEY_CREDENTIAL_REQUEST,
            )
            putString(ConditionalCreateOperation.BUNDLE_KEY_REQUEST_JSON, requestJson)
            putByteArray(ConditionalCreateOperation.BUNDLE_KEY_CLIENT_DATA_HASH, ByteArray(32) { 7 })
        },
        Bundle().apply {
            putBoolean(CredentialProviderDiscovery.KEY_IS_CONDITIONAL_REQUEST, true)
            if (deadlineElapsedMs != null) {
                putLong(CredentialProviderDiscovery.EXTRA_CONDITIONAL_CREATE_DEADLINE_ELAPSED_MS, deadlineElapsedMs)
            }
        },
        "https://signin.ebay.com",
        requestJson,
        null,
    )

    @Test
    fun androidBackendResolvesSignedChromeOriginAndRejectsForgedBrowserCert() {
        val chromeCert = Signature(
            Base64.getMimeDecoder().decode(
                javaClass.getResourceAsStream("/google-chrome-release-cert.base64")!!
                    .bufferedReader().use { it.readText() },
            ),
        )
        installSignedPackage("com.android.chrome", chromeCert)
        val backend = AndroidConditionalCreateBackend(app)

        val validCallingBundle = ConditionalCreateClient.buildCallingAppInfoBundle(
            app,
            "com.android.chrome",
            "https://signin.ebay.com",
        )
        val validReq = CreateCredentialRequest(
            ConditionalCreateOperation.TYPE_PUBLIC_KEY_CREDENTIAL,
            Bundle(),
            Bundle().apply { putBundle(ConditionalCreateOperation.EXTRA_CALLING_APP_INFO, validCallingBundle) },
            "https://signin.ebay.com",
            "{}",
            null,
        )
        val caller = backend.resolveCaller(validReq)
        assertEquals("com.android.chrome", caller.packageName)
        assertEquals("https://signin.ebay.com", caller.origin)
        assertTrue(caller.isBrowser)
        assertEquals(setOf("https://signin.ebay.com/"), caller.realms)

        installSignedPackage("com.evil.browser", Signature(ByteArray(32) { 9 }))
        val untrustedBundle = ConditionalCreateClient.buildCallingAppInfoBundle(
            app,
            "com.evil.browser",
            "https://signin.ebay.com",
        )
        val untrustedReq = CreateCredentialRequest(
            ConditionalCreateOperation.TYPE_PUBLIC_KEY_CREDENTIAL,
            Bundle(),
            Bundle().apply { putBundle(ConditionalCreateOperation.EXTRA_CALLING_APP_INFO, untrustedBundle) },
            "https://signin.ebay.com",
            "{}",
            null,
        )
        assertThrows(Exception::class.java) { backend.resolveCaller(untrustedReq) }
    }

    @Test
    fun conditionalAuthenticatorDataClearsUpAndUvAndSetsBackupFlags() {
        val auth = ConditionalCreateOperation.buildConditionalAuthenticatorData(
            rpId = "example.com",
            credentialId = ByteArray(16) { (it + 1).toByte() },
            coseKeyBytes = byteArrayOf(0xa1.toByte(), 0x01, 0x02),
        )
        val encoded = auth.encode()
        // Byte 32 is the WebAuthn authenticatorData flags byte: AT (0x40) | BS (0x10) | BE (0x08) = 0x58, UP=0, UV=0.
        assertEquals(0x58, encoded[32].toInt() and 0xff)
        assertEquals(0, encoded[32].toInt() and 0x01) // UP cleared
        assertEquals(0, encoded[32].toInt() and 0x04) // UV cleared
    }

    @Suppress("DEPRECATION")
    private fun installSignedPackage(
        packageName: String,
        signature: Signature = Signature(ByteArray(32) { (it + 2).toByte() }),
    ) {
        val signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(signature)) }
        val info = PackageInfo().apply {
            this.packageName = packageName
            this.signingInfo = signingInfo
            this.signatures = arrayOf(signature)
        }
        shadowOf(app.packageManager).installPackage(info)
    }

    class TestGcpmEventsService : GcpmCredentialProviderEventsService() {
        internal var injectedBackend: ConditionalCreateBackend? = null
        internal var elapsedClock: () -> Long = SystemClock::elapsedRealtime
        internal var dispatcherOverride: CoroutineDispatcher = Dispatchers.Unconfined
        internal var onRequestFinished: (() -> Unit)? = null
        override val workerDispatcher: CoroutineDispatcher get() = dispatcherOverride
        override fun elapsedRealtimeMs(): Long = elapsedClock()
        override fun createBackend(): ConditionalCreateBackend? = injectedBackend
        override fun isAuthorizedCallerUid(callingUid: Int): Boolean = true
        override fun onRequestCompleted() { onRequestFinished?.invoke() }
    }

    private class FakeConditionalCreateBackend(
        private val caller: ConditionalCallerContext,
        private val lookupResult: ConditionalAccountLookup,
        private val deviceSecure: Boolean = true,
        private val vaultReady: Boolean = true,
        private val excludedExists: Boolean = false,
        private val createdJson: String = """{"id":"ok","type":"public-key"}""",
        private val resolveCallerError: Throwable? = null,
        private val rpValidationError: Throwable? = null,
        private val notifyError: Throwable? = null,
        private val onCreateSyncedPasskey: (
            (
                ConditionalPasswordCandidate,
                PublicKeyCredentialCreationOptions,
                RequestOptions,
                String,
                ConditionalCallerContext,
                () -> Unit,
                () -> Long?,
            ) -> String
        )? = null,
        private val onNotify: (() -> Unit)? = null,
    ) : ConditionalCreateBackend {
        var notifyCount = 0
        var recordHistoryCount = 0
        var lastCutoffMillis: Long = -1L

        override fun resolveCaller(request: CreateCredentialRequest): ConditionalCallerContext {
            resolveCallerError?.let { throw it }
            return caller
        }

        override fun findEligibleAccount(
            caller: ConditionalCallerContext,
            username: String,
            cutoffMillis: Long,
        ): ConditionalAccountLookup {
            lastCutoffMillis = cutoffMillis
            return lookupResult
        }

        override fun isDeviceSecure(): Boolean = deviceSecure

        override suspend fun validateRpId(
            options: PublicKeyCredentialCreationOptions,
            caller: ConditionalCallerContext,
            clientDataHash: ByteArray?,
        ): RequestOptions {
            rpValidationError?.let { throw it }
            return options
        }

        override fun isVaultReady(candidate: ConditionalPasswordCandidate): Boolean = vaultReady

        override fun hasExcludedCredential(
            candidate: ConditionalPasswordCandidate,
            options: PublicKeyCredentialCreationOptions,
            checkActive: () -> Unit,
            remainingMillis: () -> Long?,
        ): Boolean {
            checkActive()
            return excludedExists
        }

        override fun createSyncedPasskey(
            candidate: ConditionalPasswordCandidate,
            base: PublicKeyCredentialCreationOptions,
            requestOptions: RequestOptions,
            requestJson: String,
            caller: ConditionalCallerContext,
            checkActive: () -> Unit,
            remainingMillis: () -> Long?,
        ): String {
            onCreateSyncedPasskey?.let {
                return it(candidate, base, requestOptions, requestJson, caller, checkActive, remainingMillis)
            }
            checkActive()
            return createdJson
        }

        override fun recordPasskeyCreated(candidate: ConditionalPasswordCandidate, nowMillis: Long) {
            recordHistoryCount++
        }

        override fun notifyPasskeyCreated(
            candidate: ConditionalPasswordCandidate,
            rpId: String,
            caller: ConditionalCallerContext,
        ) {
            notifyError?.let { throw it }
            notifyCount++
            onNotify?.invoke()
        }
    }
}
