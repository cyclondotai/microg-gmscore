/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.calendar

import android.accounts.Account
import android.accounts.AccountManager
import android.content.ContentResolver
import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.cyclon.DeviceAccount
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowSystemProperties

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class CalendarSyncAccountsReceiverTest {
    @After fun cleanup() { ShadowSystemProperties.override(DeviceAccount.SHOW_PROPERTY, "") }

    // CYC-2073: the calendar default never applies to Cyclon's device account, even while a test phone shows it.
    @Test fun defaultNeverAppliesToTheDeviceAccount() {
        val context = RuntimeEnvironment.getApplication()
        val owner = Account("owner@example.invalid", "com.google")
        val device = Account(DeviceAccount.ADDRESSES.first(), "com.google")
        AccountManager.get(context).addAccountExplicitly(owner, null, null)
        AccountManager.get(context).addAccountExplicitly(device, null, null)
        ShadowSystemProperties.override(DeviceAccount.SHOW_PROPERTY, "1")
        assertEquals(listOf(owner), CalendarSyncAccountsReceiver.defaultAccounts(context))
    }

    // An account on by the earlier download-only default is two-way after the update, with every calendar still stored
    // read-only: it syncs at once (as Android's switches allow), so its calendars turn writable without waiting up to an hour.
    @Test fun anUpdatedTwoWayAccountSyncsAtOnceUntilItsAccessIsFresh() {
        val context = RuntimeEnvironment.getApplication()
        val authority = CalendarSyncPreferences.AUTHORITY
        val owner = Account("owner@example.invalid", "com.google")
        AccountManager.get(context).addAccountExplicitly(owner, null, null)
        context.getSharedPreferences(CalendarSyncPreferences.PREFERENCES, Context.MODE_PRIVATE).edit().clear()
            .putBoolean("${owner.type}:${owner.name}:defaultEnabled", true).commit()
        ContentResolver.setIsSyncable(owner, authority, 1)
        ContentResolver.setSyncAutomatically(owner, authority, true)
        fun requests() = ShadowContentResolver.getStatus(owner, authority, true).syncRequests
        // Android's Auto-sync is off: nothing is requested.
        ContentResolver.setMasterSyncAutomatically(false)
        CalendarSyncAccountsReceiver.applyDefaults(context)
        assertEquals(0, requests())
        ContentResolver.setMasterSyncAutomatically(true)
        CalendarSyncAccountsReceiver.applyDefaults(context)
        assertEquals(1, requests())
        // Once Google's calendar list has set the access levels, nothing more is requested.
        CalendarSyncPreferences(context, owner).accessFresh = true
        CalendarSyncAccountsReceiver.applyDefaults(context)
        assertEquals(1, requests())
        // Nor for an owner's saved download only.
        CalendarSyncPreferences(context, owner).run { configure(true, false); accessFresh = false }
        val before = requests()
        CalendarSyncAccountsReceiver.applyDefaults(context)
        assertEquals(before, requests())
    }
}
