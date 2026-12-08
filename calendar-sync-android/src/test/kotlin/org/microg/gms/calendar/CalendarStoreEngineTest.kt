/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.calendar

import android.accounts.Account
import android.content.ContentProvider
import android.content.ContentProviderClient
import android.content.ContentProviderOperation
import android.content.ContentProviderResult
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.provider.CalendarContract
import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Colors
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.ExtendedProperties
import android.provider.CalendarContract.Reminders
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.calendar.sync.*
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.IOException

/** Runs the production store and engine together. SQLite executes selections and atomic batch assertions;
 * this fixture does not model CalendarProvider's framework triggers, recurrence expansion or permissions. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class CalendarStoreEngineTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val account = Account("calendar-store-fixture@example.invalid", "com.google")
    private val calendar = RemoteCalendar("chosen", "Fixture", "UTC", "#64748b", listOf(10), accessRole = "owner")
    private lateinit var provider: CalendarSqlFixtureProvider
    private lateinit var client: ContentProviderClient
    private lateinit var prefs: CalendarSyncPreferences
    private lateinit var api: Server

    @Before fun setup() {
        context.getSharedPreferences("calendar-sync", Context.MODE_PRIVATE).edit().clear().commit()
        provider = Robolectric.buildContentProvider(CalendarSqlFixtureProvider::class.java).create().get()
        ShadowContentResolver.registerProviderInternal(CalendarContract.AUTHORITY, provider)
        client = requireNotNull(context.contentResolver.acquireContentProviderClient(CalendarContract.AUTHORITY))
        prefs = CalendarSyncPreferences(context, account).also { it.configure(true, true) }
        api = Server()
    }
    @After fun cleanup() { client.close(); provider.database.close() }
    private fun store() = AndroidCalendarStore(client, account, prefs)
    private fun sync(): CalendarReport = CalendarSync(api, store(), { true }, { prefs.uploadsAllowed }).sync()
    private fun event(id: String = "event", title: String = "original", location: String = "room", sequence: Int = 1,
        etag: String = "etag1", recurrence: Boolean = false): RemoteEvent {
        val json = JSONObject().put("id", id).put("etag", etag).put("sequence", sequence)
            .put("summary", title).put("location", location).put("description", "details")
            .put("start", JSONObject().put("dateTime", "2026-10-26T16:00:00Z").put("timeZone", "UTC"))
            .put("end", JSONObject().put("dateTime", "2026-10-26T17:00:00Z").put("timeZone", "UTC"))
            .put("reminders", JSONObject().put("useDefault", false).put("overrides",
                JSONArray().put(JSONObject().put("method", "popup").put("minutes", 10))))
        if (recurrence) json.put("recurrence", JSONArray().put("RRULE:FREQ=DAILY;COUNT=3"))
        return GoogleCalendarApi.parseEvent(json, calendar)
    }
    private fun seed(base: RemoteEvent): Long {
        val store = store()
        store.calendar(calendar)
        assertTrue(store.event(calendar, base))
        store.checkpoint(calendar.id, "initial")
        api.remote[base.id] = base
        return row(Events._SYNC_ID + "=?", arrayOf(base.id)).getAsLong(Events._ID)
    }
    private fun row(selection: String, args: Array<String>): ContentValues = requireNotNull(client.query(
        Events.CONTENT_URI, null, selection, args, null)).use { cursor ->
        check(cursor.moveToFirst())
        ContentValues().also { DatabaseUtils.cursorRowToContentValues(cursor, it) }
    }
    private fun row(id: Long) = row("${Events._ID}=?", arrayOf(id.toString()))
    private fun edit(id: Long, values: ContentValues) {
        values.put(Events.DIRTY, 1)
        assertEquals(1, client.update(Events.CONTENT_URI, values, "${Events._ID}=?", arrayOf(id.toString())))
    }
    private fun title(id: Long, value: String) = edit(id, ContentValues().apply { put(Events.TITLE, value) })
    private fun assertNoFailure(report: CalendarReport) { if (report.failure != null) throw AssertionError("Sync failed", report.failure) }

    // Download only uploads nothing: Google's later version replaces a local edit instead of holding it for ever (CYC-2073).
    @Test fun downloadOnlyDirtyRowTakesGooglesLaterVersion() {
        prefs.configure(true, false)
        val id = seed(event())
        title(id, "phone edit")
        api.remote["event"] = event(title = "web edit", sequence = 2, etag = "web-etag")
        val report = sync()
        assertNoFailure(report)
        assertEquals(0, report.conflicts)
        assertEquals("web edit", row(id).getAsString(Events.TITLE))
        assertEquals(0, row(id).getAsInteger(Events.DIRTY).toInt())
        assertTrue(api.patches.isEmpty())
        assertEquals("token-10", store().checkpoint(calendar.id))
    }
    // Two-way keeps holding the same edit for upload, and counts as unsent for the hand-over to Google's adapter.
    @Test fun twoWayDirtyRowIsUnsentUntilUploaded() {
        val id = seed(event())
        assertFalse(store().hasUnsentChanges())
        title(id, "phone edit")
        assertTrue(store().hasUnsentChanges())
        assertNoFailure(sync())
        assertEquals("phone edit", api.remote["event"]!!.title)
        assertFalse(store().hasUnsentChanges())
    }
    private fun foreignCalendar(sync1: String?, syncId: String? = null, of: Account = account, visible: Int = 1, syncing: Int = 1): Long =
        ContentUris.parseId(requireNotNull(client.insert(Calendars.CONTENT_URI, ContentValues().apply {
        put(Calendars.ACCOUNT_NAME, of.name); put(Calendars.ACCOUNT_TYPE, of.type)
        put(Calendars._SYNC_ID, syncId); put(Calendars.CAL_SYNC1, sync1); put(Calendars.SYNC_EVENTS, syncing); put(Calendars.VISIBLE, visible)
    })))
    /** The hand-back cleanup of one run in which every listed calendar's download was stored. */
    private fun handBack(calendars: List<RemoteCalendar>) = store().run { calendarList(calendars); calendars.forEach(::calendarSynced) }
    private fun foreignEvent(calendar: Long, remote: String?, dirty: Boolean, parent: Long? = null, rrule: String? = null): Long =
        ContentUris.parseId(requireNotNull(client.insert(Events.CONTENT_URI, ContentValues().apply {
            put(Events.CALENDAR_ID, calendar); put(Events._SYNC_ID, remote); put(Events.TITLE, "copy of $remote")
            put(Events.DTSTART, 0L); put(Events.DTEND, 3_600_000L); put(Events.DIRTY, if (dirty) 1 else 0)
            if (parent != null) put(Events.ORIGINAL_ID, parent)
            if (rrule != null) put(Events.RRULE, rrule)
        })))
    private fun count(table: Uri, selection: String, vararg args: String) =
        requireNotNull(client.query(table, null, selection, arrayOf(*args), null)).use { it.count }
    // Hand-back: Google's adapter left its own copy of "chosen" (CAL_SYNC1 = Google's calendar id). Inside the first sync, once
    // the calendar list is in, its clean copies go from this phone only and are downloaded again in the same run; an unsent
    // edit and its series stay and are counted; another app's calendar under the account, matching nothing, stays untouched.
    @Test fun firstSyncAfterHandBackRebuildsWithoutDoublingOrDeletingOnGoogle() {
        prefs.configure(true, false)
        api.remote["event"] = event()
        val google = foreignCalendar("chosen")
        foreignEvent(google, "event", dirty = false)
        val master = foreignEvent(google, "series", dirty = false, rrule = "FREQ=DAILY;COUNT=3")
        foreignEvent(google, null, dirty = true, parent = master)
        val other = foreignCalendar(null)
        foreignEvent(other, null, dirty = false)
        prefs.rebuild = true
        api.checkpoints.clear()
        assertNoFailure(sync())
        assertFalse(prefs.rebuild)
        assertEquals(listOf<String?>(null), api.checkpoints)
        assertEquals(2, count(Events.CONTENT_URI, "${Events.CALENDAR_ID}=?", google.toString()))
        assertEquals(1, count(Events.CONTENT_URI, "${Events._ID}=?", master.toString()))
        assertEquals(1, count(Calendars.CONTENT_URI, "${Calendars._ID}=?", other.toString()))
        assertEquals(1, count(Events.CONTENT_URI, "${Events.CALENDAR_ID}=?", other.toString()))
        assertEquals(1, store().strandedChanges())
        assertEquals(1, count(Events.CONTENT_URI, "${Events._SYNC_ID}=? AND ${Events.SYNC_DATA1}=?", "event", AndroidCalendarStore.MARKER))
        assertTrue(api.patches.isEmpty()); assertEquals(0, api.creates)
        assertEquals("event", api.remote.keys.single())
    }
    // A copy matches by CAL_SYNC1 or _SYNC_ID, and the primary calendar also by the account name. A copy of a Google calendar
    // the list no longer has (CAL_SYNC1 a Google calendar id) is cleaned too, unless it holds unsent changes; another app's
    // calendar and other accounts' calendars stay.
    @Test fun handBackCleansCopiesOfListedAndOrphanedGoogleCalendarsOnly() {
        val team = foreignCalendar(null, syncId = "team"); foreignEvent(team, "a", dirty = false)
        val primary = foreignCalendar(account.name); foreignEvent(primary, "b", dirty = false)
        val orphan = foreignCalendar("gone@group.calendar.google.com"); foreignEvent(orphan, "c", dirty = false)
        val changedOrphan = foreignCalendar("left@group.calendar.google.com"); foreignEvent(changedOrphan, null, dirty = true)
        val app = foreignCalendar("local-notes"); foreignEvent(app, "f", dirty = false)
        val unnamed = foreignCalendar(null); foreignEvent(unnamed, "g", dirty = false)
        val elsewhere = foreignCalendar("team", of = Account("second@example.invalid", "com.google")); foreignEvent(elsewhere, "d", dirty = false)
        prefs.rebuild = true
        handBack(listOf(RemoteCalendar("team", "Team", "UTC", "#64748b", emptyList()),
            RemoteCalendar("primary-id", "Me", "UTC", "#64748b", emptyList(), primary = true)))
        assertEquals(0, count(Calendars.CONTENT_URI, "${Calendars._ID} IN (?,?,?)", team.toString(), primary.toString(), orphan.toString()))
        assertEquals(1, count(Events.CONTENT_URI, "${Events.CALENDAR_ID}=?", changedOrphan.toString()))
        assertEquals(1, count(Events.CONTENT_URI, "${Events.CALENDAR_ID}=?", app.toString()))
        assertEquals(1, count(Events.CONTENT_URI, "${Events.CALENDAR_ID}=?", unnamed.toString()))
        assertEquals(1, count(Events.CONTENT_URI, "${Events.CALENDAR_ID}=?", elsewhere.toString()))
        assertEquals(1, store().strandedChanges())
        assertFalse(prefs.rebuild)
        // Only the first sync after a hand-back cleans.
        val again = foreignCalendar("team"); foreignEvent(again, "e", dirty = false)
        val orphanAgain = foreignCalendar("gone@group.calendar.google.com"); foreignEvent(orphanAgain, "h", dirty = false)
        handBack(listOf(RemoteCalendar("team", "Team", "UTC", "#64748b", emptyList())))
        assertEquals(1, count(Events.CONTENT_URI, "${Events.CALENDAR_ID}=?", again.toString()))
        assertEquals(1, count(Events.CONTENT_URI, "${Events.CALENDAR_ID}=?", orphanAgain.toString()))
    }
    // Google's adapter only asks for changes after the time in its SyncState row: without the row it downloads in full again.
    @Test fun handBackClearsGooglesSyncStateOfThisAccountOnly() {
        fun state(of: Account) = provider.database.execSQL("INSERT INTO syncstate (account_name, account_type, data) VALUES (?,?,?)",
            arrayOf(of.name, of.type, "state"))
        val other = Account("second@example.invalid", "com.google")
        state(account); state(other)
        prefs.rebuild = true
        handBack(listOf(RemoteCalendar("primary-id", "Me", "UTC", "#64748b", emptyList(), primary = true)))
        assertEquals(listOf(other.name), provider.database.rawQuery("SELECT account_name FROM syncstate", null).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) } })
        // Not outside a hand-back: an ordinary sync of ours leaves the table alone.
        state(account)
        handBack(listOf(RemoteCalendar("primary-id", "Me", "UTC", "#64748b", emptyList(), primary = true)))
        assertEquals(2, provider.database.rawQuery("SELECT COUNT(*) FROM syncstate", null).use { it.moveToFirst(); it.getInt(0) })
    }
    // Each hand-back delete is decided when it runs: an occurrence another app changes meanwhile keeps its series.
    @Test fun handBackKeepsASeriesWhoseOccurrenceChangedMeanwhile() {
        val google = foreignCalendar("chosen")
        val master = foreignEvent(google, "series", dirty = false, rrule = "FREQ=DAILY;COUNT=3")
        var occurrence = -1L
        provider.beforeBatch = { occurrence = foreignEvent(google, null, dirty = true, parent = master) }
        prefs.rebuild = true
        handBack(listOf(calendar))
        assertEquals(1, count(Events.CONTENT_URI, "${Events._ID}=?", master.toString()))
        assertEquals(1, count(Events.CONTENT_URI, "${Events._ID}=?", occurrence.toString()))
        assertEquals(1, count(Calendars.CONTENT_URI, "${Calendars._ID}=?", google.toString()))
        assertEquals(1, store().strandedChanges())
    }
    // ... and an event another app adds meanwhile keeps its calendar.
    @Test fun handBackKeepsACalendarThatGainedAnEventMeanwhile() {
        val google = foreignCalendar("chosen")
        foreignEvent(google, "single", dirty = false)
        provider.beforeBatch = { foreignEvent(google, null, dirty = true) }
        prefs.rebuild = true
        handBack(listOf(calendar))
        assertEquals(1, count(Calendars.CONTENT_URI, "${Calendars._ID}=?", google.toString()))
        assertEquals(1, count(Events.CONTENT_URI, "${Events.CALENDAR_ID}=?", google.toString()))
    }
    // Hand-over in download only: our calendars of this account leave with every event, dirty ones included; other
    // accounts' and other apps' calendars stay.
    @Test fun removingOurRowsTakesOnlyOurCalendarsOfThisAccount() {
        prefs.configure(true, false)
        title(seed(event()), "phone edit")
        val other = Account("second@example.invalid", "com.google")
        AndroidCalendarStore(client, other, CalendarSyncPreferences(context, other).also { it.configure(true) }).calendar(calendar)
        val foreign = foreignCalendar("google-id"); foreignEvent(foreign, "x", dirty = true)
        assertTrue(store().removeOwnRows())
        assertEquals(0, count(Calendars.CONTENT_URI, "${Calendars.ACCOUNT_NAME}=? AND ${Calendars.CAL_SYNC1}=?", account.name, AndroidCalendarStore.MARKER))
        assertEquals(0, count(Events.CONTENT_URI, "${Events.SYNC_DATA1}=?", AndroidCalendarStore.MARKER))
        assertEquals(1, count(Calendars.CONTENT_URI, "${Calendars.ACCOUNT_NAME}=? AND ${Calendars.CAL_SYNC1}=?", other.name, AndroidCalendarStore.MARKER))
        assertEquals(1, count(Events.CONTENT_URI, "${Events.CALENDAR_ID}=?", foreign.toString()))
    }
    // The owner's per-calendar choices outlive the hand-over: a calendar ours creates again takes them, not Google's flags.
    @Test fun perCalendarChoicesSurviveTheHandOver() {
        val mine = RemoteCalendar("mine", "Mine", "UTC", "#64748b", emptyList(), accessRole = "owner", selected = true)
        val reader = RemoteCalendar("reader", "Shared", "UTC", "#64748b", emptyList(), accessRole = "reader", selected = true)
        store().calendar(mine); store().calendar(reader)
        fun choice(id: String) = requireNotNull(client.query(Calendars.CONTENT_URI, arrayOf(Calendars.VISIBLE, Calendars.SYNC_EVENTS),
            "${Calendars._SYNC_ID}=?", arrayOf(id), null)).use { it.moveToFirst(); it.getInt(0) to it.getInt(1) }
        assertEquals(1 to 1, choice("mine")); assertEquals(0 to 0, choice("reader"))
        client.update(Calendars.CONTENT_URI, ContentValues().apply { put(Calendars.VISIBLE, 0); put(Calendars.SYNC_EVENTS, 0) }, "${Calendars._SYNC_ID}=?", arrayOf("mine"))
        client.update(Calendars.CONTENT_URI, ContentValues().apply { put(Calendars.VISIBLE, 1); put(Calendars.SYNC_EVENTS, 1) }, "${Calendars._SYNC_ID}=?", arrayOf("reader"))
        assertTrue(store().removeOwnRows())
        store().calendar(mine); store().calendar(reader)
        assertEquals(0 to 0, choice("mine")); assertEquals(1 to 1, choice("reader"))
    }
    // A choice the owner made while Google's adapter held a calendar is newer than the one remembered at the hand-over: at the
    // hand-back ours takes it from that adapter's copy, and the remembered one only for a calendar without a copy.
    @Test fun handBackTakesTheChoiceFromGooglesCopyOverTheRememberedOne() {
        prefs.configure(true, false)
        val mine = RemoteCalendar("mine", "Mine", "UTC", "#64748b", emptyList(), accessRole = "owner", selected = true)
        val team = RemoteCalendar("team", "Team", "UTC", "#64748b", emptyList(), accessRole = "owner", selected = true)
        store().calendar(mine); store().calendar(team)
        client.update(Calendars.CONTENT_URI, ContentValues().apply { put(Calendars.VISIBLE, 0) }, "${Calendars._SYNC_ID}=?", arrayOf("team"))
        assertTrue(store().removeOwnRows()) // remembers mine (1, 1) and team (0, 1)
        foreignCalendar("mine", visible = 0, syncing = 0) // the owner turned it off while Google's adapter held it
        fun choice(id: String) = requireNotNull(client.query(Calendars.CONTENT_URI, arrayOf(Calendars.VISIBLE, Calendars.SYNC_EVENTS),
            "${Calendars._SYNC_ID}=? AND ${Calendars.CAL_SYNC1}=?", arrayOf(id, AndroidCalendarStore.MARKER), null)).use { it.moveToFirst(); it.getInt(0) to it.getInt(1) }
        prefs.rebuild = true
        val store = store()
        store.calendarList(listOf(mine, team))
        store.calendar(mine); store.calendar(team)
        assertEquals(0 to 0, choice("mine")); assertEquals(0 to 1, choice("team"))
    }
    // No gap: a hand-back whose download of a calendar fails keeps Google's copy of it and stays a rebuild; the next sync
    // stores the download, then removes the copy.
    @Test fun handBackKeepsGooglesCopyUntilOursHasStoredTheDownload() {
        prefs.configure(true, false)
        api.remote["event"] = event()
        val google = foreignCalendar("chosen")
        foreignEvent(google, "event", dirty = false)
        prefs.rebuild = true
        api.failEvents = true
        assertEquals(1, sync().failedCalendars)
        assertTrue(prefs.rebuild)
        assertEquals(1, count(Events.CONTENT_URI, "${Events.CALENDAR_ID}=?", google.toString()))
        api.failEvents = false
        assertNoFailure(sync())
        assertFalse(prefs.rebuild)
        assertEquals(0, count(Calendars.CONTENT_URI, "${Calendars._ID}=?", google.toString()))
        assertEquals(1, count(Events.CONTENT_URI, "${Events._SYNC_ID}=? AND ${Events.SYNC_DATA1}=?", "event", AndroidCalendarStore.MARKER))
    }
    // While ours steps aside for Google's adapter every store write refuses, so a sync already running cannot write after
    // our rows left.
    @Test fun storeWritesRefuseWhileSteppingAside() {
        prefs.configure(true, false)
        context.getSharedPreferences("calendar-sync", Context.MODE_PRIVATE).edit().putBoolean(CalendarSyncPreferences.STEPPING_ASIDE, true).commit()
        assertTrue(prefs.enabled); assertFalse(prefs.mayWrite)
        assertThrows(IllegalStateException::class.java) { store().calendar(calendar) }
        assertThrows(IllegalStateException::class.java) { store().calendarList(listOf(calendar)) }
        assertEquals(0, count(Calendars.CONTENT_URI, "${Calendars.CAL_SYNC1}=?", AndroidCalendarStore.MARKER))
        assertFalse(store().uploadAllowed(calendar))
    }
    // Right after switching from download only, every calendar is still stored read-only: until Google's list has been read
    // again, every dirty row of a syncing calendar counts as unsent, so leaving two-way cannot drop it.
    @Test fun unsentChangesRightAfterSwitchingToTwoWayIgnoreStaleAccessLevels() {
        prefs.configure(true, false)
        val id = seed(event())
        prefs.configure(true, true)
        title(id, "phone edit")
        assertTrue(store().hasUnsentChanges())
        store().calendarList(listOf(calendar.copy(accessRole = "reader")))
        assertFalse(store().hasUnsentChanges())
        store().calendarList(listOf(calendar))
        assertTrue(store().hasUnsentChanges())
    }
    // Only calendars ours uploads from hold unsent changes: read-only, unsynced and removed calendars never upload.
    @Test fun unsentChangesCountOnlyCalendarsOursUploadsFrom() {
        title(seed(event()), "phone edit")
        store().calendarList(listOf(calendar))
        assertTrue(store().hasUnsentChanges())
        val restore = ContentValues().apply { put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_OWNER); put(Calendars.SYNC_EVENTS, 1); putNull(Calendars.CAL_SYNC2) }
        for (values in listOf(ContentValues().apply { put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_READ) },
            ContentValues().apply { put(Calendars.SYNC_EVENTS, 0) }, ContentValues().apply { put(Calendars.CAL_SYNC2, "removed") })) {
            assertEquals(1, client.update(Calendars.CONTENT_URI, values, "${Calendars.CAL_SYNC1}=?", arrayOf(AndroidCalendarStore.MARKER)))
            assertFalse(store().hasUnsentChanges())
            client.update(Calendars.CONTENT_URI, restore, "${Calendars.CAL_SYNC1}=?", arrayOf(AndroidCalendarStore.MARKER))
            assertTrue(store().hasUnsentChanges())
        }
    }
    // A calendar new to this phone takes Google's selected/hidden flags and access role; the owner's later choice stays.
    @Test fun newCalendarsSyncOnlyWhatTheOwnerShowsAndCanWrite() {
        val store = store()
        val reader = RemoteCalendar("reader", "Shared", "UTC", "#64748b", emptyList(), accessRole = "reader", selected = true)
        val hidden = RemoteCalendar("hidden", "Hidden", "UTC", "#64748b", emptyList(), accessRole = "owner", selected = true, hidden = true)
        val mine = RemoteCalendar("mine", "Mine", "UTC", "#64748b", emptyList(), accessRole = "owner", selected = true)
        for (c in listOf(reader, hidden, mine)) store.calendar(c)
        assertFalse(store.shouldSync(reader)); assertFalse(store.shouldSync(hidden)); assertTrue(store.shouldSync(mine))
        assertEquals(1, client.update(Calendars.CONTENT_URI, ContentValues().apply { put(Calendars.SYNC_EVENTS, 1) },
            "${Calendars._SYNC_ID}=?", arrayOf("reader")))
        store.calendar(reader)
        assertTrue(store.shouldSync(reader))
    }
    @Test fun concurrentPhoneTitleEditDoesNotTurnStaleProviderLocationIntoANewUpload() {
        concurrentAcknowledgement(false)
    }
    @Test fun lostReplyRecoveryMergesFromPersistedDispatchSnapshotAfterRestart() {
        concurrentAcknowledgement(true)
    }
    private fun concurrentAcknowledgement(loseReply: Boolean) {
        val id = seed(event())
        title(id, "phone first")
        api.remote["event"] = event(location = "web", sequence = 2, etag = "web-etag")
        api.afterWrite = {
            title(id, "phone later")
            if (loseReply) throw IOException("Synthetic response loss after server commit")
        }
        val first = sync()
        if (loseReply) {
            assertTrue(first.failure is IOException)
            assertNotNull(row(id).getAsString(Events.SYNC_DATA4))
            // A fresh store recovers from persisted provider state, not a retained LocalEvent object.
            assertNoFailure(sync())
        } else assertNoFailure(first)
        assertEquals("phone later", row(id).getAsString(Events.TITLE))
        assertEquals("web", row(id).getAsString(Events.EVENT_LOCATION))
        assertEquals(1, row(id).getAsInteger(Events.DIRTY).toInt())
        assertNoFailure(sync())
        assertEquals(2, api.patches.size)
        assertEquals(listOf("phone first", "phone later"), api.patches.map { it.getString("summary") })
        assertTrue(api.patches.all { !it.has("location") })
        assertEquals("web", api.remote["event"]!!.location)
        assertEquals("phone later", api.remote["event"]!!.title)
        assertEquals(0, row(id).getAsInteger(Events.DIRTY).toInt())
        assertNoFailure(sync())
        assertEquals(2, api.patches.size)
    }

    // A phone edit made while an earlier upload was in flight wins over Google's concurrent edit of the same field, as with
    // Google's adapter: nothing is held for the owner, the checkpoint advances, and the phone's value is uploaded next.
    @Test fun laterPhoneEditDuringAcknowledgementWinsOverGooglesSameFieldEdit() { overlappingAcknowledgement(false) }
    @Test fun laterPhoneEditDuringLostReplyRecoveryWinsOverGooglesSameFieldEdit() { overlappingAcknowledgement(true) }

    private fun changeGoogleLocation(id: String, value: String) {
        val previous = requireNotNull(api.remote[id])
        val json = JSONObject(requireNotNull(previous.raw)).put("location", value)
            .put("etag", "cloud-${++api.revision}").put("sequence", previous.sequence + 1)
        api.remote[id] = GoogleCalendarApi.parseEvent(json, calendar)
    }
    private fun keys(payload: JSONObject) = payload.keys().asSequence().toSet()
    private fun overlappingAcknowledgement(loseReply: Boolean) {
        val id = seed(event())
        title(id, "sent title")
        api.returnLatestAfterWrite = !loseReply
        api.afterWrite = {
            edit(id, ContentValues().apply { put(Events.EVENT_LOCATION, "phone room") })
            changeGoogleLocation("event", if (loseReply) "newest cloud room" else "cloud room")
            if (loseReply) throw IOException("Synthetic lost title reply after both location edits")
        }
        val first = sync()
        if (loseReply) {
            assertTrue(first.failure is IOException)
            assertNoFailure(sync()) // A fresh store reads the journal and Google's newer revision.
        } else assertNoFailure(first)
        // The phone's data is never replaced by Google's concurrent value.
        assertEquals("phone room", row(id).getAsString(Events.EVENT_LOCATION))
        assertEquals("sent title", row(id).getAsString(Events.TITLE))
        assertNoFailure(sync())
        assertEquals("phone room", api.remote["event"]!!.location)
        assertEquals("sent title", api.remote["event"]!!.title)
        assertEquals("phone room", row(id).getAsString(Events.EVENT_LOCATION))
        assertEquals(0, row(id).getAsInteger(Events.DIRTY).toInt())
        assertNull(row(id).getAsString(Events.SYNC_DATA4))
        assertTrue(store().localEvents(calendar).isEmpty())
        assertNotEquals("initial", store().checkpoint(calendar.id))
        assertEquals(2, api.patches.size)
        assertEquals(setOf("summary", "sequence"), keys(api.patches.first()))
        assertEquals(setOf("location", "sequence"), keys(api.patches.last()))
        assertNoFailure(sync())
        assertEquals(2, api.patches.size)
    }

    // A committed create whose reply arrives (or is lost) while the phone and Google both change the same field: one event on
    // Google, and the phone's later value is patched onto it.
    @Test fun committedCreateWithOverlappingEditsKeepsOneServerEventAndThePhonesValue() { committedCreate(false) }
    @Test fun committedCreateLostReplyWithOverlappingEditsDoesNotCreateAnotherEvent() { committedCreate(true) }
    private fun committedCreate(loseReply: Boolean) {
        val id = seed(event())
        api.remote.clear()
        edit(id, ContentValues().apply {
            listOf(Events._SYNC_ID, Events.SYNC_DATA1, Events.SYNC_DATA2, Events.SYNC_DATA3,
                Events.SYNC_DATA4, Events.SYNC_DATA5, Events.SYNC_DATA6).forEach(::putNull)
            put(Events.ORGANIZER, account.name)
        })
        api.returnLatestAfterWrite = !loseReply
        api.afterWrite = {
            edit(id, ContentValues().apply { put(Events.EVENT_LOCATION, "phone room") })
            changeGoogleLocation(api.remote.keys.single(), "cloud room")
            if (loseReply) throw IOException("Synthetic lost create reply after overlapping edits")
        }
        val first = sync()
        if (loseReply) { assertTrue(first.failure is IOException); assertNoFailure(sync()) }
        else assertNoFailure(first)
        val remoteId = api.remote.keys.single()
        assertEquals("phone room", row(id).getAsString(Events.EVENT_LOCATION))
        assertNoFailure(sync())
        assertEquals(1, api.creates)
        assertEquals(setOf(remoteId), api.remote.keys)
        assertEquals(remoteId, row(id).getAsString(Events._SYNC_ID))
        assertEquals("phone room", api.remote[remoteId]!!.location)
        assertEquals(0, row(id).getAsInteger(Events.DIRTY).toInt())
        assertNull(row(id).getAsString(Events.SYNC_DATA4))
        assertEquals(1, api.patches.size)
        assertEquals(setOf("location", "sequence"), keys(api.patches.single()))
        assertNoFailure(sync())
        assertEquals(1, api.creates)
        assertEquals(1, api.patches.size)
    }

    // A journal an earlier version wrote without its dispatch snapshot cannot tell the phone's later edits from the sent ones:
    // it is held once, then settled with the phone's values on top of Google's copy, without asking the owner.
    @Test fun journalWithoutDispatchSnapshotSettlesWithThePhonesData() {
        val id = createLegacyJournal()
        assertNoFailure(sync())
        assertEquals("sent title", row(id).getAsString(Events.TITLE))
        assertEquals("phone room", row(id).getAsString(Events.EVENT_LOCATION))
        assertNoFailure(sync())
        assertEquals("phone room", api.remote["event"]!!.location)
        assertEquals("sent title", api.remote["event"]!!.title)
        assertEquals("phone room", row(id).getAsString(Events.EVENT_LOCATION))
        assertNull(row(id).getAsString(Events.SYNC_DATA4))
        assertEquals(0, row(id).getAsInteger(Events.DIRTY).toInt())
        assertEquals(2, api.patches.size)
        assertEquals(setOf("location", "sequence"), keys(api.patches.last()))
        assertNoFailure(sync())
        assertEquals(2, api.patches.size)
    }
    private fun createLegacyJournal(): Long {
        val id = seed(event())
        title(id, "sent title")
        api.afterWrite = {
            edit(id, ContentValues().apply { put(Events.EVENT_LOCATION, "phone room") })
            throw IOException("Synthetic old-client reply loss")
        }
        assertTrue(sync().failure is IOException)
        val old = JSONObject(requireNotNull(row(id).getAsString(Events.SYNC_DATA4))).apply { remove("providerSnapshot") }
        assertEquals("update", old.getString("kind"))
        assertEquals(1, client.update(Events.CONTENT_URI, ContentValues().apply { put(Events.SYNC_DATA4, old.toString()) },
            "${Events._ID}=?", arrayOf(id.toString())))
        return id
    }

    @Test fun concurrentReminderEditKeepsItsValueAndMergesDisjointGoogleLocation() {
        val id = seed(event())
        title(id, "phone first")
        api.remote["event"] = event(location = "web", sequence = 2, etag = "web-etag")
        api.afterWrite = {
            assertEquals(1, client.update(Reminders.CONTENT_URI, ContentValues().apply { put(Reminders.MINUTES, 5) },
                "${Reminders.EVENT_ID}=?", arrayOf(id.toString())))
        }
        assertNoFailure(sync())
        assertEquals("web", row(id).getAsString(Events.EVENT_LOCATION))
        val local = store().localEvents(calendar).single()
        assertEquals(listOf(5), local.event.reminders)
        assertNoFailure(sync())
        assertEquals(2, api.patches.size)
        assertEquals(setOf("reminders", "sequence"), api.patches.last().keys().asSequence().toSet())
        assertEquals("web", api.remote["event"]!!.location)
        assertEquals(listOf(5), api.remote["event"]!!.reminders)
    }

    @Test fun concurrentStartEditPreservesDisjointGoogleRecurrenceChange() {
        val base = event(recurrence = true)
        val id = seed(base)
        title(id, "phone first")
        val web = JSONObject(requireNotNull(base.raw)).put("etag", "web-etag").put("sequence", 2)
            .put("recurrence", JSONArray().put("RRULE:FREQ=WEEKLY;COUNT=3"))
        api.remote["event"] = GoogleCalendarApi.parseEvent(web, calendar)
        val laterStart = base.start!!.millis + 900_000
        api.afterWrite = { edit(id, ContentValues().apply { put(Events.DTSTART, laterStart) }) }
        assertNoFailure(sync())
        assertEquals("FREQ=WEEKLY;COUNT=3", row(id).getAsString(Events.RRULE))
        assertEquals(laterStart, row(id).getAsLong(Events.DTSTART).toLong())
        assertNoFailure(sync())
        assertEquals(2, api.patches.size)
        assertEquals(setOf("start", "end", "sequence"), api.patches.last().keys().asSequence().toSet())
        assertEquals(listOf("RRULE:FREQ=WEEKLY;COUNT=3"), api.remote["event"]!!.recurrence)
        assertEquals(laterStart, api.remote["event"]!!.start!!.millis)
    }

    @Test fun rebasedUploadIntentDoesNotReplaceTheActualProviderDispatchSnapshot() {
        val id = seed(event())
        title(id, "phone first")
        val observed = store().localEvents(calendar).single()
        // Keeping phone changes can rebase the engine's intent onto a disjoint Google change without writing
        // that virtual location into the provider. A later edit must compare against the actual observation.
        val rebased = observed.copy(event = observed.event.copy(location = "web"))
        title(id, "phone later")
        val acknowledged = event(title = "phone first", location = "web", sequence = 2, etag = "web-etag")
        api.remote["event"] = acknowledged
        assertFalse(store().acknowledge(calendar, rebased, acknowledged))
        assertEquals("phone later", row(id).getAsString(Events.TITLE))
        assertEquals("web", row(id).getAsString(Events.EVENT_LOCATION))
        assertNoFailure(sync())
        assertEquals(1, api.patches.size)
        assertEquals(setOf("summary", "sequence"), api.patches.single().keys().asSequence().toSet())
        assertEquals("web", api.remote["event"]!!.location)
    }

    private fun exception(master: Long, title: String, originalSyncId: String? = "master"): Pair<Long, EventTime> {
        val original = EventTime(event().start!!.millis + 86_400_000, false, "UTC")
        val values = row(master).apply {
            remove(Events._ID); remove(Events.SELF_ATTENDEE_STATUS)
            listOf(Events._SYNC_ID, Events.SYNC_DATA1, Events.SYNC_DATA2, Events.SYNC_DATA3, Events.SYNC_DATA4,
                Events.SYNC_DATA5, Events.SYNC_DATA6, Events.RRULE, Events.RDATE, Events.EXRULE, Events.EXDATE, Events.DURATION).forEach(::putNull)
            put(Events.TITLE, title); put(Events.DIRTY, 1)
            put(Events.DTSTART, original.millis); put(Events.DTEND, original.millis + 3_600_000)
            put(Events.ORIGINAL_ID, master); put(Events.ORIGINAL_SYNC_ID, originalSyncId)
            put(Events.ORIGINAL_INSTANCE_TIME, original.millis); put(Events.ORIGINAL_ALL_DAY, 0)
        }
        val id = ContentUris.parseId(requireNotNull(client.insert(Events.CONTENT_URI, values)))
        client.insert(Reminders.CONTENT_URI, ContentValues().apply {
            put(Reminders.EVENT_ID, id); put(Reminders.METHOD, Reminders.METHOD_ALERT); put(Reminders.MINUTES, 10)
        })
        return id to original
    }
    private fun instance(master: RemoteEvent, original: EventTime): RemoteEvent {
        val json = JSONObject(requireNotNull(master.raw)).apply {
            put("id", "master_occurrence"); put("recurringEventId", master.id)
            put("originalStartTime", GoogleCalendarApi.timeJson(original))
            put("start", GoogleCalendarApi.timeJson(original))
            put("end", GoogleCalendarApi.timeJson(original.copy(millis = original.millis + 3_600_000)))
            remove("recurrence")
        }
        return GoogleCalendarApi.parseEvent(json, calendar)
    }

    // A changed occurrence uploads its own fields while Google changed the series' title; the series row takes Google's new
    // title once no occurrence of it is waiting on its old copy.
    @Test fun occurrenceEditUploadsAndTheSeriesRefreshesAfterwards() {
        val old = event(id = "master", title = "series original", recurrence = true)
        val master = seed(old)
        val (occurrence, original) = exception(master, "phone occurrence")
        val web = event(id = "master", title = "series web", sequence = 2, etag = "web-etag", recurrence = true)
        api.remote["master"] = web
        api.occurrence = instance(web, original)
        assertNoFailure(sync())
        assertEquals(1, api.patches.size)
        assertEquals(setOf("summary", "sequence"), keys(api.patches.single()))
        assertEquals("phone occurrence", api.remote["master_occurrence"]!!.title)
        assertEquals("master_occurrence", row(occurrence).getAsString(Events._SYNC_ID))
        assertEquals("phone occurrence", row(occurrence).getAsString(Events.TITLE))
        assertEquals(0, row(occurrence).getAsInteger(Events.DIRTY).toInt())
        assertNoFailure(sync())
        assertEquals("series web", row(master).getAsString(Events.TITLE))
        assertEquals("phone occurrence", row(occurrence).getAsString(Events.TITLE))
        assertEquals(1, api.patches.size)
        assertTrue(store().localEvents(calendar).isEmpty())
    }

    @Test fun occurrenceTitleEditAndDisjointSeriesLocationChangeMergeWithoutRevertingGoogle() {
        val old = event(id = "master", title = "series original", recurrence = true)
        val master = seed(old)
        val (occurrence, original) = exception(master, "phone occurrence")
        val web = event(id = "master", title = old.title, location = "web", sequence = 2, etag = "web-etag", recurrence = true)
        api.remote["master"] = web
        api.occurrence = instance(web, original)
        val report = sync()
        assertNoFailure(report)
        assertEquals(1, report.uploaded)
        assertEquals(1, api.patches.size)
        assertEquals(setOf("summary", "sequence"), api.patches.single().keys().asSequence().toSet())
        assertEquals("web", row(occurrence).getAsString(Events.EVENT_LOCATION))
        assertEquals("phone occurrence", row(occurrence).getAsString(Events.TITLE))
        assertEquals("web", api.remote["master_occurrence"]!!.location)
        assertNoFailure(sync())
        assertEquals(1, api.patches.size)
    }

    @Test fun exceptionInsertedAfterMasterCheckStillPreventsMasterBaselineRefresh() {
        val old = event(id = "master", title = "series original", recurrence = true)
        val master = seed(old)
        val web = event(id = "master", title = "series web", sequence = 2, etag = "web-etag", recurrence = true)
        api.remote["master"] = web
        var occurrence: Long? = null
        provider.beforeBatch = {
            val (id, original) = exception(master, "phone occurrence")
            occurrence = id
            api.occurrence = instance(web, original)
        }
        // Insert at the exact read/check -> batch boundary. A failed assertion must roll back the master update, so the
        // occurrence's changes are still read against the series copy it was made from.
        sync()
        assertNotNull(occurrence)
        assertEquals("series original", row(master).getAsString(Events.TITLE))
        assertNoFailure(sync())
        assertNoFailure(sync())
        assertEquals(1, api.patches.size)
        assertEquals(setOf("summary", "sequence"), keys(api.patches.single()))
        assertEquals("phone occurrence", api.remote["master_occurrence"]!!.title)
        assertEquals("phone occurrence", row(occurrence!!).getAsString(Events.TITLE))
        assertEquals(0, row(occurrence!!).getAsInteger(Events.DIRTY).toInt())
        assertEquals("series web", row(master).getAsString(Events.TITLE))
    }

    @Test fun newMasterCanSettleBeforeItsSourceLessOccurrenceAcquiresAnIdentity() {
        val master = seed(event(id = "master", title = "series original", recurrence = true))
        api.remote.clear()
        edit(master, ContentValues().apply {
            listOf(Events._SYNC_ID, Events.SYNC_DATA1, Events.SYNC_DATA2, Events.SYNC_DATA3,
                Events.SYNC_DATA4, Events.SYNC_DATA5, Events.SYNC_DATA6).forEach(::putNull)
        })
        val (occurrence, original) = exception(master, "phone occurrence", originalSyncId = null)
        assertNoFailure(sync())
        assertEquals(1, api.creates)
        assertFalse(row(master).getAsString(Events._SYNC_ID).isNullOrBlank())
        assertEquals(0, row(master).getAsInteger(Events.DIRTY).toInt())
        api.occurrence = instance(api.remote.values.single(), original)
        assertNoFailure(sync())
        assertEquals(1, api.creates)
        assertEquals(1, api.patches.size)
        assertEquals("phone occurrence", row(occurrence).getAsString(Events.TITLE))
        assertFalse(row(occurrence).getAsString(Events._SYNC_ID).isNullOrBlank())
        assertNoFailure(sync())
        assertEquals(1, api.creates)
        assertEquals(1, api.patches.size)
    }

    private fun ourCalendarId(id: String = calendar.id): Long = requireNotNull(client.query(Calendars.CONTENT_URI, arrayOf(Calendars._ID),
        "${Calendars._SYNC_ID}=? AND ${Calendars.CAL_SYNC1}=?", arrayOf(id, AndroidCalendarStore.MARKER), null)).use { check(it.moveToFirst()); it.getLong(0) }
    private fun calendarRow(id: String): ContentValues = requireNotNull(client.query(Calendars.CONTENT_URI, null,
        "${Calendars._SYNC_ID}=? AND ${Calendars.CAL_SYNC1}=?", arrayOf(id, AndroidCalendarStore.MARKER), null)).use { cursor ->
        check(cursor.moveToFirst()); ContentValues().also { DatabaseUtils.cursorRowToContentValues(cursor, it) }
    }
    private fun rows(table: Uri, owner: String, id: Long): List<ContentValues> = requireNotNull(client.query(table, null, "$owner=?",
        arrayOf(id.toString()), "_id ASC")).use { cursor ->
        buildList { while (cursor.moveToNext()) add(ContentValues().also { DatabaseUtils.cursorRowToContentValues(cursor, it) }) }
    }
    /** A new event an app inserts into our calendar, as CalendarProvider stores it for a non-sync-adapter caller. */
    private fun insertLocal(title: String, organizer: String? = calendar.id): Long =
        ContentUris.parseId(requireNotNull(client.insert(Events.CONTENT_URI, ContentValues().apply {
            put(Events.CALENDAR_ID, ourCalendarId()); put(Events.TITLE, title); put(Events.EVENT_TIMEZONE, "UTC")
            put(Events.DTSTART, event().start!!.millis); put(Events.DTEND, event().end!!.millis); put(Events.DIRTY, 1)
            if (organizer != null) put(Events.ORGANIZER, organizer)
        })))

    // Calendar rows as Google's adapter writes them (anlu.f): primary flag, owner account (the calendar id, which is also the
    // guest address of the calendar's own entry), colour key, and what Google can carry. Colors holds both palettes once.
    @Test fun calendarMetadataColorsAndAccessLevelsFollowGooglesAdapter() {
        val primary = RemoteCalendar(account.name, "Me", "UTC", "#16a765", listOf(10), accessRole = "owner", primary = true, colorId = "8")
        val busy = RemoteCalendar("busy@group.calendar.google.com", "Busy", "UTC", "#64748b", emptyList(), accessRole = "freeBusyReader")
        val shared = RemoteCalendar("shared@group.calendar.google.com", "Shared", "UTC", "#ff0000", emptyList(), accessRole = "writer", colorId = "3")
        store().run { calendar(primary); calendar(busy); calendar(shared) }
        val me = calendarRow(primary.id)
        assertEquals(1, me.getAsInteger(Calendars.IS_PRIMARY).toInt())
        assertEquals(account.name, me.getAsString(Calendars.OWNER_ACCOUNT))
        assertEquals("8", me.getAsString(Calendars.CALENDAR_COLOR_KEY))
        assertEquals(GoogleCalendarColors.calendar["8"], me.getAsInteger(Calendars.CALENDAR_COLOR))
        // No partial updates: CalendarProvider would keep hidden copies of app-edited events that block their series.
        assertEquals(0, me.getAsInteger(Calendars.CAN_PARTIALLY_UPDATE).toInt())
        assertEquals("0,1,2,4", me.getAsString(Calendars.ALLOWED_REMINDERS))
        assertEquals("0,1", me.getAsString(Calendars.ALLOWED_AVAILABILITY))
        assertEquals("0,1,2", me.getAsString(Calendars.ALLOWED_ATTENDEE_TYPES))
        assertEquals(5, me.getAsInteger(Calendars.MAX_REMINDERS).toInt())
        assertEquals(Calendars.CAL_ACCESS_OWNER, me.getAsInteger(Calendars.CALENDAR_ACCESS_LEVEL).toInt())
        val free = calendarRow(busy.id)
        assertEquals(0, free.getAsInteger(Calendars.IS_PRIMARY).toInt())
        assertEquals(busy.id, free.getAsString(Calendars.OWNER_ACCOUNT))
        assertEquals(Calendars.CAL_ACCESS_FREEBUSY, free.getAsInteger(Calendars.CALENDAR_ACCESS_LEVEL).toInt())
        val writer = calendarRow(shared.id)
        assertEquals(Calendars.CAL_ACCESS_EDITOR, writer.getAsInteger(Calendars.CALENDAR_ACCESS_LEVEL).toInt())
        // A custom colour has no palette key.
        assertEquals("", writer.getAsString(Calendars.CALENDAR_COLOR_KEY))
        assertEquals(GoogleCalendarColors.argb("#ff0000"), writer.getAsInteger(Calendars.CALENDAR_COLOR))
        fun colors() = count(Colors.CONTENT_URI, "${Colors.ACCOUNT_NAME}=?", account.name)
        val palette = GoogleCalendarColors.calendar.size + GoogleCalendarColors.event.size
        assertEquals(palette, colors())
        // A later store adds nothing twice and corrects a changed entry.
        client.update(Colors.CONTENT_URI, ContentValues().apply { put(Colors.COLOR, 0) }, "${Colors.COLOR_TYPE}=? AND ${Colors.COLOR_KEY}=?",
            arrayOf(Colors.TYPE_EVENT.toString(), "5"))
        store().calendarList(listOf(primary, busy, shared))
        assertEquals(palette, colors())
        assertEquals(GoogleCalendarColors.event["5"], requireNotNull(client.query(Colors.CONTENT_URI, arrayOf(Colors.COLOR),
            "${Colors.COLOR_TYPE}=? AND ${Colors.COLOR_KEY}=?", arrayOf(Colors.TYPE_EVENT.toString(), "5"), null)).use { it.moveToFirst(); it.getInt(0) })
        // Download only stores every calendar read-only; free/busy stays free/busy.
        prefs.configure(true, false)
        store().run { calendar(primary); calendar(busy) }
        assertEquals(Calendars.CAL_ACCESS_READ, calendarRow(primary.id).getAsInteger(Calendars.CALENDAR_ACCESS_LEVEL).toInt())
        assertEquals(Calendars.CAL_ACCESS_FREEBUSY, calendarRow(busy.id).getAsInteger(Calendars.CALENDAR_ACCESS_LEVEL).toInt())
    }
    // A new event in a secondary calendar names that calendar as its organizer (its owner account): it is this account's
    // own event and uploads.
    @Test fun aNewEventOrganizedByItsSecondaryCalendarUploads() {
        store().calendar(calendar)
        val id = insertLocal("new event", organizer = calendar.id)
        assertNoFailure(sync())
        assertEquals(1, api.creates)
        assertEquals(api.remote.keys.single(), row(id).getAsString(Events._SYNC_ID))
        assertEquals("new event", api.remote.values.single().title)
        assertEquals(0, row(id).getAsInteger(Events.DIRTY).toInt())
    }

    private fun guestEvent(): RemoteEvent {
        val json = JSONObject(requireNotNull(event().raw))
            .put("organizer", JSONObject().put("email", "organizer@example.invalid"))
            .put("attendees", JSONArray()
                .put(JSONObject().put("email", "Owner.Alias@example.invalid").put("self", true).put("responseStatus", "needsAction"))
                .put(JSONObject().put("email", "organizer@example.invalid").put("organizer", true).put("responseStatus", "accepted")
                    .put("displayName", "Organizer"))
                .put(JSONObject().put("email", "guest@example.invalid").put("optional", true).put("responseStatus", "tentative"))
                .put(JSONObject().put("id", "112233").put("displayName", "Profile Guest").put("responseStatus", "declined"))
                .put(JSONObject().put("email", "room@resource.calendar.google.com").put("resource", true).put("responseStatus", "accepted")))
        return GoogleCalendarApi.parseEvent(json, calendar)
    }
    private fun attendee(id: Long, email: String) = rows(Attendees.CONTENT_URI, Attendees.EVENT_ID, id)
        .single { it.getAsString(Attendees.ATTENDEE_EMAIL) == email }
    private fun googleGuest(email: String) = api.remote["event"]!!.attendees.single { it.email == email }
    // Guests as Google's adapter stores them (annh): this account's entry under the calendar's owner account, so
    // SELF_ATTENDEE_STATUS and the RSVP of calendar apps work; a profile-only guest by its profile address and identity.
    @Test fun guestsDownloadAsGooglesAdapterStoresThemAndReadBackUnchanged() {
        val id = seed(guestEvent())
        assertEquals(5, rows(Attendees.CONTENT_URI, Attendees.EVENT_ID, id).size)
        val self = attendee(id, calendar.id)
        assertEquals(Attendees.ATTENDEE_STATUS_INVITED, self.getAsInteger(Attendees.ATTENDEE_STATUS).toInt())
        assertEquals(Attendees.ATTENDEE_STATUS_INVITED, row(id).getAsInteger(Events.SELF_ATTENDEE_STATUS).toInt())
        assertEquals(1, row(id).getAsInteger(Events.HAS_ATTENDEE_DATA).toInt())
        val organizer = attendee(id, "organizer@example.invalid")
        assertEquals(Attendees.RELATIONSHIP_ORGANIZER, organizer.getAsInteger(Attendees.ATTENDEE_RELATIONSHIP).toInt())
        assertEquals("Organizer", organizer.getAsString(Attendees.ATTENDEE_NAME))
        val guest = attendee(id, "guest@example.invalid")
        assertEquals(Attendees.TYPE_OPTIONAL, guest.getAsInteger(Attendees.ATTENDEE_TYPE).toInt())
        assertEquals(Attendees.ATTENDEE_STATUS_TENTATIVE, guest.getAsInteger(Attendees.ATTENDEE_STATUS).toInt())
        val profile = attendee(id, "112233@profile.calendar.google.com")
        assertEquals("gprofile:112233", profile.getAsString(Attendees.ATTENDEE_IDENTITY))
        assertEquals("com.google", profile.getAsString(Attendees.ATTENDEE_ID_NAMESPACE))
        assertEquals(Attendees.ATTENDEE_STATUS_DECLINED, profile.getAsInteger(Attendees.ATTENDEE_STATUS).toInt())
        assertEquals(Attendees.TYPE_RESOURCE, attendee(id, "room@resource.calendar.google.com").getAsInteger(Attendees.ATTENDEE_TYPE).toInt())
        // An unrelated phone edit sends no guest list: the stored guests read back as Google's.
        title(id, "phone title")
        assertNoFailure(sync())
        assertEquals(setOf("summary", "sequence"), keys(api.patches.single()))
        assertEquals(5, api.remote["event"]!!.attendees.size)
        assertEquals(5, rows(Attendees.CONTENT_URI, Attendees.EVENT_ID, id).size)
        assertNoFailure(sync())
        assertEquals(1, api.patches.size)
    }
    // An RSVP through this account's attendee row (as Core's calendar_respond writes it) is this account's response on Google;
    // the other guests stay as Google has them.
    @Test fun anRsvpThroughTheOwnersAttendeeRowUploads() {
        val id = seed(guestEvent())
        assertEquals(1, client.update(Attendees.CONTENT_URI, ContentValues().apply { put(Attendees.ATTENDEE_STATUS, Attendees.ATTENDEE_STATUS_ACCEPTED) },
            "${Attendees.EVENT_ID}=? AND ${Attendees.ATTENDEE_EMAIL}=?", arrayOf(id.toString(), calendar.id)))
        edit(id, ContentValues())
        assertNoFailure(sync())
        assertEquals(setOf("attendees", "sequence"), keys(api.patches.single()))
        assertEquals("accepted", googleGuest("Owner.Alias@example.invalid").responseStatus)
        assertTrue(googleGuest("Owner.Alias@example.invalid").self)
        assertEquals("tentative", googleGuest("guest@example.invalid").responseStatus)
        assertEquals("declined", api.remote["event"]!!.attendees.single { it.id == "112233" }.responseStatus)
        assertEquals(5, api.remote["event"]!!.attendees.size)
        assertEquals(0, row(id).getAsInteger(Events.DIRTY).toInt())
        assertNoFailure(sync())
        assertEquals(1, api.patches.size)
    }
    // P0 regression: CalendarProvider2 refuses SELF_ATTENDEE_STATUS in any event update (sync adapters too) and keeps it from
    // this account's guest row. An RSVP is that row; the store never writes the column, so the download and acknowledgement
    // of the RSVP succeed and selfAttendeeStatus follows the row throughout.
    @Test fun anRsvpKeepsSelfAttendeeStatusInStepWithTheOwnersRow() {
        val id = seed(guestEvent())
        assertThrows(IllegalArgumentException::class.java) {
            client.update(Events.CONTENT_URI, ContentValues().apply { put(Events.SELF_ATTENDEE_STATUS, Attendees.ATTENDEE_STATUS_DECLINED) },
                "${Events._ID}=?", arrayOf(id.toString()))
        }
        assertEquals(1, client.update(Attendees.CONTENT_URI, ContentValues().apply { put(Attendees.ATTENDEE_STATUS, Attendees.ATTENDEE_STATUS_DECLINED) },
            "${Attendees.EVENT_ID}=? AND ${Attendees.ATTENDEE_EMAIL}=?", arrayOf(id.toString(), calendar.id)))
        assertEquals(Attendees.ATTENDEE_STATUS_DECLINED, row(id).getAsInteger(Events.SELF_ATTENDEE_STATUS).toInt())
        edit(id, ContentValues())
        assertNoFailure(sync())
        assertEquals(setOf("attendees", "sequence"), keys(api.patches.single()))
        assertEquals("declined", googleGuest("Owner.Alias@example.invalid").responseStatus)
        assertEquals("accepted", googleGuest("organizer@example.invalid").responseStatus)
        assertEquals(0, row(id).getAsInteger(Events.DIRTY).toInt())
        assertEquals(Attendees.ATTENDEE_STATUS_DECLINED, row(id).getAsInteger(Events.SELF_ATTENDEE_STATUS).toInt())
        // Google's later revision without this account among the guests: its row goes, and so does the status.
        api.remote["event"] = GoogleCalendarApi.parseEvent(JSONObject(requireNotNull(api.remote["event"]!!.raw)).put("etag", "web-etag")
            .put("attendees", JSONArray().put(JSONObject().put("email", "organizer@example.invalid").put("organizer", true))), calendar)
        assertNoFailure(sync())
        assertEquals(1, api.patches.size)
        assertEquals(Attendees.ATTENDEE_STATUS_NONE, row(id).getAsInteger(Events.SELF_ATTENDEE_STATUS).toInt())
    }
    // A guest added on the phone joins Google's list; nobody else changes.
    @Test fun aGuestAddedOnThePhoneUploads() {
        val id = seed(guestEvent())
        client.insert(Attendees.CONTENT_URI, ContentValues().apply {
            put(Attendees.EVENT_ID, id); put(Attendees.ATTENDEE_EMAIL, "new@example.invalid"); put(Attendees.ATTENDEE_NAME, "New Guest")
            put(Attendees.ATTENDEE_TYPE, Attendees.TYPE_REQUIRED); put(Attendees.ATTENDEE_STATUS, Attendees.ATTENDEE_STATUS_NONE)
            put(Attendees.ATTENDEE_RELATIONSHIP, Attendees.RELATIONSHIP_ATTENDEE)
        })
        edit(id, ContentValues())
        assertNoFailure(sync())
        assertEquals(setOf("attendees", "sequence"), keys(api.patches.single()))
        assertEquals(6, api.remote["event"]!!.attendees.size)
        assertEquals("New Guest", googleGuest("new@example.invalid").displayName)
        assertEquals("needsAction", googleGuest("Owner.Alias@example.invalid").responseStatus)
        assertNoFailure(sync())
        assertEquals(1, api.patches.size)
    }

    private fun richEvent(): RemoteEvent {
        val json = JSONObject(requireNotNull(event().raw)).put("status", "tentative").put("colorId", "5")
            .put("reminders", JSONObject().put("useDefault", false).put("overrides", JSONArray()
                .put(JSONObject().put("method", "popup").put("minutes", 10))
                .put(JSONObject().put("method", "email").put("minutes", 60))))
            .put("extendedProperties", JSONObject()
                .put("shared", JSONObject().put("team", "blue"))
                .put("private", JSONObject().put("note", "keep").put("alarmReminder-0", "15")))
            .put("hangoutLink", "https://meet.google.com/abc-defg-hij")
        return GoogleCalendarApi.parseEvent(json, calendar)
    }
    private fun reminderRows(id: Long) = rows(Reminders.CONTENT_URI, Reminders.EVENT_ID, id)
        .map { it.getAsInteger(Reminders.METHOD) to it.getAsInteger(Reminders.MINUTES) }.toSet()
    private fun propertyRows(id: Long) = rows(ExtendedProperties.CONTENT_URI, ExtendedProperties.EVENT_ID, id)
        .associate { it.getAsString(ExtendedProperties.NAME) to it.getAsString(ExtendedProperties.VALUE) }
    // Tentative, the event colour, e-mail and alarm reminders and extended properties are stored as Google's adapter stores
    // them and read back unchanged: nothing is uploaded for an event the phone did not change.
    @Test fun statusColourRemindersAndPropertiesRoundTripWithoutAnUpload() {
        val id = seed(richEvent())
        val stored = row(id)
        assertEquals(Events.STATUS_TENTATIVE, stored.getAsInteger(Events.STATUS).toInt())
        assertEquals("5", stored.getAsString(Events.EVENT_COLOR_KEY))
        assertEquals(GoogleCalendarColors.event["5"], stored.getAsInteger(Events.EVENT_COLOR))
        assertEquals(1, stored.getAsInteger(Events.HAS_ALARM).toInt())
        assertEquals(1, stored.getAsInteger(Events.HAS_EXTENDED_PROPERTIES).toInt())
        assertEquals(setOf(Reminders.METHOD_ALERT to 10, Reminders.METHOD_EMAIL to 60, Reminders.METHOD_ALARM to 15), reminderRows(id))
        assertEquals(mapOf("shared:team" to "blue", "private:note" to "keep", "hangoutLink" to "https://meet.google.com/abc-defg-hij"),
            propertyRows(id))
        title(id, "phone title")
        assertNoFailure(sync())
        assertEquals(setOf("summary", "sequence"), keys(api.patches.single()))
        val google = api.remote["event"]!!
        assertEquals("tentative", google.status); assertEquals("5", google.colorId)
        assertEquals(setOf(CalendarReminder(CalendarReminder.EMAIL, 60), CalendarReminder(CalendarReminder.ALARM, 15)), google.otherReminders.toSet())
        assertEquals(mapOf("team" to "blue"), google.sharedProperties)
        assertEquals("keep", google.privateProperties["note"])
        assertEquals(Events.STATUS_TENTATIVE, row(id).getAsInteger(Events.STATUS).toInt())
        assertNoFailure(sync())
        assertEquals(1, api.patches.size)
    }
    // The phone's changes to each of them upload; Google keeps the rest (its Meet link, the other properties).
    @Test fun statusColourRemindersAndPropertyEditsUpload() {
        val id = seed(richEvent())
        edit(id, ContentValues().apply { put(Events.STATUS, Events.STATUS_CONFIRMED); put(Events.EVENT_COLOR_KEY, "9") })
        assertEquals(1, client.update(Reminders.CONTENT_URI, ContentValues().apply { put(Reminders.MINUTES, 30) },
            "${Reminders.EVENT_ID}=? AND ${Reminders.METHOD}=?", arrayOf(id.toString(), Reminders.METHOD_EMAIL.toString())))
        assertEquals(1, client.update(Reminders.CONTENT_URI, ContentValues().apply { put(Reminders.MINUTES, 5) },
            "${Reminders.EVENT_ID}=? AND ${Reminders.METHOD}=?", arrayOf(id.toString(), Reminders.METHOD_ALARM.toString())))
        assertEquals(1, client.update(ExtendedProperties.CONTENT_URI, ContentValues().apply { put(ExtendedProperties.VALUE, "green") },
            "${ExtendedProperties.EVENT_ID}=? AND ${ExtendedProperties.NAME}=?", arrayOf(id.toString(), "shared:team")))
        client.insert(ExtendedProperties.CONTENT_URI, ContentValues().apply {
            put(ExtendedProperties.EVENT_ID, id); put(ExtendedProperties.NAME, "private:added"); put(ExtendedProperties.VALUE, "yes")
        })
        assertNoFailure(sync())
        assertEquals(setOf("status", "colorId", "reminders", "extendedProperties", "sequence"), keys(api.patches.single()))
        val google = api.remote["event"]!!
        assertEquals("confirmed", google.status); assertEquals("9", google.colorId)
        assertEquals(listOf(10), google.reminders)
        assertEquals(setOf(CalendarReminder(CalendarReminder.EMAIL, 30), CalendarReminder(CalendarReminder.ALARM, 5)), google.otherReminders.toSet())
        assertEquals(mapOf("team" to "green"), google.sharedProperties)
        assertEquals(mapOf("note" to "keep", "added" to "yes"), google.privateProperties)
        assertEquals("https://meet.google.com/abc-defg-hij", google.hangoutLink)
        assertEquals(0, row(id).getAsInteger(Events.DIRTY).toInt())
        assertEquals(GoogleCalendarColors.event["9"], row(id).getAsInteger(Events.EVENT_COLOR))
        assertNoFailure(sync())
        assertEquals(1, api.patches.size)
    }

    // Google refuses an edit for good (another 4xx): as Google's adapter, the row keeps the phone's values and stops being a
    // change, so it is not sent on every sync; the owner's next edit is sent again.
    @Test fun aRefusedEditKeepsThePhonesValueAndIsNotRetriedUntilTheNextEdit() {
        val id = seed(event())
        title(id, "phone edit")
        api.refuse = 400
        val report = sync()
        assertNoFailure(report)
        assertEquals("phone edit", row(id).getAsString(Events.TITLE))
        assertEquals(0, row(id).getAsInteger(Events.DIRTY).toInt())
        assertNull(row(id).getAsString(Events.SYNC_DATA4))
        assertEquals("original", api.remote["event"]!!.title)
        assertFalse(store().hasUnsentChanges())
        assertNoFailure(sync())
        assertTrue(api.patches.isEmpty())
        title(id, "second edit")
        assertNoFailure(sync())
        assertEquals("second edit", api.remote["event"]!!.title)
        assertEquals(0, row(id).getAsInteger(Events.DIRTY).toInt())
    }
    // A refused create (another 4xx) stays on the phone as a local event, without a Google id; it is neither deleted by the
    // next download nor sent again until it is edited.
    @Test fun aRefusedCreateStaysLocalAndIsSentAgainAfterAnEdit() {
        store().calendar(calendar)
        val id = insertLocal("new event")
        api.refuse = 400
        assertNoFailure(sync())
        assertEquals(0, api.creates)
        assertEquals(0, row(id).getAsInteger(Events.DIRTY).toInt())
        assertNull(row(id).getAsString(Events._SYNC_ID)); assertNull(row(id).getAsString(Events.SYNC_DATA1))
        assertNull(row(id).getAsString(Events.SYNC_DATA4))
        assertNoFailure(sync())
        assertEquals(0, api.creates)
        assertEquals("new event", row(id).getAsString(Events.TITLE))
        title(id, "new event again")
        assertNoFailure(sync())
        assertEquals(1, api.creates)
        assertEquals(api.remote.keys.single(), row(id).getAsString(Events._SYNC_ID))
        assertEquals("new event again", api.remote.values.single().title)
    }
    // A create Google forbids (a 403 that is not the account's authorization) keeps the owner's draft on the phone, marked
    // as a failed create; a hand-over in download only leaves it too.
    @Test fun aForbiddenCreateStaysOnThePhoneAsADraft() {
        store().calendar(calendar)
        val id = insertLocal("new event")
        api.refuse = 403
        val report = sync()
        assertNoFailure(report)
        assertEquals(1, report.failedUploads)
        assertEquals(0, api.creates)
        assertEquals("new event", row(id).getAsString(Events.TITLE))
        assertEquals(0, row(id).getAsInteger(Events.DIRTY).toInt())
        assertNull(row(id).getAsString(Events._SYNC_ID)); assertNull(row(id).getAsString(Events.SYNC_DATA1))
        assertEquals(AndroidCalendarStore.FAILED_CREATE, row(id).getAsString(Events.SYNC_DATA5))
        assertTrue(store().hasFailedCreates())
        prefs.configure(true, false)
        assertFalse(store().removeOwnRows())
        assertEquals("new event", row(id).getAsString(Events.TITLE))
        // Once the owner deletes the draft, nothing keeps the hand-over.
        assertEquals(1, client.delete(Events.CONTENT_URI, "${Events._ID}=?", arrayOf(id.toString())))
        assertFalse(store().hasFailedCreates())
        assertTrue(store().removeOwnRows())
    }
    // A failed create's marker is no client id: edited again, the draft uploads as a new event under a fresh one.
    @Test fun anEditedFailedCreateUploadsUnderANewClientId() {
        store().calendar(calendar)
        val id = insertLocal("new event")
        api.refuse = 403
        assertNoFailure(sync())
        title(id, "new event again")
        assertNoFailure(sync())
        assertEquals(1, api.creates)
        assertEquals(api.remote.keys.single(), row(id).getAsString(Events._SYNC_ID))
        assertNotEquals(AndroidCalendarStore.FAILED_CREATE, row(id).getAsString(Events.SYNC_DATA5))
        assertEquals("new event again", api.remote.values.single().title)
        assertFalse(store().hasFailedCreates())
    }
    // Google took the change, then the store's acknowledgement failed (an IllegalArgumentException of the store or the
    // provider): the row is no refusal. Its journal and client id stay, and the next sync settles it with the one create.
    @Test fun aStoreErrorAfterGoogleTookACreateKeepsItsJournal() {
        store().calendar(calendar)
        val id = insertLocal("new event")
        api.afterWrite = { provider.beforeBatch = { throw IllegalArgumentException("fixture") } }
        val report = sync()
        assertNoFailure(report)
        assertEquals(1, report.failedUploads)
        assertEquals(1, api.creates)
        val remoteId = api.remote.keys.single()
        assertEquals(remoteId, row(id).getAsString(Events._SYNC_ID))
        assertNotNull(row(id).getAsString(Events.SYNC_DATA4))
        assertNotEquals(AndroidCalendarStore.FAILED_CREATE, row(id).getAsString(Events.SYNC_DATA5))
        assertNoFailure(sync())
        assertEquals(1, api.creates)
        assertEquals(remoteId, row(id).getAsString(Events._SYNC_ID))
        assertNull(row(id).getAsString(Events.SYNC_DATA4))
        assertEquals(0, row(id).getAsInteger(Events.DIRTY).toInt())
        assertEquals(AndroidCalendarStore.MARKER, row(id).getAsString(Events.SYNC_DATA1))
    }
    // The same for an update: Google's copy has the edit, the phone keeps the row's Google id and journal.
    @Test fun aStoreErrorAfterGoogleTookAnUpdateKeepsItsJournal() {
        val id = seed(event())
        title(id, "phone edit")
        api.afterWrite = { provider.beforeBatch = { throw IllegalArgumentException("fixture") } }
        assertEquals(1, sync().failedUploads)
        assertEquals("phone edit", api.remote["event"]!!.title)
        assertEquals("event", row(id).getAsString(Events._SYNC_ID))
        assertNotNull(row(id).getAsString(Events.SYNC_DATA4))
        assertNoFailure(sync())
        assertEquals(1, api.patches.size)
        assertNull(row(id).getAsString(Events.SYNC_DATA4))
        assertEquals(0, row(id).getAsInteger(Events.DIRTY).toInt())
        assertEquals("phone edit", row(id).getAsString(Events.TITLE))
    }
    // A refused upload whose newer Google revision this download skipped (the row was changed) holds the checkpoint: the
    // next sync downloads that revision again instead of keeping the refused value until Google's next change.
    @Test fun aRefusedUploadHoldsTheCheckpointOverASkippedNewerRevision() {
        val id = seed(event())
        title(id, "phone edit")
        api.remote["event"] = event(title = "web edit", sequence = 2, etag = "web-etag")
        api.refuse = 400
        assertEquals(1, sync().failedUploads)
        assertEquals("initial", store().checkpoint(calendar.id))
        assertEquals("phone edit", row(id).getAsString(Events.TITLE))
        assertNoFailure(sync())
        assertEquals(listOf<String?>("initial", "initial"), api.checkpoints)
        assertEquals("web edit", row(id).getAsString(Events.TITLE))
        assertEquals("token-10", store().checkpoint(calendar.id))
        assertTrue(api.patches.isEmpty())
    }
    /** CalendarProvider's LAST_DATE, which it computes on every write (the fixture does not): the end of the last
     * occurrence, null for a series without end. */
    private fun lastDate(remote: String, value: Long?) = provider.database.execSQL(
        "UPDATE events SET ${Events.LAST_DATE}=? WHERE ${Events._SYNC_ID}=?", arrayOf(value, remote))
    // A full download asks Google only for events that end after a year ago: a single event that ended before stays on the
    // phone, and so does a series whose last occurrence ended before (LAST_DATE), with its exception; one missing from the
    // window (deleted in Google) and an open-ended series Google no longer lists are pruned.
    @Test fun aFullDownloadKeepsEventsThatEndedBeforeItsWindow() {
        fun dated(id: String, start: String, end: String, rule: String? = null) = GoogleCalendarApi.parseEvent(
            JSONObject(requireNotNull(event(id = id).raw))
                .put("start", JSONObject().put("dateTime", start).put("timeZone", "UTC"))
                .put("end", JSONObject().put("dateTime", end).put("timeZone", "UTC"))
                .apply { if (rule != null) put("recurrence", JSONArray().put(rule)) }, calendar)
        val store = store()
        store.calendar(calendar)
        val ended = dated("old-series", "2025-01-10T09:00:00Z", "2025-01-10T10:00:00Z", "RRULE:FREQ=DAILY;COUNT=3")
        val exception = GoogleCalendarApi.parseEvent(JSONObject(requireNotNull(dated("old-series_20250111T090000Z",
            "2025-01-11T11:00:00Z", "2025-01-11T12:00:00Z").raw)).put("recurringEventId", "old-series")
            .put("originalStartTime", JSONObject().put("dateTime", "2025-01-11T09:00:00Z").put("timeZone", "UTC")), calendar)
        for (event in listOf(dated("old", "2025-01-10T09:00:00Z", "2025-01-10T10:00:00Z"), ended, exception,
            dated("open-series", "2025-01-10T09:00:00Z", "2025-01-10T10:00:00Z", "RRULE:FREQ=WEEKLY"),
            dated("recent", "2026-10-26T16:00:00Z", "2026-10-26T17:00:00Z"))) assertTrue(store.event(calendar, event))
        fun millis(value: String) = java.time.Instant.parse(value).toEpochMilli()
        lastDate("old", millis("2025-01-10T10:00:00Z"))
        lastDate("old-series", millis("2025-01-12T10:00:00Z"))
        lastDate(exception.id, millis("2025-01-11T12:00:00Z"))
        lastDate("open-series", null)
        lastDate("recent", millis("2026-10-26T17:00:00Z"))
        assertNull(store.checkpoint(calendar.id))
        val now = millis("2026-11-01T12:00:00Z")
        assertNoFailure(CalendarSync(api, store(), { true }, { prefs.uploadsAllowed }, { now }).sync())
        assertEquals(listOf<String?>(null), api.checkpoints)
        assertEquals(1, count(Events.CONTENT_URI, "${Events._SYNC_ID}=?", "old"))
        // The ended series and its exception both stay: no exception is left without its series.
        assertEquals(1, count(Events.CONTENT_URI, "${Events._SYNC_ID}=?", "old-series"))
        assertEquals(1, count(Events.CONTENT_URI, "${Events._SYNC_ID}=? AND ${Events.ORIGINAL_SYNC_ID}=?", exception.id, "old-series"))
        assertEquals(0, count(Events.CONTENT_URI, "${Events._SYNC_ID}=?", "open-series"))
        assertEquals(0, count(Events.CONTENT_URI, "${Events._SYNC_ID}=?", "recent"))
        assertEquals("token-10", store().checkpoint(calendar.id))
    }
    // An event the hand-back's download could not read has no copy of ours: Google's adapter's copy of it stays, with its
    // series and calendar, while the copies of the events ours stored go.
    @Test fun handBackKeepsGooglesCopyOfAnUnreadableEvent() {
        prefs.configure(true, false)
        api.remote["event"] = event()
        val google = foreignCalendar("chosen")
        val readable = foreignEvent(google, "event", dirty = false)
        val hidden = foreignEvent(google, "hidden", dirty = false)
        val master = foreignEvent(google, "series", dirty = false, rrule = "FREQ=DAILY;COUNT=3")
        val occurrence = foreignEvent(google, "series_20261027", dirty = false, parent = master)
        val otherSeries = foreignEvent(google, "other", dirty = false, rrule = "FREQ=DAILY;COUNT=3")
        api.unreadable = listOf("hidden", "series_20261027")
        prefs.rebuild = true
        assertNoFailure(sync())
        assertFalse(prefs.rebuild)
        assertEquals(0, count(Events.CONTENT_URI, "${Events._ID} IN (?,?)", readable.toString(), otherSeries.toString()))
        assertEquals(3, count(Events.CONTENT_URI, "${Events._ID} IN (?,?,?)", hidden.toString(), master.toString(), occurrence.toString()))
        assertEquals(1, count(Calendars.CONTENT_URI, "${Calendars._ID}=?", google.toString()))
        assertEquals(1, count(Events.CONTENT_URI, "${Events._SYNC_ID}=? AND ${Events.SYNC_DATA1}=?", "event", AndroidCalendarStore.MARKER))
    }
    // A changed occurrence Android inserted without property rows has its series' properties and Meet link: an upload of its
    // title leaves them on Google's occurrence.
    @Test fun aNewOccurrenceKeepsItsSeriesPropertiesAndMeetLink() {
        val base = GoogleCalendarApi.parseEvent(JSONObject(requireNotNull(event(id = "master", title = "series", recurrence = true).raw))
            .put("extendedProperties", JSONObject().put("shared", JSONObject().put("team", "green"))
                .put("private", JSONObject().put("note", "keep")))
            .put("hangoutLink", "https://meet.google.com/abc-defg-hij"), calendar)
        val master = seed(base)
        val (occurrence, original) = exception(master, "phone occurrence")
        assertTrue(propertyRows(occurrence).isEmpty())
        api.occurrence = instance(base, original)
        assertNoFailure(sync())
        assertEquals(setOf("summary", "sequence"), keys(api.patches.single()))
        val google = api.remote["master_occurrence"]!!
        assertEquals("phone occurrence", google.title)
        assertEquals(mapOf("team" to "green"), google.sharedProperties)
        assertEquals(mapOf("note" to "keep"), google.privateProperties)
        assertEquals("https://meet.google.com/abc-defg-hij", google.hangoutLink)
        assertNoFailure(sync())
        assertEquals(1, api.patches.size)
    }
    // A Google write reply lists at most maxAttendees guests (attendeesOmitted). The acknowledgement takes the whole list from
    // Google's own copy, so the phone keeps every guest.
    @Test fun aReplyWithOmittedGuestsIsAcknowledgedWithGooglesWholeList() {
        val id = seed(guestEvent())
        title(id, "phone title")
        api.partialReplies = true
        assertNoFailure(sync())
        assertEquals(setOf("summary", "sequence"), keys(api.patches.single()))
        assertEquals(5, rows(Attendees.CONTENT_URI, Attendees.EVENT_ID, id).size)
        assertEquals(1, row(id).getAsInteger(Events.HAS_ATTENDEE_DATA).toInt())
        assertEquals(0, row(id).getAsInteger(Events.DIRTY).toInt())
        assertNoFailure(sync())
        assertEquals(1, api.patches.size)
        assertEquals(5, api.remote["event"]!!.attendees.size)
    }
    // When only the partial list is at hand (Google's copy could not be read after the write), a guest change the phone made
    // while the upload was in flight is kept on top of it, not read as Google removing the guest; the next upload sends it
    // against Google's whole list.
    @Test fun aGuestEditDuringAnUploadSurvivesAPartialGuestList() {
        val id = seed(guestEvent())
        title(id, "phone title")
        api.partialReplies = true
        api.afterWrite = {
            api.failNextGet = 503
            assertEquals(1, client.update(Attendees.CONTENT_URI, ContentValues().apply { put(Attendees.ATTENDEE_TYPE, Attendees.TYPE_REQUIRED) },
                "${Attendees.EVENT_ID}=? AND ${Attendees.ATTENDEE_EMAIL}=?", arrayOf(id.toString(), "guest@example.invalid")))
            edit(id, ContentValues())
        }
        assertNoFailure(sync())
        assertEquals("phone title", api.remote["event"]!!.title)
        assertEquals(1, row(id).getAsInteger(Events.DIRTY).toInt())
        assertEquals(Attendees.TYPE_REQUIRED, attendee(id, "guest@example.invalid").getAsInteger(Attendees.ATTENDEE_TYPE).toInt())
        assertNoFailure(sync())
        assertEquals(2, api.patches.size)
        assertFalse(googleGuest("guest@example.invalid").optional)
        assertEquals(5, api.remote["event"]!!.attendees.size)
        assertEquals(5, rows(Attendees.CONTENT_URI, Attendees.EVENT_ID, id).size)
        assertEquals(0, row(id).getAsInteger(Events.DIRTY).toInt())
    }
    // A Google event download-only v1 stored (the account as organizer, no end zone, no synced copy) whose etag moved since:
    // the phone's title uploads, and Google's arrival zone of a flight stays, as v1 never stored it.
    @Test fun aLegacyV1FlightKeepsGooglesArrivalZone() {
        val flight = GoogleCalendarApi.parseEvent(JSONObject(requireNotNull(event(id = "flight").raw))
            .put("start", JSONObject().put("dateTime", "2026-10-26T08:00:00-07:00").put("timeZone", "America/Los_Angeles"))
            .put("end", JSONObject().put("dateTime", "2026-10-26T16:30:00-04:00").put("timeZone", "America/New_York")), calendar)
        val id = seed(flight)
        client.update(Events.CONTENT_URI, ContentValues().apply {
            putNull(Events.SYNC_DATA3); putNull(Events.SYNC_DATA6); putNull(Events.EVENT_END_TIMEZONE)
            put(Events.SYNC_DATA2, "etag-v1"); put(Events.ORGANIZER, account.name)
            put(Events.TITLE, "phone title"); put(Events.DIRTY, 1)
        }, "${Events._ID}=?", arrayOf(id.toString()))
        api.remote["flight"] = GoogleCalendarApi.parseEvent(JSONObject(requireNotNull(flight.raw)).put("etag", "etag-v2"), calendar)
        val report = sync()
        assertNoFailure(report)
        assertEquals(0, report.failedUploads)
        assertEquals(setOf("summary", "sequence"), keys(api.patches.single()))
        val google = api.remote["flight"]!!
        assertEquals("phone title", google.title)
        assertEquals("America/New_York", google.end!!.zone)
        assertEquals(flight.end!!.millis, google.end!!.millis)
        assertEquals("America/New_York", row(id).getAsString(Events.EVENT_END_TIMEZONE))
        assertEquals(0, row(id).getAsInteger(Events.DIRTY).toInt())
    }
    // Deleting a series whose occurrence the phone also changed: one delete on Google (guests get one cancellation), and the
    // series and its occurrence leave the phone.
    @Test fun aDeletedSeriesTakesItsChangedOccurrenceWithIt() {
        val base = event(id = "master", title = "series", recurrence = true)
        val master = seed(base)
        val (occurrence, original) = exception(master, "phone occurrence")
        api.occurrence = instance(base, original)
        edit(master, ContentValues().apply { put(Events.DELETED, 1) })
        assertNoFailure(sync())
        assertEquals(listOf("master"), api.deletes)
        assertTrue(api.patches.isEmpty()); assertEquals(0, api.creates)
        assertFalse(api.remote.containsKey("master"))
        assertEquals(0, count(Events.CONTENT_URI, "${Events._ID} IN (?,?)", master.toString(), occurrence.toString()))
        assertNoFailure(sync())
        assertEquals(1, api.deletes.size)
    }
    // The hand-back's full download and SyncState removal happen once: a calendar whose download keeps failing does not make
    // the others download in full again, nor remove a SyncState row written since.
    @Test fun aRebuildDropsCheckpointsAndSyncStateOnceWhileACalendarKeepsFailing() {
        prefs.configure(true, false)
        val team = RemoteCalendar("team@group.calendar.google.com", "Team", "UTC", "#64748b", emptyList(), accessRole = "owner")
        api.calendarList = listOf(calendar, team)
        api.remote["event"] = event()
        store().run { calendar(calendar); calendar(team); checkpoint(calendar.id, "chosen-1"); checkpoint(team.id, "team-1") }
        val copy = foreignCalendar(team.id); foreignEvent(copy, "t", dirty = false)
        fun syncState() = provider.database.execSQL("INSERT INTO syncstate (account_name, account_type, data) VALUES (?,?,?)",
            arrayOf(account.name, account.type, "state"))
        fun syncStates() = provider.database.rawQuery("SELECT COUNT(*) FROM syncstate", null).use { it.moveToFirst(); it.getInt(0) }
        syncState()
        prefs.rebuild = true
        api.failCalendars[team.id] = 503
        assertEquals(1, sync().failedCalendars)
        assertTrue(prefs.rebuild)
        assertEquals(0, syncStates())
        syncState()
        assertEquals(1, sync().failedCalendars)
        assertEquals(listOf<String?>(null, "token-10"), api.checkpointsBy[calendar.id])
        assertEquals(listOf<String?>(null, null), api.checkpointsBy[team.id])
        assertEquals(1, syncStates())
        assertEquals(1, count(Events.CONTENT_URI, "${Events.CALENDAR_ID}=?", copy.toString()))
        api.failCalendars.clear()
        assertNoFailure(sync())
        assertFalse(prefs.rebuild)
        assertEquals(listOf<String?>(null, null, null), api.checkpointsBy[team.id])
        assertEquals(0, count(Calendars.CONTENT_URI, "${Calendars._ID}=?", copy.toString()))
        // A later rebuild drops them again.
        prefs.rebuild = true
        assertNoFailure(sync())
        assertEquals(null, api.checkpointsBy[calendar.id]!!.last())
        assertEquals(0, syncStates())
    }
    // An account on only by an earlier build's download-only default is two-way after the update: its calendars, stored
    // read-only, count every change as unsent until Google's calendar list sets their access, then it uploads.
    @Test fun anEarlierDownloadOnlyDefaultUploadsOnceItsCalendarListIsIn() {
        prefs.configure(true, false)
        val id = seed(event())
        assertEquals(Calendars.CAL_ACCESS_READ, calendarRow(calendar.id).getAsInteger(Calendars.CALENDAR_ACCESS_LEVEL).toInt())
        context.getSharedPreferences(CalendarSyncPreferences.PREFERENCES, Context.MODE_PRIVATE).edit().clear()
            .putBoolean("${account.type}:${account.name}:defaultEnabled", true).commit()
        assertTrue(prefs.enabled); assertTrue(prefs.twoWay); assertFalse(prefs.twoWayChosen); assertFalse(prefs.accessFresh)
        title(id, "phone edit")
        assertTrue(store().hasUnsentChanges())
        assertNoFailure(sync())
        assertEquals("phone edit", api.remote["event"]!!.title)
        assertEquals(Calendars.CAL_ACCESS_OWNER, calendarRow(calendar.id).getAsInteger(Calendars.CALENDAR_ACCESS_LEVEL).toInt())
        assertTrue(prefs.accessFresh)
        assertFalse(store().hasUnsentChanges())
    }

    private inner class Server : CalendarApi {
        val remote = linkedMapOf<String, RemoteEvent>()
        val patches = mutableListOf<JSONObject>()
        val created = mutableListOf<JSONObject>()
        val deletes = mutableListOf<String>()
        var occurrence: RemoteEvent? = null
        var afterWrite: (() -> Unit)? = null
        var returnLatestAfterWrite = false
        var revision = 10
        var creates = 0
        /** Google's answer to the next create or update: refused with this status, without effect. */
        var refuse: Int? = null
        var calendarList: List<RemoteCalendar>? = null
        override fun calendars(page: String?) = CalendarPage(calendarList ?: listOf(calendar), null)
        val checkpoints = mutableListOf<String?>()
        val checkpointsBy = linkedMapOf<String, MutableList<String?>>()
        val timeMins = mutableListOf<Long?>()
        var enforceTimeMin = false
        var failEvents = false
        val failCalendars = mutableMapOf<String, Int>()
        /** Events the download reports it could not read (EventPage.unreadable). */
        var unreadable = emptyList<String>()
        /** Write replies list only this account's entry, flagged attendeesOmitted (more guests than maxAttendees). */
        var partialReplies = false
        override fun events(calendar: RemoteCalendar, checkpoint: String?, page: String?): EventPage =
            events(calendar, checkpoint, page, null)
        override fun events(calendar: RemoteCalendar, checkpoint: String?, page: String?, timeMin: Long?): EventPage {
            check(!failEvents) { "fixture" }
            checkpointsBy.getOrPut(calendar.id) { mutableListOf() } += checkpoint
            failCalendars[calendar.id]?.let { throw CalendarRequestException(it) }
            if (calendar.id != this@CalendarStoreEngineTest.calendar.id) return EventPage(emptyList(), null, "token-${calendar.id}")
            checkpoints += checkpoint
            timeMins += timeMin
            val list = if (enforceTimeMin && timeMin != null) remote.values.filter { (it.end?.millis ?: Long.MAX_VALUE) >= timeMin }
                else remote.values.toList()
            return EventPage(list, null, "token-$revision", unreadable)
        }
        /** Google's answer to the next GET: failed with this status. */
        var failNextGet: Int? = null
        override fun get(calendar: RemoteCalendar, id: String): RemoteEvent? {
            failNextGet?.let { failNextGet = null; throw CalendarRequestException(it) }
            return remote[id] ?: occurrence?.takeIf { it.id == id }
        }
        override fun instance(calendar: RemoteCalendar, masterId: String, original: EventTime) =
            occurrence?.takeIf { it.masterId == masterId && it.original == original }
        override fun create(calendar: RemoteCalendar, id: String, payload: JSONObject): RemoteEvent {
            refuse?.let { refuse = null; throw CalendarRequestException(it) }
            creates++
            check(id !in remote)
            created += JSONObject(payload.toString())
            val body = JSONObject(payload.toString()).put("id", id).put("etag", "server-${++revision}")
            val updated = GoogleCalendarApi.parseEvent(body, calendar).also { remote[id] = it }
            return reply(updated)
        }
        override fun update(calendar: RemoteCalendar, id: String, etag: String, payload: JSONObject): RemoteEvent {
            refuse?.let { refuse = null; throw CalendarRequestException(it) }
            val previous = get(calendar, id) ?: throw CalendarRequestException(404)
            assertEquals(previous.etag, etag)
            patches += JSONObject(payload.toString())
            val body = JSONObject(requireNotNull(previous.raw))
            patch(body, payload)
            body.put("etag", "server-${++revision}")
            val updated = GoogleCalendarApi.parseEvent(body, calendar)
            remote[id] = updated
            if (occurrence?.id == id) occurrence = updated
            return reply(updated)
        }
        override fun delete(calendar: RemoteCalendar, id: String, etag: String) {
            val previous = get(calendar, id) ?: throw CalendarRequestException(404)
            assertEquals(previous.etag, etag)
            deletes += id
            remote.remove(id)
            if (occurrence?.id == id) occurrence = null
            // A series takes its occurrences with it.
            remote.values.removeAll { it.masterId == id }
            if (occurrence?.masterId == id) occurrence = null
        }
        /** Google's PATCH: objects merge, arrays replace, null deletes; attendeesOmitted changes only this account's entry. */
        private fun patch(row: JSONObject, payload: JSONObject) {
            for (key in payload.keys().asSequence().toList()) {
                val value = payload.get(key)
                when {
                    key == "attendeesOmitted" -> Unit
                    key == "attendees" && payload.optBoolean("attendeesOmitted") -> {
                        val mine = (value as JSONArray).getJSONObject(0)
                        val rows = row.optJSONArray("attendees") ?: JSONArray().also { row.put("attendees", it) }
                        val self = (0 until rows.length()).map { rows.getJSONObject(it) }.firstOrNull { it.optBoolean("self") }
                        if (self != null) self.put("responseStatus", mine.getString("responseStatus")) else rows.put(mine)
                    }
                    value == JSONObject.NULL -> row.remove(key)
                    value is JSONObject && row.optJSONObject(key) != null -> patch(row.getJSONObject(key), value)
                    else -> row.put(key, value)
                }
            }
        }
        private fun reply(updated: RemoteEvent): RemoteEvent {
            val action = afterWrite.also { afterWrite = null }
            action?.invoke()
            val result = if (returnLatestAfterWrite) requireNotNull(remote[updated.id]) else updated
            if (!partialReplies) return result
            val json = JSONObject(requireNotNull(result.raw)).put("attendeesOmitted", true)
            val all = json.optJSONArray("attendees") ?: JSONArray()
            json.put("attendees", JSONArray().apply {
                for (i in 0 until all.length()) all.getJSONObject(i).takeIf { it.optBoolean("self") }?.let(::put)
            })
            return GoogleCalendarApi.parseEvent(json, calendar)
        }
    }

    // P0 regression: CalendarProvider2 joins Attendees with Events and Calendars, so unqualified WHERE _id=? fails with
    // SQLiteException. Second downloads, upload journals, and acknowledgements on an event with attendees must succeed.
    @Test fun secondSyncAndUploadOnEventWithAttendeesSucceedAgainstJoinedAttendeesTable() {
        val withGuests = GoogleCalendarApi.parseEvent(JSONObject(requireNotNull(event().raw)).put("attendees", JSONArray()
            .put(JSONObject().put("email", "chosen").put("self", true).put("responseStatus", "needsAction"))
            .put(JSONObject().put("email", "bob@example.invalid").put("responseStatus", "accepted"))), calendar)
        val id = seed(withGuests)
        assertEquals(2, count(Attendees.CONTENT_URI, "${Attendees.EVENT_ID}=?", id.toString()))
        // Second download of an updated revision runs assertions() on Attendees.
        api.remote["event"] = GoogleCalendarApi.parseEvent(JSONObject(requireNotNull(withGuests.raw))
            .put("etag", "etag2").put("summary", "updated on web"), calendar)
        assertNoFailure(sync())
        assertEquals("updated on web", row(id).getAsString(Events.TITLE))
        assertEquals(2, count(Attendees.CONTENT_URI, "${Attendees.EVENT_ID}=?", id.toString()))
        // Local edit -> begin() + acknowledge() also assert Attendees rows via item URI.
        title(id, "updated on phone")
        assertNoFailure(sync())
        assertEquals("updated on phone", api.remote["event"]!!.title)
        assertEquals(2, count(Attendees.CONTENT_URI, "${Attendees.EVENT_ID}=?", id.toString()))
    }

    // P1 regression: CalendarProvider2 auto-inserts a self-attendee row when an Events insert includes SELF_ATTENDEE_STATUS.
    // Omitting it on insert avoids phantom guests on guestless events and duplicate self rows on invitations.
    @Test fun eventInsertOmitsSelfAttendeeStatusSoNoPhantomOrDuplicateSelfRowIsCreated() {
        val guestlessId = seed(event("guestless"))
        assertEquals(0, count(Attendees.CONTENT_URI, "${Attendees.EVENT_ID}=?", guestlessId.toString()))
        assertEquals(Attendees.ATTENDEE_STATUS_NONE, row(guestlessId).getAsInteger(Events.SELF_ATTENDEE_STATUS).toInt())
        val invite = GoogleCalendarApi.parseEvent(JSONObject(requireNotNull(event("invite").raw)).put("attendees", JSONArray()
            .put(JSONObject().put("email", "chosen").put("self", true).put("responseStatus", "accepted"))
            .put(JSONObject().put("email", "bob@example.invalid").put("responseStatus", "needsAction"))), calendar)
        val inviteId = seed(invite)
        assertEquals(2, count(Attendees.CONTENT_URI, "${Attendees.EVENT_ID}=?", inviteId.toString()))
        assertEquals(1, count(Attendees.CONTENT_URI, "${Attendees.EVENT_ID}=? AND ${Attendees.ATTENDEE_EMAIL}=?", inviteId.toString(), "chosen"))
        assertEquals(Attendees.ATTENDEE_STATUS_ACCEPTED, row(inviteId).getAsInteger(Events.SELF_ATTENDEE_STATUS).toInt())
    }

    // P1 regression: in two-way mode, removeOwnRows() atomically refuses when a dirty edit races in, and a failed-create
    // phone-only event (DIRTY=0, SYNC_DATA1=null, _SYNC_ID=null) still counts as a local change that handover must not wipe.
    @Test fun twoWayRemoveOwnRowsRefusesRacingEditAndProtectsFailedCreate() {
        val id = seed(event())
        provider.beforeBatch = { title(id, "racing edit") }
        assertFalse(store().removeOwnRows())
        assertEquals("racing edit", row(id).getAsString(Events.TITLE))
        // A phone-only event whose create was refused (400) has DIRTY cleared and SYNC_DATA1/_SYNC_ID nulled: still protected.
        val calId = row(id).getAsLong(Events.CALENDAR_ID)
        client.delete(Events.CONTENT_URI, "${Events._ID}=?", arrayOf(id.toString()))
        val created = ContentUris.parseId(requireNotNull(client.insert(Events.CONTENT_URI, ContentValues().apply {
            put(Events.CALENDAR_ID, calId); put(Events.TITLE, "local draft"); put(Events.DTSTART, event().start!!.millis)
            put(Events.DTEND, event().end!!.millis); put(Events.EVENT_TIMEZONE, "UTC"); put(Events.DIRTY, 1)
        })))
        api.refuse = 400
        assertEquals(1, sync().failedUploads)
        assertEquals(0, row(created).getAsInteger(Events.DIRTY).toInt())
        assertNull(row(created).getAsString(Events.SYNC_DATA1))
        assertNull(row(created).getAsString(Events._SYNC_ID))
        assertEquals(AndroidCalendarStore.FAILED_CREATE, row(created).getAsString(Events.SYNC_DATA5))
        assertTrue(store().hasLocalChanges())
        assertFalse(store().removeOwnRows())
        assertEquals("local draft", row(created).getAsString(Events.TITLE))
    }

    // P1 regression: a v1 download-only row (no SYNC_DATA3/SYNC_DATA6, no Attendees) edited on the phone while Google's
    // etag also moved must never strip Google's live guests, colour or e-mail reminders on upgrade to two-way.
    @Test fun legacyDownloadOnlyRowUpgradeNeverStripsLiveGuestsOnStaleEtag() {
        val server = GoogleCalendarApi.parseEvent(JSONObject(requireNotNull(event().raw))
            .put("etag", "etag-v2").put("colorId", "7")
            .put("attendees", JSONArray().put(JSONObject().put("email", "alice@example.invalid").put("responseStatus", "accepted")))
            .put("reminders", JSONObject().put("useDefault", false).put("overrides", JSONArray()
                .put(JSONObject().put("method", "popup").put("minutes", 10))
                .put(JSONObject().put("method", "email").put("minutes", 60)))), calendar)
        val id = seed(event()) // writes v3 row first, then downgrade it to a v1 download-only row
        client.update(Events.CONTENT_URI, ContentValues().apply {
            putNull(Events.SYNC_DATA3); putNull(Events.SYNC_DATA6); put(Events.SYNC_DATA2, "etag-v1")
            put(Events.TITLE, "phone title"); put(Events.DIRTY, 1)
        }, "${Events._ID}=?", arrayOf(id.toString()))
        client.delete(Attendees.CONTENT_URI, "${Attendees.EVENT_ID}=?", arrayOf(id.toString()))
        api.remote["event"] = server
        assertNoFailure(sync())
        assertEquals(1, api.patches.size)
        assertFalse(api.patches.single().has("attendees"))
        assertFalse(api.patches.single().has("colorId"))
        assertEquals("phone title", api.remote["event"]!!.title)
        assertEquals(listOf("alice@example.invalid"), api.remote["event"]!!.attendees.map { it.email })
        assertEquals("7", api.remote["event"]!!.colorId)
        assertEquals(listOf(CalendarReminder("email", 60)), api.remote["event"]!!.otherReminders)
    }

    // P1 regression: adding a guest or editing an extended property mid-flight while Google's reply also adds a guest
    // and property must keep Google's additions locally so the next upload does not delete them.
    @Test fun midFlightGuestAndPropertyEditsPreserveGoogleAdditionsAcrossAcknowledgement() {
        val base = GoogleCalendarApi.parseEvent(JSONObject(requireNotNull(event().raw))
            .put("attendees", JSONArray().put(JSONObject().put("email", "a@example.invalid").put("responseStatus", "accepted")))
            .put("extendedProperties", JSONObject().put("shared", JSONObject().put("k1", "v1"))), calendar)
        val id = seed(base)
        title(id, "phone title")
        api.remote["event"] = GoogleCalendarApi.parseEvent(JSONObject(requireNotNull(base.raw))
            .put("etag", "etag-web").put("sequence", 2)
            .put("attendees", JSONArray()
                .put(JSONObject().put("email", "a@example.invalid").put("responseStatus", "accepted"))
                .put(JSONObject().put("email", "c@example.invalid").put("responseStatus", "needsAction")))
            .put("extendedProperties", JSONObject().put("shared", JSONObject().put("k1", "v1").put("k2", "v2"))), calendar)
        api.afterWrite = {
            client.insert(Attendees.CONTENT_URI, ContentValues().apply {
                put(Attendees.EVENT_ID, id); put(Attendees.ATTENDEE_EMAIL, "b@example.invalid")
                put(Attendees.ATTENDEE_STATUS, Attendees.ATTENDEE_STATUS_INVITED)
                put(Attendees.ATTENDEE_RELATIONSHIP, Attendees.RELATIONSHIP_ATTENDEE); put(Attendees.ATTENDEE_TYPE, Attendees.TYPE_REQUIRED)
            })
            client.update(ExtendedProperties.CONTENT_URI, ContentValues().apply { put(ExtendedProperties.VALUE, "v1-phone") },
                "${ExtendedProperties.EVENT_ID}=? AND ${ExtendedProperties.NAME}=?", arrayOf(id.toString(), "shared:k1"))
            edit(id, ContentValues())
        }
        assertNoFailure(sync())
        assertNoFailure(sync())
        assertEquals(setOf("a@example.invalid", "b@example.invalid", "c@example.invalid"),
            api.remote["event"]!!.attendees.map { it.email }.toSet())
        assertEquals(mapOf("k1" to "v1-phone", "k2" to "v2"), api.remote["event"]!!.sharedProperties)
    }

    // P1 regression: Etar writes event URLs as an unprefixed extended property (vnd.android.cursor.item/vnd.ical4android.url).
    // Like Google's adapter (annh.u), unprefixed non-reserved properties upload as private properties and survive sync;
    // reserved local-only properties (like conferenceData) are preserved rather than deleted.
    @Test fun etarUnprefixedUrlUploadsAsPrivatePropertyAndReservedLocalPropertiesSurvive() {
        val urlKey = "vnd.android.cursor.item/vnd.ical4android.url"
        val id = seed(event())
        client.insert(ExtendedProperties.CONTENT_URI, ContentValues().apply {
            put(ExtendedProperties.EVENT_ID, id); put(ExtendedProperties.NAME, urlKey); put(ExtendedProperties.VALUE, "https://example.invalid/1")
        })
        client.insert(ExtendedProperties.CONTENT_URI, ContentValues().apply {
            put(ExtendedProperties.EVENT_ID, id); put(ExtendedProperties.NAME, "conferenceData"); put(ExtendedProperties.VALUE, "{\"local\":true}")
        })
        edit(id, ContentValues())
        assertNoFailure(sync())
        assertEquals("https://example.invalid/1", api.remote["event"]!!.privateProperties[urlKey])
        // Stored back as private:<urlKey> (which Etar reads via URL_NAME_PRIV), and conferenceData stays untouched.
        assertEquals(1, count(ExtendedProperties.CONTENT_URI, "${ExtendedProperties.EVENT_ID}=? AND ${ExtendedProperties.NAME}=? AND ${ExtendedProperties.VALUE}=?",
            id.toString(), "private:$urlKey", "https://example.invalid/1"))
        assertEquals(1, count(ExtendedProperties.CONTENT_URI, "${ExtendedProperties.EVENT_ID}=? AND ${ExtendedProperties.NAME}=?",
            id.toString(), "conferenceData"))
        // Editing the URL in Etar adds a newer unprefixed row beside the private: row; the newer value wins and uploads.
        client.insert(ExtendedProperties.CONTENT_URI, ContentValues().apply {
            put(ExtendedProperties.EVENT_ID, id); put(ExtendedProperties.NAME, urlKey); put(ExtendedProperties.VALUE, "https://example.invalid/2")
        })
        edit(id, ContentValues())
        assertNoFailure(sync())
        assertEquals("https://example.invalid/2", api.remote["event"]!!.privateProperties[urlKey])
        assertEquals(1, count(ExtendedProperties.CONTENT_URI, "${ExtendedProperties.EVENT_ID}=? AND ${ExtendedProperties.NAME}=? AND ${ExtendedProperties.VALUE}=?",
            id.toString(), "private:$urlKey", "https://example.invalid/2"))
    }

    // P1 regression: Etar saves "this event only" as a new event (Events.CONTENT_URI) whose guest rows leave out this account
    // and list every other guest as required, without a response or relationship, and it copies only its unprefixed URL
    // property. Moving that occurrence and renaming it uploads its time and title only: this account's response, the guests'
    // responses, optional/resource types and organizer, and the series' other properties and Meet link stay on Google's copy.
    @Test fun etarThisEventOnlyEditKeepsTheSeriesGuestsResponsesAndProperties() {
        val urlKey = "vnd.android.cursor.item/vnd.ical4android.url"
        val json = JSONObject(requireNotNull(guestEvent().raw)).put("id", "master")
            .put("recurrence", JSONArray().put("RRULE:FREQ=DAILY;COUNT=3"))
            .put("extendedProperties", JSONObject().put("shared", JSONObject().put("team", "green"))
                .put("private", JSONObject().put("note", "keep").put(urlKey, "https://example.invalid/series")))
            .put("hangoutLink", "https://meet.google.com/abc-defg-hij")
        json.getJSONArray("attendees").getJSONObject(0).put("responseStatus", "accepted")
        val base = GoogleCalendarApi.parseEvent(json, calendar)
        val master = seed(base)
        val (occurrence, original) = exception(master, "phone occurrence")
        edit(occurrence, ContentValues().apply {
            put(Events.DTSTART, original.millis + 3_600_000); put(Events.DTEND, original.millis + 7_200_000)
        })
        for (email in listOf("organizer@example.invalid", "guest@example.invalid", "112233@profile.calendar.google.com",
            "room@resource.calendar.google.com")) client.insert(Attendees.CONTENT_URI, ContentValues().apply {
            put(Attendees.EVENT_ID, occurrence); put(Attendees.ATTENDEE_EMAIL, email)
            put(Attendees.ATTENDEE_STATUS, Attendees.ATTENDEE_STATUS_NONE); put(Attendees.ATTENDEE_TYPE, Attendees.TYPE_REQUIRED)
            put(Attendees.ATTENDEE_RELATIONSHIP, Attendees.RELATIONSHIP_ATTENDEE)
        })
        client.insert(ExtendedProperties.CONTENT_URI, ContentValues().apply {
            put(ExtendedProperties.EVENT_ID, occurrence); put(ExtendedProperties.NAME, urlKey)
            put(ExtendedProperties.VALUE, "https://example.invalid/series")
        })
        api.occurrence = instance(base, original)
        assertNoFailure(sync())
        assertEquals(setOf("summary", "start", "end", "sequence"), keys(api.patches.single()))
        val google = api.remote["master_occurrence"]!!
        assertEquals("phone occurrence", google.title)
        assertEquals(original.millis + 3_600_000, google.start!!.millis)
        assertEquals(5, google.attendees.size)
        assertEquals("accepted", google.attendees.single { it.self }.responseStatus)
        val guest = google.attendees.single { it.email == "guest@example.invalid" }
        assertEquals("tentative", guest.responseStatus); assertTrue(guest.optional)
        assertEquals("declined", google.attendees.single { it.id == "112233" }.responseStatus)
        assertTrue(google.attendees.single { it.email == "room@resource.calendar.google.com" }.resource)
        assertTrue(google.attendees.single { it.email == "organizer@example.invalid" }.organizer)
        assertEquals(mapOf("team" to "green"), google.sharedProperties)
        assertEquals(mapOf("note" to "keep", urlKey to "https://example.invalid/series"), google.privateProperties)
        assertEquals("https://meet.google.com/abc-defg-hij", google.hangoutLink)
        // The occurrence holds Google's copy now, this account's entry and response included; nothing is left to send.
        assertEquals(0, row(occurrence).getAsInteger(Events.DIRTY).toInt())
        assertEquals(Attendees.ATTENDEE_STATUS_ACCEPTED, row(occurrence).getAsInteger(Events.SELF_ATTENDEE_STATUS).toInt())
        assertNoFailure(sync())
        assertEquals(1, api.patches.size)
    }
    // An occurrence the owner changes with guest rows of its own: a guest it leaves out is removed, a new one added, a real
    // response taken; the others keep the series' values.
    @Test fun aNewOccurrenceWithItsOwnGuestRowsChangesOnlyWhatTheyChange() {
        val json = JSONObject(requireNotNull(guestEvent().raw)).put("id", "master").put("recurrence", JSONArray().put("RRULE:FREQ=DAILY;COUNT=3"))
        val base = GoogleCalendarApi.parseEvent(json, calendar)
        val master = seed(base)
        val (occurrence, original) = exception(master, "phone occurrence")
        fun guest(email: String, status: Int) = client.insert(Attendees.CONTENT_URI, ContentValues().apply {
            put(Attendees.EVENT_ID, occurrence); put(Attendees.ATTENDEE_EMAIL, email); put(Attendees.ATTENDEE_STATUS, status)
            put(Attendees.ATTENDEE_TYPE, Attendees.TYPE_REQUIRED); put(Attendees.ATTENDEE_RELATIONSHIP, Attendees.RELATIONSHIP_ATTENDEE)
        })
        guest("organizer@example.invalid", Attendees.ATTENDEE_STATUS_NONE)
        guest("guest@example.invalid", Attendees.ATTENDEE_STATUS_DECLINED)
        guest("room@resource.calendar.google.com", Attendees.ATTENDEE_STATUS_NONE)
        guest("new@example.invalid", Attendees.ATTENDEE_STATUS_NONE)
        api.occurrence = instance(base, original)
        assertNoFailure(sync())
        assertEquals(setOf("summary", "attendees", "sequence"), keys(api.patches.single()))
        val google = api.remote["master_occurrence"]!!
        assertEquals(setOf("Owner.Alias@example.invalid", "organizer@example.invalid", "guest@example.invalid",
            "room@resource.calendar.google.com", "new@example.invalid"), google.attendees.map { it.email }.toSet())
        assertEquals("needsAction", google.attendees.single { it.self }.responseStatus)
        assertEquals("declined", google.attendees.single { it.email == "guest@example.invalid" }.responseStatus)
        assertTrue(google.attendees.single { it.email == "guest@example.invalid" }.optional)
        assertEquals("accepted", google.attendees.single { it.email == "organizer@example.invalid" }.responseStatus)
        assertNull(google.attendees.firstOrNull { it.id == "112233" })
    }
    // A Google event download-only v1 stored (CalendarProvider gave it the account as organizer: v1 named none), edited on the
    // phone while Google's etag stayed: it hydrates and its title uploads, not dropped as an unsupported organizer edit.
    @Test fun aLegacyV1RowWithTheAccountAsOrganizerHydratesAndUploads() {
        val id = seed(event())
        client.update(Events.CONTENT_URI, ContentValues().apply {
            putNull(Events.SYNC_DATA3); putNull(Events.SYNC_DATA6); putNull(Events.EVENT_END_TIMEZONE)
            put(Events.ORGANIZER, account.name); put(Events.TITLE, "phone title"); put(Events.DIRTY, 1)
        }, "${Events._ID}=?", arrayOf(id.toString()))
        val report = sync()
        assertNoFailure(report)
        assertEquals(0, report.failedUploads)
        assertEquals(setOf("summary", "sequence"), keys(api.patches.single()))
        assertEquals("phone title", api.remote["event"]!!.title)
        assertEquals(0, row(id).getAsInteger(Events.DIRTY).toInt())
        assertNoFailure(sync())
        assertEquals(1, api.patches.size)
    }
    // A calendar this account may only read (a holiday or shared calendar, or access withdrawn since): a phone edit Google would
    // refuse takes Google's copy back instead of waiting for ever, and nothing is sent. A transfer hold leaves it as it is.
    @Test fun aChangeInAReadOnlyCalendarTakesGooglesCopyExceptDuringATransferHold() {
        val id = seed(event())
        api.calendarList = listOf(calendar.copy(accessRole = "reader"))
        title(id, "phone edit")
        api.remote["event"] = event(title = "web edit", sequence = 2, etag = "web-etag")
        prefs.beginMigration()
        val held = sync()
        assertNoFailure(held)
        assertEquals("phone edit", row(id).getAsString(Events.TITLE))
        assertEquals(1, row(id).getAsInteger(Events.DIRTY).toInt())
        prefs.ownerResumeUploads()
        val report = sync()
        assertNoFailure(report)
        assertEquals(0, report.conflicts)
        assertTrue(api.patches.isEmpty()); assertEquals(0, api.creates); assertTrue(api.deletes.isEmpty())
        assertEquals("web edit", row(id).getAsString(Events.TITLE))
        assertEquals(0, row(id).getAsInteger(Events.DIRTY).toInt())
        assertFalse(store().hasLocalChanges())
        assertEquals(0, sync().conflicts)
        // Google's later change and deletion now reach a row the phone changed again, as in download only.
        title(id, "second phone edit")
        api.remote.clear()
        val gone = sync()
        assertNoFailure(gone)
        assertEquals(0, gone.conflicts)
        assertEquals(0, count(Events.CONTENT_URI, "${Events._ID}=?", id.toString()))
    }

    // Zero-length timed events (DTEND == DTSTART) upload cleanly; zero-length all-day events stay unsupported.
    @Test fun zeroLengthTimedEventUploadsWhileZeroLengthAllDayStaysUnsupported() {
        val calId = row(seed(event())).getAsLong(Events.CALENDAR_ID)
        val at = event().start!!.millis
        val timedId = ContentUris.parseId(requireNotNull(client.insert(Events.CONTENT_URI, ContentValues().apply {
            put(Events.CALENDAR_ID, calId); put(Events.TITLE, "Instant ping"); put(Events.DTSTART, at)
            put(Events.DTEND, at); put(Events.EVENT_TIMEZONE, "UTC"); put(Events.DIRTY, 1)
        })))
        val day = 1_760_054_400_000L
        val allDayId = ContentUris.parseId(requireNotNull(client.insert(Events.CONTENT_URI, ContentValues().apply {
            put(Events.CALENDAR_ID, calId); put(Events.TITLE, "Bad all-day"); put(Events.DTSTART, day)
            put(Events.DTEND, day); put(Events.ALL_DAY, 1); put(Events.EVENT_TIMEZONE, "UTC"); put(Events.DIRTY, 1)
        })))
        val report = sync()
        assertNoFailure(report)
        assertEquals(1, report.uploaded); assertEquals(1, report.failedUploads)
        assertEquals(1, api.creates)
        val createdId = row(timedId).getAsString(Events._SYNC_ID)
        assertNotNull(createdId)
        assertEquals(at, api.remote[createdId]!!.end!!.millis)
        assertEquals(0, row(timedId).getAsInteger(Events.DIRTY).toInt())
        assertNull(row(allDayId).getAsString(Events._SYNC_ID))
        assertEquals(0, row(allDayId).getAsInteger(Events.DIRTY).toInt())
    }

    // Etar "this event only" omits guest-policy columns, so CalendarProvider2 fills provider defaults (1, 0, 1) even on a
    // series where guestsCanModify = true. The occurrence still uploads; explicit non-default guest-policy edits do not.
    @Test fun etarOccurrenceWithProviderGuestDefaultsUploadsForGuestsCanModifySeries() {
        val json = JSONObject(requireNotNull(event("master").raw))
            .put("recurrence", JSONArray().put("RRULE:FREQ=DAILY;COUNT=3"))
            .put("guestsCanModify", true)
        val base = GoogleCalendarApi.parseEvent(json, calendar)
        val master = seed(base)
        val (occurrence, original) = exception(master, "moved occurrence")
        // CalendarProvider2 default on insert when Etar omits GUESTS_CAN_MODIFY is 0 (not the series' 1).
        client.update(Events.CONTENT_URI, ContentValues().apply { put(Events.GUESTS_CAN_MODIFY, 0) },
            "${Events._ID}=?", arrayOf(occurrence.toString()))
        api.occurrence = instance(base, original)
        val report = sync()
        assertNoFailure(report)
        assertEquals(1, report.uploaded); assertEquals(0, report.failedUploads)
        assertEquals("moved occurrence", api.remote["master_occurrence"]!!.title)
        assertEquals(0, row(occurrence).getAsInteger(Events.DIRTY).toInt())
    }

    // Mid-flight e-mail-only edit on an event that inherited calendar default reminders must preserve Google's concurrent
    // popup reminder edit across acknowledgement and the follow-up upload.
    @Test fun midFlightEmailOnlyEditFromDefaultsPreservesGooglesConcurrentPopups() {
        val base = GoogleCalendarApi.parseEvent(JSONObject(requireNotNull(event().raw))
            .put("reminders", JSONObject().put("useDefault", true)), calendar)
        val id = seed(base)
        title(id, "phone title")
        api.remote["event"] = GoogleCalendarApi.parseEvent(JSONObject(requireNotNull(base.raw))
            .put("etag", "etag-web").put("sequence", 2)
            .put("reminders", JSONObject().put("useDefault", false).put("overrides", JSONArray()
                .put(JSONObject().put("method", "popup").put("minutes", 30)))), calendar)
        api.afterWrite = {
            client.insert(Reminders.CONTENT_URI, ContentValues().apply {
                put(Reminders.EVENT_ID, id); put(Reminders.METHOD, Reminders.METHOD_EMAIL); put(Reminders.MINUTES, 60)
            })
            edit(id, ContentValues().apply { put(Events.HAS_ALARM, 1) })
        }
        assertNoFailure(sync())
        assertNoFailure(sync())
        val finalEvent = api.remote["event"]!!
        assertFalse(finalEvent.useDefaultReminders)
        assertEquals(listOf(30), finalEvent.reminders)
        assertEquals(listOf(CalendarReminder(CalendarReminder.EMAIL, 60)), finalEvent.otherReminders)
    }

    // Hand-back replacing Google Calendar's copy requests full history (timeMin = null) so events older than a year
    // still in Google are downloaded into ours before Google's old calendar is deleted.
    @Test fun handBackFetchesFullHistorySoOlderEventsSurviveCopyRemoval() {
        val oldStart = EventTime(1_577_836_800_000L, false, "UTC") // 2020-01-01
        val oldEnd = EventTime(1_577_840_400_000L, false, "UTC")
        val oldEvent = GoogleCalendarApi.parseEvent(JSONObject()
            .put("id", "old-event").put("etag", "old-etag").put("summary", "2020 event")
            .put("start", GoogleCalendarApi.timeJson(oldStart))
            .put("end", GoogleCalendarApi.timeJson(oldEnd)), calendar)
        api.remote["old-event"] = oldEvent
        api.remote["event"] = event()
        api.enforceTimeMin = true
        val google = foreignCalendar("chosen")
        foreignEvent(google, "old-event", dirty = false)
        foreignEvent(google, "event", dirty = false)
        prefs.rebuild = true
        assertNoFailure(sync())
        assertFalse(prefs.rebuild)
        assertEquals(listOf<Long?>(null), api.timeMins)
        assertEquals(0, count(Calendars.CONTENT_URI, "${Calendars._ID}=?", google.toString()))
        val ourCal = calendarRow(calendar.id).getAsLong(Calendars._ID)
        assertEquals(1, count(Events.CONTENT_URI, "${Events.CALENDAR_ID}=? AND ${Events._SYNC_ID}=?", ourCal.toString(), "old-event"))
        assertEquals(1, count(Events.CONTENT_URI, "${Events.CALENDAR_ID}=? AND ${Events._SYNC_ID}=?", ourCal.toString(), "event"))
    }
}

