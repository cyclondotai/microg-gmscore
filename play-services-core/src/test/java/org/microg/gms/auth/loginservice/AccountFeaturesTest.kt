/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.auth.loginservice

import android.accounts.Account
import android.accounts.AccountManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** CYC-2073 (C2): Google Calendar's sync lists the accounts with feature "service_cl" and marks every other Google account
 * not syncable for com.android.calendar, which stops each calendar adapter for it. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class AccountFeaturesTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val account = Account("features@example.invalid", "com.google")
    private fun answer(vararg features: String): Boolean =
        AccountAuthenticator(context).hasFeatures(null, account, arrayOf(*features)).getBoolean(AccountManager.KEY_BOOLEAN_RESULT)

    @Test fun calendarIsAFeatureOfAnAccountThatListsIt() {
        AccountManager.get(context).addAccountExplicitly(account, null, null)
        AccountManager.get(context).setUserData(account, "services", "mail,talk,cl,android")
        assertTrue(answer("service_cl"))
        assertTrue(answer("service_cl", "service_mail"))
        assertFalse(answer("service_HOSTED"))
        assertFalse(answer("service_cl", "service_dynamite"))
    }
    // Added with only its token (LoginActivity's EXTRA_TOKEN path) or by an older build: no services list yet.
    // Fallback is scoped strictly to service_cl (never arbitrary service_* or HOSTED).
    @Test fun anAccountWithoutAServicesListHasCalendarOnly() {
        AccountManager.get(context).addAccountExplicitly(account, null, null)
        assertTrue(answer("service_cl"))
        assertFalse(answer("service_dynamite"))
        assertFalse(answer("service_HOSTED"))
        assertFalse(answer("service_cl", "service_dynamite"))
        AccountManager.get(context).setUserData(account, "services", " ")
        assertTrue(answer("service_cl"))
        assertFalse(answer("service_mail"))
    }
    @Test fun servicesAreRecordedOnlyWhereNoneAre() {
        val manager = AccountManager.get(context)
        manager.addAccountExplicitly(account, null, null)
        AccountAuthenticator.backfillServices(manager, account, null)
        AccountAuthenticator.backfillServices(manager, account, "")
        assertEquals(null, manager.getUserData(account, "services"))
        AccountAuthenticator.backfillServices(manager, account, "mail,cl")
        assertEquals("mail,cl", manager.getUserData(account, "services"))
        AccountAuthenticator.backfillServices(manager, account, "mail")
        assertEquals("mail,cl", manager.getUserData(account, "services"))
    }
    @Test fun theListDecidesEveryOtherFeature() {
        assertTrue(AccountAuthenticator.hasFeatures("mail,cl", arrayOf()))
        assertTrue(AccountAuthenticator.hasFeatures(null, null))
        assertFalse(AccountAuthenticator.hasFeatures(null, arrayOf("google")))
        assertTrue(AccountAuthenticator.hasFeatures("mail, cl", arrayOf("service_cl")))
        assertTrue(AccountAuthenticator.hasFeatures("HOSTED,cl", arrayOf("service_HOSTED")))
    }
}
