/**
 * SPDX-FileCopyrightText: 2024 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.finsky.splitinstallservice

import android.accounts.AccountManager
import android.content.Context
import android.content.Intent
import android.os.Build.VERSION.SDK_INT
import android.os.Bundle
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.collection.arraySetOf
import androidx.core.content.pm.PackageInfoCompat
import com.android.vending.installer.KEY_BYTES_DOWNLOADED
import com.android.vending.installer.SPLIT_LANGUAGE_TAG
import com.android.vending.installer.installPackagesFromNetwork
import com.google.android.finsky.syncDeviceInfo
import io.ktor.client.plugins.ResponseException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.microg.vending.billing.AuthManager
import org.microg.vending.billing.core.AuthData
import org.microg.vending.billing.core.HttpClient
import org.microg.vending.billing.core.HttpDownloadException
import org.microg.vending.delivery.allRequestedSplitsCovered
import org.microg.vending.delivery.matchesRequestedSplit
import org.microg.vending.delivery.requestDownloadUrls
import org.microg.vending.enterprise.Downloading
import org.microg.vending.ui.notifySplitInstallProgress
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

internal const val KEY_LANGUAGE = "language"
internal const val KEY_LANGUAGES = "languages"
internal const val KEY_MODULE_NAME = "module_name"
internal const val KEY_TOTAL_BYTES_TO_DOWNLOAD = "total_bytes_to_download"
internal const val KEY_STATUS = "status"
internal const val KEY_ERROR_CODE = "error_code"
internal const val KEY_SESSION_ID = "session_id"
internal const val KEY_MODULE_NAMES = "module_names"
internal const val KEY_SESSION_STATE = "session_state"

internal const val SPLIT_INSTALL_STATUS_INSTALLED = 5

internal const val SPLIT_INSTALL_ERROR_INVALID_REQUEST = -3
internal const val SPLIT_INSTALL_ERROR_SESSION_NOT_FOUND = -4
internal const val SPLIT_INSTALL_ERROR_API_NOT_AVAILABLE = -5
internal const val SPLIT_INSTALL_ERROR_NETWORK_ERROR = -6
internal const val SPLIT_INSTALL_ERROR_INTERNAL = -100

internal const val ACTION_UPDATE_SERVICE = "com.google.android.play.core.splitinstall.receiver.SplitInstallUpdateIntentService"

private const val MAX_RETAINED_SESSIONS = 64
private const val TAG = "SplitInstallManager"

data class InstalledPackageState(
    val versionCode: Long,
    val splitNames: Set<String>,
)

sealed class SplitInstallOutcome {
    /** All requested splits were already installed at request time (Play Core sessionId == 0). */
    object AlreadyInstalled : SplitInstallOutcome()

    /** Splits installed under a newly allocated (or joined) nonzero Play Core [sessionId]. */
    data class Installed(val sessionId: Int, val stateBundle: Bundle) : SplitInstallOutcome()

    /** Failed with a Play Core `SplitInstallErrorCode`. */
    data class Failed(val errorCode: Int) : SplitInstallOutcome()
}

