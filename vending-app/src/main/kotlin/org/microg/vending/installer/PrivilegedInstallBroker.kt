/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.vending.installer

import android.content.IntentSender
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageInstaller.SessionParams
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

@RequiresApi(21)
internal interface PrivilegedSessionGateway {
    fun createSession(params: SessionParams): Int
    fun openWrite(sessionId: Int, splitName: String, sizeBytes: Long): OutputStream
    fun fsyncAndCloseWrite(sessionId: Int, stream: OutputStream)
    fun commitSession(sessionId: Int, statusReceiver: IntentSender)
    fun abandonSession(sessionId: Int)
    fun closeSession(sessionId: Int)
}

@RequiresApi(21)
internal class AndroidPrivilegedSessionGateway(
    private val packageInstaller: PackageInstaller,
) : PrivilegedSessionGateway {
    private val openSessions = ConcurrentHashMap<Int, PackageInstaller.Session>()

    override fun createSession(params: SessionParams): Int =
        packageInstaller.createSession(params)

    private fun getOrOpen(sessionId: Int): PackageInstaller.Session =
        openSessions.computeIfAbsent(sessionId) { packageInstaller.openSession(it) }

    override fun openWrite(sessionId: Int, splitName: String, sizeBytes: Long): OutputStream =
        getOrOpen(sessionId).openWrite(splitName, 0L, if (sizeBytes > 0L) sizeBytes else -1L)

    override fun fsyncAndCloseWrite(sessionId: Int, stream: OutputStream) {
        val session = openSessions[sessionId]
        try {
            session?.fsync(stream)
        } finally {
            stream.close()
        }
    }

    override fun commitSession(sessionId: Int, statusReceiver: IntentSender) {
        val session = getOrOpen(sessionId)
        try {
            session.commit(statusReceiver)
        } finally {
            openSessions.remove(sessionId)
            runCatching { session.close() }
        }
    }

    override fun abandonSession(sessionId: Int) {
        val session = openSessions.remove(sessionId)
        if (session != null) {
            runCatching { session.abandon() }
            runCatching { session.close() }
        } else {
            runCatching { packageInstaller.abandonSession(sessionId) }
        }
    }

    override fun closeSession(sessionId: Int) {
        openSessions.remove(sessionId)?.let { runCatching { it.close() } }
    }
}

internal data class PrivilegedSplitInput(
    val name: String,
    val sizeBytes: Long,
    val openStream: () -> InputStream,
    val closeResource: () -> Unit,
)

