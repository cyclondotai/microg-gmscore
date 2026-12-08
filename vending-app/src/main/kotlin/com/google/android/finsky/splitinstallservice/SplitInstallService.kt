/**
 * SPDX-FileCopyrightText: 2024 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.finsky.splitinstallservice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.android.vending.VendingPreferences
import com.google.android.play.core.splitinstall.protocol.ISplitInstallService
import com.google.android.play.core.splitinstall.protocol.ISplitInstallServiceCallback
import kotlinx.coroutines.launch
import org.microg.gms.common.PackageUtils
import org.microg.gms.profile.ProfileManager

private const val TAG = "SplitInstallService"

class SplitInstallService : LifecycleService() {

    private lateinit var splitInstallManager: SplitInstallManager

    override fun onCreate() {
        super.onCreate()
        ProfileManager.ensureInitialized(this)
        splitInstallManager = SplitInstallManager(this)
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return SplitInstallServiceImpl(splitInstallManager, this, lifecycle).asBinder()
    }

    override fun onDestroy() {
        splitInstallManager.release()
        super.onDestroy()
    }
}

class SplitInstallServiceImpl(
    private val installManager: SplitInstallManager,
    private val context: Context,
    override val lifecycle: Lifecycle,
    private val isSplitInstallEnabled: (Context) -> Boolean = VendingPreferences::isSplitInstallEnabled,
    private val resolveCallingPackage: (Context, String) -> String = { ctx, target ->
        PackageUtils.getAndCheckCallingPackage(ctx, target)!!
    },
    private val runSplitInstall: suspend (String, List<Bundle>) -> SplitInstallOutcome = installManager::splitInstallFlow,
    private val publishSessionState: (String, Bundle) -> Unit = installManager::publishSessionState,
) : ISplitInstallService.Stub(),
    LifecycleOwner {

    private fun errorBundle(errorCode: Int): Bundle =
        Bundle().apply { putInt(KEY_ERROR_CODE, errorCode) }

    override fun startInstall(targetPackage: String, splits: List<Bundle>, bundle0: Bundle, callback: ISplitInstallServiceCallback) {
        val packageName = resolveCallingPackage(context, targetPackage)
        Log.d(TAG, "startInstall(${splits.joinToString()}) called for $targetPackage")
        if (isSplitInstallEnabled(context)) {
            lifecycleScope.launch {
                val outcome = runSplitInstall(packageName, splits)
                Log.d(TAG, "startInstall outcome ${outcome.javaClass.simpleName} for $targetPackage")
                when (outcome) {
                    is SplitInstallOutcome.AlreadyInstalled -> {
                        // Play Core reserves sessionId == 0 for modules already installed at request time.
                        runCatching { callback.onStartInstall(0, Bundle()) }
                    }
                    is SplitInstallOutcome.Installed -> {
                        // Deliver the nonzero sessionId to startInstall BEFORE broadcasting the terminal state.
                        runCatching { callback.onStartInstall(outcome.sessionId, Bundle()) }
                        publishSessionState(packageName, outcome.stateBundle)
                    }
                    is SplitInstallOutcome.Failed -> {
                        runCatching { callback.onError(errorBundle(outcome.errorCode)) }
                    }
                }
            }
        } else {
            Log.w(TAG, "startInstall rejected for $packageName, service is disabled")
            runCatching {
                callback.onError(errorBundle(SPLIT_INSTALL_ERROR_API_NOT_AVAILABLE))
            }
        }
    }

    override fun completeInstalls(targetPackage: String, sessionId: Int, bundle0: Bundle, callback: ISplitInstallServiceCallback) {
        val packageName = resolveCallingPackage(context, targetPackage)
        Log.w(TAG, "completeInstalls($sessionId) called for $packageName, but is not implemented")
    }

    override fun cancelInstall(targetPackage: String, sessionId: Int, callback: ISplitInstallServiceCallback) {
        val packageName = resolveCallingPackage(context, targetPackage)
        Log.w(TAG, "cancelInstall($sessionId) called for $packageName, but is not implemented")
    }

    override fun getSessionState(targetPackage: String, sessionId: Int, callback: ISplitInstallServiceCallback) {
        val packageName = resolveCallingPackage(context, targetPackage)
        lifecycleScope.launch {
            val state = installManager.getSessionState(packageName, sessionId)
            if (state != null) {
                runCatching { callback.onGetSessionState(sessionId, state) }
            } else {
                runCatching { callback.onError(errorBundle(SPLIT_INSTALL_ERROR_SESSION_NOT_FOUND)) }
            }
        }
    }

    override fun getSessionStates(targetPackage: String, callback: ISplitInstallServiceCallback) {
        val packageName = resolveCallingPackage(context, targetPackage)
        lifecycleScope.launch {
            val states = installManager.getSessionStates(packageName)
            runCatching { callback.onGetSessionStates(ArrayList(states)) }
        }
    }

    override fun splitRemoval(targetPackage: String, splits: List<Bundle>, callback: ISplitInstallServiceCallback) {
        val packageName = resolveCallingPackage(context, targetPackage)
        Log.w(TAG, "splitRemoval(${splits.joinToString()}) called for $packageName, but is not implemented")
    }

    override fun splitDeferred(targetPackage: String, splits: List<Bundle>, bundle0: Bundle, callback: ISplitInstallServiceCallback) {
        val packageName = resolveCallingPackage(context, targetPackage)
        Log.w(TAG, "splitDeferred(${splits.joinToString()}) called for $packageName, but is not implemented")
        runCatching { callback.onDeferredInstall(Bundle()) }
    }

    override fun getSessionState2(targetPackage: String, sessionId: Int, callback: ISplitInstallServiceCallback) {
        getSessionState(targetPackage, sessionId, callback)
    }

    override fun getSessionStates2(targetPackage: String, callback: ISplitInstallServiceCallback) {
        getSessionStates(targetPackage, callback)
    }

    override fun getSplitsAppUpdate(targetPackage: String, callback: ISplitInstallServiceCallback) {
        val packageName = resolveCallingPackage(context, targetPackage)
        Log.w(TAG, "getSplitsAppUpdate() called for $packageName, but is not implemented")
    }

    override fun completeInstallAppUpdate(targetPackage: String, callback: ISplitInstallServiceCallback) {
        val packageName = resolveCallingPackage(context, targetPackage)
        Log.w(TAG, "completeInstallAppUpdate() called for $packageName, but is not implemented")
    }

    override fun languageSplitInstall(targetPackage: String, splits: List<Bundle>, bundle0: Bundle, callback: ISplitInstallServiceCallback) {
        val packageName = resolveCallingPackage(context, targetPackage)
        Log.w(TAG, "languageSplitInstall(${splits.joinToString()}) called for $packageName, but is not implemented")
    }

    override fun languageSplitUninstall(targetPackage: String, splits: List<Bundle>, callback: ISplitInstallServiceCallback) {
        val packageName = resolveCallingPackage(context, targetPackage)
        Log.w(TAG, "languageSplitUninstall(${splits.joinToString()}) called for $packageName, but is not implemented")
    }

}