class SplitInstallManager(
    val context: Context,
    private val httpClient: HttpClient = HttpClient(),
    private val packageStateProvider: (Context, String) -> InstalledPackageState? = ::readInstalledPackageState,
    private val authProvider: suspend (Context) -> AuthData? = { ctx ->
        withContext(Dispatchers.IO) { AuthManager.getAuthData(ctx) }
    },
    private val deliveryProvider: suspend (Context, String, Long, AuthData, List<String>) -> List<PackageComponent> = { ctx, pkg, versionCode, authData, requested ->
        kotlin.runCatching {
            // Synchronize account device information to prevent failure to obtain sub-package download information.
            AccountManager.get(ctx).accounts.firstOrNull { it.name == authData.email }?.let { account ->
                syncDeviceInfo(ctx, account, authData.authToken, authData.gsfId.toLong(16))
            }
        }
        httpClient.requestDownloadUrls(
            context = ctx,
            packageName = pkg,
            versionCode = versionCode,
            auth = authData,
            requestSplitPackages = requested,
        )
    },
    private val networkInstaller: suspend (Context, String, List<PackageComponent>, HttpClient) -> Unit = { ctx, pkg, components, client ->
        var lastNotification = 0L
        ctx.installPackagesFromNetwork(
            packageName = pkg,
            components = components,
            httpClient = client,
            isUpdate = false,
            splitInstall = true,
        ) { notifyId, progress ->
            // Android rate limits notification updates by some vague rule of "not too many in less than one second"
            if (progress !is Downloading || lastNotification + 250 < System.currentTimeMillis()) {
                ctx.notifySplitInstallProgress(pkg, notifyId, progress)
                lastNotification = System.currentTimeMillis()
            }
        }
    },
    private val stateBroadcaster: (Context, String, Bundle) -> Unit = ::broadcastSessionState,
) {

    suspend fun splitInstallFlow(callingPackage: String, splits: List<Bundle>): SplitInstallOutcome {
        if (SDK_INT < 23) return SplitInstallOutcome.Failed(SPLIT_INSTALL_ERROR_API_NOT_AVAILABLE)

        val requestedSplits = splits.mapNotNull { split ->
            split.getString(KEY_LANGUAGE)?.let { "$SPLIT_LANGUAGE_TAG$it" }
                ?: split.getString(KEY_MODULE_NAME)
        }.distinct()
        if (requestedSplits.isEmpty()) return SplitInstallOutcome.Failed(SPLIT_INSTALL_ERROR_INVALID_REQUEST)
        Log.v(TAG, "splitInstallFlow: start for $callingPackage ($requestedSplits)")

        var versionCode: Long
        var packagesToDownload: List<String>
        var myDeferred: CompletableDeferred<SplitInstallOutcome>
        var myKeys: List<SplitKey>

        while (true) {
            var joinDeferred: CompletableDeferred<SplitInstallOutcome>? = null
            var waitDeferreds: List<CompletableDeferred<SplitInstallOutcome>> = emptyList()
            var acquiredDeferred: CompletableDeferred<SplitInstallOutcome>? = null
            var acquiredKeys: List<SplitKey> = emptyList()
            var acquiredVersion = -1L
            var acquiredMissing: List<String> = emptyList()

            val immediateOutcome: SplitInstallOutcome? = stateMutex.withLock {
                val pkgState = packageStateProvider(context, callingPackage)
                    ?: return@withLock SplitInstallOutcome.Failed(SPLIT_INSTALL_ERROR_INTERNAL)
                val missing = requestedSplits.filterNot { req ->
                    pkgState.splitNames.any { installed -> matchesRequestedSplit(installed, req) }
                }
                if (missing.isEmpty()) {
                    return@withLock SplitInstallOutcome.AlreadyInstalled
                }

                val existing = missing.mapNotNull { split ->
                    inFlightRequests[SplitKey(callingPackage, pkgState.versionCode, split)]
                }.distinct()
                if (existing.isNotEmpty()) {
                    val allCoveredByOne = existing.size == 1 && missing.all { split ->
                        inFlightRequests[SplitKey(callingPackage, pkgState.versionCode, split)] === existing.first()
                    }
                    if (allCoveredByOne) {
                        joinDeferred = existing.first()
                    } else {
                        waitDeferreds = existing
                    }
                    return@withLock null
                }

                val deferred = CompletableDeferred<SplitInstallOutcome>()
                val keys = missing.map { SplitKey(callingPackage, pkgState.versionCode, it) }
                keys.forEach { inFlightRequests[it] = deferred }
                acquiredDeferred = deferred
                acquiredKeys = keys
                acquiredVersion = pkgState.versionCode
                acquiredMissing = missing
                null
            }

            if (immediateOutcome != null) return immediateOutcome
            if (joinDeferred != null) {
                return joinDeferred!!.await()
            }
            if (waitDeferreds.isNotEmpty()) {
                for (deferred in waitDeferreds) {
                    val outcome = deferred.await()
                    if (outcome is SplitInstallOutcome.Failed) return outcome
                }
                continue
            }

            versionCode = acquiredVersion
            packagesToDownload = acquiredMissing
            myDeferred = acquiredDeferred!!
            myKeys = acquiredKeys
            break
        }

        var outcome: SplitInstallOutcome = SplitInstallOutcome.Failed(SPLIT_INSTALL_ERROR_INTERNAL)
        try {
            Log.v(TAG, "splitInstallFlow will query for these packages: $packagesToDownload")
            val authData = try {
                authProvider(context)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "splitInstallFlow auth lookup failed (${e.javaClass.simpleName})")
                null
            }
            Log.v(TAG, "splitInstallFlow auth available=${!authData?.authToken.isNullOrEmpty()}")
            if (authData?.authToken.isNullOrEmpty()) {
                outcome = SplitInstallOutcome.Failed(SPLIT_INSTALL_ERROR_INTERNAL)
                return outcome
            }

            val components = try {
                deliveryProvider(context, callingPackage, versionCode, authData!!, packagesToDownload)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ResponseException) {
                Log.w(TAG, "splitInstallFlow delivery failed with HTTP ${e.response.status.value}")
                outcome = SplitInstallOutcome.Failed(SPLIT_INSTALL_ERROR_NETWORK_ERROR)
                return outcome
            } catch (e: IOException) {
                Log.w(TAG, "splitInstallFlow delivery IO error (${e.javaClass.simpleName})")
                outcome = SplitInstallOutcome.Failed(SPLIT_INSTALL_ERROR_NETWORK_ERROR)
                return outcome
            } catch (e: Exception) {
                Log.w(TAG, "splitInstallFlow delivery failed (${e.javaClass.simpleName})")
                outcome = SplitInstallOutcome.Failed(SPLIT_INSTALL_ERROR_INTERNAL)
                return outcome
            }

            Log.v(TAG, "splitInstallFlow requestDownloadUrls returned ${components.size} component(s)")
            if (components.isEmpty() || !allRequestedSplitsCovered(packagesToDownload, components)) {
                Log.w(TAG, "splitInstallFlow incomplete delivery for $callingPackage")
                outcome = SplitInstallOutcome.Failed(SPLIT_INSTALL_ERROR_INTERNAL)
                return outcome
            }

            try {
                networkInstaller(context, callingPackage, components, httpClient)
            } catch (e: CancellationException) {
                throw e
            } catch (e: HttpDownloadException) {
                Log.w(TAG, "splitInstallFlow download failed: ${e.message}")
                outcome = SplitInstallOutcome.Failed(SPLIT_INSTALL_ERROR_NETWORK_ERROR)
                return outcome
            } catch (e: IOException) {
                Log.w(TAG, "splitInstallFlow network install IO error (${e.javaClass.simpleName})")
                outcome = SplitInstallOutcome.Failed(SPLIT_INSTALL_ERROR_NETWORK_ERROR)
                return outcome
            } catch (e: Exception) {
                Log.w(TAG, "splitInstallFlow install failed (${e.javaClass.simpleName})")
                outcome = SplitInstallOutcome.Failed(SPLIT_INSTALL_ERROR_INTERNAL)
                return outcome
            }

            val afterState = packageStateProvider(context, callingPackage)
            val allInstalled = afterState != null &&
                afterState.versionCode == versionCode &&
                packagesToDownload.all { req ->
                    afterState.splitNames.any { installed -> matchesRequestedSplit(installed, req) }
                } &&
                components.all { component -> component.componentName in afterState.splitNames }
            if (!allInstalled) {
                Log.w(TAG, "splitInstallFlow post-install verification failed for $callingPackage")
                outcome = SplitInstallOutcome.Failed(SPLIT_INSTALL_ERROR_INTERNAL)
                return outcome
            }

            val sessionId = allocateSessionId()
            val totalBytes = components.sumOf { it.size }
            val stateBundle = buildSessionStateBundle(
                sessionId = sessionId,
                status = SPLIT_INSTALL_STATUS_INSTALLED,
                errorCode = 0,
                totalBytes = totalBytes,
                moduleList = requestedSplits,
            )
            stateMutex.withLock {
                recordSessionStateLocked(sessionId, callingPackage, stateBundle)
            }
            outcome = SplitInstallOutcome.Installed(sessionId, stateBundle)
            return outcome
        } finally {
            withContext(NonCancellable) {
                stateMutex.withLock {
                    myKeys.forEach { key ->
                        if (inFlightRequests[key] === myDeferred) {
                            inFlightRequests.remove(key)
                        }
                    }
                }
            }
            if (!myDeferred.isCompleted) {
                myDeferred.complete(outcome)
            }
        }
    }

    fun publishSessionState(packageName: String, stateBundle: Bundle) {
        stateBroadcaster(context, packageName, Bundle(stateBundle))
    }

    suspend fun getSessionState(packageName: String, sessionId: Int): Bundle? = stateMutex.withLock {
        val entry = sessionStates[sessionId] ?: return@withLock null
        if (entry.packageName != packageName) return@withLock null
        Bundle(entry.stateBundle)
    }

    suspend fun getSessionStates(packageName: String): List<Bundle> = stateMutex.withLock {
        sessionStates.values
            .filter { it.packageName == packageName }
            .map { Bundle(it.stateBundle) }
    }

    fun release() {
        // Session state and in-flight tracking live at process scope so callers can query
        // getSessionState(sessionId) across Play Core service rebinds.
    }

    private data class SplitKey(
        val packageName: String,
        val versionCode: Long,
        val splitName: String,
    )

    private data class SessionEntry(
        val packageName: String,
        val stateBundle: Bundle,
    )

    companion object {
        private val stateMutex = Mutex()
        private val nextSessionId = AtomicInteger(1)
        private val inFlightRequests: MutableMap<SplitKey, CompletableDeferred<SplitInstallOutcome>> = mutableMapOf()
        private val sessionStates: LinkedHashMap<Int, SessionEntry> = LinkedHashMap()

        private fun allocateSessionId(): Int {
            while (true) {
                val current = nextSessionId.get()
                val next = if (current == Int.MAX_VALUE) 1 else current + 1
                if (nextSessionId.compareAndSet(current, next)) {
                    return current
                }
            }
        }

        private fun recordSessionStateLocked(sessionId: Int, packageName: String, stateBundle: Bundle) {
            sessionStates[sessionId] = SessionEntry(packageName, Bundle(stateBundle))
            while (sessionStates.size > MAX_RETAINED_SESSIONS) {
                val oldestKey = sessionStates.entries.iterator().next().key
                sessionStates.remove(oldestKey)
            }
        }

        internal fun buildSessionStateBundle(
            sessionId: Int,
            status: Int,
            errorCode: Int,
            totalBytes: Long,
            moduleList: List<String>,
        ): Bundle {
            val moduleNames = arraySetOf<String>()
            val languages = arraySetOf<String>()
            moduleList.forEach {
                if (it.startsWith(SPLIT_LANGUAGE_TAG)) {
                    languages.add(it)
                } else {
                    moduleNames.add(it)
                }
            }
            return Bundle().apply {
                putInt(KEY_STATUS, status)
                putInt(KEY_ERROR_CODE, errorCode)
                putInt(KEY_SESSION_ID, sessionId)
                putLong(KEY_TOTAL_BYTES_TO_DOWNLOAD, totalBytes)
                putLong(KEY_BYTES_DOWNLOADED, totalBytes)
                if (languages.isNotEmpty()) {
                    putStringArrayList(KEY_LANGUAGES, ArrayList(languages))
                }
                if (moduleNames.isNotEmpty()) {
                    putStringArrayList(KEY_MODULE_NAMES, ArrayList(moduleNames))
                }
            }
        }

        private fun readInstalledPackageState(context: Context, packageName: String): InstalledPackageState? =
            runCatching {
                val info = context.packageManager.getPackageInfo(packageName, 0)
                InstalledPackageState(
                    versionCode = PackageInfoCompat.getLongVersionCode(info),
                    splitNames = info.splitNames?.toSet().orEmpty(),
                )
            }.getOrNull()

        private fun broadcastSessionState(context: Context, packageName: String, stateBundle: Bundle) {
            Log.d(
                TAG,
                "sendCompleteBroadcast: sessionId=${stateBundle.getInt(KEY_SESSION_ID)} " +
                    "status=${stateBundle.getInt(KEY_STATUS)} bytes=${stateBundle.getLong(KEY_TOTAL_BYTES_TO_DOWNLOAD)}",
            )
            val broadcastIntent = Intent(ACTION_UPDATE_SERVICE).apply {
                setPackage(packageName)
                putExtra(KEY_SESSION_STATE, stateBundle)
                addFlags(Intent.FLAG_ACTIVITY_NO_HISTORY)
                addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
            context.sendBroadcast(broadcastIntent)
        }

        @VisibleForTesting
        internal fun resetStateForTests() {
            inFlightRequests.clear()
            sessionStates.clear()
            nextSessionId.set(1)
        }
    }
}
