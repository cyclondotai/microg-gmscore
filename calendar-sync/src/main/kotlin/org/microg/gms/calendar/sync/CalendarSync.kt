/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.calendar.sync

import org.json.JSONObject
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * [method]: "popup", "email", or "alarm". Google keeps an alarm as the private extended property `alarmReminder-<n>` with
 * the minutes as its value (annh.v/annh.g), and Android stores it as Reminders.METHOD_ALARM.
 */
data class CalendarReminder(val method: String, val minutes: Int) {
    companion object {
        const val POPUP = "popup"
        const val EMAIL = "email"
        const val ALARM = "alarm"
    }
}
data class RemoteCalendar(val id: String, val title: String, val zone: String, val color: String,
    val reminders: List<Int>, val deleted: Boolean = false, val accessRole: String = "reader",
    val defaultReminders: List<CalendarReminder> = reminders.map { CalendarReminder("popup", it) },
    val selected: Boolean = true, val hidden: Boolean = false, val primary: Boolean = false,
    /** Google's own name of the calendar. [title] is the owner's summaryOverride when there is one (anlu.f). */
    val summary: String = title,
    /** Key of [color] in [GoogleCalendarColors.calendar], as Google sent it; null when it sent none. */
    val colorId: String? = null,
    /** calendarList categories, such as "family" or "migrated" (v3internal; absent from the public API). */
    val categories: List<String> = emptyList()) {
    val writable: Boolean get() = accessRole in setOf("owner", "writer")
    /** CalendarContract's access level for [accessRole], as Google's adapter writes it (anlu.e): FREEBUSY 100, READ 200,
     * EDITOR 600, OWNER 700; an unknown role is 0 (NONE). */
    val accessLevel: Int get() = when (accessRole) {
        "owner" -> 700; "writer" -> 600; "reader" -> 200; "freeBusyReader" -> 100; else -> 0
    }
    /** Public holiday calendars (lzk.a type 2). */
    val holiday: Boolean get() = id.endsWith("#holiday@group.v.calendar.google.com") || id.endsWith("@holiday.calendar.google.com")
    /** Google syncs these like owned calendars (anme.B). */
    val family: Boolean get() = categories.any { it == "family" || it == "migrated" }
    /** A calendar new to this phone syncs its events when the owner shows it in Google Calendar and owns or writes it, or it
     * is a holiday or family calendar (anme.B); the primary calendar always. The owner's later per-calendar choice on the
     * phone is kept. */
    val syncByDefault: Boolean get() = primary || selected && !hidden && (writable || holiday || family)
}
data class EventTime(val millis: Long, val allDay: Boolean, val zone: String)

/** One guest as Google lists it. [id] is Google's profile id; a guest without an e-mail address has only that. */
data class RemoteAttendee(val email: String, val displayName: String = "", val responseStatus: String = "needsAction",
    val optional: Boolean = false, val resource: Boolean = false, val organizer: Boolean = false, val self: Boolean = false,
    val id: String? = null) {
    /** Identity that matches the phone's copy of a guest to Google's: the e-mail (all the phone's Attendees table keeps),
     * else the profile id. */
    val key: String get() = email.trim().lowercase(Locale.ROOT).takeIf(String::isNotBlank)?.let { "email:$it" } ?: "id:$id"
    companion object {
        /** Google's response values (annh: needsAction 3, accepted 1, declined 2, tentative 4 in Attendees.ATTENDEE_STATUS). */
        val RESPONSES = setOf("needsAction", "accepted", "declined", "tentative")
    }
}

