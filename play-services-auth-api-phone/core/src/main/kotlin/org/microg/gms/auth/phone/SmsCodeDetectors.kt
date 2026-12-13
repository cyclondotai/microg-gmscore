// Modified by Cyclon in 2026: GMS-parity WebOTP and SMS code autofill detectors and caller eligibility checks (CYC-4427).
/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.auth.phone

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build.VERSION.SDK_INT
import android.view.autofill.AutofillManager
import java.util.regex.Pattern

/**
 * Pure GMS-parity detectors for the SMS Code Browser (WebOTP) and SMS Code Autofill APIs.
 *
 * Patterns match GMS `WebOtpMessageDetector` (`SmsCodeBrowserFeature__web_otp_message_detector_pattern`)
 * and `OtpMessageDetector` (`CommonConfiguration__otp_message_detector_pattern`).
 */
internal object SmsCodeDetectors {
    /** Lookback window for `content://sms/inbox` queries when starting a browser or autofill request (GMS: 60s). */
    const val INBOX_LOOKBACK_MS = 60_000L

    /** Request timeout for browser, autofill, retriever, and user-consent SMS requests (GMS: 300s). */
    const val REQUEST_TIMEOUT_MS = 300_000L

    private val WEB_OTP_PATTERN = Pattern.compile("^[^@]*(@\\S+.*#\\S+.*)\\n*\\z", Pattern.MULTILINE)
    private val OTP_PATTERN = Pattern.compile(
        "(^|[\\s:;!\\.,\\\"'\\(\\[]|[a-zA-Z]-|[^\\u0000-\\u007F])(?=[a-zA-Z]*[0-9]+)([a-zA-Z0-9]{4,10})($|[\\s:;!\\.,\\\"'\\)\\]]|[^\\u0000-\\u007F])"
    )

    /**
     * Extracts the WebOTP metadata line (starting at `@host #code ...`) from the last line of [messageBody],
     * or `null` if the SMS does not carry an origin-bound one-time code.
     */
    fun extractWebOtpLine(messageBody: String?): String? {
        if (messageBody.isNullOrEmpty()) return null
        val normalized = messageBody.replace("\r\n", "\n").replace('\r', '\n')
        val matcher = WEB_OTP_PATTERN.matcher(normalized)
        return if (matcher.find()) matcher.group(1)?.takeIf { it.isNotEmpty() } else null
    }

    /**
     * Extracts the first 4–10 character alphanumeric verification code (containing at least one digit)
     * from [messageBody], or `null` if none is present.
     */
    fun extractAutofillOtp(messageBody: String?): String? {
        if (messageBody.isNullOrEmpty()) return null
        val matcher = OTP_PATTERN.matcher(messageBody)
        return if (matcher.find()) matcher.group(2)?.takeIf { it.isNotEmpty() } else null
    }
}

/** Caller eligibility checks for `SmsCodeBrowserClient` and `SmsCodeAutofillClient`. */
internal interface SmsCodeEligibility {
    fun isEligibleBrowser(packageName: String): Boolean
    fun isAutofillPlatformSupported(): Boolean
    fun isEligibleAutofillService(packageName: String): Boolean
}

internal class AndroidSmsCodeEligibility(private val context: Context) : SmsCodeEligibility {
    override fun isEligibleBrowser(packageName: String): Boolean {
        if (packageName.isBlank()) return false
        val pm = context.packageManager
        val resolved = pm.resolveActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse("http://")),
            PackageManager.MATCH_DEFAULT_ONLY,
        )?.activityInfo?.packageName
        if (!resolved.isNullOrEmpty() && resolved != "android") {
            return resolved == packageName
        }
        // When the user has not pinned a default browser yet (Android's resolver "android"),
        // allow only packages that handle general browsable http:// URIs (no host/path restriction),
        // rejecting domain-specific deep-link handlers.
        val probe = Intent(Intent.ACTION_VIEW, Uri.parse("http://"))
            .addCategory(Intent.CATEGORY_BROWSABLE)
        return pm.queryIntentActivities(probe, PackageManager.GET_RESOLVED_FILTER).any { info ->
            info.activityInfo?.packageName == packageName &&
                info.filter?.let { filter ->
                    filter.hasCategory(Intent.CATEGORY_BROWSABLE) &&
                        filter.countDataAuthorities() == 0 &&
                        filter.countDataPaths() == 0
                } == true
        }
    }

    override fun isAutofillPlatformSupported(): Boolean = SDK_INT >= 28

    override fun isEligibleAutofillService(packageName: String): Boolean {
        if (SDK_INT < 28 || packageName.isBlank()) return false
        val manager = context.getSystemService(AutofillManager::class.java) ?: return false
        if (!manager.isAutofillSupported) return false
        val component = manager.autofillServiceComponentName ?: return false
        return component.packageName == packageName
    }
}
