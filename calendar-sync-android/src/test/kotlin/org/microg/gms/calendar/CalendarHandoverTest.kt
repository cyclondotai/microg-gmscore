/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.calendar

import android.Manifest
import android.accounts.Account
import android.accounts.AccountManager
import android.content.ComponentName
import android.content.ContentProviderClient
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Bundle
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.calendar.CalendarHandover.Owner
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowSystemProperties

/** CYC-2073: calendar sync on by default (download only) and stepping aside for the Google Calendar app's own adapter. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class CalendarHandoverTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val account = Account("calendar-handover@example.invalid", "com.google")
    private val authority = CalendarSyncPreferences.AUTHORITY
    private lateinit var prefs: CalendarSyncPreferences
    private val ours get() = ComponentName(context.packageName, CalendarHandover.SERVICE)
    private val realSlotHolder = CalendarHandover.slotHolder
    private val realOnline = CalendarHandover.online
    private val realSettle = CalendarHandover.settleMillis
    private val realUptime = CalendarHandover.uptime
    private val realNow = CalendarHandover.now
    private val realAccess = CalendarHandover.accountAccess
    private val realDefaultTwoWay = CalendarSyncPreferences.defaultTwoWay
    private var clock = 1_800_000_000_000L
    private var uptime = 10 * CalendarHandover.BOOT_SETTLE_UPTIME
    @Before fun setup() {
        CalendarHandover.slotHolder = { CalendarHandover.GOOGLE_CALENDAR }; CalendarHandover.settleMillis = 0
        CalendarHandover.online = { true }
        CalendarHandover.uptime = { uptime }; CalendarHandover.now = { clock }; CalendarHandover.accountAccess = { _, _ -> true }
        // The hand-over tests run an account in download only (prefs.configure(true)); the default tests use the shipped default.
        CalendarSyncPreferences.defaultTwoWay = false
        context.getSharedPreferences(CalendarSyncPreferences.PREFERENCES, Context.MODE_PRIVATE).edit().clear().commit()
        AccountManager.get(context).addAccountExplicitly(account, null, null)
        prefs = CalendarSyncPreferences(context, account)
    }
    @After fun cleanup() {
        CalendarHandover.FORCE_OURS.forEach { ShadowSystemProperties.override(it, "") }
        CalendarHandover.adapterXml = CalendarHandover.loadAdapterXml
        CalendarHandover.slotHolder = realSlotHolder; CalendarHandover.online = realOnline; CalendarHandover.settleMillis = realSettle
        CalendarHandover.uptime = realUptime; CalendarHandover.now = realNow; CalendarHandover.accountAccess = realAccess
        CalendarSyncPreferences.defaultTwoWay = realDefaultTwoWay
    }
    private fun adapterXml(authority: String, type: String = "com.google") = Xml.newPullParser().apply {
        setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        setInput(StringReader("""<sync-adapter xmlns:android="http://schemas.android.com/apk/res/android"
            android:contentAuthority="$authority" android:accountType="$type" android:supportsUploading="true" />"""))
    }
    /** The Google Calendar app as Android sees it; [adapter]: the authority its sync-adapter service declares, null for none. */
    private fun googleCalendar(enabled: Boolean = true, read: Boolean = true, write: Boolean = true, adapter: String? = authority, version: Long = 1,
        stopped: Boolean = false) {
        val flag = PackageInfo.REQUESTED_PERMISSION_GRANTED
        val app = ApplicationInfo().apply {
            packageName = CalendarHandover.GOOGLE_CALENDAR; this.enabled = enabled
            if (stopped) flags = flags or ApplicationInfo.FLAG_STOPPED
        }
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = CalendarHandover.GOOGLE_CALENDAR
            applicationInfo = app
            longVersionCode = version
            requestedPermissions = arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
            requestedPermissionsFlags = intArrayOf(if (read) flag else 0, if (write) flag else 0)
        })
        val intent = Intent(CalendarHandover.SYNC_ADAPTER).setPackage(CalendarHandover.GOOGLE_CALENDAR)
        shadowOf(context.packageManager).removeResolveInfosForIntent(intent, CalendarHandover.GOOGLE_CALENDAR)
        if (adapter != null) shadowOf(context.packageManager).addResolveInfoForIntent(intent, ResolveInfo().apply {
            serviceInfo = ServiceInfo().apply {
                packageName = CalendarHandover.GOOGLE_CALENDAR; name = "com.google.android.syncadapters.calendar.CalendarSyncAdapterService"
                applicationInfo = app
            }
        })
        CalendarHandover.adapterXml = { _, _ -> adapterXml(adapter ?: "") }
    }
    private fun store(): ContentProviderClient {
        val provider = Robolectric.buildContentProvider(CalendarSqlFixtureProvider::class.java).create().get()
        ShadowContentResolver.registerProviderInternal(authority, provider)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        fixture = provider
        return requireNotNull(context.contentResolver.acquireContentProviderClient(authority))
    }
    private lateinit var fixture: CalendarSqlFixtureProvider
    private fun ContentProviderClient.calendar(marker: String?, access: Int = Calendars.CAL_ACCESS_OWNER, syncing: Int = 1, of: Account = account) =
        ContentUris.parseId(requireNotNull(insert(Calendars.CONTENT_URI, ContentValues().apply {
            put(Calendars.ACCOUNT_NAME, of.name); put(Calendars.ACCOUNT_TYPE, of.type); put(Calendars._SYNC_ID, "cal-$marker-$access-$syncing")
            put(Calendars.CAL_SYNC1, marker); put(Calendars.CALENDAR_ACCESS_LEVEL, access); put(Calendars.SYNC_EVENTS, syncing)
        })))
    private fun ContentProviderClient.event(calendar: Long, remote: String?, dirty: Boolean = false, ours: Boolean = true, deleted: Boolean = false) =
        ContentUris.parseId(requireNotNull(insert(Events.CONTENT_URI, ContentValues().apply {
            put(Events.CALENDAR_ID, calendar); put(Events._SYNC_ID, remote); put(Events.TITLE, "fixture")
            if (ours && remote != null) put(Events.SYNC_DATA1, AndroidCalendarStore.MARKER)
            put(Events.DIRTY, if (dirty) 1 else 0); put(Events.DELETED, if (deleted) 1 else 0)
        })))
    private fun ContentProviderClient.count(table: Uri, selection: String? = null, vararg args: String) =
        requireNotNull(query(table, null, selection, arrayOf(*args), null)).use { it.count }
    private fun state() = context.getSharedPreferences(CalendarSyncPreferences.PREFERENCES, Context.MODE_PRIVATE)
    private fun periodics() = ContentResolver.getPeriodicSyncs(account, authority).map { it.extras.keySet().toSet() }
    private fun marker() = setOf(CalendarSyncPreferences.PERIODIC)

    @Test fun googleCanSyncOnlyWhenInstalledEnabledAndPermitted() {
        assertTrue(CalendarHandover.googleCanSync(true, true, true, true, true))
        for (missing in 0..5) assertFalse(CalendarHandover.googleCanSync(missing != 0, missing != 1, missing != 2, missing != 3, missing != 4, missing == 5))
        assertEquals(Owner.OURS, CalendarHandover.decide(false, false, false))
        assertEquals(Owner.OURS, CalendarHandover.decide(true, true, false))
        assertEquals(Owner.OURS, CalendarHandover.decide(true, false, true))
        assertEquals(Owner.OURS, CalendarHandover.decide(true, false, false, backingOff = true))
        assertEquals(Owner.GOOGLE, CalendarHandover.decide(true, false, false))
        assertFalse(CalendarHandover.googleCanSync(context))
        googleCalendar(write = false); assertFalse(CalendarHandover.googleCanSync(context))
        googleCalendar(enabled = false); assertFalse(CalendarHandover.googleCanSync(context))
        googleCalendar(); assertTrue(CalendarHandover.googleCanSync(context))
    }

    // Ours steps aside only for an app whose enabled sync-adapter service is for Google accounts and com.android.calendar.
    @Test fun googleCanSyncNeedsItsCalendarSyncAdapter() {
        googleCalendar(adapter = null); assertFalse(CalendarHandover.googleCanSync(context))
        googleCalendar(adapter = "com.android.contacts"); assertFalse(CalendarHandover.googleCanSync(context))
        googleCalendar(); assertTrue(CalendarHandover.googleCanSync(context))
        assertFalse(CalendarHandover.calendarAdapter(adapterXml(authority, "com.example")))
        assertTrue(CalendarHandover.calendarAdapter(adapterXml(authority)))
        googleCalendar(adapter = null)
        prefs.configure(true)
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        assertFalse(CalendarHandover.steppedAside(context))
    }

    // Google's adapter starts from nothing of ours: our calendars and their events, a download-only local edit and delete
    // included, leave the phone before ours steps aside; a calendar that is not ours stays.
    @Test fun steppingAsideRemovesOurRowsFirst() {
        val client = store()
        prefs.configure(true)
        val ours = client.calendar(AndroidCalendarStore.MARKER, Calendars.CAL_ACCESS_READ)
        client.event(ours, "clean"); client.event(ours, "edited", dirty = true); client.event(ours, "deleted", dirty = true, deleted = true)
        client.event(ours, null, dirty = true, ours = false) // inserted by another app
        val other = client.calendar(null)
        client.event(other, null, dirty = true, ours = false)
        val second = Account("second@example.invalid", "com.google") // ours is off for it, its rows go too
        AccountManager.get(context).addAccountExplicitly(second, null, null)
        client.event(client.calendar(AndroidCalendarStore.MARKER, of = second), "kept-while-off")
        googleCalendar()
        // Ours can no longer sync before its rows leave, and the hourly check is scheduled before ours disables itself.
        var disabledDuringRemoval = false
        fixture.beforeBatch = { disabledDuringRemoval = CalendarHandover.steppedAside(context) }
        var scheduledWhileEnabled = false
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context) { scheduledWhileEnabled = !CalendarHandover.steppedAside(context) })
        assertTrue(disabledDuringRemoval); assertTrue(scheduledWhileEnabled)
        assertTrue(CalendarHandover.steppedAside(context))
        assertEquals(0, client.count(Calendars.CONTENT_URI, "${Calendars.CAL_SYNC1}=?", AndroidCalendarStore.MARKER))
        assertEquals(0, client.count(Events.CONTENT_URI, "${Events.SYNC_DATA1}=?", AndroidCalendarStore.MARKER))
        assertEquals(0, client.count(Events.CONTENT_URI, "${Events.CALENDAR_ID}=?", ours.toString()))
        assertEquals(1, client.count(Events.CONTENT_URI, "${Events.CALENDAR_ID}=?", other.toString()))
    }
    // A sync of ours that passed its checks before the hand-over: the "stepping aside" flag is set before our rows start to
    // leave, so its next step and every store write refuse, and a calendar of ours that still lands meanwhile is removed by
    // one more pass before the hand-over counts as complete.
    @Test fun aWriteOfOursThatLandsDuringTheHandOverIsRemovedToo() {
        val client = store()
        prefs.configure(true)
        client.event(client.calendar(AndroidCalendarStore.MARKER), "clean")
        googleCalendar()
        var flagged = false
        fixture.beforeBatch = { flagged = prefs.steppingAside && !prefs.mayWrite }
        var late = false
        CalendarHandover.slotHolder = {
            if (!late) { late = true; client.event(client.calendar(AndroidCalendarStore.MARKER, syncing = 0), "late") }
            CalendarHandover.GOOGLE_CALENDAR
        }
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context))
        assertTrue(late); assertTrue(flagged)
        assertEquals(0, client.count(Calendars.CONTENT_URI, "${Calendars.CAL_SYNC1}=?", AndroidCalendarStore.MARKER))
        assertEquals(0, client.count(Events.CONTENT_URI, "${Events.SYNC_DATA1}=?", AndroidCalendarStore.MARKER))
        assertTrue(state().getBoolean(CalendarSyncPreferences.ROWS_REMOVED, false))
        assertTrue(prefs.steppingAside)
        // Taking back clears the flag, so ours can write again.
        googleCalendar(read = false)
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        assertFalse(prefs.steppingAside); assertTrue(prefs.mayWrite)
    }
    // A process death after ours disabled itself and before its rows left: the next evaluation does not take that for a
    // finished hand-over. It removes our rows first, or, if it cannot, undoes the hand-over.
    @Test fun aHandOverCutShortFinishesItsRemovalOrIsUndone() {
        val client = store()
        prefs.configure(true)
        client.event(client.calendar(AndroidCalendarStore.MARKER), "clean")
        googleCalendar()
        fun dieMidway() {
            state().edit().putBoolean(CalendarSyncPreferences.STEPPING_ASIDE, true).commit()
            context.packageManager.setComponentEnabledSetting(ours, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
        }
        dieMidway()
        fixture.beforeBatch = { throw android.content.OperationApplicationException("fixture") }
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        assertFalse(CalendarHandover.steppedAside(context)); assertFalse(prefs.steppingAside); assertTrue(prefs.rebuild)
        assertEquals("cleanup" to null, CalendarHandover.reason(context))
        assertEquals(1, client.count(Calendars.CONTENT_URI, "${Calendars.CAL_SYNC1}=?", AndroidCalendarStore.MARKER))
        dieMidway()
        fixture.beforeBatch = null
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context))
        assertTrue(CalendarHandover.steppedAside(context))
        assertEquals(0, client.count(Calendars.CONTENT_URI, "${Calendars.CAL_SYNC1}=?", AndroidCalendarStore.MARKER))
        assertEquals(0, client.count(Events.CONTENT_URI, "${Events.SYNC_DATA1}=?", AndroidCalendarStore.MARKER))
        assertTrue(state().getBoolean(CalendarSyncPreferences.ROWS_REMOVED, false))
    }
    // A hand-over cut short after an earlier time aside: that time's liveness counter and recorded _id do not judge the new
    // hand-over stalled before it is finished.
    @Test fun anUnfinishedHandOverIgnoresAnEarlierLivenessCount() {
        val client = store()
        ContentResolver.setMasterSyncAutomatically(true)
        prefs.configure(true)
        client.event(client.calendar(AndroidCalendarStore.MARKER), "clean")
        googleCalendar()
        state().edit().putInt("checks", CalendarHandover.LIVENESS_CHECKS).putLong("asideNewest", Long.MAX_VALUE)
            .putBoolean(CalendarSyncPreferences.STEPPING_ASIDE, true).commit()
        context.packageManager.setComponentEnabledSetting(ours, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context, hourly = true))
        assertTrue(CalendarHandover.steppedAside(context))
        assertTrue(state().getBoolean(CalendarSyncPreferences.ROWS_REMOVED, false))
        assertEquals(0, state().getInt("checks", -1))
        assertEquals(0, client.count(Calendars.CONTENT_URI, "${Calendars.CAL_SYNC1}=?", AndroidCalendarStore.MARKER))
    }
    // Sync turned off after two-way (or during a transfer hold) keeps the account's calendars: unsent rows in them never
    // reached Google, so ours keeps the slot instead of removing them; once nothing is unsent it hands over.
    @Test fun anAccountTurnedOffWithUnsentTwoWayRowsKeepsOurs() {
        val client = store()
        prefs.configure(true, true)
        val writable = client.calendar(AndroidCalendarStore.MARKER)
        val created = client.event(writable, null, dirty = true, ours = false) // made on the phone, not uploaded yet
        prefs.configure(false)
        googleCalendar()
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        assertFalse(CalendarHandover.steppedAside(context))
        assertEquals("two_way" to account.name, CalendarHandover.reason(context))
        assertEquals(1, client.count(Events.CONTENT_URI, "${Events._ID}=?", created.toString()))
        client.update(Events.CONTENT_URI, ContentValues().apply { put(Events.DIRTY, 0); put(Events._SYNC_ID, "uploaded") },
            "${Events._ID}=?", arrayOf(created.toString()))
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context))
        // A hold with sync off and a row Switch copied in keeps ours the same way.
        googleCalendar(read = false); assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        prefs.configure(true, false); prefs.beginMigration()
        val copied = client.calendar(AndroidCalendarStore.MARKER, Calendars.CAL_ACCESS_READ)
        client.event(copied, null, dirty = true, ours = false)
        prefs.configure(false)
        googleCalendar()
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        assertEquals(1, client.count(Events.CONTENT_URI, "${Events.CALENDAR_ID}=?", copied.toString()))
    }
    // A draft whose create Google refused (DIRTY 0, no Google id, marked as a failed create) is the owner's only copy: after a
    // switch to download only it still keeps ours, and the hand-over waits until the draft is gone.
    @Test fun aFailedCreateDraftKeepsOursInDownloadOnly() {
        val client = store()
        prefs.configure(true, true)
        val cal = client.calendar(AndroidCalendarStore.MARKER)
        client.event(cal, "clean")
        val draft = ContentUris.parseId(requireNotNull(client.insert(Events.CONTENT_URI, ContentValues().apply {
            put(Events.CALENDAR_ID, cal); put(Events.TITLE, "draft"); put(Events.DIRTY, 0)
            put(Events.SYNC_DATA5, AndroidCalendarStore.FAILED_CREATE)
        })))
        prefs.configure(true, false)
        googleCalendar()
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        assertFalse(CalendarHandover.steppedAside(context))
        assertEquals("two_way" to account.name, CalendarHandover.reason(context))
        assertEquals(2, client.count(Events.CONTENT_URI, "${Events.CALENDAR_ID}=?", cal.toString()))
        // The owner deletes the draft: nothing keeps ours any more.
        client.update(Events.CONTENT_URI, ContentValues().apply { put(Events.DELETED, 1) }, "${Events._ID}=?", arrayOf(draft.toString()))
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context))
        assertTrue(CalendarHandover.steppedAside(context))
        assertEquals(0, client.count(Events.CONTENT_URI, "${Events.CALENDAR_ID}=?", cal.toString()))
    }
    // A calendar with our marker is no sign that Google's adapter syncs the account.
    @Test fun ourOwnCalendarsAreNoEvidenceOfLiveness() {
        val client = store()
        ContentResolver.setMasterSyncAutomatically(true)
        prefs.configure(true)
        googleCalendar()
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context))
        client.calendar(AndroidCalendarStore.MARKER)
        repeat(CalendarHandover.LIVENESS_CHECKS - 1) { assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context, hourly = true)) }
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context, hourly = true))
        assertEquals("stalled" to account.name, CalendarHandover.reason(context))
    }
    // The slot is per account type and authority: one two-way account keeps ours for every account, whatever rows it has, and
    // nothing of ours is removed. Calendar sync names the account.
    @Test fun anyTwoWayAccountKeepsTheSlotForAll() {
        val client = store()
        prefs.configure(true)
        val ours = client.calendar(AndroidCalendarStore.MARKER)
        client.event(ours, "clean")
        val second = Account("second@example.invalid", "com.google")
        AccountManager.get(context).addAccountExplicitly(second, null, null)
        CalendarSyncPreferences(context, second).configure(true, true)
        googleCalendar()
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        assertFalse(CalendarHandover.steppedAside(context))
        assertEquals("two_way" to second.name, CalendarHandover.reason(context))
        assertEquals(1, client.count(Events.CONTENT_URI))
        CalendarSyncPreferences(context, second).configure(true, false)
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context))
        assertNull(CalendarHandover.reason(context))
        assertEquals(0, client.count(Events.CONTENT_URI))
    }
    // A removal that leaves a row of ours behind is undone: ours is enabled and scheduled again, keeps the slot and says why.
    @Test fun aFailedRemovalUndoesAndKeepsOurs() {
        val client = store()
        prefs.configure(true)
        client.event(client.calendar(AndroidCalendarStore.MARKER), "clean")
        fixture.beforeBatch = { throw android.content.OperationApplicationException("fixture") }
        googleCalendar()
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        assertFalse(CalendarHandover.steppedAside(context))
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, context.packageManager.getComponentEnabledSetting(ours))
        assertEquals("cleanup" to null, CalendarHandover.reason(context))
        assertEquals(listOf(marker()), periodics())
        assertEquals(1, client.count(Calendars.CONTENT_URI))
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context)) // nothing in the way any more
        assertEquals(0, client.count(Calendars.CONTENT_URI))
    }
    // Without calendar permission ours cannot remove rows it created: it does not step aside, and says why.
    @Test fun withoutPermissionOursStaysWhileItsRowsMayRemain() {
        prefs.configure(true)
        prefs.markOwnRows()
        googleCalendar()
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        assertFalse(CalendarHandover.steppedAside(context))
        assertEquals("cleanup" to null, CalendarHandover.reason(context))
        // A phone whose rows already left (or never existed) steps aside without the permission.
        state().edit().putBoolean(CalendarSyncPreferences.OWN_ROWS, false).commit()
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context))
    }
    // Android keeps the slot with ours after the component is disabled: ours takes it back at once and tries again 15 minutes
    // later, four times, then waits for a new version of the Google Calendar app (C1: one wait in PackageManagerService's first
    // minute used to lock the hand-over out for good).
    @Test fun unclaimedRetriesFourTimesThenWaitsForANewVersion() {
        prefs.configure(true)
        CalendarHandover.slotHolder = { context.packageName }
        googleCalendar()
        val retries = mutableListOf<Long>()
        fun evaluate() = CalendarHandover.evaluate(context, retryIn = { retries += it })
        assertEquals(Owner.OURS, evaluate())
        assertFalse(CalendarHandover.steppedAside(context)); assertTrue(prefs.rebuild); assertFalse(prefs.steppingAside)
        assertEquals("unclaimed" to null, CalendarHandover.reason(context))
        assertEquals(listOf(CalendarHandover.UNCLAIMED_RETRY_MILLIS), retries)
        assertFalse(state().contains("stalledVersion"))
        // Before the retry is due nothing is tried: the pending retry is asked for again.
        clock += 60_000; retries.clear()
        assertEquals(Owner.OURS, evaluate())
        assertEquals(listOf(CalendarHandover.UNCLAIMED_RETRY_MILLIS - 60_000), retries)
        assertFalse(CalendarHandover.wouldHandOver(context))
        repeat(CalendarHandover.UNCLAIMED_RETRIES) {
            clock += CalendarHandover.UNCLAIMED_RETRY_MILLIS; retries.clear()
            assertEquals(Owner.OURS, evaluate())
            assertEquals("unclaimed" to null, CalendarHandover.reason(context))
        }
        // Five attempts in all: ours now waits for a new version, with no retry pending.
        assertTrue(retries.isEmpty())
        assertEquals(1L, state().getLong("stalledVersion", -1))
        CalendarHandover.slotHolder = { CalendarHandover.GOOGLE_CALENDAR }
        clock += 24 * 3_600_000L
        assertEquals(Owner.OURS, evaluate())
        assertEquals("unclaimed" to null, CalendarHandover.reason(context))
        googleCalendar(version = 2)
        assertEquals(Owner.GOOGLE, evaluate())
        assertNull(CalendarHandover.reason(context))
        assertFalse(state().contains("stalledVersion")); assertFalse(state().contains("unclaimedCount"))
    }
    // A retry that Android lets through hands over and clears the count, so the next version starts with every retry again.
    @Test fun aClaimOnRetryHandsOver() {
        prefs.configure(true)
        CalendarHandover.slotHolder = { context.packageName }
        googleCalendar()
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        CalendarHandover.slotHolder = { CalendarHandover.GOOGLE_CALENDAR }
        clock += CalendarHandover.UNCLAIMED_RETRY_MILLIS
        assertFalse(CalendarHandover.wouldHandOver(context)) // within the hour of an attempt only the retry starts it
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context))
        assertTrue(CalendarHandover.steppedAside(context))
        assertFalse(state().contains("unclaimedCount")); assertFalse(state().contains("unclaimedRetryAt"))
    }
    // Phones whose earlier build gave up after one 10 s wait (reason "unclaimed", no record of why) try again after the update.
    @Test fun anEarlierBuildsUnclaimedLockoutIsDropped() {
        prefs.configure(true)
        googleCalendar()
        state().edit().putLong("stalledVersion", 1).putString("reason", "unclaimed").commit()
        clock += CalendarHandover.ATTEMPT_INTERVAL
        assertTrue(CalendarHandover.wouldHandOver(context))
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context))
        assertFalse(state().contains("stalledVersion"))
        // An earlier build's liveness record ("stalled") still waits for a new version.
        googleCalendar(read = false); assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        state().edit().putLong("stalledVersion", 1).putString("reason", "stalled").putString("reasonAccount", account.name).commit()
        googleCalendar()
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        assertEquals("stalled" to account.name, CalendarHandover.reason(context))
    }
    // PackageManagerService sends the change of a component disabled with DONT_KILL_APP 10 s late in its first minute, and only
    // that broadcast gives the slot away: a hand-over waits until that window is over and asks to be decided again then.
    @Test fun aHandOverWaitsForPackageManagersStartupWindow() {
        prefs.configure(true)
        googleCalendar()
        uptime = 30_000
        val retries = mutableListOf<Long>()
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context, retryIn = { retries += it }))
        assertEquals(listOf(CalendarHandover.BOOT_SETTLE_UPTIME - 30_000), retries)
        assertFalse(CalendarHandover.steppedAside(context)); assertFalse(prefs.steppingAside); assertFalse(prefs.rebuild)
        assertFalse(state().contains("stalledVersion")); assertNull(CalendarHandover.reason(context))
        assertEquals(listOf(marker()), periodics())
        // A sync of ours still leaves it to the worker, which waits again.
        assertTrue(CalendarHandover.wouldHandOver(context))
        uptime = CalendarHandover.BOOT_SETTLE_UPTIME
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context))
        assertTrue(CalendarHandover.steppedAside(context))
    }
    // A sync of ours asks without changing anything; it does not start a hand-over again within the hour of an attempt, so a
    // failed one (our rows could not leave) does not keep ours from syncing; never while aside.
    @Test fun wouldHandOverDecidesWithoutApplying() {
        val client = store()
        prefs.configure(true)
        client.event(client.calendar(AndroidCalendarStore.MARKER), "clean")
        assertFalse(CalendarHandover.wouldHandOver(context)) // no Google Calendar app
        googleCalendar()
        assertTrue(CalendarHandover.wouldHandOver(context))
        assertFalse(CalendarHandover.steppedAside(context)); assertFalse(prefs.steppingAside)
        assertEquals(1, client.count(Calendars.CONTENT_URI, "${Calendars.CAL_SYNC1}=?", AndroidCalendarStore.MARKER))
        fixture.beforeBatch = { throw android.content.OperationApplicationException("fixture") }
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        assertEquals("cleanup" to null, CalendarHandover.reason(context))
        assertFalse(CalendarHandover.wouldHandOver(context))
        clock += CalendarHandover.ATTEMPT_INTERVAL
        assertTrue(CalendarHandover.wouldHandOver(context))
        fixture.beforeBatch = null
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context))
        clock += CalendarHandover.ATTEMPT_INTERVAL
        assertFalse(CalendarHandover.wouldHandOver(context))
    }
    // H1: a sync of ours that ran on while ours stepped aside scheduled its periodic sync again, which Android then runs on
    // Google's adapter. Ours never schedules it while stepping aside or aside, and a hand-over (also one cut short) removes it.
    @Test fun ourPeriodicSyncNeverStaysWithGooglesAdapter() {
        store()
        prefs.configure(true)
        googleCalendar()
        state().edit().putBoolean(CalendarSyncPreferences.STEPPING_ASIDE, true).commit()
        ContentResolver.removePeriodicSync(account, authority, CalendarSyncPreferences.periodicExtras())
        prefs.schedulePeriodic()
        assertTrue(periodics().isEmpty())
        context.packageManager.setComponentEnabledSetting(ours, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
        ContentResolver.addPeriodicSync(account, authority, CalendarSyncPreferences.periodicExtras(), 3600) // an earlier build
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context))
        assertTrue(state().getBoolean(CalendarSyncPreferences.ROWS_REMOVED, false))
        assertTrue(periodics().isEmpty())
        prefs.schedulePeriodic(); assertTrue(periodics().isEmpty())
        ContentResolver.addPeriodicSync(account, authority, CalendarSyncPreferences.periodicExtras(), 3600)
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context, hourly = true))
        assertTrue(periodics().isEmpty())
    }
    // M4: Android runs no sync of a stopped package (force-stopped, or never opened since it was installed).
    @Test fun aStoppedGoogleCalendarAppCannotSync() {
        prefs.configure(true)
        googleCalendar(stopped = true)
        assertFalse(CalendarHandover.googleCanSync(context))
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        googleCalendar()
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context))
        googleCalendar(stopped = true)
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        assertFalse(CalendarHandover.steppedAside(context)); assertTrue(prefs.rebuild)
    }
    // Android drops every sync of an account Google's adapter may not use (SYNCABLE_NO_ACCOUNT_ACCESS): an account ours syncs
    // keeps ours, and says which; one that is off for ours does not.
    @Test fun anAccountGooglesAdapterMayNotUseKeepsOurs() {
        prefs.configure(true)
        val other = Account("second@example.invalid", "com.google")
        AccountManager.get(context).addAccountExplicitly(other, null, null)
        googleCalendar()
        CalendarHandover.accountAccess = { _, it -> it != other }
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context)) // ours does not sync it either
        CalendarSyncPreferences(context, other).configure(true)
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        assertFalse(CalendarHandover.steppedAside(context))
        assertEquals("no_access" to other.name, CalendarHandover.reason(context))
        CalendarHandover.accountAccess = { _, _ -> true }
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context))
    }
    // Two-way as the default (no saved choice) hands over once no row of ours is unsent; the owner's own two-way keeps ours.
    @Test fun aDefaultTwoWayAccountHandsOverOnceNothingIsUnsent() {
        val client = store()
        CalendarSyncPreferences.defaultTwoWay = true
        prefs.ensureDefaults()
        assertTrue(prefs.enabled); assertTrue(prefs.twoWay); assertFalse(prefs.twoWayChosen)
        val writable = client.calendar(AndroidCalendarStore.MARKER)
        val created = client.event(writable, null, dirty = true, ours = false)
        googleCalendar()
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        assertEquals("two_way" to account.name, CalendarHandover.reason(context))
        client.update(Events.CONTENT_URI, ContentValues().apply { put(Events.DIRTY, 0); put(Events._SYNC_ID, "uploaded") },
            "${Events._ID}=?", arrayOf(created.toString()))
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context))
        // The owner's saved two-way keeps ours with nothing unsent.
        googleCalendar(read = false); assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        prefs.configure(true, true)
        assertTrue(prefs.twoWayChosen)
        googleCalendar()
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        assertEquals("two_way" to account.name, CalendarHandover.reason(context))
    }
    // ServiceHealth: aside is "kept in sync by Google Calendar" only once its adapter has written each account with sync on.
    @Test fun googleSyncedNeedsACalendarFromGooglesAdapter() {
        val client = store()
        ContentResolver.setMasterSyncAutomatically(true)
        prefs.configure(true)
        assertNull(CalendarHandover.googleSynced(context, listOf(account)))
        googleCalendar()
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context))
        assertEquals(false, CalendarHandover.googleSynced(context, listOf(account)))
        client.calendar("google-calendar-id@group.calendar.google.com")
        assertEquals(true, CalendarHandover.googleSynced(context, listOf(account)))
        state().edit().remove(CalendarSyncPreferences.ROWS_REMOVED).commit() // a hand-over cut short
        assertEquals(false, CalendarHandover.googleSynced(context, listOf(account)))
    }
    // Android's initialization sync marks the account as the owner left it and syncs nothing, as Google's adapter does.
    @Test fun initializationOnlyMarksTheAccountSyncable() {
        prefs.configure(true)
        ContentResolver.setIsSyncable(account, authority, -1); ContentResolver.setSyncAutomatically(account, authority, false)
        assertTrue(prefs.initializeSyncable())
        assertEquals(1, ContentResolver.getIsSyncable(account, authority)); assertTrue(ContentResolver.getSyncAutomatically(account, authority))
        assertFalse(prefs.initializeSyncable())
        prefs.configure(false)
        ContentResolver.setIsSyncable(account, authority, -1)
        assertTrue(prefs.initializeSyncable())
        assertEquals(0, ContentResolver.getIsSyncable(account, authority))
    }
    // Liveness counts hourly checks that ran online with an account whose sync is on, not the clock. After six with no calendar
    // created for that account since the hand-over, ours takes back the slot, says why, and does not hand over again (however
    // often it is asked) until the Google Calendar app's version changes. The counter is kept in preferences.
    @Test fun handsBackWhenGooglesAdapterNeverSyncsAndDoesNotLoop() {
        val client = store()
        ContentResolver.setMasterSyncAutomatically(true)
        prefs.configure(true)
        client.calendar("local-calendar-from-before") // older than the hand-over: does not count
        googleCalendar()
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context))
        CalendarHandover.online = { false }
        repeat(10) { assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context, hourly = true)) }
        CalendarHandover.online = { true }
        repeat(10) { assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context)) } // not the hourly check
        ContentResolver.setSyncAutomatically(account, authority, false)
        repeat(10) { assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context, hourly = true)) } // no account whose sync is on
        ContentResolver.setSyncAutomatically(account, authority, true)
        repeat(5) { assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context, hourly = true)) }
        assertEquals(5, state().getInt("checks", 0))
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context, hourly = true))
        assertFalse(CalendarHandover.steppedAside(context)); assertTrue(prefs.rebuild)
        assertEquals("stalled" to account.name, CalendarHandover.reason(context))
        repeat(30) { assertEquals(Owner.OURS, CalendarHandover.evaluate(context, hourly = true)) }
        assertEquals("stalled" to account.name, CalendarHandover.reason(context))
        googleCalendar(version = 2)
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context))
        assertNull(CalendarHandover.reason(context))
        // Google's adapter writes this account: never stalled.
        client.calendar("google-calendar-id@group.calendar.google.com")
        repeat(10) { assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context, hourly = true)) }
    }
    // Android's switch is per account and authority: an account that is off for ours is off for Google's adapter too.
    @Test fun anAccountThatIsOffStaysOffForGooglesAdapterAndSaysSo() {
        val other = Account("second@example.invalid", "com.google")
        AccountManager.get(context).addAccountExplicitly(other, null, null)
        prefs.configure(true)
        CalendarSyncPreferences(context, other).configure(false)
        googleCalendar()
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context))
        assertTrue(prefs.googleSyncs); assertFalse(CalendarSyncPreferences(context, other).googleSyncs)
        val provider = Robolectric.buildContentProvider(CalendarTransferProvider::class.java).create().get()
        assertTrue(provider.call("status", account.name, null).getBoolean("google_calendar_sync"))
        assertFalse(provider.call("status", other.name, null).getBoolean("google_calendar_sync"))
        assertEquals(0, ContentResolver.getIsSyncable(other, authority))
    }
    // Leaving two-way waits for unsent or conflicting rows, which download only would replace with Google's copy.
    @Test fun leavingTwoWayWaitsForUnsentChanges() {
        val client = store()
        prefs.configure(true, true)
        val writable = client.calendar(AndroidCalendarStore.MARKER)
        val edit = client.event(writable, "edited", dirty = true)
        assertFalse(CalendarHandover.canLeaveTwoWay(context, account))
        client.update(Events.CONTENT_URI, ContentValues().apply { put(Events.DIRTY, 0) }, "${Events._ID}=?", arrayOf(edit.toString()))
        assertTrue(CalendarHandover.canLeaveTwoWay(context, account))
        prefs.status = "conflict"
        assertFalse(CalendarHandover.canLeaveTwoWay(context, account))
        prefs.configure(true, false)
        assertTrue(CalendarHandover.canLeaveTwoWay(context, account))
    }
    // An account Android marks not syncable for calendars keeps that state; the default does not turn it on.
    @Test fun defaultRespectsAnAccountAndroidMarksNotSyncable() {
        ContentResolver.setIsSyncable(account, authority, 0)
        prefs.ensureDefaults()
        assertFalse(prefs.enabled); assertFalse(prefs.onByDefault)
        assertEquals(0, ContentResolver.getIsSyncable(account, authority))
        assertFalse(ContentResolver.getSyncAutomatically(account, authority))
    }

    @Test fun defaultIsTwoWayScheduledAndNotAnOwnerChoice() {
        CalendarSyncPreferences.defaultTwoWay = realDefaultTwoWay
        assertTrue(realDefaultTwoWay)
        ContentResolver.addPeriodicSync(account, authority, Bundle.EMPTY, 3600) // an earlier build's schedule
        prefs.ensureDefaults()
        assertTrue(prefs.enabled); assertTrue(prefs.twoWay); assertFalse(prefs.twoWayChosen); assertTrue(prefs.uploadsAllowed)
        assertFalse(prefs.hasSavedChoice); assertTrue(prefs.onByDefault)
        assertEquals(1, ContentResolver.getIsSyncable(account, authority))
        assertTrue(ContentResolver.getSyncAutomatically(account, authority))
        // The Google Calendar app removes an empty-extras periodic sync for the authority: ours carries a marker.
        assertEquals(listOf(marker()), periodics())
    }
    // An account on only by an earlier build's download-only default (only "defaultEnabled" stored) becomes two-way with the
    // update, not as the owner's choice, and its calendars' access levels count as stale until the next calendar list. An
    // owner's saved download only stays.
    @Test fun anEarlierDownloadOnlyDefaultBecomesTwoWayButASavedDownloadStays() {
        CalendarSyncPreferences.defaultTwoWay = realDefaultTwoWay
        state().edit().putBoolean("${account.type}:${account.name}:defaultEnabled", true).commit()
        assertTrue(prefs.enabled); assertTrue(prefs.onByDefault)
        assertTrue(prefs.twoWay); assertFalse(prefs.twoWayChosen); assertFalse(prefs.accessFresh)
        val other = CalendarSyncPreferences(context, Account("second@example.invalid", "com.google"))
        other.configure(true, false)
        assertTrue(other.enabled); assertFalse(other.twoWay); assertFalse(other.uploadsAllowed)
        // Turning two-way on marks the access levels stale again.
        other.accessFresh = true
        other.configure(true, true)
        assertTrue(other.twoWayChosen); assertFalse(other.accessFresh)
    }
    @Test fun defaultNeverOverridesASavedChoiceAndIsRecordedOnce() {
        prefs.configure(false)
        prefs.ensureDefaults()
        assertFalse(prefs.enabled); assertEquals(0, ContentResolver.getIsSyncable(account, authority))
        val other = CalendarSyncPreferences(context, Account("second@example.invalid", "com.google"))
        other.ensureDefaults()
        ContentResolver.setSyncAutomatically(other.account, authority, false) // Android's own account switch
        other.ensureDefaults()
        assertFalse(ContentResolver.getSyncAutomatically(other.account, authority))
        other.configure(false)
        assertFalse(other.enabled); assertTrue(other.hasSavedChoice); assertFalse(other.onByDefault)
    }
    @Test fun transferStatusStaysTruthfulForADefault() {
        CalendarSyncPreferences.defaultTwoWay = realDefaultTwoWay
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        val provider = Robolectric.buildContentProvider(CalendarTransferProvider::class.java).create().get()
        prefs.ensureDefaults()
        val status = provider.call("status", account.name, null)
        assertEquals("enabled", status.getString("result"))
        assertTrue(status.getBoolean("two_way")); assertTrue(status.getBoolean("default_on"))
        assertFalse(status.getBoolean("google_calendar_sync"))
        prefs.configure(false)
        assertEquals("saved_off", provider.call("status", account.name, null).getString("result"))
        assertFalse(provider.call("status", account.name, null).getBoolean("default_on"))
    }
    @Test fun permissionMissingIsReportedNotSilentlyOff() {
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        val provider = Robolectric.buildContentProvider(CalendarTransferProvider::class.java).create().get()
        prefs.ensureDefaults()
        assertEquals("permission_required", provider.call("status", account.name, null).getString("result"))
        assertTrue(prefs.enabled)
    }

    @Test fun stepsAsideForGoogleAndTakesBackWhenItCannotSync() {
        ShadowContentResolver.registerProviderInternal(authority,
            Robolectric.buildContentProvider(CalendarSqlFixtureProvider::class.java).create().get())
        prefs.configure(true)
        googleCalendar()
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context))
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, context.packageManager.getComponentEnabledSetting(ours))
        assertTrue(CalendarHandover.steppedAside(context))
        assertTrue(periodics().none { it == marker() })
        // The owner's choices stay; settings while aside do not touch Android's switches, which are Google's adapter's too.
        assertTrue(prefs.enabled); assertFalse(prefs.twoWay); assertFalse(prefs.rebuild)
        val provider = Robolectric.buildContentProvider(CalendarTransferProvider::class.java).create().get()
        assertTrue(provider.call("status", account.name, null).getBoolean("google_calendar_sync"))
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context))
        googleCalendar(read = false) // permission revoked
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, context.packageManager.getComponentEnabledSetting(ours))
        assertFalse(CalendarHandover.steppedAside(context))
        assertTrue(prefs.rebuild)
        assertEquals(listOf(marker()), periodics())
        assertTrue(prefs.enabled); assertFalse(prefs.twoWay)
    }
    @Test fun aDefaultRecordedWhileAsideDoesNotScheduleForGoogle() {
        googleCalendar()
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context))
        prefs.ensureDefaults()
        assertTrue(prefs.enabled)
        assertTrue(periodics().isEmpty())
        shadowOf(context.packageManager).deletePackage(CalendarHandover.GOOGLE_CALENDAR)
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        assertEquals(listOf(marker()), periodics())
    }
    @Test fun killSwitchKeepsOurs() {
        prefs.configure(true)
        googleCalendar()
        ShadowSystemProperties.override("debug.cyclon.calendar_own_sync", "1")
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        assertFalse(CalendarHandover.steppedAside(context))
        ShadowSystemProperties.override("debug.cyclon.calendar_own_sync", "")
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context))
        ShadowSystemProperties.override("persist.cyclon.calendar.own_sync", "1")
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        assertFalse(CalendarHandover.steppedAside(context))
    }
    // A transfer hold keeps ours too: Google's adapter has no hold and would upload what Switch copies at once.
    @Test fun aTransferHoldKeepsOurs() {
        prefs.configure(true)
        prefs.beginMigration()
        googleCalendar()
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        assertFalse(CalendarHandover.steppedAside(context))
        prefs.ownerResumeUploads()
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context))
        // A hold that starts while aside hands back.
        prefs.beginMigration()
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        assertFalse(CalendarHandover.steppedAside(context))
    }

    // P1 regression: a racing local edit during default-two-way handover aborts removal atomically, and a failed-create
    // phone-only row (DIRTY=0, SYNC_DATA1=null, _SYNC_ID=null) keeps ours instead of being wiped.
    @Test fun defaultTwoWayHandoverAbortsOnRacingEditAndProtectsFailedCreate() {
        CalendarSyncPreferences.defaultTwoWay = true
        val client = store()
        prefs.ensureDefaults()
        val cal = client.calendar(AndroidCalendarStore.MARKER)
        client.event(cal, "clean")
        googleCalendar()
        fixture.beforeBatch = { client.event(cal, null, dirty = true, ours = false) }
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        assertFalse(CalendarHandover.steppedAside(context))
        assertEquals("two_way" to account.name, CalendarHandover.reason(context))
        assertEquals(2, client.count(Events.CONTENT_URI))
        // Even if DIRTY is cleared (uploadFailed on a never-created row), the phone-only event still keeps ours.
        client.update(Events.CONTENT_URI, ContentValues().apply { put(Events.DIRTY, 0) }, "${Events._SYNC_ID} IS NULL", null)
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        assertEquals("two_way" to account.name, CalendarHandover.reason(context))
        assertEquals(2, client.count(Events.CONTENT_URI))
    }

    // A first hand-over whose removal fails part-way (a racing edit in the second calendar) is undone like a taking back: the
    // calendar that already left downloads again at once (rebuild and a sync request), not only after the next periodic sync.
    @Test fun aRemovalThatFailsPartWayRefillsTheCalendarsThatLeft() {
        CalendarSyncPreferences.defaultTwoWay = true
        val client = store()
        prefs.ensureDefaults()
        val first = client.calendar(AndroidCalendarStore.MARKER)
        client.event(first, "first-event")
        val second = client.calendar(AndroidCalendarStore.MARKER, syncing = 0)
        client.event(second, "second-event")
        googleCalendar()
        // The first calendar's batch goes through; an app edits the second calendar right before its batch.
        fixture.beforeBatch = { fixture.beforeBatch = { client.event(second, null, dirty = true, ours = false) } }
        assertEquals(0, ShadowContentResolver.getStatus(account, authority, true).syncRequests)
        assertFalse(prefs.rebuild)
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        assertEquals(0, client.count(Calendars.CONTENT_URI, "${Calendars._ID}=?", first.toString()))
        assertEquals(1, client.count(Calendars.CONTENT_URI, "${Calendars._ID}=?", second.toString()))
        assertFalse(CalendarHandover.steppedAside(context)); assertFalse(prefs.steppingAside)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, context.packageManager.getComponentEnabledSetting(ours))
        assertTrue(prefs.rebuild)
        // Requested after the hand-over cancelled ours' syncs (Robolectric's cancelSync clears the count).
        assertEquals(1, ShadowContentResolver.getStatus(account, authority, true).syncRequests)
        assertEquals(listOf(marker()), periodics())
        assertEquals("two_way" to account.name, CalendarHandover.reason(context))
        // No loop: a sync of ours does not start another hand-over within the hour of this attempt.
        assertFalse(CalendarHandover.wouldHandOver(context))
    }
    // Only the Two-way switch saves two-way as the owner's choice. Reconnect, or turning sync off and on again, keeps a default
    // two-way account two-way by default, so it still hands over to the Google Calendar app once nothing is unsent; after the
    // owner's Two-way switch neither of them undoes that choice, and a saved download only stays.
    @Test fun reconnectAndTheSyncSwitchNeverSaveTwoWayAsTheOwnersChoice() {
        val client = store()
        CalendarSyncPreferences.defaultTwoWay = true
        prefs.ensureDefaults()
        prefs.reconnect()
        assertTrue(prefs.onByDefault); assertTrue(prefs.twoWay); assertFalse(prefs.twoWayChosen)
        prefs.configure(false, chooseTwoWay = false)
        assertFalse(prefs.enabled); assertTrue(prefs.twoWay); assertFalse(prefs.twoWayChosen)
        prefs.configure(true, prefs.twoWay, chooseTwoWay = false)
        assertTrue(prefs.enabled); assertTrue(prefs.twoWay); assertFalse(prefs.twoWayChosen); assertTrue(prefs.uploadsAllowed)
        prefs.reconnect()
        assertTrue(prefs.twoWay); assertFalse(prefs.twoWayChosen)
        client.event(client.calendar(AndroidCalendarStore.MARKER), "clean")
        googleCalendar()
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context))
        googleCalendar(read = false); assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        // The Two-way switch is the owner's choice and keeps ours; Reconnect and the Sync switch keep that choice.
        prefs.configure(true, true)
        assertTrue(prefs.twoWayChosen)
        prefs.reconnect(); assertTrue(prefs.twoWayChosen)
        prefs.configure(false, chooseTwoWay = false); prefs.configure(true, prefs.twoWay, chooseTwoWay = false)
        assertTrue(prefs.twoWayChosen)
        googleCalendar()
        assertEquals(Owner.OURS, CalendarHandover.evaluate(context))
        assertEquals("two_way" to account.name, CalendarHandover.reason(context))
        prefs.configure(true, false)
        prefs.configure(false, chooseTwoWay = false); prefs.configure(true, prefs.twoWay, chooseTwoWay = false); prefs.reconnect()
        assertFalse(prefs.twoWay); assertFalse(prefs.twoWayChosen)
    }
    // An earlier build's unclaimed lockout whose reason a later evaluation overwrote (no record of why, reason not "stalled")
    // no longer waits for a new version of the Google Calendar app.
    @Test fun anEarlierBuildsUnclaimedLockoutWithAnOverwrittenReasonIsDropped() {
        prefs.configure(true)
        googleCalendar()
        state().edit().putLong("stalledVersion", 1).putString("reason", "two_way").commit()
        clock += CalendarHandover.ATTEMPT_INTERVAL
        assertTrue(CalendarHandover.wouldHandOver(context))
        assertEquals(Owner.GOOGLE, CalendarHandover.evaluate(context))
        assertFalse(state().contains("stalledVersion"))
    }
}