data class RemoteEvent(val id: String, val etag: String, val title: String, val description: String,
    val location: String, val start: EventTime?, val end: EventTime?, val recurrence: List<String>,
    val masterId: String?, val original: EventTime?, val cancelled: Boolean, val reminders: List<Int>,
    val sequence: Int = 0, val useDefaultReminders: Boolean = false, val creationId: String? = null, val raw: String? = null,
    val visibility: String = "default", val transparency: String = "opaque",
    /** "confirmed" or "tentative". A cancelled event or occurrence is [cancelled]; [apiStatus] is Google's full value. */
    val status: String = "confirmed",
    /** Key in [GoogleCalendarColors.event]; null: the calendar's colour. */
    val colorId: String? = null,
    val attendees: List<RemoteAttendee> = emptyList(),
    /** Google left guests out (more than maxAttendees, or guests this account may not see): [attendees] is only part of
     * the list, often just this account's own entry. Uploads never replace Google's list from such a copy. */
    val attendeesOmitted: Boolean = false,
    /** Reminders other than popups ("email", and Google's "alarm" reminders); popup minutes stay in [reminders]. While
     * [useDefaultReminders], these are the calendar's inherited non-popup defaults, as Google's adapter writes them. */
    val otherReminders: List<CalendarReminder> = emptyList(),
    val sharedProperties: Map<String, String> = emptyMap(),
    /** Private extended properties, without the `alarmReminder-<n>` ones (those are alarm entries in [otherReminders]). */
    val privateProperties: Map<String, String> = emptyMap(),
    /** Google Meet link (read-only; Google's adapter stores it as the extended property "hangoutLink"). */
    val hangoutLink: String? = null) {
    /** Attendees.HAS_ATTENDEE_DATA: whether [attendees] is Google's whole guest list. */
    val hasAttendeeData: Boolean get() = !attendeesOmitted
    val apiStatus: String get() = if (cancelled) "cancelled" else status
    /** Every reminder of the event: popups from [reminders], then [otherReminders]. */
    val reminderEntries: List<CalendarReminder> get() = reminders.map { CalendarReminder(CalendarReminder.POPUP, it) } + otherReminders
}
/** A provider snapshot; fingerprints are opaque to the engine and must include all local writable fields. */
data class LocalEvent(val id: Long, val event: RemoteEvent, val deleted: Boolean, val dirty: Boolean,
    val base: RemoteEvent?, val pending: JSONObject? = null, val fingerprint: String, val unsupported: Boolean = false,
    /** The actual provider projection, retained when conflict resolution rebases [event] into a virtual upload intent. */
    val observed: RemoteEvent? = null,
    /** The [CalendarEventFields] this projection carries faithfully. Only these are compared with [base] and uploaded; a
     * field the store does not read back keeps Google's value (a store that never writes guests must not upload "no
     * guests"). */
    val represented: Set<String> = CalendarEventFields.LEGACY,
    /** The row has no end zone of its own (download-only v1 never wrote EVENT_END_TIMEZONE): [event]'s end carries the start's
     * zone only as a stand-in, so an upload keeps Google's end zone (a flight's arrival zone) instead. */
    val endZoneUnset: Boolean = false)
