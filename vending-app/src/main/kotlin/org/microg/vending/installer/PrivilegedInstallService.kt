/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.vending.installer

import android.Manifest
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.IntentSender
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.PendingIntentCompat
import androidx.core.content.ContextCompat
import java.util.UUID

/**
 * Privileged background install broker in microG Companion (`com.android.vending`).
 *
 * Only callers holding `android.permission.INSTALL_PACKAGES` (e.g. Cyclon's preinstalled Aurora Store)
 * may bind or invoke this service. Because `com.android.vending` creates and commits the
 * `PackageInstaller.Session`, Android records `com.android.vending` as the initiating and
 * installing package (and update owner on fresh installs), satisfying Play Pairip local installer
 * checks (including API 30+ `useInitiatingPackageForLocalCheck`) without interactive dialogs or
 * background activity launches.
 */
@RequiresApi(21)
class PrivilegedInstallService : Service() {

    private lateinit var packageInstaller: PackageInstaller
    private lateinit var broker: PrivilegedInstallBroker
    private val receiverNonce = UUID.randomUUID().toString()

    private val sessionCallback = object : PackageInstaller.SessionCallback() {
        override fun onCreated(sessionId: Int) {}
        override fun onBadgingChanged(sessionId: Int) {}
        override fun onActiveChanged(sessionId: Int, active: Boolean) {}

        override fun onFinished(sessionId: Int, success: Boolean) {
            broker.onSessionFinished(sessionId, success)
        }

        override fun onProgressChanged(sessionId: Int, progress: Float) {
            broker.onSessionProgress(sessionId, progress)
        }
    }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_PRIVILEGED_INSTALL_STATUS) return
            if (intent.getStringExtra(EXTRA_NONCE) != receiverNonce) return

            val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
            val packageName = intent.getStringExtra(EXTRA_PACKAGE_NAME)
            val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
            val statusMessage = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
            Log.i(TAG, "Install status for $packageName (sessionId=$sessionId): status=$status msg=$statusMessage")
            broker.onSessionStatus(sessionId, packageName, status, statusMessage)
        }
    }

    private val binder = object : IPrivilegedInstallService.Stub() {
        override fun getProtocolVersion(): Int {
            enforceCallerAuthorized()
            return PrivilegedInstallBroker.PROTOCOL_VERSION
        }

        override fun installPackage(
            packageName: String?,
            versionCode: Long,
            displayName: String?,
            splitNames: Array<out String?>?,
            splitFds: Array<out ParcelFileDescriptor?>?,
            splitSizes: LongArray?,
            totalSize: Long,
            statusReceiver: IntentSender?,
            callback: IPrivilegedInstallCallback?,
        ) {
            try {
                enforceCallerAuthorized()
            } catch (e: SecurityException) {
                closeFds(splitFds)
                throw e
            }

            if (callback == null) {
                closeFds(splitFds)
                throw IllegalArgumentException("Install callback must not be null")
            }

            val pkg = packageName.orEmpty()
            if (pkg.isBlank() || splitNames == null || splitFds == null || splitSizes == null ||
                splitNames.isEmpty() || splitNames.size != splitFds.size || splitNames.size != splitSizes.size
            ) {
                closeFds(splitFds)
                runCatching {
                    callback.onResult(
                        pkg,
                        PackageInstaller.STATUS_FAILURE_INVALID,
                        "Malformed split arguments for $pkg",
                        null,
                    )
                }
                return
            }

            val splits = ArrayList<PrivilegedSplitInput>(splitNames.size)
            for (i in splitNames.indices) {
                val name = splitNames[i]
                val fd = splitFds[i]
                if (name.isNullOrBlank() || fd == null) {
                    closeFds(splitFds)
                    runCatching {
                        callback.onResult(
                            pkg,
                            PackageInstaller.STATUS_FAILURE_INVALID,
                            "Missing split name or FD at index $i for $pkg",
                            null,
                        )
                    }
                    return
                }
                splits.add(fd.toSplitInput(name, splitSizes[i]))
            }

            Log.i(TAG, "Accepted privileged install for $pkg (vc=$versionCode, splits=${splits.size}, totalSize=$totalSize)")
            val identity = Binder.clearCallingIdentity()
            try {
                broker.install(pkg, totalSize, splits, callback, statusReceiver)
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
        }

        override fun cancelInstall(packageName: String?) {
            enforceCallerAuthorized()
            val pkg = packageName ?: return
            val identity = Binder.clearCallingIdentity()
            try {
                broker.cancel(pkg)
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        packageInstaller = packageManager.packageInstaller
        broker = PrivilegedInstallBroker(
            gateway = AndroidPrivilegedSessionGateway(packageInstaller),
            statusIntentSenderFactory = { sessionId, pkg ->
                val intent = Intent(ACTION_PRIVILEGED_INSTALL_STATUS).apply {
                    setPackage(packageName)
                    putExtra(EXTRA_NONCE, receiverNonce)
                    putExtra(EXTRA_PACKAGE_NAME, pkg)
                    addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                }
                PendingIntentCompat.getBroadcast(
                    this,
                    sessionId,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT,
                    true,
                )!!.intentSender
            },
        )
        ContextCompat.registerReceiver(
            this,
            statusReceiver,
            IntentFilter(ACTION_PRIVILEGED_INSTALL_STATUS),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        packageInstaller.registerSessionCallback(sessionCallback, Handler(Looper.getMainLooper()))
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        runCatching { packageInstaller.unregisterSessionCallback(sessionCallback) }
        runCatching { unregisterReceiver(statusReceiver) }
        broker.shutdown()
        super.onDestroy()
    }

    private fun enforceCallerAuthorized() {
        if (checkCallingPermission(Manifest.permission.INSTALL_PACKAGES) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("Caller uid=${Binder.getCallingUid()} lacks android.permission.INSTALL_PACKAGES")
        }
    }

    private fun closeFds(fds: Array<out ParcelFileDescriptor?>?) {
        fds?.forEach { fd -> runCatching { fd?.close() } }
    }

    companion object {
        private const val TAG = "PrivilegedInstallService"
        const val ACTION_PRIVILEGED_INSTALL = "org.microg.vending.action.PRIVILEGED_INSTALL"
        private const val ACTION_PRIVILEGED_INSTALL_STATUS = "org.microg.vending.installer.PRIVILEGED_INSTALL_STATUS"
        private const val EXTRA_PACKAGE_NAME = "package_name"
        private const val EXTRA_NONCE = "nonce"
    }
}
