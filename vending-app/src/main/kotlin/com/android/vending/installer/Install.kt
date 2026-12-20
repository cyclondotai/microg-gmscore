/*
 * SPDX-FileCopyrightText: 2025 e foundation
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.vending.installer

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageInstaller.SessionParams
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.PendingIntentCompat
import androidx.core.content.pm.PackageInfoCompat
import com.google.android.finsky.splitinstallservice.PackageComponent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.microg.vending.billing.core.HttpClient
import org.microg.vending.billing.core.HttpDownloadException
import org.microg.vending.enterprise.CommitingSession
import org.microg.vending.enterprise.Downloading
import org.microg.vending.enterprise.InstallComplete
import org.microg.vending.enterprise.InstallError
import org.microg.vending.enterprise.InstallProgress
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

private val packageInstallLocks = ConcurrentHashMap<String, Mutex>()
internal val activeInstallSessionIds: MutableSet<Int> = ConcurrentHashMap.newKeySet()

private fun packageInstallMutex(packageName: String): Mutex =
    packageInstallLocks.computeIfAbsent(packageName) { Mutex() }

internal class PackageInstallFailureException(message: String) : RuntimeException(message)

@RequiresApi(21)
internal suspend fun Context.installPackages(
        packageName: String,
        componentFiles: List<File>,
        isUpdate: Boolean = false,
        splitInstall: Boolean = false,
) {
    val notifyId = createNotificationId(packageName, emptyList())
    installPackagesInternal(
            packageName = packageName,
            componentNames = componentFiles.map { it.name },
            notifyId = notifyId,
            isUpdate = isUpdate,
            splitInstall = splitInstall,
    ) {_, notifyId, fileName, to ->
        val component = componentFiles.find { it.name == fileName }!!
        FileInputStream(component).use { it.copyTo(to) }
        component.delete()
    }
}

@RequiresApi(21)
internal suspend fun Context.installPackagesFromNetwork(
        packageName: String,
        components: List<PackageComponent>,
        httpClient: HttpClient = HttpClient(),
        isUpdate: Boolean = false,
        splitInstall: Boolean = false,
        silentInstall: Boolean = false,
        reuseExistingSession: Boolean = true,
        onSessionCommitted: (Int) -> Unit = {},
        emitProgress: (notifyId: Int, InstallProgress) -> Unit = { _, _ -> }
) {

    val downloadProgress = mutableMapOf<PackageComponent, Long>()
    //Generate a notifyId based on the package name and download module to prevent multiple notifications from appearing when the download content is the same
    val notifyId = createNotificationId(packageName, components)
    installPackagesInternal(
            packageName = packageName,
            componentNames = components.map { it.componentName },
            notifyId = notifyId,
            isUpdate = isUpdate,
            splitInstall = splitInstall,
            silentInstall = silentInstall,
            reuseExistingSession = reuseExistingSession,
            onSessionCommitted = onSessionCommitted,
            emitProgress = emitProgress,
    ) {downloadedBytes, notifyId, fileName, to ->
        val component = components.find { it.componentName == fileName }!!
        Log.v(TAG, "installing $fileName for $packageName from network apk size:" + component.size + " downloaded: " + downloadedBytes)
        if (downloadedBytes > component.size) {
            throw IOException("Staged component $fileName exceeds expected size (${component.size})")
        }
        if (downloadedBytes < component.size) {
            // Emit progress for the first time as soon as possible, before any network interaction
            emitProgress(notifyId, Downloading(
                    bytesDownloaded = downloadProgress.values.sum(),
                    bytesTotal = components.sumOf { it.size }
            ))
            httpClient.download(
                url = component.url,
                downloadTo = to,
                downloadedBytes = downloadedBytes,
                expectedBytes = component.size,
            ) { progress ->
                downloadProgress[component] = progress
                emitProgress(notifyId, Downloading(
                        bytesDownloaded = downloadProgress.values.sum(),
                        bytesTotal = components.sumOf { it.size }
                ))
            }
        } else {
            downloadProgress[component] = downloadedBytes
        }
    }
}

@RequiresApi(21)
private suspend fun readStagedComponentSize(session: PackageInstaller.Session, component: String): Long {
    val inputStream = session.openRead(component)
    return withContext(Dispatchers.IO) {
        inputStream.use { stream ->
            val buffer = ByteArray(4096)
            var total = 0L
            var bytesRead: Int
            while (stream.read(buffer).also { bytesRead = it } != -1) {
                total += bytesRead
            }
            total
        }
    }
}

@RequiresApi(21)
internal suspend fun Context.installPackagesInternal(
        packageName: String,
        componentNames: List<String>,
        notifyId: Int,
        isUpdate: Boolean = false,
        splitInstall: Boolean = false,
        silentInstall: Boolean = false,
        reuseExistingSession: Boolean = true,
        onSessionCommitted: (Int) -> Unit = {},
        emitProgress: (notifyId: Int, InstallProgress) -> Unit = { _, _ -> },
        readComponentSize: suspend (PackageInstaller.Session, String) -> Long = ::readStagedComponentSize,
        writeComponent: suspend (downloadedBytes: Long, notifyId: Int, componentName: String, to: OutputStream) -> Unit
) {
    Log.v(TAG, "installPackages start $packageName")
    //Some systems are unable to retrieve information about installed apps, making the `installed` status unreliable.
    val installed = packageManager.getInstalledPackages(0).any {
        it.applicationInfo?.packageName == packageName
    }
    val packageInstaller = packageManager.packageInstaller
    // Contrary to docs, MODE_INHERIT_EXISTING cannot be used if package is not yet installed.
    val params = SessionParams(
            if (!splitInstall && (!installed || isUpdate)) SessionParams.MODE_FULL_INSTALL
            else SessionParams.MODE_INHERIT_EXISTING
    )
    params.setAppPackageName(packageName)
    val key = computeUniqueKey(packageName, componentNames)
    params.setAppLabel(key)
    params.setInstallLocation(PackageInfo.INSTALL_LOCATION_INTERNAL_ONLY)
    if (splitInstall) {
        configureSplitInstallSessionParams(params, packageName)
    } else if (silentInstall && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        params.setRequireUserAction(SessionParams.USER_ACTION_NOT_REQUIRED)
    }
    try {
        @SuppressLint("PrivateApi") val method = SessionParams::class.java.getDeclaredMethod(
                "setDontKillApp", Boolean::class.javaPrimitiveType
        )
        method.invoke(params, true)
    } catch (e: Exception) {
        Log.w(TAG, "Error setting dontKillApp", e)
    }
    var sessionId = -1
    var session: PackageInstaller.Session? = null
    var committed = false
    var registeredCallback: SessionResultReceiver.OnResult? = null
    val deferred = CompletableDeferred<Unit>()
    try {
        // Hold the per-package mutex only while preparing, streaming, and committing the session
        // so an unanswered confirmation dialog during deferred.await() cannot block future installs.
        packageInstallMutex(packageName).withLock {
            val reusable = if (reuseExistingSession) packageInstaller.findReusableSession(key) else null
            sessionId = reusable?.sessionId ?: packageInstaller.createSession(params)
            activeInstallSessionIds.add(sessionId)
            for (info in packageInstaller.mySessions) {
                Log.d(TAG, "id=${info.sessionId}, createdBy=${info.appLabel}, isActive=${info.isActive}")
            }
            Log.d(TAG, "installPackagesInternal sessionId: $sessionId")
            session = packageInstaller.openSession(sessionId)

            var replacementAttempts = 0
            while (true) {
                var restartWithFreshSession = false
                for (component in componentNames) {
                    val currentSize: Long = try {
                        readComponentSize(session!!, component)
                    } catch (e: IOException) {
                        Log.w(TAG, "installPackagesInternal session open read error, ${e.message}")
                        0L
                    } catch (e: SecurityException) {
                        Log.w(TAG, "installPackagesInternal session open read error, ${e.message}")
                        // Handling java.lang.SecurityException: openRead not allowed after commit.
                        // Abandon the unusable session and restart from the first component so earlier splits are not lost.
                        if (replacementAttempts >= 1) throw e
                        replacementAttempts++
                        runCatching { session?.abandon() }
                        runCatching { session?.close() }
                        session = null
                        activeInstallSessionIds.remove(sessionId)
                        sessionId = packageInstaller.createSession(params)
                        activeInstallSessionIds.add(sessionId)
                        session = packageInstaller.openSession(sessionId)
                        restartWithFreshSession = true
                        break
                    }

                    Log.d(TAG, "installPackagesInternal component: $component currentSize:$currentSize")
                    session!!.openWrite(component, currentSize, -1).use { outputStream ->
                        try {
                            writeComponent(currentSize, notifyId, component, outputStream)
                            session!!.fsync(outputStream)
                        } catch (e: Exception) {
                            Log.w(TAG, "Error writing component notifyId $notifyId (${e.javaClass.simpleName})")
                            emitProgress(notifyId, InstallError("Download Error"))
                            throw e
                        }
                    }
                }
                if (!restartWithFreshSession) break
            }
            Log.w(TAG, "installPackagesInternal pendingSessions size: ${SessionResultReceiver.pendingSessions.size}")
            val onResult = SessionResultReceiver.OnResult(
                    onSuccess = {
                        deferred.complete(Unit)
                        emitProgress(notifyId, InstallComplete)
                    },
                    onFailure = { message ->
                        deferred.completeExceptionally(PackageInstallFailureException(message ?: "UNKNOWN"))
                        emitProgress(notifyId, InstallError(message ?: "UNKNOWN"))
                    }
            )
            registeredCallback = onResult
            SessionResultReceiver.pendingSessions[sessionId] = onResult
            val intent = Intent(this, SessionResultReceiver::class.java)
            intent.putExtra(SessionResultReceiver.KEY_NOTIFY_ID, notifyId)
            intent.putExtra(SessionResultReceiver.KEY_PACKAGE_NAME, packageName)
            val pendingIntent = PendingIntentCompat.getBroadcast(
                    this, sessionId, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT, true
            )!!

            emitProgress(notifyId, CommitingSession)
            session!!.commit(pendingIntent.intentSender)
            committed = true
            onSessionCommitted(sessionId)
        }

        Log.d(TAG, "installPackages session commit")
        return deferred.await()
    } catch (e: Exception) {
        val reason = when (e) {
            is HttpDownloadException -> e.message ?: "Download failed"
            is PackageInstallFailureException -> e.message ?: "UNKNOWN"
            else -> e.javaClass.simpleName
        }
        Log.w(TAG, "Error installing packages for $packageName: $reason")
        emitProgress(notifyId, InstallError(reason))
        throw e
    } finally {
        if (sessionId != -1) {
            registeredCallback?.let { SessionResultReceiver.pendingSessions.remove(sessionId, it) }
            activeInstallSessionIds.remove(sessionId)
        }
        if (!committed) {
            if (session != null) {
                runCatching { session.abandon() }
            } else if (sessionId != -1) {
                runCatching { packageInstaller.abandonSession(sessionId) }
            }
        }
        session?.let {
            Log.d(TAG, "Closing install session $sessionId")
            runCatching { it.close() }
        }
    }
}

private fun Context.computeUniqueKey(packageName: String, componentNames: List<String>) : String {
    try {
        val packageInfo = packageManager.getPackageInfo(packageName, 0)
        if (packageInfo != null) {
            val versionCode = PackageInfoCompat.getLongVersionCode(
                    packageManager.getPackageInfo(packageName, 0)
            )
            return componentNames.joinToString(separator = "_", prefix = "${packageName}_${versionCode}")
        }
    } catch (e: PackageManager.NameNotFoundException) {
        Log.w(TAG, "Package not found", e)
    }
    return componentNames.joinToString(separator = "_", prefix = packageName)
}

private fun createNotificationId(packageName: String, components: List<PackageComponent>) : Int{
    val hash = (packageName + components.joinToString("") { it.componentName }).hashCode()
    return hash and Int.MAX_VALUE
}

/**
 * Configure Play Feature Delivery (`MODE_INHERIT_EXISTING`) split-install session params so
 * Android's PackageInstallerSession completes dynamic feature installs silently even when
 * another store (such as Aurora Store) holds API 34+ update ownership of [packageName] (CYC-4230).
 *
 * PackageInstallerService allows callers holding `INSTALL_PACKAGES` to set `installerPackageName`
 * on the session to the existing `updateOwnerPackageName`; `computeUserActionRequirement` then
 * sees `updateOwner == session.installerPackageName` and skips `USER_ACTION_REQUIRED_UPDATE_OWNERSHIP`
 * while preserving the original store as update owner.
 */
