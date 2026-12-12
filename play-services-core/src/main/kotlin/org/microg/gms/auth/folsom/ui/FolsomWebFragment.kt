/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.auth.folsom.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.MutableContextWrapper
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.ProgressBar
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.google.android.gms.auth.folsom.SharedKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.microg.gms.auth.folsom.FolsomAccountFence
import org.microg.gms.auth.folsom.FolsomAndroidAdmission
import org.microg.gms.auth.folsom.FolsomDirect
import org.microg.gms.auth.folsom.FolsomRecoveryRequest
import org.microg.gms.auth.folsom.FolsomRecoveryUrl
import org.microg.gms.auth.folsom.ui.GenericActivity.Companion.EXTRA_ACCOUNT_NAME
import org.microg.gms.auth.folsom.ui.GenericActivity.Companion.EXTRA_INLINE_LSKF_CONSENT
import org.microg.gms.auth.folsom.ui.GenericActivity.Companion.EXTRA_LOCAL_KEY_AVAILABLE
import org.microg.gms.auth.folsom.ui.GenericActivity.Companion.EXTRA_OFFER_RESET
import org.microg.gms.auth.folsom.ui.GenericActivity.Companion.EXTRA_OPERATION
import org.microg.gms.auth.folsom.ui.GenericActivity.Companion.EXTRA_PASSWORD_PARENT
import org.microg.gms.auth.folsom.ui.GenericActivity.Companion.EXTRA_SECURITY_DOMAIN
import org.microg.gms.auth.folsom.ui.GenericActivity.Companion.EXTRA_SESSION_ID
import org.microg.gms.auth.folsom.ui.GenericActivity.Companion.EXTRA_UTM_CAMPAIGN
import org.microg.gms.auth.folsom.ui.GenericActivity.Companion.EXTRA_UTM_MEDIUM
import org.microg.gms.auth.folsom.ui.GenericActivity.Companion.EXTRA_UTM_SOURCE
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

private const val TAG = "FolsomWebFragment"

/**
 * The recovery WebView (GMS 26.45.31 WebViewFragment). The fragment and its WebView are retained, so switching to
 * another app for a second factor, rotating or resizing never discards the page or the keys it delivered.
 */
class FolsomWebFragment : Fragment(), FolsomBridgeHost {

    companion object {
        /** Bridge calls run in order, off the main thread, and outlive a finishing activity. */
        private val bridgeExecutor = Executors.newSingleThreadExecutor { Thread(it, "FolsomJsBridge") }

        internal fun newInstance(request: FolsomRecoveryRequest, accountName: String, passwordParent: String? = null): FolsomWebFragment =
            FolsomWebFragment().apply {
                arguments = Bundle().apply {
                    putString(EXTRA_ACCOUNT_NAME, accountName)
                    putString(EXTRA_SECURITY_DOMAIN, request.domain)
                    putInt(EXTRA_OPERATION, request.operation)
                    putString(EXTRA_SESSION_ID, request.sessionId)
                    putBoolean(EXTRA_OFFER_RESET, request.offerReset)
                    putBoolean(EXTRA_LOCAL_KEY_AVAILABLE, request.localKeyAvailable)
                    putBoolean(EXTRA_INLINE_LSKF_CONSENT, request.inlineLskfConsentPossible)
                    putString(EXTRA_UTM_SOURCE, request.utmSource)
                    putString(EXTRA_UTM_MEDIUM, request.utmMedium)
                    putString(EXTRA_UTM_CAMPAIGN, request.utmCampaign)
                    putString(EXTRA_PASSWORD_PARENT, passwordParent)
                }
            }
    }

