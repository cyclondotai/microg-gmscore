/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.auth.credentials.provider

import android.accounts.Account
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Bundle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.android.gms.auth.api.credentials.credman.service.GcpmCredentialProviderEventsService
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.fido.fido2.api.common.PublicKeyCredentialCreationOptions
import com.google.android.gms.fido.fido2.api.common.RequestOptions
import com.google.android.gms.identitycredentials.CreateCredentialHandle
import com.google.android.gms.identitycredentials.CreateCredentialRequest
import com.google.android.gms.identitycredentials.CreateCredentialResponse
import com.google.android.gms.identitycredentials.internal.IIdentityCredentialCallbacks
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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
    }

    @Test
    fun operationSucceedsAndNotifiesWhenAllGmsPreconditionsHold() = runBlocking {
        val backend = FakeConditionalCreateBackend(
            caller = defaultCaller,
            candidate = ConditionalPasswordCandidate(account, "gaia-1", automaticPasskeyUpgradesEnabled = true, recentPasswordTimestampMillis = 999_000L),
            createdJson = """{"id":"pk-123","type":"public-key","authenticatorAttachment":"platform"}""",
        )
        val outcome = ConditionalCreateOperation(backend, clockMillis = { 1_000_000L })
            .execute(buildRequest(validConditionalJson()))

        assertTrue(outcome is ConditionalCreateOutcome.Success)
        val response = (outcome as ConditionalCreateOutcome.Success).response
        assertEquals(ConditionalCreateOperation.TYPE_PUBLIC_KEY_CREDENTIAL, response.type)
        assertEquals(
            """{"id":"pk-123","type":"public-key","authenticatorAttachment":"platform"}""",
            response.data.getString(ConditionalCreateOperation.BUNDLE_KEY_REGISTRATION_RESPONSE_JSON),
        )
        assertEquals(1, backend.notifyCount)
        assertEquals(1_000_000L - TimeUnit.MINUTES.toMillis(5), backend.lastCutoffMillis)
    }

    @Test
    fun operationRejectsMissingOrDiscouragedResidentKeyAndAcceptsPreferredOrRequired() = runBlocking {
        val backend = FakeConditionalCreateBackend(
            caller = defaultCaller,
            candidate = ConditionalPasswordCandidate(account, "gaia-1", true, 999_000L),
        )
        val op = ConditionalCreateOperation(backend, clockMillis = { 1_000_000L })

        val noSelection = op.execute(buildRequest(validConditionalJson(authSelectionJson = null)))
        assertFailure(noSelection, ConditionalCreateOperation.TYPE_CREATE_UNKNOWN, "The request is not valid for creating passkey.")

        val discouraged = op.execute(buildRequest(validConditionalJson(authSelectionJson = """{"residentKey":"discouraged"}""")))
        assertFailure(discouraged, ConditionalCreateOperation.TYPE_CREATE_UNKNOWN, "The request is not valid for creating passkey.")

        val requireFalse = op.execute(buildRequest(validConditionalJson(authSelectionJson = """{"requireResidentKey":false}""")))
        assertFailure(requireFalse, ConditionalCreateOperation.TYPE_CREATE_UNKNOWN, "The request is not valid for creating passkey.")

        assertTrue(op.execute(buildRequest(validConditionalJson(authSelectionJson = """{"residentKey":"preferred"}"""))) is ConditionalCreateOutcome.Success)
        assertTrue(op.execute(buildRequest(validConditionalJson(authSelectionJson = """{"residentKey":"required"}"""))) is ConditionalCreateOutcome.Success)
        assertTrue(op.execute(buildRequest(validConditionalJson(authSelectionJson = """{"requireResidentKey":true}"""))) is ConditionalCreateOutcome.Success)
    }

    @Test
    fun operationRejectsWhenNoRecentPasswordOrPreferenceDisabledOrVaultNotReady() = runBlocking {
        val noPassword = FakeConditionalCreateBackend(caller = defaultCaller, candidate = null)
        assertFailure(
            ConditionalCreateOperation(noPassword, clockMillis = { 1_000_000L }).execute(buildRequest(validConditionalJson())),
            ConditionalCreateOperation.TYPE_CREATE_UNKNOWN,
            ConditionalCreateOperation.MSG_CONDITIONS_NOT_MET,
        )

        val prefDisabled = FakeConditionalCreateBackend(
            caller = defaultCaller,
            candidate = ConditionalPasswordCandidate(account, "gaia-1", automaticPasskeyUpgradesEnabled = false, recentPasswordTimestampMillis = 999_000L),
        )
        assertFailure(
            ConditionalCreateOperation(prefDisabled, clockMillis = { 1_000_000L }).execute(buildRequest(validConditionalJson())),
            ConditionalCreateOperation.TYPE_CREATE_UNKNOWN,
            ConditionalCreateOperation.MSG_CONDITIONS_NOT_MET,
        )

        val vaultLocked = FakeConditionalCreateBackend(
            caller = defaultCaller,
            candidate = ConditionalPasswordCandidate(account, "gaia-1", true, 999_000L),
            vaultReady = false,
        )
        assertFailure(
            ConditionalCreateOperation(vaultLocked, clockMillis = { 1_000_000L }).execute(buildRequest(validConditionalJson())),
            ConditionalCreateOperation.TYPE_CREATE_UNKNOWN,
            ConditionalCreateOperation.MSG_CONDITIONS_NOT_MET,
        )
    }

    @Test
    fun operationMapsCallerRpIdScreenLockAndExcludedCredentialErrorsLikeGms() = runBlocking {
        val badCaller = FakeConditionalCreateBackend(
            caller = defaultCaller,
            candidate = ConditionalPasswordCandidate(account, "gaia-1", true, 999_000L),
            resolveCallerError = SecurityException("untrusted"),
        )
        assertFailure(
            ConditionalCreateOperation(badCaller).execute(buildRequest(validConditionalJson())),
            ConditionalCreateOperation.TYPE_CREATE_UNKNOWN,
            "Invalid calling package.",
        )

        val badRpId = FakeConditionalCreateBackend(
            caller = defaultCaller,
            candidate = ConditionalPasswordCandidate(account, "gaia-1", true, 999_000L),
            rpValidationError = SecurityException("rp mismatch"),
        )
        assertFailure(
            ConditionalCreateOperation(badRpId).execute(buildRequest(validConditionalJson())),
            ConditionalCreateOperation.TYPE_CREATE_DOM_SECURITY,
            "RP ID cannot be validated.",
        )

        val noScreenLock = FakeConditionalCreateBackend(
            caller = defaultCaller,
            candidate = ConditionalPasswordCandidate(account, "gaia-1", true, 999_000L),
            deviceSecure = false,
        )
        assertFailure(
            ConditionalCreateOperation(noScreenLock).execute(buildRequest(validConditionalJson())),
            ConditionalCreateOperation.TYPE_CREATE_DOM_NOT_ALLOWED,
            "Screen lock is missing.",
        )

        val excluded = FakeConditionalCreateBackend(
            caller = defaultCaller,
            candidate = ConditionalPasswordCandidate(account, "gaia-1", true, 999_000L),
            excludedExists = true,
        )
        assertFailure(
            ConditionalCreateOperation(excluded).execute(buildRequest(validConditionalJson())),
            ConditionalCreateOperation.TYPE_CREATE_DOM_INVALID_STATE,
            "One of the excluded credentials exists on the local device.",
        )
    }

    @Test
    fun notificationFailureNeverBreaksSuccessfulPasskeyReturn() = runBlocking {
        val backend = FakeConditionalCreateBackend(
            caller = defaultCaller,
            candidate = ConditionalPasswordCandidate(account, "gaia-1", true, 999_000L),
            notifyError = SecurityException("notifications blocked"),
        )
        val outcome = ConditionalCreateOperation(backend, clockMillis = { 1_000_000L })
            .execute(buildRequest(validConditionalJson()))
        assertTrue(outcome is ConditionalCreateOutcome.Success)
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
    fun endToEndIdentityCredentialApiServiceToGcpmEventsServiceReturnsInlineResponse() {
        val fakeBackend = FakeConditionalCreateBackend(
            caller = defaultCaller,
            candidate = ConditionalPasswordCandidate(account, "gaia-1", true, System.currentTimeMillis()),
            createdJson = """{"id":"e2e-cred","type":"public-key"}""",
        )
        val eventsService = Robolectric.buildService(TestGcpmEventsService::class.java).create().get()
        eventsService.injectedBackend = fakeBackend

        val gcpmEventsComponent = ComponentName(
            "com.google.android.gms",
            "com.google.android.gms.auth.api.credentials.credman.service.GcpmCredentialProviderEventsService",
        )
        val gcpmProvider = CredentialProviderInfo(
            serviceComponent = ComponentName(
                "com.google.android.gms",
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
        val apiService = IdentityCredentialApiServiceImpl(
            context = app,
            clientPackageName = "com.android.chrome",
            lifecycle = owner.lifecycle,
            conditionalCreateClient = ConditionalCreateClient(
                context = app,
                providerLookup = { gcpmProvider },
                bindServiceFn = { _, intent, conn, _ ->
                    val binder = eventsService.onBind(intent) ?: return@ConditionalCreateClient false
                    conn.onServiceConnected(gcpmEventsComponent, binder)
                    true
                },
                unbindServiceFn = { _, _ -> },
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
            buildRequest(validConditionalJson()),
            ApiMetadata.SKIP,
        )

        assertTrue("Timed out waiting for end-to-end conditional create callback", latch.await(5, TimeUnit.SECONDS))
        assertEquals(CommonStatusCodes.SUCCESS, resultStatus?.statusCode)
        assertNull(resultHandle?.pendingIntent)
        val response = requireNotNull(resultHandle?.createCredentialResponse)
        assertEquals(
            """{"id":"e2e-cred","type":"public-key"}""",
            response.data.getString(ConditionalCreateOperation.BUNDLE_KEY_REGISTRATION_RESPONSE_JSON),
        )
    }

    private fun assertFailure(outcome: ConditionalCreateOutcome, expectedType: String, expectedMessage: String) {
        assertTrue("Expected failure but got $outcome", outcome is ConditionalCreateOutcome.Failure)
        val failure = outcome as ConditionalCreateOutcome.Failure
        assertEquals(expectedType, failure.errorType)
        assertEquals(expectedMessage, failure.errorMessage)
    }

    private fun validConditionalJson(
        authSelectionJson: String? = """{"residentKey":"required","userVerification":"preferred"}""",
    ): String {
        val selectionPart = if (authSelectionJson != null) ""","authenticatorSelection":$authSelectionJson""" else ""
        return """
            {
              "rp": {"id": "ebay.com", "name": "eBay"},
              "user": {"id": "dXNlci0x", "name": "user@example.com", "displayName": "User"},
              "challenge": "Y2hhbGxlbmdlLTEyMzQ",
              "pubKeyCredParams": [{"type": "public-key", "alg": -7}]
              $selectionPart
            }
        """.trimIndent()
    }

    private fun buildRequest(requestJson: String): CreateCredentialRequest = CreateCredentialRequest(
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
        },
        "https://signin.ebay.com",
        requestJson,
        null,
    )

    @Test
    fun androidBackendResolvesSignedChromeOriginAndRejectsForgedBrowserCert() {
        val chromeCert = Signature(
            java.util.Base64.getMimeDecoder().decode(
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
        override val workerDispatcher: CoroutineDispatcher get() = Dispatchers.Unconfined
        override fun createBackend(): ConditionalCreateBackend? = injectedBackend
        override fun isAuthorizedCallerUid(callingUid: Int): Boolean = true
    }

    private class FakeConditionalCreateBackend(
        private val caller: ConditionalCallerContext,
        private val candidate: ConditionalPasswordCandidate?,
        private val deviceSecure: Boolean = true,
        private val vaultReady: Boolean = true,
        private val excludedExists: Boolean = false,
        private val createdJson: String = """{"id":"ok","type":"public-key"}""",
        private val resolveCallerError: Throwable? = null,
        private val rpValidationError: Throwable? = null,
        private val notifyError: Throwable? = null,
    ) : ConditionalCreateBackend {
        var notifyCount = 0
        var lastCutoffMillis: Long = -1L

        override fun resolveCaller(request: CreateCredentialRequest): ConditionalCallerContext {
            resolveCallerError?.let { throw it }
            return caller
        }

        override fun findEligibleAccount(
            caller: ConditionalCallerContext,
            username: String,
            cutoffMillis: Long,
        ): ConditionalPasswordCandidate? {
            lastCutoffMillis = cutoffMillis
            return candidate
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
        ): Boolean = excludedExists

        override fun createSyncedPasskey(
            candidate: ConditionalPasswordCandidate,
            base: PublicKeyCredentialCreationOptions,
            requestOptions: RequestOptions,
            requestJson: String,
            caller: ConditionalCallerContext,
        ): String = createdJson

        override fun notifyPasskeyCreated(
            candidate: ConditionalPasswordCandidate,
            rpId: String,
            caller: ConditionalCallerContext,
        ) {
            notifyError?.let { throw it }
            notifyCount++
        }
    }
}