data class CalendarPage(val calendars: List<RemoteCalendar>, val next: String?)
/** [unreadable]: ids of events on this page that could not be read; they are skipped, and kept if already stored. */
data class EventPage(val events: List<RemoteEvent>, val next: String?, val checkpoint: String?, val unreadable: List<String> = emptyList())
interface CalendarApi {
    fun calendars(page: String?): CalendarPage
    fun events(calendar: RemoteCalendar, checkpoint: String?, page: String?): EventPage
    /**
     * A full download ([checkpoint] null) asks only for events that end after [timeMin], like Google's adapter (now − 1 year,
     * anne). [timeMin] is the same on every page of one download and is never sent with a checkpoint, which the API refuses.
     */
    fun events(calendar: RemoteCalendar, checkpoint: String?, page: String?, timeMin: Long?): EventPage = events(calendar, checkpoint, page)
    fun get(calendar: RemoteCalendar, id: String): RemoteEvent? = error("Calendar writes unavailable")
    fun instance(calendar: RemoteCalendar, masterId: String, original: EventTime): RemoteEvent? = error("Calendar writes unavailable")
    fun create(calendar: RemoteCalendar, id: String, payload: JSONObject): RemoteEvent = error("Calendar writes unavailable")
    fun update(calendar: RemoteCalendar, id: String, etag: String, payload: JSONObject): RemoteEvent = error("Calendar writes unavailable")
    fun delete(calendar: RemoteCalendar, id: String, etag: String) { error("Calendar writes unavailable") }
}
enum class CalendarConflictChoice { HOLD, LOCAL, REMOTE }
interface CalendarStore {
    fun shouldSync(calendar: RemoteCalendar): Boolean = true
    fun calendar(calendar: RemoteCalendar)
    fun checkpoint(calendar: String): String?
    /** Return false when a locally changed row is retained rather than overwritten. */
    fun event(calendar: RemoteCalendar, event: RemoteEvent): Boolean
    fun reconcile(calendar: RemoteCalendar, present: Set<String>): Int
    /**
     * After a full download that asked only for events ending after [timeMin] (null: everything): a stored event that ended
     * before it was not asked for, so its absence is no deletion.
     */
    fun reconcile(calendar: RemoteCalendar, present: Set<String>, timeMin: Long?): Int = reconcile(calendar, present)
    fun checkpoint(calendar: String, value: String)
    fun reconcileCalendars(present: Set<String>) {}
    /** Return true when a full download of [calendar] must fetch all history (no timeMin window), e.g. replacing a
     * foreign copy on hand-back so older events still in Google are not lost when the old copy is removed. */
    fun fullHistory(calendar: RemoteCalendar): Boolean = false
    /** The run's complete calendar list from Google, before any calendar is synced. */
    fun calendarList(calendars: List<RemoteCalendar>) {}
    /** This run has stored [calendar]'s download (or it does not sync events): nothing of it is missing from the store. */
    fun calendarSynced(calendar: RemoteCalendar) {}
    /** As [calendarSynced], except for the events [keepRemoteIds] (Google ids this download could not read): another
     * copy of them on the phone is their only one, so it stays. */
    fun calendarSynced(calendar: RemoteCalendar, keepRemoteIds: Set<String>): Unit = calendarSynced(calendar)
    /** Only dirty rows or durable journals in this owned, selected calendar; missing rows are never deletions. */
    fun localEvents(calendar: RemoteCalendar): List<LocalEvent> = emptyList()
    fun uploadAllowed(calendar: RemoteCalendar): Boolean = false
    /**
     * A row held by an earlier version of this sync (journal kind "conflict"). The engine no longer holds rows itself: like
     * Google's adapter, the phone's changed fields win field by field and Google keeps its other changes. LOCAL resolves a
     * held row that way, REMOTE takes Google's copy, HOLD leaves it (it does not stop the calendar's checkpoint).
     */
    fun conflictChoice(calendar: RemoteCalendar, existing: LocalEvent): CalendarConflictChoice = CalendarConflictChoice.HOLD
    /** Legacy read-only rows may acquire a baseline only after direct GET proves their saved etag still current. */
    fun hydrate(calendar: RemoteCalendar, existing: LocalEvent, remote: RemoteEvent): LocalEvent = existing.copy(base = remote)
    /** Persist the complete journal before dispatch, without clearing dirty/deleted state. */
    fun begin(calendar: RemoteCalendar, existing: LocalEvent, pending: JSONObject): LocalEvent = error("Calendar writes unavailable")
    /** Update identity/baseline, but clear dirty only if the current fingerprint still equals the sent fingerprint. */
    fun acknowledge(calendar: RemoteCalendar, existing: LocalEvent, remote: RemoteEvent?): Boolean = error("Calendar writes unavailable")
    fun rejected(calendar: RemoteCalendar, existing: LocalEvent) { error("Calendar writes unavailable") }
    fun removeLocal(calendar: RemoteCalendar, existing: LocalEvent) { error("Calendar writes unavailable") }
    /**
     * Google refused this row for good ([status], a 4xx other than those the engine settles itself), or it cannot be sent
     * at all ([status] 0: [LocalEvent.unsupported], or a value the API cannot carry). Google's adapter then clears DIRTY and
     * keeps the phone's values (annh.c: "other 4xx"). The default only drops an unsent journal, so the row is tried again
     * on the next sync. Either way the row never stops other rows or the calendar's checkpoint.
     */
    fun uploadFailed(calendar: RemoteCalendar, existing: LocalEvent, status: Int) {
        if (existing.pending != null) rejected(calendar, existing)
    }
}
/**
 * [skipped]: events that could not be read; [failedCalendars]: calendars whose events could not be fetched or applied, and
 * [failure] the first of their errors (the others' counts still stand). [failedUploads]: phone changes Google refused or
 * that could not be sent; they are reported to the store ([CalendarStore.uploadFailed]) and stop nothing else.
 */
data class CalendarReport(val events: Int, val conflicts: Int, val skipped: Int = 0, val failedCalendars: Int = 0,
    val failure: Exception? = null, val uploaded: Int = 0, val uncertain: Int = 0, val failedUploads: Int = 0)

