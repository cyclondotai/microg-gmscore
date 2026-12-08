/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.finsky.splitinstallservice

import android.os.Bundle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.play.core.splitinstall.protocol.ISplitInstallServiceCallback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class SplitInstallServiceTest {
    private class RecordingCallback : ISplitInstallServiceCallback.Stub() {
        var startedStatus: Int? = null
        var errorCode: Int? = null

        override fun onStartInstall(status: Int, bundle: Bundle) {
            startedStatus = status
        }

        override fun onInstallCompleted(status: Int, bundle: Bundle) = Unit
        override fun onCancelInstall(status: Int, bundle: Bundle) = Unit
        override fun onGetSessionState(status: Int, bundle: Bundle) = Unit
        override fun onError(bundle: Bundle) {
            errorCode = bundle.getInt("error_code")
        }

        override fun onGetSessionStates(list: MutableList<Bundle>) = Unit
        override fun onDeferredUninstall(bundle: Bundle) = Unit
        override fun onDeferredInstall(bundle: Bundle) = Unit
        override fun onDeferredLanguageInstall(bundle: Bundle) = Unit
        override fun onDeferredLanguageUninstall(bundle: Bundle) = Unit
    }

    private fun activeLifecycle(): Lifecycle {
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle get() = registry
        }
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        return owner.lifecycle
    }

    @Test
    fun startInstallReportsSuccessWhenSplitInstallFlowSucceeds() {
        val app = RuntimeEnvironment.getApplication()
        val callback = RecordingCallback()
        val service = SplitInstallServiceImpl(
            installManager = SplitInstallManager(app),
            context = app,
            lifecycle = activeLifecycle(),
            isSplitInstallEnabled = { true },
            resolveCallingPackage = { _, target -> target },
            runSplitInstall = { _, _ -> true },
        )

        service.startInstall("com.google.android.googlequicksearchbox", listOf(Bundle()), Bundle(), callback)
        ShadowLooper.idleMainLooper()

        assertEquals(CommonStatusCodes.SUCCESS, callback.startedStatus)
        assertNull(callback.errorCode)
    }

    @Test
    fun startInstallReportsPlayCoreErrorWhenSplitInstallFlowFails() {
        val app = RuntimeEnvironment.getApplication()
        val callback = RecordingCallback()
        val service = SplitInstallServiceImpl(
            installManager = SplitInstallManager(app),
            context = app,
            lifecycle = activeLifecycle(),
            isSplitInstallEnabled = { true },
            resolveCallingPackage = { _, target -> target },
            runSplitInstall = { _, _ -> false },
        )

        service.startInstall("com.google.android.googlequicksearchbox", listOf(Bundle()), Bundle(), callback)
        ShadowLooper.idleMainLooper()

        assertNull(callback.startedStatus)
        assertEquals(-100, callback.errorCode)
    }

    @Test
    fun startInstallReportsApiNotAvailableWhenDisabled() {
        val app = RuntimeEnvironment.getApplication()
        val callback = RecordingCallback()
        val service = SplitInstallServiceImpl(
            installManager = SplitInstallManager(app),
            context = app,
            lifecycle = activeLifecycle(),
            isSplitInstallEnabled = { false },
            resolveCallingPackage = { _, target -> target },
            runSplitInstall = { _, _ -> error("must not run when disabled") },
        )

        service.startInstall("com.google.android.googlequicksearchbox", listOf(Bundle()), Bundle(), callback)
        ShadowLooper.idleMainLooper()

        assertNull(callback.startedStatus)
        assertEquals(-5, callback.errorCode)
    }
}
