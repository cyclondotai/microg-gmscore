/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.ui

import android.app.Activity
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Looper
import android.os.ResultReceiver
import android.provider.Settings
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.firebase.auth.api.internal.IFirebaseAuthCallbacks
import com.google.firebase.auth.api.internal.SendVerificationCodeRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.firebase.auth.EXTRA_RESULT_RECEIVER
import org.microg.gms.firebase.auth.EXTRA_TOKEN
import org.microg.gms.firebase.auth.FirebaseAuthServiceImpl
import org.microg.gms.firebase.auth.ReCaptchaActivity
import org.microg.gms.firebase.auth.ReCaptchaOverlayService
import org.microg.tools.selfcheck.SelfCheckGroup.Result as CheckResult
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings
import org.robolectric.util.ReflectionHelpers
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class OverlayPermissionTest {
    @Test
    fun selfCheckReflectsChangesWithoutRequestingAccess() {
        val app = RuntimeEnvironment.getApplication()
        ShadowSettings.setCanDrawOverlays(false)
        assertEquals(CheckResult.Unknown, SelfCheckFragment.overlayResult(app))
        assertFalse(Settings.canDrawOverlays(app))
        ShadowSettings.setCanDrawOverlays(true)
        assertEquals(CheckResult.Positive, SelfCheckFragment.overlayResult(app))
        ShadowSettings.setCanDrawOverlays(false)
        assertEquals(CheckResult.Unknown, SelfCheckFragment.overlayResult(app))
    }

    @Test
    fun cancellingSeparateVerificationReturnsToCallerAndAllowsRetry() = checkCancellation(false)

    @Test
    fun cancellingOverlayReturnsToCallerAndUnbindsOnce() = checkCancellation(true)

    private fun checkCancellation(overlays: Boolean) {
        val app = RuntimeEnvironment.getApplication()
        ShadowSettings.setCanDrawOverlays(overlays)
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.STARTED }
        }
        val context = object : ContextWrapper(app) {
            var bound: Intent? = null
            var unbinds = 0
            override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
                bound = intent
                return true
            }
            override fun unbindService(connection: ServiceConnection) {
                unbinds++
                bound = null
            }
        }
        val service = FirebaseAuthServiceImpl(context, owner.lifecycle, app.packageName, null, "test")
        // Seed the domain cache to avoid a project lookup. Cancel before any WebView or SMS request.
        ReflectionHelpers.setField(service, "authorizedDomain", "example.invalid")
        val failures = mutableListOf<Int>()
        val callbacks = object : IFirebaseAuthCallbacks.Default() {
            override fun onFailure(status: Status) { failures.add(status.statusCode) }
        }

        repeat(2) { attempt ->
            service.sendVerificationCodeCompat(SendVerificationCodeRequest(), callbacks)
            shadowOf(Looper.getMainLooper()).idle()
            val intent = if (overlays) {
                checkNotNull(context.bound).also {
                    assertEquals(ReCaptchaOverlayService::class.java.name, it.component?.className)
                }
            } else {
                checkNotNull(shadowOf(app).nextStartedActivity).also {
                    assertEquals(ReCaptchaActivity::class.java.name, it.component?.className)
                    assertTrue(it.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
                }
            }
            assertEquals(attempt, failures.size)
            val receiver = checkNotNull(intent.getParcelableExtra(EXTRA_RESULT_RECEIVER, ResultReceiver::class.java))
            receiver.send(Activity.RESULT_CANCELED, null)
            receiver.send(Activity.RESULT_CANCELED, null)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(List(attempt + 1) { CommonStatusCodes.CANCELED }, failures)
            assertEquals(if (overlays) attempt + 1 else 0, context.unbinds)
        }
        owner.lifecycle.currentState = Lifecycle.State.DESTROYED
    }

    @Test
    fun separateScreenReturnsItsResultOnce() {
        val app = RuntimeEnvironment.getApplication()
        val results = mutableListOf<String?>()
        val launch = suspend { ReCaptchaActivity.awaitToken(app, "test", "example.invalid") }
        launch.startCoroutine(Continuation(EmptyCoroutineContext) { results.add(it.getOrThrow()) })
        val intent = checkNotNull(shadowOf(app).nextStartedActivity)
        val receiver = checkNotNull(intent.getParcelableExtra(EXTRA_RESULT_RECEIVER, ResultReceiver::class.java))
        receiver.send(Activity.RESULT_OK, Bundle().apply { putString(EXTRA_TOKEN, "fixture") })
        receiver.send(Activity.RESULT_CANCELED, null)
        assertEquals(listOf("fixture"), results)
    }
}
