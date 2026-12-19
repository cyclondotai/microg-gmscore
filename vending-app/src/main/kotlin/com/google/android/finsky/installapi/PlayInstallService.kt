/*
 * SPDX-FileCopyrightText: 2026 Cyclon / microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.finsky.installapi

import android.accounts.AccountManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
import android.util.Log
import com.android.vending.AUTH_TOKEN_SCOPE
import com.android.vending.getAuthToken
import com.android.vending.installer.PackageInstallFailureException
import com.android.vending.installer.installPackagesFromNetwork
import com.google.android.finsky.DefaultAuroraAnonymousAuth
import com.google.android.finsky.splitinstallservice.PackageComponent
import io.ktor.client.plugins.ResponseException
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.microg.gms.utils.warnOnTransactionIssues
import org.microg.vending.billing.DEFAULT_ACCOUNT_TYPE
import org.microg.vending.billing.GServices
import org.microg.vending.billing.core.AuthData
import org.microg.vending.billing.core.HttpClient
import org.microg.vending.billing.core.HttpDownloadException
import org.microg.vending.delivery.proto.ResolveWebApkResponse
import org.microg.vending.delivery.requestDownloadUrls
import org.microg.vending.delivery.resolveWebApk
import org.microg.vending.enterprise.CommitingSession
import java.io.IOException
import java.math.BigInteger

private const val TAG = "PlayInstallService"

internal const val ACTION_PLAY_INSTALL_STATUS = "com.google.android.finsky.installapi.ACTION_INSTALL_STATUS"
internal const val EXTRA_PACKAGE_NAME = "package_name"
internal const val EXTRA_PACKAGE_EVENT = "package_event"
internal const val EXTRA_ERROR_CODE = "error_code"

internal const val STATUS_OK = 0
internal const val STATUS_UNAUTHORIZED = -1
internal const val STATUS_UNSUPPORTED = -3
internal const val STATUS_ERROR = -4

internal const val KEY_STATUS_CODE = "status_code"
internal const val KEY_ERROR = "error"
internal const val KEY_REASON = "reason"
internal const val KEY_EXCEPTION_TYPE = "exception_type"

internal const val PARAM_VERSION_NUMBER = "version_number"
internal const val PARAM_TITLE = "title"
internal const val PARAM_NOTIFICATION_INTENT = "notification_intent"
internal const val PARAM_WAM_TOKEN = "wam_token"

internal const val PACKAGE_EVENT_PENDING = 0
internal const val PACKAGE_EVENT_DOWNLOADING = 1
internal const val PACKAGE_EVENT_DOWNLOAD_ERROR = 3
internal const val PACKAGE_EVENT_INSTALLING = 4
internal const val PACKAGE_EVENT_INSTALL_ERROR = 5
internal const val PACKAGE_EVENT_INSTALLED = 6

internal const val RESOLVE_WEBAPK_STATUS_OK = 1

internal const val WEBAPK_PACKAGE_PREFIX = "org.chromium.webapk."

internal val ALLOWED_WEBAPK_CALLERS: Set<String> = setOf(
    "com.android.chrome",
    "com.chrome.beta",
    "com.chrome.canary",
    "com.chrome.dev",
    "org.chromium.arc.gms",
)

private const val CALLBACK_INTERFACE_DESCRIPTOR = "com.google.android.finsky.installapi.IPlayInstallServiceCallback"
private const val CALLBACK_TRANSACTION_INSTALL_PACKAGES = 6

internal data class ResolvedPlayAuth(
    val authData: AuthData,
    val isAnonymous: Boolean,
)

internal fun statusBundle(statusCode: Int): Bundle = Bundle().apply {
    putInt(KEY_STATUS_CODE, statusCode)
}

internal fun errorBundle(reason: String, exceptionType: String? = null): Bundle = statusBundle(STATUS_ERROR).apply {
    val error = Bundle().apply {
        putString(KEY_REASON, reason)
        if (!exceptionType.isNullOrEmpty()) {
            putString(KEY_EXCEPTION_TYPE, exceptionType)
        }
    }
    putBundle(KEY_ERROR, error)
}

internal fun buildInstallStatusIntent(
    callingPackage: String,
    packageName: String,
    packageEvent: Int,
    errorCode: Int? = null,
): Intent = Intent(ACTION_PLAY_INSTALL_STATUS).apply {
    setPackage(callingPackage)
    putExtra(EXTRA_PACKAGE_NAME, packageName)
    putExtra(EXTRA_PACKAGE_EVENT, packageEvent)
    if (errorCode != null && (packageEvent == PACKAGE_EVENT_DOWNLOAD_ERROR || packageEvent == PACKAGE_EVENT_INSTALL_ERROR)) {
        putExtra(EXTRA_ERROR_CODE, errorCode)
    }
}

internal fun isHttpUnauthorized(error: Throwable): Boolean =
    error is ResponseException && error.response.status == HttpStatusCode.Unauthorized

internal fun isHttpAuthRejected(error: Throwable): Boolean =
    error is ResponseException &&
        (error.response.status == HttpStatusCode.Unauthorized || error.response.status == HttpStatusCode.Forbidden)

internal fun fillMissingGsfId(authData: AuthData, fallbackHexGsfId: String): AuthData =
    if (authData.gsfId.isBlank() && fallbackHexGsfId.isNotBlank()) {
        authData.copy(gsfId = fallbackHexGsfId)
    } else {
        authData
    }

internal fun readDeviceGsfIdHex(context: Context): String = runCatching {
    GServices.getString(context.contentResolver, "android_id", "0")
        ?.toBigIntegerOrNull()
        ?.takeIf { it > BigInteger.ZERO }
        ?.toString(16)
        .orEmpty()
}.getOrDefault("")

/**
 * Play Store's `PlayInstallService` (`com.google.android.finsky.BIND_PLAY_INSTALL_SERVICE`),
 * used by Chrome to resolve and silently install Google-minted WebAPKs (`org.chromium.webapk.*`).
 */
