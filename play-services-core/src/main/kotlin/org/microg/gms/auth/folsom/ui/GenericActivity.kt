/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.auth.folsom.ui

import android.content.Intent
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import org.microg.gms.auth.folsom.FolsomAndroidAdmission
import org.microg.gms.auth.folsom.FolsomRecoveryRequest
import org.microg.gms.auth.folsom.FolsomRecoveryUrl
import org.microg.gms.auth.folsom.utils.FolsomDomainPolicy
import org.microg.gms.passwords.rejectsPasswordTouch
import java.util.UUID

/**
 * Folsom recovery (GMS 26.45.31 GenericActivity): key retrieval (operation 1), the degraded-recoverability fix (2)
 * and initial enrollment (4) run in Google's recovery page. As in GMS, nothing cancels the flow while the user
 * switches to another app for a second factor, rotates the phone or resizes the window; only the page, the back
 * key or a failure ends it. The window stays FLAG_SECURE and the account's Gaia ID is checked on every bridge call.
 */
class GenericActivity : AppCompatActivity() {
    /**
     * Signing the account in again for the page. Registered here rather than in the retained fragment, so a result
     * that arrives after this activity was recreated (LoginActivity on top) reaches the new instance.
     */
    private val reauthentication = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        (supportFragmentManager.findFragmentByTag(FRAGMENT_TAG) as? FolsomWebFragment)?.onReauthenticated(result.resultCode == RESULT_OK)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Before the retained fragment re-attaches, so a result it delivers then is never overwritten.
        setResult(RESULT_CANCELED)
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val name = intent.getStringExtra(EXTRA_ACCOUNT_NAME)
        val domain = intent.getStringExtra(EXTRA_SECURITY_DOMAIN)
        val fence = try { FolsomAndroidAdmission.account(this, name ?: throw SecurityException()) } catch (_: Exception) { null }
        val expected = intent.getStringExtra(EXTRA_ACCOUNT_ID)
        val operation = intent.getIntExtra(EXTRA_OPERATION, FolsomRecoveryUrl.OPERATION_START_KEY_RETRIEVAL)
        if (fence == null || domain == null || !FolsomDomainPolicy.valid(domain) || expected != null && expected != fence.userId ||
            operation !in SUPPORTED_OPERATIONS) {
            finishRecovery(RESULT_CANCELED, FolsomJsBridge.ERROR_INVALID_DATA); return
        }
        if (android.os.Build.VERSION.SDK_INT >= 26)
            window.decorView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        // A recreated activity finds the retained fragment, and with it the same WebView, already added.
        if (supportFragmentManager.findFragmentByTag(FRAGMENT_TAG) == null) {
            val request = FolsomRecoveryRequest(
                operation = operation,
                domain = domain,
                sessionId = intent.getStringExtra(EXTRA_SESSION_ID) ?: UUID.randomUUID().toString(),
                offerReset = intent.getBooleanExtra(EXTRA_OFFER_RESET, false),
                localKeyAvailable = intent.getBooleanExtra(EXTRA_LOCAL_KEY_AVAILABLE, false),
                inlineLskfConsentPossible = intent.getBooleanExtra(EXTRA_INLINE_LSKF_CONSENT, false),
                utmSource = intent.getStringExtra(EXTRA_UTM_SOURCE),
                utmMedium = intent.getStringExtra(EXTRA_UTM_MEDIUM),
                utmCampaign = intent.getStringExtra(EXTRA_UTM_CAMPAIGN),
            )
            // A page opened for a known password vault requires that vault to adopt recovered chromesync keys.
            val passwordParent = intent.getStringExtra(EXTRA_PASSWORD_PARENT)?.takeIf { domain == "chromesync" }
            supportFragmentManager.beginTransaction()
                .replace(android.R.id.content, FolsomWebFragment.newInstance(request, fence.name, passwordParent), FRAGMENT_TAG)
                .commit()
        }
    }

    /** Taps through an overlay never reach the recovery page. */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (rejectsPasswordTouch(event.flags)) return false
        return super.dispatchTouchEvent(event)
    }

    internal fun reauthenticate(intent: Intent) = reauthentication.launch(intent)

    internal fun finishRecovery(resultCode: Int, errorCode: Int?) {
        if (isFinishing) return
        if (resultCode != RESULT_OK && errorCode != null) setResult(resultCode, Intent().putExtra(EXTRA_ERROR_CODE, errorCode))
        else setResult(resultCode)
        finish()
    }

    companion object {
        const val EXTRA_ACCOUNT_NAME = "account_name"
        const val EXTRA_SECURITY_DOMAIN = "security_domain"
        const val EXTRA_OPERATION = "operation"
        const val EXTRA_SESSION_ID = "session_id"
        const val EXTRA_OFFER_RESET = "offer_reset"
        const val EXTRA_LOCAL_KEY_AVAILABLE = "local_key_available"
        const val EXTRA_INLINE_LSKF_CONSENT = "is_inline_lskf_consent_possible"
        const val EXTRA_UTM_SOURCE = "utm_source"
        const val EXTRA_UTM_MEDIUM = "utm_medium"
        const val EXTRA_UTM_CAMPAIGN = "utm_campaign"
        const val EXTRA_ACCOUNT_ID = "google_user_id"
        const val EXTRA_ERROR_CODE = "com.google.android.gms.auth.folsom.EXTRA_ERROR_CODE"
        /** microG: the password vault (Nigori parent) the recovery was opened for, when the opening page knew it. */
        const val EXTRA_PASSWORD_PARENT = "password_parent"
        private const val FRAGMENT_TAG = "webview_fragment"
        private val SUPPORTED_OPERATIONS = setOf(
            FolsomRecoveryUrl.OPERATION_START_KEY_RETRIEVAL,
            FolsomRecoveryUrl.OPERATION_DEGRADED_RECOVERABILITY_FIX,
            FolsomRecoveryUrl.OPERATION_INITIAL_ENROLLMENT,
        )
    }
}
