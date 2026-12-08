/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.contactkeys

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Texts of the key verification screens (English for now; see SPEC follow-ups). */
internal object KeyVerifierText {
    const val SHOW_TITLE = "Your verification code"
    const val SHOW_HINT = "Ask your contact to scan this code with their phone. It confirms that the encryption keys their apps hold for you are really yours."
    const val SHOW_NO_KEYS = "There are no encryption keys to share yet. Apps such as Google Messages add them once end-to-end encryption is set up."
    const val SHOW_ERROR = "The code could not be created."
    const val SHOW_APPS = "Keys in this code"
    const val SHOW_NEXT_CODE = "Next code"
    fun showPage(index: Int, count: Int) = "Code $index of $count. Your contact scans each one."

    const val SCAN_TITLE = "Verify a contact"
    const val SCAN_HINT = "Point the camera at the verification code on your contact's phone."
    const val SCAN_NO_CAMERA = "This phone has no camera to scan with. Compare the digits below instead."
    const val SCAN_NO_PERMISSION = "Scanning needs the camera. Allow it, or compare the digits below instead."
    const val SCAN_ALLOW_CAMERA = "Allow camera"
    const val SCAN_CHECKING = "Checking the code…"
    const val SCAN_INVALID = "That is not a key verification code."
    const val SCAN_ERROR = "The code could not be checked. Try again."
    const val SCAN_VERIFIED = "Verified. Your contact's keys match the ones on this phone."
    const val SCAN_PARTIAL = "Some of your contact's keys match, others don't. Ask your contact to show their code again once their apps are up to date."
    const val SCAN_FAILED = "The keys don't match. Your contact may have a new phone or app; check with them in person before you trust this conversation."
    const val SCAN_NO_MATCHING_KEYS = "This code has no keys for this contact. Make sure you scan the right person's code."
    fun scanProgress(scanned: Int, total: Int) = "Scanned code $scanned of $total. Scan the remaining codes to finish."

    const val COMPARE_TITLE = "Or compare digits"
    const val COMPARE_HINT = "Your contact opens the same screen for you. If both phones show the same digits, the keys match."
    const val COMPARE_NONE = "There are no keys of this contact to compare yet."
    const val COMPARE_NO_OWN_KEYS = "This phone has no keys of its own in this app to compare with."
    const val COMPARE_MATCH = "The digits match"

    const val SHOW_MY_CODE = "Show my code"
    const val SCAN_A_CODE = "Scan a contact's code"
    const val DONE = "Done"
    const val BACK = "Back"
    const val NEXT = "Next"
    const val CONTINUE = "Continue"

    val ONBOARDING = listOf(
        "Know who you're talking to" to
            "End-to-end encryption keeps your messages between your phone and your contact's. Verifying their keys confirms that nobody sits in between.",
        "Scan or compare" to
            "When you meet, scan the code on your contact's phone. Apart, for example in a call, read out the digits and compare them.",
        "Verified contacts" to
            "Apps that support it mark verified conversations. When a contact's keys change, for example on a new phone, verify them again.",
    )
}

/** Tags of the views tests look up. */
internal object KeyVerifierTags {
    const val TITLE = "title"
    const val HINT = "hint"
    const val QR = "qr"
    const val PAGE = "page"
    const val NEXT_CODE = "nextCode"
    const val APPS = "apps"
    const val NO_KEYS = "noKeys"
    const val SCANNER = "scanner"
    const val CAMERA_UNAVAILABLE = "cameraUnavailable"
    const val ALLOW_CAMERA = "allowCamera"
    const val STATUS = "status"
    const val COMPARISONS = "comparisons"
    const val CODE = "code"
    const val MATCH = "match"
    const val SHOW_MY_CODE = "showMyCode"
    const val SCAN_A_CODE = "scanACode"
    const val DONE = "done"
    const val BACK = "back"
    const val NEXT = "next"
    const val BODY = "body"
}

/** A scrolling column as the activity's content. */
internal fun Activity.screenColumn(): LinearLayout {
    val column = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val pad = dp(24)
        setPadding(pad, pad, pad, pad)
    }
    setContentView(ScrollView(this).apply {
        isFillViewport = true
        addView(column, MATCH_PARENT, WRAP_CONTENT)
    })
    return column
}

internal fun LinearLayout.label(text: CharSequence, tag: String? = null, sizeSp: Float = 16f, bold: Boolean = false): TextView =
    TextView(context).apply {
        this.text = text
        this.tag = tag
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(8), 0, dp(8))
    }.also { addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }

internal fun LinearLayout.title(text: CharSequence) = label(text, KeyVerifierTags.TITLE, sizeSp = 24f, bold = true)

internal fun LinearLayout.action(text: CharSequence, tag: String, onClick: () -> Unit): Button =
    Button(context).apply {
        this.text = text
        this.tag = tag
        isAllCaps = false
        setOnClickListener { onClick() }
    }.also { addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) }) }

internal fun View.dp(value: Int) = context.dp(value)
internal fun Context.dp(value: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

/** The app's name, or its package name when it has none or is not installed. */
internal fun Context.appLabel(packageName: String): String = try {
    packageManager.getApplicationLabel(packageManager.getApplicationInfo(packageName, 0)).toString()
} catch (e: PackageManager.NameNotFoundException) {
    packageName
}

internal fun TextView.centered() = apply { gravity = Gravity.CENTER_HORIZONTAL }