@RequiresApi(21)
internal class PrivilegedInstallBroker(
    private val gateway: PrivilegedSessionGateway,
    private val statusIntentSenderFactory: (sessionId: Int, packageName: String) -> IntentSender,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    private data class InFlightInstall(
        val packageName: String,
        val callback: IPrivilegedInstallCallback,
        val usesCallerStatusReceiver: Boolean,
        val splits: List<PrivilegedSplitInput>,
        @Volatile var sessionId: Int = -1,
        @Volatile var committed: Boolean = false,
        @Volatile var cancelled: Boolean = false,
        @Volatile var job: Job? = null,
    )

    private val byPackage = ConcurrentHashMap<String, InFlightInstall>()
    private val bySessionId = ConcurrentHashMap<Int, InFlightInstall>()

    fun buildSessionParams(packageName: String, totalSize: Long): SessionParams =
        SessionParams(SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(packageName)
            if (totalSize > 0L) {
                setSize(totalSize)
            }
            setInstallLocation(PackageInfo.INSTALL_LOCATION_AUTO)
            if (sdkInt >= Build.VERSION_CODES.O && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                setInstallReason(PackageManager.INSTALL_REASON_USER)
            }
            if (sdkInt >= Build.VERSION_CODES.S && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(SessionParams.USER_ACTION_NOT_REQUIRED)
            }
            if (sdkInt >= Build.VERSION_CODES.TIRAMISU && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                setPackageSource(PackageInstaller.PACKAGE_SOURCE_STORE)
            }
            if (sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
            ) {
                setRequestUpdateOwnership(true)
                setApplicationEnabledSettingPersistent()
            }
            // Deliberately do NOT override installerPackageName: leaving it as com.android.vending
            // guarantees initiatingPackageName and installingPackageName resolve to
            // com.android.vending for both older and newer Pairip local checks (and updateOwner
            // on fresh installs; on updates after relinquishUpdateOwnership Android leaves
            // updateOwnerPackageName null, which still allows silent privileged updates).
        }

    fun install(
        packageName: String,
        totalSize: Long,
        splits: List<PrivilegedSplitInput>,
        callback: IPrivilegedInstallCallback,
        statusReceiver: IntentSender? = null,
    ) {
        if (packageName.isBlank() || splits.isEmpty() || splits.any { !isValidSplitName(it.name) }) {
            closeAll(splits)
            deliverResult(
                callback,
                packageName,
                PackageInstaller.STATUS_FAILURE_INVALID,
                "Invalid install request for $packageName",
                null,
            )
            return
        }

        val entry = InFlightInstall(
            packageName = packageName,
            callback = callback,
            usesCallerStatusReceiver = statusReceiver != null,
            splits = splits,
        )
        val previous = byPackage.putIfAbsent(packageName, entry)
        if (previous != null) {
            closeAll(splits)
            deliverResult(
                callback,
                packageName,
                PackageInstaller.STATUS_FAILURE_CONFLICT,
                "Install already in progress for $packageName",
                null,
            )
            return
        }

        entry.job = scope.launch(start = CoroutineStart.ATOMIC) {
            var sessionId = -1
            try {
                if (entry.cancelled) {
                    finishFailure(entry, PackageInstaller.STATUS_FAILURE_ABORTED, "Install cancelled", null)
                    return@launch
                }

                val params = buildSessionParams(packageName, totalSize)
                sessionId = gateway.createSession(params)
                entry.sessionId = sessionId
                bySessionId[sessionId] = entry

                if (entry.cancelled) {
                    runCatching { gateway.abandonSession(sessionId) }
                    finishFailure(entry, PackageInstaller.STATUS_FAILURE_ABORTED, "Install cancelled", null)
                    return@launch
                }

                for (split in splits) {
                    if (entry.cancelled) {
                        runCatching { gateway.abandonSession(sessionId) }
                        finishFailure(entry, PackageInstaller.STATUS_FAILURE_ABORTED, "Install cancelled", null)
                        return@launch
                    }
                    val out = gateway.openWrite(sessionId, split.name, split.sizeBytes)
                    try {
                        split.openStream().use { input ->
                            input.copyTo(out)
                        }
                    } finally {
                        gateway.fsyncAndCloseWrite(sessionId, out)
                    }
                }

                if (entry.cancelled) {
                    runCatching { gateway.abandonSession(sessionId) }
                    finishFailure(entry, PackageInstaller.STATUS_FAILURE_ABORTED, "Install cancelled", null)
                    return@launch
                }

                val sender = statusReceiver ?: statusIntentSenderFactory(sessionId, packageName)
                gateway.commitSession(sessionId, sender)
                entry.committed = true
                deliverCommitted(entry.callback, entry.packageName, sessionId)
            } catch (e: CancellationException) {
                if (sessionId != -1 && !entry.committed) {
                    runCatching { gateway.abandonSession(sessionId) }
                }
                finishFailure(entry, PackageInstaller.STATUS_FAILURE_ABORTED, "Install cancelled", null)
            } catch (e: Throwable) {
                if (sessionId != -1 && !entry.committed) {
                    runCatching { gateway.abandonSession(sessionId) }
                } else if (sessionId != -1) {
                    runCatching { gateway.closeSession(sessionId) }
                }
                if (entry.cancelled) {
                    finishFailure(entry, PackageInstaller.STATUS_FAILURE_ABORTED, "Install cancelled", null)
                } else {
                    val status = if (isOutOfStorage(e)) {
                        PackageInstaller.STATUS_FAILURE_STORAGE
                    } else {
                        PackageInstaller.STATUS_FAILURE
                    }
                    finishFailure(entry, status, e.message ?: e.javaClass.simpleName, e.stackTraceToString())
                }
            } finally {
                closeAll(splits)
            }
        }
    }

    fun cancel(packageName: String) {
        val entry = byPackage[packageName] ?: return
        if (entry.committed) return
        entry.cancelled = true
        val sid = entry.sessionId
        if (sid != -1 && !entry.committed) {
            runCatching { gateway.abandonSession(sid) }
        }
        entry.job?.cancel()
    }

    fun onSessionProgress(sessionId: Int, progress: Float) {
        val entry = bySessionId[sessionId] ?: return
        if (progress > 0f) {
            runCatching { entry.callback.onProgress(entry.packageName, progress) }
        }
    }

    fun onSessionFinished(sessionId: Int, success: Boolean) {
        if (sessionId == -1) return
        val entry = bySessionId[sessionId] ?: return
        if (!entry.usesCallerStatusReceiver) return
        if (!bySessionId.remove(sessionId, entry)) return
        byPackage.remove(entry.packageName, entry)
        val status = if (success) PackageInstaller.STATUS_SUCCESS else PackageInstaller.STATUS_FAILURE
        deliverResult(entry.callback, entry.packageName, status, null, null)
    }

    fun onSessionStatus(sessionId: Int, packageName: String?, status: Int, statusMessage: String?) {
        if (sessionId == -1) return
        val entry = bySessionId[sessionId] ?: return
        if (packageName != null && entry.packageName != packageName) {
            Log.w(TAG, "Ignoring status for sessionId=$sessionId: package mismatch ($packageName != ${entry.packageName})")
            return
        }
        if (!bySessionId.remove(sessionId, entry)) return
        byPackage.remove(entry.packageName, entry)

        val effectiveStatus = if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            runCatching { gateway.abandonSession(sessionId) }
            PackageInstaller.STATUS_FAILURE_BLOCKED
        } else {
            status
        }
        val effectiveMessage = if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            statusMessage ?: "Install unexpectedly required user confirmation"
        } else {
            statusMessage
        }
        deliverResult(entry.callback, entry.packageName, effectiveStatus, effectiveMessage, statusMessage)
    }

    fun shutdown() {
        val entries = byPackage.values.toList()
        for (entry in entries) {
            if (!entry.committed) {
                entry.cancelled = true
                val sid = entry.sessionId
                if (sid != -1 && !entry.committed) {
                    runCatching { gateway.abandonSession(sid) }
                }
                closeAll(entry.splits)
                entry.job?.cancel()
            }
        }
        byPackage.clear()
        bySessionId.clear()
        scope.cancel()
    }

    private fun finishFailure(
        entry: InFlightInstall,
        status: Int,
        message: String?,
        extra: String?,
    ) {
        if (entry.sessionId != -1) {
            bySessionId.remove(entry.sessionId, entry)
        }
        val removed = byPackage.remove(entry.packageName, entry)
        if (removed) {
            deliverResult(entry.callback, entry.packageName, status, message, extra)
        }
    }

    private fun deliverCommitted(
        callback: IPrivilegedInstallCallback,
        packageName: String,
        sessionId: Int,
    ) {
        runCatching {
            callback.onCommitted(packageName, sessionId)
        }.onFailure {
            Log.w(TAG, "Failed to notify commit for $packageName (sessionId=$sessionId)", it)
        }
    }

    private fun deliverResult(
        callback: IPrivilegedInstallCallback,
        packageName: String,
        status: Int,
        statusMessage: String?,
        extra: String?,
    ) {
        runCatching {
            callback.onResult(packageName, status, statusMessage, extra)
        }.onFailure {
            Log.w(TAG, "Failed to deliver install result for $packageName (status=$status)", it)
        }
    }

    companion object {
        private const val TAG = "PrivilegedInstallBroker"
        const val PROTOCOL_VERSION = 1

        internal fun isValidSplitName(name: String): Boolean =
            name.isNotBlank() && !name.contains('/') && !name.contains('\\') && !name.contains("..")

        internal fun isOutOfStorage(error: Throwable?): Boolean {
            var current: Throwable? = error
            while (current != null) {
                if (current is ErrnoException && current.errno == OsConstants.ENOSPC) {
                    return true
                }
                val msg = current.message.orEmpty()
                if (msg.contains("ENOSPC", ignoreCase = true) ||
                    msg.contains("No space left on device", ignoreCase = true)
                ) {
                    return true
                }
                current = current.cause
            }
            return false
        }

        private fun closeAll(splits: List<PrivilegedSplitInput>) {
            for (split in splits) {
                runCatching { split.closeResource() }
            }
        }
    }
}

@RequiresApi(21)
internal fun ParcelFileDescriptor.toSplitInput(name: String, sizeBytes: Long): PrivilegedSplitInput =
    PrivilegedSplitInput(
        name = name,
        sizeBytes = sizeBytes,
        openStream = { ParcelFileDescriptor.AutoCloseInputStream(this) },
        closeResource = { close() },
    )
