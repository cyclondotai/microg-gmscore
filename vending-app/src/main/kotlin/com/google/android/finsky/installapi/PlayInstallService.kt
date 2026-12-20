/*
 * SPDX-FileCopyrightText: 2026 Cyclon / microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.finsky.installapi

import android.accounts.AccountManager
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.ResultReceiver
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
import com.android.vending.AUTH_TOKEN_SCOPE
import com.android.vending.installer.PackageInstallFailureException
import com.android.vending.installer.installPackagesFromNetwork
import com.google.android.finsky.DefaultAuroraAnonymousAuth
import com.google.android.finsky.getAuthTokenForAccount
import com.google.android.finsky.splitinstallservice.PackageComponent
import io.ktor.client.plugins.ResponseException
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.microg.gms.utils.ExtendedPackageInfo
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "PlayInstallService"

internal const val ACTION_PLAY_INSTALL_STATUS = "com.google.android.finsky.installapi.ACTION_INSTALL_STATUS"
internal const val EXTRA_PACKAGE_NAME = "package_name"
internal const val EXTRA_PACKAGE_EVENT = "package_event"
internal const val EXTRA_ERROR_CODE = "error_code"

internal const val STATUS_OK = 0
internal const val STATUS_UNAUTHORIZED = -1
internal const val STATUS_NO_POLICY = -2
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
internal val WEBAPK_PACKAGE_REGEX = Regex("^org\\.chromium\\.webapk\\.[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)*$")

internal val ALLOWED_WEBAPK_CALLERS: Set<String> = setOf(
    "com.android.chrome",
    "com.chrome.beta",
    "com.chrome.canary",
    "com.chrome.dev",
)

internal const val WEBAPK_INSTALL_JOB_ID = 700716
private const val RECOVERY_JOB_DELAY_MS = 15_000L
private const val PENDING_MAX_AGE_MS = 10L * 60_000L

private const val CALLBACK_INTERFACE_DESCRIPTOR = "com.google.android.finsky.installapi.IPlayInstallServiceCallback"
private const val CALLBACK_TRANSACTION_INSTALL_PACKAGES = 6

internal data class ResolvedPlayAuth(
    val authData: AuthData,
    val isAnonymous: Boolean,
)

internal data class PendingWebApkInstall(
    val callingPackage: String,
    val packageName: String,
    val versionNumber: Int,
    val deliveryToken: String,
    val wamToken: String,
    val isAnonymous: Boolean,
    val createdAtMs: Long,
    val committedSessionId: Int = -1,
)

internal interface WebApkInstallQueueStore {
    fun save(entry: PendingWebApkInstall)
    fun markCommitted(packageName: String, versionNumber: Int, deliveryToken: String, sessionId: Int)
    fun removeIfMatching(packageName: String, versionNumber: Int, deliveryToken: String): Boolean
    fun consumeForSessionResult(packageName: String, sessionId: Int): PendingWebApkInstall?
    fun getAll(): List<PendingWebApkInstall>
    fun isEmpty(): Boolean
}

internal class InMemoryWebApkInstallQueueStore : WebApkInstallQueueStore {
    private val entries = LinkedHashMap<String, PendingWebApkInstall>()

    @Synchronized
    override fun save(entry: PendingWebApkInstall) {
        entries[entry.packageName] = entry
    }

    @Synchronized
    override fun markCommitted(packageName: String, versionNumber: Int, deliveryToken: String, sessionId: Int) {
        val current = entries[packageName] ?: return
        if (current.versionNumber == versionNumber && current.deliveryToken == deliveryToken) {
            entries[packageName] = current.copy(committedSessionId = sessionId)
        }
    }

    @Synchronized
    override fun removeIfMatching(packageName: String, versionNumber: Int, deliveryToken: String): Boolean {
        val current = entries[packageName] ?: return false
        if (current.versionNumber == versionNumber && current.deliveryToken == deliveryToken) {
            entries.remove(packageName)
            return true
        }
        return false
    }

    @Synchronized
    override fun consumeForSessionResult(packageName: String, sessionId: Int): PendingWebApkInstall? {
        val current = entries[packageName] ?: return null
        if (current.committedSessionId == sessionId || current.committedSessionId == -1) {
            entries.remove(packageName)
            return current
        }
        return null
    }

    @Synchronized
    override fun getAll(): List<PendingWebApkInstall> = entries.values.toList()

    @Synchronized
    override fun isEmpty(): Boolean = entries.isEmpty()
}

internal class SharedPrefsWebApkInstallQueueStore(
    private val appContext: Context,
) : WebApkInstallQueueStore {
    private val prefs by lazy {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    override fun save(entry: PendingWebApkInstall) {
        synchronized(LOCK) {
            prefs.edit().putString(entry.packageName, encode(entry)).commit()
        }
    }

    override fun markCommitted(packageName: String, versionNumber: Int, deliveryToken: String, sessionId: Int) {
        synchronized(LOCK) {
            val current = decode(prefs.getString(packageName, null)) ?: return
            if (current.versionNumber == versionNumber && current.deliveryToken == deliveryToken) {
                prefs.edit().putString(packageName, encode(current.copy(committedSessionId = sessionId))).commit()
            }
        }
    }

    override fun removeIfMatching(packageName: String, versionNumber: Int, deliveryToken: String): Boolean {
        synchronized(LOCK) {
            val current = decode(prefs.getString(packageName, null)) ?: return false
            if (current.versionNumber == versionNumber && current.deliveryToken == deliveryToken) {
                prefs.edit().remove(packageName).commit()
                return true
            }
            return false
        }
    }

    override fun consumeForSessionResult(packageName: String, sessionId: Int): PendingWebApkInstall? {
        synchronized(LOCK) {
            val current = decode(prefs.getString(packageName, null)) ?: return null
            if (current.committedSessionId == sessionId || current.committedSessionId == -1) {
                prefs.edit().remove(packageName).commit()
                return current
            }
            return null
        }
    }

    override fun getAll(): List<PendingWebApkInstall> = synchronized(LOCK) {
        prefs.all.values.mapNotNull { value -> decode(value as? String) }
    }

    override fun isEmpty(): Boolean = synchronized(LOCK) {
        prefs.all.isEmpty()
    }

    companion object {
        private const val PREFS_NAME = "webapk_install_queue"
        private val LOCK = Any()

        internal fun encode(entry: PendingWebApkInstall): String = JSONObject().apply {
            put("callingPackage", entry.callingPackage)
            put("packageName", entry.packageName)
            put("versionNumber", entry.versionNumber)
            put("deliveryToken", entry.deliveryToken)
            put("wamToken", entry.wamToken)
            put("isAnonymous", entry.isAnonymous)
            put("createdAtMs", entry.createdAtMs)
            put("committedSessionId", entry.committedSessionId)
        }.toString()

        internal fun decode(raw: String?): PendingWebApkInstall? {
            if (raw.isNullOrBlank()) return null
            return runCatching {
                val json = JSONObject(raw)
                val callingPackage = json.getString("callingPackage")
                val packageName = json.getString("packageName")
                val deliveryToken = json.getString("deliveryToken")
                if (callingPackage.isBlank() || packageName.isBlank() || deliveryToken.isBlank()) return null
                PendingWebApkInstall(
                    callingPackage = callingPackage,
                    packageName = packageName,
                    versionNumber = json.getInt("versionNumber"),
                    deliveryToken = deliveryToken,
                    wamToken = json.optString("wamToken", ""),
                    isAnonymous = json.optBoolean("isAnonymous", false),
                    createdAtMs = json.optLong("createdAtMs", 0L),
                    committedSessionId = json.optInt("committedSessionId", -1),
                )
            }.getOrNull()
        }
    }
}

internal object WebApkInstallStore {
    /**
     * Called by [com.android.vending.installer.SessionResultReceiver] when a committed
     * PackageInstaller session finishes after `com.android.vending` died and restarted
     * (so `pendingSessions` no longer holds the in-memory continuation).
     */
    fun onProcessRestartSessionResult(
        context: Context,
        packageName: String,
        sessionId: Int,
        success: Boolean,
    ) {
        if (!WEBAPK_PACKAGE_REGEX.matches(packageName)) return
        val appContext = context.applicationContext ?: context
        val store = SharedPrefsWebApkInstallQueueStore(appContext)
        val entry = store.consumeForSessionResult(packageName, sessionId) ?: return
        val event = if (success) PACKAGE_EVENT_INSTALLED else PACKAGE_EVENT_INSTALL_ERROR
        val errorCode = if (success) null else -1
        Log.i(TAG, "Reconciled post-restart WebAPK session result for $packageName (sessionId=$sessionId, success=$success)")
        val intent = buildInstallStatusIntent(entry.callingPackage, entry.packageName, event, errorCode)
        runCatching { appContext.sendBroadcast(intent) }
            .onFailure { Log.w(TAG, "Failed broadcasting reconciled install status ($event) to ${entry.callingPackage}", it) }
        if (store.isEmpty()) {
            PlayInstallService.cancelRecoveryJob(appContext)
        }
    }
}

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
    private lateinit var coordinator: WebApkInstallCoordinator
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var lastStartId: Int = -1

    override fun onCreate() {
        super.onCreate()
        val appContext = applicationContext ?: this
        coordinator = getOrCreateCoordinator(appContext)
        binder = PlayInstallServiceBinder(
            coordinator = coordinator,
            verifyPackageUid = { callingPackage, callingUid ->
                verifyPackageMatchesUid(appContext, callingPackage, callingUid)
            },
        )
        synchronized(SERVICE_LOCK) {
            runningService = this
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val appContext = applicationContext ?: this
        if (intent == null) {
            // Sticky restart after process death: resume any persisted pending WebAPK installs.
            installScope.launch {
                coordinator.resumePending()
                stopSelfIfIdleOnMain(appContext)
            }
            return START_STICKY
        }
        if (activeInstallCount.get() == 0 && SharedPrefsWebApkInstallQueueStore(appContext).isEmpty()) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder {
        Log.d(TAG, "onBind action=${intent?.action}")
        return binder
    }

    override fun onDestroy() {
        synchronized(SERVICE_LOCK) {
            if (runningService === this) {
                runningService = null
            }
        }
        super.onDestroy()
    }

    internal fun stopSelfIfIdle() {
        mainHandler.post {
            val appContext = applicationContext ?: this
            val startId = lastStartId
            if (startId != -1 && activeInstallCount.get() == 0 && SharedPrefsWebApkInstallQueueStore(appContext).isEmpty()) {
                stopSelfResult(startId)
            }
        }
    }

    companion object {
        internal val installScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val SERVICE_LOCK = Any()
        @Volatile
        private var sharedCoordinator: WebApkInstallCoordinator? = null
        @Volatile
        private var runningService: PlayInstallService? = null
        private val activeInstallCount = AtomicInteger(0)

        internal fun getOrCreateCoordinator(appContext: Context): WebApkInstallCoordinator {
            sharedCoordinator?.let { return it }
            return synchronized(SERVICE_LOCK) {
                sharedCoordinator ?: WebApkInstallCoordinator.forContext(appContext).also {
                    sharedCoordinator = it
                }
            }
        }

        internal fun verifyPackageMatchesUid(context: Context, callingPackage: String?, callingUid: Int): Boolean {
            if (callingPackage.isNullOrBlank()) return false
            val packages = runCatching { context.packageManager.getPackagesForUid(callingUid) }.getOrNull()
            return packages != null && callingPackage in packages
        }

        internal fun verifyGoogleSignedPackage(context: Context, callingPackage: String): Boolean =
            runCatching { ExtendedPackageInfo(context, callingPackage).isGooglePackage }.getOrDefault(false)

        internal fun onInstallAccepted(appContext: Context) {
            activeInstallCount.incrementAndGet()
            val started = runCatching {
                appContext.startService(Intent(appContext, PlayInstallService::class.java)) != null
            }.getOrDefault(false)
            scheduleRecoveryJob(appContext, immediate = !started)
        }

        internal fun onInstallFinished(appContext: Context, storeEmpty: Boolean) {
            val remaining = activeInstallCount.decrementAndGet().coerceAtLeast(0)
            if (remaining == 0 && storeEmpty) {
                cancelRecoveryJob(appContext)
                stopSelfIfIdleOnMain(appContext)
            }
        }

        private fun stopSelfIfIdleOnMain(appContext: Context) {
            if (activeInstallCount.get() == 0 && SharedPrefsWebApkInstallQueueStore(appContext).isEmpty()) {
                synchronized(SERVICE_LOCK) { runningService }?.stopSelfIfIdle()
            }
        }

        internal fun scheduleRecoveryJob(
            appContext: Context,
            immediate: Boolean,
            schedule: ((JobInfo) -> Int)? = null,
        ): Boolean {
            val scheduler = appContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
            if (scheduler == null && schedule == null) return false
            val scheduleFn: (JobInfo) -> Int = schedule ?: { info -> scheduler!!.schedule(info) }
            val component = ComponentName(appContext, WebApkInstallJob::class.java)
            return if (immediate) {
                val builder = JobInfo.Builder(WEBAPK_INSTALL_JOB_ID, component)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                scheduleFn(builder.setExpedited(true).build()) == JobScheduler.RESULT_SUCCESS ||
                    scheduleFn(builder.setExpedited(false).build()) == JobScheduler.RESULT_SUCCESS
            } else {
                val info = JobInfo.Builder(WEBAPK_INSTALL_JOB_ID, component)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setMinimumLatency(RECOVERY_JOB_DELAY_MS)
                    .build()
                scheduleFn(info) == JobScheduler.RESULT_SUCCESS
            }
        }

        internal fun cancelRecoveryJob(appContext: Context) {
            runCatching {
                val scheduler = appContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
                scheduler?.cancel(WEBAPK_INSTALL_JOB_ID)
            }
        }
    }
}

/**
 * Durable fallback job that resumes persisted WebAPK installs if `com.android.vending`
 * is killed or cannot start a background service after accepting `installPackage`.
 */
class WebApkInstallJob : JobService() {
    @Volatile
    private var runningJob: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val appContext = applicationContext ?: this
        val coordinator = PlayInstallService.getOrCreateCoordinator(appContext)
        runningJob = PlayInstallService.installScope.launch {
            var needsReschedule = false
            try {
                needsReschedule = coordinator.resumePending()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "WebApkInstallJob failed resuming pending installs", e)
            } finally {
                runCatching { jobFinished(params, needsReschedule) }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        runningJob?.cancel()
        runningJob = null
        val appContext = applicationContext ?: this
        return !SharedPrefsWebApkInstallQueueStore(appContext).isEmpty()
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
        val identity = Binder.clearCallingIdentity()
        return try {
            runBlocking(Dispatchers.IO) {
                coordinator.handleInstallPackage(callingPackage!!, packageName, params)
            }
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    override fun installPackageFromFile(
        callingPackage: String?,
        params: Bundle?,
        pfd: ParcelFileDescriptor?,
        receiver: ResultReceiver?,
    ): Bundle {
        runCatching { pfd?.close() }
        return statusBundle(STATUS_UNSUPPORTED)
    }

    override fun cancelInstall(packageName: String?, params: Bundle?): Bundle = statusBundle(STATUS_UNSUPPORTED)

    override fun installPackages(
        callingPackage: String?,
        packageNames: MutableList<String>?,
        params: Bundle?,
        callback: IBinder?,
    ) {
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
    private val verifyGoogleSigned: (callingPackage: String) -> Boolean = { true },
    private val acquireSignedInAuth: suspend (forceRefresh: Boolean) -> ResolvedPlayAuth? = { null },
    private val acquireAnonymousAuth: suspend (forceRefresh: Boolean) -> ResolvedPlayAuth? = { null },
    private val invalidateAuth: suspend (ResolvedPlayAuth) -> Unit = {},
    private val resolveWebApk: suspend (packageName: String, wamToken: String, auth: AuthData) -> ResolveWebApkResponse?,
    private val fetchDownloadUrls: suspend (packageName: String, versionCode: Long, deliveryToken: String, auth: AuthData) -> List<PackageComponent>,
    private val installedVersionCode: (packageName: String) -> Long? = { null },
    private val isSessionAlive: (sessionId: Int) -> Boolean = { false },
    private val installFromNetwork: suspend (
        packageName: String,
        components: List<PackageComponent>,
        isUpdate: Boolean,
        onSessionCommitted: (Int) -> Unit,
        onCommitting: () -> Unit,
    ) -> Unit,
    private val sendStatusBroadcast: (callingPackage: String, packageName: String, packageEvent: Int, errorCode: Int?) -> Unit,
    private val launchAsync: (suspend () -> Unit) -> Job = { block -> PlayInstallService.installScope.launch { block() } },
    private val store: WebApkInstallQueueStore = InMemoryWebApkInstallQueueStore(),
    private val onInstallAccepted: () -> Unit = {},
    private val onInstallFinished: (storeEmpty: Boolean) -> Unit = {},
    private val overallResolveTimeoutMs: Long = RESOLVE_OVERALL_TIMEOUT_MS,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {

    private data class ActiveInstall(
        val callingPackage: String,
        val versionNumber: Int,
        val deliveryToken: String,
        val superseded: AtomicBoolean = AtomicBoolean(false),
        @Volatile var job: Job? = null,
    )

    private data class ResolvedWebApkResult(
        val response: ResolveWebApkResponse?,
        val auth: ResolvedPlayAuth,
    )

    private val inFlightLock = Any()
    private val inFlight = HashMap<String, ActiveInstall>()
    private val packageMutexes = ConcurrentHashMap<String, Mutex>()

    private fun packageMutex(packageName: String): Mutex =
        packageMutexes.computeIfAbsent(packageName) { Mutex() }

    suspend fun handleInstallPackage(
        callingPackage: String,
        packageName: String?,
        params: Bundle?,
    ): Bundle {
        if (callingPackage !in ALLOWED_WEBAPK_CALLERS) {
            Log.w(TAG, "WebAPK install rejected: caller $callingPackage not allowlisted")
            return statusBundle(STATUS_NO_POLICY)
        }
        if (!verifyGoogleSigned(callingPackage)) {
            Log.w(TAG, "WebAPK install rejected: caller $callingPackage failed Google signature verification")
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
        if (!WEBAPK_PACKAGE_REGEX.matches(packageName)) {
            Log.w(TAG, "WebAPK install rejected invalid or non-WebAPK package $packageName")
            return errorBundle("unsupported_package")
        }

        // Coalesce identical duplicate requests already in flight without starting a second resolve/install.
        synchronized(inFlightLock) {
            val existing = inFlight[packageName]
            if (existing != null &&
                !existing.superseded.get() &&
                existing.callingPackage == callingPackage &&
                existing.versionNumber == versionNumber
            ) {
                Log.i(TAG, "Coalescing duplicate WebAPK install request for $packageName v$versionNumber")
                return statusBundle(STATUS_OK)
            }
        }

        var timedOut = true
        val resolvedResult: ResolvedWebApkResult? = try {
            withTimeoutOrNull(overallResolveTimeoutMs) {
                val res = resolveWithAuth(packageName, wamToken)
                timedOut = false
                res
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Error resolving WebAPK $packageName (${e.javaClass.simpleName})")
            return errorBundle("network_error", e.javaClass.simpleName)
        }

        if (timedOut) {
            Log.w(TAG, "Timed out resolving WebAPK $packageName after ${overallResolveTimeoutMs}ms")
            return errorBundle("network_error", "Timeout")
        }

        if (resolvedResult == null) {
            Log.w(TAG, "WebAPK install failed: no Play account or anonymous session available")
            return errorBundle("unknown_account")
        }

        val status = resolvedResult.response?.status ?: 0
        val deliveryToken = resolvedResult.response?.deliveryToken.orEmpty()
        if (status != RESOLVE_WEBAPK_STATUS_OK || deliveryToken.isEmpty()) {
            Log.w(TAG, "Server returned error resolving WebAPK $packageName status=$status hasToken=${deliveryToken.isNotEmpty()}")
            return errorBundle("error_resolving_webapk")
        }

        val entry = PendingWebApkInstall(
            callingPackage = callingPackage,
            packageName = packageName,
            versionNumber = versionNumber,
            deliveryToken = deliveryToken,
            wamToken = wamToken,
            isAnonymous = resolvedResult.auth.isAnonymous,
            createdAtMs = clock(),
        )
        enqueueInstall(entry, resolvedResult.auth)
        Log.i(TAG, "WebAPK resolve succeeded for $packageName v$versionNumber (anon=${resolvedResult.auth.isAnonymous}); queued install")
        return statusBundle(STATUS_OK)
    }

    private fun enqueueInstall(
        entry: PendingWebApkInstall,
        initialAuth: ResolvedPlayAuth?,
    ): Job? {
        val active: ActiveInstall
        synchronized(inFlightLock) {
            val existing = inFlight[entry.packageName]
            if (existing != null &&
                !existing.superseded.get() &&
                existing.callingPackage == entry.callingPackage &&
                existing.versionNumber == entry.versionNumber
            ) {
                return existing.job
            }
            if (existing != null) {
                existing.superseded.set(true)
                existing.job?.cancel()
            }
            store.save(entry)
            active = ActiveInstall(
                callingPackage = entry.callingPackage,
                versionNumber = entry.versionNumber,
                deliveryToken = entry.deliveryToken,
            )
            inFlight[entry.packageName] = active
            onInstallAccepted()
        }

        val job = launchAsync {
            try {
                packageMutex(entry.packageName).withLock {
                    if (active.superseded.get()) return@withLock
                    val resolvedAuth = initialAuth ?: acquireAuthForKind(entry.isAnonymous, forceRefresh = false)
                    if (resolvedAuth == null) {
                        if (!active.superseded.get()) {
                            sendStatusBroadcast(entry.callingPackage, entry.packageName, PACKAGE_EVENT_DOWNLOAD_ERROR, -1)
                        }
                        return@withLock
                    }
                    downloadAndInstallWebApk(
                        entry = entry,
                        initialAuth = resolvedAuth,
                        isSuperseded = { active.superseded.get() },
                    )
                }
            } finally {
                val storeEmpty: Boolean
                synchronized(inFlightLock) {
                    if (inFlight[entry.packageName] === active) {
                        inFlight.remove(entry.packageName)
                    }
                    store.removeIfMatching(entry.packageName, entry.versionNumber, entry.deliveryToken)
                    storeEmpty = store.isEmpty()
                }
                onInstallFinished(storeEmpty)
            }
        }
        active.job = job
        if (active.superseded.get()) {
            job.cancel()
        }
        return job
    }

    /**
     * Resumes any persisted pending WebAPK installs after a process restart or background-service restriction.
     * Returns `true` if a previously committed session is still in flight and should be rechecked later.
     */
    internal suspend fun resumePending(): Boolean {
        val pending = store.getAll()
        if (pending.isEmpty()) return false
        var hasCommittingSession = false
        val launched = mutableListOf<Job>()
        val now = clock()
        for (entry in pending) {
            val activeJob = synchronized(inFlightLock) {
                val existing = inFlight[entry.packageName]
                if (existing != null && !existing.superseded.get()) existing.job else null
            }
            if (activeJob != null) {
                launched.add(activeJob)
                continue
            }

            if (entry.committedSessionId != -1) {
                val installed = runCatching { installedVersionCode(entry.packageName) }.getOrNull()
                if (installed != null && installed >= entry.versionNumber.toLong()) {
                    if (store.removeIfMatching(entry.packageName, entry.versionNumber, entry.deliveryToken)) {
                        sendStatusBroadcast(entry.callingPackage, entry.packageName, PACKAGE_EVENT_INSTALLED, null)
                    }
                    continue
                }
                if (isSessionAlive(entry.committedSessionId)) {
                    hasCommittingSession = true
                    continue
                }
            }

            if (entry.createdAtMs > 0L && now - entry.createdAtMs > PENDING_MAX_AGE_MS) {
                if (store.removeIfMatching(entry.packageName, entry.versionNumber, entry.deliveryToken)) {
                    Log.w(TAG, "Expiring stale pending WebAPK install for ${entry.packageName} v${entry.versionNumber}")
                    sendStatusBroadcast(entry.callingPackage, entry.packageName, PACKAGE_EVENT_INSTALL_ERROR, -1)
                }
                continue
            }

            enqueueInstall(entry.copy(committedSessionId = -1), initialAuth = null)?.let { launched.add(it) }
        }
        launched.forEach { it.join() }
        return hasCommittingSession
    }

    private suspend fun resolveWithAuth(
        packageName: String,
        wamToken: String,
    ): ResolvedWebApkResult? {
        val signedIn = runCatching { acquireSignedInAuth(false) }.getOrElse { e ->
            if (e is CancellationException) throw e
            Log.w(TAG, "Signed-in Play auth lookup failed (${e.javaClass.simpleName})")
            null
        }
        if (signedIn != null) {
            return resolveWithSignedInAndFallback(packageName, wamToken, signedIn)
        }
        return resolveWithAnonymousAuth(packageName, wamToken)
    }

    private suspend fun resolveWithSignedInAndFallback(
        packageName: String,
        wamToken: String,
        signedIn: ResolvedPlayAuth,
    ): ResolvedWebApkResult? {
        var lastSignedInError: Exception? = null
        try {
            return ResolvedWebApkResult(
                response = resolveWebApk(packageName, wamToken, signedIn.authData),
                auth = signedIn,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isHttpAuthRejected(e)) throw e
            lastSignedInError = e
            if (isHttpUnauthorized(e)) {
                Log.i(TAG, "Signed-in resolveWebApk returned 401 for $packageName; refreshing signed-in token")
                invalidateAuthSafely(signedIn)
                val refreshed = runCatching { acquireSignedInAuth(true) }.getOrElse { ex ->
                    if (ex is CancellationException) throw ex
                    null
                }
                if (refreshed != null) {
                    try {
                        return ResolvedWebApkResult(
                            response = resolveWebApk(packageName, wamToken, refreshed.authData),
                            auth = refreshed,
                        )
                    } catch (retryError: CancellationException) {
                        throw retryError
                    } catch (retryError: Exception) {
                        if (!isHttpAuthRejected(retryError)) throw retryError
                        lastSignedInError = retryError
                    }
                }
            }
        }
        Log.i(TAG, "Signed-in resolveWebApk rejected for $packageName; trying anonymous fallback")
        return resolveWithAnonymousAuth(packageName, wamToken) ?: throw lastSignedInError!!
    }

    private suspend fun resolveWithAnonymousAuth(
        packageName: String,
        wamToken: String,
    ): ResolvedWebApkResult? {
        val anon = runCatching { acquireAnonymousAuth(false) }.getOrElse { e ->
            if (e is CancellationException) throw e
            Log.w(TAG, "Anonymous Play auth lookup failed (${e.javaClass.simpleName})")
            null
        } ?: return null

        return try {
            ResolvedWebApkResult(
                response = resolveWebApk(packageName, wamToken, anon.authData),
                auth = anon,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isHttpUnauthorized(e)) throw e
            Log.i(TAG, "Anonymous resolveWebApk returned 401 for $packageName; invalidating and refreshing anonymous session")
            invalidateAuthSafely(anon)
            val refreshedAnon = runCatching { acquireAnonymousAuth(true) }.getOrElse { ex ->
                if (ex is CancellationException) throw ex
                null
            } ?: throw e
            ResolvedWebApkResult(
                response = resolveWebApk(packageName, wamToken, refreshedAnon.authData),
                auth = refreshedAnon,
            )
        }
    }

    private suspend fun acquireAuthForKind(isAnonymous: Boolean, forceRefresh: Boolean): ResolvedPlayAuth? =
        runCatching {
            if (isAnonymous) acquireAnonymousAuth(forceRefresh) else acquireSignedInAuth(forceRefresh)
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            null
        }

    private suspend fun invalidateAuthSafely(auth: ResolvedPlayAuth) {
        try {
            invalidateAuth(auth)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed invalidating Play auth (${e.javaClass.simpleName})")
        }
    }

    internal suspend fun downloadAndInstallWebApk(
        entry: PendingWebApkInstall,
        initialAuth: ResolvedPlayAuth,
        isSuperseded: () -> Boolean = { false },
    ) {
        val callingPackage = entry.callingPackage
        val packageName = entry.packageName
        val versionNumber = entry.versionNumber
        val emit: (Int, Int?) -> Unit = { event, errorCode ->
            if (!isSuperseded()) {
                sendStatusBroadcast(callingPackage, packageName, event, errorCode)
            }
        }

        emit(PACKAGE_EVENT_PENDING, null)
        emit(PACKAGE_EVENT_DOWNLOADING, null)

        val components = try {
            fetchDownloadUrlsWithRetry(
                packageName = packageName,
                versionCode = versionNumber.toLong(),
                deliveryToken = entry.deliveryToken,
                wamToken = entry.wamToken,
                initialAuth = initialAuth,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val httpCode = (e as? ResponseException)?.response?.status?.value ?: -1
            Log.w(TAG, "Failed fetching WebAPK delivery URLs for $packageName (${e.javaClass.simpleName}, code=$httpCode)")
            emit(PACKAGE_EVENT_DOWNLOAD_ERROR, httpCode)
            return
        }

        if (components.isEmpty()) {
            Log.w(TAG, "WebAPK delivery returned no downloadable components for $packageName")
            emit(PACKAGE_EVENT_DOWNLOAD_ERROR, -1)
            return
        }

        if (isSuperseded()) return

        var installingSent = false
        val isUpdate = runCatching { installedVersionCode(packageName) != null }.getOrDefault(false)
        try {
            installFromNetwork(
                packageName,
                components,
                isUpdate,
                { sessionId ->
                    store.markCommitted(packageName, versionNumber, entry.deliveryToken, sessionId)
                },
                {
                    if (!installingSent) {
                        installingSent = true
                        emit(PACKAGE_EVENT_INSTALLING, null)
                    }
                },
            )
            if (!installingSent) {
                emit(PACKAGE_EVENT_INSTALLING, null)
            }
            Log.i(TAG, "WebAPK install succeeded for $packageName v$versionNumber")
            emit(PACKAGE_EVENT_INSTALLED, null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpDownloadException) {
            Log.w(TAG, "WebAPK download failed for $packageName: ${e.message}")
            emit(PACKAGE_EVENT_DOWNLOAD_ERROR, e.statusCode ?: -1)
        } catch (e: IOException) {
            Log.w(TAG, "WebAPK I/O failure for $packageName (${e.javaClass.simpleName})")
            emit(PACKAGE_EVENT_DOWNLOAD_ERROR, -1)
        } catch (e: PackageInstallFailureException) {
            Log.w(TAG, "WebAPK PackageInstaller failure for $packageName: ${e.message}")
            emit(PACKAGE_EVENT_INSTALL_ERROR, -1)
        } catch (e: Exception) {
            Log.w(TAG, "WebAPK install failed for $packageName (${e.javaClass.simpleName})")
            emit(PACKAGE_EVENT_INSTALL_ERROR, -1)
        }
    }

    private suspend fun fetchDownloadUrlsWithRetry(
        packageName: String,
        versionCode: Long,
        deliveryToken: String,
        wamToken: String,
        initialAuth: ResolvedPlayAuth,
    ): List<PackageComponent> {
        return try {
            fetchDownloadUrls(packageName, versionCode, deliveryToken, initialAuth.authData)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isHttpAuthRejected(e)) throw e
            if (initialAuth.isAnonymous) {
                if (!isHttpUnauthorized(e)) throw e
                Log.i(TAG, "Anonymous WebAPK delivery returned 401 for $packageName; refreshing anonymous session")
                invalidateAuthSafely(initialAuth)
                val refreshedAnon = acquireAuthForKind(isAnonymous = true, forceRefresh = true) ?: throw e
                return fetchDownloadUrls(packageName, versionCode, deliveryToken, refreshedAnon.authData)
            }

            if (isHttpUnauthorized(e)) {
                Log.i(TAG, "Signed-in WebAPK delivery returned 401 for $packageName; refreshing signed-in token")
                invalidateAuthSafely(initialAuth)
                val refreshedSignedIn = acquireAuthForKind(isAnonymous = false, forceRefresh = true)
                if (refreshedSignedIn != null &&
                    (initialAuth.authData.email.isBlank() || refreshedSignedIn.authData.email == initialAuth.authData.email)
                ) {
                    try {
                        return fetchDownloadUrls(packageName, versionCode, deliveryToken, refreshedSignedIn.authData)
                    } catch (retryError: CancellationException) {
                        throw retryError
                    } catch (retryError: Exception) {
                        if (!isHttpAuthRejected(retryError)) throw retryError
                    }
                }
            }

            // Switching from signed-in to anonymous requires re-resolving for an anonymous-bound delivery token.
            if (wamToken.isBlank()) throw e
            Log.i(TAG, "Signed-in WebAPK delivery rejected for $packageName; re-resolving under anonymous session")
            val anonResolved = resolveWithAnonymousAuth(packageName, wamToken) ?: throw e
            val anonToken = anonResolved.response?.deliveryToken.orEmpty()
            if (anonResolved.response?.status != RESOLVE_WEBAPK_STATUS_OK || anonToken.isEmpty()) {
                throw e
            }
            fetchDownloadUrls(packageName, versionCode, anonToken, anonResolved.auth.authData)
        }
    }

    companion object {
        internal const val AUTH_TOKEN_TIMEOUT_MS = 15_000L
        internal const val RESOLVE_OVERALL_TIMEOUT_MS = 25_000L

        fun forContext(appContext: Context): WebApkInstallCoordinator {
            val httpClient = HttpClient()
            val store = SharedPrefsWebApkInstallQueueStore(appContext)
            return WebApkInstallCoordinator(
                verifyGoogleSigned = { callingPackage ->
                    PlayInstallService.verifyGoogleSignedPackage(appContext, callingPackage)
                },
                acquireSignedInAuth = { acquireSignedInPlayAuth(appContext) },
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
                installedVersionCode = { packageName ->
                    runCatching {
                        PackageInfoCompat.getLongVersionCode(appContext.packageManager.getPackageInfo(packageName, 0))
                    }.getOrNull()
                },
                isSessionAlive = { sessionId ->
                    runCatching {
                        appContext.packageManager.packageInstaller.getSessionInfo(sessionId) != null
                    }.getOrDefault(false)
                },
                installFromNetwork = { packageName, components, isUpdate, onSessionCommitted, onCommitting ->
                    appContext.installPackagesFromNetwork(
                        packageName = packageName,
                        components = components,
                        httpClient = httpClient,
                        isUpdate = isUpdate,
                        silentInstall = true,
                        reuseExistingSession = false,
                        onSessionCommitted = onSessionCommitted,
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
                store = store,
                onInstallAccepted = { PlayInstallService.onInstallAccepted(appContext) },
                onInstallFinished = { storeEmpty -> PlayInstallService.onInstallFinished(appContext, storeEmpty) },
            )
        }

        private suspend fun acquireSignedInPlayAuth(context: Context): ResolvedPlayAuth? {
            val fallbackGsfId = readDeviceGsfIdHex(context)
            val accountManager = AccountManager.get(context)
            val accounts = runCatching {
                accountManager.getAccountsByType(DEFAULT_ACCOUNT_TYPE)
            }.getOrDefault(emptyArray())
            for (account in accounts) {
                val token = try {
                    getAuthTokenForAccount(
                        accountManager = accountManager,
                        account = account,
                        authTokenType = AUTH_TOKEN_SCOPE,
                        timeoutMs = AUTH_TOKEN_TIMEOUT_MS,
                    )?.trim().orEmpty()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "getAuthTokenForAccount failed (${e.javaClass.simpleName})")
                    ""
                }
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
            return null
        }

        private suspend fun acquireAnonymousPlayAuth(context: Context, forceRefresh: Boolean): ResolvedPlayAuth? {
            val fallbackGsfId = readDeviceGsfIdHex(context)
            val anonSession = try {
                DefaultAuroraAnonymousAuth.getSession(context, forceRefresh = forceRefresh)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Anonymous Play session fetch failed (${e.javaClass.simpleName})")
                null
            }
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
                try {
                    AccountManager.get(context).invalidateAuthToken(DEFAULT_ACCOUNT_TYPE, auth.authData.authToken)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "invalidateAuthToken failed (${e.javaClass.simpleName})")
                }
            }
        }
    }
}
