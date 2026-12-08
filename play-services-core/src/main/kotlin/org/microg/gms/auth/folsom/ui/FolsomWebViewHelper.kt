/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.auth.folsom.ui

import android.accounts.Account
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import org.microg.gms.accountaction.Reauthenticate
import org.microg.gms.accountaction.RetryFunction
import org.microg.gms.accountaction.initiateFromForegroundBlocking
import org.microg.gms.accountaction.resolveAuthErrorMessage
import org.microg.gms.auth.AuthConstants
import org.microg.gms.auth.AuthManager
import org.microg.gms.auth.AuthResponse
import org.microg.gms.auth.login.LoginActivity
import org.microg.gms.common.Constants.GMS_PACKAGE_NAME
import org.microg.gms.common.NotOkayException
import org.microg.gms.passwords.TrustedVaultRecoveryPolicy
import java.net.URLEncoder

private const val TAG = "FolsomWebViewHelper"

/** How signing the recovery page in went. */
internal sealed class FolsomSignIn {
    /** Load this URL; it signs the WebView in and continues to the recovery page. */
    class Load(val url: String) : FolsomSignIn()
    /** The account must be signed in again first; retry after this activity returns RESULT_OK. */
    class Resolve(val intent: Intent) : FolsomSignIn()
    object Failed : FolsomSignIn()
}

/** WebView setup and sign-in for the recovery page (GMS 26.45.31 WebViewFragment / its WebViewClient). */
internal object FolsomWebViewHelper {
    fun prepare(webView: WebView) {
        webView.settings.apply {
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
        }
    }

    /** GMS starts and ends every recovery with an empty cookie jar. */
    fun clearCookies() {
        CookieManager.getInstance().apply {
            removeAllCookies(null)
            flush()
        }
    }

    /** Blocking; run off the main thread. */
    fun signIn(context: Context, accountName: String, targetUrl: String): FolsomSignIn {
        val account = Account(accountName, AuthConstants.DEFAULT_ACCOUNT_TYPE)
        val manager = AuthManager(context, accountName, GMS_PACKAGE_NAME, "weblogin:continue=" + URLEncoder.encode(targetUrl, "UTF-8"))
        val response: AuthResponse? = try {
            manager.requestAuth(false)
        } catch (e: NotOkayException) {
            when (val resolution = e.message?.let { context.resolveAuthErrorMessage(it) }) {
                null -> null
                Reauthenticate -> return FolsomSignIn.Resolve(Intent(context, LoginActivity::class.java)
                    .putExtra(LoginActivity.EXTRA_RE_AUTH_ACCOUNT, account))
                else -> try {
                    resolution.initiateFromForegroundBlocking(context, account, object : RetryFunction<AuthResponse> {
                        override fun run(): AuthResponse = manager.requestAuth(false)
                    })
                } catch (_: Exception) { null }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Recovery sign-in failed: ${e::class.simpleName}")
            null
        }
        val url = response?.auth?.takeUnless { it.contains("WILL_NOT_SIGN_IN") } ?: return FolsomSignIn.Failed
        return FolsomSignIn.Load(url)
    }

    fun client(onPageFinished: () -> Unit, onMainFrameError: () -> Unit): WebViewClient = object : WebViewClient() {
        override fun onPageFinished(view: WebView, url: String?) {
            onPageFinished()
        }

        /** Called for main-frame failures only. */
        @Deprecated("Deprecated in Java")
        override fun onReceivedError(view: WebView, errorCode: Int, description: String?, failingUrl: String?) {
            Log.w(TAG, "WebViewClient.onReceivedError: errorCode:$errorCode")
            onMainFrameError()
        }

        @Deprecated("Deprecated in Java")
        override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
            if (!TrustedVaultRecoveryPolicy.opensInBrowser(url)) return false
            try {
                view.context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: ActivityNotFoundException) {
                Log.w(TAG, "Can't open url in a browser")
            }
            return true
        }
    }
}
