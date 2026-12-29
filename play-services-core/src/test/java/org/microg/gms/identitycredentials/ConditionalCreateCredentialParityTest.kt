/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.identitycredentials

import android.Manifest
import android.app.ActivityManager
import android.app.Application
import android.app.KeyguardManager
import android.app.PendingIntent
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.PowerManager
import android.provider.Settings
import android.util.Xml
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.identitycredentials.CallingAppInfoParcelable
import com.google.android.gms.identitycredentials.CreateCredentialHandle
import com.google.android.gms.identitycredentials.CreateCredentialRequest
import com.google.android.gms.identitycredentials.CreateCredentialResponse
import com.google.android.gms.identitycredentials.internal.IIdentityCredentialCallbacks
import com.google.android.gms.identitycredentials.provider.ICreateCredentialCallbacks
import com.google.android.gms.identitycredentials.provider.ICredentialProviderService
import com.google.android.gms.identitycredentials.provider.ISignalCredentialStateCallbacks
import com.google.android.gms.identitycredentials.SignalCredentialStateRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.common.GmsService
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowLooper
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class ConditionalCreateCredentialParityTest {
    private lateinit var app: Application
    private lateinit var lifecycleOwner: TestLifecycleOwner

    private val chromePkg = "com.android.chrome"
    private val thirdPartyService = ComponentName("com.example.vault", "com.example.vault.CredProvider")
    private val thirdPartyEvents = ComponentName("com.example.vault", "com.example.vault.EventsService")

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        lifecycleOwner = TestLifecycleOwner()
        installSignedPackage(chromePkg)
    }

    @Test
    fun conditionalCreateFailsWithNoPrimaryProviderWhenUnset() {
        Settings.Secure.putString(app.contentResolver, CredentialProviderDiscovery.SETTING_CREDENTIAL_SERVICE_PRIMARY, null)
        val service = createService(providerLookup = { null })
        val result = invokeCreate(service, buildConditionalRequest())

        assertEquals(CommonStatusCodes.INTERNAL_ERROR, result.status.statusCode)
        assertEquals("No primary provider found", result.status.statusMessage)
        assertNull(result.handle)
    }

    @Test
    fun conditionalCreateFailsWhenPrimaryProviderLacksEventsService() {
        val providerWithoutEvents = CredentialProviderInfo(
            serviceComponent = thirdPartyService,
            capabilities = listOf(CredentialProviderDiscovery.TYPE_PUBLIC_KEY_CREDENTIAL),
            eventsServiceComponent = null,
            deviceSetupServiceComponent = null,
            isPrimary = true,
        )
        val service = createService(providerLookup = { providerWithoutEvents })
        val result = invokeCreate(service, buildConditionalRequest())

        assertEquals(CommonStatusCodes.INTERNAL_ERROR, result.status.statusCode)
        assertEquals("Provider is not valid", result.status.statusMessage)
        assertNull(result.handle)
    }

    @Test
    fun conditionalCreateFailsWhenPrimaryProviderLacksPasskeyCapability() {
        val passwordOnlyProvider = CredentialProviderInfo(
            serviceComponent = thirdPartyService,
            capabilities = listOf(CredentialProviderDiscovery.TYPE_PASSWORD_CREDENTIAL),
            eventsServiceComponent = thirdPartyEvents,
            deviceSetupServiceComponent = null,
            isPrimary = true,
        )
        val service = createService(providerLookup = { passwordOnlyProvider })
        val result = invokeCreate(service, buildConditionalRequest())

        assertEquals(CommonStatusCodes.INTERNAL_ERROR, result.status.statusCode)
        assertEquals("Provider is not valid", result.status.statusMessage)
        assertNull(result.handle)
    }

    @Test
    fun conditionalCreateFailsForUnsupportedCredentialType() {
        val service = createService(providerLookup = { validProvider() })
        val req = CreateCredentialRequest(
            CredentialProviderDiscovery.TYPE_PASSWORD_CREDENTIAL,
            Bundle(),
            Bundle().apply { putBoolean(CredentialProviderDiscovery.KEY_IS_CONDITIONAL_REQUEST, true) },
            "https://signin.ebay.com",
            "{}",
            null,
        )
        val result = invokeCreate(service, req)

        assertEquals(CommonStatusCodes.INTERNAL_ERROR, result.status.statusCode)
        assertEquals("Unsupported credential type or version", result.status.statusMessage)
        assertNull(result.handle)
    }

    @Test
    fun conditionalCreateShortKeyAlsoTriggersConditionalFlow() {
        val service = createService(providerLookup = { null })
        val req = CreateCredentialRequest(
            CredentialProviderDiscovery.TYPE_PUBLIC_KEY_CREDENTIAL,
            Bundle(),
            Bundle().apply { putBoolean(CredentialProviderDiscovery.KEY_IS_CONDITIONAL_REQUEST_SHORT, true) },
            "https://signin.ebay.com",
            "{}",
            null,
        )
        val result = invokeCreate(service, req)

        assertEquals(CommonStatusCodes.INTERNAL_ERROR, result.status.statusCode)
        assertEquals("No primary provider found", result.status.statusMessage)
        assertNull(result.handle)
    }

    @Test
    fun conditionalCreateBlockedWithApiNotConnectedWhenCallerNotInForeground() {
        shadowOf(app).grantPermissions("android.permission.REAL_GET_TASKS")
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(am).setTasks(listOf(runningTask("com.other.app")))

        val service = createService(providerLookup = { validProvider() })
        val result = invokeCreate(service, buildConditionalRequest())

        assertEquals(CommonStatusCodes.API_NOT_CONNECTED, result.status.statusCode)
        assertNull(result.handle)
    }

    @Test
    fun conditionalCreateProceedsWhenCallerMatchesTopRunningTask() {
        shadowOf(app).grantPermissions("android.permission.REAL_GET_TASKS")
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(am).setTasks(listOf(runningTask(chromePkg)))

        val service = createService(providerLookup = { null })
        val result = invokeCreate(service, buildConditionalRequest())

        assertEquals(CommonStatusCodes.INTERNAL_ERROR, result.status.statusCode)
        assertEquals("No primary provider found", result.status.statusMessage)
    }

    @Test
    fun conditionalCreateForegroundEnforcementUnderShippingPermissionsWithoutRealGetTasks() {
        // Without REAL_GET_TASKS or PACKAGE_USAGE_STATS (shipping microG permission state):
        // 1. Non-interactive screen blocks conditional create.
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        shadowOf(pm).setIsInteractive(false)
        val screenOff = invokeCreate(createService(providerLookup = { validProvider() }), buildConditionalRequest())
        assertEquals(CommonStatusCodes.API_NOT_CONNECTED, screenOff.status.statusCode)
        assertNull(screenOff.handle)
        shadowOf(pm).setIsInteractive(true)

        // 1b. Locked keyguard blocks conditional create.
        val km = app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        shadowOf(km).setKeyguardLocked(true)
        val keyguardLocked = invokeCreate(createService(providerLookup = { validProvider() }), buildConditionalRequest())
        assertEquals(CommonStatusCodes.API_NOT_CONNECTED, keyguardLocked.status.statusCode)
        assertNull(keyguardLocked.handle)
        shadowOf(km).setKeyguardLocked(false)

        // 2. When ActivityManager exposes caller process as background, block with API_NOT_CONNECTED.
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(am).setProcesses(
            listOf(
                ActivityManager.RunningAppProcessInfo().apply {
                    processName = chromePkg
                    pkgList = arrayOf(chromePkg)
                    importance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED
                },
            ),
        )
        val bgProcess = invokeCreate(createService(providerLookup = { validProvider() }), buildConditionalRequest())
        assertEquals(CommonStatusCodes.API_NOT_CONNECTED, bgProcess.status.statusCode)
        assertNull(bgProcess.handle)

        // 3. When caller process is foreground, proceed.
        shadowOf(am).setProcesses(
            listOf(
                ActivityManager.RunningAppProcessInfo().apply {
                    processName = chromePkg
                    pkgList = arrayOf(chromePkg)
                    importance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
                },
            ),
        )
        val fgProcess = invokeCreate(createService(providerLookup = { null }), buildConditionalRequest())
        assertEquals(CommonStatusCodes.INTERNAL_ERROR, fgProcess.status.statusCode)
        assertEquals("No primary provider found", fgProcess.status.statusMessage)

        // 4. When Android hides other UIDs (only GMS visible in runningAppProcesses), fall open so Chrome works.
        shadowOf(am).setProcesses(
            listOf(
                ActivityManager.RunningAppProcessInfo().apply {
                    processName = app.packageName
                    pkgList = arrayOf(app.packageName)
                    importance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE
                },
            ),
        )
        val hiddenOtherUids = invokeCreate(createService(providerLookup = { null }), buildConditionalRequest())
        assertEquals(CommonStatusCodes.INTERNAL_ERROR, hiddenOtherUids.status.statusCode)
        assertEquals("No primary provider found", hiddenOtherUids.status.statusMessage)
    }

    @Test
    fun conditionalCreateUsesUsageStatsForegroundEventsWhenGranted() {
        shadowOf(app).grantPermissions(Manifest.permission.PACKAGE_USAGE_STATS)
        val usage = app.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val now = System.currentTimeMillis()

        // Chrome resumed most recently -> allowed.
        shadowOf(usage).addEvent(chromePkg, now - 1_000L, UsageEvents.Event.ACTIVITY_RESUMED)
        val allowed = invokeCreate(createService(providerLookup = { null }), buildConditionalRequest())
        assertEquals(CommonStatusCodes.INTERNAL_ERROR, allowed.status.statusCode)
        assertEquals("No primary provider found", allowed.status.statusMessage)

        // Another app resumed after Chrome -> blocked with API_NOT_CONNECTED.
        shadowOf(usage).addEvent("com.other.app", now - 500L, UsageEvents.Event.ACTIVITY_RESUMED)
        val blocked = invokeCreate(createService(providerLookup = { validProvider() }), buildConditionalRequest())
        assertEquals(CommonStatusCodes.API_NOT_CONNECTED, blocked.status.statusCode)
        assertNull(blocked.handle)
    }

    @Test
    fun conditionalCreateClientPropagatesDeadlineOnlyToInternalEventsService() {
        var thirdPartyCaptured: CreateCredentialRequest? = null
        val fakeBinder = object : ICredentialProviderService.Stub() {
            override fun onCreateCredentialRequest(
                request: CreateCredentialRequest,
                callingAppInfo: CallingAppInfoParcelable,
                callback: ICreateCredentialCallbacks,
            ) {
                thirdPartyCaptured = request
                callback.onFailure("err", "stop")
            }
            override fun onSignalCredentialStateRequest(
                request: SignalCredentialStateRequest?,
                callingAppInfo: CallingAppInfoParcelable?,
                callback: ISignalCredentialStateCallbacks?,
            ) = Unit
        }
        invokeCreate(
            createService(
                providerLookup = { validProvider() },
                bindServiceFn = { _, _, conn, _ -> conn.onServiceConnected(thirdPartyEvents, fakeBinder); true },
                timeoutMs = 5_000L,
            ),
            buildConditionalRequest(),
        )
        assertEquals(
            -1L,
            requireNotNull(thirdPartyCaptured).candidateQueryData.getLong(
                CredentialProviderDiscovery.EXTRA_CONDITIONAL_CREATE_DEADLINE_ELAPSED_MS,
                -1L,
            ),
        )

        var internalCaptured: CreateCredentialRequest? = null
        val internalEvents = ComponentName(app.packageName, "com.google.android.gms.auth.api.credentials.credman.service.GcpmCredentialProviderEventsService")
        val internalProvider = CredentialProviderInfo(
            serviceComponent = ComponentName(app.packageName, "com.google.android.gms.auth.api.credentials.credman.service.PasswordAndPasskeyService"),
            capabilities = listOf(CredentialProviderDiscovery.TYPE_PUBLIC_KEY_CREDENTIAL),
            eventsServiceComponent = internalEvents,
            deviceSetupServiceComponent = null,
            isPrimary = true,
        )
        val internalBinder = object : ICredentialProviderService.Stub() {
            override fun onCreateCredentialRequest(
                request: CreateCredentialRequest,
                callingAppInfo: CallingAppInfoParcelable,
                callback: ICreateCredentialCallbacks,
            ) {
                internalCaptured = request
                callback.onFailure("err", "stop")
            }
            override fun onSignalCredentialStateRequest(
                request: SignalCredentialStateRequest?,
                callingAppInfo: CallingAppInfoParcelable?,
                callback: ISignalCredentialStateCallbacks?,
            ) = Unit
        }
        val service = IdentityCredentialApiServiceImpl(
            context = app,
            clientPackageName = chromePkg,
            lifecycle = lifecycleOwner.lifecycle,
            conditionalCreateClient = ConditionalCreateClient(
                context = app,
                providerLookup = { internalProvider },
                bindServiceFn = { _, _, conn, _ -> conn.onServiceConnected(internalEvents, internalBinder); true },
                unbindServiceFn = { _, _ -> },
                timeoutMs = 5_000L,
                elapsedRealtimeFn = { 10_000L },
            ),
        )
        invokeCreate(service, buildConditionalRequest())
        assertEquals(
            15_000L,
            requireNotNull(internalCaptured).candidateQueryData.getLong(
                CredentialProviderDiscovery.EXTRA_CONDITIONAL_CREATE_DEADLINE_ELAPSED_MS,
                -1L,
            ),
        )
    }

    @Test
    fun conditionalCreateReturnsInlineResponseAndNullPendingIntentOnSuccessV2() {
        var capturedIntent: Intent? = null
        var capturedFlags = -1
        var capturedRequest: CreateCredentialRequest? = null
        var capturedCallingApp: CallingAppInfoParcelable? = null
        val unbindCount = AtomicInteger(0)

        val fakeEventsBinder = object : ICredentialProviderService.Stub() {
            override fun onCreateCredentialRequest(
                request: CreateCredentialRequest,
                callingAppInfo: CallingAppInfoParcelable,
                callback: ICreateCredentialCallbacks,
            ) {
                capturedRequest = request
                capturedCallingApp = callingAppInfo
                val response = CreateCredentialResponse(
                    CredentialProviderDiscovery.TYPE_PUBLIC_KEY_CREDENTIAL,
                    Bundle().apply {
                        putString(
                            "androidx.credentials.BUNDLE_KEY_REGISTRATION_RESPONSE_JSON",
                            """{"id":"cred-1","type":"public-key"}""",
                        )
                    },
                )
                val pi = PendingIntent.getService(app, 0, Intent(), PendingIntent.FLAG_IMMUTABLE)
                callback.onSuccessV2(response, pi)
            }

            override fun onSignalCredentialStateRequest(
                request: SignalCredentialStateRequest?,
                callingAppInfo: CallingAppInfoParcelable?,
                callback: ISignalCredentialStateCallbacks?,
            ) = Unit
        }

        val service = createService(
            providerLookup = { validProvider() },
            bindServiceFn = { _, intent, conn, flags ->
                capturedIntent = intent
                capturedFlags = flags
                conn.onServiceConnected(thirdPartyEvents, fakeEventsBinder)
                true
            },
            unbindServiceFn = { _, _ -> unbindCount.incrementAndGet() },
        )

        val result = invokeCreate(service, buildConditionalRequest())

        assertEquals(Status.SUCCESS.statusCode, result.status.statusCode)
        assertNotNull(result.handle)
        assertNull("Conditional create handle must not carry a chooser PendingIntent", result.handle!!.pendingIntent)
        val response = requireNotNull(result.handle!!.createCredentialResponse)
        assertEquals(CredentialProviderDiscovery.TYPE_PUBLIC_KEY_CREDENTIAL, response.type)
        assertEquals(
            """{"id":"cred-1","type":"public-key"}""",
            response.data.getString("androidx.credentials.BUNDLE_KEY_REGISTRATION_RESPONSE_JSON"),
        )
        assertEquals(1, unbindCount.get())

        val intent = requireNotNull(capturedIntent)
        assertEquals(thirdPartyEvents, intent.component)
        assertEquals(CredentialProviderDiscovery.EVENTS_SERVICE_ACTION, intent.action)
        assertEquals(
            CredentialProviderDiscovery.EVENTS_SERVICE_PROVIDER_VALUE,
            intent.getStringExtra(CredentialProviderDiscovery.EVENTS_SERVICE_PROVIDER_KEY),
        )
        assertEquals(Context.BIND_AUTO_CREATE or Context.BIND_ABOVE_CLIENT, capturedFlags)

        val callingBundle = requireNotNull(
            capturedRequest!!.candidateQueryData.getBundle(CredentialProviderDiscovery.EXTRA_CALLING_APP_INFO),
        )
        assertEquals(chromePkg, callingBundle.getString(CredentialProviderDiscovery.EXTRA_CREDENTIAL_REQUEST_PACKAGE_NAME))
        assertEquals("https://signin.ebay.com", callingBundle.getString(CredentialProviderDiscovery.EXTRA_CREDENTIAL_REQUEST_ORIGIN))
        assertEquals(chromePkg, capturedCallingApp!!.packageName)
        assertEquals("https://signin.ebay.com", capturedCallingApp!!.origin)
        assertTrue(capturedCallingApp!!.packageCertificates.isNotEmpty())
    }

    @Test
    fun conditionalCreatePropagatesProviderFailureMessageAndUnbinds() {
        val unbindCount = AtomicInteger(0)
        val fakeEventsBinder = object : ICredentialProviderService.Stub() {
            override fun onCreateCredentialRequest(
                request: CreateCredentialRequest,
                callingAppInfo: CallingAppInfoParcelable,
                callback: ICreateCredentialCallbacks,
            ) {
                callback.onFailure(
                    "android.credentials.CreateCredentialException.TYPE_UNKNOWN",
                    "Conditions are not met to create a passkey.",
                )
            }

            override fun onSignalCredentialStateRequest(
                request: SignalCredentialStateRequest?,
                callingAppInfo: CallingAppInfoParcelable?,
                callback: ISignalCredentialStateCallbacks?,
            ) = Unit
        }

        val service = createService(
            providerLookup = { validProvider() },
            bindServiceFn = { _, _, conn, _ ->
                conn.onServiceConnected(thirdPartyEvents, fakeEventsBinder)
                true
            },
            unbindServiceFn = { _, _ -> unbindCount.incrementAndGet() },
        )

        val result = invokeCreate(service, buildConditionalRequest())
        assertEquals(CommonStatusCodes.INTERNAL_ERROR, result.status.statusCode)
        assertEquals("Conditions are not met to create a passkey.", result.status.statusMessage)
        assertNull(result.handle)
        assertEquals(1, unbindCount.get())
    }

    @Test
    fun conditionalCreateRejectsDeprecatedV1OnSuccessCallbackWithOrWithoutPayload() {
        val fakeEventsBinder = object : ICredentialProviderService.Stub() {
            override fun onCreateCredentialRequest(
                request: CreateCredentialRequest,
                callingAppInfo: CallingAppInfoParcelable,
                callback: ICreateCredentialCallbacks,
            ) {
                val data = Parcel.obtain()
                val reply = Parcel.obtain()
                try {
                    data.writeInterfaceToken("com.google.android.gms.identitycredentials.provider.ICreateCredentialCallbacks")
                    data.writeInt(1)
                    CreateCredentialResponse(
                        CredentialProviderDiscovery.TYPE_PUBLIC_KEY_CREDENTIAL,
                        Bundle(),
                    ).writeToParcel(data, 0)
                    callback.asBinder().transact(IBinder.FIRST_CALL_TRANSACTION, data, reply, 0)
                    reply.readException()
                } finally {
                    data.recycle()
                    reply.recycle()
                }
            }

            override fun onSignalCredentialStateRequest(
                request: SignalCredentialStateRequest?,
                callingAppInfo: CallingAppInfoParcelable?,
                callback: ISignalCredentialStateCallbacks?,
            ) = Unit
        }

        val service = createService(
            providerLookup = { validProvider() },
            bindServiceFn = { _, _, conn, _ ->
                conn.onServiceConnected(thirdPartyEvents, fakeEventsBinder)
                true
            },
        )
        val result = invokeCreate(service, buildConditionalRequest())
        assertEquals(CommonStatusCodes.INTERNAL_ERROR, result.status.statusCode)
        assertEquals("onSuccess is not supported for v1", result.status.statusMessage)
        assertNull(result.handle)
    }

    @Test
    fun conditionalCreateRejectsNullResponseOrNullPendingIntentInOnSuccessV2() {
        val nullResponseBinder = object : ICredentialProviderService.Stub() {
            override fun onCreateCredentialRequest(
                request: CreateCredentialRequest,
                callingAppInfo: CallingAppInfoParcelable,
                callback: ICreateCredentialCallbacks,
            ) {
                val pi = PendingIntent.getService(app, 0, Intent(), PendingIntent.FLAG_IMMUTABLE)
                callback.onSuccessV2(null, pi)
            }

            override fun onSignalCredentialStateRequest(
                request: SignalCredentialStateRequest?,
                callingAppInfo: CallingAppInfoParcelable?,
                callback: ISignalCredentialStateCallbacks?,
            ) = Unit
        }
        val nullPendingIntentBinder = object : ICredentialProviderService.Stub() {
            override fun onCreateCredentialRequest(
                request: CreateCredentialRequest,
                callingAppInfo: CallingAppInfoParcelable,
                callback: ICreateCredentialCallbacks,
            ) {
                callback.onSuccessV2(
                    CreateCredentialResponse(CredentialProviderDiscovery.TYPE_PUBLIC_KEY_CREDENTIAL, Bundle()),
                    null,
                )
            }

            override fun onSignalCredentialStateRequest(
                request: SignalCredentialStateRequest?,
                callingAppInfo: CallingAppInfoParcelable?,
                callback: ISignalCredentialStateCallbacks?,
            ) = Unit
        }

        for (binder in listOf(nullResponseBinder, nullPendingIntentBinder)) {
            val service = createService(
                providerLookup = { validProvider() },
                bindServiceFn = { _, _, conn, _ ->
                    conn.onServiceConnected(thirdPartyEvents, binder)
                    true
                },
            )
            val result = invokeCreate(service, buildConditionalRequest())
            assertEquals(CommonStatusCodes.INTERNAL_ERROR, result.status.statusCode)
            assertEquals("CreateCredentialResponse is null", result.status.statusMessage)
            assertNull(result.handle)
        }
    }

    @Test
    fun conditionalCreateFailsCleanlyWhenBindFailsOrServiceDisconnects() {
        val unbindOnFalse = AtomicInteger(0)
        val failedBind = createService(
            providerLookup = { validProvider() },
            bindServiceFn = { _, _, _, _ -> false },
            unbindServiceFn = { _, _ -> unbindOnFalse.incrementAndGet() },
        )
        val bindResult = invokeCreate(failedBind, buildConditionalRequest())
        assertEquals(CommonStatusCodes.INTERNAL_ERROR, bindResult.status.statusCode)
        assertEquals("Failed to bind to remote service", bindResult.status.statusMessage)
        assertNull(bindResult.handle)
        assertEquals(1, unbindOnFalse.get())

        val unbindOnSecurityException = AtomicInteger(0)
        val securityExceptionBind = createService(
            providerLookup = { validProvider() },
            bindServiceFn = { _, _, _, _ -> throw SecurityException("permission denied") },
            unbindServiceFn = { _, _ -> unbindOnSecurityException.incrementAndGet() },
        )
        val securityResult = invokeCreate(securityExceptionBind, buildConditionalRequest())
        assertEquals(CommonStatusCodes.INTERNAL_ERROR, securityResult.status.statusCode)
        assertEquals("Failed to bind to remote service", securityResult.status.statusMessage)
        assertNull(securityResult.handle)
        assertEquals(1, unbindOnSecurityException.get())

        val unbindOnDisconnect = AtomicInteger(0)
        val disconnected = createService(
            providerLookup = { validProvider() },
            bindServiceFn = { _, _, conn, _ ->
                conn.onServiceDisconnected(thirdPartyEvents)
                true
            },
            unbindServiceFn = { _, _ -> unbindOnDisconnect.incrementAndGet() },
        )
        val disconnectResult = invokeCreate(disconnected, buildConditionalRequest())
        assertEquals(CommonStatusCodes.INTERNAL_ERROR, disconnectResult.status.statusCode)
        assertEquals("Provider service disconnected", disconnectResult.status.statusMessage)
        assertNull(disconnectResult.handle)
        assertEquals(1, unbindOnDisconnect.get())
    }

    @Test
    fun conditionalCreateTimesOutAndUnbindsWhenProviderNeverResponds() {
        val unbindCount = AtomicInteger(0)
        val silentBinder = object : ICredentialProviderService.Stub() {
            override fun onCreateCredentialRequest(
                request: CreateCredentialRequest,
                callingAppInfo: CallingAppInfoParcelable,
                callback: ICreateCredentialCallbacks,
            ) = Unit

            override fun onSignalCredentialStateRequest(
                request: SignalCredentialStateRequest?,
                callingAppInfo: CallingAppInfoParcelable?,
                callback: ISignalCredentialStateCallbacks?,
            ) = Unit
        }
        val service = createService(
            providerLookup = { validProvider() },
            bindServiceFn = { _, _, conn, _ ->
                conn.onServiceConnected(thirdPartyEvents, silentBinder)
                true
            },
            unbindServiceFn = { _, _ -> unbindCount.incrementAndGet() },
            timeoutMs = 50L,
        )
        val capture = CallbackCapture()
        service.createCredential(capture, buildConditionalRequest(), ApiMetadata.SKIP)
        assertNull(capture.result)

        Thread.sleep(100L)
        ShadowLooper.idleMainLooper(200L, TimeUnit.MILLISECONDS)

        val result = requireNotNull(capture.result)
        assertEquals(CommonStatusCodes.INTERNAL_ERROR, result.status.statusCode)
        assertNull(result.handle)
        assertEquals(1, unbindCount.get())
    }

    @Test
    fun digitalCredentialReturnsChooserPendingIntentOnSdk35() {
        val service = createService(providerLookup = { null })
        val req = CreateCredentialRequest(
            CredentialProviderDiscovery.TYPE_DIGITAL_CREDENTIAL,
            Bundle(),
            Bundle(),
            "https://verifier.example",
            "{}",
            null,
        )
        val result = invokeCreate(service, req)

        assertEquals(Status.SUCCESS.statusCode, result.status.statusCode)
        assertNotNull(result.handle?.pendingIntent)
        assertNull(result.handle?.createCredentialResponse)
    }

    @Test
    fun nonConditionalUnsupportedTypeReturnsApiNotConnected() {
        val service = createService(providerLookup = { validProvider() })
        val req = CreateCredentialRequest("com.example.UNSUPPORTED", Bundle(), Bundle(), null, null, null)
        val result = invokeCreate(service, req)

        assertEquals(CommonStatusCodes.API_NOT_CONNECTED, result.status.statusCode)
        assertNull(result.handle)
    }

    @Test
    fun nonConditionalPasskeyReturnsApiNotConnectedOnAndroid14Plus() {
        val service = createService(providerLookup = { validProvider() })
        val req = CreateCredentialRequest(
            CredentialProviderDiscovery.TYPE_PUBLIC_KEY_CREDENTIAL,
            Bundle(),
            Bundle(),
            "https://example.com",
            "{}",
            null,
        )
        val result = invokeCreate(service, req)

        assertEquals(CommonStatusCodes.API_NOT_CONNECTED, result.status.statusCode)
        assertNull(result.handle)
    }

    @Test
    @Config(manifest = Config.NONE, sdk = [33])
    fun nonConditionalPasskeyReturnsChooserPendingIntentOnPreU() {
        val service = createService(providerLookup = { validProvider() })
        val req = CreateCredentialRequest(
            CredentialProviderDiscovery.TYPE_PUBLIC_KEY_CREDENTIAL,
            Bundle(),
            Bundle(),
            "https://example.com",
            "{}",
            null,
        )
        val result = invokeCreate(service, req)

        assertEquals(Status.SUCCESS.statusCode, result.status.statusCode)
        assertNotNull(result.handle?.pendingIntent)
        assertNull(result.handle?.createCredentialResponse)
    }

    @Test
    fun parsesCredentialProviderXmlLikeGms() {
        val xml = """
            <credential-provider xmlns:android="http://schemas.android.com/apk/res/android">
                <capabilities>
                    <capability name="android.credentials.TYPE_PASSWORD_CREDENTIAL"/>
                    <capability name="androidx.credentials.TYPE_PUBLIC_KEY_CREDENTIAL"/>
                </capabilities>
                <events-service class-name="auth.api.credentials.credman.service.GcpmCredentialProviderEventsService"/>
                <device-setup-service class-name="credential.manager.credentialexchange.DeviceSetupCredentialExchangeService"/>
            </credential-provider>
        """.trimIndent()
        val parser: XmlPullParser = Xml.newPullParser()
        parser.setInput(StringReader(xml))

        val parsed = CredentialProviderDiscovery.parseCredentialProviderXml(parser, "com.google.android.gms")
        assertEquals(
            listOf(
                CredentialProviderDiscovery.TYPE_PASSWORD_CREDENTIAL,
                CredentialProviderDiscovery.TYPE_PUBLIC_KEY_CREDENTIAL,
            ),
            parsed.capabilities,
        )
        assertEquals(
            ComponentName(
                "com.google.android.gms",
                "com.google.android.gms.auth.api.credentials.credman.service.GcpmCredentialProviderEventsService",
            ),
            parsed.eventsServiceComponent,
        )
        assertEquals(
            ComponentName(
                "com.google.android.gms",
                "com.google.android.gms.credential.manager.credentialexchange.DeviceSetupCredentialExchangeService",
            ),
            parsed.deviceSetupServiceComponent,
        )
    }

    @Test
    fun resolvesLeadingDotAndFullyQualifiedEventsServiceClassNames() {
        assertEquals(
            ComponentName("com.example.app", "com.example.app.EventsSvc"),
            CredentialProviderDiscovery.resolveSubServiceComponent("com.example.app", ".EventsSvc"),
        )
        assertEquals(
            ComponentName("com.example.app", "com.example.app.sub.EventsSvc"),
            CredentialProviderDiscovery.resolveSubServiceComponent("com.example.app", "com.example.app.sub.EventsSvc"),
        )
    }

    @Test
    fun passkeyProviderXmlAndManifestDeclareGcpmEventsService() {
        val xmlFile = java.io.File("src/main/res/xml/credentials_provider_passkey.xml")
        assertTrue("Expected ${xmlFile.absolutePath} to exist", xmlFile.isFile)
        val parser: XmlPullParser = Xml.newPullParser()
        xmlFile.reader().use { reader ->
            parser.setInput(reader)
            val parsed = CredentialProviderDiscovery.parseCredentialProviderXml(parser, "com.google.android.gms")
            assertEquals(
                listOf(
                    CredentialProviderDiscovery.TYPE_PASSWORD_CREDENTIAL,
                    CredentialProviderDiscovery.TYPE_PUBLIC_KEY_CREDENTIAL,
                ),
                parsed.capabilities,
            )
            assertEquals(
                ComponentName(
                    "com.google.android.gms",
                    "com.google.android.gms.auth.api.credentials.credman.service.GcpmCredentialProviderEventsService",
                ),
                parsed.eventsServiceComponent,
            )
        }

        val manifestFile = java.io.File("src/main/AndroidManifest.xml")
        assertTrue("Expected ${manifestFile.absolutePath} to exist", manifestFile.isFile)
        val manifestText = manifestFile.readText()
        assertTrue(manifestText.contains("com.google.android.gms.auth.api.credentials.credman.service.GcpmCredentialProviderEventsService"))
        assertTrue(manifestText.contains("android.credentials.EVENTS_SERVICE_ACTION"))

        // User flavor uses applicationId "org.microg.gms" while keeping the com.google.android.gms manifest service class.
        val userFlavorEvents = ComponentName(
            "org.microg.gms",
            "com.google.android.gms.auth.api.credentials.credman.service.GcpmCredentialProviderEventsService",
        )
        shadowOf(app.packageManager).addOrUpdateService(
            android.content.pm.ServiceInfo().apply {
                packageName = userFlavorEvents.packageName
                name = userFlavorEvents.className
            },
        )
        xmlFile.reader().use { reader ->
            val userParser: XmlPullParser = Xml.newPullParser()
            userParser.setInput(reader)
            val parsedUser = CredentialProviderDiscovery.parseCredentialProviderXml(
                userParser,
                "org.microg.gms",
                app.packageManager,
            )
            assertEquals(userFlavorEvents, parsedUser.eventsServiceComponent)
        }
    }

    @Test
    fun handleServiceRequestRejectsSpoofedCallingPackageFromAnotherUid() {
        val controller = Robolectric.buildService(IdentityCredentialApiService::class.java).create()
        try {
            val attackerUid = 10999
            shadowOf(app.packageManager).setPackagesForUid(attackerUid, "com.evil.attacker")
            ShadowBinder.setCallingUid(attackerUid)
            var postInitStatus = -1
            var returnedBinder: IBinder? = Binder()
            controller.get().handleServiceRequest(
                object : IGmsCallbacks.Stub() {
                    override fun onPostInitComplete(status: Int, binder: IBinder?, params: Bundle?) {
                        postInitStatus = status
                        returnedBinder = binder
                    }
                    override fun onAccountValidationComplete(status: Int, params: Bundle?) = Unit
                    override fun onPostInitCompleteWithConnectionInfo(status: Int, binder: IBinder?, connection: ConnectionInfo?) {
                        postInitStatus = status
                        returnedBinder = binder
                    }
                },
                GetServiceRequest(352).apply { packageName = chromePkg },
                GmsService.IDENTITY_CREDENTIALS,
            )
            assertEquals(ConnectionResult.DEVELOPER_ERROR, postInitStatus)
            assertNull(returnedBinder)
        } finally {
            ShadowBinder.reset()
            controller.destroy()
        }
    }

    private fun validProvider() = CredentialProviderInfo(
        serviceComponent = thirdPartyService,
        capabilities = listOf(
            CredentialProviderDiscovery.TYPE_PASSWORD_CREDENTIAL,
            CredentialProviderDiscovery.TYPE_PUBLIC_KEY_CREDENTIAL,
        ),
        eventsServiceComponent = thirdPartyEvents,
        deviceSetupServiceComponent = null,
        isPrimary = true,
    )

    private fun buildConditionalRequest(): CreateCredentialRequest = CreateCredentialRequest(
        CredentialProviderDiscovery.TYPE_PUBLIC_KEY_CREDENTIAL,
        Bundle().apply {
            putString(
                "androidx.credentials.BUNDLE_KEY_SUBTYPE",
                "androidx.credentials.BUNDLE_VALUE_SUBTYPE_CREATE_PUBLIC_KEY_CREDENTIAL_REQUEST",
            )
            putString("androidx.credentials.BUNDLE_KEY_REQUEST_JSON", """{"rp":{"id":"ebay.com"}}""")
        },
        Bundle().apply {
            putBoolean(CredentialProviderDiscovery.KEY_IS_CONDITIONAL_REQUEST, true)
        },
        "https://signin.ebay.com",
        """{"rp":{"id":"ebay.com"}}""",
        null,
    )

    private fun createService(
        providerLookup: (Context) -> CredentialProviderInfo?,
        bindServiceFn: (Context, Intent, ServiceConnection, Int) -> Boolean = { _, _, _, _ -> false },
        unbindServiceFn: (Context, ServiceConnection) -> Unit = { _, _ -> },
        timeoutMs: Long = 5_000L,
    ): IdentityCredentialApiServiceImpl = IdentityCredentialApiServiceImpl(
        context = app,
        clientPackageName = chromePkg,
        lifecycle = lifecycleOwner.lifecycle,
        conditionalCreateClient = ConditionalCreateClient(
            context = app,
            providerLookup = providerLookup,
            bindServiceFn = bindServiceFn,
            unbindServiceFn = unbindServiceFn,
            timeoutMs = timeoutMs,
        ),
    )

    private fun invokeCreate(
        service: IdentityCredentialApiServiceImpl,
        request: CreateCredentialRequest,
    ): CreateResult {
        val capture = CallbackCapture()
        service.createCredential(capture, request, ApiMetadata.SKIP)
        return requireNotNull(capture.result) { "Expected onCreateCredential callback to be invoked" }
    }

    @Suppress("DEPRECATION")
    private fun installSignedPackage(packageName: String) {
        val signature = Signature(ByteArray(32) { (it + 1).toByte() })
        val signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(signature)) }
        val info = PackageInfo().apply {
            this.packageName = packageName
            this.signingInfo = signingInfo
            this.signatures = arrayOf(signature)
        }
        shadowOf(app.packageManager).installPackage(info)
    }

    private fun runningTask(packageName: String): ActivityManager.RunningTaskInfo =
        ActivityManager.RunningTaskInfo().apply {
            baseActivity = ComponentName(packageName, "$packageName.MainActivity")
        }

    private data class CreateResult(val status: Status, val handle: CreateCredentialHandle?)

    private class CallbackCapture : IIdentityCredentialCallbacks.Stub() {
        var result: CreateResult? = null
        override fun onCreateCredential(status: Status, handle: CreateCredentialHandle?, apiMetadata: ApiMetadata?) {
            result = CreateResult(status, handle)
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

    private class TestLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        init {
            registry.currentState = Lifecycle.State.RESUMED
        }
        override val lifecycle: Lifecycle get() = registry
    }
}
