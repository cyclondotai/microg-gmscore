/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

import java.net.URI

/**
 * Navigation rules for Google's account WebViews.
 *
 * The Folsom recovery page (GMS 26.45.31 `ZuulMvp__urls_to_open_in_browser`) keeps every URL in the WebView,
 * including post-password redirects to other Google hosts, and hands only Google policy and support pages to
 * the browser. The passkey re-authentication pages still stay on `accounts.google.com` ([navigationAllowed]).
 */
object TrustedVaultRecoveryPolicy {
    const val ORIGIN = "https://accounts.google.com"

    /** The flag's default pattern, matched case-insensitively against the whole URL. */
    private val OPEN_IN_BROWSER = Regex(
        "(^https://policies\\.google(\\.com)/.*$)|(^https://support\\.google(\\.com)/.*$)|",
        RegexOption.IGNORE_CASE
    )

    /**
     * True for the URLs the recovery WebView opens with ACTION_VIEW instead of loading itself. The flag's trailing
     * empty alternative only matches an empty string, which is never a navigation target.
     */
    fun opensInBrowser(url: String): Boolean = url.isNotEmpty() && OPEN_IN_BROWSER.matches(url)

    fun exactGoogleOrigin(value: String): Boolean = try {
        val uri = URI(value)
        uri.scheme == "https" && uri.host == "accounts.google.com" && uri.userInfo == null && uri.port in setOf(-1, 443) &&
            uri.rawQuery == null && uri.rawFragment == null && uri.rawPath in setOf("", "/")
    } catch (_: Exception) { false }

    fun navigationAllowed(value: String): Boolean = try {
        val uri = URI(value)
        uri.scheme == "https" && uri.host == "accounts.google.com" && uri.userInfo == null && uri.port in setOf(-1, 443)
    } catch (_: Exception) { false }
}
