/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.calendar.sync

import org.json.JSONArray
import org.json.JSONObject
import org.microg.gms.calendar.sync.CalendarEventFields.ALARM_PREFIX
import org.microg.gms.calendar.sync.CalendarEventFields.ALARM_REMINDERS
import org.microg.gms.calendar.sync.CalendarEventFields.ATTENDEES
import org.microg.gms.calendar.sync.CalendarEventFields.COLOR
import org.microg.gms.calendar.sync.CalendarEventFields.CREATE_MARKER
import org.microg.gms.calendar.sync.CalendarEventFields.DESCRIPTION
import org.microg.gms.calendar.sync.CalendarEventFields.END
import org.microg.gms.calendar.sync.CalendarEventFields.EXTENDED_PROPERTIES
import org.microg.gms.calendar.sync.CalendarEventFields.LOCATION
import org.microg.gms.calendar.sync.CalendarEventFields.OTHER_REMINDERS
import org.microg.gms.calendar.sync.CalendarEventFields.RECURRENCE
import org.microg.gms.calendar.sync.CalendarEventFields.REMINDERS
import org.microg.gms.calendar.sync.CalendarEventFields.START
import org.microg.gms.calendar.sync.CalendarEventFields.STATUS
import org.microg.gms.calendar.sync.CalendarEventFields.SUMMARY
import org.microg.gms.calendar.sync.CalendarEventFields.TRANSPARENCY
import org.microg.gms.calendar.sync.CalendarEventFields.VISIBILITY
import java.io.IOException
import java.util.UUID

/**
 * Uploads the phone's changes the way Google's adapter does (annh.c): a PATCH of the fields the phone changed since the
 * last synced copy, against Google's current revision. The phone's changed fields win and Google keeps its other changes:
 * a concurrent edit (HTTP 412) is read again and the same fields re-sent. Google's refusal of one event settles that event
 * only (403 takes Google's copy back, or keeps a refused create on the phone; 404/410 drops it; other 4xx is reported to the
 * store); nothing is held for the owner, and no row stops other rows or the calendar's checkpoint. A refusal of the
 * account's authorization ([CalendarRequestException.unauthorized]) stops the run.
 */
