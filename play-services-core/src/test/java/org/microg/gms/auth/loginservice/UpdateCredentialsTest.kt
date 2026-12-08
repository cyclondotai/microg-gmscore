/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.auth.loginservice

import android.accounts.Account
import android.accounts.AccountManager
import android.app.PendingIntent
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.auth.login.LoginActivity
import org.microg.gms.cyclon.DeviceAccount
import org.microg.gms.ui.UnpackingRedirectActivity
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** AccountManager.updateCredentials for Google accounts, as GMS 26.45.31 answers it. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class UpdateCredentialsTest {
    private val context = RuntimeEnvironment.getApplication()
    private val authenticator = AccountAuthenticator(context)
    private val account = Account("owner@example.com", "com.google")

    private fun assertNotVisible(result: android.os.Bundle) {
        assertFalse(result.getBoolean(AccountManager.KEY_BOOLEAN_RESULT, true))
        assertEquals(4, result.getInt(AccountManager.KEY_ERROR_CODE))
        assertEquals("account not visible to app", result.getString(AccountManager.KEY_ERROR_MESSAGE))
        assertNull("no workflow for an account the caller cannot see", result.getParcelable<Intent>(AccountManager.KEY_INTENT))
    }

    @Test fun anAccountNotOnThePhoneIsNotVisible() {
        assertNotVisible(authenticator.updateCredentials(null, account, null, null))
    }

    @Test fun theDeviceAccountIsNotVisibleToApps() {
        val manager = AccountManager.get(context)
        shadowOf(manager).addAccount(account)
        manager.setUserData(account, DeviceAccount.MARKER, "1")
        assertNotVisible(authenticator.updateCredentials(null, account, null, null))
    }

    @Test fun aVisibleAccountGetsTheInPlaceSignInScreen() {
        shadowOf(AccountManager.get(context)).addAccount(account)
        val result = authenticator.updateCredentials(null, account, "SID", null)
        val redirect = result.getParcelable<Intent>(AccountManager.KEY_INTENT)!!
        assertEquals(UnpackingRedirectActivity::class.java.name, redirect.component?.className)
        val target = shadowOf(redirect.getParcelableExtra<PendingIntent>("target")!!).savedIntent
        assertEquals(LoginActivity::class.java.name, target.component?.className)
        assertEquals(account, target.getParcelableExtra<Account>(LoginActivity.EXTRA_RE_AUTH_ACCOUNT))
        assertEquals(account.name, target.getStringExtra(AccountManager.KEY_ACCOUNT_NAME))
        assertEquals(account.type, target.getStringExtra(AccountManager.KEY_ACCOUNT_TYPE))
    }
}