/** Only the columns used by the production adapter; models CalendarProvider2's joined Attendees query and
 * SELF_ATTENDEE_STATUS triggers so host tests catch real provider SQLite/row traps. */
class CalendarSqlFixtureProvider : ContentProvider() {
    lateinit var database: SQLiteDatabase
    var beforeBatch: (() -> Unit)? = null
    override fun onCreate(): Boolean {
        database = SQLiteDatabase.create(null)
        fun table(name: String, columns: Collection<String>, defaults: Map<String, String> = emptyMap()) {
            val definitions = columns.distinct().joinToString(",") { column ->
                if (column == "_id") "_id INTEGER PRIMARY KEY AUTOINCREMENT"
                else "\"$column\" " + (defaults[column] ?: "TEXT")
            }
            database.execSQL("CREATE TABLE $name ($definitions)")
        }
        table("calendars", listOf(Calendars._ID, Calendars.ACCOUNT_NAME, Calendars.ACCOUNT_TYPE, Calendars._SYNC_ID,
            Calendars.CAL_SYNC1, Calendars.CAL_SYNC2, Calendars.CAL_SYNC3, Calendars.CAL_SYNC4, Calendars.CAL_SYNC5,
            Calendars.CAL_SYNC6, Calendars.CAL_SYNC7, Calendars.CAL_SYNC8, Calendars.CAL_SYNC9, Calendars.CAL_SYNC10,
            Calendars.NAME, Calendars.CALENDAR_DISPLAY_NAME, Calendars.CALENDAR_TIME_ZONE, Calendars.OWNER_ACCOUNT,
            Calendars.CALENDAR_COLOR, Calendars.CALENDAR_COLOR_KEY, Calendars.CALENDAR_ACCESS_LEVEL, Calendars.MAX_REMINDERS,
            Calendars.ALLOWED_REMINDERS, Calendars.ALLOWED_AVAILABILITY, Calendars.ALLOWED_ATTENDEE_TYPES, Calendars.IS_PRIMARY,
            Calendars.CAN_PARTIALLY_UPDATE, Calendars.DIRTY, Calendars.VISIBLE, Calendars.SYNC_EVENTS),
            mapOf(Calendars.CALENDAR_COLOR to "INTEGER", Calendars.CALENDAR_ACCESS_LEVEL to "INTEGER", Calendars.MAX_REMINDERS to "INTEGER",
                Calendars.IS_PRIMARY to "INTEGER", Calendars.CAN_PARTIALLY_UPDATE to "INTEGER", Calendars.VISIBLE to "INTEGER",
                Calendars.SYNC_EVENTS to "INTEGER"))
        val zero = "INTEGER NOT NULL DEFAULT 0"
        val one = "INTEGER NOT NULL DEFAULT 1"
        table("events", listOf(Events._ID, Events.CALENDAR_ID, Events._SYNC_ID, Events.SYNC_DATA1, Events.SYNC_DATA2,
            Events.SYNC_DATA3, Events.SYNC_DATA4, Events.SYNC_DATA5, Events.SYNC_DATA6, Events.SYNC_DATA7,
            Events.SYNC_DATA8, Events.SYNC_DATA9, Events.SYNC_DATA10, Events.TITLE, Events.DESCRIPTION,
            Events.EVENT_LOCATION, Events.DTSTART, Events.DTEND, Events.DURATION, Events.EVENT_TIMEZONE,
            Events.EVENT_END_TIMEZONE, Events.ALL_DAY, Events.STATUS, Events.DIRTY, Events.DELETED, Events.HAS_ALARM,
            Events.ORIGINAL_ID, Events.ORIGINAL_SYNC_ID, Events.ORIGINAL_INSTANCE_TIME, Events.ORIGINAL_ALL_DAY,
            Events.RRULE, Events.RDATE, Events.EXRULE, Events.EXDATE, Events.ACCESS_LEVEL, Events.AVAILABILITY,
            Events.ORGANIZER, Events.GUESTS_CAN_INVITE_OTHERS, Events.GUESTS_CAN_MODIFY, Events.GUESTS_CAN_SEE_GUESTS,
            Events.EVENT_COLOR, Events.EVENT_COLOR_KEY, Events.HAS_ATTENDEE_DATA, Events.SELF_ATTENDEE_STATUS,
            Events.HAS_EXTENDED_PROPERTIES, Events.LAST_DATE),
            mapOf(Events.CALENDAR_ID to "INTEGER", Events.DTSTART to "INTEGER", Events.DTEND to "INTEGER", Events.LAST_DATE to "INTEGER",
                Events.EVENT_COLOR to "INTEGER", Events.HAS_ATTENDEE_DATA to zero, Events.SELF_ATTENDEE_STATUS to zero,
                Events.HAS_EXTENDED_PROPERTIES to zero,
                Events.ORIGINAL_ID to "INTEGER", Events.ORIGINAL_INSTANCE_TIME to "INTEGER", Events.ORIGINAL_ALL_DAY to "INTEGER",
                Events.ALL_DAY to zero, Events.DIRTY to zero, Events.DELETED to zero, Events.HAS_ALARM to zero,
                Events.ACCESS_LEVEL to zero, Events.AVAILABILITY to zero, Events.GUESTS_CAN_MODIFY to zero,
                Events.GUESTS_CAN_INVITE_OTHERS to one, Events.GUESTS_CAN_SEE_GUESTS to one, Events.STATUS to one))
        table("reminders", listOf(Reminders._ID, Reminders.EVENT_ID, Reminders.MINUTES, Reminders.METHOD),
            mapOf(Reminders.EVENT_ID to "INTEGER", Reminders.MINUTES to "INTEGER", Reminders.METHOD to "INTEGER"))
        table("attendees", listOf(Attendees._ID, Attendees.EVENT_ID, Attendees.ATTENDEE_NAME, Attendees.ATTENDEE_EMAIL,
            Attendees.ATTENDEE_STATUS, Attendees.ATTENDEE_RELATIONSHIP, Attendees.ATTENDEE_TYPE, Attendees.ATTENDEE_IDENTITY,
            Attendees.ATTENDEE_ID_NAMESPACE),
            mapOf(Attendees.EVENT_ID to "INTEGER", Attendees.ATTENDEE_STATUS to "INTEGER", Attendees.ATTENDEE_RELATIONSHIP to "INTEGER",
                Attendees.ATTENDEE_TYPE to "INTEGER"))
        table("extendedproperties", listOf(ExtendedProperties._ID, ExtendedProperties.EVENT_ID, ExtendedProperties.NAME,
            ExtendedProperties.VALUE), mapOf(ExtendedProperties.EVENT_ID to "INTEGER"))
        table("colors", listOf(Colors._ID, Colors.ACCOUNT_NAME, Colors.ACCOUNT_TYPE, Colors.COLOR_TYPE, Colors.COLOR_KEY, Colors.COLOR),
            mapOf(Colors.COLOR_TYPE to "INTEGER", Colors.COLOR to "INTEGER"))
        table("syncstate", listOf("_id", "account_name", "account_type", "data"))
        return true
    }
    private fun table(uri: Uri) = uri.pathSegments.first().also {
        require(it in setOf("calendars", "events", "reminders", "attendees", "extendedproperties", "colors", "syncstate"))
    }
    private fun itemId(uri: Uri): String? = uri.pathSegments.getOrNull(1)?.also { it.toLong() }
    private fun withItem(table: String, uri: Uri, selection: String?, args: Array<out String>?): Pair<String?, Array<out String>?> {
        val id = itemId(uri) ?: return selection to args
        val clause = if (selection.isNullOrBlank()) "$table._id=?" else "$table._id=? AND ($selection)"
        return clause to (arrayOf(id) + (args ?: emptyArray()))
    }
    /** CalendarProvider's verifyColorExists: a colour key must name a row of the Colors table for the calendar's account. */
    private fun checkColor(table: String, values: ContentValues?, selection: String?, args: Array<out String>?) {
        val key = values?.getAsString(if (table == "events") Events.EVENT_COLOR_KEY else Calendars.CALENDAR_COLOR_KEY)
        if (values == null || key.isNullOrEmpty() || table !in setOf("events", "calendars")) return
        val account = if (table == "calendars") values.getAsString(Calendars.ACCOUNT_NAME) ?: database.query("calendars",
            arrayOf(Calendars.ACCOUNT_NAME), selection, args, null, null, null).use { if (it.moveToFirst()) it.getString(0) else null }
        else {
            val calendar = values.getAsLong(Events.CALENDAR_ID) ?: database.query("events", arrayOf(Events.CALENDAR_ID), selection, args,
                null, null, null).use { if (it.moveToFirst()) it.getLong(0) else null }
            database.query("calendars", arrayOf(Calendars.ACCOUNT_NAME), "_id=?", arrayOf(calendar.toString()), null, null, null)
                .use { if (it.moveToFirst()) it.getString(0) else null }
        }
        val type = if (table == "events") Colors.TYPE_EVENT else Colors.TYPE_CALENDAR
        val found = database.query("colors", arrayOf(Colors._ID), "${Colors.ACCOUNT_NAME}=? AND ${Colors.COLOR_TYPE}=? AND ${Colors.COLOR_KEY}=?",
            arrayOf(account, type.toString(), key), null, null, null).use { it.count }
        require(found > 0) { "Color key $key not in the Colors table" }
    }
    private fun ownerOf(calendarId: Long?): String? = calendarId?.let {
        database.query("calendars", arrayOf(Calendars.OWNER_ACCOUNT), "_id=?", arrayOf(it.toString()), null, null, null)
            .use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor {
        val name = table(uri)
        val (where, whereArgs) = withItem(name, uri, selection, args)
        // CalendarProvider2 joins Attendees with Events and Calendars, so unqualified WHERE _id=? is rejected by SQLite.
        if (name == "attendees") {
            val cols = projection?.map { if (it == "_id") "attendees._id AS _id" else it }?.toTypedArray()
            return database.query("attendees JOIN events ON attendees.event_id=events._id JOIN calendars ON events.calendar_id=calendars._id",
                cols, where, whereArgs, null, null, order)
        }
        return database.query(name, projection, where, whereArgs, null, null, order)
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri {
        val name = table(uri)
        checkColor(name, values, null, null)
        val id = database.insertOrThrow(name, null, values)
        if (name == "events" && values != null && values.containsKey(Events.SELF_ATTENDEE_STATUS)) {
            // CalendarProvider2.java:2477 auto-inserts a self-attendee row whenever Events.SELF_ATTENDEE_STATUS is given on insert.
            val owner = ownerOf(values.getAsLong(Events.CALENDAR_ID))
            if (!owner.isNullOrBlank()) database.insertOrThrow("attendees", null, ContentValues().apply {
                put(Attendees.EVENT_ID, id); put(Attendees.ATTENDEE_EMAIL, owner)
                put(Attendees.ATTENDEE_STATUS, values.getAsInteger(Events.SELF_ATTENDEE_STATUS) ?: Attendees.ATTENDEE_STATUS_NONE)
                put(Attendees.ATTENDEE_RELATIONSHIP, Attendees.RELATIONSHIP_ATTENDEE); put(Attendees.ATTENDEE_TYPE, Attendees.TYPE_NONE)
            })
        } else if (name == "attendees" && values != null) {
            val eventId = values.getAsLong(Attendees.EVENT_ID)
            val email = values.getAsString(Attendees.ATTENDEE_EMAIL)
            val status = values.getAsInteger(Attendees.ATTENDEE_STATUS)
            if (eventId != null && !email.isNullOrBlank() && status != null) {
                val calId = database.query("events", arrayOf(Events.CALENDAR_ID), "_id=?", arrayOf(eventId.toString()), null, null, null)
                    .use { if (it.moveToFirst()) it.getLong(0) else null }
                if (email.equals(ownerOf(calId), ignoreCase = true)) {
                    database.update("events", ContentValues().apply { put(Events.SELF_ATTENDEE_STATUS, status) },
                        "_id=?", arrayOf(eventId.toString()))
                }
            }
        }
        return ContentUris.withAppendedId(uri, id)
    }
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int {
        val name = table(uri)
        val (where, whereArgs) = withItem(name, uri, selection, args)
        // CalendarProvider2.handleUpdateEvents, for every caller, sync adapters included.
        if (name == "events" && values != null && values.containsKey(Events.SELF_ATTENDEE_STATUS))
            throw IllegalArgumentException("Updating selfAttendeeStatus in Events table is not allowed.")
        checkColor(name, values, where, whereArgs)
        val events = if (name == "attendees") attendeeEvents(where, whereArgs) else emptySet()
        return database.update(name, values, where, whereArgs).also { selfStatus(events) }
    }
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int {
        val name = table(uri)
        val (where, whereArgs) = withItem(name, uri, selection, args)
        val events = if (name == "attendees") attendeeEvents(where, whereArgs) else emptySet()
        return database.delete(name, where, whereArgs).also { selfStatus(events) }
    }
    private fun attendeeEvents(where: String?, args: Array<out String>?): Set<Long> =
        database.query("attendees", arrayOf(Attendees.EVENT_ID), where, args, null, null, null)
            .use { buildSet { while (it.moveToNext()) add(it.getLong(0)) } }
    /** CalendarProvider2 keeps an event's selfAttendeeStatus from the guest row of its calendar's owner account (case
     * insensitive here); without one it is NONE. */
    private fun selfStatus(events: Set<Long>) {
        for (event in events) {
            val calendar = database.query("events", arrayOf(Events.CALENDAR_ID), "_id=?", arrayOf(event.toString()), null, null, null)
                .use { if (it.moveToFirst()) it.getLong(0) else null } ?: continue
            val owner = ownerOf(calendar)
            val status = database.query("attendees", arrayOf(Attendees.ATTENDEE_EMAIL, Attendees.ATTENDEE_STATUS), "${Attendees.EVENT_ID}=?",
                arrayOf(event.toString()), null, null, "_id ASC").use { c ->
                var found: Int? = null
                while (found == null && c.moveToNext()) if (owner != null && c.getString(0).equals(owner, ignoreCase = true) && !c.isNull(1)) found = c.getInt(1)
                found
            } ?: Attendees.ATTENDEE_STATUS_NONE
            database.update("events", ContentValues().apply { put(Events.SELF_ATTENDEE_STATUS, status) }, "_id=?", arrayOf(event.toString()))
        }
    }
    override fun getType(uri: Uri): String? = null
    override fun applyBatch(operations: ArrayList<ContentProviderOperation>): Array<ContentProviderResult> {
        beforeBatch.also { beforeBatch = null }?.invoke()
        database.beginTransaction()
        try { return super.applyBatch(operations).also { database.setTransactionSuccessful() } }
        finally { database.endTransaction() }
    }
}
