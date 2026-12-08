/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.contactkeys

import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.activity.ComponentActivity
import org.microg.gms.contactkeys.KeyVerifierRoutes.PARAM_LOOKUP_KEY
import org.microg.gms.contactkeys.KeyVerifierRoutes.PARAM_NEXT
import org.microg.gms.contactkeys.KeyVerifierRoutes.PARAM_PACKAGE_NAME

/** Explains key verification in three pages, then opens the screen the app asked for (show or scan), if any. */
class KeyVerifierOnboardingActivity : ComponentActivity() {
    private lateinit var heading: TextView
    private lateinit var body: TextView
    private lateinit var back: Button
    private lateinit var next: Button
    private var page = 0
    private var nextScreen: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        page = savedInstanceState?.getInt(STATE_PAGE) ?: 0
        nextScreen = KeyVerifierRoutes.param(intent?.data, PARAM_NEXT)?.takeIf { it in KeyVerifierRoutes.NEXT_SCREENS }
        val column = screenColumn()
        heading = column.title("")
        body = column.label("", KeyVerifierTags.BODY)
        next = column.action(KeyVerifierText.NEXT, KeyVerifierTags.NEXT) { if (page < PAGES - 1) showPage(page + 1) else finishOnboarding() }
        back = column.action(KeyVerifierText.BACK, KeyVerifierTags.BACK) { if (page > 0) showPage(page - 1) }
        showPage(page.coerceIn(0, PAGES - 1))
    }

    private fun showPage(index: Int) {
        page = index
        val (headingText, bodyText) = KeyVerifierText.ONBOARDING[index]
        title = headingText
        heading.text = headingText
        body.text = bodyText
        back.visibility = if (index > 0) View.VISIBLE else View.GONE
        next.text = when {
            index < PAGES - 1 -> KeyVerifierText.NEXT
            nextScreen != null -> KeyVerifierText.CONTINUE
            else -> KeyVerifierText.DONE
        }
    }

    private fun finishOnboarding() {
        val data = intent?.data
        val lookupKey = KeyVerifierRoutes.param(data, PARAM_LOOKUP_KEY)
        val packageName = KeyVerifierRoutes.param(data, PARAM_PACKAGE_NAME)
        when (nextScreen) {
            KeyVerifierRoutes.SHOW -> startActivity(KeyVerifierRoutes.showIntent(this, packageName))
            KeyVerifierRoutes.SCAN -> startActivity(KeyVerifierRoutes.scanIntent(this, lookupKey, packageName, null))
        }
        finish()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_PAGE, page)
    }

    private companion object {
        const val STATE_PAGE = "page"
        val PAGES = KeyVerifierText.ONBOARDING.size
    }
}
