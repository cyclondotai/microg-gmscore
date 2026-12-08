/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.contactkeys

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import org.microg.gms.contactkeys.KeyVerifierRoutes.PARAM_ACCOUNT
import org.microg.gms.contactkeys.KeyVerifierRoutes.PARAM_LOOKUP_KEY
import org.microg.gms.contactkeys.KeyVerifierRoutes.PARAM_PACKAGE_NAME
import org.microg.gms.contactkeys.VerificationResult.Outcome

private const val TAG = "GmsContactKeys"

/**
 * Scans a contact's verification code and verifies the keys of the contact (or account) the screen was opened for;
 * opened for nobody, it verifies the one contact the code matches. Codes scanned one after another count together,
 * for contacts whose keys fill several codes. Without a camera the 60-digit comparison codes do the same.
 */
class ScanQrCodeActivity : ComponentActivity() {
    private lateinit var environment: KeyVerifierEnvironment
    private lateinit var target: VerificationTarget
    private lateinit var scannerFrame: FrameLayout
    private lateinit var cameraUnavailable: TextView
    private lateinit var allowCamera: View
    private lateinit var status: TextView
    private lateinit var comparisons: LinearLayout
    private var scanner: QrScanner? = null
    private var sequencePageCount = 0
    private val sequencePages = linkedMapOf<Int, List<ScannedAccount>>()
    private var lastText: String? = null
    private var busy = false
    private val keyObserver: (String, Collection<String>) -> Unit = { _, _ ->
        runOnUiThread {
            if (!isDestroyed && !busy) {
                lastText = null
                loadComparisons()
            }
        }
    }

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startScanner() else showCameraUnavailable(KeyVerifierText.SCAN_NO_PERMISSION, canAsk = true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        environment = KeyVerifierEnvironment.get(this)
        title = KeyVerifierText.SCAN_TITLE
        val data = intent?.data
        target = VerificationTarget.of(
            KeyVerifierRoutes.param(data, PARAM_LOOKUP_KEY), KeyVerifierRoutes.param(data, PARAM_PACKAGE_NAME), KeyVerifierRoutes.param(data, PARAM_ACCOUNT)
        )

        val column = screenColumn()
        column.title(KeyVerifierText.SCAN_TITLE)
        column.label(KeyVerifierText.SCAN_HINT, KeyVerifierTags.HINT)
        scannerFrame = FrameLayout(this).apply {
            tag = KeyVerifierTags.SCANNER
            visibility = View.GONE
        }
        val side = minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels) * 3 / 4
        column.addView(scannerFrame, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, side))
        cameraUnavailable = column.label("", KeyVerifierTags.CAMERA_UNAVAILABLE).apply { visibility = View.GONE }
        allowCamera = column.action(KeyVerifierText.SCAN_ALLOW_CAMERA, KeyVerifierTags.ALLOW_CAMERA) { cameraPermission.launch(Manifest.permission.CAMERA) }
            .apply { visibility = View.GONE }
        status = column.label("", KeyVerifierTags.STATUS, bold = true).apply { visibility = View.GONE }
        column.label(KeyVerifierText.COMPARE_TITLE, sizeSp = 20f, bold = true)
        column.label(KeyVerifierText.COMPARE_HINT)
        comparisons = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            tag = KeyVerifierTags.COMPARISONS
        }
        column.addView(comparisons, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        column.action(KeyVerifierText.SHOW_MY_CODE, KeyVerifierTags.SHOW_MY_CODE) {
            startActivity(KeyVerifierRoutes.showIntent(this, (target as? VerificationTarget.Account)?.packageName))
            finish()
        }
        column.action(KeyVerifierText.DONE, KeyVerifierTags.DONE) { finish() }

        if (savedInstanceState == null) announceLaunch()
        when {
            !packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) -> showCameraUnavailable(KeyVerifierText.SCAN_NO_CAMERA, canAsk = false)
            checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED -> startScanner()
            savedInstanceState == null -> cameraPermission.launch(Manifest.permission.CAMERA)
            else -> showCameraUnavailable(KeyVerifierText.SCAN_NO_PERMISSION, canAsk = true)
        }
        loadComparisons()
    }

    override fun onStart() {
        super.onStart()
        environment.listeners.addLocalObserver(keyObserver)
    }

    override fun onStop() {
        environment.listeners.removeLocalObserver(keyObserver)
        super.onStop()
    }

    private fun startScanner() {
        if (scanner != null) return
        cameraUnavailable.visibility = View.GONE
        allowCamera.visibility = View.GONE
        val created = runCatching { environment.scanner(this) }.onFailure { Log.w(TAG, "Camera scanner failed", it) }.getOrNull()
            ?: return showCameraUnavailable(KeyVerifierText.SCAN_NO_CAMERA, canAsk = false)
        scanner = created
        scannerFrame.addView(created.view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        scannerFrame.visibility = View.VISIBLE
        created.start(::onScannedText) { error ->
            Log.w(TAG, "Camera scanner initialization failed", error)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                scannerFrame.removeAllViews()
                scannerFrame.visibility = View.GONE
                scanner = null
                showCameraUnavailable(KeyVerifierText.SCAN_NO_CAMERA, canAsk = false)
            }
        }
    }

    private fun showCameraUnavailable(message: String, canAsk: Boolean) {
        cameraUnavailable.text = message
        cameraUnavailable.visibility = View.VISIBLE
        allowCamera.visibility = if (canAsk) View.VISIBLE else View.GONE
    }

    /** Text the scanner read. The same code again, or a code while one is being checked, is skipped. */
    internal fun onScannedText(text: String) {
        if (busy || isFinishing || text == lastText) return
        lastText = text
        val decoded = try {
            ContactKeyQrCodec.decodePage(text)
        } catch (e: ContactKeyQrCodec.InvalidCode) {
            Log.d(TAG, "Not a verification code: ${e.message}")
            return showStatus(KeyVerifierText.SCAN_INVALID)
        }
        busy = true
        showStatus(KeyVerifierText.SCAN_CHECKING)
        // Fresh single-page codes or a changed sequence count reset prior pages so stale evidence is never reused.
        val nextPages = if (decoded.pageCount <= 1 || decoded.pageCount != sequencePageCount || decoded.page in sequencePages) {
            linkedMapOf(decoded.page to decoded.accounts)
        } else {
            LinkedHashMap(sequencePages).apply { put(decoded.page, decoded.accounts) }
        }
        val completeSequence = decoded.pageCount <= 1 || nextPages.size >= decoded.pageCount
        val all = nextPages.values.flatten()
        val forTarget = target
        environment.background.execute {
            val result = runCatching { environment.verifier.verify(all, forTarget, failUnlisted = completeSequence) }
            runOnUiThread {
                busy = false
                if (isDestroyed) return@runOnUiThread
                result.onSuccess { onVerified(decoded, nextPages, completeSequence, it) }.onFailure {
                    Log.w(TAG, "Verification failed", it)
                    lastText = null
                    showStatus(KeyVerifierText.SCAN_ERROR)
                }
            }
        }
    }

    private fun onVerified(
        decoded: ContactKeyQrCodec.DecodedQrPage,
        pages: Map<Int, List<ScannedAccount>>,
        completeSequence: Boolean,
        result: VerificationResult,
    ) {
        if (completeSequence) {
            sequencePageCount = 0
            sequencePages.clear()
        } else {
            sequencePageCount = decoded.pageCount
            sequencePages.clear()
            sequencePages.putAll(pages)
        }
        // A screen opened for nobody stays with the contact the first matching code was for.
        if (target == VerificationTarget.Unknown && result.target != null && result.accounts.isNotEmpty()) {
            target = result.target
            loadComparisons()
        } else if (result.accounts.isNotEmpty()) {
            loadComparisons()
        }
        if (!completeSequence && result.outcome != Outcome.NO_MATCHING_KEYS) {
            showStatus(KeyVerifierText.scanProgress(pages.size, decoded.pageCount))
        } else {
            showStatus(describe(result.outcome))
        }
    }

    private fun showStatus(message: String) {
        status.text = message
        status.visibility = View.VISIBLE
    }

    private fun loadComparisons() {
        val forTarget = target
        if (forTarget == VerificationTarget.Unknown) return showComparisons(emptyList())
        environment.background.execute {
            val result = runCatching { environment.verifier.comparisons(forTarget) }.onFailure { Log.w(TAG, "Comparison codes failed", it) }
            runOnUiThread { if (!isDestroyed) showComparisons(result.getOrDefault(emptyList())) }
        }
    }

    private fun showComparisons(list: List<KeyComparison>) {
        comparisons.removeAllViews()
        if (list.isEmpty()) {
            comparisons.label(KeyVerifierText.COMPARE_NONE)
            return
        }
        list.forEachIndexed { i, comparison ->
            val heading = buildString {
                append(appLabel(comparison.ownerPackageName)).append(" · ").append(comparison.accountId)
                comparison.ownAccountId?.let { append(" ↔ ").append(it) }
            }
            comparisons.label(heading, bold = true)
            val code = comparison.code
            if (code == null) {
                comparisons.label(KeyVerifierText.COMPARE_NO_OWN_KEYS, "${KeyVerifierTags.CODE}:$i")
            } else {
                comparisons.label(ContactKeyNumbers.format(code), "${KeyVerifierTags.CODE}:$i", sizeSp = 20f).typeface = Typeface.MONOSPACE
                comparisons.action(KeyVerifierText.COMPARE_MATCH, "${KeyVerifierTags.MATCH}:$i") { markVerified(comparison) }
            }
        }
    }

    private fun markVerified(comparison: KeyComparison) {
        if (busy) return
        busy = true
        environment.background.execute {
            val result = runCatching { environment.verifier.markVerified(comparison) }
            runOnUiThread {
                busy = false
                if (isDestroyed) return@runOnUiThread
                result.onSuccess {
                    showStatus(describe(it.outcome))
                    loadComparisons()
                }.onFailure {
                    Log.w(TAG, "Marking as verified failed", it)
                    showStatus(KeyVerifierText.SCAN_ERROR)
                }
            }
        }
    }

    /**
     * Tells the apps whose keys may be compared that the screen opened, as Key Verifier does, so they can refresh the
     * contact's keys. Receivers need READ_CONTACTS.
     */
    private fun announceLaunch() {
        val forTarget = target
        if (forTarget == VerificationTarget.Unknown) return
        val prefs = getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val first = !prefs.getBoolean(KEY_LAUNCHED, false)
        if (first) prefs.edit().putBoolean(KEY_LAUNCHED, true).apply()
        val app = applicationContext
        environment.background.execute {
            runCatching {
                val intents = when (forTarget) {
                    is VerificationTarget.Contact -> (environment.store.selfKeys(null).map { it.ownerPackageName } + ContactKeyNumbers.MESSAGES_PACKAGE)
                        .distinct().map { Intent(ACTION_LAUNCH).setPackage(it).putExtra(EXTRA_LOOKUP_KEY, forTarget.lookupKey) }
                    is VerificationTarget.Account -> listOf(Intent(ACTION_LAUNCH).setPackage(forTarget.packageName).putExtra(EXTRA_ACCOUNT_NAME, forTarget.accountId))
                    VerificationTarget.Unknown -> emptyList()
                }
                intents.forEach {
                    if (first) it.putExtra(EXTRA_FIRST_LAUNCH, true)
                    app.sendBroadcast(it, Manifest.permission.READ_CONTACTS)
                }
            }.onFailure { Log.w(TAG, "Launch broadcast failed", it) }
        }
    }

    internal val currentTarget: VerificationTarget get() = target

    companion object {
        const val ACTION_LAUNCH = "com.google.android.gms.contactkeys.ACTION_LAUNCH"
        const val EXTRA_LOOKUP_KEY = "LOOKUP_KEY"
        const val EXTRA_ACCOUNT_NAME = "ACCOUNT_NAME"
        const val EXTRA_FIRST_LAUNCH = "FIRST_LAUNCH"
        private const val PREFERENCES = "contactkeys_ui"
        private const val KEY_LAUNCHED = "launched"

        private fun describe(outcome: Outcome) = when (outcome) {
            Outcome.VERIFIED -> KeyVerifierText.SCAN_VERIFIED
            Outcome.PARTIAL -> KeyVerifierText.SCAN_PARTIAL
            Outcome.FAILED -> KeyVerifierText.SCAN_FAILED
            Outcome.NO_MATCHING_KEYS -> KeyVerifierText.SCAN_NO_MATCHING_KEYS
        }
    }
}
