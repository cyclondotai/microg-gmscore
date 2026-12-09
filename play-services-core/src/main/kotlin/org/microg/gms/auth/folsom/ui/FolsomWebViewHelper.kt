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
import android.util.Base64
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
import org.microg.gms.auth.folsom.WebLoginCookie
import org.microg.gms.auth.folsom.WebLoginResponse
import org.microg.gms.auth.login.LoginActivity
import org.microg.gms.common.Constants.GMS_PACKAGE_NAME
import org.microg.gms.common.NotOkayException
import org.microg.gms.passwords.TrustedVaultRecoveryPolicy
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "FolsomWebViewHelper"

/** How signing the recovery page in went. */
internal sealed class FolsomSignIn {
    /** Set these cookies (URL, cookie) in an empty jar, then load [url]. */
    class Load(val url: String, val cookies: List<Pair<String, String>>) : FolsomSignIn()
    /** The account must be signed in again first; retry after this activity returns RESULT_OK. */
    class Resolve(val intent: Intent) : FolsomSignIn()
    object Failed : FolsomSignIn()
}

/** What a `weblogin:url=` token says. */
internal sealed class WebLogin {
    class Cookies(val cookies: List<Pair<String, String>>) : WebLogin()
    object SignInAgain : WebLogin()
    object Failed : WebLogin()
}

/** WebView setup and sign-in for the recovery page (GMS 26.45.31 WebViewFragment / its WebViewClient). */
internal object FolsomWebViewHelper {
    private const val STATUS_OK = 1
    private const val STATUS_ACCOUNT_FAILURES = 5
    private const val ACCOUNT_SIGN_IN_AGAIN = 2

    fun prepare(webView: WebView) {
        webView.settings.apply {
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
        }
    }

    /** The recovery that owns the process-wide cookie jar; claiming or releasing it moves this on. */
    private val cookieSession = AtomicLong()

    /** Claims the cookie jar for a new recovery, so an older recovery's late cleanup leaves this one's cookies alone. */
    fun claimCookies(): Long = cookieSession.incrementAndGet()

    /**
     * Like GMS, empties the jar before setting the sign-in cookies, then runs [then]. The removal is asynchronous, so
     * the cookies are set only once it has completed, and not at all if [session] no longer owns the jar. Main thread.
     */
    fun installCookies(session: Long, cookies: List<Pair<String, String>>, onSuperseded: () -> Unit = {}, then: () -> Unit) {
        if (cookieSession.get() != session) { onSuperseded(); return }
        val manager = CookieManager.getInstance()
        manager.removeAllCookies {
            if (cookieSession.get() != session) { onSuperseded(); return@removeAllCookies }
            for ((url, cookie) in cookies) manager.setCookie(url, cookie)
            manager.flush()
            then()
        }
    }

    /** GMS ends every recovery with an empty jar; only the recovery that still owns it empties it. Main thread. */
    fun releaseCookies(session: Long) {
        // Moving the session on also drops this recovery's own install still in flight.
        if (!cookieSession.compareAndSet(session, session + 1)) return
        CookieManager.getInstance().apply {
            removeAllCookies(null)
            flush()
        }
    }

    /**
     * Blocking; run off the main thread. As GMS does, asks for a `weblogin:url=` token for the page's origin, whose
     * answer is the cookies of a signed-in session; the page itself then loads with them.
     */
    fun signIn(context: Context, accountName: String, targetUrl: String): FolsomSignIn {
        val account = Account(accountName, AuthConstants.DEFAULT_ACCOUNT_TYPE)
        val reauthenticate = Intent(context, LoginActivity.ResultLoginActivity::class.java).putExtra(LoginActivity.EXTRA_RE_AUTH_ACCOUNT, account)
        val manager = AuthManager(context, accountName, GMS_PACKAGE_NAME, webLoginService(targetUrl))
        val response: AuthResponse? = try {
            manager.requestAuth(false)
        } catch (e: NotOkayException) {
            when (val resolution = e.message?.let { context.resolveAuthErrorMessage(it) }) {
                null -> null
                Reauthenticate -> return FolsomSignIn.Resolve(reauthenticate)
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
        val token = response?.auth ?: return FolsomSignIn.Failed
        return when (val login = webLoginCookies(token)) {
            is WebLogin.Cookies -> FolsomSignIn.Load(targetUrl, login.cookies)
            WebLogin.SignInAgain -> FolsomSignIn.Resolve(reauthenticate)
            WebLogin.Failed -> FolsomSignIn.Failed
        }
    }

    /** `weblogin:url=<scheme>://<host>` for each page, as GMS WebLoginHelper names it. */
    fun webLoginService(vararg urls: String): String {
        val query = Uri.Builder().apply {
            for (url in urls) {
                val uri = Uri.parse(url)
                require(!uri.scheme.isNullOrEmpty() && !uri.host.isNullOrEmpty()) { "Invalid URL" }
                appendQueryParameter("url", "${uri.scheme}://${uri.host}")
            }
        }.build().query
        return "weblogin:$query"
    }

    /** Decodes a `weblogin:url=` token into (URL, cookie) pairs for CookieManager.setCookie, as GMS sets them. */
    fun webLoginCookies(token: String): WebLogin {
        val result = try {
            WebLoginResponse.ADAPTER.decode(Base64.decode(token, Base64.URL_SAFE or Base64.NO_PADDING)).result
        } catch (_: Exception) { null } ?: return WebLogin.Failed
        return when (result.status) {
            STATUS_OK -> WebLogin.Cookies(result.cookies.mapNotNull(::cookie))
            STATUS_ACCOUNT_FAILURES ->
                if (result.accounts.any { it.status == ACCOUNT_SIGN_IN_AGAIN }) WebLogin.SignInAgain else WebLogin.Failed
            else -> {
                Log.w(TAG, "Recovery sign-in answered status ${result.status}")
                WebLogin.Failed
            }
        }
    }

    private fun cookie(cookie: WebLoginCookie): Pair<String, String>? {
        val host = cookie.host?.takeUnless { it.isEmpty() } ?: cookie.domain
        val name = cookie.name; val value = cookie.value_
        if (host.isNullOrEmpty() || name.isNullOrEmpty() || value.isNullOrEmpty()) return null
        val header = StringBuilder(name).append('=').append(value)
        if (cookie.httpOnly == true) header.append(";HttpOnly")
        if (cookie.secure == true) header.append(";Secure")
        if (!cookie.domain.isNullOrEmpty()) header.append(";Domain=").append(cookie.domain)
        if (!cookie.path.isNullOrEmpty()) header.append(";Path=").append(cookie.path)
        cookie.maxAge?.takeIf { it > 0 }?.let { header.append(";Max-Age=").append(it) }
        cookie.priority?.let { header.append(";Priority=").append(when (it) { 1 -> "LOW"; 2 -> "MEDIUM"; 3 -> "HIGH"; else -> "UNKNOWN_PRIORITY" }) }
        if (!cookie.sameSite.isNullOrEmpty()) header.append(";SameSite=").append(cookie.sameSite)
        if (!cookie.sameParty.isNullOrEmpty()) header.append(";SameParty")
        return (if (cookie.secure == true) "https://" else "http://") + host to header.toString()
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
