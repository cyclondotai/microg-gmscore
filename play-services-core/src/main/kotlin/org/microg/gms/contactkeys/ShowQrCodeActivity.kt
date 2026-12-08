/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.contactkeys

import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import com.google.android.gms.R
import org.microg.gms.contactkeys.KeyVerifierRoutes.EXTRA_CALLING_PACKAGE
import org.microg.gms.contactkeys.KeyVerifierRoutes.PARAM_PACKAGE_NAME

private const val TAG = "GmsContactKeys"

/**
 * Shows the phone's own verification code for a contact to scan: every app's self keys (as Key Verifier does), the
 * requested app's first, [ContactKeyQrCodec.KEYS_PER_CODE] keys per code with a button to the next code.
 */
class ShowQrCodeActivity : ComponentActivity() {
    private lateinit var environment: KeyVerifierEnvironment
    private lateinit var qr: ImageView
    private lateinit var pageLabel: TextView
    private lateinit var nextCode: Button
    private lateinit var apps: TextView
    private lateinit var noKeys: TextView
    private var pages: List<QrCodePage> = emptyList()
    private var page = 0

    private var preferred: String? = null
    private val keyObserver: (String, Collection<String>) -> Unit = { _, _ ->
        runOnUiThread { if (!isDestroyed) loadPages() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        environment = KeyVerifierEnvironment.get(this)
        val showTitle = getString(R.string.contactkeys_verifier_show_title)
        title = showTitle
        page = savedInstanceState?.getInt(STATE_PAGE) ?: 0
        preferred = KeyVerifierRoutes.param(intent?.data, PARAM_PACKAGE_NAME) ?: intent?.getStringExtra(EXTRA_CALLING_PACKAGE)

        val column = screenColumn()
        column.title(showTitle)
        column.label(getString(R.string.contactkeys_verifier_show_hint), KeyVerifierTags.HINT)
        qr = ImageView(this).apply {
            tag = KeyVerifierTags.QR
            adjustViewBounds = true
            contentDescription = showTitle
            visibility = View.GONE
        }
        column.addView(qr, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })
        pageLabel = column.label("", KeyVerifierTags.PAGE).centered().apply { visibility = View.GONE }
        nextCode = column.action(getString(R.string.contactkeys_verifier_show_next_code), KeyVerifierTags.NEXT_CODE) { showPage((page + 1) % pages.size) }
            .apply { visibility = View.GONE }
        noKeys = column.label(getString(R.string.contactkeys_verifier_show_no_keys), KeyVerifierTags.NO_KEYS).apply { visibility = View.GONE }
        apps = column.label("", KeyVerifierTags.APPS).apply { visibility = View.GONE }
        column.action(getString(R.string.contactkeys_verifier_scan_a_code), KeyVerifierTags.SCAN_A_CODE) {
            startActivity(KeyVerifierRoutes.scanIntent(this, null, null, null))
            finish()
        }
        column.action(getString(R.string.contactkeys_verifier_done), KeyVerifierTags.DONE) { finish() }
        loadPages()
    }

    override fun onStart() {
        super.onStart()
        environment.listeners.addLocalObserver(keyObserver)
        loadPages()
    }

    override fun onStop() {
        environment.listeners.removeLocalObserver(keyObserver)
        super.onStop()
    }

    private fun loadPages() {
        val preferredPackage = preferred
        environment.background.execute {
            val result = runCatching {
                ContactKeyQrCodec.encode(environment.store.selfKeys(null).sortedBy { it.ownerPackageName != preferredPackage })
            }
            runOnUiThread { if (!isDestroyed) onPages(result) }
        }
    }

    private fun onPages(result: Result<List<QrCodePage>>) {
        result.onFailure {
            Log.w(TAG, "Verification code failed", it)
            qr.visibility = View.GONE
            pageLabel.visibility = View.GONE
            nextCode.visibility = View.GONE
            apps.visibility = View.GONE
            noKeys.text = getString(R.string.contactkeys_verifier_show_error)
            noKeys.visibility = View.VISIBLE
        }
        val loaded = result.getOrNull() ?: return
        pages = loaded
        if (loaded.isEmpty()) {
            qr.visibility = View.GONE
            pageLabel.visibility = View.GONE
            nextCode.visibility = View.GONE
            apps.visibility = View.GONE
            noKeys.text = getString(R.string.contactkeys_verifier_show_no_keys)
            noKeys.visibility = View.VISIBLE
            return
        }
        noKeys.visibility = View.GONE
        showPage(page.coerceIn(0, loaded.size - 1))
    }

    private fun showPage(index: Int) {
        page = index
        val current = pages[index]
        val side = (minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels) * 3 / 4).coerceAtLeast(MIN_QR_PX)
        val several = current.count > 1
        pageLabel.text = getString(R.string.contactkeys_verifier_show_page, current.index, current.count)
        pageLabel.visibility = if (several) View.VISIBLE else View.GONE
        nextCode.visibility = if (several) View.VISIBLE else View.GONE
        apps.text = describe(current)
        apps.visibility = View.VISIBLE
        environment.background.execute {
            val bitmap = runCatching { ContactKeyQrRenderer.bitmap(current.text, side) }
                .onFailure { Log.w(TAG, "Drawing the code failed", it) }.getOrNull()
            runOnUiThread {
                if (isDestroyed || page != index) return@runOnUiThread
                qr.setImageBitmap(bitmap)
                qr.visibility = if (bitmap != null) View.VISIBLE else View.GONE
            }
        }
    }

    /** Which apps and own accounts the code holds keys of. */
    private fun describe(page: QrCodePage): String = buildString {
        append(getString(R.string.contactkeys_verifier_show_apps))
        page.keys.groupBy { it.ownerPackageName }.forEach { (owner, keys) ->
            append("\n• ").append(appLabel(owner))
            val accounts = keys.map { it.accountId }.distinct()
            append(" (").append(accounts.joinToString(", ")).append(')')
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_PAGE, page)
    }

    internal val currentPage: QrCodePage? get() = pages.getOrNull(page)

    private companion object {
        const val STATE_PAGE = "page"
        const val MIN_QR_PX = 240
    }
}
