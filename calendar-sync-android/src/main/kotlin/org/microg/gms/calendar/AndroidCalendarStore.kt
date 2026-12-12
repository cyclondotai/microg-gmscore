/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.calendar

import android.accounts.Account
import android.content.ContentProviderClient
import android.content.ContentProviderOperation
import android.content.ContentUris
import android.content.ContentValues
import android.provider.CalendarContract.Attendees
import android.database.DatabaseUtils
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import android.net.Uri
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Colors
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.ExtendedProperties
import android.provider.CalendarContract.Reminders
import org.microg.gms.calendar.sync.*

/** Only rows carrying our marker AND the intended account/calendar are eligible for updates/deletion. */
class AndroidCalendarStore(private val provider: ContentProviderClient, private val account: Account,
    private val prefs: CalendarSyncPreferences) : CalendarStore {
    private fun sync(uri: Uri) = uri.buildUpon().appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
        .appendQueryParameter(Calendars.ACCOUNT_NAME, account.name).appendQueryParameter(Calendars.ACCOUNT_TYPE, account.type).build()
    private val calendars = mutableMapOf<String, Long>()
    private fun calendarSelection() = "${Calendars.ACCOUNT_NAME}=? AND ${Calendars.ACCOUNT_TYPE}=? AND ${Calendars._SYNC_ID}=? AND ${Calendars.CAL_SYNC1}=?"
    private fun calendarArgs(calendar: String) = arrayOf(account.name, account.type, calendar, MARKER)
    override fun shouldSync(calendar: RemoteCalendar): Boolean = requireNotNull(provider.query(sync(Calendars.CONTENT_URI),
        arrayOf(Calendars.SYNC_EVENTS, Calendars.CAL_SYNC2, Calendars.CAL_SYNC6), calendarSelection(), calendarArgs(calendar.id), null)).use {
        if (!it.moveToFirst()) true
        else if (it.getString(1) == "removed") it.isNull(2) || it.getInt(2) != 0
        else it.getInt(0) != 0
    }
    // A checkpoint describes these provider rows. Losing the calendar row must also lose
    // its token, so cleared storage or a re-added account receives a complete snapshot. A checkpoint of an earlier store
    // version (one that wrote fewer fields: no guests, colours, tentative status, e-mail/alarm reminders or extended
    // properties before "two-way-v3") is dropped once, in either mode, so every stored event downloads them.
    override fun checkpoint(calendar: String): String? = requireNotNull(provider.query(sync(Calendars.CONTENT_URI),
        arrayOf(Calendars.CAL_SYNC4, Calendars.CAL_SYNC5), calendarSelection(), calendarArgs(calendar), null)).use {
        if (!it.moveToFirst() || it.getString(1) != BASELINE_VERSION) null
        else it.getString(0)?.takeIf(String::isNotBlank)
    }
    override fun checkpoint(calendar: String, value: String) {
        check(prefs.mayWrite)
        check(provider.update(sync(Calendars.CONTENT_URI), ContentValues().apply {
            put(Calendars.CAL_SYNC4, value)
            put(Calendars.CAL_SYNC5, BASELINE_VERSION)
        },
            calendarSelection(), calendarArgs(calendar)) == 1)
    }
    private data class RemovedCalendar(val id: Long, val remote: String, val visible: Int, val syncing: Int)
    override fun reconcileCalendars(present: Set<String>) {
        check(prefs.mayWrite)
        val rows = requireNotNull(provider.query(sync(Calendars.CONTENT_URI), arrayOf(Calendars._ID, Calendars._SYNC_ID, Calendars.VISIBLE, Calendars.SYNC_EVENTS),
            "${Calendars.ACCOUNT_NAME}=? AND ${Calendars.ACCOUNT_TYPE}=? AND ${Calendars.CAL_SYNC1}=? AND (${Calendars.CAL_SYNC2} IS NULL OR ${Calendars.CAL_SYNC2} != ?)",
            arrayOf(account.name, account.type, MARKER, "removed"), null)).use { c ->
                buildList<RemovedCalendar> { while(c.moveToNext()) add(RemovedCalendar(c.getLong(0),c.getString(1),c.getInt(2),c.getInt(3))) }
            }
        for ((id,remote,visible,syncing) in rows.filter { it.remote !in present }) {
            check(prefs.mayWrite)
            // Retain all event rows, including local/unowned ones. Hide only our removed remote calendar.
            provider.update(sync(Calendars.CONTENT_URI),ContentValues().apply {
                put(Calendars.VISIBLE,0); put(Calendars.SYNC_EVENTS,0)
                put(Calendars.CAL_SYNC2,"removed"); put(Calendars.CAL_SYNC3,visible); put(Calendars.CAL_SYNC6,syncing)
            },"${Calendars.ACCOUNT_NAME}=? AND ${Calendars.ACCOUNT_TYPE}=? AND ${Calendars.CAL_SYNC1}=? AND ${Calendars._ID}=?",
                arrayOf(account.name,account.type,MARKER,id.toString()))
        }
    }
    override fun calendar(calendar: RemoteCalendar) {
        check(prefs.mayWrite)
        seedColors()
        val selection = calendarSelection()
        val args = calendarArgs(calendar.id)
        var restoreVisibility: Int? = null
        var restoreSyncing: Int? = null
        val id = requireNotNull(provider.query(sync(Calendars.CONTENT_URI), arrayOf(Calendars._ID,Calendars.CAL_SYNC2,Calendars.CAL_SYNC3,Calendars.CAL_SYNC6), selection, args, null)).use {
            if (it.moveToFirst()) {
                if (it.getString(1) == "removed") {
                    restoreVisibility = it.getInt(2)
                    restoreSyncing = if (it.isNull(3)) 1 else it.getInt(3)
                }
                it.getLong(0)
            } else null
        }
        val values = ContentValues().apply {
            put(Calendars.ACCOUNT_NAME, account.name); put(Calendars.ACCOUNT_TYPE, account.type)
            put(Calendars._SYNC_ID, calendar.id); put(Calendars.CAL_SYNC1, MARKER)
            put(Calendars.NAME, calendar.id); put(Calendars.CALENDAR_DISPLAY_NAME, calendar.title)
            // As Google's adapter (anlu.f): the owner account is the calendar's own id, which is also how CalendarProvider
            // finds this account's guest entry (selfAttendeeStatus) and how apps tell the primary calendar.
            put(Calendars.CALENDAR_TIME_ZONE, calendar.zone); put(Calendars.OWNER_ACCOUNT, calendar.id)
            put(Calendars.IS_PRIMARY, if (calendar.primary) 1 else 0)
            put(Calendars.CALENDAR_COLOR, GoogleCalendarColors.argb(calendar.color)
                ?: runCatching { android.graphics.Color.parseColor(calendar.color) }.getOrDefault(0xff64748b.toInt()))
            // Seeded by [seedColors] first: CalendarProvider refuses a key that is not in the account's Colors table.
            put(Calendars.CALENDAR_COLOR_KEY, GoogleCalendarColors.calendarColorKey(calendar))
            put(Calendars.CALENDAR_ACCESS_LEVEL, accessLevel(calendar))
            // What Google's adapter offers apps (anme.z, anmv): popup/e-mail/alarm reminders (SMS is gone), busy/free, and
            // required/optional/resource guests. No partial updates: with them CalendarProvider keeps a hidden copy of every
            // event an app edits or deletes (lastSynced=1, without our marker) that a sync adapter's delete leaves behind and
            // that then blocks its series for good. Our rows keep their whole synced copy themselves (SYNC_DATA3).
            put(Calendars.CAN_PARTIALLY_UPDATE, 0)
            put(Calendars.MAX_REMINDERS, 5)
            put(Calendars.ALLOWED_REMINDERS, "0,1,2,4")
            put(Calendars.ALLOWED_AVAILABILITY, "0,1")
            put(Calendars.ALLOWED_ATTENDEE_TYPES, "0,1,2")
            put(Calendars.DIRTY, 0)
            // New here: the owner's choice from before a hand-over to Google Calendar's adapter, else Google's flags (CYC-2073).
            if (id == null) (prefs.takeCalendarChoice(calendar.id) ?: (if (calendar.syncByDefault) 1 else 0).let { it to it })
                .let { (visible, syncing) -> put(Calendars.VISIBLE, visible); put(Calendars.SYNC_EVENTS, syncing) }
            restoreVisibility?.let { put(Calendars.VISIBLE,it); putNull(Calendars.CAL_SYNC2); putNull(Calendars.CAL_SYNC3) }
            restoreSyncing?.let { put(Calendars.SYNC_EVENTS,it); putNull(Calendars.CAL_SYNC6) }
        }
        if (id == null) prefs.markOwnRows()
        calendars[calendar.id] = if (id == null) ContentUris.parseId(requireNotNull(provider.insert(sync(Calendars.CONTENT_URI), values)))
            else { check(provider.update(sync(Calendars.CONTENT_URI), values, selection, args) == 1); id }
    }
    /** Google's adapter's levels (anlu.e); download only stores writable calendars read-only, since nothing is uploaded. */
    private fun accessLevel(calendar: RemoteCalendar) = when (calendar.accessRole) {
        "owner" -> if (prefs.twoWay) Calendars.CAL_ACCESS_OWNER else Calendars.CAL_ACCESS_READ
        "writer" -> if (prefs.twoWay) Calendars.CAL_ACCESS_EDITOR else Calendars.CAL_ACCESS_READ
        "freeBusyReader" -> Calendars.CAL_ACCESS_FREEBUSY
        else -> Calendars.CAL_ACCESS_READ
    }
    private var colorsSeeded = false
    /**
     * Google's colour palettes in CalendarContract.Colors for this account, as Google's adapter keeps them (anme.H/anme.v):
     * calendar colours as TYPE_CALENDAR, event colours as TYPE_EVENT. Once per store; a missing entry is added and a changed
     * one corrected, so nothing is written when the table already holds them.
     */
    private fun seedColors() {
        if (colorsSeeded) return
        check(prefs.mayWrite)
        for ((type, palette) in listOf(Colors.TYPE_CALENDAR to GoogleCalendarColors.calendar, Colors.TYPE_EVENT to GoogleCalendarColors.event)) {
            val selection = "${Colors.ACCOUNT_NAME}=? AND ${Colors.ACCOUNT_TYPE}=? AND ${Colors.COLOR_TYPE}=?"
            val args = arrayOf(account.name, account.type, type.toString())
            val stored = requireNotNull(provider.query(sync(Colors.CONTENT_URI), arrayOf(Colors.COLOR_KEY, Colors.COLOR), selection, args, null)).use { c ->
                buildMap { while (c.moveToNext()) put(c.getString(0), if (c.isNull(1)) null else c.getInt(1)) }
            }
            val operations = arrayListOf<ContentProviderOperation>()
            for ((key, color) in palette) when {
                key !in stored -> operations += ContentProviderOperation.newInsert(sync(Colors.CONTENT_URI)).withValues(ContentValues().apply {
                    put(Colors.ACCOUNT_NAME, account.name); put(Colors.ACCOUNT_TYPE, account.type)
                    put(Colors.COLOR_TYPE, type); put(Colors.COLOR_KEY, key); put(Colors.COLOR, color)
                }).build()
                stored[key] != color -> operations += ContentProviderOperation.newUpdate(sync(Colors.CONTENT_URI))
                    .withSelection("$selection AND ${Colors.COLOR_KEY}=?", args + key).withValue(Colors.COLOR, color).build()
            }
            if (operations.isNotEmpty()) provider.applyBatch(operations)
        }
        colorsSeeded = true
    }
    private fun owned(calendar: Long, remote: String): Pair<Long, Boolean>? = requireNotNull(provider.query(sync(Events.CONTENT_URI),
        arrayOf(Events._ID, Events.DIRTY), "${Events.CALENDAR_ID}=? AND ${Events._SYNC_ID}=? AND ${Events.SYNC_DATA1}=?",
        arrayOf(calendar.toString(), remote, MARKER), null)).use { if (it.moveToFirst()) it.getLong(0) to (it.getInt(1) != 0) else null }
    override fun event(calendar: RemoteCalendar, event: RemoteEvent): Boolean {
        check(prefs.mayWrite)
        val calendarId = requireNotNull(calendars[calendar.id])
        val local = owned(calendarId, event.id)
        if (local == null && event.masterId != null && event.original != null && pendingOccurrence(calendarId, event)) return false
        // Download only uploads nothing, so Google's copy replaces a local edit instead of waiting for ever (CYC-2073); so
        // does a calendar this account may only read, where Google refuses every change. A journal from an earlier two-way
        // run still waits until its upload settles.
        val keepDirty = keepDirty(calendar)
        if (local?.second == true && keepDirty || local?.first?.let { pending(it) != null } == true) return false
        val current = local?.first?.let { snapshot(calendarId, it) }
        if (current != null && ((current.row.getAsInteger(Events.DIRTY) ?: 0) != 0 && keepDirty || current.row.getAsString(Events.SYNC_DATA4) != null)) return false
        return write(calendar, event, local?.first, current, keepDirty = keepDirty)
    }
    /** A local edit waits for its upload only where ours uploads it: two-way, in a calendar Google lets this account write. */
    private fun keepDirty(calendar: RemoteCalendar) = prefs.twoWay && calendar.writable
    /** [keep]: the child tables (reminders, attendees, extended properties) the phone changed after dispatch; their rows stay. */
    private data class Acknowledgement(val remote: RemoteEvent, val current: Snapshot,
        val sentRow: JSONObject?, val keep: Set<String>)
    private fun write(calendar: RemoteCalendar, event: RemoteEvent, localId: Long?, assertion: Snapshot? = null,
        acknowledgement: Acknowledgement? = null, keepDirty: Boolean = prefs.twoWay): Boolean {
        check(prefs.mayWrite)
        val calendarId = requireNotNull(calendars[calendar.id])
        // A source-less exception inherits its conflict baseline from this master. Keep that revision until the
        // exception acquires its own server identity; the same absence check below closes the insertion race.
        // A newly created master has no baseline yet and must settle first so its children can acquire an identity.
        val guardMaster = event.masterId == null && localId != null && assertion?.row?.getAsString(Events.SYNC_DATA3) != null
        if (guardMaster && hasDependentOccurrences(calendarId, event.id, localId)) return false
        if (event.cancelled && event.masterId == null && acknowledgement == null) {
            if (hasDirtyChildren(calendarId, event.id, localId)) return false
            return localId?.let { deleteDownloaded(calendarId, event.id, it, keepDirty) } ?: true
        }
        val original = event.original
        val parent = event.masterId?.let { owned(calendarId, it)?.first }
        // A cancelled exception can contain only id, recurringEventId and originalStartTime.
        val start = event.start ?: if (event.cancelled) original else null
        requireNotNull(start)
        val end = event.end ?: if (event.cancelled) start.copy(millis = start.millis + if (start.allDay) 86_400_000 else 1_000) else null
        requireNotNull(end)
        require(end.millis >= start.millis && start.allDay == end.allDay)
        val baseline = acknowledgement?.remote ?: event
        val values = ContentValues().apply {
            put(Events.CALENDAR_ID, calendarId); put(Events._SYNC_ID, event.id); put(Events.SYNC_DATA1, MARKER)
            put(Events.SYNC_DATA2, baseline.etag); put(Events.SYNC_DATA3, CalendarEventCodec.encode(baseline).toString())
            putNull(Events.SYNC_DATA4); put(Events.SYNC_DATA5, event.creationId)
            put(Events.TITLE, event.title); put(Events.DESCRIPTION, event.description)
            put(Events.EVENT_LOCATION, event.location); put(Events.DTSTART, start.millis)
            put(Events.EVENT_TIMEZONE, start.zone); put(Events.EVENT_END_TIMEZONE, end.zone)
            put(Events.ALL_DAY, if (start.allDay) 1 else 0)
            // annh: tentative 0, confirmed 1, cancelled 2.
            put(Events.STATUS, when {
                event.cancelled -> Events.STATUS_CANCELED
                event.status == "tentative" -> Events.STATUS_TENTATIVE
                else -> Events.STATUS_CONFIRMED
            })
            put(Events.DIRTY, if (acknowledgement == null) 0 else 1)
            put(Events.DELETED, acknowledgement?.current?.row?.getAsInteger(Events.DELETED) ?: 0)
            put(Events.HAS_ALARM, if (reminderRows(event).isEmpty()) 0 else 1)
            // annh.e: the colour key, which CalendarProvider resolves from the Colors table [seedColors] filled; no colorId
            // clears both, so the calendar's colour applies. A key outside the palette is not written (the provider refuses it).
            val colorKey = event.colorId?.takeIf { it in GoogleCalendarColors.event }
            if (colorKey != null) { put(Events.EVENT_COLOR_KEY, colorKey); put(Events.EVENT_COLOR, GoogleCalendarColors.event.getValue(colorKey)) }
            else { putNull(Events.EVENT_COLOR_KEY); putNull(Events.EVENT_COLOR) }
            put(Events.HAS_ATTENDEE_DATA, if (event.hasAttendeeData) 1 else 0)
            // SELF_ATTENDEE_STATUS is never written, as Google's adapter (annh): CalendarProvider2 keeps it from this account's
            // Attendees row, refuses it on any update ("Updating selfAttendeeStatus in Events table is not allowed"), and on
            // an insert adds a phantom or duplicate self guest for it.
            val properties = propertyRows(event) + preservedProperties(assertion)
            put(Events.HAS_EXTENDED_PROPERTIES, if (properties.isEmpty()) 0 else 1)
            for ((prefix, column) in listOf("RRULE:" to Events.RRULE, "RDATE:" to Events.RDATE,
                "EXRULE:" to Events.EXRULE, "EXDATE:" to Events.EXDATE)) {
                val rule = event.recurrence.filter { it.startsWith(prefix) }.joinToString("\n") { it.removePrefix(prefix) }
                if (rule.isEmpty()) putNull(column) else put(column, rule)
            }
            if (event.recurrence.isEmpty()) { put(Events.DTEND, end.millis); putNull(Events.DURATION) }
            else {
                putNull(Events.DTEND)
                put(Events.DURATION, if (start.allDay) "P${(end.millis-start.millis)/86_400_000}D" else "P${(end.millis-start.millis)/1_000}S")
            }
            if (event.masterId != null && original != null) {
                put(Events.ORIGINAL_SYNC_ID, event.masterId); put(Events.ORIGINAL_INSTANCE_TIME, original.millis)
                put(Events.ORIGINAL_ALL_DAY, if (original.allDay) 1 else 0)
                if (parent != null) put(Events.ORIGINAL_ID, parent) else putNull(Events.ORIGINAL_ID)
            } else {
                putNull(Events.ORIGINAL_SYNC_ID); putNull(Events.ORIGINAL_ID)
                putNull(Events.ORIGINAL_INSTANCE_TIME); putNull(Events.ORIGINAL_ALL_DAY)
            }
        }
        val metadata = extraValues(event)
        values.putAll(metadata)
        values.put(Events.SYNC_DATA6, json(extraValues(baseline)).toString())
        if (acknowledgement != null) {
            // Unknown local edits remain visible and dirty. Only metadata unchanged since dispatch may take the
            // server's value; never bless a later organizer/guest-policy edit by moving the baseline under it.
            for (column in extraColumns - supportedExtraColumns) {
                val current = acknowledgement.current.row.getAsString(column)
                val sent = acknowledgement.sentRow
                if (sent == null || current != if (sent.isNull(column)) null else sent.get(column).toString()) {
                    values.put(column, current)
                }
            }
            val current = acknowledgement.current.row
            if (TABLE_REMINDERS in acknowledgement.keep) values.put(Events.HAS_ALARM, current.getAsInteger(Events.HAS_ALARM) ?: 0)
        }
        val operations = arrayListOf<ContentProviderOperation>()
        assertion?.let { operations += assertions(it) }
        if (guardMaster) operations += ContentProviderOperation.newAssertQuery(sync(Events.CONTENT_URI))
            .withSelection(dependentOccurrenceSelection(), childArgs(calendarId, event.id, localId)).withExpectedCount(0).build()
        if (localId != null && !removeDuplicates(calendarId, event.id, localId, operations)) return false
        if (localId == null && event.masterId != null && event.original != null) {
            operations += ContentProviderOperation.newAssertQuery(sync(Events.CONTENT_URI)).withSelection(occurrenceSelection(event.original!!.allDay),
                occurrenceArgs(calendarId, event)).withExpectedCount(0).build()
        }
        val eventIndex = operations.size
        if (localId == null) operations += ContentProviderOperation.newInsert(sync(Events.CONTENT_URI)).withValues(values).build()
        else operations += ContentProviderOperation.newUpdate(sync(Events.CONTENT_URI))
            .withValues(values).withSelection("${Events._ID}=? AND ${Events.CALENDAR_ID}=?" +
                if (assertion == null) " AND ${Events.SYNC_DATA1}=? AND ${Events.DIRTY}=0 AND ${Events.SYNC_DATA4} IS NULL" else "",
                if (assertion == null) arrayOf(localId.toString(), calendarId.toString(), MARKER) else arrayOf(localId.toString(), calendarId.toString()))
            .withExpectedCount(1).build()
        // Every reminder, guest and extended property of Google's copy, as Google's adapter writes them (annh.w): rows of
        // a table the phone changed after dispatch stay as the phone has them when kept.
        fun children(uri: Uri, owner: String, table: String, rows: List<ContentValues>) {
            if (acknowledgement != null && table in acknowledgement.keep) return
            if (localId != null) operations += ContentProviderOperation.newDelete(sync(uri)).withSelection("$owner=?", arrayOf(localId.toString())).build()
            for (row in rows) {
                val builder = ContentProviderOperation.newInsert(sync(uri)).withValues(row)
                if (localId == null) builder.withValueBackReference(owner, eventIndex) else builder.withValue(owner, localId)
                operations += builder.build()
            }
        }
        children(Reminders.CONTENT_URI, Reminders.EVENT_ID, TABLE_REMINDERS, reminderRows(event))
        children(Attendees.CONTENT_URI, Attendees.EVENT_ID, TABLE_ATTENDEES, event.attendees.map { attendeeRow(calendar, it) })
        children(ExtendedProperties.CONTENT_URI, ExtendedProperties.EVENT_ID, TABLE_PROPERTIES, propertyRows(event) + preservedProperties(assertion))
        provider.applyBatch(operations)
        return true
    }
    /** Popups as METHOD_ALERT, e-mails as METHOD_EMAIL, alarms as METHOD_ALARM (annh.g); none for a cancelled event. */
    private fun reminderRows(event: RemoteEvent): List<ContentValues> = if (event.cancelled) emptyList() else
        (event.reminders.distinct().map { CalendarReminder(CalendarReminder.POPUP, it) } + event.otherReminders.distinct()).map { reminder ->
            ContentValues().apply {
                put(Reminders.MINUTES, reminder.minutes)
                put(Reminders.METHOD, when (reminder.method) {
                    CalendarReminder.EMAIL -> Reminders.METHOD_EMAIL
                    CalendarReminder.ALARM -> Reminders.METHOD_ALARM
                    else -> Reminders.METHOD_ALERT
                })
            }
        }
    /**
     * One guest as Google's adapter writes it (annh: attendeeToContentValues). This account's own entry carries the calendar's
     * owner account as its address (annh.o), which CalendarProvider matches for selfAttendeeStatus and for an RSVP written by
     * another app; a guest known only by Google profile has its profile address and identity.
     */
    private fun attendeeRow(calendar: RemoteCalendar, attendee: RemoteAttendee) = ContentValues().apply {
        put(Attendees.ATTENDEE_NAME, attendee.displayName)
        put(Attendees.ATTENDEE_EMAIL, when {
            attendee.self -> calendar.id
            attendee.email.isNotBlank() -> attendee.email
            else -> attendee.id + PROFILE_DOMAIN
        })
        if (attendee.id != null) { put(Attendees.ATTENDEE_ID_NAMESPACE, "com.google"); put(Attendees.ATTENDEE_IDENTITY, GPROFILE + attendee.id) }
        put(Attendees.ATTENDEE_STATUS, attendeeStatus(attendee.responseStatus))
        put(Attendees.ATTENDEE_RELATIONSHIP, if (attendee.organizer) Attendees.RELATIONSHIP_ORGANIZER else Attendees.RELATIONSHIP_ATTENDEE)
        put(Attendees.ATTENDEE_TYPE, when {
            attendee.resource -> Attendees.TYPE_RESOURCE
            attendee.optional -> Attendees.TYPE_OPTIONAL
            else -> Attendees.TYPE_REQUIRED
        })
    }
    /** "shared:<key>" and "private:<key>" rows and the Meet link (annh.t); alarms are reminder rows, not properties. */
    private fun propertyRows(event: RemoteEvent): List<ContentValues> = buildList {
        fun add(name: String, value: String) = add(ContentValues().apply { put(ExtendedProperties.NAME, name); put(ExtendedProperties.VALUE, value) })
        for ((key, value) in event.sharedProperties.toSortedMap()) add(SHARED + key, value)
        for ((key, value) in event.privateProperties.toSortedMap()) if (!key.startsWith(ALARM_PREFIX)) add(PRIVATE + key, value)
        event.hangoutLink?.let { add(HANGOUT_LINK, it) }
    }
    /** Reserved unprefixed extended properties (other than hangoutLink) that our store does not map stay untouched. */
    private fun preservedProperties(snapshot: Snapshot?): List<ContentValues> = snapshot?.properties.orEmpty().mapNotNull { row ->
        val name = row.getAsString(ExtendedProperties.NAME) ?: return@mapNotNull null
        if (name !in RESERVED_PROPERTIES || name == HANGOUT_LINK) return@mapNotNull null
        ContentValues().apply { put(ExtendedProperties.NAME, name); put(ExtendedProperties.VALUE, row.getAsString(ExtendedProperties.VALUE)) }
    }
    override fun reconcile(calendar: RemoteCalendar, present: Set<String>): Int = reconcile(calendar, present, null)
    /** A full download asked only for events ending after [timeMin]: an event that ended before it (more than a year ago,
     * for example one stored before the "two-way-v3" download) was not asked for and stays. That includes a series whose last
     * occurrence ended before it (CalendarProvider's LAST_DATE), which stays with its exceptions; an open-ended series (no
     * LAST_DATE) Google no longer lists is pruned. */
    override fun reconcile(calendar: RemoteCalendar, present: Set<String>, timeMin: Long?): Int {
        check(prefs.mayWrite)
        val id = requireNotNull(calendars[calendar.id])
        data class Row(val id: Long, val remote: String, val dirty: Boolean, val endedBefore: Boolean)
        // CalendarProvider's projection map takes plain columns only: the end is DTEND, else DTSTART; LAST_DATE is the
        // provider's end of the last occurrence (null for a series without end).
        val rows = provider.query(sync(Events.CONTENT_URI), arrayOf(Events._ID, Events._SYNC_ID, Events.DIRTY,
            Events.DTEND, Events.DTSTART, Events.RRULE, Events.RDATE, Events.LAST_DATE),
            "${Events.CALENDAR_ID}=? AND ${Events.SYNC_DATA1}=?", arrayOf(id.toString(), MARKER), null)?.use { cursor ->
                buildList<Row> { while (cursor.moveToNext()) {
                    val end: Long? = if (!cursor.isNull(3)) cursor.getLong(3) else if (!cursor.isNull(4)) cursor.getLong(4) else null
                    val single = cursor.isNull(5) && cursor.isNull(6)
                    val lastDate: Long? = if (cursor.isNull(7)) null else cursor.getLong(7)
                    add(Row(cursor.getLong(0), cursor.getString(1), cursor.getInt(2) != 0, timeMin != null &&
                        (lastDate != null && lastDate < timeMin || single && end != null && end < timeMin)))
                } }
            } ?: error("Calendar provider unreadable")
        var conflicts = 0
        val keepDirty = keepDirty(calendar)
        for (row in rows.filter { it.remote !in present && !it.endedBefore }) {
            check(prefs.mayWrite)
            if (row.dirty && keepDirty || pending(row.id) != null || !deleteDownloaded(id, row.remote, row.id, keepDirty)) conflicts++
        }
        return conflicts
    }
    private fun removeDuplicates(calendarId: Long, remoteId: String, localId: Long, operations: MutableList<ContentProviderOperation>): Boolean {
        // A newly edited occurrence may have been inserted concurrently with a clean cloud download.
        // Join its identity only after proving the other owned copies stayed clean in this transaction.
        val selection = "${Events.CALENDAR_ID}=? AND ${Events._SYNC_ID}=? AND ${Events.SYNC_DATA1}=? AND ${Events._ID}!=?"
        val args = arrayOf(calendarId.toString(), remoteId, MARKER, localId.toString())
        val duplicates = requireNotNull(provider.query(sync(Events.CONTENT_URI), arrayOf(Events._ID), selection, args, null)).use { cursor ->
            buildList<Long> { while (cursor.moveToNext()) add(cursor.getLong(0)) }
        }.mapNotNull { snapshot(calendarId, it) }
        operations += ContentProviderOperation.newAssertQuery(sync(Events.CONTENT_URI)).withSelection(selection, args)
            .withExpectedCount(duplicates.size).build()
        for (duplicate in duplicates) {
            if ((duplicate.row.getAsInteger(Events.DIRTY) ?: 0) != 0 || duplicate.row.getAsString(Events.SYNC_DATA4) != null) return false
            operations += assertions(duplicate)
            operations += ContentProviderOperation.newAssertQuery(sync(Events.CONTENT_URI)).withSelection(childSelection(),
                childArgs(calendarId, remoteId, duplicate.id)).withExpectedCount(0).build()
            operations += ContentProviderOperation.newDelete(sync(Events.CONTENT_URI)).withSelection("${Events._ID}=? AND ${Events.CALENDAR_ID}=?",
                arrayOf(duplicate.id.toString(), calendarId.toString())).withExpectedCount(1).build()
        }
        return true
    }
    /** [keepDirty] false (download only, or a calendar this account may only read): Google's deletion wins over a local
     * edit, as its updates do. */
    private fun deleteDownloaded(calendar: Long, remote: String, id: Long, keepDirty: Boolean = prefs.twoWay): Boolean {
        check(prefs.mayWrite)
        val current = snapshot(calendar, id) ?: return true
        if ((current.row.getAsInteger(Events.DIRTY) ?: 0) != 0 && keepDirty || current.row.getAsString(Events.SYNC_DATA4) != null) return false
        val operations = ArrayList(assertions(current))
        // The child assertion and parent deletion share a provider transaction: a new local exception cannot be cascaded away.
        operations += ContentProviderOperation.newAssertQuery(sync(Events.CONTENT_URI)).withSelection(childSelection(),
            childArgs(calendar, remote, id)).withExpectedCount(0).build()
        operations += ContentProviderOperation.newDelete(sync(Events.CONTENT_URI)).withSelection(
            "${Events._ID}=? AND ${Events.CALENDAR_ID}=? AND ${Events.SYNC_DATA1}=? AND ${Events.SYNC_DATA4} IS NULL" +
                if (keepDirty) " AND ${Events.DIRTY}=0" else "",
            arrayOf(id.toString(), calendar.toString(), MARKER)).withExpectedCount(1).build()
        return try { provider.applyBatch(operations); true } catch (_: android.content.OperationApplicationException) { false }
    }
    /** Our calendars of this account, with whether our uploader would upload from them (writable on Google, syncing, not
     * removed): the same calendars [uploadAllowed] accepts once the calendar list has been read. Until the access levels have
     * been written from Google's list since two-way was turned on, every syncing calendar counts (CYC-2073). */
    private fun ownCalendars(): List<Pair<Long, Boolean>> = requireNotNull(provider.query(sync(Calendars.CONTENT_URI),
        arrayOf(Calendars._ID, Calendars.CALENDAR_ACCESS_LEVEL, Calendars.SYNC_EVENTS, Calendars.CAL_SYNC2),
        "${Calendars.ACCOUNT_NAME}=? AND ${Calendars.ACCOUNT_TYPE}=? AND ${Calendars.CAL_SYNC1}=?", arrayOf(account.name, account.type, MARKER), null)).use { c ->
        val fresh = prefs.accessFresh
        buildList { while (c.moveToNext()) add(c.getLong(0) to ((c.getInt(1) >= Calendars.CAL_ACCESS_CONTRIBUTOR || !fresh) && c.getInt(2) != 0 && c.getString(3) != "removed")) }
    }
    /** Rows of this account that ours still has to upload or settle: [localEvents] in the calendars ours uploads from. Leaving
     * two-way waits for them (CYC-2073). A dirty row in a read-only, unsynced or removed calendar is never uploaded. */
    fun hasUnsentChanges(): Boolean = ownCalendars().filter { it.second }.any { (id, _) -> unsentIn(id) }
    /** Unsent, conflicting, or phone-only (never-created / failed-create) rows in any calendar of ours for this account.
     * With default two-way, sync off after two-way, or a transfer hold they never reached Google, and a hand-over to Google
     * Calendar's adapter would remove them (CYC-2073). */
    fun hasLocalChanges(): Boolean = ownCalendars().any { (id, _) -> localChangeIn(id) }
    private fun unsentIn(calendar: Long): Boolean = requireNotNull(provider.query(sync(Events.CONTENT_URI), arrayOf(Events._ID), "${Events.CALENDAR_ID}=? AND " +
        "(${Events.DIRTY}!=0 OR ${Events.SYNC_DATA4} IS NOT NULL) AND (${Events.SYNC_DATA1}=? OR (${Events.SYNC_DATA1} IS NULL AND ${Events._SYNC_ID} IS NULL))",
        arrayOf(calendar.toString(), MARKER), null)).use { it.moveToFirst() }
    /** Rows in our calendar that never reached Google: either phone-only (including a failed create whose DIRTY was cleared)
     * or an owned row with an unsent change or journal. */
    private fun localChangeSelection() = "${Events.CALENDAR_ID}=? AND (" +
        "(${Events.SYNC_DATA1} IS NULL AND ${Events._SYNC_ID} IS NULL) OR " +
        "${Events.SYNC_DATA1}=? AND (${Events.DIRTY}!=0 OR ${Events.SYNC_DATA4} IS NOT NULL))"
    private fun localChangeIn(calendar: Long): Boolean = requireNotNull(provider.query(sync(Events.CONTENT_URI), arrayOf(Events._ID),
        localChangeSelection(), arrayOf(calendar.toString(), MARKER), null)).use { it.moveToFirst() }
    /** The owner's events Google refused to create ([uploadFailed]): they exist on this phone only, in any mode. */
    private fun failedCreateSelection() = "${Events.CALENDAR_ID}=? AND ${Events.SYNC_DATA5}=? AND COALESCE(${Events.DELETED},0)=0"
    /** Events Google refused to create are in a calendar of ours for this account. They are on this phone only, so a
     * hand-over to Google Calendar's adapter, which removes our calendars, waits for them also in download only. */
    fun hasFailedCreates(): Boolean = ownCalendars().any { (id, _) ->
        requireNotNull(provider.query(sync(Events.CONTENT_URI), arrayOf(Events._ID), failedCreateSelection(),
            arrayOf(id.toString(), FAILED_CREATE), null)).use { it.moveToFirst() }
    }
    /**
     * Before Google Calendar's own adapter takes the slot (CYC-2073), with ours already unable to sync: our calendars of this
     * account and all their events leave this phone, as the sync adapter, so nothing reaches Google and Google's adapter starts
     * from nothing of ours. Each calendar's deletion asserts atomically that it holds no event Google refused to create
     * ([hasFailedCreates]) and, for a two-way or upload-held account, that no unsent edit or phone-only event appeared since
     * the hand-over check. The owner's per-calendar choices are remembered first. Returns whether no calendar of ours is
     * left for this account.
     */
    private data class OwnCalendar(val id: Long, val remote: String?, val visible: Int, val syncing: Int, val removed: Boolean)
    fun removeOwnRows(): Boolean {
        val rows = requireNotNull(provider.query(sync(Calendars.CONTENT_URI), arrayOf(Calendars._ID, Calendars._SYNC_ID, Calendars.VISIBLE,
            Calendars.SYNC_EVENTS, Calendars.CAL_SYNC2), "${Calendars.ACCOUNT_NAME}=? AND ${Calendars.ACCOUNT_TYPE}=? AND ${Calendars.CAL_SYNC1}=?",
            arrayOf(account.name, account.type, MARKER), null)).use { c ->
            buildList { while (c.moveToNext()) add(OwnCalendar(c.getLong(0), c.getString(1), c.getInt(2), c.getInt(3), c.getString(4) == "removed")) }
        }
        prefs.rememberCalendarChoices(rows.filter { it.remote != null && !it.removed }.associate { it.remote!! to (it.visible to it.syncing) })
        val protectLocal = prefs.twoWay || prefs.uploadsHeld
        for (row in rows) {
            val id = row.id.toString()
            val operations = arrayListOf<ContentProviderOperation>()
            operations += ContentProviderOperation.newAssertQuery(sync(Events.CONTENT_URI))
                .withSelection(failedCreateSelection(), arrayOf(id, FAILED_CREATE)).withExpectedCount(0).build()
            if (protectLocal) operations += ContentProviderOperation.newAssertQuery(sync(Events.CONTENT_URI))
                .withSelection(localChangeSelection(), arrayOf(id, MARKER)).withExpectedCount(0).build()
            operations += ContentProviderOperation.newDelete(sync(Events.CONTENT_URI)).withSelection("${Events.CALENDAR_ID}=?", arrayOf(id)).build()
            operations += ContentProviderOperation.newDelete(sync(Calendars.CONTENT_URI)).withSelection("${Calendars._ID}=? AND ${Calendars.CAL_SYNC1}=?",
                arrayOf(id, MARKER)).build()
            runCatching { provider.applyBatch(operations) }
        }
        return requireNotNull(provider.query(sync(Calendars.CONTENT_URI), arrayOf(Calendars._ID),
            "${Calendars.ACCOUNT_NAME}=? AND ${Calendars.ACCOUNT_TYPE}=? AND ${Calendars.CAL_SYNC1}=?",
            arrayOf(account.name, account.type, MARKER), null)).use { it.count == 0 }
    }
    /** Changes Google Calendar's adapter had not uploaded, kept by [calendarList] after it handed back. Ours does not upload them. */
    fun strandedChanges(): Int = prefs.strandedCalendars.sumOf { id ->
        requireNotNull(provider.query(sync(Events.CONTENT_URI), arrayOf(Events._ID), "${Events.CALENDAR_ID}=? AND ${Events.DIRTY}!=0",
            arrayOf(id.toString()), null)).use { it.count }
    }
    /**
     * Once Google's calendar list is in, before any calendar syncs. Two-way: our calendars' access levels follow it, so
     * [hasUnsentChanges] is right again. The first sync after Google Calendar's own adapter held the slot (CYC-2073): ours
     * finds the copies that adapter left of the calendars in this list (it puts Google's calendar id in CAL_SYNC1; _SYNC_ID and,
     * for the primary calendar, the account name are accepted too) and takes the owner's visibility and sync choice from each,
     * which is newer than the one remembered at the hand-over. Each copy is removed by [calendarSynced] once this run has
     * stored that calendar's download, so no event is missing in between and nothing shows twice afterwards; a calendar whose
     * download fails keeps its copy and the rebuild stays set for the next sync. A calendar of this account that matches
     * nothing (another app's) is left alone. Our checkpoints are dropped; an absent row is never a server delete.
     */
    override fun calendarList(calendars: List<RemoteCalendar>) {
        check(prefs.mayWrite)
        seedColors()
        if (prefs.twoWay) {
            for (calendar in calendars) provider.update(sync(Calendars.CONTENT_URI), ContentValues().apply {
                put(Calendars.CALENDAR_ACCESS_LEVEL, accessLevel(calendar)) }, calendarSelection(), calendarArgs(calendar.id))
            prefs.accessFresh = true
        }
        foreignCopies.clear()
        if (!prefs.rebuild) return
        if (!prefs.rebuildPrepared) {
            // Google's adapter keeps "synced up to" per calendar in the account's SyncState row and then only asks for later
            // changes. Its copies are about to leave, so that row leaves too: when it holds the slot again it downloads in full
            // (seen on a phone, CYC-2073: after a round trip it recreated the calendars and left three of four empty). Once per
            // hand-back: a calendar whose download keeps failing must not make every other calendar download in full again
            // on each retry; their checkpoints from this rebuild stand.
            provider.delete(sync(CalendarContract.SyncState.CONTENT_URI), "${CalendarContract.SyncState.ACCOUNT_NAME}=? AND " +
                "${CalendarContract.SyncState.ACCOUNT_TYPE}=?", arrayOf(account.name, account.type))
            provider.update(sync(Calendars.CONTENT_URI), ContentValues().apply { putNull(Calendars.CAL_SYNC4) },
                "${Calendars.ACCOUNT_NAME}=? AND ${Calendars.ACCOUNT_TYPE}=? AND ${Calendars.CAL_SYNC1}=?", arrayOf(account.name, account.type, MARKER))
            prefs.rebuildPrepared = true
        }
        val ids = calendars.map { it.id }.toSet()
        val primary = calendars.firstOrNull { it.primary }?.id
        data class Copy(val id: Long, val google: String?, val visible: Int, val syncing: Int)
        val copies = requireNotNull(provider.query(sync(Calendars.CONTENT_URI), arrayOf(Calendars._ID, Calendars.CAL_SYNC1, Calendars._SYNC_ID,
            Calendars.VISIBLE, Calendars.SYNC_EVENTS),
            "${Calendars.ACCOUNT_NAME}=? AND ${Calendars.ACCOUNT_TYPE}=? AND (${Calendars.CAL_SYNC1} IS NULL OR ${Calendars.CAL_SYNC1}!=?)",
            arrayOf(account.name, account.type, MARKER), null)).use { c ->
            buildList { while (c.moveToNext()) {
                val google = listOf(c.getString(1), c.getString(2)).firstOrNull { it in ids }
                    ?: primary?.takeIf { c.getString(1) == account.name || c.getString(2) == account.name }
                // Google's adapter names each of its calendars by Google's calendar id in CAL_SYNC1 (anlu.f), an address.
                // Such a copy of a calendar Google no longer lists has no download to wait for. Anything else (another
                // app's calendar under this account) is left alone.
                if (google != null || c.getString(1)?.matches(GOOGLE_CALENDAR_ID) == true) add(Copy(c.getLong(0), google, c.getInt(3), c.getInt(4)))
            } }
        }
        val (matched, orphaned) = copies.partition { it.google != null }
        // The owner's choice while Google's adapter held the calendar wins over the one remembered at the hand-over.
        prefs.rememberCalendarChoices(matched.associate { it.google!! to (it.visible to it.syncing) })
        foreignCopies += matched.groupBy({ it.google!! }, { it.id })
        val stranded = mutableSetOf<Long>()
        for (copy in orphaned) if (!removeCopy(copy.id)) stranded += copy.id
        prefs.strandedCalendars = stranded
        if (foreignCopies.isEmpty()) prefs.rebuild = false
    }
    /** Google's adapter's copies found by [calendarList] for a rebuild, by Google calendar id, not yet removed in this run. */
    private val foreignCopies = mutableMapOf<String, List<Long>>()
    override fun fullHistory(calendar: RemoteCalendar): Boolean = calendar.id in foreignCopies
    /**
     * This run has stored [calendar]'s download: the copies Google Calendar's adapter left of it go, from this phone only, as
     * the sync adapter (CYC-2073). An event with a change that adapter had not uploaded stays, with its series and calendar
     * ([strandedChanges]). Each delete repeats its condition when it runs: DIRTY=0; a series only in the batch that asserts no
     * dirty row points at it; a calendar only while no event is left in it. The rebuild ends once every copy is handled.
     */
    override fun calendarSynced(calendar: RemoteCalendar) = calendarSynced(calendar, emptySet())
    /** An event of [keepRemoteIds] (this download could not read it, so ours has no copy of it) stays in Google's adapter's
     * copy, with its series and calendar: it is the event's only copy on this phone. */
    override fun calendarSynced(calendar: RemoteCalendar, keepRemoteIds: Set<String>) {
        val copies = foreignCopies[calendar.id] ?: return
        check(prefs.mayWrite)
        val stranded = prefs.strandedCalendars.toMutableSet()
        for (copy in copies) if (!removeCopy(copy, keepRemoteIds)) stranded += copy
        prefs.strandedCalendars = stranded
        foreignCopies -= calendar.id
        if (foreignCopies.isEmpty()) prefs.rebuild = false
    }
    /** Removes one calendar Google Calendar's adapter left, from this phone only. Returns false when changed events, or the
     * events of [keep] (by Google id), keep it. */
    private fun removeCopy(copy: Long, keep: Set<String> = emptySet()): Boolean {
        check(prefs.mayWrite)
        data class Row(val id: Long, val dirty: Boolean, val remote: String?, val parent: Long?, val parentRemote: String?, val recurring: Boolean)
        val rows = requireNotNull(provider.query(sync(Events.CONTENT_URI), arrayOf(Events._ID, Events.DIRTY, Events._SYNC_ID,
            Events.ORIGINAL_ID, Events.ORIGINAL_SYNC_ID, Events.RRULE, Events.RDATE), "${Events.CALENDAR_ID}=?", arrayOf(copy.toString()), null)).use { c ->
            buildList { while (c.moveToNext()) add(Row(c.getLong(0), c.getInt(1) != 0, c.getString(2),
                if (c.isNull(3)) null else c.getLong(3), c.getString(4), !c.isNull(5) || !c.isNull(6))) }
        }
        val parents = rows.mapNotNull { it.parent }.toSet()
        val parentRemotes = rows.mapNotNull { it.parentRemote }.toSet()
        // The only copy of an event ours could not read stays, and so does the series it belongs to.
        val kept = rows.filter { it.remote != null && it.remote in keep }
        val keptIds = kept.map { it.id }.toSet() + kept.mapNotNull { it.parent }
        val keptRemotes = kept.mapNotNull { it.parentRemote }.toSet()
        val (series, single) = rows.filter { !it.dirty && it.id !in keptIds && it.remote !in keptRemotes }
            .partition { it.recurring || it.id in parents || it.remote in parentRemotes }
        // Clean again in the delete: a row changed since the query stays. A sync adapter's insert can leave DIRTY null.
        val clean = "COALESCE(${Events.DIRTY},0)=0"
        single.map { it.id }.chunked(400).forEach { chunk ->
            provider.delete(sync(Events.CONTENT_URI), "${Events._ID} IN (${chunk.joinToString(",")}) AND $clean", null)
        }
        // A series goes only with the assertion, in the same batch, that no dirty row points at it.
        for (row in series) runCatching { provider.applyBatch(arrayListOf(
            ContentProviderOperation.newAssertQuery(sync(Events.CONTENT_URI)).withSelection("${Events.CALENDAR_ID}=? AND " +
                "(${Events.ORIGINAL_ID}=? OR ${Events.ORIGINAL_SYNC_ID}=?) AND ${Events.DIRTY}!=0",
                arrayOf(copy.toString(), row.id.toString(), row.remote ?: "")).withExpectedCount(0).build(),
            ContentProviderOperation.newDelete(sync(Events.CONTENT_URI)).withSelection("${Events._ID}=? AND $clean",
                arrayOf(row.id.toString())).build())) }
        return runCatching { provider.applyBatch(arrayListOf(
            ContentProviderOperation.newAssertQuery(sync(Events.CONTENT_URI)).withSelection("${Events.CALENDAR_ID}=?",
                arrayOf(copy.toString())).withExpectedCount(0).build(),
            ContentProviderOperation.newDelete(sync(Calendars.CONTENT_URI)).withSelection("${Calendars._ID}=?",
                arrayOf(copy.toString())).build())) }.isSuccess
    }
    override fun uploadAllowed(calendar: RemoteCalendar) = prefs.mayWrite && prefs.twoWay && !prefs.uploadsHeld &&
        calendar.writable && shouldSync(calendar)

    private fun calendarId(calendar: RemoteCalendar): Long? = calendars[calendar.id] ?: requireNotNull(provider.query(sync(Calendars.CONTENT_URI),
        arrayOf(Calendars._ID), calendarSelection(), calendarArgs(calendar.id), null)).use {
        if (it.moveToFirst()) it.getLong(0).also { id -> calendars[calendar.id] = id } else null
    }
    private fun pending(id: Long): JSONObject? = requireNotNull(provider.query(sync(Events.CONTENT_URI), arrayOf(Events.SYNC_DATA4),
        "${Events._ID}=?", arrayOf(id.toString()), null)).use {
        if (it.moveToFirst()) it.getString(0)?.let(::JSONObject) else null
    }
    // Literal integer compare (not COALESCE(...)=? with a String selectionArg, which SQLite compares with NONE affinity).
    private fun occurrenceSelection(allDay: Boolean) = "${Events.CALENDAR_ID}=? AND ${Events._SYNC_ID} IS NULL AND ${Events.ORIGINAL_INSTANCE_TIME}=? AND " +
        "${if (allDay) "${Events.ORIGINAL_ALL_DAY}!=0" else "COALESCE(${Events.ORIGINAL_ALL_DAY},0)=0"} AND (${Events.ORIGINAL_SYNC_ID}=? OR ${Events.ORIGINAL_ID}=?) AND " +
        "(${Events.DIRTY}!=0 OR ${Events.SYNC_DATA4} IS NOT NULL)"
    private fun occurrenceArgs(calendar: Long, event: RemoteEvent): Array<String> {
        val master = requireNotNull(event.masterId)
        val original = requireNotNull(event.original)
        val parent = owned(calendar, master)?.first ?: -1
        return arrayOf(calendar.toString(), original.millis.toString(), master, parent.toString())
    }
    private fun pendingOccurrence(calendar: Long, event: RemoteEvent): Boolean = requireNotNull(provider.query(sync(Events.CONTENT_URI),
        arrayOf(Events._ID), occurrenceSelection(requireNotNull(event.original).allDay), occurrenceArgs(calendar, event), null)).use { it.moveToFirst() }
    private fun childSelection() = "${Events.CALENDAR_ID}=? AND (${Events.ORIGINAL_SYNC_ID}=? OR ${Events.ORIGINAL_ID}=?) AND " +
        "(${Events.DIRTY}!=0 OR ${Events.SYNC_DATA4} IS NOT NULL OR ${Events.SYNC_DATA1} IS NULL)"
    private fun dependentOccurrenceSelection() = "${Events.CALENDAR_ID}=? AND (${Events.ORIGINAL_SYNC_ID}=? OR ${Events.ORIGINAL_ID}=?) AND " +
        "${Events._SYNC_ID} IS NULL AND (${Events.DIRTY}!=0 OR ${Events.SYNC_DATA4} IS NOT NULL)"
    private fun hasDependentOccurrences(calendar: Long, remote: String, local: Long?) = requireNotNull(provider.query(sync(Events.CONTENT_URI),
        arrayOf(Events._ID), dependentOccurrenceSelection(), childArgs(calendar, remote, local), null)).use { it.moveToFirst() }
    private fun childArgs(calendar: Long, remote: String, local: Long?) = arrayOf(calendar.toString(), remote, (local ?: -1).toString())
    private fun hasDirtyChildren(calendar: Long, remote: String, local: Long?) = requireNotNull(provider.query(sync(Events.CONTENT_URI),
        arrayOf(Events._ID), childSelection(), childArgs(calendar, remote, local), null)).use { it.moveToFirst() }

    /** A missing row is never a tombstone. Only explicit dirty rows in a selected, owned calendar can reach the uploader. */
    override fun localEvents(calendar: RemoteCalendar): List<LocalEvent> {
        if (!prefs.mayWrite || !shouldSync(calendar)) return emptyList()
        val calendarId = calendarId(calendar) ?: return emptyList()
        // Download only: a dirty row is not an upload, only a journal from an earlier two-way run is.
        val changed = if (prefs.twoWay) "(${Events.DIRTY}!=0 OR ${Events.SYNC_DATA4} IS NOT NULL)" else "${Events.SYNC_DATA4} IS NOT NULL"
        val ids = requireNotNull(provider.query(sync(Events.CONTENT_URI), arrayOf(Events._ID),
            "${Events.CALENDAR_ID}=? AND $changed AND " +
                "(${Events.SYNC_DATA1}=? OR (${Events.SYNC_DATA1} IS NULL AND ${Events._SYNC_ID} IS NULL))",
            arrayOf(calendarId.toString(), MARKER), "${Events._ID} ASC")).use { cursor ->
            buildList<Long> { while (cursor.moveToNext()) add(cursor.getLong(0)) }
        }
        return ids.mapNotNull { id -> snapshot(calendarId, id)?.let { local(calendar, it) } }
            .sortedBy { it.event.masterId != null }
    }
    /** An event row with its reminders, guests and extended properties: every value an upload reads, so a change to any of
     * them (an RSVP, a property another app sets) changes the fingerprint and fails the batch assertions of a stale write. */
    private data class Snapshot(val row: ContentValues, val reminders: List<ContentValues>, val attendees: List<ContentValues>,
        val properties: List<ContentValues>) {
        val id get() = row.getAsLong(Events._ID)
        val fingerprint: String get() {
            val fields = ContentValues(row).apply { syncColumns.forEach(::remove) }
            val json = JSONObject().put("event", json(fields)).put("reminders", JSONArray(reminders.map { json(it) }))
                .put("attendees", JSONArray(attendees.map { json(it) })).put("properties", JSONArray(properties.map { json(it) })).toString()
            return MessageDigest.getInstance("SHA-256").digest(json.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        }
    }
    private fun snapshot(calendar: Long, id: Long): Snapshot? {
        val row = requireNotNull(provider.query(sync(Events.CONTENT_URI), eventColumns,
            "${Events._ID}=? AND ${Events.CALENDAR_ID}=?", arrayOf(id.toString(), calendar.toString()), null)).use {
            if (!it.moveToFirst()) null else ContentValues().also { row -> DatabaseUtils.cursorRowToContentValues(it, row) }
        } ?: return null
        fun children(uri: Uri, owner: String, columns: Array<String>): List<ContentValues> = requireNotNull(provider.query(sync(uri), columns,
            "$owner=?", arrayOf(id.toString()), "_id ASC")).use { cursor ->
            buildList { while (cursor.moveToNext()) add(ContentValues().also { DatabaseUtils.cursorRowToContentValues(cursor, it) }) }
        }
        return Snapshot(row, children(Reminders.CONTENT_URI, Reminders.EVENT_ID, reminderColumns),
            children(Attendees.CONTENT_URI, Attendees.EVENT_ID, attendeeColumns),
            children(ExtendedProperties.CONTENT_URI, ExtendedProperties.EVENT_ID, propertyColumns))
    }
    private fun local(calendar: RemoteCalendar, snapshot: Snapshot): LocalEvent {
        val row = snapshot.row
        fun text(column: String) = row.getAsString(column)?.takeIf(String::isNotBlank)
        fun number(column: String) = row.getAsLong(column) ?: 0L
        val remote = text(Events._SYNC_ID)
        val pending = text(Events.SYNC_DATA4)?.let(::JSONObject)
        var unsupported = false
        var base = text(Events.SYNC_DATA3)?.let { CalendarEventCodec.decode(JSONObject(it)) }
        val allDay = number(Events.ALL_DAY) != 0L
        val start = EventTime(number(Events.DTSTART), allDay,
            if (allDay) "UTC" else GoogleCalendarApi.zoneOf(text(Events.EVENT_TIMEZONE) ?: calendar.zone, calendar.zone))
        val recurrence = buildList {
            for ((prefix, column) in recurrenceColumns) text(column)?.split('\n')?.filter(String::isNotBlank)?.forEach { add(prefix + it) }
        }
        val endMillis = row.getAsLong(Events.DTEND) ?: text(Events.DURATION)?.let {
            try { start.millis + durationMillis(it) } catch (_: IllegalArgumentException) { unsupported = true; null }
        }
        if (endMillis == null || (if (allDay) endMillis <= start.millis else endMillis < start.millis) || allDay &&
            (start.millis % 86_400_000L != 0L || endMillis % 86_400_000L != 0L)) unsupported = true
        val end = endMillis?.let { EventTime(it, allDay,
            if (allDay) "UTC" else GoogleCalendarApi.zoneOf(text(Events.EVENT_END_TIMEZONE) ?: start.zone, start.zone)) }
        var master = text(Events.ORIGINAL_SYNC_ID)
        val parentId = row.getAsLong(Events.ORIGINAL_ID)
        val parent = parentId?.let { snapshot(number(Events.CALENDAR_ID), it) }
            ?: master?.let { owned(number(Events.CALENDAR_ID), it)?.first }?.let { snapshot(number(Events.CALENDAR_ID), it) }
        if (master == null) master = parent?.row?.getAsString(Events._SYNC_ID)
        val original = row.getAsLong(Events.ORIGINAL_INSTANCE_TIME)?.let {
            val originalAllDay = number(Events.ORIGINAL_ALL_DAY) != 0L
            EventTime(it, originalAllDay, if (originalAllDay) "UTC" else
                parent?.row?.getAsString(Events.EVENT_TIMEZONE)?.let { zone -> GoogleCalendarApi.zoneOf(zone, start.zone) } ?: start.zone)
        }
        if (remote == null && original != null && parent != null) {
            // Android inserts a changed occurrence as a new row, without Google's instance id or etag.
            // The engine resolves the immutable original occurrence with events.instances before patching it.
            val parentBase = parent.row.getAsString(Events.SYNC_DATA3)?.let { CalendarEventCodec.decode(JSONObject(it)) }
            base = parentBase?.takeIf { master != null && it.start != null && it.end != null }?.let {
                it.copy(id = "", masterId = master, original = original, start = original,
                    end = original.copy(millis = original.millis + (it.end!!.millis - it.start!!.millis)),
                    recurrence = emptyList(), cancelled = false)
            }
        }
        // Every reminder method Google keeps (annh.v): popups (and the provider's default/SMS methods) are popups, e-mail and
        // alarm reminders are their own. A row of the provider's default minutes is the calendar's default reminders.
        val activeReminders = if (number(Events.HAS_ALARM) == 0L) emptyList() else snapshot.reminders
        val popups = mutableListOf<Int>()
        val others = mutableListOf<CalendarReminder>()
        var defaultRows = 0
        for (reminder in activeReminders) {
            val method = reminder.getAsInteger(Reminders.METHOD) ?: Reminders.METHOD_DEFAULT
            val minutes = reminder.getAsInteger(Reminders.MINUTES) ?: Reminders.MINUTES_DEFAULT
            when {
                minutes == Reminders.MINUTES_DEFAULT -> {
                    defaultRows++
                    when (method) {
                        Reminders.METHOD_EMAIL -> others += calendar.defaultReminders.filter { it.method == CalendarReminder.EMAIL }
                        Reminders.METHOD_ALARM -> Unit
                        else -> popups += calendar.reminders
                    }
                }
                minutes !in 0..40320 -> unsupported = true
                method == Reminders.METHOD_EMAIL -> others += CalendarReminder(CalendarReminder.EMAIL, minutes)
                method == Reminders.METHOD_ALARM -> others += CalendarReminder(CalendarReminder.ALARM, minutes)
                else -> popups += minutes
            }
        }
        val reminderMinutes = popups.distinct().sorted()
        val otherReminders = others.distinct().sortedWith(compareBy({ it.method }, { it.minutes }))
        val emails = { list: List<CalendarReminder> -> list.filter { it.method == CalendarReminder.EMAIL }.map { it.minutes }.sorted() }
        val useDefaultReminders = defaultRows > 0 && defaultRows == activeReminders.size || base?.useDefaultReminders == true &&
            reminderMinutes == base.reminders.sorted() && emails(otherReminders) == emails(base.otherReminders)
        val extras = text(Events.SYNC_DATA6)?.let(::JSONObject)
        if (extras != null) for (column in extraColumns - supportedExtraColumns) {
            val expected = if (extras.isNull(column)) null else extras.get(column).toString()
            if (expected != row.getAsString(column)) unsupported = true
        }
        // Existing remote rows without a baseline must download first; an opaque dirty row is never guessed safe to replace.
        if (parentId != null && master == null || original != null && base == null) unsupported = true
        // A journaled create already has its client-assigned ID before its first server baseline. It is
        // still this account's local event, including while an acknowledged-create conflict is resolved.
        val ownCreate = base == null && remote != null && remote == text(Events.SYNC_DATA5) && text(Events.SYNC_DATA1) == MARKER
        // A Google event stored by download-only v1, which kept no synced copy, no organizer and no end zone.
        val legacyV1 = remote != null && base == null && !ownCreate
        if (extras == null) {
            val providerDefaults = extraValues(RemoteEvent("", "", "", "", "", null, null, emptyList(), null, null, false, emptyList()))
            val newOccurrence = remote == null && original != null && base != null
            val defaults = if (remote == null && base != null) extraValues(base) else providerDefaults
            // Unrepresented organizer/guest changes must never be cleared as if uploaded. An Etar "this event only"
            // insert omits guest-policy columns, so CalendarProvider2 fills provider defaults (1, 0, 1) instead of
            // copying the series' flags (e.g. guestsCanModify = 1): accept either the series' flags or provider defaults.
            for (column in extraColumns - supportedExtraColumns - Events.ORGANIZER) {
                val value = row.getAsString(column)
                if (value != defaults.getAsString(column) && (!newOccurrence || value != providerDefaults.getAsString(column))) {
                    unsupported = true
                }
            }
            val expectedOrganizer = defaults.getAsString(Events.ORGANIZER)
            // A new event's organizer is this calendar (its owner account, as apps read it) or the account itself, in a
            // secondary calendar as much as in the primary one. CalendarProvider gave v1's rows, which named none, the same
            // default (the calendar's owner account): that is no owner edit either.
            val ours = { organizer: String -> organizer.equals(calendar.id, ignoreCase = true) || organizer.equals(account.name, ignoreCase = true) }
            if (text(Events.ORGANIZER)?.let { it != expectedOrganizer && ((remote != null && !ownCreate && !legacyV1) || !ours(it)) } == true) unsupported = true
        }
        // v1 wrote no end zone; the start's zone stands in, and an upload keeps Google's (a flight's arrival zone).
        val endZoneUnset = legacyV1 && !allDay && text(Events.EVENT_END_TIMEZONE) == null
        val deleting = number(Events.DELETED) != 0L || row.getAsInteger(Events.STATUS) == Events.STATUS_CANCELED
        val event = RemoteEvent(id = remote.orEmpty(), etag = base?.etag ?: text(Events.SYNC_DATA2).orEmpty(),
            title = text(Events.TITLE).orEmpty(), description = text(Events.DESCRIPTION).orEmpty(), location = text(Events.EVENT_LOCATION).orEmpty(),
            start = start, end = end, recurrence = recurrence, masterId = master, original = original,
            cancelled = deleting,
            reminders = reminderMinutes, sequence = base?.sequence ?: 0,
            useDefaultReminders = useDefaultReminders,
            creationId = text(Events.SYNC_DATA5)?.takeIf { it != FAILED_CREATE }, raw = base?.raw,
            visibility = when (number(Events.ACCESS_LEVEL).toInt()) {
                Events.ACCESS_CONFIDENTIAL -> "confidential"; Events.ACCESS_PRIVATE -> "private"; Events.ACCESS_PUBLIC -> "public"; else -> "default"
            },
            // Google has busy and free only (allowedAvailability "0,1"); the provider's tentative availability is busy.
            transparency = if (number(Events.AVAILABILITY).toInt() == Events.AVAILABILITY_FREE) "transparent" else "opaque",
            status = if (row.getAsInteger(Events.STATUS) == Events.STATUS_TENTATIVE) "tentative" else "confirmed",
            colorId = colorId(row, base),
            attendees = attendees(calendar, snapshot, base, remote == null && original != null),
            attendeesOmitted = base?.attendeesOmitted ?: false,
            otherReminders = otherReminders)
            .let { properties(it, snapshot, base, remote == null && original != null) }
        // A pre-baseline remote row came from download-only v1 (which wrote neither guests, colours, non-popup reminders,
        // extended properties nor visibility/availability): restrict its represented fields so upgrading to two-way never
        // PATCHes empty defaults over live server fields when the etag also moved.
        val represented = if (legacyV1) CalendarEventFields.V1 else CalendarEventFields.ALL
        return LocalEvent(id = snapshot.id, event = event, deleted = event.cancelled, dirty = number(Events.DIRTY) != 0L,
            base = base, pending = pending, fingerprint = snapshot.fingerprint, unsupported = unsupported, observed = event,
            represented = represented, endZoneUnset = endZoneUnset)
    }
    /** EVENT_COLOR_KEY as Google's colorId; a colour an app set without a key is matched to the palette. A colour Google's
     * API cannot carry (outside its palette) keeps the synced one. */
    private fun colorId(row: ContentValues, base: RemoteEvent?): String? {
        val key = row.getAsString(Events.EVENT_COLOR_KEY)?.takeIf(String::isNotBlank)
        val color = row.getAsInteger(Events.EVENT_COLOR)
        return when {
            key != null && key in GoogleCalendarColors.event -> key
            key == null && color == null -> base?.colorId?.takeIf { it !in GoogleCalendarColors.event }
            key == null -> GoogleCalendarColors.event.entries.firstOrNull { it.value == color }?.key ?: base?.colorId
            else -> base?.colorId
        }
    }
    /**
     * The guests as the phone has them. The row with the calendar's owner account is this account's own entry (it carries
     * Google's address for it again, so it matches Google's copy); an RSVP is a change of that row (CalendarProvider refuses
     * selfAttendeeStatus in an event update and keeps it from that row). A changed occurrence Android created without guest
     * rows has its series' guests, with the occurrence's own response. One created with guest rows ([occurrenceGuests])
     * changes its series' guests only where its rows say something.
     */
    private fun attendees(calendar: RemoteCalendar, snapshot: Snapshot, base: RemoteEvent?, newOccurrence: Boolean): List<RemoteAttendee> {
        val baseSelf = base?.attendees?.firstOrNull { it.self }
        val selfStatus = snapshot.row.getAsInteger(Events.SELF_ATTENDEE_STATUS)?.takeIf { it in RESPONSE_CODES }?.let(::response)
        if (snapshot.attendees.isEmpty() && newOccurrence) return base?.attendees.orEmpty().map {
            if (it.self && selfStatus != null) it.copy(responseStatus = selfStatus) else it
        }
        val attendees = snapshot.attendees.map { row ->
            val email = row.getAsString(Attendees.ATTENDEE_EMAIL).orEmpty()
            // A guest Google knows only by profile, also when an app copied its row without the identity (Etar does).
            val id = row.getAsString(Attendees.ATTENDEE_IDENTITY)?.takeIf { it.startsWith(GPROFILE) }?.removePrefix(GPROFILE)?.takeIf(String::isNotBlank)
                ?: email.takeIf { it.endsWith(PROFILE_DOMAIN, ignoreCase = true) }?.dropLast(PROFILE_DOMAIN.length)?.takeIf(String::isNotBlank)
            val self = email.equals(calendar.id, ignoreCase = true)
            val type = row.getAsInteger(Attendees.ATTENDEE_TYPE)
            RemoteAttendee(email = when {
                    self -> baseSelf?.email ?: email
                    id != null && email.endsWith(PROFILE_DOMAIN, ignoreCase = true) -> ""
                    else -> email
                }, displayName = row.getAsString(Attendees.ATTENDEE_NAME).orEmpty(),
                responseStatus = response(row.getAsInteger(Attendees.ATTENDEE_STATUS)),
                optional = type == Attendees.TYPE_OPTIONAL, resource = type == Attendees.TYPE_RESOURCE,
                organizer = row.getAsInteger(Attendees.ATTENDEE_RELATIONSHIP) == Attendees.RELATIONSHIP_ORGANIZER,
                self = self, id = id ?: if (self) baseSelf?.id else null)
        }
        if (newOccurrence && base != null) return occurrenceGuests(base.attendees, snapshot.attendees.zip(attendees), selfStatus)
        return attendees
    }
    /**
     * The guests of a changed occurrence Android created with guest rows of its own. Etar saves "this event only" as a new
     * event with every other guest as required, without a response or relationship and without this account's own entry: its
     * rows only say who is invited. So the series' guests stand, and the rows change them only where they say something:
     * a guest left out is removed, a new one added, a real response (not ATTENDEE_STATUS_NONE), an optional or resource type
     * and the organizer relationship are taken; this account's entry stays, with the response of its own row if there is one.
     */
    private fun occurrenceGuests(series: List<RemoteAttendee>, rows: List<Pair<ContentValues, RemoteAttendee>>,
        selfStatus: String?): List<RemoteAttendee> {
        val byKey = rows.filter { !it.second.self }.associateBy { it.second.key }
        val selfRow = rows.firstOrNull { it.second.self }
        fun status(row: ContentValues) = row.getAsInteger(Attendees.ATTENDEE_STATUS)?.takeIf { it in RESPONSE_CODES }?.let(::response)
        val merged = series.mapNotNull { guest ->
            if (guest.self) return@mapNotNull guest.copy(responseStatus = selfRow?.let { status(it.first) } ?: selfStatus ?: guest.responseStatus)
            val (row, phone) = byKey[guest.key] ?: return@mapNotNull null
            val type = row.getAsInteger(Attendees.ATTENDEE_TYPE)
            guest.copy(responseStatus = status(row) ?: guest.responseStatus,
                optional = if (type == Attendees.TYPE_OPTIONAL || type == Attendees.TYPE_RESOURCE) phone.optional else guest.optional,
                resource = if (type == Attendees.TYPE_OPTIONAL || type == Attendees.TYPE_RESOURCE) phone.resource else guest.resource,
                organizer = phone.organizer || guest.organizer,
                displayName = phone.displayName.ifBlank { guest.displayName }, id = phone.id ?: guest.id)
        }
        val known = series.map { it.key }.toSet()
        return merged + rows.map { it.second }.filter { !it.self && it.key !in known }
    }
    /** The "shared:", "private:", and unprefixed app extended properties (like Etar's URL) and Meet link (annh.u). A changed
     * occurrence Android created has its series' properties, as it has its guests, with its own property rows on top: Etar
     * copies only its URL property to "this event only", so a series property without a row is not removed. */
    private fun properties(event: RemoteEvent, snapshot: Snapshot, base: RemoteEvent?, newOccurrence: Boolean): RemoteEvent {
        val series = base?.takeIf { newOccurrence }
        val shared = sortedMapOf<String, String>()
        val private = sortedMapOf<String, String>()
        var hangoutLink: String? = null
        for (row in snapshot.properties) {
            val name = row.getAsString(ExtendedProperties.NAME) ?: continue
            val value = row.getAsString(ExtendedProperties.VALUE).orEmpty()
            when {
                name.startsWith(SHARED) -> shared[name.removePrefix(SHARED)] = value
                // Alarms are the reminder rows; a stray alarm property is not the owner's.
                name.startsWith(PRIVATE) -> name.removePrefix(PRIVATE).takeIf { !it.startsWith(ALARM_PREFIX) }?.let { private[it] = value }
                name == HANGOUT_LINK -> hangoutLink = value
                // As Google's adapter (annh.u): an unprefixed app property (such as Etar's URL) maps to private.
                name !in RESERVED_PROPERTIES && !name.startsWith(ALARM_PREFIX) -> private[name] = value
            }
        }
        if (series != null) return event.copy(sharedProperties = series.sharedProperties + shared,
            privateProperties = series.privateProperties + private, hangoutLink = hangoutLink ?: series.hangoutLink)
        return event.copy(sharedProperties = shared, privateProperties = private, hangoutLink = hangoutLink ?: base?.hangoutLink)
    }
    private fun assertions(snapshot: Snapshot): List<ContentProviderOperation> = buildList {
        add(ContentProviderOperation.newAssertQuery(sync(Events.CONTENT_URI)).withSelection("${Events._ID}=? AND ${Events.CALENDAR_ID}=?",
            arrayOf(snapshot.id.toString(), snapshot.row.getAsString(Events.CALENDAR_ID))).withValues(snapshot.row).withExpectedCount(1).build())
        fun children(uri: Uri, owner: String, values: List<ContentValues>) {
            add(ContentProviderOperation.newAssertQuery(sync(uri)).withSelection("$owner=?", arrayOf(snapshot.id.toString()))
                .withExpectedCount(values.size).build())
            // Item URI qualifies _id inside CalendarProvider2 (its Attendees query joins Events and Calendars, where an
            // unqualified WHERE _id=? fails with SQLiteException: ambiguous column name: _id).
            for (row in values) add(ContentProviderOperation.newAssertQuery(sync(ContentUris.withAppendedId(uri, row.getAsLong("_id"))))
                .withSelection("$owner=?", arrayOf(snapshot.id.toString()))
                .withValues(ContentValues(row).apply { remove("_id") }).withExpectedCount(1).build())
        }
        children(Reminders.CONTENT_URI, Reminders.EVENT_ID, snapshot.reminders)
        children(Attendees.CONTENT_URI, Attendees.EVENT_ID, snapshot.attendees)
        children(ExtendedProperties.CONTENT_URI, ExtendedProperties.EVENT_ID, snapshot.properties)
    }
    override fun begin(calendar: RemoteCalendar, existing: LocalEvent, pending: JSONObject): LocalEvent {
        check(uploadAllowed(calendar))
        val current = requireNotNull(snapshot(requireNotNull(calendarId(calendar)), existing.id))
        check(current.fingerprint == existing.fingerprint) { "Calendar event changed before upload" }
        val values = ContentValues().apply {
            put(Events.SYNC_DATA1, MARKER)
            put(Events.SYNC_DATA4, JSONObject(pending.toString()).apply {
                if (optString("kind") == "conflict") put("holdGeneration", prefs.conflictResolutionGeneration)
                else if (!has("providerSnapshot")) {
                    // Persist the actual provider revision, not a rebased upload intent or a copy read after a lost
                    // reply. Exclude sync columns so retries never recursively embed another mutation journal.
                    put("providerSnapshot", JSONObject().put("event", CalendarEventCodec.encode(local(calendar, current).event))
                        .put("row", json(ContentValues(current.row).apply { syncColumns.forEach(::remove) }))
                        .put(TABLE_REMINDERS, JSONArray(current.reminders.map { json(it) }))
                        .put(TABLE_ATTENDEES, JSONArray(current.attendees.map { json(it) }))
                        .put(TABLE_PROPERTIES, JSONArray(current.properties.map { json(it) })))
                }
            }.toString())
            if (pending.optString("kind") == "create") {
                put(Events._SYNC_ID, pending.getString("id"))
                put(Events.SYNC_DATA5, pending.getString("creationId"))
            }
        }
        val operations = ArrayList(assertions(current))
        operations += ContentProviderOperation.newUpdate(sync(Events.CONTENT_URI)).withSelection("${Events._ID}=?",
            arrayOf(existing.id.toString())).withValues(values).withExpectedCount(1).build()
        provider.applyBatch(operations)
        return local(calendar, requireNotNull(snapshot(requireNotNull(calendarId(calendar)), existing.id)))
    }
    override fun rejected(calendar: RemoteCalendar, existing: LocalEvent) {
        check(prefs.mayWrite)
        val current = snapshot(requireNotNull(calendarId(calendar)), existing.id) ?: return
        val operations = ArrayList(assertions(current))
        operations += ContentProviderOperation.newUpdate(sync(Events.CONTENT_URI)).withSelection("${Events._ID}=?",
            arrayOf(existing.id.toString())).withValues(ContentValues().apply {
                putNull(Events.SYNC_DATA4)
                if (current.row.getAsString(Events.SYNC_DATA4)?.let(::JSONObject)?.optString("kind") == "create" &&
                    current.row.getAsString(Events.SYNC_DATA3) == null) {
                    // A definitive rejection (or cancellation before send) has no cloud effect. The corrected row is a create again.
                    putNull(Events._SYNC_ID); putNull(Events.SYNC_DATA5)
                }
            }).withExpectedCount(1).build()
        provider.applyBatch(operations)
    }
    /** Nothing waits for the owner any more: a row an earlier version held is settled the way Google's adapter settles a
     * concurrent edit, the phone's changed fields on top of Google's copy. */
    override fun conflictChoice(calendar: RemoteCalendar, existing: LocalEvent) = CalendarConflictChoice.LOCAL
    /**
     * Google refused this row for good (or it cannot be sent): as Google's adapter (annh.c, other 4xx), the row stops being a
     * change and keeps the phone's values, so it is not sent again on every sync; Google's next change to the event replaces
     * it. A row that never reached Google becomes a plain local event (no Google id, not ours to prune), sent again only
     * once the owner changes it, and marked [FAILED_CREATE] so no hand-over removes it, in download only as well. A row
     * changed again since keeps that change for the next sync.
     */
    override fun uploadFailed(calendar: RemoteCalendar, existing: LocalEvent, status: Int) {
        check(prefs.mayWrite)
        val calendarId = requireNotNull(calendarId(calendar))
        val current = snapshot(calendarId, existing.id) ?: return
        // A changed occurrence whose series has no Google copy yet (a new series uploads first, an old one downloads its
        // baseline first) waits for it, as Google's adapter skips an exception without original_sync_id: it stays dirty.
        val waiting = status == 0 && existing.event.original != null && (existing.event.masterId == null || existing.base == null)
        if (current.fingerprint != existing.fingerprint || waiting) {
            if (current.row.getAsString(Events.SYNC_DATA4) != null) rejected(calendar, existing)
            return
        }
        val remote = current.row.getAsString(Events._SYNC_ID)?.takeIf(String::isNotBlank)
        val neverCreated = current.row.getAsString(Events.SYNC_DATA3) == null &&
            (remote == null || remote == current.row.getAsString(Events.SYNC_DATA5))
        val operations = ArrayList(assertions(current))
        operations += ContentProviderOperation.newUpdate(sync(Events.CONTENT_URI)).withSelection("${Events._ID}=? AND ${Events.CALENDAR_ID}=?",
            arrayOf(existing.id.toString(), calendarId.toString())).withValues(ContentValues().apply {
                put(Events.DIRTY, 0); putNull(Events.SYNC_DATA4)
                if (neverCreated) { putNull(Events._SYNC_ID); put(Events.SYNC_DATA5, FAILED_CREATE); putNull(Events.SYNC_DATA1) }
            }).withExpectedCount(1).build()
        provider.applyBatch(operations)
    }
    override fun hydrate(calendar: RemoteCalendar, existing: LocalEvent, remote: RemoteEvent): LocalEvent {
        check(prefs.mayWrite && existing.event.id == remote.id && existing.event.etag == remote.etag)
        val calendarId = requireNotNull(calendarId(calendar))
        val current = requireNotNull(snapshot(calendarId, existing.id))
        check(current.fingerprint == existing.fingerprint)
        // v1 wrote no guests, colour, tentative status, e-mail or alarm reminders and no extended properties: its copy is
        // compared as v1 represented Google's, so their absence is never read as the owner removing them. The upload's
        // acknowledgement then writes Google's whole copy.
        val legacy = remote.copy(status = "confirmed", colorId = null, attendees = emptyList(), attendeesOmitted = false,
            otherReminders = emptyList(), sharedProperties = emptyMap(), privateProperties = emptyMap(), hangoutLink = null)
        val values = ContentValues().apply {
            put(Events.SYNC_DATA3, CalendarEventCodec.encode(legacy).toString())
            // v1 never mapped privacy/availability or the end zone. Its provider defaults cannot mean an owner edit.
            val metadata = extraValues(remote)
            put(Events.ACCESS_LEVEL, metadata.getAsInteger(Events.ACCESS_LEVEL))
            put(Events.AVAILABILITY, metadata.getAsInteger(Events.AVAILABILITY))
            if (current.row.getAsString(Events.EVENT_END_TIMEZONE).isNullOrBlank()) put(Events.EVENT_END_TIMEZONE, remote.end?.zone)
            // v1 downloads left unrepresented fields at provider defaults; don't bless an unsupported local edit. v1 named no
            // organizer, so CalendarProvider filled in this calendar (its owner account) or the account: that default is
            // the synced value, not an owner edit.
            val extras = extraValues(remote.copy(raw = null))
            current.row.getAsString(Events.ORGANIZER)?.takeIf { it.isNotBlank() &&
                (it.equals(calendar.id, ignoreCase = true) || it.equals(account.name, ignoreCase = true)) }
                ?.let { extras.put(Events.ORGANIZER, it) }
            put(Events.SYNC_DATA6, json(extras).toString())
        }
        if (remote.useDefaultReminders && existing.event.reminders.sorted() != remote.reminders.sorted()) {
            // Calendar defaults may change without changing this event's etag. The old materialized alarms are ambiguous:
            // held once, then settled like any held row (the phone's reminders win).
            val normalized = current.copy(row = ContentValues(current.row).apply { putAll(values) })
            values.put(Events.SYNC_DATA4, JSONObject().put("kind", "conflict").put("id", remote.id)
                .put("fingerprint", normalized.fingerprint).put("holdGeneration", prefs.conflictResolutionGeneration)
                .put("reason", "legacy-reminders").toString())
        }
        val operations = ArrayList(assertions(current))
        operations += ContentProviderOperation.newUpdate(sync(Events.CONTENT_URI)).withSelection("${Events._ID}=?",
            arrayOf(existing.id.toString())).withValues(values).withExpectedCount(1).build()
        provider.applyBatch(operations)
        return local(calendar, requireNotNull(snapshot(calendarId, existing.id)))
    }
    override fun acknowledge(calendar: RemoteCalendar, existing: LocalEvent, remote: RemoteEvent?): Boolean {
        check(prefs.mayWrite)
        val calendarId = requireNotNull(calendarId(calendar))
        val current = snapshot(calendarId, existing.id) ?: return false
        if (remote == null) {
            if (current.fingerprint != existing.fingerprint || !existing.deleted) return false
            removeLocal(calendar, existing)
            return true
        }
        if (current.fingerprint == existing.fingerprint) return write(calendar, remote, existing.id, current)
        val dispatched = existing.pending?.optJSONObject("providerSnapshot")
        // An old journal cannot reconstruct which edits followed dispatch: the row is held once and then settled with the
        // phone's changed fields on top of Google's copy ([conflictChoice]), never left in recovery.
        if (existing.pending != null && dispatched == null)
            return holdAcknowledgement(calendarId, current, remote, "missing-provider-snapshot")
        val sent = dispatched?.getJSONObject("event")?.let(CalendarEventCodec::decode) ?: existing.observed ?: existing.event
        val currentEvent = local(calendar, current).event
        // The phone's fields changed after dispatch win; Google's copy gives every other field, merging guests and
        // extended properties item by item so Google-added items stay in the provider alongside the new baseline.
        val merged = CalendarEventMerge.acknowledge(sent, currentEvent, remote)
        fun rows(list: List<ContentValues>) = JSONArray(list.map { json(it) }).toString()
        fun changed(vararg fields: String) = CalendarEventFields.changed(currentEvent, sent, fields.toSet()).isNotEmpty()
        // Keep the phone's raw reminder rows only when a post-dispatch edit uses a provider-only shape (MINUTES_DEFAULT,
        // out-of-range minutes, or rows kept while HAS_ALARM=0) that reminderRows(merged) cannot represent verbatim.
        val keep = buildSet {
            val remindersChanged = if (dispatched == null) {
                changed(CalendarEventFields.REMINDERS, CalendarEventFields.OTHER_REMINDERS, CalendarEventFields.ALARM_REMINDERS)
            } else rows(current.reminders) != dispatched.getJSONArray(TABLE_REMINDERS).toString() ||
                current.row.getAsInteger(Events.HAS_ALARM) != dispatched.getJSONObject("row").optInt(Events.HAS_ALARM)
            if (remindersChanged) {
                val special = (current.row.getAsInteger(Events.HAS_ALARM) ?: 0) == 0 && current.reminders.isNotEmpty() ||
                    current.reminders.any { (it.getAsInteger(Reminders.MINUTES) ?: Reminders.MINUTES_DEFAULT) !in 0..40320 }
                if (special) add(TABLE_REMINDERS)
            }
        }
        // Merge unchanged fields from Google, retain later local edits, and keep the actual response as the
        // next baseline. Reproject temporal fields together so DTEND/DURATION stay consistent with recurrence.
        write(calendar, merged, existing.id, current, Acknowledgement(remote, current, dispatched?.getJSONObject("row"), keep))
        return false
    }
    private fun holdAcknowledgement(calendarId: Long, current: Snapshot, remote: RemoteEvent, reason: String): Boolean {
        check(prefs.mayWrite)
        val journal = current.row.getAsString(Events.SYNC_DATA4)?.let(::JSONObject) ?: JSONObject()
        journal.put("kind", "conflict").put("id", remote.id).put("fingerprint", current.fingerprint)
            .put("holdGeneration", prefs.conflictResolutionGeneration).put("reason", reason).put("acknowledged", true)
            // The server already committed this mutation. Even a create now refers to an existing event;
            // Keep phone changes must conditionally update that ID, never allocate a duplicate create.
            .put("operation", "update")
        val operations = ArrayList(assertions(current))
        operations += ContentProviderOperation.newUpdate(sync(Events.CONTENT_URI))
            .withSelection("${Events._ID}=? AND ${Events.CALENDAR_ID}=?", arrayOf(current.id.toString(), calendarId.toString()))
            .withValue(Events.SYNC_DATA4, journal.toString()).withExpectedCount(1).build()
        provider.applyBatch(operations)
        return false
    }
    /**
     * The row leaves the phone as the sync adapter. A series takes its occurrences with it: Google deleted it or no longer has
     * it, so none of them can sync again (the uploader settles an occurrence the phone changed before its series). An
     * occurrence or single event has nothing that depends on it.
     */
    override fun removeLocal(calendar: RemoteCalendar, existing: LocalEvent) {
        check(prefs.mayWrite)
        val calendarId = requireNotNull(calendarId(calendar))
        val current = snapshot(calendarId, existing.id) ?: return
        check(current.fingerprint == existing.fingerprint) { "Calendar event changed during deletion" }
        val operations = ArrayList(assertions(current))
        if (existing.event.masterId == null && current.row.getAsLong(Events.ORIGINAL_INSTANCE_TIME) == null)
            operations += ContentProviderOperation.newDelete(sync(Events.CONTENT_URI)).withSelection(
                "${Events.CALENDAR_ID}=? AND (${Events.ORIGINAL_SYNC_ID}=? OR ${Events.ORIGINAL_ID}=?)",
                childArgs(calendarId, existing.event.id, existing.id)).build()
        operations += ContentProviderOperation.newDelete(sync(Events.CONTENT_URI)).withSelection("${Events._ID}=? AND ${Events.CALENDAR_ID}=?",
            arrayOf(existing.id.toString(), calendarId.toString())).withExpectedCount(1).build()
        provider.applyBatch(operations)
    }
    private fun extraValues(event: RemoteEvent) = ContentValues().apply {
        val raw = event.raw?.let(::JSONObject)
        put(Events.ACCESS_LEVEL, when (event.visibility) {
            "confidential" -> Events.ACCESS_CONFIDENTIAL; "private" -> Events.ACCESS_PRIVATE; "public" -> Events.ACCESS_PUBLIC; else -> Events.ACCESS_DEFAULT
        })
        put(Events.AVAILABILITY, if (event.transparency == "transparent") Events.AVAILABILITY_FREE else Events.AVAILABILITY_BUSY)
        put(Events.ORGANIZER, raw?.optJSONObject("organizer")?.optString("email")?.takeIf(String::isNotBlank))
        put(Events.GUESTS_CAN_INVITE_OTHERS, if (raw?.optBoolean("guestsCanInviteOthers", true) != false) 1 else 0)
        put(Events.GUESTS_CAN_MODIFY, if (raw?.optBoolean("guestsCanModify", false) == true) 1 else 0)
        put(Events.GUESTS_CAN_SEE_GUESTS, if (raw?.optBoolean("guestsCanSeeOtherGuests", true) != false) 1 else 0)
    }
    companion object {
        const val MARKER = "cyclon-calendar-v1"
        /** SYNC_DATA5 of an event Google refused to create ([uploadFailed]): it is on this phone only. */
        const val FAILED_CREATE = "cyclon-calendar-failed-create"
        /** Bumped when the store writes more of Google's event: every calendar downloads in full once ([checkpoint]). */
        private const val BASELINE_VERSION = "two-way-v3"
        private const val TABLE_REMINDERS = "reminders"
        private const val TABLE_ATTENDEES = "attendees"
        private const val TABLE_PROPERTIES = "properties"
        private const val SHARED = "shared:"
        private const val PRIVATE = "private:"
        private const val HANGOUT_LINK = "hangoutLink"
        /** Google Calendar adapter's reserved unprefixed extended-property names (jut.a), not uploaded as private keys. */
        private val RESERVED_PROPERTIES = setOf("organizer", "iCalUid", "sequenceNumber", HANGOUT_LINK, "includeHangout",
            "conferenceData", "secretEvent", "endTimeUnspecified", "locationExtra", "participantStatusExtra",
            "associatedContactsExtra", "titleContactsExtra", "attachmentsExtra", "clearDefaultReminders", "shouldCreateEvent", "cc:mark")
        /** Google's private alarm properties (`alarmReminder-<n>`); on the phone they are METHOD_ALARM reminders. */
        private const val ALARM_PREFIX = "alarmReminder"
        /** A guest Google knows only by profile: its address and identity as Google's adapter writes them. */
        private const val PROFILE_DOMAIN = "@profile.calendar.google.com"
        private const val GPROFILE = "gprofile:"
        /** Google's calendar ids are addresses ("…@gmail.com", "…@group.calendar.google.com", "…#holiday@group.v.calendar.google.com"). */
        private val GOOGLE_CALENDAR_ID = Regex("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")
        private val RESPONSE_CODES = setOf(Attendees.ATTENDEE_STATUS_ACCEPTED, Attendees.ATTENDEE_STATUS_DECLINED,
            Attendees.ATTENDEE_STATUS_INVITED, Attendees.ATTENDEE_STATUS_TENTATIVE)
        /** annh: needsAction 3 (INVITED), accepted 1, declined 2, tentative 4. */
        private fun attendeeStatus(response: String) = when (response) {
            "accepted" -> Attendees.ATTENDEE_STATUS_ACCEPTED; "declined" -> Attendees.ATTENDEE_STATUS_DECLINED
            "tentative" -> Attendees.ATTENDEE_STATUS_TENTATIVE; else -> Attendees.ATTENDEE_STATUS_INVITED
        }
        private fun response(code: Int?) = when (code) {
            Attendees.ATTENDEE_STATUS_ACCEPTED -> "accepted"; Attendees.ATTENDEE_STATUS_DECLINED -> "declined"
            Attendees.ATTENDEE_STATUS_TENTATIVE -> "tentative"; else -> "needsAction"
        }
        private val recurrenceColumns = listOf("RRULE:" to Events.RRULE, "RDATE:" to Events.RDATE, "EXRULE:" to Events.EXRULE, "EXDATE:" to Events.EXDATE)
        private val extraColumns = setOf(Events.ACCESS_LEVEL, Events.AVAILABILITY, Events.ORGANIZER,
            Events.GUESTS_CAN_INVITE_OTHERS, Events.GUESTS_CAN_MODIFY, Events.GUESTS_CAN_SEE_GUESTS)
        private val supportedExtraColumns = setOf(Events.ACCESS_LEVEL, Events.AVAILABILITY)
        private val syncColumns = setOf(Events._SYNC_ID, Events.SYNC_DATA1, Events.SYNC_DATA2, Events.SYNC_DATA3,
            Events.SYNC_DATA4, Events.SYNC_DATA5, Events.SYNC_DATA6)
        private val eventColumns = (listOf(Events._ID, Events.CALENDAR_ID, Events.DIRTY, Events.DELETED, Events.TITLE, Events.DESCRIPTION,
            Events.EVENT_LOCATION, Events.DTSTART, Events.DTEND, Events.DURATION, Events.EVENT_TIMEZONE, Events.EVENT_END_TIMEZONE,
            Events.ALL_DAY, Events.STATUS, Events.HAS_ALARM, Events.ORIGINAL_ID, Events.ORIGINAL_SYNC_ID, Events.ORIGINAL_INSTANCE_TIME,
            Events.ORIGINAL_ALL_DAY, Events.EVENT_COLOR, Events.EVENT_COLOR_KEY, Events.HAS_ATTENDEE_DATA, Events.SELF_ATTENDEE_STATUS,
            Events.HAS_EXTENDED_PROPERTIES) + recurrenceColumns.map { it.second } + extraColumns + syncColumns).toTypedArray()
        private val reminderColumns = arrayOf(Reminders._ID, Reminders.EVENT_ID, Reminders.MINUTES, Reminders.METHOD)
        private val attendeeColumns = arrayOf(Attendees._ID, Attendees.EVENT_ID, Attendees.ATTENDEE_NAME, Attendees.ATTENDEE_EMAIL,
            Attendees.ATTENDEE_STATUS, Attendees.ATTENDEE_RELATIONSHIP, Attendees.ATTENDEE_TYPE, Attendees.ATTENDEE_IDENTITY,
            Attendees.ATTENDEE_ID_NAMESPACE)
        private val propertyColumns = arrayOf(ExtendedProperties._ID, ExtendedProperties.EVENT_ID, ExtendedProperties.NAME, ExtendedProperties.VALUE)
        private fun json(values: ContentValues) = JSONObject().apply {
            for (key in values.keySet().sorted()) put(key, values.get(key) ?: JSONObject.NULL)
        }
        /** CalendarProvider uses RFC2445 durations, including the common P3600S shorthand. */
        private fun durationMillis(value: String): Long {
            val match = Regex("P(?:(\\d+)W)?(?:(\\d+)D)?(?:T)?(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?").matchEntire(value)
                ?: throw IllegalArgumentException("Invalid calendar duration")
            val factors = listOf(604800L, 86400L, 3600L, 60L, 1L)
            val seconds = factors.indices.sumOf { index -> match.groupValues[index + 1].ifEmpty { "0" }.toLong() * factors[index] }
            require(seconds in 0..315_576_000)
            return seconds * 1000
        }
    }
}