class PlayInstallService : Service() {

    private lateinit var binder: PlayInstallServiceBinder

    override fun onCreate() {
        super.onCreate()
        val appContext = applicationContext ?: this
        binder = PlayInstallServiceBinder(
            coordinator = WebApkInstallCoordinator.forContext(appContext),
            verifyPackageUid = { callingPackage, callingUid ->
                verifyPackageMatchesUid(appContext, callingPackage, callingUid)
            },
        )
    }

    override fun onBind(intent: Intent?): IBinder {
        Log.d(TAG, "onBind action=${intent?.action}")
        return binder
    }

    companion object {
        internal val installScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        internal fun verifyPackageMatchesUid(context: Context, callingPackage: String?, callingUid: Int): Boolean {
            if (callingPackage.isNullOrBlank()) return false
            val packages = runCatching { context.packageManager.getPackagesForUid(callingUid) }.getOrNull()
            return packages != null && callingPackage in packages
        }
    }
}

internal class PlayInstallServiceBinder(
    private val coordinator: WebApkInstallCoordinator,
    private val verifyPackageUid: (String?, Int) -> Boolean,
) : IPlayInstallService.Stub() {

    override fun installPackage(callingPackage: String?, packageName: String?, params: Bundle?): Bundle {
        Log.i(TAG, "installPackage: caller=$callingPackage target=$packageName")
        val callingUid = Binder.getCallingUid()
        if (!verifyPackageUid(callingPackage, callingUid)) {
            Log.w(TAG, "installPackage rejected: caller UID $callingUid does not match $callingPackage")
            return statusBundle(STATUS_UNAUTHORIZED)
        }
        return runBlocking(Dispatchers.IO) {
            coordinator.handleInstallPackage(callingPackage!!, packageName, params)
        }
    }

    override fun uninstallPackage(packageName: String?): Bundle = statusBundle(STATUS_UNSUPPORTED)

    override fun cancelInstall(packageName: String?): Bundle = statusBundle(STATUS_UNSUPPORTED)

    override fun installPackages(callingPackage: String?, packageNames: MutableList<String>?, callback: IBinder?) {
        if (callback == null) return
        val results = Bundle()
        packageNames?.forEach { pkg ->
            results.putBundle(pkg, statusBundle(STATUS_UNSUPPORTED))
        }
        val data = Parcel.obtain()
        try {
            data.writeInterfaceToken(CALLBACK_INTERFACE_DESCRIPTOR)
            data.writeInt(1)
            results.writeToParcel(data, 0)
            callback.transact(CALLBACK_TRANSACTION_INSTALL_PACKAGES, data, null, IBinder.FLAG_ONEWAY)
        } catch (e: RemoteException) {
            Log.w(TAG, "Error calling installPackages callback", e)
        } finally {
            data.recycle()
        }
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
        warnOnTransactionIssues(code, reply, flags, TAG) { super.onTransact(code, data, reply, flags) }
}

internal class WebApkInstallCoordinator(
    private val acquireAuth: suspend (forceRefresh: Boolean) -> ResolvedPlayAuth?,
    private val acquireAnonymousAuth: suspend (forceRefresh: Boolean) -> ResolvedPlayAuth? = { null },
    private val invalidateAuth: suspend (ResolvedPlayAuth) -> Unit,
    private val resolveWebApk: suspend (packageName: String, wamToken: String, auth: AuthData) -> ResolveWebApkResponse?,
    private val fetchDownloadUrls: suspend (packageName: String, versionCode: Long, deliveryToken: String, auth: AuthData) -> List<PackageComponent>,
    private val isPackageInstalled: (packageName: String) -> Boolean,
    private val installFromNetwork: suspend (packageName: String, components: List<PackageComponent>, isUpdate: Boolean, onCommitting: () -> Unit) -> Unit,
    private val sendStatusBroadcast: (callingPackage: String, packageName: String, packageEvent: Int, errorCode: Int?) -> Unit,
    private val launchAsync: (suspend () -> Unit) -> Unit,
) {

    suspend fun handleInstallPackage(
        callingPackage: String,
        packageName: String?,
        params: Bundle?,
    ): Bundle {
        if (callingPackage !in ALLOWED_WEBAPK_CALLERS) {
            Log.w(TAG, "WebAPK install rejected: caller $callingPackage not allowlisted")
            return errorBundle("not_google_signed")
        }
        if (params == null || !params.containsKey(PARAM_VERSION_NUMBER)) {
            Log.w(TAG, "WebAPK install missing version_number")
            return errorBundle("missing_version_number")
        }
        val versionNumber = params.getInt(PARAM_VERSION_NUMBER, -1)
        if (versionNumber <= 0) {
            Log.w(TAG, "WebAPK install invalid version_number=$versionNumber")
            return errorBundle("missing_version_number")
        }
        if (!params.containsKey(PARAM_TITLE)) {
            Log.w(TAG, "WebAPK install missing title")
            return errorBundle("missing_title")
        }
        if (!params.containsKey(PARAM_NOTIFICATION_INTENT)) {
            Log.w(TAG, "WebAPK install missing notification_intent")
            return errorBundle("missing_notification_intent")
        }
        val wamToken = params.getString(PARAM_WAM_TOKEN)
        if (!params.containsKey(PARAM_WAM_TOKEN) || wamToken.isNullOrEmpty()) {
            Log.w(TAG, "WebAPK install missing wam_token")
            return errorBundle("missing_wam_token")
        }
        if (packageName.isNullOrEmpty()) {
            Log.w(TAG, "WebAPK install missing package name")
            return errorBundle("missing_package_name")
        }
        if (!packageName.startsWith(WEBAPK_PACKAGE_PREFIX)) {
            Log.w(TAG, "WebAPK install rejected non-WebAPK package $packageName")
            return errorBundle("unsupported_package")
        }

        val initialAuth = runCatching { acquireAuth(false) }.getOrElse { e ->
            if (e is CancellationException) throw e
            Log.w(TAG, "WebAPK auth lookup failed (${e.javaClass.simpleName})")
            null
        } ?: run {
            Log.w(TAG, "WebAPK install failed: no Play account or anonymous session available")
            return errorBundle("unknown_account")
        }

        var activeAuth = initialAuth
        val resolveResponse = try {
            resolveWithAuthRetry(packageName, wamToken, activeAuth) { refreshed ->
                activeAuth = refreshed
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Error resolving WebAPK $packageName (${e.javaClass.simpleName})")
            return errorBundle("network_error", e.javaClass.simpleName)
        }

        val status = resolveResponse?.status ?: 0
        val deliveryToken = resolveResponse?.deliveryToken.orEmpty()
        if (status != RESOLVE_WEBAPK_STATUS_OK || deliveryToken.isEmpty()) {
            Log.w(TAG, "Server returned error resolving WebAPK $packageName status=$status hasToken=${deliveryToken.isNotEmpty()}")
            return errorBundle("error_resolving_webapk")
        }

        val authForInstall = activeAuth
        launchAsync {
            downloadAndInstallWebApk(
                callingPackage = callingPackage,
                packageName = packageName,
                versionNumber = versionNumber,
                deliveryToken = deliveryToken,
                initialAuth = authForInstall,
            )
        }
        Log.i(TAG, "WebAPK resolve succeeded for $packageName v$versionNumber (anon=${authForInstall.isAnonymous}); queued install")
        return statusBundle(STATUS_OK)
    }

    private suspend fun resolveWithAuthRetry(
        packageName: String,
        wamToken: String,
        initialAuth: ResolvedPlayAuth,
        onAuthUpdated: (ResolvedPlayAuth) -> Unit,
    ): ResolveWebApkResponse? {
        return try {
            resolveWebApk(packageName, wamToken, initialAuth.authData)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isHttpAuthRejected(e)) throw e
            if (isHttpUnauthorized(e)) {
                Log.i(TAG, "resolveWebApk returned 401 for $packageName; refreshing auth and retrying")
                runCatching { invalidateAuth(initialAuth) }
                val refreshed = acquireAuth(true)
                if (refreshed != null) {
                    onAuthUpdated(refreshed)
                    try {
                        return resolveWebApk(packageName, wamToken, refreshed.authData)
                    } catch (retryError: CancellationException) {
                        throw retryError
                    } catch (retryError: Exception) {
                        if (refreshed.isAnonymous || !isHttpAuthRejected(retryError)) throw retryError
                    }
                }
            }
            if (!initialAuth.isAnonymous) {
                Log.i(TAG, "Signed-in resolveWebApk rejected for $packageName; trying anonymous fallback")
                val anon = acquireAnonymousAuth(false) ?: throw e
                onAuthUpdated(anon)
                return resolveWebApk(packageName, wamToken, anon.authData)
            }
            throw e
        }
    }

    internal suspend fun downloadAndInstallWebApk(
        callingPackage: String,
        packageName: String,
        versionNumber: Int,
        deliveryToken: String,
        initialAuth: ResolvedPlayAuth,
    ) {
        sendStatusBroadcast(callingPackage, packageName, PACKAGE_EVENT_PENDING, null)
        sendStatusBroadcast(callingPackage, packageName, PACKAGE_EVENT_DOWNLOADING, null)

        val components = try {
            fetchDownloadUrlsWithRetry(packageName, versionNumber.toLong(), deliveryToken, initialAuth)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val httpCode = (e as? ResponseException)?.response?.status?.value ?: -1
            Log.w(TAG, "Failed fetching WebAPK delivery URLs for $packageName (${e.javaClass.simpleName}, code=$httpCode)")
            sendStatusBroadcast(callingPackage, packageName, PACKAGE_EVENT_DOWNLOAD_ERROR, httpCode)
            return
        }

        if (components.isEmpty()) {
            Log.w(TAG, "WebAPK delivery returned no downloadable components for $packageName")
            sendStatusBroadcast(callingPackage, packageName, PACKAGE_EVENT_DOWNLOAD_ERROR, -1)
            return
        }

        var installingSent = false
        val isUpdate = runCatching { isPackageInstalled(packageName) }.getOrDefault(false)
        try {
            installFromNetwork(packageName, components, isUpdate) {
                if (!installingSent) {
                    installingSent = true
                    sendStatusBroadcast(callingPackage, packageName, PACKAGE_EVENT_INSTALLING, null)
                }
            }
            if (!installingSent) {
                sendStatusBroadcast(callingPackage, packageName, PACKAGE_EVENT_INSTALLING, null)
            }
            Log.i(TAG, "WebAPK install succeeded for $packageName v$versionNumber")
            sendStatusBroadcast(callingPackage, packageName, PACKAGE_EVENT_INSTALLED, null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpDownloadException) {
            Log.w(TAG, "WebAPK download failed for $packageName: ${e.message}")
            sendStatusBroadcast(callingPackage, packageName, PACKAGE_EVENT_DOWNLOAD_ERROR, e.statusCode ?: -1)
        } catch (e: IOException) {
            Log.w(TAG, "WebAPK I/O failure for $packageName (${e.javaClass.simpleName})")
            sendStatusBroadcast(callingPackage, packageName, PACKAGE_EVENT_DOWNLOAD_ERROR, -1)
        } catch (e: PackageInstallFailureException) {
            Log.w(TAG, "WebAPK PackageInstaller failure for $packageName: ${e.message}")
            sendStatusBroadcast(callingPackage, packageName, PACKAGE_EVENT_INSTALL_ERROR, -1)
        } catch (e: Exception) {
            Log.w(TAG, "WebAPK install failed for $packageName (${e.javaClass.simpleName})")
            sendStatusBroadcast(callingPackage, packageName, PACKAGE_EVENT_INSTALL_ERROR, -1)
        }
    }

    private suspend fun fetchDownloadUrlsWithRetry(
        packageName: String,
        versionCode: Long,
        deliveryToken: String,
        initialAuth: ResolvedPlayAuth,
    ): List<PackageComponent> {
        return try {
            fetchDownloadUrls(packageName, versionCode, deliveryToken, initialAuth.authData)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isHttpUnauthorized(e)) throw e
            Log.i(TAG, "WebAPK delivery returned 401 for $packageName; refreshing auth and retrying")
            runCatching { invalidateAuth(initialAuth) }
            val refreshed = acquireAuth(true) ?: throw e
            fetchDownloadUrls(packageName, versionCode, deliveryToken, refreshed.authData)
        }
    }

    companion object {
        private const val AUTH_TOKEN_TIMEOUT_MS = 15_000L

        fun forContext(appContext: Context): WebApkInstallCoordinator {
            val httpClient = HttpClient()
            return WebApkInstallCoordinator(
                acquireAuth = { forceRefresh -> acquirePlayAuth(appContext, forceRefresh) },
                acquireAnonymousAuth = { forceRefresh -> acquireAnonymousPlayAuth(appContext, forceRefresh) },
                invalidateAuth = { auth -> invalidatePlayAuth(appContext, auth) },
                resolveWebApk = { packageName, wamToken, auth ->
                    httpClient.resolveWebApk(packageName, wamToken, auth)
                },
                fetchDownloadUrls = { packageName, versionCode, deliveryToken, auth ->
                    httpClient.requestDownloadUrls(
                        context = appContext,
                        packageName = packageName,
                        versionCode = versionCode,
                        auth = auth,
                        deliveryToken = deliveryToken,
                        skipBulkGrant = true,
                    )
                },
                isPackageInstalled = { packageName ->
                    runCatching {
                        appContext.packageManager.getPackageInfo(packageName, 0)
                        true
                    }.getOrDefault(false)
                },
                installFromNetwork = { packageName, components, isUpdate, onCommitting ->
                    appContext.installPackagesFromNetwork(
                        packageName = packageName,
                        components = components,
                        httpClient = httpClient,
                        isUpdate = isUpdate,
                        silentInstall = true,
                    ) { _, progress ->
                        if (progress is CommitingSession) {
                            onCommitting()
                        }
                    }
                },
                sendStatusBroadcast = { callingPackage, packageName, packageEvent, errorCode ->
                    val intent = buildInstallStatusIntent(callingPackage, packageName, packageEvent, errorCode)
                    runCatching { appContext.sendBroadcast(intent) }
                        .onFailure { Log.w(TAG, "Failed broadcasting install status ($packageEvent) to $callingPackage", it) }
                },
                launchAsync = { block ->
                    PlayInstallService.installScope.launch { block() }
                },
            )
        }

        private suspend fun acquirePlayAuth(context: Context, forceRefresh: Boolean): ResolvedPlayAuth? {
            val fallbackGsfId = readDeviceGsfIdHex(context)
            val accountManager = AccountManager.get(context)
            val accounts = runCatching {
                accountManager.getAccountsByType(DEFAULT_ACCOUNT_TYPE)
            }.getOrDefault(emptyArray())
            for (account in accounts) {
                val bundle = runCatching {
                    withTimeoutOrNull(AUTH_TOKEN_TIMEOUT_MS) {
                        getAuthToken(accountManager, account, AUTH_TOKEN_SCOPE)
                    }
                }.getOrNull()
                if (bundle == null || bundle.containsKey(AccountManager.KEY_INTENT)) continue
                val token = bundle.getString(AccountManager.KEY_AUTHTOKEN)?.trim().orEmpty()
                if (token.isNotEmpty()) {
                    return ResolvedPlayAuth(
                        authData = fillMissingGsfId(
                            AuthData(email = account.name, authToken = token, gsfId = fallbackGsfId),
                            fallbackGsfId,
                        ),
                        isAnonymous = false,
                    )
                }
            }
            return acquireAnonymousPlayAuth(context, forceRefresh)
        }

        private suspend fun acquireAnonymousPlayAuth(context: Context, forceRefresh: Boolean): ResolvedPlayAuth? {
            val fallbackGsfId = readDeviceGsfIdHex(context)
            val anonSession = runCatching {
                DefaultAuroraAnonymousAuth.getSession(context, forceRefresh = forceRefresh)
            }.getOrNull()
            val anonAuth = anonSession?.authData
            if (anonAuth != null && anonAuth.authToken.isNotBlank()) {
                return ResolvedPlayAuth(
                    authData = fillMissingGsfId(anonAuth, fallbackGsfId),
                    isAnonymous = true,
                )
            }
            return null
        }

        private suspend fun invalidatePlayAuth(context: Context, auth: ResolvedPlayAuth) {
            if (auth.authData.authToken.isBlank()) return
            if (auth.isAnonymous) {
                DefaultAuroraAnonymousAuth.invalidateToken(context, auth.authData.authToken)
            } else {
                runCatching {
                    AccountManager.get(context).invalidateAuthToken(DEFAULT_ACCOUNT_TYPE, auth.authData.authToken)
                }
            }
        }
    }
}
