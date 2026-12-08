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