/** The owner turned synchronization off, or the sync was cancelled: stops the whole run, never one calendar. */
class SyncStopped : IllegalStateException("Calendar synchronization stopped")

/**
 * Events are applied page by page as they arrive, so a calendar of any size syncs; a full download asks only for events
 * that end within the last year or later, like Google's adapter. Missing owned rows are pruned only after a full download
 * completed. Each calendar stands alone: an event that cannot be read is skipped (a stored copy is kept) and a calendar
 * that fails leaves the others to sync, its error returned in the report. The account's authorization
 * ([CalendarRequestException.unauthorized]), rate limits and the owner's off switch still stop the whole run (thrown).
 */
class CalendarSync(private val api: CalendarApi, private val store: CalendarStore, private val enabled: () -> Boolean,
    private val uploadEnabled: () -> Boolean, private val clock: () -> Long = System::currentTimeMillis) {
    constructor(api: CalendarApi, store: CalendarStore, enabled: () -> Boolean) : this(api, store, enabled, { false })
    fun sync(): CalendarReport {
        fun consent() { if (!enabled()) throw SyncStopped() }
        val calendars = mutableListOf<RemoteCalendar>()
        var page: String? = null
        val seen = mutableSetOf<String>()
        do {
            consent()
            val response = api.calendars(page)
            calendars += response.calendars
            check(calendars.size <= 1000)
            page = response.next
            check(page == null || seen.add(page!!))
        } while (page != null)
        consent()
        store.calendarList(calendars.distinctBy { it.id }.filterNot { it.deleted })
        var count = 0
        var conflicts = 0
        var skipped = 0
        var uploaded = 0
        var uncertain = 0
        var failedUploads = 0
        var failedCalendars = 0
        var failure: Exception? = null
        for (calendar in calendars.distinctBy { it.id }.filterNot { it.deleted }) {
            consent()
            try {
                val (outcome, unreadable) = syncCalendar(calendar, ::consent)
                count += outcome.events; conflicts += outcome.conflicts; skipped += outcome.skipped
                uploaded += outcome.uploaded; uncertain += outcome.uncertain; failedUploads += outcome.failedUploads
                store.calendarSynced(calendar, unreadable)
            } catch (e: SyncStopped) { throw e
            } catch (e: InterruptedException) { throw e
            } catch (e: CalendarRequestException) {
                if (stopsRun(e)) throw e
                failedCalendars++
                if (failure == null || nonRetryable(failure!!) && !nonRetryable(e)) failure = e
            } catch (e: Exception) {
                failedCalendars++
                if (failure == null || nonRetryable(failure!!)) failure = e
            }
        }
        consent()
        store.reconcileCalendars(calendars.filterNot { it.deleted }.map { it.id }.toSet())
        return CalendarReport(count, conflicts, skipped, failedCalendars, failure, uploaded, uncertain, failedUploads)
    }

    /** One calendar's report, with the ids of the events its download could not read. */
    private fun syncCalendar(calendar: RemoteCalendar, consent: () -> Unit): Pair<CalendarReport, Set<String>> {
        // The calendar row comes first, as Google's adapter writes the calendar list before any events: a calendar new to
        // this phone starts with the owner's choice from Google (syncByDefault) and downloads only if that says so.
        store.calendar(calendar)
        if (!store.shouldSync(calendar)) return CalendarReport(0, 0) to emptySet()
        var checkpoint = store.checkpoint(calendar.id)
        val local = store.localEvents(calendar)
        check(local.map { it.id }.distinct().size == local.size) { "Duplicate local calendar row" }
        // Preserve local changes and ambiguous mutations until their journal is settled. Every upload reads Google's
        // current copy first, and its acknowledgement stores the server's revision, so nothing skipped here is lost.
        val localById = buildMap {
            for (row in local) (row.event.id.takeIf(String::isNotBlank) ?: row.pending?.optString("id")?.takeIf(String::isNotBlank))
                ?.let { put(it, row) }
        }
        val dirtyIds = localById.keys
        // Google revisions of changed rows this download skipped that the phone has not seen: an upload that fails clears
        // its row without storing them, so the checkpoint then stays and the next sync downloads them again.
        val skippedDirtyIds = mutableSetOf<String>()
        var stored = 0
        // Rows the store kept instead of Google's copy (or could not prune): the checkpoint stays, so Google sends them again.
        var retained = 0
        var reset = false
        val present = mutableSetOf<String>()
        val unreadable = mutableSetOf<String>()
        var nextCheckpoint: String
        var downloadTimeMin: Long? = null
        fun apply(event: RemoteEvent) {
            consent()
            localById[event.id]?.let { row ->
                if (event.etag.isBlank() || event.etag != (row.base?.etag ?: row.event.etag)) skippedDirtyIds += event.id
                return
            }
            if (store.event(calendar, event)) stored++ else retained++
        }
        while (true) {
            val timeMin = if (checkpoint == null && !store.fullHistory(calendar)) windowStart(clock()) else null
            downloadTimeMin = timeMin
            present.clear(); unreadable.clear(); skippedDirtyIds.clear()
            // Apply an exception as soon as its series has arrived in this download so large calendars do not buffer
            // every exception until the last page; only out-of-order exceptions wait for their master.
            val seenMasters = mutableSetOf<String>()
            val exceptions = mutableListOf<RemoteEvent>()
            try {
                val pages = mutableSetOf<String>()
                var page: String? = null
                var finalCheckpoint: String? = null
                do {
                    consent()
                    val response = api.events(calendar, checkpoint, page, timeMin)
                    unreadable += response.unreadable
                    for (event in response.events) {
                        present += event.id
                        if (event.masterId == null) {
                            apply(event)
                            seenMasters += event.id
                        } else if (event.masterId in seenMasters) {
                            apply(event)
                        } else {
                            exceptions += event
                        }
                    }
                    if (exceptions.isNotEmpty()) {
                        val ready = exceptions.iterator()
                        while (ready.hasNext()) {
                            val pending = ready.next()
                            if (pending.masterId in seenMasters) {
                                apply(pending)
                                ready.remove()
                            }
                        }
                    }
                    page = response.next
                    check(page == null || pages.add(page))
                    if (page == null) finalCheckpoint = response.checkpoint
                } while (page != null)
                for (event in exceptions) apply(event)
                nextCheckpoint = requireNotNull(finalCheckpoint?.takeIf { it.isNotBlank() })
                break
            } catch (e: CalendarRequestException) {
                if (e.status != 410 || checkpoint == null || reset) throw e
                // Fetch a replacement snapshot; local data is pruned only once it is complete.
                checkpoint = null
                reset = true
            }
        }
        unreadable -= present
        if (checkpoint == null) {
            consent()
            // An unreadable event is not deleted: a copy stored before stays until it can be read again. Nor is one that
            // ended before the download's window, which Google was not asked for.
            retained += store.reconcile(calendar, present + unreadable + dirtyIds, downloadTimeMin)
        }
        consent()
        val uploads = CalendarUploads(api, store, { enabled() && uploadEnabled() }).sync(calendar, unreadable)
        // Rows the uploader left (held, refused, unsupported) never stop the checkpoint: each upload reads Google's copy
        // first, so a later sync needs nothing from this download. A skipped event does not hold it either (that would
        // refetch the whole calendar on every sync): its stored copy stays, and Google returns it again once it changes.
        // Except a refused or failed upload of a row whose newer Google revision this download skipped: that revision is
        // not stored, so the next sync downloads it again.
        val consumed = skippedDirtyIds.any { it in uploads.failedIds }
        if (retained == 0 && uploads.uncertain == 0 && !consumed) store.checkpoint(calendar.id, nextCheckpoint)
        return CalendarReport(stored, retained + uploads.conflicts, unreadable.size, uploaded = uploads.uploaded,
            uncertain = uploads.uncertain, failedUploads = uploads.failed) to unreadable.toSet()
    }

    private fun stopsRun(e: CalendarRequestException) = e.unauthorized || e.status == 429 || e.rateLimited
    private fun nonRetryable(e: Exception) = e is CalendarRequestException && e.status in 400..499 && !stopsRun(e)

    companion object {
        /** Start of a full download's window: one year before [now] in UTC, as Google's adapter (anne: Time("UTC"), year--). */
        fun windowStart(now: Long): Long = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.US).run {
            timeInMillis = now
            add(Calendar.YEAR, -1)
            timeInMillis
        }
    }
}
