/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.ui

import android.app.Activity
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.DeadObjectException
import android.os.Looper
import android.os.ResultReceiver
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowActivity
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

    @Test
    fun deadCallerIsNotCalledAgainAfterCancellation() = checkCancellation(false, deadCaller = true)

    private fun checkCancellation(overlays: Boolean, deadCaller: Boolean = false) {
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
            override fun onFailure(status: Status) {
                failures.add(status.statusCode)
                if (deadCaller) throw DeadObjectException()
            }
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
            assertEquals(List(attempt + 1) { 17058 }, failures)
            assertEquals(if (overlays) attempt + 1 else 0, context.unbinds)
        }
        owner.lifecycle.currentState = Lifecycle.State.DESTROYED
    }

    @Test
    fun overlayRemovesItsViewOnceWhenDeliveryTriggersUnbind() {
        val app = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildService(ReCaptchaOverlayService::class.java).create()
        val service = controller.get()
        val container = View(service)
        val results = mutableListOf<Int>()
        val removed = mutableListOf<View>()
        val windows = object : WindowManager by checkNotNull(app.getSystemService(WindowManager::class.java)) {
            override fun removeView(view: View) { removed.add(view) }
        }
        ReflectionHelpers.setField(service, "windowManager", windows)
        ReflectionHelpers.setField(service, "container", container)
        ReflectionHelpers.setField(service, "receiver", object : ResultReceiver(null) {
            override fun onReceiveResult(code: Int, data: Bundle?) {
                results.add(code)
                if (results.size == 1) service.onUnbind(null)
            }
        })
        service.finishResult(Activity.RESULT_CANCELED)
        service.finishResult(Activity.RESULT_OK, "late")
        assertEquals(listOf(Activity.RESULT_CANCELED), results)
        assertEquals(listOf(container), removed)
        controller.destroy()
    }

    // This suite has no packaged resources. Exercise onNewIntent without inflating a WebView.
    @Implements(ReCaptchaActivity::class)
    class NoWebsite : ShadowActivity() {
        @Implementation fun openWebsite() {}
        @Implementation fun closeWebsite() {}
    }

    @Test
    @Config(shadows = [NoWebsite::class])
    fun retryReplacesAnOpenChallengeAndIgnoresItsLateToken() {
        val app = RuntimeEnvironment.getApplication()
        val results = mutableListOf<Pair<Int, Int>>()
        fun request(id: Int) = Intent(app, ReCaptchaActivity::class.java).apply {
            putExtra(EXTRA_RESULT_RECEIVER, object : ResultReceiver(null) {
                override fun onReceiveResult(code: Int, data: Bundle?) { results.add(id to code) }
            })
        }
        val controller = Robolectric.buildActivity(ReCaptchaActivity::class.java, request(1))
        val staleCallback = ReCaptchaActivity.Companion.ReCaptchaCallback(controller.get())
        controller.newIntent(request(2))
        staleCallback.onReCaptchaToken("stale")
        assertEquals(listOf(1 to Activity.RESULT_CANCELED), results)
        controller.get().finishResult(Activity.RESULT_CANCELED)
        controller.get().finishResult(Activity.RESULT_CANCELED)
        assertEquals(listOf(1 to Activity.RESULT_CANCELED, 2 to Activity.RESULT_CANCELED), results)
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