    private val main = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    private var bridgeScript: ScriptHandler? = null
    private var progressBar: ProgressBar? = null
    private var pageShown = false
    private var targetUrl: String? = null
    private var cookieSession: Long? = null
    /** A result reached while no activity was attached (recreation); delivered once one is. */
    private var pendingResult: Pair<Int, Int?>? = null
    /** A sign-in resolution reached while no activity was attached; launched once one is started. */
    private var pendingReauth: Intent? = null
    private lateinit var appContext: Context
    private lateinit var accountName: String
    private lateinit var request: FolsomRecoveryRequest
    private var passwordParent: String? = null

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        retainInstance = true
        appContext = requireContext().applicationContext
        val args = requireArguments()
        accountName = args.getString(EXTRA_ACCOUNT_NAME).orEmpty()
        passwordParent = args.getString(EXTRA_PASSWORD_PARENT)
        request = FolsomRecoveryRequest(
            operation = args.getInt(EXTRA_OPERATION, FolsomRecoveryUrl.OPERATION_START_KEY_RETRIEVAL),
            domain = args.getString(EXTRA_SECURITY_DOMAIN).orEmpty(),
            sessionId = args.getString(EXTRA_SESSION_ID) ?: UUID.randomUUID().toString(),
            offerReset = args.getBoolean(EXTRA_OFFER_RESET, false),
            localKeyAvailable = args.getBoolean(EXTRA_LOCAL_KEY_AVAILABLE, false),
            inlineLskfConsentPossible = args.getBoolean(EXTRA_INLINE_LSKF_CONSENT, false),
            utmSource = args.getString(EXTRA_UTM_SOURCE),
            utmMedium = args.getString(EXTRA_UTM_MEDIUM),
            utmCampaign = args.getString(EXTRA_UTM_CAMPAIGN),
        )
    }

    override fun onAttach(context: Context) {
        super.onAttach(context)
        // The retained WebView follows the current activity, so dialogs and pickers attach to the visible window.
        (webView?.context as? MutableContextWrapper)?.baseContext = context
        // Posted, so the recreated activity has finished onCreate before it finishes with this result.
        if (pendingResult != null) main.post { pendingResult?.let { (code, error) -> pendingResult = null; deliverResult(code, error) } }
    }

    override fun onStart() {
        super.onStart()
        pendingReauth?.let { pendingReauth = null; reauthenticate(it) }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val root = FrameLayout(requireContext())
        root.setBackgroundColor(if (isDarkMode()) Color.BLACK else Color.WHITE)
        val progress = ProgressBar(requireContext())
        val size = (48 * resources.displayMetrics.density).toInt()
        root.addView(progress, FrameLayout.LayoutParams(size, size).apply { gravity = Gravity.CENTER })
        progressBar = progress
        val view = webView ?: createWebView() ?: return root
        (view.parent as? ViewGroup)?.removeView(view)
        root.addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        if (pageShown) { progress.isVisible = false; view.isVisible = true }
        return root
    }

    private fun createWebView(): WebView? {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            Log.w(TAG, "WebView can't scope the recovery bridge to Google's pages")
            finish(Activity.RESULT_CANCELED, FolsomJsBridge.ERROR_PAGE_LOAD)
            return null
        }
        val view = WebView(MutableContextWrapper(requireActivity()))
        FolsomWebViewHelper.prepare(view)
        val bridge = FolsomJsBridge(request.domain, RecoveryBackend(appContext, accountName, passwordParent), this, bridgeExecutor)
        // Only the top frame of Google's own pages reaches the vault; the page may still navigate anywhere for sign-in.
        WebViewCompat.addWebMessageListener(view, FolsomJsBridge.LISTENER, FolsomJsBridge.ALLOWED_ORIGINS) { _, message, sourceOrigin, isMainFrame, _ ->
            bridge.receive(sourceOrigin.toString(), isMainFrame, message.data)
        }
        bridgeScript = WebViewCompat.addDocumentStartJavaScript(view, FolsomJsBridge.SHIM, FolsomJsBridge.ALLOWED_ORIGINS)
        view.webViewClient = FolsomWebViewHelper.client(
            onPageFinished = {
                progressBar?.isVisible = false
                webView?.isVisible = true
                pageShown = true
            },
            onMainFrameError = { finish(Activity.RESULT_CANCELED, FolsomJsBridge.ERROR_PAGE_LOAD) }
        )
        view.isVisible = false
        webView = view
        targetUrl = FolsomRecoveryUrl.build(request, Locale.getDefault().toLanguageTag(), isDarkMode())
        cookieSession = FolsomWebViewHelper.claimCookies()
        signInAndLoad()
        return view
    }

    private fun signInAndLoad() {
        val target = targetUrl ?: return
        val session = cookieSession ?: return
        lifecycleScope.launch {
            when (val outcome = withContext(Dispatchers.IO) { FolsomWebViewHelper.signIn(appContext, accountName, target) }) {
                // The jar is emptied first; the page loads only once the sign-in cookies are in it.
                is FolsomSignIn.Load -> FolsomWebViewHelper.installCookies(session, outcome.cookies,
                    onSuperseded = { finish(Activity.RESULT_CANCELED, FolsomJsBridge.ERROR_PAGE_LOAD) }) { webView?.loadUrl(outcome.url) }
                is FolsomSignIn.Resolve -> reauthenticate(outcome.intent)
                FolsomSignIn.Failed -> finish(Activity.RESULT_CANCELED, FolsomJsBridge.ERROR_INVALID_DATA)
            }
        }
    }

    /** The activity, which outlives none of a recreation, launches the sign-in and hands its result back here. */
    private fun reauthenticate(intent: Intent) {
        val host = activity as? GenericActivity
        if (host == null || !isAdded) { pendingReauth = intent; return }
        try { host.reauthenticate(intent) } catch (_: Exception) { finish(Activity.RESULT_CANCELED, FolsomJsBridge.ERROR_INVALID_DATA) }
    }

    internal fun onReauthenticated(signedIn: Boolean) {
        if (signedIn) signInAndLoad() else finish(Activity.RESULT_CANCELED, null)
    }

    private fun isDarkMode(): Boolean =
        resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    override fun deliverStatus(status: Int) {
        main.post {
            val view = webView ?: return@post
            if (FolsomJsBridge.allowedPage(view.url)) view.evaluateJavascript(FolsomJsBridge.statusScript(status), null)
        }
    }

    override fun finish(resultCode: Int, errorCode: Int?) {
        main.post { deliverResult(resultCode, errorCode) }
    }

    private fun deliverResult(resultCode: Int, errorCode: Int?) {
        val host = activity as? GenericActivity
        if (host == null || !isAdded) {
            // Recreation detached the activity; the first result waits for the next one.
            if (pendingResult == null) pendingResult = resultCode to errorCode
            return
        }
        host.finishRecovery(resultCode, errorCode)
    }

    override fun onDestroyView() {
        // Keep the retained WebView; only detach it from the old view hierarchy.
        webView?.let { (it.parent as? ViewGroup)?.removeView(it) }
        progressBar = null
        super.onDestroyView()
    }

    override fun onDestroy() {
        cookieSession?.let { FolsomWebViewHelper.releaseCookies(it) }
        cookieSession = null
        bridgeScript?.remove()
        bridgeScript = null
        webView?.apply {
            WebViewCompat.removeWebMessageListener(this, FolsomJsBridge.LISTENER)
            stopLoading()
            destroy()
        }
        webView = null
        super.onDestroy()
    }

    private class RecoveryBackend(private val context: Context, private val accountName: String,
        private val passwordParent: String?) : FolsomBridgeBackend {
        private val fence: FolsomAccountFence by lazy { FolsomAndroidAdmission.account(context, accountName) }
        override fun currentAccountId(): String { fence.check(); return fence.userId }
        override fun saveKeys(domain: String, keys: List<SharedKey>) = FolsomDirect.saveSharedKeys(context, fence, domain, keys, passwordParent)
        override fun setConsent(domain: String, consent: Boolean) { FolsomDirect.setConsent(context, fence, domain, consent) }
        override fun markKeysStale(domain: String) = FolsomDirect.markKeysStale(context, fence, domain)
        override fun joinSecurityDomain(domain: String, publicKey: ByteArray, type: Int) =
            FolsomDirect.joinSecurityDomain(context, fence, domain, publicKey, type)
        override fun promptForLskfConsent(domain: String) {
            FolsomDirect.promptForLskfConsent(context, fence, domain, caller = null, authorize = fence::check)
        }
    }
}
