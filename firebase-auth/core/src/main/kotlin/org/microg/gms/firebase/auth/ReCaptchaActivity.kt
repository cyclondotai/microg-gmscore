/*
 * SPDX-FileCopyrightText: 2020, microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.firebase.auth

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.Intent.*
import android.os.Bundle
import android.os.ResultReceiver
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.appcompat.app.AppCompatActivity
import org.microg.gms.firebase.auth.core.R
import org.microg.gms.profile.Build
import org.microg.gms.profile.ProfileManager
import kotlin.coroutines.suspendCoroutine

class ReCaptchaActivity : AppCompatActivity() {
    private val receiver: ResultReceiver?
        get() = intent.getParcelableExtra(EXTRA_RESULT_RECEIVER)
    private val hostname: String
        get() = intent.getStringExtra(EXTRA_HOSTNAME) ?: "localhost:5000"
    private var finished = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedInstanceState?.getParcelable<Intent>("request")?.let { setIntent(it) }
        openWebsite()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putParcelable("request", intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // REORDER_TO_FRONT can reuse a challenge that the user left via Home.
        if (!finished) receiver?.send(Activity.RESULT_CANCELED, null)
        setIntent(intent)
        finished = false
        closeWebsite()
        openWebsite()
    }

    private fun closeWebsite() {
        val view = findViewById<WebView>(R.id.web) ?: return
        (view.parent as? ViewGroup)?.removeView(view)
        view.destroy()
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    private fun openWebsite() {
        val apiKey = intent.getStringExtra(EXTRA_API_KEY) ?: return finishResult(Activity.RESULT_CANCELED)
        setContentView(R.layout.activity_recaptcha)
        val view = findViewById<WebView>(R.id.web)
        val settings = view.settings
        settings.javaScriptEnabled = true
        settings.useWideViewPort = false
        settings.setSupportZoom(false)
        settings.displayZoomControls = false
        settings.cacheMode = WebSettings.LOAD_NO_CACHE
        ProfileManager.ensureInitialized(this)
        settings.userAgentString = Build.generateWebViewUserAgentString(settings.userAgentString)
        view.addJavascriptInterface(ReCaptchaCallback(this), "MyCallback")
        val captcha = assets.open("recaptcha.html").bufferedReader().readText().replace("%apikey%", apiKey)
        view.loadDataWithBaseURL("https://$hostname/", captcha, null, null, "https://$hostname/")
    }

    fun finishResult(resultCode: Int, token: String? = null) {
        if (finished) return
        finished = true
        setResult(resultCode, token?.let { Intent().apply { putExtra(EXTRA_TOKEN, it) } })
        receiver?.send(resultCode, token?.let { Bundle().apply { putString(EXTRA_TOKEN, it) } })
        finish()
    }

    override fun onDestroy() {
        // A replacement activity still owns the request after rotation or reclamation.
        if (!finished && isFinishing) receiver?.send(Activity.RESULT_CANCELED, null)
        finished = true
        closeWebsite()
        super.onDestroy()
    }

    companion object {
        class ReCaptchaCallback(val activity: ReCaptchaActivity) {
            private val request = activity.intent

            @JavascriptInterface
            fun onReCaptchaToken(token: String) {
                activity.runOnUiThread {
                    // A callback from the previous WebView must never complete a retry.
                    if (activity.intent === request) activity.finishResult(Activity.RESULT_OK, token)
                }
            }
        }

        fun isSupported(context: Context): Boolean = true

        suspend fun awaitToken(context: Context, apiKey: String, hostname: String? = null) = suspendCoroutine<String?> { continuation ->
            val intent = Intent(context, ReCaptchaActivity::class.java)
            val resultReceiver = ReCaptchaResultReceiver(continuation)
            intent.putExtra(EXTRA_API_KEY, apiKey)
            intent.putExtra(EXTRA_RESULT_RECEIVER, resultReceiver)
            intent.putExtra(EXTRA_HOSTNAME, hostname)
            intent.addFlags(FLAG_ACTIVITY_NEW_TASK)
            intent.addFlags(FLAG_ACTIVITY_REORDER_TO_FRONT)
            intent.addFlags(FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            context.startActivity(intent)
        }
    }
}
