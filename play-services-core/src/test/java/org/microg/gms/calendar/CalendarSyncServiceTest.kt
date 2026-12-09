/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.calendar

import android.accounts.Account
import android.accounts.AccountManager
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.cyclon.DeviceAccount
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** CYC-2073: what a sync of ours does before any network request. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class CalendarSyncServiceTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val account = Account("calendar-sync@example.invalid", "com.google")
    private val authority = CalendarSyncPreferences.AUTHORITY
    private val realHandOver = CalendarSyncService.handOver
    private val realWouldHandOver = CalendarSyncService.wouldHandOver
    private var handOvers = 0
    private lateinit var prefs: CalendarSyncPreferences
    @Before fun setup() {
        context.getSharedPreferences(CalendarSyncPreferences.PREFERENCES, Context.MODE_PRIVATE).edit().clear().commit()
        AccountManager.get(context).addAccountExplicitly(account, null, null)
        prefs = CalendarSyncPreferences(context, account)
        CalendarSyncService.handOver = { handOvers++ }
        CalendarSyncService.wouldHandOver = { false }
    }
    @After fun cleanup() {
        CalendarSyncService.handOver = realHandOver; CalendarSyncService.wouldHandOver = realWouldHandOver
    }
    private fun extras(vararg keys: String) = Bundle().apply { keys.forEach { putBoolean(it, true) } }
    private fun periodics() = ContentResolver.getPeriodicSyncs(account, authority).map { it.extras.keySet().toSet() }

    // H1: the hand-over never runs on the sync thread (stepping aside cancels this sync and interrupted the slot check), and
    // the sync then neither runs nor schedules ours again.
    @Test fun aDueHandOverIsLeftToTheWorkerAndNothingIsScheduled() {
        CalendarSyncService.wouldHandOver = { true }
        assertNull(CalendarSyncService.prepare(context, account, Bundle()))
        assertEquals(1, handOvers)
        assertTrue(periodics().isEmpty())
        assertEquals(-1, ContentResolver.getIsSyncable(account, authority))
        // Without WorkManager the sync goes on as before.
        CalendarSyncService.handOver = { throw IllegalStateException("fixture") }
        assertNotNull(CalendarSyncService.prepare(context, account, Bundle()))
    }
    @Test fun nothingRunsWhileOursStepsAsideOrIsAside() {
        prefs.ensureDefaults()
        ContentResolver.removePeriodicSync(account, authority, CalendarSyncPreferences.periodicExtras())
        context.getSharedPreferences(CalendarSyncPreferences.PREFERENCES, Context.MODE_PRIVATE).edit()
            .putBoolean(CalendarSyncPreferences.STEPPING_ASIDE, true).commit()
        assertNull(CalendarSyncService.prepare(context, account, Bundle()))
        assertTrue(periodics().isEmpty())
        context.getSharedPreferences(CalendarSyncPreferences.PREFERENCES, Context.MODE_PRIVATE).edit()
            .remove(CalendarSyncPreferences.STEPPING_ASIDE).commit()
        context.packageManager.setComponentEnabledSetting(ComponentName(context, CalendarHandover.SERVICE),
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
        assertNull(CalendarSyncService.prepare(context, account, Bundle()))
        assertTrue(periodics().isEmpty())
        assertEquals(0, handOvers)
    }
    // As Google's adapter: Android's initialization sync marks the account syncable and syncs nothing; Android requests the
    // real sync once the account is syncable.
    @Test fun anInitializationSyncOnlyMarksTheAccountSyncable() {
        prefs.configure(true)
        ContentResolver.setIsSyncable(account, authority, -1)
        assertNull(CalendarSyncService.prepare(context, account, extras(ContentResolver.SYNC_EXTRAS_INITIALIZE)))
        assertEquals(1, ContentResolver.getIsSyncable(account, authority))
        assertTrue(ContentResolver.getSyncAutomatically(account, authority))
        // A new account gets its default and is syncable; still no network pass in the initialization sync.
        val other = Account("second@example.invalid", "com.google")
        AccountManager.get(context).addAccountExplicitly(other, null, null)
        assertNull(CalendarSyncService.prepare(context, other, extras(ContentResolver.SYNC_EXTRAS_INITIALIZE)))
        assertTrue(CalendarSyncPreferences(context, other).enabled)
        assertEquals(1, ContentResolver.getIsSyncable(other, authority))
        assertNotNull(CalendarSyncService.prepare(context, other, Bundle()))
    }
    // A change on the phone requests an upload-only sync for every account: download only has nothing to send.
    @Test fun anUploadOnlySyncRunsOnlyForTwoWay() {
        prefs.configure(true, false)
        assertNull(CalendarSyncService.prepare(context, account, extras(ContentResolver.SYNC_EXTRAS_UPLOAD)))
        assertNotNull(CalendarSyncService.prepare(context, account, extras(ContentResolver.SYNC_EXTRAS_UPLOAD, ContentResolver.SYNC_EXTRAS_MANUAL)))
        assertNotNull(CalendarSyncService.prepare(context, account, Bundle()))
        prefs.configure(true, true)
        assertNotNull(CalendarSyncService.prepare(context, account, extras(ContentResolver.SYNC_EXTRAS_UPLOAD)))
        // Two-way is the default: an account on only by default uploads its changes too.
        val other = Account("default@example.invalid", "com.google")
        AccountManager.get(context).addAccountExplicitly(other, null, null)
        assertNotNull(CalendarSyncService.prepare(context, other, extras(ContentResolver.SYNC_EXTRAS_UPLOAD)))
        assertTrue(CalendarSyncPreferences(context, other).twoWay)
        assertFalse(CalendarSyncPreferences(context, other).hasSavedChoice)
    }
    @Test fun offAndTheDeviceAccountSyncNothing() {
        prefs.configure(false)
        assertNull(CalendarSyncService.prepare(context, account, Bundle()))
        val device = Account(DeviceAccount.ADDRESSES.first(), "com.google")
        AccountManager.get(context).addAccountExplicitly(device, null, null)
        assertNull(CalendarSyncService.prepare(context, device, Bundle()))
        assertEquals(-1, ContentResolver.getIsSyncable(device, authority))
    }
    // One calendar Google refuses to list (a free/busy calendar turned on, one unshared meanwhile) is skipped: the sync is
    // partial, not an authorization problem. A 401, a rate limit or any other failure still sets the status from the error.
    @Test fun onlyACalendarGoogleRefusesIsSkippedAsPartial() {
        for (status in listOf(400, 403, 404, 410)) assertTrue(CalendarSyncService.calendarRefused(org.microg.gms.calendar.sync.CalendarRequestException(status)))
        assertTrue(CalendarSyncService.calendarRefused(org.microg.gms.calendar.sync.CalendarRequestException(403, reason = "forbidden")))
        for (failure in listOf(null, org.microg.gms.calendar.sync.CalendarRequestException(401), org.microg.gms.calendar.sync.CalendarRequestException(429),
            org.microg.gms.calendar.sync.CalendarRequestException(403, rateLimited = true), org.microg.gms.calendar.sync.CalendarRequestException(500),
            org.microg.gms.calendar.sync.CalendarRequestException(403, reason = "insufficientPermissions"),
            org.microg.gms.calendar.sync.CalendarRequestException(403, reason = "authError"),
            java.io.IOException("offline"), IllegalStateException("store")))
            assertFalse(CalendarSyncService.calendarRefused(failure))
        // The engine throws an account-level 403 (the token's scope or sign-in), which reports "authorization", as a 401 does.
        for (reason in listOf("insufficientPermissions", "authError"))
            assertTrue(CalendarSyncService.authorizationFailure(org.microg.gms.calendar.sync.CalendarRequestException(403, reason = reason)))
        assertTrue(CalendarSyncService.authorizationFailure(org.microg.gms.calendar.sync.CalendarRequestException(401)))
        assertFalse(CalendarSyncService.authorizationFailure(org.microg.gms.calendar.sync.CalendarRequestException(403, rateLimited = true)))
        assertFalse(CalendarSyncService.authorizationFailure(org.microg.gms.calendar.sync.CalendarRequestException(503)))
        // Per-event refused/failed uploads report "partial", not "success".
        assertEquals("partial", CalendarSyncService.statusOf(org.microg.gms.calendar.sync.CalendarReport(events = 1, conflicts = 0, failedUploads = 1)))
        assertEquals("success", CalendarSyncService.statusOf(org.microg.gms.calendar.sync.CalendarReport(events = 1, conflicts = 0)))
    }
}
