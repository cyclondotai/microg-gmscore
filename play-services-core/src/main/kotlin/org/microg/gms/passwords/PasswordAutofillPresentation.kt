/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.os.Bundle
import android.service.autofill.CharSequenceTransformation
import android.service.autofill.CustomDescription
import android.service.autofill.InlinePresentation
import android.view.View
import android.view.autofill.AutofillId
import android.widget.RemoteViews
import android.widget.inline.InlinePresentationSpec
import androidx.autofill.inline.UiVersions
import androidx.autofill.inline.v1.InlineSuggestionUi
import com.google.android.gms.R
import org.microg.gms.cyclon.renderAppIconBitmap
import kotlin.math.roundToInt

private const val PASSWORD_MANAGER_ACTIVITY = "com.google.android.gms.credential.manager.PasswordManagerActivity"

/** The key's colour for a keyboard whose chip style names no text colour: readable on light and dark chips alike. */
private const val INLINE_KEY_FALLBACK_TINT = 0xFF8A8A8A.toInt()

/** androidx.autofill's v1 style Bundle keys (not public API). */
private const val INLINE_TITLE_STYLE = "title_style"
private const val INLINE_SUBTITLE_STYLE = "subtitle_style"
private const val INLINE_TEXT_COLOR = "text_color"

/** The keyboard chips' attribution, opened when the owner long-presses a chip: the password manager. */
internal fun autofillInlineAttribution(context: Context): PendingIntent = PendingIntent.getActivity(
    context, 0,
    Intent(Intent.ACTION_MAIN).setClassName(context.packageName, PASSWORD_MANAGER_ACTIVITY).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
)

/** The text colour the keyboard's v1 chip [style] gives titles (or subtitles), or null when it names none. */
internal fun inlineChipTextColor(style: Bundle): Int? {
    val v1 = style.getBundle(UiVersions.INLINE_UI_VERSION_1) ?: return null
    return listOfNotNull(v1.getBundle(INLINE_TITLE_STYLE), v1.getBundle(INLINE_SUBTITLE_STYLE))
        .firstOrNull { it.containsKey(INLINE_TEXT_COLOR) }?.getInt(INLINE_TEXT_COLOR)
}

/**
 * One saved login as a keyboard chip: a key tinted like the chip's title, then [text]'s title and its vault subtitle
 * when there is one. Null when the keyboard's [spec] does not take the v1 chip UI; the dataset keeps its dropdown row.
 */
// androidx.autofill:1.1.0 marks SlicedContent.getSlice() @RestrictTo(LIBRARY) even though InlinePresentation requires it.
@SuppressLint("RestrictedApi")
internal fun autofillInlinePresentation(
    context: Context,
    spec: InlinePresentationSpec,
    text: AutofillFillText,
    attribution: PendingIntent,
): InlinePresentation? {
    val style = spec.style
    if (!UiVersions.getVersions(style).contains(UiVersions.INLINE_UI_VERSION_1)) return null
    val key = Icon.createWithResource(context, R.drawable.ic_autofill_key)
        .setTint(inlineChipTextColor(style) ?: INLINE_KEY_FALLBACK_TINT)
    val content = InlineSuggestionUi.newContentBuilder(attribution)
        .setTitle(text.title)
        .apply { text.subtitle?.let { setSubtitle(it) } }
        .setStartIcon(key)
        .setContentDescription(context.getString(R.string.passwords_fill_chip_description, text.title))
        .build()
    return InlinePresentation(content.slice, spec, false)
}

/** One saved login as a row of Android's autofill dropdown (password_autofill_item). */
internal fun autofillMenuPresentation(context: Context, text: AutofillFillText): RemoteViews =
    RemoteViews(context.packageName, R.layout.password_autofill_item).apply {
        setTextViewText(R.id.autofill_item_title, text.title)
        if (text.subtitle != null) {
            setTextViewText(R.id.autofill_item_subtitle, text.subtitle)
            setViewVisibility(R.id.autofill_item_subtitle, View.VISIBLE)
        } else {
            setViewVisibility(R.id.autofill_item_subtitle, View.GONE)
        }
    }

/**
 * The row Android's Save sheet shows under its title: [targetLabel]'s icon and name, then "username · [destination]".
 * Android fills in the username when the owner saves (see [AUTOFILL_SAVE_USERNAME_PATTERN]); without one, or without
 * a username field ([usernameId] null), the line is the destination alone.
 */
internal fun autofillSaveCard(
    context: Context,
    targetLabel: String,
    iconPackage: String?,
    usernameId: AutofillId?,
    destination: String,
): CustomDescription {
    val px = (40 * context.resources.displayMetrics.density).roundToInt()
    val views = RemoteViews(context.packageName, R.layout.password_save_card).apply {
        setTextViewText(R.id.password_save_title, targetLabel)
        setTextViewText(R.id.password_save_subtitle, destination.trim())
        setImageViewBitmap(R.id.password_save_icon, autofillTargetIconBitmap(context, iconPackage, targetLabel, px))
    }
    return CustomDescription.Builder(views).apply {
        if (usernameId != null) {
            addChild(
                R.id.password_save_subtitle,
                CharSequenceTransformation.Builder(usernameId, AUTOFILL_SAVE_USERNAME_PATTERN, autofillSaveCardReplacement(destination)).build(),
            )
        }
    }.build()
}

/**
 * [packageName]'s icon in a rounded square when the app is installed; otherwise (a website) [label]'s first letter in
 * a quiet circle that suits the phone's light or dark theme. Drawn here because Android's Save sheet runs in another
 * process and only takes a bitmap.
 */
internal fun autofillTargetIconBitmap(context: Context, packageName: String?, label: String, px: Int): Bitmap {
    val out = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(out)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    val size = px.toFloat()
    val app = packageName?.let { renderAppIconBitmap(context, it, px) }
    if (app != null) {
        val corner = size * 0.26f
        paint.shader = BitmapShader(app, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        canvas.drawRoundRect(0f, 0f, size, size, corner, corner, paint)
        return out
    }
    val night = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    paint.color = if (night) 0xFF2A2A33.toInt() else 0xFFECECF0.toInt()
    canvas.drawCircle(size / 2, size / 2, size / 2, paint)
    paint.color = if (night) 0xFFE2E2EC.toInt() else 0xFF474752.toInt()
    paint.textAlign = Paint.Align.CENTER
    paint.textSize = size * 0.42f
    paint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    canvas.drawText(autofillMonogramLetter(label), size / 2, size / 2 - (paint.descent() + paint.ascent()) / 2, paint)
    return out
}
