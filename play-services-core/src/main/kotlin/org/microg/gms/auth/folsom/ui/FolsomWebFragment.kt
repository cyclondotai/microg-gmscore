/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.auth.folsom.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.MutableContextWrapper
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.ProgressBar
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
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
import org.microg.gms.auth.folsom.ui.GenericActivity.Companion.EXTRA_SECURITY_DOMAIN
import org.microg.gms.auth.folsom.ui.GenericActivity.Companion.EXTRA_SESSION_ID
import org.microg.gms.auth.folsom.ui.GenericActivity.Companion.EXTRA_UTM_CAMPAIGN
import org.microg.gms.auth.folsom.ui.GenericActivity.Companion.EXTRA_UTM_MEDIUM
import org.microg.gms.auth.folsom.ui.GenericActivity.Companion.EXTRA_UTM_SOURCE
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

/**
 * The recovery WebView (GMS 26.45.31 WebViewFragment). The fragment and its WebView are retained, so switching to
 * another app for a second factor, rotating or resizing never discards the page or the keys it delivered.
 */
class FolsomWebFragment : Fragment(), FolsomBridgeHost {

    companion object {
        /** Bridge calls run in order, off the main thread, and outlive a finishing activity. */
        private val bridgeExecutor = Executors.newSingleThreadExecutor { Thread(it, "FolsomJsBridge") }

        internal fun newInstance(request: FolsomRecoveryRequest, accountName: String): FolsomWebFragment = FolsomWebFragment().apply {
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
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    private var progressBar: ProgressBar? = null
    private var pageShown = false
    private var targetUrl: String? = null
    private lateinit var accountName: String
    private lateinit var request: FolsomRecoveryRequest

    private val reauthenticate = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) signInAndLoad() else finish(Activity.RESULT_CANCELED, null)
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        retainInstance = true
        val args = requireArguments()
        accountName = args.getString(EXTRA_ACCOUNT_NAME).orEmpty()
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
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val root = FrameLayout(requireContext())
        root.setBackgroundColor(if (isDarkMode()) Color.BLACK else Color.WHITE)
        val progress = ProgressBar(requireContext())
        val size = (48 * resources.displayMetrics.density).toInt()
        root.addView(progress, FrameLayout.LayoutParams(size, size).apply { gravity = Gravity.CENTER })
        progressBar = progress
        val view = webView ?: createWebView()
        (view.parent as? ViewGroup)?.removeView(view)
        root.addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        if (pageShown) { progress.isVisible = false; view.isVisible = true }
        return root
    }

    @SuppressLint("JavascriptInterface", "AddJavascriptInterface")
    private fun createWebView(): WebView {
        val view = WebView(MutableContextWrapper(requireActivity()))
        FolsomWebViewHelper.prepare(view)
        val bridge = FolsomJsBridge(request.domain, RecoveryBackend(requireContext().applicationContext, accountName), this, bridgeExecutor)
        view.addJavascriptInterface(bridge, "mm")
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
        FolsomWebViewHelper.clearCookies()
        signInAndLoad()
        return view
    }

    private fun signInAndLoad() {
        val target = targetUrl ?: return
        val context = requireContext().applicationContext
        lifecycleScope.launch {
            when (val outcome = withContext(Dispatchers.IO) { FolsomWebViewHelper.signIn(context, accountName, target) }) {
                is FolsomSignIn.Load -> {
                    FolsomWebViewHelper.applyCookies(outcome.cookies)
                    webView?.loadUrl(outcome.url)
                }
                is FolsomSignIn.Resolve -> try { reauthenticate.launch(outcome.intent) }
                    catch (_: Exception) { finish(Activity.RESULT_CANCELED, FolsomJsBridge.ERROR_INVALID_DATA) }
                FolsomSignIn.Failed -> finish(Activity.RESULT_CANCELED, FolsomJsBridge.ERROR_INVALID_DATA)
            }
        }
    }

    private fun isDarkMode(): Boolean =
        resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    override fun deliverStatus(status: Int) {
        main.post { webView?.evaluateJavascript(FolsomJsBridge.statusScript(status), null) }
    }

    override fun finish(resultCode: Int, errorCode: Int?) {
        main.post { (activity as? GenericActivity)?.finishRecovery(resultCode, errorCode) }
    }

    override fun onDestroyView() {
        // Keep the retained WebView; only detach it from the old view hierarchy.
        webView?.let { (it.parent as? ViewGroup)?.removeView(it) }
        progressBar = null
        super.onDestroyView()
    }

    override fun onDestroy() {
        FolsomWebViewHelper.clearCookies()
        webView?.apply {
            stopLoading()
            removeJavascriptInterface("mm")
            destroy()
        }
        webView = null
        super.onDestroy()
    }

    private class RecoveryBackend(private val context: Context, private val accountName: String) : FolsomBridgeBackend {
        private val fence: FolsomAccountFence by lazy { FolsomAndroidAdmission.account(context, accountName) }
        override fun currentAccountId(): String { fence.check(); return fence.userId }
        override fun saveKeys(domain: String, keys: List<SharedKey>) = FolsomDirect.saveSharedKeys(context, fence, domain, keys)
        override fun setConsent(domain: String, consent: Boolean) { FolsomDirect.setConsent(context, fence, domain, consent) }
        override fun markKeysStale(domain: String) = FolsomDirect.markKeysStale(context, fence, domain)
        override fun joinSecurityDomain(domain: String, publicKey: ByteArray, type: Int) =
            FolsomDirect.joinSecurityDomain(context, fence, domain, publicKey, type)
        override fun promptForLskfConsent(domain: String) {
            FolsomDirect.promptForLskfConsent(context, fence, domain, caller = null, authorize = fence::check)
        }
    }
}
