/*
 * SPDX-FileCopyrightText: 2026 Cyclon / microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.finsky.installapi

import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.Parcel
import com.android.vending.installer.PackageInstallFailureException
import com.google.android.finsky.splitinstallservice.PackageComponent
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.vending.billing.core.AuthData
import org.microg.vending.billing.core.HttpDownloadException
import org.microg.vending.billing.proto.GoogleApiResponse
import org.microg.vending.billing.proto.Payload
import org.microg.vending.delivery.parseHexAndroidId
import org.microg.vending.delivery.proto.ResolveWebApkResponse
import org.robolectric.RobolectricTestRunner
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
class PlayInstallServiceTest {

    private val validWebApkPkg = "org.chromium.webapk.a1b2c3d4e5f6"
    private val sampleAuth = ResolvedPlayAuth(
        authData = AuthData(email = "user@example.com", authToken = "tok-1", gsfId = "387a1b2c3d4e5f60"),
        isAnonymous = false,
    )

    private fun validParams(): Bundle = Bundle().apply {
        putInt(PARAM_VERSION_NUMBER, 1)
        putString(PARAM_TITLE, "SAS")
        putParcelable(PARAM_NOTIFICATION_INTENT, Intent(Intent.ACTION_VIEW))
        putString(PARAM_WAM_TOKEN, "wam-token-abc+123/456=")
    }

    private data class BroadcastEvent(
        val callingPackage: String,
        val packageName: String,
        val event: Int,
        val errorCode: Int?,
    )

    private fun newCoordinator(
        acquireAuth: suspend (Boolean) -> ResolvedPlayAuth? = { sampleAuth },
        acquireAnonymousAuth: suspend (Boolean) -> ResolvedPlayAuth? = { null },
        invalidateAuth: suspend (ResolvedPlayAuth) -> Unit = {},
        resolveWebApk: suspend (String, String, AuthData) -> ResolveWebApkResponse? = { _, _, _ ->
            ResolveWebApkResponse(deliveryToken = "dtok-xyz+1=", status = RESOLVE_WEBAPK_STATUS_OK)
        },
        fetchDownloadUrls: suspend (String, Long, String, AuthData) -> List<PackageComponent> = { pkg, _, _, _ ->
            listOf(PackageComponent(pkg, "base", "https://play.example.test/webapk.apk", 204800L))
        },
        isPackageInstalled: (String) -> Boolean = { false },
        installFromNetwork: suspend (String, List<PackageComponent>, Boolean, () -> Unit) -> Unit = { _, _, _, onCommitting ->
            onCommitting()
        },
        broadcasts: MutableList<BroadcastEvent> = mutableListOf(),
        asyncTasks: MutableList<suspend () -> Unit> = mutableListOf(),
    ): WebApkInstallCoordinator = WebApkInstallCoordinator(
        acquireAuth = acquireAuth,
        acquireAnonymousAuth = acquireAnonymousAuth,
        invalidateAuth = invalidateAuth,
        resolveWebApk = resolveWebApk,
        fetchDownloadUrls = fetchDownloadUrls,
        isPackageInstalled = isPackageInstalled,
        installFromNetwork = installFromNetwork,
        sendStatusBroadcast = { caller, pkg, event, err ->
            broadcasts.add(BroadcastEvent(caller, pkg, event, err))
        },
        launchAsync = { block -> asyncTasks.add(block) },
    )

    @Test
    fun resolveWebApkResponseProtoUsesPayloadField98AndStatus1() {
        val response = GoogleApiResponse(
            payload = Payload(
                resolveWebApkResponse = ResolveWebApkResponse(
                    deliveryToken = "dtok-sample+1/2=",
                    status = RESOLVE_WEBAPK_STATUS_OK,
                ),
            ),
        )
        val encoded = GoogleApiResponse.ADAPTER.encode(response)
        val decoded = GoogleApiResponse.ADAPTER.decode(encoded)
        assertEquals("dtok-sample+1/2=", decoded.payload?.resolveWebApkResponse?.deliveryToken)
        assertEquals(1, decoded.payload?.resolveWebApkResponse?.status)

        // Verify exact raw wire format: Payload field 98 -> (98 << 3) | 2 = 786 -> varint [0x92, 0x06]
        val innerPayload = Buffer()
            .writeByte(0x0A).writeByte(4).writeUtf8("dtok") // field 1 string
            .writeByte(0x18).writeByte(1)                   // field 3 varint = 1 (OK)
            .readByteArray()
        val payloadBytes = Buffer()
            .writeByte(0x92).writeByte(0x06)                // field 98 length-delimited
            .writeByte(innerPayload.size).write(innerPayload)
            .readByteArray()
        val wrapperBytes = Buffer()
            .writeByte(0x0A).writeByte(payloadBytes.size).write(payloadBytes)
            .readByteArray()

        val fromRaw = GoogleApiResponse.ADAPTER.decode(wrapperBytes)
        assertEquals("dtok", fromRaw.payload?.resolveWebApkResponse?.deliveryToken)
        assertEquals(RESOLVE_WEBAPK_STATUS_OK, fromRaw.payload?.resolveWebApkResponse?.status)
    }

    @Test
    fun parseHexAndroidIdHandlesUnsigned64BitHex() {
        assertEquals(0L, parseHexAndroidId(""))
        assertEquals(0L, parseHexAndroidId("not-hex"))
        assertEquals(0x123456789abcdef0L, parseHexAndroidId("123456789abcdef0"))
        assertEquals(-0xedcba9876543211L, parseHexAndroidId("f123456789abcdef"))
    }

    @Test
    fun binderRejectsUidMismatchAndUnsupportedMethods() {
        val binder = PlayInstallServiceBinder(
            coordinator = newCoordinator(),
            verifyPackageUid = { _, _ -> false },
        )
        val result = binder.installPackage("com.android.chrome", validWebApkPkg, validParams())
        assertEquals(STATUS_UNAUTHORIZED, result.getInt(KEY_STATUS_CODE))

        assertEquals(STATUS_UNSUPPORTED, binder.uninstallPackage(validWebApkPkg).getInt(KEY_STATUS_CODE))
        assertEquals(STATUS_UNSUPPORTED, binder.cancelInstall(validWebApkPkg).getInt(KEY_STATUS_CODE))

        var receivedCode = -1
        var receivedBundle: Bundle? = null
        val fakeCallback = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                receivedCode = code
                data.enforceInterface("com.google.android.finsky.installapi.IPlayInstallServiceCallback")
                if (data.readInt() != 0) {
                    receivedBundle = Bundle.CREATOR.createFromParcel(data)
                }
                return true
            }
        }
        binder.installPackages("com.android.chrome", mutableListOf(validWebApkPkg), fakeCallback)
        assertEquals(6, receivedCode)
        assertNotNull(receivedBundle)
        assertEquals(STATUS_UNSUPPORTED, receivedBundle?.getBundle(validWebApkPkg)?.getInt(KEY_STATUS_CODE))
    }

    @Test
    fun rejectsDisallowedCallerAndMissingParams() = runBlocking {
        val coordinator = newCoordinator()

        fun assertErrorReason(result: Bundle, expectedReason: String) {
            assertEquals(STATUS_ERROR, result.getInt(KEY_STATUS_CODE))
            assertEquals(expectedReason, result.getBundle(KEY_ERROR)?.getString(KEY_REASON))
        }

        assertErrorReason(coordinator.handleInstallPackage("com.example.other", validWebApkPkg, validParams()), "not_google_signed")
        assertErrorReason(coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, null), "missing_version_number")
        assertErrorReason(
            coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams().apply { remove(PARAM_VERSION_NUMBER) }),
            "missing_version_number",
        )
        assertErrorReason(
            coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams().apply { putInt(PARAM_VERSION_NUMBER, 0) }),
            "missing_version_number",
        )
        assertErrorReason(
            coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams().apply { remove(PARAM_TITLE) }),
            "missing_title",
        )
        assertErrorReason(
            coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams().apply { remove(PARAM_NOTIFICATION_INTENT) }),
            "missing_notification_intent",
        )
        assertErrorReason(
            coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams().apply { remove(PARAM_WAM_TOKEN) }),
            "missing_wam_token",
        )
        assertErrorReason(
            coordinator.handleInstallPackage("com.android.chrome", "", validParams()),
            "missing_package_name",
        )
        assertErrorReason(
            coordinator.handleInstallPackage("com.android.chrome", "com.not.a.webapk", validParams()),
            "unsupported_package",
        )
    }

    @Test
    fun returnsUnknownAccountWhenNoAuthAvailable() = runBlocking {
        val coordinator = newCoordinator(acquireAuth = { null })
        val result = coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams())
        assertEquals(STATUS_ERROR, result.getInt(KEY_STATUS_CODE))
        assertEquals("unknown_account", result.getBundle(KEY_ERROR)?.getString(KEY_REASON))
    }

    @Test
    fun freshInstallResolvesDownloadsInstallsAndBroadcastsLifecycle() = runBlocking {
        val broadcasts = mutableListOf<BroadcastEvent>()
        val asyncTasks = mutableListOf<suspend () -> Unit>()
        var installedPkg: String? = null
        var installedAsUpdate: Boolean? = null
        var resolvedToken: String? = null
        var deliveryTokenUsed: String? = null

        val coordinator = newCoordinator(
            resolveWebApk = { pkg, wamToken, _ ->
                resolvedToken = "$pkg|$wamToken"
                ResolveWebApkResponse(deliveryToken = "dtok-webapk-1", status = RESOLVE_WEBAPK_STATUS_OK)
            },
            fetchDownloadUrls = { pkg, vc, dtok, _ ->
                deliveryTokenUsed = "$pkg|$vc|$dtok"
                listOf(PackageComponent(pkg, "base", "https://cdn.example.test/app.apk", 123456L))
            },
            isPackageInstalled = { false },
            installFromNetwork = { pkg, _, isUpdate, onCommitting ->
                installedPkg = pkg
                installedAsUpdate = isUpdate
                onCommitting()
            },
            broadcasts = broadcasts,
            asyncTasks = asyncTasks,
        )

        val result = coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams())
        assertEquals(STATUS_OK, result.getInt(KEY_STATUS_CODE))
        assertEquals("$validWebApkPkg|wam-token-abc+123/456=", resolvedToken)
        assertEquals(1, asyncTasks.size)

        asyncTasks.single().invoke()

        assertEquals("$validWebApkPkg|1|dtok-webapk-1", deliveryTokenUsed)
        assertEquals(validWebApkPkg, installedPkg)
        assertFalse(installedAsUpdate!!)
        assertEquals(
            listOf(
                PACKAGE_EVENT_PENDING,
                PACKAGE_EVENT_DOWNLOADING,
                PACKAGE_EVENT_INSTALLING,
                PACKAGE_EVENT_INSTALLED,
            ),
            broadcasts.map { it.event },
        )
        assertTrue(broadcasts.all { it.callingPackage == "com.android.chrome" && it.packageName == validWebApkPkg && it.errorCode == null })
    }

    @Test
    fun existingWebApkSetsIsUpdateTrue() = runBlocking {
        val asyncTasks = mutableListOf<suspend () -> Unit>()
        var installedAsUpdate: Boolean? = null

        val coordinator = newCoordinator(
            isPackageInstalled = { true },
            installFromNetwork = { _, _, isUpdate, onCommitting ->
                installedAsUpdate = isUpdate
                onCommitting()
            },
            asyncTasks = asyncTasks,
        )

        val result = coordinator.handleInstallPackage(
            "com.chrome.beta",
            validWebApkPkg,
            validParams().apply { putInt(PARAM_VERSION_NUMBER, 2) },
        )
        assertEquals(STATUS_OK, result.getInt(KEY_STATUS_CODE))
        asyncTasks.single().invoke()
        assertTrue(installedAsUpdate!!)
    }

    @Test
    fun serverResolveErrorReturnsErrorAndSkipsAsyncInstall() = runBlocking {
        val asyncTasks = mutableListOf<suspend () -> Unit>()
        val coordinator = newCoordinator(
            resolveWebApk = { _, _, _ -> ResolveWebApkResponse(deliveryToken = "", status = 2) },
            asyncTasks = asyncTasks,
        )

        val result = coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams())
        assertEquals(STATUS_ERROR, result.getInt(KEY_STATUS_CODE))
        assertEquals("error_resolving_webapk", result.getBundle(KEY_ERROR)?.getString(KEY_REASON))
        assertTrue(asyncTasks.isEmpty())
    }

    @Test
    fun networkExceptionDuringResolveReturnsNetworkError() = runBlocking {
        val coordinator = newCoordinator(
            resolveWebApk = { _, _, _ -> throw IOException("timeout") },
        )

        val result = coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams())
        assertEquals(STATUS_ERROR, result.getInt(KEY_STATUS_CODE))
        assertEquals("network_error", result.getBundle(KEY_ERROR)?.getString(KEY_REASON))
        assertEquals("IOException", result.getBundle(KEY_ERROR)?.getString(KEY_EXCEPTION_TYPE))
    }

    @Test
    fun downloadFailureBroadcastsDownloadErrorWithStatusCode() = runBlocking {
        val broadcasts = mutableListOf<BroadcastEvent>()
        val asyncTasks = mutableListOf<suspend () -> Unit>()
        val coordinator = newCoordinator(
            installFromNetwork = { _, _, _, _ -> throw HttpDownloadException(403, "Download failed with HTTP 403") },
            broadcasts = broadcasts,
            asyncTasks = asyncTasks,
        )

        assertEquals(STATUS_OK, coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams()).getInt(KEY_STATUS_CODE))
        asyncTasks.single().invoke()

        assertEquals(
            listOf(PACKAGE_EVENT_PENDING, PACKAGE_EVENT_DOWNLOADING, PACKAGE_EVENT_DOWNLOAD_ERROR),
            broadcasts.map { it.event },
        )
        assertEquals(403, broadcasts.last().errorCode)
    }

    @Test
    fun emptyDeliveryBroadcastsDownloadError() = runBlocking {
        val broadcasts = mutableListOf<BroadcastEvent>()
        val asyncTasks = mutableListOf<suspend () -> Unit>()
        val coordinator = newCoordinator(
            fetchDownloadUrls = { _, _, _, _ -> emptyList() },
            broadcasts = broadcasts,
            asyncTasks = asyncTasks,
        )

        assertEquals(STATUS_OK, coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams()).getInt(KEY_STATUS_CODE))
        asyncTasks.single().invoke()

        assertEquals(
            listOf(PACKAGE_EVENT_PENDING, PACKAGE_EVENT_DOWNLOADING, PACKAGE_EVENT_DOWNLOAD_ERROR),
            broadcasts.map { it.event },
        )
        assertEquals(-1, broadcasts.last().errorCode)
    }

    @Test
    fun packageInstallerFailureBroadcastsInstallError() = runBlocking {
        val broadcasts = mutableListOf<BroadcastEvent>()
        val asyncTasks = mutableListOf<suspend () -> Unit>()
        val coordinator = newCoordinator(
            installFromNetwork = { _, _, _, onCommitting ->
                onCommitting()
                throw PackageInstallFailureException("INSTALL_FAILED_VERIFICATION_FAILURE")
            },
            broadcasts = broadcasts,
            asyncTasks = asyncTasks,
        )

        assertEquals(STATUS_OK, coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams()).getInt(KEY_STATUS_CODE))
        asyncTasks.single().invoke()

        assertEquals(
            listOf(
                PACKAGE_EVENT_PENDING,
                PACKAGE_EVENT_DOWNLOADING,
                PACKAGE_EVENT_INSTALLING,
                PACKAGE_EVENT_INSTALL_ERROR,
            ),
            broadcasts.map { it.event },
        )
        assertEquals(-1, broadcasts.last().errorCode)
    }

    @Test
    fun buildInstallStatusIntentOnlyIncludesErrorCodeForErrorEvents() {
        val okIntent = buildInstallStatusIntent("com.android.chrome", validWebApkPkg, PACKAGE_EVENT_INSTALLED, 42)
        assertEquals(ACTION_PLAY_INSTALL_STATUS, okIntent.action)
        assertEquals("com.android.chrome", okIntent.`package`)
        assertEquals(validWebApkPkg, okIntent.getStringExtra(EXTRA_PACKAGE_NAME))
        assertEquals(PACKAGE_EVENT_INSTALLED, okIntent.getIntExtra(EXTRA_PACKAGE_EVENT, -1))
        assertFalse(okIntent.hasExtra(EXTRA_ERROR_CODE))

        val errIntent = buildInstallStatusIntent("com.android.chrome", validWebApkPkg, PACKAGE_EVENT_DOWNLOAD_ERROR, 503)
        assertEquals(503, errIntent.getIntExtra(EXTRA_ERROR_CODE, -1))
        assertNull(fillMissingGsfId(sampleAuth.authData, "abcd").dfeCookie.ifEmpty { null })
        assertEquals("abcd", fillMissingGsfId(sampleAuth.authData.copy(gsfId = ""), "abcd").gsfId)
    }

    private suspend fun throwKtorHttpStatus(statusLine: String): Nothing {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val responder = thread(start = true, isDaemon = true) {
                runCatching {
                    server.accept().use { socket ->
                        socket.getOutputStream().write(
                            "HTTP/1.1 $statusLine\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(),
                        )
                        socket.getOutputStream().flush()
                    }
                }
            }
            try {
                org.microg.vending.billing.core.HttpClient().get(
                    url = "http://127.0.0.1:${server.localPort}/fdfe/resolveWebApk",
                    adapter = GoogleApiResponse.ADAPTER,
                    cache = false,
                )
                error("Expected Ktor ResponseException for $statusLine")
            } finally {
                responder.join(2000)
            }
        }
    }

    @Test
    fun resolve401RefreshesTokenAndRetries() = runBlocking {
        val refreshedAuth = sampleAuth.copy(authData = sampleAuth.authData.copy(authToken = "tok-2"))
        val invalidated = mutableListOf<String>()
        val tokensUsed = mutableListOf<String>()
        val asyncTasks = mutableListOf<suspend () -> Unit>()

        val coordinator = newCoordinator(
            acquireAuth = { forceRefresh -> if (forceRefresh) refreshedAuth else sampleAuth },
            invalidateAuth = { auth -> invalidated.add(auth.authData.authToken) },
            resolveWebApk = { _, _, auth ->
                tokensUsed.add(auth.authToken)
                if (auth.authToken == "tok-1") throwKtorHttpStatus("401 Unauthorized")
                ResolveWebApkResponse(deliveryToken = "dtok-refreshed", status = RESOLVE_WEBAPK_STATUS_OK)
            },
            asyncTasks = asyncTasks,
        )

        val result = coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams())
        assertEquals(STATUS_OK, result.getInt(KEY_STATUS_CODE))
        assertEquals(listOf("tok-1"), invalidated)
        assertEquals(listOf("tok-1", "tok-2"), tokensUsed)
        assertEquals(1, asyncTasks.size)
    }

    @Test
    fun signedIn403FallsBackToAnonymousAuthForResolveAndDelivery() = runBlocking {
        val anonAuth = ResolvedPlayAuth(
            authData = AuthData(email = "anon@aurora.test", authToken = "anon-tok", gsfId = "1234abcd"),
            isAnonymous = true,
        )
        val tokensUsedInResolve = mutableListOf<String>()
        var deliveryTokenAuth: String? = null
        val asyncTasks = mutableListOf<suspend () -> Unit>()

        val coordinator = newCoordinator(
            acquireAuth = { sampleAuth },
            acquireAnonymousAuth = { anonAuth },
            resolveWebApk = { _, _, auth ->
                tokensUsedInResolve.add(auth.authToken)
                if (auth.authToken == "tok-1") throwKtorHttpStatus("403 Forbidden")
                ResolveWebApkResponse(deliveryToken = "dtok-anon", status = RESOLVE_WEBAPK_STATUS_OK)
            },
            fetchDownloadUrls = { pkg, _, _, auth ->
                deliveryTokenAuth = auth.authToken
                listOf(PackageComponent(pkg, "base", "https://cdn.example.test/app.apk", 123456L))
            },
            asyncTasks = asyncTasks,
        )

        val result = coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams())
        assertEquals(STATUS_OK, result.getInt(KEY_STATUS_CODE))
        assertEquals(listOf("tok-1", "anon-tok"), tokensUsedInResolve)
        asyncTasks.single().invoke()
        assertEquals("anon-tok", deliveryTokenAuth)
    }
}
