/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

import org.junit.Assert.*
import org.junit.Test

class TrustedVaultRecoveryPolicyTest {
    @Test fun recoveryWebViewOpensOnlyPolicyAndSupportPagesInTheBrowser() {
        for (url in listOf("https://policies.google.com/privacy", "https://policies.google.com/terms?hl=de",
            "https://support.google.com/accounts?p=settings_password_ode", "HTTPS://SUPPORT.GOOGLE.COM/accounts/answer/1")) {
            assertTrue(url, TrustedVaultRecoveryPolicy.opensInBrowser(url))
        }
    }

    @Test fun recoveryWebViewKeepsPostPasswordRedirectsInTheWebView() {
        for (url in listOf(
            "https://accounts.google.com/encryption/unlock/android?kdi=fixture",
            "https://accounts.youtube.com/accounts/SetSID?ssdc=1",
            "https://accounts.google.de/accounts/SetSID",
            "https://accounts.google.co.uk/accounts/SetSID",
            "https://myaccount.google.com/security",
            "https://passwords.google.com/embedded/encryption/enroll/intro",
            "https://www.google.com/",
            // The pattern requires the .com suffix and a path, exactly like GMS.
            "https://policies.google/privacy",
            "https://support.google.com",
            "",
        )) {
            assertFalse(url, TrustedVaultRecoveryPolicy.opensInBrowser(url))
        }
    }

    @Test fun passkeyReauthNavigationStaysOnTheExactAccountsHost() {
        assertTrue(TrustedVaultRecoveryPolicy.navigationAllowed("https://accounts.google.com/encryption/unlock/android?kdi=fixture"))
        assertFalse(TrustedVaultRecoveryPolicy.navigationAllowed("https://examplegoogle.com/encryption/unlock/android"))
        assertFalse(TrustedVaultRecoveryPolicy.navigationAllowed("intent://accounts.google.com"))
        assertFalse(TrustedVaultRecoveryPolicy.navigationAllowed("javascript:fixture"))
        assertFalse(TrustedVaultRecoveryPolicy.navigationAllowed("https://accounts.google.com.attacker.invalid/"))
        assertTrue(TrustedVaultRecoveryPolicy.exactGoogleOrigin("https://accounts.google.com"))
        assertFalse(TrustedVaultRecoveryPolicy.exactGoogleOrigin("https://accounts.google.com/path"))
    }
}