@RequiresApi(21)
internal fun Context.configureSplitInstallSessionParams(
        params: SessionParams,
        packageName: String,
        hasInstallPackagesPermission: Boolean =
            checkSelfPermission("android.permission.INSTALL_PACKAGES") == PackageManager.PERMISSION_GRANTED,
        updateOwnerResolver: (String) -> String? = { targetPackage ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                runCatching { packageManager.getInstallSourceInfo(targetPackage).updateOwnerPackageName }.getOrNull()
            } else {
                null
            }
        },
) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        params.setRequireUserAction(SessionParams.USER_ACTION_NOT_REQUIRED)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && hasInstallPackagesPermission) {
        val updateOwner = updateOwnerResolver(packageName)
        if (!updateOwner.isNullOrEmpty() && updateOwner != this.packageName) {
            params.setInstallerPackageName(updateOwner)
        }
    }
}

/**
 * Look up an idle, unsealed reusable session created by this process for [key].
 * On API 34+, `mySessions` filters by `installerPackageName == callingPackage`, which omits
 * sessions attributed to an external update owner (e.g. `com.aurora.store`), so inspect
 * `allSessions` matched by [callingUid] (`SessionInfo.getInstallerUid` requires API 34+,
 * matching [configureSplitInstallSessionParams]). Active or sealed sessions (another writer or
 * already committed) are never reused.
 */
@RequiresApi(21)
internal fun PackageInstaller.findReusableSession(
        key: String,
        callingUid: Int = Process.myUid(),
        excludedSessionIds: Set<Int> = activeInstallSessionIds,
): PackageInstaller.SessionInfo? {
    val candidates = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        allSessions.filter { it.installerUid == callingUid }
    } else {
        mySessions
    }
    return candidates.firstOrNull { info ->
        info.appLabel == key &&
            info.sessionId !in excludedSessionIds &&
            !info.isActive &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !info.isSealed)
    }
}
