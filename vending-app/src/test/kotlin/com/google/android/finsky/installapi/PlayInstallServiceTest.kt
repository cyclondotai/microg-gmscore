/*
 * SPDX-FileCopyrightText: 2026 Cyclon / microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.finsky.installapi

import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Binder
import android.os.Bundle
import android.os.Parcel
import android.os.ResultReceiver
import android.util.Base64
import com.android.vending.buildRequestHeaderBytes
import com.android.vending.buildRequestHeaders
import com.android.vending.installer.PackageInstallFailureException
import com.android.vending.installer.SessionResultReceiver
import com.android.vending.installer.findReusableSession
import com.android.vending.installer.installPackagesInternal
import com.google.android.finsky.splitinstallservice.PackageComponent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import org.microg.vending.proto.RequestHeader
import org.microg.vending.proto.TimestampContainer
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlayInstallServiceTest {

    private val validWebApkPkg = "org.chromium.webapk.a1b2c3d4e5f6"
    private val sampleAuth = ResolvedPlayAuth(
        authData = AuthData(email = "user@example.com", authToken = "tok-1", gsfId = "387a1b2c3d4e5f60"),
        isAnonymous = false,
    )
    private val sampleAnonAuth = ResolvedPlayAuth(
        authData = AuthData(email = "anon@aurora.test", authToken = "anon-tok-1", gsfId = "1234abcd"),
        isAnonymous = true,
    )

    private fun validParams(versionNumber: Int = 1): Bundle = Bundle().apply {
        putInt(PARAM_VERSION_NUMBER, versionNumber)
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

    private fun launchInScope(scope: CoroutineScope, block: suspend () -> Unit): Job =
        scope.launch { block() }

    private class ManualAsyncRunner {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val tasks = mutableListOf<Job>()

        fun launch(block: suspend () -> Unit): Job {
            val job = scope.launch(start = CoroutineStart.LAZY) { block() }
            tasks.add(job)
            return job
        }

        suspend fun runAll() {
            while (tasks.any { !it.isCompleted }) {
                val next = tasks.first { !it.isCompleted }
                next.start()
                next.join()
            }
        }
    }

    private fun newCoordinator(
        verifyGoogleSigned: (String) -> Boolean = { true },
        acquireSignedInAuth: suspend (Boolean) -> ResolvedPlayAuth? = { sampleAuth },
        acquireAnonymousAuth: suspend (Boolean) -> ResolvedPlayAuth? = { null },
        invalidateAuth: suspend (ResolvedPlayAuth) -> Unit = {},
        resolveWebApk: suspend (String, String, AuthData) -> ResolveWebApkResponse? = { _, _, _ ->
            ResolveWebApkResponse(deliveryToken = "dtok-xyz+1=", status = RESOLVE_WEBAPK_STATUS_OK)
        },
        fetchDownloadUrls: suspend (String, Long, String, AuthData) -> List<PackageComponent> = { pkg, _, _, _ ->
            listOf(PackageComponent(pkg, "base", "https://play.example.test/webapk.apk", 204800L))
        },
        installedVersionCode: (String) -> Long? = { null },
        isSessionAlive: (Int) -> Boolean = { false },
        installFromNetwork: suspend (String, List<PackageComponent>, Boolean, (Int) -> Unit, () -> Unit) -> Unit =
            { _, _, _, onCommitted, onCommitting ->
                onCommitting()
                onCommitted(101)
            },
        broadcasts: MutableList<BroadcastEvent> = mutableListOf(),
        runner: ManualAsyncRunner = ManualAsyncRunner(),
        launchAsync: ((suspend () -> Unit) -> Job)? = null,
        store: WebApkInstallQueueStore = InMemoryWebApkInstallQueueStore(),
        onInstallAccepted: () -> Unit = {},
        onInstallFinished: (Boolean) -> Unit = {},
        overallResolveTimeoutMs: Long = WebApkInstallCoordinator.RESOLVE_OVERALL_TIMEOUT_MS,
        clock: () -> Long = { 1_000L },
    ): WebApkInstallCoordinator = WebApkInstallCoordinator(
        verifyGoogleSigned = verifyGoogleSigned,
        acquireSignedInAuth = acquireSignedInAuth,
        acquireAnonymousAuth = acquireAnonymousAuth,
        invalidateAuth = invalidateAuth,
        resolveWebApk = resolveWebApk,
        fetchDownloadUrls = fetchDownloadUrls,
        installedVersionCode = installedVersionCode,
        isSessionAlive = isSessionAlive,
        installFromNetwork = installFromNetwork,
        sendStatusBroadcast = { caller, pkg, event, err ->
            broadcasts.add(BroadcastEvent(caller, pkg, event, err))
        },
        launchAsync = launchAsync ?: { block -> runner.launch(block) },
        store = store,
        onInstallAccepted = onInstallAccepted,
        onInstallFinished = onInstallFinished,
        overallResolveTimeoutMs = overallResolveTimeoutMs,
        clock = clock,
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
    fun parseHexAndroidIdAndRequestHeadersFormatUnsigned64BitHex() {
        assertEquals(0L, parseHexAndroidId(""))
        assertEquals(0L, parseHexAndroidId("not-hex"))
        assertEquals(0x123456789abcdef0L, parseHexAndroidId("123456789abcdef0"))

        val highBitHexes = listOf(
            "8000000000000000",
            "f123456789abcdef",
            "ffffffffffffffff",
        )
        for (hex in highBitHexes) {
            val expectedUnsignedDecimal = java.math.BigInteger(hex, 16).toString()
            val parsed = parseHexAndroidId(hex)
            val headers = buildRequestHeaders(auth = "tok", androidId = parsed)
            assertEquals("Unsigned hex header mismatch for $hex", hex, headers["X-DFE-Device-Id"])

            val requestHeader = RequestHeader.ADAPTER.decode(buildRequestHeaderBytes(parsed))
            val encodedTs = requestHeader.encodedTimestamps!!.string!!
            val gzipped = Base64.decode(encodedTs, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
            val tsBytes = GZIPInputStream(ByteArrayInputStream(gzipped)).use { it.readBytes() }
            val tsContainer = TimestampContainer.ADAPTER.decode(tsBytes)
            assertEquals(
                "Unsigned decimal androidId mismatch for $hex",
                expectedUnsignedDecimal,
                tsContainer.container1Wrapper?.androidId,
            )
        }
    }

    @Test
    fun binderRawParcelTransactionsMatchPlayStoreWireLayout() {
        val descriptor = "com.google.android.finsky.installapi.IPlayInstallService"
        val runner = ManualAsyncRunner()
        var allowUid = false
        val binder = PlayInstallServiceBinder(
            coordinator = newCoordinator(runner = runner),
            verifyPackageUid = { _, _ -> allowUid },
        )

        fun transactSync(code: Int, writeArgs: (Parcel) -> Unit): Bundle {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(descriptor)
                writeArgs(data)
                data.setDataPosition(0)
                assertTrue(binder.onTransact(code, data, reply, 0))
                assertEquals(0, data.dataAvail())
                reply.setDataPosition(0)
                reply.readException()
                assertEquals(1, reply.readInt())
                return Bundle.CREATOR.createFromParcel(reply)
            } finally {
                data.recycle()
                reply.recycle()
            }
        }

        // Transaction 1: UID mismatch -> -1, valid UID -> 0
        val rejected = transactSync(1) { p ->
            p.writeString("com.android.chrome")
            p.writeString(validWebApkPkg)
            p.writeInt(1)
            validParams().writeToParcel(p, 0)
        }
        assertEquals(STATUS_UNAUTHORIZED, rejected.getInt(KEY_STATUS_CODE))

        allowUid = true
        val accepted = transactSync(1) { p ->
            p.writeString("com.android.chrome")
            p.writeString(validWebApkPkg)
            p.writeInt(1)
            validParams().writeToParcel(p, 0)
        }
        assertEquals(STATUS_OK, accepted.getInt(KEY_STATUS_CODE))
        assertEquals(1, runner.tasks.size)

        // Transaction 2: (String, Bundle, ParcelFileDescriptor, ResultReceiver) -> -3
        val tx2 = transactSync(2) { p ->
            p.writeString("com.android.chrome")
            p.writeInt(1)
            Bundle().writeToParcel(p, 0)
            p.writeInt(0) // null ParcelFileDescriptor
            p.writeInt(1)
            ResultReceiver(null).writeToParcel(p, 0)
        }
        assertEquals(STATUS_UNSUPPORTED, tx2.getInt(KEY_STATUS_CODE))

        // Transaction 3: (String, Bundle) -> -3
        val tx3 = transactSync(3) { p ->
            p.writeString(validWebApkPkg)
            p.writeInt(1)
            Bundle().writeToParcel(p, 0)
        }
        assertEquals(STATUS_UNSUPPORTED, tx3.getInt(KEY_STATUS_CODE))

        // Transaction 4 (oneway): (String, List<String>, Bundle, IBinder) -> callback tx 6 with -3 per pkg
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
        val tx4Data = Parcel.obtain()
        try {
            tx4Data.writeInterfaceToken(descriptor)
            tx4Data.writeString("com.android.chrome")
            tx4Data.writeStringList(listOf(validWebApkPkg, "org.chromium.webapk.second"))
            tx4Data.writeInt(1)
            Bundle().apply { putBoolean("sample_option", true) }.writeToParcel(tx4Data, 0)
            tx4Data.writeStrongBinder(fakeCallback)
            tx4Data.setDataPosition(0)
            assertTrue(binder.onTransact(4, tx4Data, null, Binder.FLAG_ONEWAY))
            assertEquals(0, tx4Data.dataAvail())
        } finally {
            tx4Data.recycle()
        }
        assertEquals(6, receivedCode)
        assertNotNull(receivedBundle)
        assertEquals(STATUS_UNSUPPORTED, receivedBundle?.getBundle(validWebApkPkg)?.getInt(KEY_STATUS_CODE))
        assertEquals(STATUS_UNSUPPORTED, receivedBundle?.getBundle("org.chromium.webapk.second")?.getInt(KEY_STATUS_CODE))
    }

    @Test
    fun rejectsDisallowedCallerNonGoogleSignatureAndInvalidParams() = runBlocking {
        var googleSigned = true
        val coordinator = newCoordinator(verifyGoogleSigned = { googleSigned })

        fun assertErrorReason(result: Bundle, expectedReason: String) {
            assertEquals(STATUS_ERROR, result.getInt(KEY_STATUS_CODE))
            assertEquals(expectedReason, result.getBundle(KEY_ERROR)?.getString(KEY_REASON))
        }

        // Non-allowlisted caller -> STATUS_NO_POLICY (-2), matching Play Store
        val nonAllowlisted = coordinator.handleInstallPackage("com.example.other", validWebApkPkg, validParams())
        assertEquals(STATUS_NO_POLICY, nonAllowlisted.getInt(KEY_STATUS_CODE))

        // Allowlisted Chrome name signed by an unrelated certificate -> -4 / not_google_signed
        googleSigned = false
        assertErrorReason(
            coordinator.handleInstallPackage("com.chrome.dev", validWebApkPkg, validParams()),
            "not_google_signed",
        )
        googleSigned = true

        assertErrorReason(coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, null), "missing_version_number")
        assertErrorReason(
            coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams().apply { remove(PARAM_VERSION_NUMBER) }),
            "missing_version_number",
        )
        assertErrorReason(
            coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams(0)),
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
        // Reject query-parameter injection in packageName
        assertErrorReason(
            coordinator.handleInstallPackage("com.android.chrome", "org.chromium.webapk.abc&doc=com.evil", validParams()),
            "unsupported_package",
        )
        assertErrorReason(
            coordinator.handleInstallPackage("com.android.chrome", "org.chromium.webapk.", validParams()),
            "unsupported_package",
        )
    }

    @Test
    fun returnsUnknownAccountWhenNoAuthAvailable() = runBlocking {
        val coordinator = newCoordinator(
            acquireSignedInAuth = { null },
            acquireAnonymousAuth = { null },
        )
        val result = coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams())
        assertEquals(STATUS_ERROR, result.getInt(KEY_STATUS_CODE))
        assertEquals("unknown_account", result.getBundle(KEY_ERROR)?.getString(KEY_REASON))
    }

    @Test
    fun overallResolveTimeoutBoundsHangingAuthLookup() = runBlocking {
        val coordinator = newCoordinator(
            acquireSignedInAuth = {
                delay(60_000L)
                sampleAuth
            },
            overallResolveTimeoutMs = 75L,
        )
        val result = coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams())
        assertEquals(STATUS_ERROR, result.getInt(KEY_STATUS_CODE))
        assertEquals("network_error", result.getBundle(KEY_ERROR)?.getString(KEY_REASON))
        assertEquals("Timeout", result.getBundle(KEY_ERROR)?.getString(KEY_EXCEPTION_TYPE))
    }

    @Test
    fun freshInstallResolvesDownloadsInstallsAndBroadcastsLifecycle() = runBlocking {
        val broadcasts = mutableListOf<BroadcastEvent>()
        val runner = ManualAsyncRunner()
        val store = InMemoryWebApkInstallQueueStore()
        var acceptedCount = 0
        var finishedStoreEmpty: Boolean? = null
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
            installedVersionCode = { null },
            installFromNetwork = { pkg, _, isUpdate, onCommitted, onCommitting ->
                installedPkg = pkg
                installedAsUpdate = isUpdate
                onCommitting()
                onCommitted(55)
            },
            broadcasts = broadcasts,
            runner = runner,
            store = store,
            onInstallAccepted = { acceptedCount++ },
            onInstallFinished = { empty -> finishedStoreEmpty = empty },
        )

        val result = coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams())
        assertEquals(STATUS_OK, result.getInt(KEY_STATUS_CODE))
        assertEquals("$validWebApkPkg|wam-token-abc+123/456=", resolvedToken)
        assertEquals(1, acceptedCount)
        assertEquals(1, store.getAll().size)

        runner.runAll()

        assertEquals("$validWebApkPkg|1|dtok-webapk-1", deliveryTokenUsed)
        assertEquals(validWebApkPkg, installedPkg)
        assertFalse(installedAsUpdate!!)
        assertTrue(store.isEmpty())
        assertEquals(true, finishedStoreEmpty)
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
        val runner = ManualAsyncRunner()
        var installedAsUpdate: Boolean? = null

        val coordinator = newCoordinator(
            installedVersionCode = { 1L },
            installFromNetwork = { _, _, isUpdate, onCommitted, onCommitting ->
                installedAsUpdate = isUpdate
                onCommitting()
                onCommitted(77)
            },
            runner = runner,
        )

        val result = coordinator.handleInstallPackage("com.chrome.beta", validWebApkPkg, validParams(2))
        assertEquals(STATUS_OK, result.getInt(KEY_STATUS_CODE))
        runner.runAll()
        assertTrue(installedAsUpdate!!)
    }

    @Test
    fun serverResolveErrorReturnsErrorAndSkipsAsyncInstall() = runBlocking {
        val runner = ManualAsyncRunner()
        val coordinator = newCoordinator(
            resolveWebApk = { _, _, _ -> ResolveWebApkResponse(deliveryToken = "", status = 2) },
            runner = runner,
        )

        val result = coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams())
        assertEquals(STATUS_ERROR, result.getInt(KEY_STATUS_CODE))
        assertEquals("error_resolving_webapk", result.getBundle(KEY_ERROR)?.getString(KEY_REASON))
        assertTrue(runner.tasks.isEmpty())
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
        val runner = ManualAsyncRunner()
        val coordinator = newCoordinator(
            installFromNetwork = { _, _, _, _, _ -> throw HttpDownloadException(403, "Download failed with HTTP 403") },
            broadcasts = broadcasts,
            runner = runner,
        )

        assertEquals(STATUS_OK, coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams()).getInt(KEY_STATUS_CODE))
        runner.runAll()

        assertEquals(
            listOf(PACKAGE_EVENT_PENDING, PACKAGE_EVENT_DOWNLOADING, PACKAGE_EVENT_DOWNLOAD_ERROR),
            broadcasts.map { it.event },
        )
        assertEquals(403, broadcasts.last().errorCode)
    }

    @Test
    fun emptyDeliveryBroadcastsDownloadError() = runBlocking {
        val broadcasts = mutableListOf<BroadcastEvent>()
        val runner = ManualAsyncRunner()
        val coordinator = newCoordinator(
            fetchDownloadUrls = { _, _, _, _ -> emptyList() },
            broadcasts = broadcasts,
            runner = runner,
        )

        assertEquals(STATUS_OK, coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams()).getInt(KEY_STATUS_CODE))
        runner.runAll()

        assertEquals(
            listOf(PACKAGE_EVENT_PENDING, PACKAGE_EVENT_DOWNLOADING, PACKAGE_EVENT_DOWNLOAD_ERROR),
            broadcasts.map { it.event },
        )
        assertEquals(-1, broadcasts.last().errorCode)
    }

    @Test
    fun packageInstallerFailureBroadcastsInstallError() = runBlocking {
        val broadcasts = mutableListOf<BroadcastEvent>()
        val runner = ManualAsyncRunner()
        val coordinator = newCoordinator(
            installFromNetwork = { _, _, _, _, onCommitting ->
                onCommitting()
                throw PackageInstallFailureException("INSTALL_FAILED_VERIFICATION_FAILURE")
            },
            broadcasts = broadcasts,
            runner = runner,
        )

        assertEquals(STATUS_OK, coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams()).getInt(KEY_STATUS_CODE))
        runner.runAll()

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
    }

    @Test
    fun fillMissingGsfIdFillsOnlyWhenBlank() {
        assertEquals("387a1b2c3d4e5f60", fillMissingGsfId(sampleAuth.authData, "abcd").gsfId)
        assertEquals("abcd", fillMissingGsfId(sampleAuth.authData.copy(gsfId = ""), "abcd").gsfId)
        assertNull(fillMissingGsfId(sampleAuth.authData, "abcd").dfeCookie.ifEmpty { null })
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
    fun resolve401RefreshesSignedInTokenAndRetries() = runBlocking {
        val refreshedAuth = sampleAuth.copy(authData = sampleAuth.authData.copy(authToken = "tok-2"))
        val invalidated = mutableListOf<String>()
        val tokensUsed = mutableListOf<String>()
        val runner = ManualAsyncRunner()

        val coordinator = newCoordinator(
            acquireSignedInAuth = { forceRefresh -> if (forceRefresh) refreshedAuth else sampleAuth },
            invalidateAuth = { auth -> invalidated.add(auth.authData.authToken) },
            resolveWebApk = { _, _, auth ->
                tokensUsed.add(auth.authToken)
                if (auth.authToken == "tok-1") throwKtorHttpStatus("401 Unauthorized")
                ResolveWebApkResponse(deliveryToken = "dtok-refreshed", status = RESOLVE_WEBAPK_STATUS_OK)
            },
            runner = runner,
        )

        val result = coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams())
        assertEquals(STATUS_OK, result.getInt(KEY_STATUS_CODE))
        assertEquals(listOf("tok-1"), invalidated)
        assertEquals(listOf("tok-1", "tok-2"), tokensUsed)
        assertEquals(1, runner.tasks.size)
    }

    @Test
    fun resolveSignedIn401TwiceFallsBackToAnonymousAuth() = runBlocking {
        val refreshedSignedIn = sampleAuth.copy(authData = sampleAuth.authData.copy(authToken = "tok-2"))
        val tokensUsed = mutableListOf<String>()
        val runner = ManualAsyncRunner()

        val coordinator = newCoordinator(
            acquireSignedInAuth = { forceRefresh -> if (forceRefresh) refreshedSignedIn else sampleAuth },
            acquireAnonymousAuth = { sampleAnonAuth },
            resolveWebApk = { _, _, auth ->
                tokensUsed.add(auth.authToken)
                if (auth.authToken.startsWith("tok-")) throwKtorHttpStatus("401 Unauthorized")
                ResolveWebApkResponse(deliveryToken = "dtok-anon", status = RESOLVE_WEBAPK_STATUS_OK)
            },
            runner = runner,
        )

        val result = coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams())
        assertEquals(STATUS_OK, result.getInt(KEY_STATUS_CODE))
        assertEquals(listOf("tok-1", "tok-2", "anon-tok-1"), tokensUsed)
    }

    @Test
    fun signedIn403FallsBackToAnonymousAndRefreshesExpiredAnonymousOn401() = runBlocking {
        val freshAnon = sampleAnonAuth.copy(authData = sampleAnonAuth.authData.copy(authToken = "anon-tok-2"))
        val invalidated = mutableListOf<String>()
        val tokensUsedInResolve = mutableListOf<String>()
        var deliveryTokenAuth: String? = null
        val runner = ManualAsyncRunner()

        val coordinator = newCoordinator(
            acquireSignedInAuth = { sampleAuth },
            acquireAnonymousAuth = { forceRefresh -> if (forceRefresh) freshAnon else sampleAnonAuth },
            invalidateAuth = { auth -> invalidated.add(auth.authData.authToken) },
            resolveWebApk = { _, _, auth ->
                tokensUsedInResolve.add(auth.authToken)
                when (auth.authToken) {
                    "tok-1" -> throwKtorHttpStatus("403 Forbidden")
                    "anon-tok-1" -> throwKtorHttpStatus("401 Unauthorized")
                    else -> ResolveWebApkResponse(deliveryToken = "dtok-anon-2", status = RESOLVE_WEBAPK_STATUS_OK)
                }
            },
            fetchDownloadUrls = { pkg, _, _, auth ->
                deliveryTokenAuth = auth.authToken
                listOf(PackageComponent(pkg, "base", "https://cdn.example.test/app.apk", 123456L))
            },
            runner = runner,
        )

        val result = coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams())
        assertEquals(STATUS_OK, result.getInt(KEY_STATUS_CODE))
        assertEquals(listOf("anon-tok-1"), invalidated)
        assertEquals(listOf("tok-1", "anon-tok-1", "anon-tok-2"), tokensUsedInResolve)
        runner.runAll()
        assertEquals("anon-tok-2", deliveryTokenAuth)
    }

    @Test
    fun delivery401OnAnonymousRefreshesAnonymousWithoutSwitchingToSignedIn() = runBlocking {
        val freshAnon = sampleAnonAuth.copy(authData = sampleAnonAuth.authData.copy(authToken = "anon-tok-2"))
        val invalidated = mutableListOf<String>()
        val deliveryTokens = mutableListOf<String>()
        var signedInLookupsAfterResolve = 0
        var resolveCompleted = false
        val runner = ManualAsyncRunner()

        val coordinator = newCoordinator(
            acquireSignedInAuth = {
                if (resolveCompleted) signedInLookupsAfterResolve++
                sampleAuth
            },
            acquireAnonymousAuth = { forceRefresh -> if (forceRefresh) freshAnon else sampleAnonAuth },
            invalidateAuth = { auth -> invalidated.add(auth.authData.authToken) },
            resolveWebApk = { _, _, auth ->
                if (auth.authToken == "tok-1") throwKtorHttpStatus("403 Forbidden")
                resolveCompleted = true
                ResolveWebApkResponse(deliveryToken = "dtok-anon", status = RESOLVE_WEBAPK_STATUS_OK)
            },
            fetchDownloadUrls = { pkg, _, _, auth ->
                deliveryTokens.add(auth.authToken)
                if (auth.authToken == "anon-tok-1") throwKtorHttpStatus("401 Unauthorized")
                listOf(PackageComponent(pkg, "base", "https://cdn.example.test/app.apk", 123456L))
            },
            runner = runner,
        )

        assertEquals(STATUS_OK, coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams()).getInt(KEY_STATUS_CODE))
        runner.runAll()

        assertEquals(0, signedInLookupsAfterResolve)
        assertEquals(listOf("anon-tok-1"), invalidated)
        assertEquals(listOf("anon-tok-1", "anon-tok-2"), deliveryTokens)
    }

    @Test
    fun delivery403OnSignedInReResolvesWithAnonymousAndUsesFreshDeliveryToken() = runBlocking {
        val deliveryCalls = mutableListOf<Pair<String, String>>()
        val runner = ManualAsyncRunner()
        val broadcasts = mutableListOf<BroadcastEvent>()

        val coordinator = newCoordinator(
            acquireSignedInAuth = { sampleAuth },
            acquireAnonymousAuth = { sampleAnonAuth },
            resolveWebApk = { _, _, auth ->
                if (auth.authToken == "tok-1") {
                    ResolveWebApkResponse(deliveryToken = "dtok-signed-in", status = RESOLVE_WEBAPK_STATUS_OK)
                } else {
                    ResolveWebApkResponse(deliveryToken = "dtok-re-resolved-anon", status = RESOLVE_WEBAPK_STATUS_OK)
                }
            },
            fetchDownloadUrls = { pkg, _, dtok, auth ->
                deliveryCalls.add(dtok to auth.authToken)
                if (auth.authToken == "tok-1") throwKtorHttpStatus("403 Forbidden")
                listOf(PackageComponent(pkg, "base", "https://cdn.example.test/app.apk", 123456L))
            },
            broadcasts = broadcasts,
            runner = runner,
        )

        assertEquals(STATUS_OK, coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams()).getInt(KEY_STATUS_CODE))
        runner.runAll()

        assertEquals(
            listOf("dtok-signed-in" to "tok-1", "dtok-re-resolved-anon" to "anon-tok-1"),
            deliveryCalls,
        )
        assertEquals(PACKAGE_EVENT_INSTALLED, broadcasts.last().event)
    }

    @Test
    fun duplicateInFlightRequestCoalescesWithoutDuplicateInstall() = runBlocking {
        var resolveCalls = 0
        val runner = ManualAsyncRunner()
        val broadcasts = mutableListOf<BroadcastEvent>()
        val coordinator = newCoordinator(
            resolveWebApk = { _, _, _ ->
                resolveCalls++
                ResolveWebApkResponse(deliveryToken = "dtok-1", status = RESOLVE_WEBAPK_STATUS_OK)
            },
            broadcasts = broadcasts,
            runner = runner,
        )

        val first = coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams(1))
        val second = coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams(1))
        assertEquals(STATUS_OK, first.getInt(KEY_STATUS_CODE))
        assertEquals(STATUS_OK, second.getInt(KEY_STATUS_CODE))
        assertEquals(1, resolveCalls)
        assertEquals(1, runner.tasks.size)

        runner.runAll()
        assertEquals(
            listOf(PACKAGE_EVENT_PENDING, PACKAGE_EVENT_DOWNLOADING, PACKAGE_EVENT_INSTALLING, PACKAGE_EVENT_INSTALLED),
            broadcasts.map { it.event },
        )
    }

    @Test
    fun competingVersionSupersedesAndSerializesThroughTerminalCompletion() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val v1Started = CompletableDeferred<Unit>()
        val allowV1Finish = CompletableDeferred<Unit>()
        val v2Started = CompletableDeferred<Unit>()
        val v2Finished = CompletableDeferred<Unit>()
        var v1DoneBeforeV2Started = false
        var v1Completed = false
        val broadcasts = mutableListOf<BroadcastEvent>()

        val coordinator = newCoordinator(
            fetchDownloadUrls = { pkg, vc, _, _ ->
                if (vc == 1L) {
                    v1Started.complete(Unit)
                    try {
                        allowV1Finish.await()
                    } finally {
                        v1Completed = true
                    }
                    throw IOException("stale v1 failure")
                } else {
                    v1DoneBeforeV2Started = v1Completed
                    v2Started.complete(Unit)
                    listOf(PackageComponent(pkg, "base", "https://cdn.example.test/v2.apk", 123456L))
                }
            },
            installFromNetwork = { _, _, _, onCommitted, onCommitting ->
                onCommitting()
                onCommitted(202)
            },
            broadcasts = broadcasts,
            launchAsync = { block ->
                launchInScope(scope) {
                    block()
                    if (v2Started.isCompleted) v2Finished.complete(Unit)
                }
            },
        )

        assertEquals(STATUS_OK, coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams(1)).getInt(KEY_STATUS_CODE))
        v1Started.await()

        // Competing v2 arrives while v1 is active
        assertEquals(STATUS_OK, coordinator.handleInstallPackage("com.android.chrome", validWebApkPkg, validParams(2)).getInt(KEY_STATUS_CODE))
        allowV1Finish.complete(Unit)
        v2Finished.await()

        assertTrue("v2 must not start until v1 exits the per-package mutex", v1DoneBeforeV2Started)
        // Superseded v1 must not emit a DOWNLOAD_ERROR that would corrupt v2's completion
        assertFalse(broadcasts.any { it.event == PACKAGE_EVENT_DOWNLOAD_ERROR })
        assertEquals(PACKAGE_EVENT_INSTALLED, broadcasts.last().event)
    }

    @Test
    fun processRestartReconcilesCommittedSessionAndResumesUncommitted() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val sharedStore = SharedPrefsWebApkInstallQueueStore(app)
        val entry = PendingWebApkInstall(
            callingPackage = "com.android.chrome",
            packageName = validWebApkPkg,
            versionNumber = 3,
            deliveryToken = "dtok-restart",
            wamToken = "wam-restart",
            isAnonymous = true,
            createdAtMs = 1_000L,
            committedSessionId = 4242,
        )
        sharedStore.save(entry)

        // Simulate SessionResultReceiver firing after process death (pendingSessions empty)
        val receiver = SessionResultReceiver()
        val resultIntent = Intent(app, SessionResultReceiver::class.java).apply {
            putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_SUCCESS)
            putExtra(PackageInstaller.EXTRA_SESSION_ID, 4242)
            putExtra(SessionResultReceiver.KEY_PACKAGE_NAME, validWebApkPkg)
        }
        receiver.onReceive(app, resultIntent)

        val shadowApp = Shadows.shadowOf(app)
        val sent = shadowApp.broadcastIntents.filter { it.action == ACTION_PLAY_INSTALL_STATUS }
        assertEquals(1, sent.size)
        assertEquals("com.android.chrome", sent.single().`package`)
        assertEquals(validWebApkPkg, sent.single().getStringExtra(EXTRA_PACKAGE_NAME))
        assertEquals(PACKAGE_EVENT_INSTALLED, sent.single().getIntExtra(EXTRA_PACKAGE_EVENT, -1))
        assertTrue(sharedStore.isEmpty())

        // Test resumePending() for (a) already-installed committed entry, (b) pre-commit restart, (c) expired entry
        val store = InMemoryWebApkInstallQueueStore()
        store.save(entry.copy(packageName = "org.chromium.webapk.already", versionNumber = 2, committedSessionId = 99))
        store.save(entry.copy(packageName = "org.chromium.webapk.precommit", versionNumber = 1, committedSessionId = -1, createdAtMs = 1_000L + 10L * 60_000L))
        store.save(entry.copy(packageName = "org.chromium.webapk.expired", versionNumber = 1, committedSessionId = -1, createdAtMs = 1_000L))

        val broadcasts = mutableListOf<BroadcastEvent>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val coordinator = newCoordinator(
            acquireAnonymousAuth = { sampleAnonAuth },
            installedVersionCode = { pkg -> if (pkg == "org.chromium.webapk.already") 2L else null },
            broadcasts = broadcasts,
            launchAsync = { block -> launchInScope(scope, block) },
            store = store,
            clock = { 1_000L + 11L * 60_000L },
        )

        val needsReschedule = coordinator.resumePending()
        assertFalse(needsReschedule)
        assertTrue(store.isEmpty())
        assertTrue(broadcasts.any { it.packageName == "org.chromium.webapk.already" && it.event == PACKAGE_EVENT_INSTALLED })
        assertTrue(broadcasts.any { it.packageName == "org.chromium.webapk.precommit" && it.event == PACKAGE_EVENT_INSTALLED })
        assertTrue(broadcasts.any { it.packageName == "org.chromium.webapk.expired" && it.event == PACKAGE_EVENT_INSTALL_ERROR })
    }

    @Test
    fun installPackagesInternalDisablesSessionReuseWhenRequested() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val installer = app.packageManager.packageInstaller

        // Create a stale pre-existing session whose appLabel matches computeUniqueKey(validWebApkPkg, ["base"])
        val staleParams = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(validWebApkPkg)
            setAppLabel("${validWebApkPkg}base")
        }
        val staleSessionId = installer.createSession(staleParams)
        installer.getSessionInfo(staleSessionId)?.let { info ->
            PackageInstaller.SessionInfo::class.java.getDeclaredField("installerUid").apply {
                isAccessible = true
                setInt(info, android.os.Process.myUid())
            }
            PackageInstaller.SessionInfo::class.java.getDeclaredField("active").apply {
                isAccessible = true
                setBoolean(info, false)
            }
            PackageInstaller.SessionInfo::class.java.getDeclaredField("sealed").apply {
                isAccessible = true
                setBoolean(info, false)
            }
        }
        // Confirm the stale session would otherwise be reused when reuseExistingSession=true
        assertEquals(
            staleSessionId,
            installer.findReusableSession("${validWebApkPkg}base", callingUid = android.os.Process.myUid())?.sessionId,
        )

        var committedSessionId = -1
        app.installPackagesInternal(
            packageName = validWebApkPkg,
            componentNames = listOf("base"),
            notifyId = 1,
            isUpdate = false,
            silentInstall = true,
            reuseExistingSession = false,
            onSessionCommitted = { sid ->
                committedSessionId = sid
                SessionResultReceiver.pendingSessions.remove(sid)?.onSuccess()
            },
            readComponentSize = { _, _ -> 0L },
            writeComponent = { _, _, _, to ->
                to.write(byteArrayOf(1, 2, 3, 4))
            },
        )

        assertTrue("Expected a committed session id", committedSessionId != -1)
        assertNotEquals("WebAPK install must not reuse a stale session", staleSessionId, committedSessionId)
        val committedInfo = installer.getSessionInfo(committedSessionId)
        assertNotNull(committedInfo)
        assertEquals(validWebApkPkg, committedInfo!!.appPackageName)
    }

    @Test
    fun verifyGoogleSignedPackageRejectsAllowlistedNameWithUnrelatedCert() {
        val app = RuntimeEnvironment.getApplication()
        val pm = Shadows.shadowOf(app.packageManager)
        val fakeChromeDev = android.content.pm.PackageInfo().apply {
            packageName = "com.chrome.dev"
            @Suppress("DEPRECATION")
            signatures = arrayOf(android.content.pm.Signature(ByteArray(64) { it.toByte() }))
        }
        pm.installPackage(fakeChromeDev)

        assertFalse(PlayInstallService.verifyGoogleSignedPackage(app, "com.chrome.dev"))
    }

    @Test
    fun scheduleRecoveryJobFallsBackFromExpeditedToNormal() {
        val app = RuntimeEnvironment.getApplication()
        val expeditedFlags = mutableListOf<Boolean>()
        val scheduled = PlayInstallService.scheduleRecoveryJob(app, immediate = true) { info ->
            expeditedFlags.add(info.isExpedited)
            if (info.isExpedited) android.app.job.JobScheduler.RESULT_FAILURE
            else android.app.job.JobScheduler.RESULT_SUCCESS
        }
        assertTrue(scheduled)
        assertEquals(listOf(true, false), expeditedFlags)
    }
}