internal class CalendarUploads(private val api: CalendarApi, private val store: CalendarStore,
    private val enabled: () -> Boolean) {
    /** [conflicts]: rows left for a later sync (held, not allowed now, or changing faster than they upload); [failed]: rows
     * Google refused or that could not be settled (see [CalendarStore.uploadFailed]), [failedIds] their Google ids. */
    data class Report(val uploaded: Int, val conflicts: Int, val uncertain: Int, val failed: Int = 0,
        val failedIds: Set<String> = emptySet())

    fun sync(calendar: RemoteCalendar, unreadable: Set<String>): Report = Run(calendar, unreadable).run()

    /** A value Google's API cannot carry: the row is reported, not sent. */
    private class Inexpressible(message: String) : IllegalArgumentException(message)

    private inner class Run(val calendar: RemoteCalendar, val unreadable: Set<String>) {
        var uploaded = 0; var conflicts = 0; var uncertain = 0; var failed = 0
        val failedIds = mutableSetOf<String>()
        /** Series the phone deletes that have phone changes to their occurrences, by Google id: whether Google has
         * accepted the series' delete in this run. Their occurrences are covered by it and send nothing of their own. */
        val seriesDeletes = mutableMapOf<String, Boolean>()
        /** Acknowledgements of deleted series, applied after their occurrences settled (the store keeps a series while a
         * changed occurrence still points at it). */
        val afterOccurrences = mutableListOf<Pair<LocalEvent, () -> Unit>>()

        fun allowed() = enabled() && calendar.writable && store.shouldSync(calendar) && store.uploadAllowed(calendar)

        fun run(): Report {
            val rows = store.localEvents(calendar).sortedBy { it.event.masterId != null }
            for (row in rows) if (row.event.masterId == null && row.event.id.isNotBlank() && deleting(row) &&
                rows.any { it.event.masterId == row.event.id && (it.dirty || it.pending != null) }) seriesDeletes[row.event.id] = false
            for (row in rows) {
                if (!row.dirty && row.pending == null) continue
                guarded(row) { process(row) }
            }
            for ((row, acknowledge) in afterOccurrences) guarded(row, acknowledge)
            return Report(uploaded, conflicts, uncertain, failed, failedIds)
        }

        /** Settles one row; only the owner's off switch, a lost connection, authorization and rate limits stop the run. */
        private fun guarded(row: LocalEvent, block: () -> Unit) {
            try { block() }
            catch (e: SyncStopped) { throw e }
            catch (e: InterruptedException) { throw e }
            catch (e: CalendarRequestException) {
                if (e.status !in 400..499 || stopsRun(e)) throw e
                // Google refuses to read this event (a GET outside a write): it cannot be uploaded now.
                fail(row); store.uploadFailed(calendar, row, e.status)
            }
            catch (e: IOException) { throw e }
            // A value Google's API cannot carry (an end before the start, a guest without address, …), found before
            // anything was sent.
            catch (e: Inexpressible) { fail(row); store.uploadFailed(calendar, row, 0) }
            // A store or response problem of this row alone, also after Google took the change (its journal, if any, is
            // read back next sync; the row is never reported as refused).
            catch (e: Exception) { fail(row) }
        }

        /** A row that could not be uploaded or settled now; its Google ids hold a checkpoint that skipped their revision. */
        private fun fail(row: LocalEvent) {
            failed++
            row.event.id.takeIf(String::isNotBlank)?.let(failedIds::add)
            row.pending?.optString("id")?.takeIf(String::isNotBlank)?.let(failedIds::add)
        }

        private fun stopsRun(e: CalendarRequestException) = e.unauthorized || e.status == 429 || e.rateLimited

        private fun deleting(local: LocalEvent) = local.deleted || local.event.cancelled

        private fun process(snapshot: LocalEvent) {
            var local = snapshot
            // A calendar this account may only read (a holiday or shared calendar, or access withdrawn since): Google would
            // refuse the change, so it is settled now instead of waiting for ever. Not during a transfer hold or in
            // download only ([enabled] is false then): the row stays as it is.
            if (!calendar.writable && enabled() && store.shouldSync(calendar) && local.event.id !in unreadable) {
                settleReadOnly(local); return
            }
            // Holds, read-only mode and deselection also gate journal recovery: acknowledging a response must never
            // lead to a retry of an upload after consent was withdrawn.
            if (!allowed()) { conflicts++; return }
            if (local.event.id in unreadable) { conflicts++; return }
            // An occurrence of a series this phone deletes is covered by the series' delete: it sends nothing itself
            // (guests get one cancellation, not one per occurrence), waits until Google accepted that delete, and then
            // goes with its series.
            when (local.event.masterId?.let { seriesDeletes[it] }) {
                false -> { conflicts++; return }
                true -> { store.removeLocal(calendar, local); return }
                null -> Unit
            }
            if (local.pending?.optString("kind") == "conflict") local = resolveHeld(local) ?: return
            // Old download-only rows have an etag but no full baseline. Never take a newer cloud version as the
            // baseline for an already-dirty row: that would silently authorize overwriting a concurrent cloud edit.
            if (local.base == null && local.event.id.isNotBlank() && local.pending == null) {
                local = hydrate(local) ?: return
            }
            if (local.pending != null) local = readBack(local) ?: return
            if (local.unsupported) { fail(local); store.uploadFailed(calendar, local, 0); return }
            plan(local)
        }

        /**
         * A change in a calendar Google lets this account only read, which Google refuses (403): as a refused change
         * ([refused], annh.m) the row takes Google's copy back, follows Google when the event is gone there, and an event
         * that never reached Google (or a journaled create Google does not have) stays on the phone as a refused create.
         * Nothing is sent. A journal is settled the same way: an update or delete Google took before the access changed is in
         * its copy already.
         */
        private fun settleReadOnly(local: LocalEvent) {
            val pending = local.pending
            val id = local.event.id.takeIf(String::isNotBlank) ?: pending?.optString("id")?.takeIf(String::isNotBlank)
            val original = local.event.original
            val latest = when {
                id != null -> api.get(calendar, id)
                local.event.masterId != null && original != null -> api.instance(calendar, local.event.masterId, original)
                else -> null
            }
            // A journaled create counts as Google's only when its client id came back.
            val created = pending?.optString("kind") == "create" &&
                (latest == null || latest.creationId != pending.optString("creationId"))
            val phoneOnly = id == null && local.event.masterId == null || created
            when {
                phoneOnly && deleting(local) -> store.removeLocal(calendar, local)
                phoneOnly -> { fail(local); store.uploadFailed(calendar, local, 403) }
                latest == null || latest.cancelled -> gone(local, latest, latest?.id ?: id)
                else -> { fail(local); store.acknowledge(calendar, local, latest) }
            }
        }

        /** A row without an end zone of its own ([LocalEvent.endZoneUnset]) keeps Google's end zone: only the zone is
         * filled in, the end time stays the phone's. */
        private fun withGoogleEndZone(local: LocalEvent, latest: RemoteEvent?): LocalEvent {
            val end = local.event.end
            val zone = latest?.end?.takeIf { !it.allDay }?.zone
            if (!local.endZoneUnset || end == null || end.allDay || zone == null || zone == end.zone) return local
            return local.copy(event = local.event.copy(end = end.copy(zone = zone)))
        }

        /** A row held by an earlier version: the store's choice settles it. */
        private fun resolveHeld(snapshot: LocalEvent): LocalEvent? {
            var local = snapshot
            val pending = local.pending!!
            when (store.conflictChoice(calendar, local)) {
                CalendarConflictChoice.HOLD -> { conflicts++; return null }
                CalendarConflictChoice.REMOTE -> {
                    val remote = heldRemote(local, pending)
                    if (remote == null || remote.cancelled && remote.masterId == null) store.removeLocal(calendar, local)
                    else if (!store.acknowledge(calendar, local, remote)) conflicts++
                    return null
                }
                CalendarConflictChoice.LOCAL -> {
                    val latest = heldRemote(local, pending)
                    if (pending.optString("operation") == "create") {
                        // A conflicting client ID must never grant authority over an unrelated server event.
                        store.rejected(calendar, local)
                        local = local.copy(event = local.event.copy(id = "", etag = ""), base = null, pending = null)
                    } else if (latest == null || latest.cancelled) {
                        if (deleting(local) || local.event.masterId != null) { gone(local, latest, latest?.id ?: local.event.id.takeIf(String::isNotBlank)); return null }
                        // An explicit keep-phone choice may recreate an event deleted in Google. It gets a new
                        // client ID; it cannot resurrect or overwrite the old server revision accidentally.
                        store.rejected(calendar, local)
                        local = local.copy(event = local.event.copy(id = "", etag = ""), base = null, pending = null)
                    } else {
                        if (local.base == null) local = withGoogleEndZone(local, latest)
                        val rebased = local.base?.let { CalendarEventMerge.rebase(local.event, it, latest, local.represented) }
                            ?: local.represented.fold(latest) { acc, field -> CalendarEventFields.take(acc, local.event, field) }
                                .copy(cancelled = local.event.cancelled)
                        store.rejected(calendar, local)
                        local = local.copy(event = rebased, base = latest, pending = null)
                    }
                    return local
                }
            }
        }

        private fun hydrate(local: LocalEvent): LocalEvent? {
            val latest = api.get(calendar, local.event.id)
            if (latest == null || latest.cancelled) { gone(local, latest, local.event.id); return null }
            // Google changed it since: without a synced copy the phone's changes cannot be told from Google's, so the
            // store's choice settles it (a store that keeps the phone's copy uploads it now).
            if (local.event.etag.isBlank() || latest.etag != local.event.etag) return resolveHeld(hold(local, local.event.id))
            val hydrated = store.hydrate(calendar, local, latest)
            // Hydration may discover a legacy representation whose intent requires an owner choice (for
            // example inherited reminders changed since the old adapter downloaded them). It is a hold,
            // not a dispatched mutation journal, so it must not enter mutation readback in this pass.
            if (hydrated.pending?.optString("kind") == "conflict") { conflicts++; return null }
            return hydrated
        }

        /** A dispatched journal: settle it from Google's current copy. Returns the row to plan again, or null when settled. */
        private fun readBack(local: LocalEvent): LocalEvent? {
            val pending = local.pending!!
            val sent = local.copy(fingerprint = pending.getString("fingerprint"))
            val id = pending.getString("id")
            val kind = pending.getString("kind")
            val creationId = pending.optString("creationId")
            val remote = api.get(calendar, id)
            val resolved = when (kind) {
                "create" -> remote != null && remote.creationId == creationId && !remote.cancelled
                "update" -> remote != null && !remote.cancelled && matches(remote, pending.getJSONObject("payload"))
                "delete" -> remote == null || remote.cancelled
                else -> false
            }
            if (resolved) {
                if (kind == "delete") settleDelete(sent, id, remote) else acknowledge(sent, remote)
                return null
            }
            val retry = kind == "create" && remote == null || kind in setOf("update", "delete") && remote != null &&
                !remote.cancelled && remote.etag == pending.getString("etag") && remote.sequence == pending.getInt("sequence")
            if (retry) {
                // The same client ID makes create replay idempotent. Update/delete replay still carries its original
                // etag, so a concurrent server edit can only reject the retry, never be silently overwritten.
                if (!allowed()) { conflicts++; return null }
                return send(local, sent, kind, id, pending.getString("etag"), pending.getJSONObject("payload"), creationId)
            }
            if (kind == "create") {
                // Created, then deleted in Google: nothing is left to change.
                if (remote != null && remote.creationId == creationId) { gone(sent, null, null); return null }
                // The client ID belongs to another event: the row is a new create again.
                store.rejected(calendar, local)
                return local.copy(event = local.event.copy(id = "", etag = ""), base = null, pending = null)
            }
            // Google changed the event since the journal was written: plan again on its revision; the phone's fields win.
            return local.copy(pending = null)
        }

        /** Plans and sends a row without a journal, again on Google's newer revision after a concurrent edit (HTTP 412). */
        private fun plan(start: LocalEvent) {
            var local = start
            repeat(ATTEMPTS) { local = attempt(local) ?: return }
            // Google's copy kept changing during this sync: the row stays changed for the next one.
            conflicts++
        }

        private fun attempt(row: LocalEvent): LocalEvent? {
            val remoteId = row.event.id.takeIf(String::isNotBlank)
            val masterId = row.event.masterId
            val deleting = deleting(row)
            if (remoteId == null && masterId == null && deleting) { store.removeLocal(calendar, row); return null }
            val latest = when {
                remoteId != null -> api.get(calendar, remoteId)
                masterId != null -> api.instance(calendar, masterId, requireNotNull(row.event.original))
                else -> null
            }
            if ((remoteId != null || masterId != null) && (latest == null || latest.cancelled)) {
                gone(row, latest, latest?.id ?: remoteId); return null
            }
            val local = withGoogleEndZone(row, latest)
            // A new exception of one occurrence has no synced copy of its own: everything it has differently from Google's
            // occurrence is the phone's change. (Rows with a Google id but no copy were hydrated or settled before.)
            val base = local.base ?: latest
            // A read older than the copy this phone already has: try again on the next sync.
            if (latest != null && latest.sequence < base!!.sequence) { conflicts++; return null }
            val represented = local.represented
            // The phone's changes since its synced copy; of those, the ones Google does not already have.
            val changed = if (latest == null) represented else CalendarEventFields.changed(local.event, base!!, represented)
                .filterTo(linkedSetOf()) { CalendarEventFields.value(local.event, it) != CalendarEventFields.value(latest, it) }
            if (latest != null && changed.isEmpty() && !deleting) { acknowledge(local, latest); return null }
            val kind = if (deleting) "delete" else if (latest == null) "create" else "update"
            val creationId = UUID.randomUUID().toString().replace("-", "")
            val id = latest?.id ?: creationId
            val payload = if (deleting) JSONObject() else payload(local.event, base, latest, changed, represented)
            if (kind == "update" && payload.length() == 0) { acknowledge(local, latest!!); return null }
            if (kind == "create") {
                val properties = payload.optJSONObject("extendedProperties") ?: JSONObject().also { payload.put("extendedProperties", it) }
                (properties.optJSONObject("private") ?: JSONObject().also { properties.put("private", it) }).put(CREATE_MARKER, creationId)
            }
            // Google's adapter sends the server's sequence (annh: sync_data2, and the re-read one after a 412).
            if (kind == "update" && latest!!.sequence > 0) payload.put("sequence", latest.sequence)
            val pending = JSONObject().put("kind", kind).put("id", id).put("etag", latest?.etag ?: "")
                .put("sequence", latest?.sequence ?: 0).put("fingerprint", local.fingerprint)
                .put("creationId", creationId).put("payload", payload)
            val journaled = store.begin(calendar, local, pending)
            if (!allowed()) { store.rejected(calendar, journaled); conflicts++; return null }
            return send(local, journaled, kind, id, latest?.etag ?: "", payload, creationId)
        }

        /** Sends a journaled mutation. Returns the row to plan again on Google's newer revision, or null when settled. */
        private fun send(local: LocalEvent, journaled: LocalEvent, kind: String, id: String, etag: String, payload: JSONObject,
            creationId: String): LocalEvent? {
            val reply = try {
                when (kind) {
                    "create" -> api.create(calendar, id, payload).also { check(it.id == id && it.creationId == creationId) }
                    "update" -> api.update(calendar, id, etag, payload).also { check(it.id == id) }
                    else -> { api.delete(calendar, id, etag); null }
                }
            } catch (e: CalendarRequestException) {
                if (stopsRun(e)) { store.rejected(calendar, journaled); throw e }
                // Effect unknown: the journal is read back on the next sync.
                if (e.status !in 400..499) throw e
                return refused(local, journaled, kind, id, creationId, e.status)
            }
            if (reply == null) {
                // Google took the delete: a failed read of the cancelled occurrence afterwards never reads as a refusal of it.
                // Only the account's authorization or a rate limit stops here (the journal is read back next sync).
                val cancelled = if (local.event.masterId == null) null else
                    try { api.get(calendar, id) } catch (e: CalendarRequestException) { if (stopsRun(e)) throw e; null }
                settleDelete(journaled, id, cancelled)
                return null
            }
            // Google took the change: whatever follows never reads as a refusal of it.
            acknowledge(journaled, withAllGuests(reply))
            return null
        }

        /**
         * A write reply lists at most maxAttendees guests (attendeesOmitted); Google's own copy (GET, without that limit) has
         * them all when this account may see them. Acknowledging the partial list would make it the phone's guests.
         */
        private fun withAllGuests(reply: RemoteEvent): RemoteEvent {
            if (!reply.attendeesOmitted) return reply
            // Only the account's authorization or a rate limit stops here (the journal is read back next sync); otherwise the
            // reply is acknowledged as it is.
            val full = try { api.get(calendar, reply.id) } catch (e: CalendarRequestException) { if (stopsRun(e)) throw e; null }
            return full?.takeIf { !it.cancelled && !it.attendeesOmitted && it.etag == reply.etag } ?: reply
        }

        /** Google refused a mutation (no effect on its side), handled per event as Google's adapter does (annh.c). */
        private fun refused(local: LocalEvent, journaled: LocalEvent, kind: String, id: String, creationId: String, status: Int): LocalEvent? {
            when {
                status == 412 && kind != "create" -> {
                    // Google changed the event meanwhile: read it again and send the phone's fields on top of it.
                    store.rejected(calendar, journaled)
                    return local.copy(pending = null)
                }
                status == 409 && kind == "create" -> {
                    val remote = api.get(calendar, id)
                    if (remote != null && remote.creationId == creationId) {
                        // An earlier attempt of this very create arrived.
                        if (remote.cancelled) gone(journaled, null, null) else acknowledge(journaled, remote)
                        return null
                    }
                    store.rejected(calendar, journaled)
                    return local.copy(event = local.event.copy(id = "", etag = ""), base = null, pending = null)
                }
                // Not allowed to create it here (the account's authorization stopped the run before): the owner's draft stays
                // on the phone as a local event, as any refused create.
                status == 403 && kind == "create" -> { fail(journaled); store.uploadFailed(calendar, journaled, status) }
                status == 403 -> {
                    // Not allowed to change it (not the organizer, a read-only copy): take Google's copy back (annh.m).
                    val remote = api.get(calendar, id)
                    if (remote == null || remote.cancelled) gone(journaled, remote, id)
                    else { fail(journaled); store.acknowledge(calendar, journaled, remote) }
                }
                status in setOf(404, 410) && kind == "delete" -> settleDelete(journaled, id, null)
                // Google no longer has it (or cannot take this request): the row follows Google, as annh.c drops it.
                status in setOf(404, 410, 414) && kind != "create" -> gone(journaled, null, id)
                else -> { fail(journaled); store.uploadFailed(calendar, journaled, status) }
            }
            return null
        }

        private fun acknowledge(local: LocalEvent, remote: RemoteEvent?) {
            if (store.acknowledge(calendar, local, remote)) uploaded++ else conflicts++
        }

        /** Google no longer has the event (or this occurrence is cancelled there): the phone's row follows (annh.c: 404 drops
         * a row). A cancelled occurrence is kept as one, since removing it would bring the occurrence back. */
        private fun gone(local: LocalEvent, latest: RemoteEvent?, id: String?) {
            val occurrence = local.event.masterId != null
            when {
                deleting(local) && (!occurrence || id != null) -> settleDelete(local, id ?: "", latest)
                occurrence && latest != null && latest.cancelled -> if (!store.acknowledge(calendar, local, latest)) conflicts++
                else -> {
                    if (!deleting(local)) fail(local)
                    store.removeLocal(calendar, local)
                }
            }
        }

        /** The phone's delete is done in Google. A series' own row goes after the occurrences that point at it. */
        private fun settleDelete(local: LocalEvent, id: String, remote: RemoteEvent?) {
            val outcome = cancellation(local.event, id, remote)
            val series = local.event.masterId == null && seriesDeletes.containsKey(id)
            if (series) {
                seriesDeletes[id] = true
                afterOccurrences += local to { acknowledge(local, outcome) }
            } else acknowledge(local, outcome)
        }

        private fun heldRemote(local: LocalEvent, pending: JSONObject): RemoteEvent? =
            if (pending.optBoolean("missingInstance")) api.instance(calendar, requireNotNull(local.event.masterId), requireNotNull(local.event.original))
            else pending.optString("id").takeIf(String::isNotBlank)?.let { api.get(calendar, it) }

        private fun hold(local: LocalEvent, id: String): LocalEvent {
            val pending = JSONObject().put("kind", "conflict").put("id", id).put("fingerprint", local.fingerprint)
            if (id.isBlank() && local.event.masterId != null) pending.put("missingInstance", true)
            return store.begin(calendar, local, pending)
        }

        /** The [changed] fields of [event] as Google's PATCH (or, without [latest], insert) body; [Inexpressible] when
         * Google's API cannot carry them. Nothing is sent or journaled before it returns. */
        private fun payload(event: RemoteEvent, base: RemoteEvent?, latest: RemoteEvent?, changed: Set<String>,
            represented: Set<String>): JSONObject = try { body(event, base, latest, changed, represented) }
            catch (e: Inexpressible) { throw e }
            catch (e: IllegalArgumentException) { throw Inexpressible(e.message ?: "Unsupported calendar value") }

        private fun body(event: RemoteEvent, base: RemoteEvent?, latest: RemoteEvent?, changed: Set<String>,
            represented: Set<String>): JSONObject = JSONObject().apply {
            val start = event.start ?: throw Inexpressible("An event needs a start")
            val end = event.end ?: throw Inexpressible("An event needs an end")
            if (if (start.allDay) end.millis <= start.millis else end.millis < start.millis)
                throw Inexpressible("An event cannot end before it starts")
            if (start.allDay != end.allDay) throw Inexpressible("An event's start and end are both all-day or both timed")
            if (event.reminders.any { it !in 0..40320 }) throw Inexpressible("Reminder out of range")
            if (event.visibility !in setOf("default", "public", "private", "confidential")) throw Inexpressible("Unknown visibility")
            if (event.transparency !in setOf("opaque", "transparent")) throw Inexpressible("Unknown availability")
            for (key in changed) when (key) {
                SUMMARY -> put(key, event.title)
                DESCRIPTION -> put(key, event.description)
                LOCATION -> put(key, event.location)
                VISIBILITY -> put(key, event.visibility)
                TRANSPARENCY -> put(key, event.transparency)
                START -> put(key, GoogleCalendarApi.timeJson(start))
                END -> put(key, GoogleCalendarApi.timeJson(end))
                RECURRENCE -> put(key, JSONArray(event.recurrence.map(GoogleCalendarApi::exportRecurrence)))
                STATUS -> {
                    if (event.status !in setOf("confirmed", "tentative")) throw Inexpressible("Unknown event status")
                    put(key, event.status)
                }
                COLOR -> {
                    if (event.colorId != null && event.colorId !in GoogleCalendarColors.event) throw Inexpressible("Unknown event colour")
                    // null takes the calendar's colour back (PATCH deletes the field); a new event just has none.
                    if (event.colorId != null || latest != null) put(key, event.colorId ?: JSONObject.NULL)
                }
                ATTENDEES -> attendees(event, base, latest)?.let {
                    put(key, it)
                    if (latest?.attendeesOmitted == true) put("attendeesOmitted", true)
                }
            }
            if (REMINDERS in changed || OTHER_REMINDERS in changed) put("reminders", reminders(event, base, latest, changed, OTHER_REMINDERS in represented))
            properties(event, base, latest, changed)?.let { put("extendedProperties", it) }
        }

        private fun reminders(event: RemoteEvent, base: RemoteEvent?, latest: RemoteEvent?, changed: Set<String>,
            otherRepresented: Boolean): JSONObject {
            val popupMinutesChanged = base == null || event.reminders.sorted() != base.reminders.sorted()
            val emailMinutesChanged = base == null ||
                CalendarEventFields.value(event, OTHER_REMINDERS) != CalendarEventFields.value(base, OTHER_REMINDERS)
            val choseDefault = event.useDefaultReminders && (base == null || !base.useDefaultReminders)
            // An e-mail edit of an event that inherited the calendar's defaults makes the phone's copy explicit (Google
            // keeps e-mail minutes only as overrides) without the owner touching its popups: Google's current popups stay,
            // so a concurrent popup edit there survives.
            val emailEditOnly = !event.useDefaultReminders && !popupMinutesChanged && emailMinutesChanged
            val popupsChanged = latest == null || REMINDERS in changed && (choseDefault || !emailEditOnly)
            val emailsChanged = latest == null || OTHER_REMINDERS in changed
            val useDefault = if (popupsChanged) event.useDefaultReminders else event.useDefaultReminders && latest!!.useDefaultReminders
            val reminder = JSONObject().put("useDefault", useDefault)
            // PATCH merges objects: the event's own overrides are deleted explicitly, or Google would keep them beside
            // useDefault (an update, not a create, can have them).
            if (useDefault) return if (latest == null) reminder else reminder.put("overrides", JSONObject.NULL)
            // Overrides take popups and e-mails only (Google no longer accepts SMS reminders; alarms are properties).
            // A side the phone did not change keeps Google's current copy so concurrent edits to the other side survive.
            val others = (if (emailsChanged && otherRepresented) event.otherReminders else when {
                latest == null -> emptyList()
                latest.useDefaultReminders -> calendar.defaultReminders
                else -> latest.raw?.let { JSONObject(it).optJSONObject("reminders")?.optJSONArray("overrides")?.let(GoogleCalendarApi::reminderEntries) }
                    ?: latest.otherReminders
            }).filter { it.method == CalendarReminder.EMAIL && it.minutes in 0..40320 }
            // At most five overrides, the phone's popups first (Google's adapter sends the first five, annh.v).
            val popups = (if (popupsChanged) event.reminders else latest!!.reminders).distinct().take(MAX_REMINDERS)
            val overrides = JSONArray()
            for (other in others.distinct().take(MAX_REMINDERS - popups.size))
                overrides.put(JSONObject().put("method", other.method).put("minutes", other.minutes))
            for (minutes in popups) overrides.put(JSONObject().put("method", CalendarReminder.POPUP).put("minutes", minutes))
            return reminder.put("overrides", overrides)
        }

        /**
         * Google's guest list with the phone's changes since [base] applied: guests it added, removed or changed (their
         * response, optional flag or name; this account's response is its RSVP). Google's entries keep every field the
         * phone did not change, and a guest Google added meanwhile stays. Null when Google already has it all.
         */
        private fun attendees(event: RemoteEvent, base: RemoteEvent?, latest: RemoteEvent?): JSONArray? {
            if (latest?.attendeesOmitted == true) return response(event, base)
            val before = (base?.attendees ?: emptyList()).associateBy { it.key }
            val phone = event.attendees.associateBy { it.key }
            val server = latest?.raw?.let { JSONObject(it).optJSONArray("attendees") }
            val result = JSONArray()
            val seen = mutableSetOf<String>()
            var changed = false
            for (i in 0 until (server?.length() ?: 0)) {
                val row = server!!.optJSONObject(i) ?: continue
                val google = GoogleCalendarApi.parseAttendee(row)
                if (google == null) { result.put(row); continue }
                seen += google.key
                val mine = phone[google.key]
                val prev = before[google.key]
                if (mine == null && prev != null) { changed = true; continue }
                if (mine != null && CalendarEventFields.guest(mine) != prev?.let(CalendarEventFields::guest) &&
                    CalendarEventFields.guest(mine) != CalendarEventFields.guest(google)) {
                    val next = JSONObject(row.toString())
                    var updated = false
                    if ((prev != null && mine.responseStatus != prev.responseStatus ||
                            prev == null && mine.responseStatus != "needsAction") && mine.responseStatus != google.responseStatus) {
                        if (mine.responseStatus !in RemoteAttendee.RESPONSES) throw Inexpressible("Unknown guest response")
                        next.put("responseStatus", mine.responseStatus); updated = true
                    }
                    if ((prev == null || mine.optional != prev.optional) && mine.optional != google.optional) {
                        next.put("optional", mine.optional); updated = true
                    }
                    if ((prev == null || mine.displayName != prev.displayName) && mine.displayName != google.displayName &&
                        mine.displayName.isNotBlank()) {
                        next.put("displayName", mine.displayName); updated = true
                    }
                    result.put(if (updated) next else row)
                    if (updated) changed = true
                } else result.put(row)
            }
            for ((key, mine) in phone) if (key !in seen && key !in before) {
                if (mine.email.isBlank()) throw Inexpressible("A new guest needs an e-mail address")
                if (mine.responseStatus !in RemoteAttendee.RESPONSES) throw Inexpressible("Unknown guest response")
                result.put(JSONObject().put("email", mine.email).apply {
                    if (mine.displayName.isNotBlank()) put("displayName", mine.displayName)
                    put("responseStatus", mine.responseStatus)
                    if (mine.optional) put("optional", true)
                    if (mine.resource) put("resource", true)
                })
                changed = true
            }
            return if (changed) result else null
        }

        /**
         * Google's RSVP form for an event whose guest list it does not send in full (this account may not see the other
         * guests): this account's own entry only, sent with attendeesOmitted so the others stay as they are.
         */
        private fun response(event: RemoteEvent, base: RemoteEvent?): JSONArray? {
            val others = { list: List<RemoteAttendee> -> list.filterNot { it.self }.map(CalendarEventFields::guest).toSet() }
            if (others(event.attendees) != others(base?.attendees ?: emptyList())) throw Inexpressible("Google sent an incomplete guest list")
            val mine = event.attendees.firstOrNull { it.self } ?: return null
            val before = base?.attendees?.firstOrNull { it.self }
            if (before != null && CalendarEventFields.guest(before) == CalendarEventFields.guest(mine)) return null
            if (mine.responseStatus !in RemoteAttendee.RESPONSES) throw Inexpressible("Unknown guest response")
            return JSONArray().put(JSONObject().put("email", mine.email).put("self", true)
                .put("responseStatus", mine.responseStatus).apply { if (mine.optional) put("optional", true) })
        }

        /** The phone's extended-property and alarm changes since [base], key by key (null removes one). */
        private fun properties(event: RemoteEvent, base: RemoteEvent?, latest: RemoteEvent?, changed: Set<String>): JSONObject? {
            val shared = JSONObject()
            val private = JSONObject()
            if (EXTENDED_PROPERTIES in changed) {
                for ((target, mine, before) in listOf(Triple(shared, event.sharedProperties, base?.sharedProperties ?: emptyMap()),
                    Triple(private, event.privateProperties.filterKeys(CalendarEventFields::ownerProperty),
                        base?.privateProperties?.filterKeys(CalendarEventFields::ownerProperty) ?: emptyMap()))) {
                    for (key in mine.keys + before.keys) if (mine[key] != before[key]) target.put(key, mine[key] ?: JSONObject.NULL)
                }
            }
            if (ALARM_REMINDERS in changed) {
                val alarms = event.otherReminders.filter { it.method == CalendarReminder.ALARM }.map { it.minutes }.distinct().sorted()
                if (alarms.any { it !in 0..40320 }) throw Inexpressible("Unrepresented alarm reminder")
                val keys = alarms.indices.map { "$ALARM_PREFIX-$it" }.toSet()
                val old = latest?.raw?.let { JSONObject(it).optJSONObject("extendedProperties")?.optJSONObject("private") }
                old?.keys()?.asSequence()?.filter { it.startsWith(ALARM_PREFIX) && it !in keys }?.toList()?.forEach { private.put(it, JSONObject.NULL) }
                alarms.forEachIndexed { index, minutes -> private.put("$ALARM_PREFIX-$index", minutes.toString()) }
            }
            if (shared.length() == 0 && private.length() == 0) return null
            return JSONObject().apply {
                if (shared.length() > 0) put("shared", shared)
                if (private.length() > 0) put("private", private)
            }
        }
    }

    /** A cancelled occurrence suppresses its master; removing the local exception would resurrect that occurrence. */
    private fun cancellation(sent: RemoteEvent, id: String, remote: RemoteEvent?): RemoteEvent? =
        if (sent.masterId == null) null else remote?.takeIf { it.cancelled && it.masterId == sent.masterId && it.original != null }
            ?: sent.copy(id = id, cancelled = true)

    /** Whether Google's [remote] already carries a journaled PATCH [payload] (its reply was lost). */
    private fun matches(remote: RemoteEvent, payload: JSONObject): Boolean {
        val values = CalendarEventFields
        return payload.keys().asSequence().filter { it != "sequence" && it != "attendeesOmitted" }.all { key -> when (key) {
            "summary" -> remote.title == payload.getString(key)
            "description", "location", "visibility", "transparency", "status" -> values.value(remote, key) == payload.getString(key)
            "colorId" -> remote.colorId == (if (payload.isNull(key)) null else payload.getString(key))
            "start", "end" -> {
                val expected = GoogleCalendarApi.parseTime(payload.getJSONObject(key), "UTC")
                val actual = if (key == "start") remote.start else remote.end
                actual == expected
            }
            "recurrence" -> {
                val expected = payload.getJSONArray(key)
                remote.recurrence == (0 until expected.length()).map { GoogleCalendarApi.normalizeRecurrence(expected.getString(it)) }
            }
            "reminders" -> {
                val expected = payload.getJSONObject(key)
                val overrides = GoogleCalendarApi.reminderEntries(expected.optJSONArray("overrides"))
                remote.useDefaultReminders == expected.getBoolean("useDefault") && (remote.useDefaultReminders ||
                    remote.reminders.sorted() == overrides.filter { it.method == CalendarReminder.POPUP }.map { it.minutes }.sorted() &&
                    remote.otherReminders.filter { it.method == CalendarReminder.EMAIL }.sortedBy { it.minutes } ==
                    overrides.filter { it.method == CalendarReminder.EMAIL }.distinct().sortedBy { it.minutes })
            }
            "attendees" -> {
                val sent = GoogleCalendarApi.attendees(payload.getJSONArray(key))
                val now = remote.attendees.associateBy { if (it.self) "self" else it.key }
                if (payload.optBoolean("attendeesOmitted")) sent.all { now["self"]?.responseStatus == it.responseStatus }
                else !remote.attendeesOmitted && remote.attendees.map { Triple(it.key, it.responseStatus, it.optional) }.toSet() ==
                    sent.map { Triple(it.key, it.responseStatus, it.optional) }.toSet()
            }
            "extendedProperties" -> {
                val expected = payload.getJSONObject(key)
                val actual = remote.raw?.let { JSONObject(it).optJSONObject("extendedProperties") }
                listOf("shared", "private").all { scope ->
                    val sent = expected.optJSONObject(scope) ?: return@all true
                    val now = actual?.optJSONObject(scope)
                    sent.keys().asSequence().all { name ->
                        if (sent.isNull(name)) now == null || !now.has(name) || now.isNull(name) else now?.optString(name) == sent.getString(name)
                    }
                }
            }
            else -> false
        } }
    }

    companion object {
        /** Reads of Google's revision per row and sync when it keeps changing under the upload (HTTP 412). */
        private const val ATTEMPTS = 3
        private const val MAX_REMINDERS = 5
    }
}
