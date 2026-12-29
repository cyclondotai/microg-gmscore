/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.auth.loginservice

import android.accounts.Account
import android.accounts.AccountManager
import android.app.PendingIntent
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.auth.AuthResponse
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
        val options = android.os.Bundle().apply {
            putString(LoginActivity.EXTRA_TOKEN, "injected-token")
            putString(LoginActivity.EXTRA_EMAIL, "other@example.com")
        }
        val result = authenticator.updateCredentials(null, account, "SID", options)
        val redirect = result.getParcelable<Intent>(AccountManager.KEY_INTENT)!!
        assertEquals(UnpackingRedirectActivity::class.java.name, redirect.component?.className)
        val target = shadowOf(redirect.getParcelableExtra<PendingIntent>("target")!!).savedIntent
        assertEquals(LoginActivity::class.java.name, target.component?.className)
        assertEquals(account, target.getParcelableExtra<Account>(LoginActivity.EXTRA_RE_AUTH_ACCOUNT))
        assertEquals(account.name, target.getStringExtra(AccountManager.KEY_ACCOUNT_NAME))
        assertEquals(account.type, target.getStringExtra(AccountManager.KEY_ACCOUNT_TYPE))
        assertFalse("re-auth intent must not carry caller EXTRA_TOKEN", target.hasExtra(LoginActivity.EXTRA_TOKEN))
        assertFalse("re-auth intent must not carry caller EXTRA_EMAIL", target.hasExtra(LoginActivity.EXTRA_EMAIL))
    }

    // The sign-in screen's in-place re-authentication (LoginActivity), once Google answers.

    private val manager get() = AccountManager.get(context)

    /** The owner's account as the phone has it before re-authentication. */
    private fun ownerOnPhone() {
        manager.addAccountExplicitly(account, "old-master-token", null)
        manager.setUserData(account, "GoogleUserId", "111")
        manager.setUserData(account, "services", "mail,cl")
        manager.setUserData(account, "firstName", "Owner")
    }

    private fun answer(email: String? = account.name, accountId: String? = "111", services: String? = null) = AuthResponse().apply {
        this.email = email
        this.accountId = accountId
        this.services = services
        token = "new-master-token"
        Sid = "new-sid"
    }

    private fun assertUnchanged() {
        assertEquals(listOf(account), manager.getAccountsByType(account.type).toList())
        assertEquals("old-master-token", manager.getPassword(account))
        assertEquals("111", manager.getUserData(account, "GoogleUserId"))
        assertEquals("mail,cl", manager.getUserData(account, "services"))
    }

    @Test fun theSameGoogleIdentityIsUpdatedInPlaceAndKeepsItsServices() {
        ownerOnPhone()
        // Google may spell the address in another case: it is still this account, which keeps its own name.
        assertNull(LoginActivity.updateInPlace(manager, account, "111", answer(email = "Owner@Example.com")))
        assertEquals("never removed or added again", listOf(account), manager.getAccountsByType(account.type).toList())
        assertEquals("new-master-token", manager.getPassword(account))
        assertEquals("new-sid", manager.peekAuthToken(account, "SID"))
        assertEquals("111", manager.getUserData(account, "GoogleUserId"))
        assertEquals("an answer without services keeps Google Calendar's service_cl", "mail,cl", manager.getUserData(account, "services"))
        assertEquals("Owner", manager.getUserData(account, "firstName"))

        assertNull(LoginActivity.updateInPlace(manager, account, "111", answer(services = "mail,cl,talk")))
        assertEquals("a fresh services list replaces the stored one", "mail,cl,talk", manager.getUserData(account, "services"))
    }

    @Test fun anotherAddressIsNeitherAddedNorReturned() {
        ownerOnPhone()
        assertEquals("Signed in to a different account",
            LoginActivity.updateInPlace(manager, account, "111", answer(email = "someone.else@example.com", accountId = "222")))
        assertEquals("Signed in to a different account", LoginActivity.updateInPlace(manager, account, "111", answer(email = null)))
        assertUnchanged()
    }

    @Test fun anotherGoogleIdentityForTheSameAddressLeavesTheAccountInPlace() {
        ownerOnPhone()
        assertEquals("Signed in to a different Google account", LoginActivity.updateInPlace(manager, account, "111", answer(accountId = "222")))
        assertUnchanged()
    }

    @Test fun theIdentityTheAccountHadWhenReAuthenticationBeganStillCounts() {
        ownerOnPhone()
        manager.setUserData(account, "GoogleUserId", null)
        assertEquals("Signed in to a different Google account", LoginActivity.updateInPlace(manager, account, "111", answer(accountId = "222")))
        assertEquals("old-master-token", manager.getPassword(account))
        assertNull(manager.getUserData(account, "GoogleUserId"))
    }

    @Test fun anAnswerWithoutATokenNeverSignsTheAccountOut() {
        ownerOnPhone()
        assertEquals("No sign-in token", LoginActivity.updateInPlace(manager, account, "111", answer().apply { token = null }))
        assertUnchanged()
    }

    @Test fun anAccountRemovedDuringSignInFailsWithoutComingBack() {
        ownerOnPhone()
        manager.removeAccountExplicitly(account)
        assertEquals("Account not found", LoginActivity.updateInPlace(manager, account, "111", answer()))
        assertEquals(0, manager.getAccountsByType(account.type).size)
    }

    @Test fun onlyAGoogleAccountOnThisPhoneIsReAuthenticated() {
        ownerOnPhone()
        assertSame(account, LoginActivity.reAuthTarget(context, "com.google", account))
        // The caller of the exported screen names the type: a foreign one is refused, even with that account on the phone.
        val foreign = Account(account.name, "com.example.other")
        shadowOf(manager).addAccount(foreign)
        assertNull(LoginActivity.reAuthTarget(context, "com.google", foreign))
        assertNull(LoginActivity.reAuthTarget(context, "com.google", Account("absent@example.com", "com.google")))
        assertNull(LoginActivity.reAuthTarget(context, "com.google", null))
        manager.setUserData(account, DeviceAccount.MARKER, "1")
        assertNull("never Cyclon's device account (CYC-927)", LoginActivity.reAuthTarget(context, "com.google", account))
    }

    @Test fun getAuthTokenNeverReturnsConsentOrReAuthIntentForHiddenDeviceAccount() {
        val device = Account(DeviceAccount.ADDRESSES.first(), "com.google")
        manager.addAccountExplicitly(device, "device-token", null)
        manager.addAccountExplicitly(account, "owner-token", null)
        val uid = 10042
        shadowOf(context.packageManager).setPackagesForUid(uid, context.packageName)
        val options = android.os.Bundle().apply {
            putString(AccountManager.KEY_ANDROID_PACKAGE_NAME, context.packageName)
            putInt("callerUid", uid)
            putInt("callerPid", 1234)
        }

        // Branch 1: res.auth == null (would otherwise return AskPermissionActivity KEY_INTENT).
        val consentAuth = object : AccountAuthenticator(context) {
            override fun requestAuthForAccountManager(
                authManager: org.microg.gms.auth.AuthManager,
                account: Account,
                legacy: Boolean,
            ): AuthResponse = AuthResponse()
        }
        val hiddenConsent = consentAuth.getAuthToken(null, device, "ac2dm", options)
        assertEquals(AccountManager.ERROR_CODE_BAD_ARGUMENTS, hiddenConsent.getInt(AccountManager.KEY_ERROR_CODE))
        assertEquals("Account unavailable", hiddenConsent.getString(AccountManager.KEY_ERROR_MESSAGE))
        assertNull(hiddenConsent.getParcelable<Intent>(AccountManager.KEY_INTENT))

        val ownerConsent = consentAuth.getAuthToken(null, account, "ac2dm", options)
        assertEquals(
            UnpackingRedirectActivity::class.java.name,
            ownerConsent.getParcelable<Intent>(AccountManager.KEY_INTENT)?.component?.className,
        )

        // Branch 2: ReauthenticationRequiredException (would otherwise return LoginActivity KEY_INTENT).
        val reAuth = object : AccountAuthenticator(context) {
            override fun requestAuthForAccountManager(
                authManager: org.microg.gms.auth.AuthManager,
                account: Account,
                legacy: Boolean,
            ): AuthResponse = throw ReauthenticationRequiredException(java.io.IOException("BadAuthentication"))
        }
        val hiddenReAuth = reAuth.getAuthToken(null, device, "ac2dm", options)
        assertEquals(AccountManager.ERROR_CODE_BAD_ARGUMENTS, hiddenReAuth.getInt(AccountManager.KEY_ERROR_CODE))
        assertEquals("Account unavailable", hiddenReAuth.getString(AccountManager.KEY_ERROR_MESSAGE))
        assertNull(hiddenReAuth.getParcelable<Intent>(AccountManager.KEY_INTENT))

        val ownerReAuth = reAuth.getAuthToken(null, account, "ac2dm", options)
        assertEquals(
            LoginActivity::class.java.name,
            ownerReAuth.getParcelable<Intent>(AccountManager.KEY_INTENT)?.component?.className,
        )
    }
}
