/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.checkin

import android.accounts.Account
import android.accounts.AccountManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.auth.AuthConstants
import org.microg.gms.common.NotOkayException
import org.microg.gms.cyclon.DeviceAccount
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

/**
 * A revoked or rejected token on one Google account (such as Cyclon's hidden device account)
 * must not break periodic check-in for the phone, and post-check-in profile sync must ignore
 * hidden device accounts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class CheckinAccountCookiesTest {
    private val context = RuntimeEnvironment.getApplication()
    private val manager = AccountManager.get(context)
    private val device = Account(DeviceAccount.ADDRESSES.first(), AuthConstants.DEFAULT_ACCOUNT_TYPE)
    private val owner = Account("owner@example.com", AuthConstants.DEFAULT_ACCOUNT_TYPE)

    @Before
    fun setUp() {
        assertTrue(manager.addAccountExplicitly(device, "revoked-device-token", null))
        assertTrue(manager.addAccountExplicitly(owner, "valid-owner-token", null))
    }

    @Test
    fun rejectedDeviceAccountTokenIsSkippedAndOwnerCookieStillCollected() {
        val collected = CheckinManager.collectCheckinAccounts(
            arrayOf(device, owner),
            manager,
        ) { account, _ ->
            if (account == device) throw NotOkayException("Error=BadAuthentication", 403)
            "owner-lsid"
        }

        assertEquals(1, collected.size)
        assertEquals(owner.name, collected[0].name)
        assertEquals("owner-lsid", collected[0].authToken)
    }

    @Test
    fun rejectedSoleDeviceAccountYieldsEmptyAccountListWithoutAborting() {
        val collected = CheckinManager.collectCheckinAccounts(
            arrayOf(device),
            manager,
        ) { _, _ -> throw NotOkayException("Error=BadAuthentication", 403) }

        assertTrue(collected.isEmpty())
    }

    @Test
    fun accountWithoutMasterTokenIsSkipped() {
        val noToken = Account("notoken@example.com", AuthConstants.DEFAULT_ACCOUNT_TYPE)
        assertTrue(manager.addAccountExplicitly(noToken, null, null))
        val called = mutableListOf<String>()

        val collected = CheckinManager.collectCheckinAccounts(
            arrayOf(noToken, owner),
            manager,
        ) { account, _ ->
            called += account.name
            "owner-lsid"
        }

        assertEquals(listOf(owner.name), called)
        assertEquals(1, collected.size)
        assertEquals(owner.name, collected[0].name)
    }

    @Test(expected = IOException::class)
    fun networkFailureStillPropagates() {
        CheckinManager.collectCheckinAccounts(
            arrayOf(device),
            manager,
        ) { _, _ -> throw IOException("offline") }
    }

    @Test
    fun checkinServiceOnlySyncsVisibleOwnerAccounts() {
        val marked = Account("marked-device@example.com", AuthConstants.DEFAULT_ACCOUNT_TYPE)
        assertTrue(manager.addAccountExplicitly(marked, "token", null))
        manager.setUserData(marked, DeviceAccount.MARKER, "1")

        val synced = CheckinService.accountsToSync(context).toList()

        assertEquals(listOf(owner), synced)
    }
}
