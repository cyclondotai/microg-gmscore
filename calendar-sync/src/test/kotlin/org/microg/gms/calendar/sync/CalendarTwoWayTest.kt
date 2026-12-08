/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.calendar.sync

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.TimeZone
import org.microg.gms.people.sync.HttpReply

class CalendarTwoWayTest {
    private val calendar = RemoteCalendar("chosen", "Fixture", "America/Los_Angeles", "#64748b", listOf(10), accessRole = "owner")
    private fun event(id: String = "event", title: String = "original", sequence: Int = 3): RemoteEvent = GoogleCalendarApi.parseEvent(JSONObject("""{
        "id":"$id","etag":"etag1","sequence":$sequence,"summary":"$title","description":"details","location":"room",
        "start":{"dateTime":"2026-03-08T09:00:00-07:00","timeZone":"America/Los_Angeles"},
        "end":{"dateTime":"2026-03-08T10:00:00-07:00","timeZone":"America/Los_Angeles"},
        "reminders":{"useDefault":false,"overrides":[{"method":"popup","minutes":10},{"method":"email","minutes":30}]},
        "attendees":[{"email":"fixture@example.invalid"}],"conferenceData":{"conferenceId":"preserve"}}
    """), calendar)
    private fun local(base: RemoteEvent? = event(), edited: RemoteEvent = base!!.copy(title = "phone"), deleted: Boolean = false) =
        LocalEvent(1, edited, deleted, true, base, fingerprint = "local-v1")
    private class Store : CalendarStore {
        var token: String? = "old"
        val local = linkedMapOf<Long, LocalEvent>()
        val clean = linkedMapOf<String, RemoteEvent>()
        var selected = true
        var allowed = true
        var choice = CalendarConflictChoice.HOLD
        var afterBegin: (() -> Unit)? = null
        var failAck = false
        /** Thrown by the next acknowledgements, after Google took the change. */
        var ackError: Exception? = null
        var hydrateCount = 0
        var hydrateConflict = false
        val failures = mutableListOf<Int>()
        override fun uploadFailed(calendar: RemoteCalendar, existing: LocalEvent, status: Int) {
            failures += status; super.uploadFailed(calendar, existing, status)
        }
        override fun shouldSync(calendar: RemoteCalendar) = selected
        override fun uploadAllowed(calendar: RemoteCalendar) = allowed
        override fun calendar(calendar: RemoteCalendar) = Unit
        override fun checkpoint(calendar: String) = token
        override fun checkpoint(calendar: String, value: String) { token = value }
        override fun event(calendar: RemoteCalendar, event: RemoteEvent): Boolean { clean[event.id] = event; return true }
        override fun reconcile(calendar: RemoteCalendar, present: Set<String>): Int { clean.keys.retainAll(present); return 0 }
        override fun localEvents(calendar: RemoteCalendar) = local.values.toList()
        override fun begin(calendar: RemoteCalendar, existing: LocalEvent, pending: JSONObject): LocalEvent {
            val next = existing.copy(pending = JSONObject(pending.toString()))
            local[existing.id] = next
            afterBegin?.invoke()
            return next
        }
        override fun acknowledge(calendar: RemoteCalendar, existing: LocalEvent, remote: RemoteEvent?): Boolean {
            if (failAck) throw IOException("provider commit lost")
            ackError?.let { throw it }
            val current = local[existing.id] ?: return false
            if (current.fingerprint != existing.fingerprint) {
                local[existing.id] = current.copy(base = remote, pending = null,
                    event = current.event.copy(id = remote?.id ?: current.event.id, etag = remote?.etag ?: current.event.etag))
                return false
            }
            local.remove(existing.id)
            if (remote != null) clean[remote.id] = remote else clean.remove(existing.event.id)
            return true
        }
        override fun rejected(calendar: RemoteCalendar, existing: LocalEvent) {
            local[existing.id] = (local[existing.id] ?: existing).copy(pending = null)
        }
        override fun removeLocal(calendar: RemoteCalendar, existing: LocalEvent) { local.remove(existing.id) }
        override fun conflictChoice(calendar: RemoteCalendar, existing: LocalEvent) = choice
        override fun hydrate(calendar: RemoteCalendar, existing: LocalEvent, remote: RemoteEvent): LocalEvent {
            hydrateCount++
            val pending = if (hydrateConflict) JSONObject().put("kind", "conflict").put("reason", "legacy-reminders")
                .put("id", remote.id).put("fingerprint", existing.fingerprint) else existing.pending
            return existing.copy(base = remote, unsupported = false, pending = pending).also { local[existing.id] = it }
        }
    }
    private inner class Api : CalendarApi {
        val remote = linkedMapOf<String, RemoteEvent>()
        val calls = mutableListOf<String>()
        val payloads = mutableListOf<JSONObject>()
        val etags = mutableListOf<String>()
        var beforeWrite: (() -> Unit)? = null
        var afterWrite: (() -> Unit)? = null
        var revision = 1
        var requestedTokens = mutableListOf<String?>()
        var pages: ((String?, String?) -> EventPage)? = null
        var calendarValue = calendar
        var instance: RemoteEvent? = null
        /** Write replies list only this account's entry, flagged attendeesOmitted (more guests than maxAttendees). */
        var partialReplies = false
        private fun reply(next: RemoteEvent): RemoteEvent {
            if (!partialReplies) return next
            val row = JSONObject(next.raw!!).put("attendeesOmitted", true)
            row.put("attendees", JSONArray((row.optJSONArray("attendees") ?: JSONArray()).objects().filter { it.optBoolean("self") }))
            return GoogleCalendarApi.parseEvent(row, calendar)
        }
        override fun calendars(page: String?) = CalendarPage(listOf(calendarValue), null)
        override fun events(calendar: RemoteCalendar, checkpoint: String?, page: String?): EventPage {
            requestedTokens += checkpoint
            return pages?.invoke(checkpoint, page) ?: EventPage(remote.values.toList(), null, "new")
        }
        /** Google's answer to the next GET: failed with this status. */
        var failNextGet: Int? = null
        override fun get(calendar: RemoteCalendar, id: String): RemoteEvent? {
            calls += "GET:$id"
            failNextGet?.let { failNextGet = null; throw CalendarRequestException(it) }
            return remote[id]
        }
        override fun instance(calendar: RemoteCalendar, masterId: String, original: EventTime): RemoteEvent? {
            calls += "INSTANCE:$masterId:${original.millis}"; return instance
        }
        override fun create(calendar: RemoteCalendar, id: String, payload: JSONObject): RemoteEvent {
            beforeWrite?.invoke()
            calls += "POST:$id"; payloads += JSONObject(payload.toString())
            if (remote.containsKey(id)) throw CalendarRequestException(409)
            val row = JSONObject(payload.toString()).put("id", id).put("etag", "etag${++revision}")
            val next = GoogleCalendarApi.parseEvent(row, calendar)
            remote[id] = next; afterWrite?.invoke(); return reply(next)
        }
        override fun update(calendar: RemoteCalendar, id: String, etag: String, payload: JSONObject): RemoteEvent {
            beforeWrite?.invoke()
            calls += "PATCH:$id"; payloads += JSONObject(payload.toString()); etags += etag
            val previous = remote[id] ?: instance?.takeIf { it.id == id } ?: throw CalendarRequestException(404)
            if (previous.etag != etag) throw CalendarRequestException(412)
            val row = JSONObject(requireNotNull(previous.raw))
            patch(row, payload)
            row.put("etag", "etag${++revision}")
            val next = GoogleCalendarApi.parseEvent(row, calendar)
            remote[id] = next; afterWrite?.invoke(); return reply(next)
        }
        override fun delete(calendar: RemoteCalendar, id: String, etag: String) {
            beforeWrite?.invoke()
            calls += "DELETE:$id"; etags += etag
            val previous = remote[id] ?: instance?.takeIf { it.id == id } ?: throw CalendarRequestException(404)
            if (previous.etag != etag) throw CalendarRequestException(412)
            remote.remove(id); afterWrite?.invoke()
        }
    }
    /** Google's PATCH: objects merge, arrays replace, null deletes; attendeesOmitted changes only this account's entry. */
    private fun patch(row: JSONObject, payload: JSONObject) {
        for (key in payload.keySet()) {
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
    private fun run(api: Api, store: Store, enabled: () -> Boolean = { true }) = CalendarSync(api, store, { true }, enabled).sync()
    private fun fixture(base: RemoteEvent = event(), edit: RemoteEvent = base.copy(title = "phone")): Pair<Api, Store> {
        val api = Api(); api.remote[base.id] = base
        val store = Store(); store.local[1] = local(base, edit)
        return api to store
    }
    @Test fun createJournalsClientIdBeforeNetworkAndSecondSyncDoesNotDuplicate() {
        val api = Api(); val store = Store(); store.local[1] = local(null, event("").copy(etag = ""))
        api.beforeWrite = {
            val pending = store.local[1]!!.pending!!
            assertEquals("create", pending.getString("kind")); assertTrue(pending.getString("id").matches(Regex("[0-9a-v]{32}")))
        }
        val first = run(api, store); assertEquals(1, first.uploaded); assertEquals(1, api.remote.size)
        api.beforeWrite = null
        run(api, store)
        assertEquals(1, api.calls.count { it.startsWith("POST:") }); assertEquals(1, store.clean.size); assertEquals("new", store.token)
    }
    @Test fun titleEditPatchesOnlyTitleAndSequenceKeepingAttendeesConferenceAndEmailReminders() {
        val (api, store) = fixture()
        assertEquals(1, run(api, store).uploaded)
        val patch = api.payloads.single()
        assertEquals(setOf("summary", "sequence"), patch.keySet()); assertEquals(3, patch.getInt("sequence"))
        assertEquals(listOf("etag1"), api.etags)
        val raw = JSONObject(api.remote["event"]!!.raw!!)
        assertEquals("preserve", raw.getJSONObject("conferenceData").getString("conferenceId"))
        assertEquals(1, raw.getJSONArray("attendees").length()); assertEquals(2, raw.getJSONObject("reminders").getJSONArray("overrides").length())
    }
    @Test fun remindersEditRetainsServerEmailOverrides() {
        val base = event(); val (api, store) = fixture(base, base.copy(reminders = listOf(5, 15)))
        assertEquals(1, run(api, store).uploaded)
        val overrides = api.payloads.single().getJSONObject("reminders").getJSONArray("overrides")
        assertEquals(3, overrides.length()); assertEquals("email", overrides.getJSONObject(0).getString("method"))
    }
    @Test fun inheritedRemindersStayInheritedWhenOnlyTitleChanges() {
        val base = event().copy(useDefaultReminders = true, reminders = listOf(10))
        val (api, store) = fixture(base)
        run(api, store)
        assertFalse(api.payloads.single().has("reminders"))
    }
    @Test fun localDeleteUsesEtagAndNeverInfersDeletesFromProviderWipe() {
        val (api, store) = fixture(); store.local[1] = local(deleted = true)
        assertEquals(1, run(api, store).uploaded); assertEquals(listOf("etag1"), api.etags)
        assertTrue(api.remote.isEmpty())
        api.remote["untouched"] = event("untouched"); store.local.clear(); store.clean.clear(); store.token = null
        run(api, store)
        assertNotNull(api.remote["untouched"]); assertEquals(1, api.calls.count { it.startsWith("DELETE:") })
    }
    // Google took an occurrence's delete and the read of the cancelled occurrence afterwards is rate limited: the run stops, but
    // the delete's journal stays (never read as a refusal), so the next sync settles it without deleting again.
    @Test fun aRateLimitedReadAfterAnOccurrenceDeleteKeepsItsJournal() {
        val occurrence = event("series_1").copy(masterId = "series", original = event().start)
        val api = Api(); val store = Store()
        api.remote[occurrence.id] = occurrence
        store.local[1] = local(occurrence, occurrence, deleted = true)
        api.afterWrite = { api.failNextGet = 429 }
        val stopped = assertThrows(CalendarRequestException::class.java) { run(api, store) }
        assertEquals(429, stopped.status)
        assertEquals("delete", store.local[1]!!.pending!!.getString("kind"))
        run(api, store)
        assertTrue(store.local.isEmpty()); assertTrue(store.clean[occurrence.id]!!.cancelled)
        assertEquals(1, api.calls.count { it.startsWith("DELETE:") })
    }
    @Test fun neverUploadedLocalDeleteDoesNotCallServer() {
        val api = Api(); val store = Store(); store.local[1] = local(null, event(""), deleted = true)
        run(api, store)
        assertTrue(api.calls.isEmpty()); assertTrue(store.local.isEmpty())
    }
    @Test fun downloadOnlyReadOnlyUnselectedAndUploadHoldNeverUpload() {
        for (kind in listOf("download", "reader", "unselected", "hold", "reader-hold")) {
            val (api, store) = fixture()
            if (kind.startsWith("reader")) api.calendarValue = calendar.copy(accessRole = "reader")
            if (kind == "unselected") store.selected = false
            if (kind == "hold") store.allowed = false
            // A transfer hold turns uploads off for the engine ([CalendarSync]'s upload switch) as for the store.
            val report = run(api, store, { kind != "download" && kind != "reader-hold" })
            assertTrue(kind, api.calls.none { it.startsWith("PATCH:") || it.startsWith("POST:") || it.startsWith("DELETE:") })
            if (kind == "reader") {
                // Google refuses every change in a calendar this account may only read: the row takes Google's copy back
                // instead of staying a conflict for ever.
                assertTrue(kind, store.local.isEmpty()); assertEquals("original", store.clean["event"]!!.title)
                assertEquals(0, report.conflicts); assertEquals(1, report.failedUploads)
            } else assertTrue(kind, store.local[1]!!.dirty)
        }
    }
    // A read-only calendar settles each kind of change without sending anything: an edit or a delete takes Google's copy
    // back, an edit of an event Google no longer has follows Google, a phone-only event stays on the phone as a refused
    // create (and a phone-only delete just goes), and a changed occurrence takes Google's occurrence.
    @Test fun aReadOnlyCalendarSettlesEveryKindOfChangeFromGooglesCopy() {
        val api = Api(); val store = Store()
        api.calendarValue = calendar.copy(accessRole = "freeBusyReader")
        val base = event()
        api.remote["event"] = base
        store.local[1] = local(base, base.copy(title = "phone"))
        store.local[2] = LocalEvent(2, event("deleted"), true, true, event("deleted"), fingerprint = "f2")
        api.remote["deleted"] = event("deleted")
        store.local[3] = LocalEvent(3, event("gone").copy(title = "phone"), false, true, event("gone"), fingerprint = "f3")
        store.local[4] = LocalEvent(4, event("").copy(etag = "", title = "draft"), false, true, null, fingerprint = "f4")
        store.local[5] = LocalEvent(5, event("").copy(etag = ""), true, true, null, fingerprint = "f5")
        val original = base.start!!
        api.instance = event("series_1").copy(masterId = "series", original = original, title = "google occurrence")
        store.local[6] = LocalEvent(6, event("").copy(etag = "", masterId = "series", original = original, title = "phone occurrence"),
            false, true, event("").copy(masterId = "series", original = original), fingerprint = "f6")
        val report = run(api, store)
        assertTrue(api.calls.none { it.startsWith("PATCH:") || it.startsWith("POST:") || it.startsWith("DELETE:") })
        assertEquals(0, report.conflicts)
        assertEquals("original", store.clean["event"]!!.title)
        assertEquals("deleted", store.clean["deleted"]!!.id)
        assertEquals("google occurrence", store.clean["series_1"]!!.title)
        assertEquals(listOf(4L), store.local.keys.toList())
        assertEquals(listOf(403), store.failures)
    }
    @Test fun withdrawalAfterJournalStopsUploadAndClearsUnsentJournal() {
        val (api, store) = fixture(); var enabled = true; store.afterBegin = { enabled = false }
        run(api, store, { enabled })
        assertTrue(api.payloads.isEmpty()); assertNull(store.local[1]!!.pending); assertTrue(store.local[1]!!.dirty)
        // A row left changed never stops the download's checkpoint: its upload reads Google's copy first.
        assertEquals("new", store.token)
    }
    @Test fun disjointCloudChangeMergesWithoutOverwritingAndSequenceUsesLatest() {
        val (api, store) = fixture()
        api.remote["event"] = event().copy(location = "web", etag = "etag2", sequence = 8,
            raw = JSONObject(event().raw!!).put("location", "web").put("etag", "etag2").put("sequence", 8).toString())
        assertEquals(1, run(api, store).uploaded)
        assertEquals("web", api.remote["event"]!!.location); assertEquals(8, api.payloads.single().getInt("sequence"))
        assertEquals(setOf("summary", "sequence"), api.payloads.single().keySet())
        assertEquals(listOf("etag2"), api.etags)
    }
    // Google's adapter (annh.c): a field both sides changed takes the phone's value; nothing waits for the owner.
    @Test fun overlappingCloudChangeTakesThePhonesValueAndKeepsGooglesOtherChanges() {
        val (api, store) = fixture()
        api.remote["event"] = event(title = "web").copy(etag = "etag2", location = "web room",
            raw = JSONObject(event().raw!!).put("summary", "web").put("location", "web room").put("etag", "etag2").toString())
        val report = run(api, store)
        assertEquals(1, report.uploaded); assertEquals(0, report.conflicts); assertTrue(store.local.isEmpty())
        assertEquals("phone", api.remote["event"]!!.title); assertEquals("web room", api.remote["event"]!!.location)
        assertEquals(listOf("etag2"), api.etags); assertEquals("new", store.token)
    }
    // Rows an earlier version held for the owner are settled by the store's choice; HOLD keeps them as they are.
    @Test fun explicitUseGoogleResolvesLegacyHeldConflictWithoutUploading() {
        val (api, store) = fixture(); api.remote["event"] = event(title = "web").copy(etag = "etag2")
        store.local[1] = store.local[1]!!.copy(pending = JSONObject().put("kind", "conflict").put("id", "event").put("fingerprint", "local-v1"))
        assertEquals(1, run(api, store).conflicts); assertTrue(api.payloads.isEmpty())
        store.choice = CalendarConflictChoice.REMOTE
        run(api, store)
        assertEquals("web", store.clean["event"]!!.title); assertTrue(store.local.isEmpty()); assertTrue(api.payloads.isEmpty())
    }
    @Test fun keepPhoneChoiceResolvesLegacyHeldConflictOnGooglesRevision() {
        val (api, store) = fixture()
        api.remote["event"] = event().copy(etag = "etag2", location = "web room",
            raw = JSONObject(event().raw!!).put("location", "web room").put("etag", "etag2").toString())
        store.local[1] = store.local[1]!!.copy(pending = JSONObject().put("kind", "conflict").put("id", "event").put("fingerprint", "local-v1"))
        store.choice = CalendarConflictChoice.LOCAL
        assertEquals(1, run(api, store).uploaded)
        assertEquals(setOf("summary", "sequence"), api.payloads.single().keySet())
        assertEquals("phone", api.remote["event"]!!.title); assertEquals("web room", api.remote["event"]!!.location)
    }
    @Test fun deletingChangedCloudEventDeletesGooglesLatestRevision() {
        val (api, store) = fixture(); store.local[1] = local(deleted = true)
        api.remote["event"] = event().copy(etag = "etag2", location = "web")
        assertEquals(1, run(api, store).uploaded); assertEquals(listOf("DELETE:event"), api.calls.filter { it.startsWith("DELETE:") })
        assertEquals(listOf("etag2"), api.etags); assertTrue(api.remote.isEmpty()); assertTrue(store.local.isEmpty())
    }
    @Test fun preconditionRaceReadsAgainAndSendsThePhonesFieldsInTheSameSync() {
        val (api, store) = fixture()
        var races = 1
        api.beforeWrite = {
            if (races-- > 0) api.remote["event"] = event().copy(etag = "raced", location = "web room",
                raw = JSONObject(event().raw!!).put("location", "web room").put("etag", "raced").toString())
        }
        val report = run(api, store)
        assertEquals(1, report.uploaded); assertEquals(0, report.conflicts); assertTrue(store.local.isEmpty())
        assertEquals(listOf("etag1", "raced"), api.etags); assertEquals("phone", api.remote["event"]!!.title)
        assertEquals("web room", api.remote["event"]!!.location); assertEquals("new", store.token)
    }
    @Test fun eventChangingFasterThanItUploadsStaysChangedForTheNextSync() {
        val (api, store) = fixture()
        var round = 0
        api.beforeWrite = { api.remote["event"] = event().copy(etag = "raced${round++}") }
        val report = run(api, store)
        assertEquals(1, report.conflicts); assertEquals(0, report.uploaded); assertEquals(3, api.etags.size)
        assertTrue(store.local[1]!!.dirty); assertNull(store.local[1]!!.pending); assertEquals("new", store.token)
        api.beforeWrite = null
        assertEquals(1, run(api, store).uploaded); assertEquals("phone", api.remote["event"]!!.title)
    }
    @Test fun lostCreateReplyRecoversByStableIdWithoutSecondPost() {
        val api = Api(); val store = Store(); store.local[1] = local(null, event("").copy(etag = ""))
        api.afterWrite = { throw IOException("reply lost") }
        assertNotNull(run(api, store).failure); assertNotNull(store.local[1]!!.pending)
        api.afterWrite = null
        assertEquals(1, run(api, store).uploaded); assertEquals(1, api.calls.count { it.startsWith("POST:") }); assertEquals(1, api.remote.size)
    }
    @Test fun createNotSentRetriesSameJournalId() {
        val api = Api(); val store = Store(); store.local[1] = local(null, event("").copy(etag = ""))
        api.beforeWrite = { throw IOException("offline before dispatch") }; run(api, store)
        val id = store.local[1]!!.pending!!.getString("id")
        api.beforeWrite = null; run(api, store)
        assertEquals(setOf(id), api.remote.keys); assertEquals("POST:$id", api.calls.last())
    }
    @Test fun updateAndDeleteNotSentReplayOriginalConditionalMutation() {
        for (delete in listOf(false, true)) {
            val (api, store) = fixture(); if (delete) store.local[1] = local(deleted = true)
            api.beforeWrite = { throw IOException("not sent") }; assertNotNull(run(api, store).failure)
            api.beforeWrite = null
            assertEquals(1, run(api, store).uploaded); assertTrue(store.local.isEmpty()); assertEquals(listOf("etag1"), api.etags)
        }
    }
    @Test fun updateAndDeleteLostReplyRecoverWithoutRepeatingWrite() {
        for (delete in listOf(false, true)) {
            val (api, store) = fixture(); if (delete) store.local[1] = local(deleted = true)
            api.afterWrite = { throw IOException("lost response") }; run(api, store); api.afterWrite = null
            assertEquals(1, run(api, store).uploaded); assertEquals(1, api.calls.count { it.startsWith(if (delete) "DELETE:" else "PATCH:") })
        }
    }
    @Test fun concurrentPhoneEditDuringRequestSurvivesAckAndLaterSync() {
        val (api, store) = fixture()
        api.afterWrite = { val now = store.local[1]!!; store.local[1] = now.copy(event = now.event.copy(title = "later"), fingerprint = "local-v2") }
        val first = run(api, store); assertEquals(1, first.conflicts); assertEquals("later", store.local[1]!!.event.title)
        assertNull(store.local[1]!!.pending); api.afterWrite = null
        assertEquals(1, run(api, store).uploaded); assertEquals("later", api.remote["event"]!!.title)
    }
    @Test fun providerAckFailureLeavesJournalForReadback() {
        val (api, store) = fixture(); store.failAck = true
        assertNotNull(run(api, store).failure); store.failAck = false
        assertEquals(1, run(api, store).uploaded); assertEquals(1, api.payloads.size)
    }
    @Test fun recurrenceAndExceptionModifyInstanceRatherThanInsert() {
        val master = event("master").copy(recurrence = listOf("RRULE:FREQ=WEEKLY;COUNT=3", "EXDATE:America/Los_Angeles;20260315T090000"))
        val (masterApi, masterStore) = fixture(master, master.copy(recurrence = listOf("RRULE:FREQ=WEEKLY;COUNT=5", "RDATE:20260329,20260405")))
        run(masterApi, masterStore)
        assertEquals("RDATE;VALUE=DATE:20260329,20260405", masterApi.payloads.single().getJSONArray("recurrence").getString(1))
        val original = event().start!!
        val inherited = event().copy(id = "", masterId = "master", original = original)
        val server = inherited.copy(id = "instance", etag = "instance-etag", raw = JSONObject(event().raw!!)
            .put("id", "instance").put("etag", "instance-etag").put("recurringEventId", "master")
            .put("originalStartTime", GoogleCalendarApi.timeJson(original)).toString())
        val api = Api(); api.instance = server
        val store = Store(); store.local[1] = local(inherited, inherited.copy(title = "one occurrence"))
        assertEquals(1, run(api, store).uploaded)
        assertTrue(api.calls.any { it.startsWith("INSTANCE:master:") }); assertTrue(api.calls.contains("PATCH:instance"))
        assertFalse(api.calls.any { it.startsWith("POST:") }); assertEquals(listOf("instance-etag"), api.etags)
    }
    @Test fun newCancelledExceptionDeletesActualInstanceConditionally() {
        val inherited = event("").copy(masterId = "master", original = event().start)
        val api = Api(); api.instance = inherited.copy(id = "instance", etag = "instance-etag")
        val store = Store(); store.local[1] = local(inherited, inherited.copy(cancelled = true), deleted = true)
        assertEquals(1, run(api, store).uploaded); assertTrue(api.calls.contains("DELETE:instance")); assertEquals(listOf("instance-etag"), api.etags)
    }
    @Test fun allDayAndDstWritesRoundTripWithoutHostZoneDependence() {
        val previous = TimeZone.getDefault(); TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
        try {
            val before = GoogleCalendarApi.parseTime(JSONObject("""{"dateTime":"2026-03-07T09:00:00-08:00","timeZone":"America/Los_Angeles"}"""), "UTC")
            val after = GoogleCalendarApi.parseTime(JSONObject("""{"dateTime":"2026-03-08T09:00:00-07:00","timeZone":"America/Los_Angeles"}"""), "UTC")
            assertEquals(23 * 3600_000L, after.millis - before.millis)
            assertEquals(after, GoogleCalendarApi.parseTime(GoogleCalendarApi.timeJson(after), "UTC"))
            val day = GoogleCalendarApi.parseTime(JSONObject("""{"date":"2026-03-08"}"""), "America/Los_Angeles")
            val end = GoogleCalendarApi.parseTime(JSONObject("""{"date":"2026-03-09"}"""), "America/Los_Angeles")
            val api = Api(); val store = Store(); store.local[1] = local(null, event("").copy(start = day, end = end, recurrence = listOf("RRULE:FREQ=DAILY;COUNT=2")))
            run(api, store)
            val payload = api.payloads.single(); assertEquals("2026-03-08", payload.getJSONObject("start").getString("date"))
            assertFalse(payload.getJSONObject("start").has("dateTime")); assertEquals(86400_000L, api.remote.values.single().end!!.millis - day.millis)
        } finally { TimeZone.setDefault(previous) }
    }
    @Test fun syncTokenPaginationAndExpiredTokenKeepWritesIdempotent() {
        val (api, store) = fixture()
        api.pages = { token, page ->
            if (token == "old") throw CalendarRequestException(410)
            if (page == null) EventPage(listOf(event()), "page2", null) else EventPage(emptyList(), null, "fresh")
        }
        run(api, store); assertEquals(listOf("old", null, null), api.requestedTokens); assertEquals("fresh", store.token)
        assertEquals(1, api.payloads.size)
    }
    @Test fun legacyDirtyRowHydratesOnlyWhenSavedEtagStillMatches() {
        for (matching in listOf(true, false)) {
            val (api, store) = fixture()
            store.local[1] = store.local[1]!!.copy(base = null, unsupported = true)
            if (!matching) api.remote["event"] = event().copy(etag = "newer")
            val report = run(api, store)
            assertEquals(if (matching) 1 else 0, store.hydrateCount)
            assertEquals(if (matching) 1 else 0, report.uploaded)
            if (!matching) assertEquals("conflict", store.local[1]!!.pending!!.getString("kind"))
        }
    }
    @Test fun conditionalHttpTransportReceivesRealIfMatchAndEmptyDeleteResponse() {
        val captured = mutableListOf<Pair<String, Map<String,String>>>()
        val api = GoogleCalendarApi(CalendarTransport { method, url, body, headers ->
            captured += method to headers
            assertTrue(url.startsWith("https://www.googleapis.com/calendar/v3/calendars/"))
            if (method == "DELETE") { assertNull(body); HttpReply(204, "") }
            else HttpReply(200, event().raw!!)
        })
        api.update(calendar, "event", "\"etag\"", JSONObject().put("summary", "edited")); api.delete(calendar, "event", "\"etag\"")
        assertEquals(listOf("PATCH", "DELETE"), captured.map { it.first }); assertTrue(captured.all { it.second["If-Match"] == "\"etag\"" })
    }
    @Test fun codecRoundTripPreservesJournalBaselineAndRawUnknownFields() {
        val base = event().copy(masterId = "master", original = event().start, creationId = "nonce")
        assertEquals(base, CalendarEventCodec.decode(CalendarEventCodec.encode(base)))
    }
    @Test fun recurringInstanceLookupUsesOriginalStartIdentityAndAllDayDates() {
        val original = EventTime(1_772_928_000_000, true, "UTC")
        val urls = mutableListOf<String>()
        val api = GoogleCalendarApi(CalendarTransport { _, url, _, _ ->
            urls += url
            val row = JSONObject(event("instance").raw!!).put("recurringEventId", "master")
                .put("originalStartTime", GoogleCalendarApi.timeJson(original))
            HttpReply(200, JSONObject().put("items", JSONArray().put(row)).toString())
        })
        assertEquals("instance", api.instance(calendar, "master", original)!!.id)
        assertTrue(urls.single().contains("originalStart=2026-03-08")); assertTrue(urls.single().contains("showDeleted=true"))
    }
    @Test fun newPrivateFreeEventAndLaterPrivacyEditAreSentExplicitly() {
        // A sequence of 0 (a new event) is not sent: Google keeps it.
        val api = Api(); val store = Store()
        store.local[1] = local(null, event("").copy(visibility = "private", transparency = "transparent"))
        assertEquals(1, run(api, store).uploaded)
        assertEquals("private", api.payloads.single().getString("visibility"))
        assertEquals("transparent", api.payloads.single().getString("transparency"))
        val base = api.remote.values.single()
        store.local[2] = local(base, base.copy(visibility = "public")).copy(id = 2)
        assertEquals(1, run(api, store).uploaded)
        assertEquals(setOf("visibility"), api.payloads.last().keySet())
    }
    @Test fun pendingUpdateRacedWithCloudChangeIsPlannedAgainOnGooglesRevision() {
        val (api, store) = fixture()
        api.beforeWrite = { throw IOException("not sent") }; run(api, store)
        api.beforeWrite = null
        api.remote["event"] = event(title = "web").copy(etag = "newer", location = "web room",
            raw = JSONObject(event().raw!!).put("summary", "web").put("location", "web room").put("etag", "newer").toString())
        assertEquals(1, run(api, store).uploaded)
        assertEquals(listOf("newer"), api.etags); assertEquals("phone", api.remote["event"]!!.title)
        assertEquals("web room", api.remote["event"]!!.location); assertTrue(store.local.isEmpty())
    }
    @Test fun unreadableRemoteDirtyRowIsNeverUploaded() {
        val (api, store) = fixture()
        api.pages = { _, _ -> EventPage(emptyList(), null, "new", listOf("event")) }
        val report = run(api, store)
        assertEquals(1, report.conflicts); assertEquals(1, report.skipped); assertTrue(api.payloads.isEmpty())
        assertTrue(store.local[1]!!.dirty); assertEquals("new", store.token)
    }

    // An occurrence Google no longer has follows Google (annh: 404 drops the row); a cancelled one is kept as cancelled.
    // The series itself is never read or written for it.
    @Test fun missingOrCancelledNewInstanceFollowsGoogleWithoutTouchingItsSeries() {
        for (cancelled in listOf(false, true)) {
            val inherited = event("").copy(masterId = "master", original = event().start)
            val api = Api(); api.remote["master"] = event("master").copy(recurrence = listOf("RRULE:FREQ=DAILY;COUNT=3"))
            if (cancelled) api.instance = inherited.copy(id = "cancelled-instance", cancelled = true)
            val store = Store(); store.local[1] = local(inherited, inherited.copy(title = "single occurrence"))
            val report = run(api, store)
            assertTrue(api.calls.none { it == "GET:master" || it.startsWith("PATCH:") || it.startsWith("DELETE:") || it.startsWith("POST:") })
            assertNotNull(api.remote["master"]); assertTrue(store.local.isEmpty()); assertEquals(0, report.conflicts)
            if (cancelled) assertTrue(store.clean["cancelled-instance"]!!.cancelled) else assertEquals(1, report.failedUploads)
        }
    }
    @Test fun cloudDeletedLocalEditFollowsGoogle() {
        val (api, store) = fixture(); api.remote.clear()
        val report = run(api, store)
        assertEquals(0, report.conflicts); assertEquals(1, report.failedUploads)
        assertTrue(store.local.isEmpty()); assertTrue(api.remote.isEmpty()); assertTrue(api.payloads.isEmpty())
    }
    @Test fun legacyHeldCloudDeletedLocalEditCanBeDiscardedOrRecreated() {
        for (choice in listOf(CalendarConflictChoice.LOCAL, CalendarConflictChoice.REMOTE)) {
            val (api, store) = fixture(); api.remote.clear()
            store.local[1] = store.local[1]!!.copy(pending = JSONObject().put("kind", "conflict").put("id", "event").put("fingerprint", "local-v1"))
            store.choice = choice; run(api, store)
            assertTrue(store.local.isEmpty())
            if (choice == CalendarConflictChoice.LOCAL) {
                assertEquals(1, api.remote.size); assertEquals("phone", api.remote.values.single().title)
                assertFalse(api.remote.containsKey("event"))
            } else assertTrue(api.remote.isEmpty())
        }
    }
    @Test fun keepPhoneChoiceNeverSilentlyAcknowledgesUnsupportedLocalFields() {
        val (api, store) = fixture()
        store.local[1] = store.local[1]!!.copy(base = null, unsupported = true)
        api.remote["event"] = event(title = "web").copy(etag = "newer")
        assertEquals(1, run(api, store).conflicts); assertEquals("conflict", store.local[1]!!.pending!!.getString("kind"))
        store.choice = CalendarConflictChoice.LOCAL
        val report = run(api, store)
        assertEquals(1, report.failedUploads); assertTrue(api.payloads.isEmpty()); assertTrue(store.local[1]!!.dirty)
    }
    @Test fun oldRowWithoutSyncedCopyFollowsAKeepPhoneStoreInTheSameSync() {
        val (api, store) = fixture()
        store.local[1] = store.local[1]!!.copy(base = null)
        api.remote["event"] = event().copy(etag = "newer", location = "web room",
            raw = JSONObject(event().raw!!).put("location", "web room").put("etag", "newer").toString())
        store.choice = CalendarConflictChoice.LOCAL
        assertEquals(1, run(api, store).uploaded)
        // Without a synced copy every field the phone has differently is the phone's (the location too).
        assertEquals("phone", api.remote["event"]!!.title); assertEquals("room", api.remote["event"]!!.location)
    }

    @Test fun cancelledExceptionIsRetainedAfterDeleteAndLostReplyRecovery() {
        for (loseReply in listOf(false, true)) {
            val base = event("instance").copy(masterId = "master", original = event().start)
            val (api, store) = fixture(base, base.copy(cancelled = true))
            store.local[1] = store.local[1]!!.copy(deleted = true)
            if (loseReply) api.afterWrite = { throw IOException("delete reply lost") }
            run(api, store); api.afterWrite = null
            if (loseReply) run(api, store)
            val cancelled = store.clean["instance"]!!
            assertTrue(cancelled.cancelled); assertEquals("master", cancelled.masterId); assertEquals(base.original, cancelled.original)
            assertEquals(1, api.calls.count { it == "DELETE:instance" })
        }
    }
    @Test fun useGoogleAppliesCancelledExceptionRatherThanResurrectingOccurrence() {
        val base = event("instance").copy(masterId = "master", original = event().start)
        val (api, store) = fixture(base, base.copy(title = "phone"))
        api.remote["instance"] = base.copy(cancelled = true, etag = "cancelled")
        run(api, store); store.choice = CalendarConflictChoice.REMOTE
        run(api, store)
        assertTrue(store.clean["instance"]!!.cancelled); assertEquals("master", store.clean["instance"]!!.masterId)
        assertTrue(api.payloads.isEmpty())
    }

    @Test fun alreadyCancelledOccurrenceIsRetainedWhenPhoneAlsoDeletedIt() {
        for (knownId in listOf(false, true)) {
            val base = event(if (knownId) "instance" else "").copy(masterId = "master", original = event().start)
            val api = Api(); val cancelled = base.copy(id = "instance", cancelled = true, etag = "cancelled")
            if (knownId) api.remote["instance"] = cancelled else api.instance = cancelled
            val store = Store(); store.local[1] = local(base, base.copy(cancelled = true), deleted = true)
            run(api, store)
            assertTrue(store.clean["instance"]!!.cancelled); assertEquals("master", store.clean["instance"]!!.masterId)
            assertTrue(api.payloads.isEmpty())
        }
    }

    @Test fun hydrationConflictWaitsForOwnerWithoutEnteringMutationReadback() {
        val (api, store) = fixture()
        store.local[1] = store.local[1]!!.copy(base = null)
        store.hydrateConflict = true
        val report = run(api, store)
        assertNull(report.failure); assertEquals(1, report.conflicts); assertEquals(0, report.uploaded)
        assertEquals("new", store.token); assertTrue(api.payloads.isEmpty())
        assertEquals("conflict", store.local[1]!!.pending!!.getString("kind"))
        assertEquals(listOf("GET:event"), api.calls)
    }

    @Test fun editingInheritedPopupReminderPreservesCalendarEmailDefault() {
        val listApi = GoogleCalendarApi(CalendarTransport { _, _, _, _ -> HttpReply(200, """{
            "items":[{"id":"chosen","accessRole":"owner","timeZone":"America/Los_Angeles",
            "defaultReminders":[{"method":"popup","minutes":10},{"method":"email","minutes":30}]}]}
        """) })
        val selected = listApi.calendars(null).calendars.single()
        assertEquals(listOf(10), selected.reminders)
        assertEquals(listOf(CalendarReminder("popup", 10), CalendarReminder("email", 30)), selected.defaultReminders)
        val base = event().copy(useDefaultReminders = true,
            raw = JSONObject(event().raw!!).put("reminders", JSONObject().put("useDefault", true)).toString())
        val (api, store) = fixture(base, base.copy(reminders = listOf(5), useDefaultReminders = false))
        api.calendarValue = selected
        assertEquals(1, run(api, store).uploaded)
        val reminders = api.payloads.single().getJSONObject("reminders")
        assertFalse(reminders.getBoolean("useDefault"))
        val overrides = reminders.getJSONArray("overrides")
        assertEquals(2, overrides.length())
        assertEquals("email", overrides.getJSONObject(0).getString("method")); assertEquals(30, overrides.getJSONObject(0).getInt("minutes"))
        assertEquals("popup", overrides.getJSONObject(1).getString("method")); assertEquals(5, overrides.getJSONObject(1).getInt("minutes"))
    }
    // Overrides carry popups and e-mails only (Google no longer accepts SMS), at most five with the phone's popups first
    // (Google's adapter sends the first five, annh.v); a popup edit is never blocked by a calendar default.
    @Test fun inheritedRemindersGoOutAsValidOverridesWithThePhonesPopupsFirst() {
        val defaults = listOf(
            listOf(CalendarReminder("sms", 30)) to emptyList(),
            listOf(CalendarReminder("email", -1)) to emptyList(),
            (1..5).map { CalendarReminder("email", it) } to (1..4).toList())
        for ((previous, emails) in defaults) {
            val base = event().copy(useDefaultReminders = true,
                raw = JSONObject(event().raw!!).put("reminders", JSONObject().put("useDefault", true)).toString())
            val (api, store) = fixture(base, base.copy(reminders = listOf(5), useDefaultReminders = false))
            api.calendarValue = calendar.copy(defaultReminders = previous)
            val report = run(api, store)
            assertNull(report.failure); assertEquals(1, report.uploaded)
            val overrides = api.payloads.single().getJSONObject("reminders").getJSONArray("overrides")
            val sent = (0 until overrides.length()).map { overrides.getJSONObject(it) }
            assertEquals(emails, sent.filter { it.getString("method") == "email" }.map { it.getInt("minutes") })
            assertEquals(listOf(5), sent.filter { it.getString("method") == "popup" }.map { it.getInt("minutes") })
        }
    }
    @Test fun switchingBackToDefaultRemindersDeletesTheOverrides() {
        val base = event()
        val (api, store) = fixture(base, base.copy(useDefaultReminders = true, reminders = listOf(10)))
        assertEquals(1, run(api, store).uploaded)
        val reminders = api.payloads.single().getJSONObject("reminders")
        assertTrue(reminders.getBoolean("useDefault")); assertTrue(reminders.isNull("overrides"))
        assertFalse(JSONObject(api.remote["event"]!!.raw!!).getJSONObject("reminders").has("overrides"))
    }


    // --- Google adapter parity: guests, RSVP, colours, status, every reminder method, extended properties, refusals ---

    private fun rich(etag: String = "etag1", change: (JSONObject) -> Unit = {}): RemoteEvent {
        val row = JSONObject(event().raw!!).put("etag", etag)
            .put("attendees", JSONArray("""[{"email":"me@example.invalid","self":true,"responseStatus":"needsAction"},
                {"email":"guest@example.invalid","displayName":"Guest","responseStatus":"accepted","comment":"kept"}]"""))
            .put("extendedProperties", JSONObject("""{"shared":{"keep":"g"},"private":{"mine":"1","alarmReminder-0":"15"}}"""))
        change(row)
        return GoogleCalendarApi.parseEvent(row, calendar)
    }
    /** A store that reads back every field (Wave 2's AndroidCalendarStore). */
    private fun richFixture(base: RemoteEvent, edit: RemoteEvent, remote: RemoteEvent = base): Pair<Api, Store> {
        val api = Api(); api.remote[remote.id] = remote
        val store = Store(); store.local[1] = local(base, edit).copy(represented = CalendarEventFields.ALL)
        return api to store
    }
    private fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }

    @Test fun rsvpSendsGooglesGuestListWithThisAccountsResponse() {
        val base = rich()
        val (api, store) = richFixture(base, base.copy(attendees = base.attendees.map { if (it.self) it.copy(responseStatus = "accepted") else it }))
        assertEquals(1, run(api, store).uploaded)
        val patch = api.payloads.single()
        assertEquals(setOf("attendees", "sequence"), patch.keySet())
        val guests = patch.getJSONArray("attendees").objects().associateBy { it.getString("email") }
        assertEquals("accepted", guests.getValue("me@example.invalid").getString("responseStatus"))
        // Google's entries keep what the phone does not carry.
        assertEquals("kept", guests.getValue("guest@example.invalid").getString("comment"))
        assertEquals("accepted", api.remote["event"]!!.attendees.single { it.self }.responseStatus)
    }
    @Test fun guestChangesMergeWithGuestsGoogleAddedMeanwhile() {
        val base = rich()
        val phone = base.copy(attendees = base.attendees.filter { it.self } + RemoteAttendee("new@example.invalid", optional = true))
        val latest = rich("etag2") { it.getJSONArray("attendees").put(JSONObject().put("email", "web@example.invalid")) }
        val (api, store) = richFixture(base, phone, latest)
        assertEquals(1, run(api, store).uploaded)
        val guests = api.payloads.single().getJSONArray("attendees").objects().associateBy { it.getString("email") }
        assertEquals(setOf("me@example.invalid", "web@example.invalid", "new@example.invalid"), guests.keys)
        assertTrue(guests.getValue("new@example.invalid").getBoolean("optional")); assertEquals(listOf("etag2"), api.etags)
    }

    // P1 regression: marking a guest optional on the phone keeps Google's concurrent RSVP change for that same guest.
    @Test fun guestOptionalEditPreservesGooglesConcurrentResponseStatus() {
        val base = rich()
        val phone = base.copy(attendees = base.attendees.map {
            if (it.email == "guest@example.invalid") it.copy(optional = true) else it
        })
        val latest = rich("etag2") { row ->
            row.getJSONArray("attendees").getJSONObject(1).put("responseStatus", "declined")
        }
        val (api, store) = richFixture(base, phone, latest)
        assertEquals(1, run(api, store).uploaded)
        val guests = api.payloads.single().getJSONArray("attendees").objects().associateBy { it.getString("email") }
        val guest = guests.getValue("guest@example.invalid")
        assertTrue(guest.getBoolean("optional"))
        assertEquals("declined", guest.getString("responseStatus"))
    }

    // P1 regression: changing popups on the phone keeps Google's concurrent e-mail reminder edit, and changing e-mail
    // reminders on the phone keeps Google's concurrent popup reminder edit.
    @Test fun reminderEditsPreserveConcurrentGoogleEditsToTheOtherReminderMethod() {
        val base = rich { it.put("reminders", JSONObject().put("useDefault", false).put("overrides", JSONArray()
            .put(JSONObject().put("method", "popup").put("minutes", 10))
            .put(JSONObject().put("method", "email").put("minutes", 30)))) }
        // Case 1: phone changes popup 10->20, Google concurrently changes email 30->60.
        run {
            val phone = base.copy(reminders = listOf(20))
            val latest = rich("etag2") { it.put("reminders", JSONObject().put("useDefault", false).put("overrides", JSONArray()
                .put(JSONObject().put("method", "popup").put("minutes", 10))
                .put(JSONObject().put("method", "email").put("minutes", 60)))) }
            val (api, store) = richFixture(base, phone, latest)
            assertEquals(1, run(api, store).uploaded)
            val sent = api.payloads.single().getJSONObject("reminders").getJSONArray("overrides").objects()
            assertEquals(listOf(20), sent.filter { it.getString("method") == "popup" }.map { it.getInt("minutes") })
            assertEquals(listOf(60), sent.filter { it.getString("method") == "email" }.map { it.getInt("minutes") })
        }
        // Case 2: phone changes email 30->45, Google concurrently changes popup 10->5.
        run {
            val phone = base.copy(otherReminders = base.otherReminders.filter { it.method != "email" } + CalendarReminder("email", 45))
            val latest = rich("etag3") { it.put("reminders", JSONObject().put("useDefault", false).put("overrides", JSONArray()
                .put(JSONObject().put("method", "popup").put("minutes", 5))
                .put(JSONObject().put("method", "email").put("minutes", 30)))) }
            val (api, store) = richFixture(base, phone, latest)
            assertEquals(1, run(api, store).uploaded)
            val sent = api.payloads.single().getJSONObject("reminders").getJSONArray("overrides").objects()
            assertEquals(listOf(5), sent.filter { it.getString("method") == "popup" }.map { it.getInt("minutes") })
            assertEquals(listOf(45), sent.filter { it.getString("method") == "email" }.map { it.getInt("minutes") })
        }
    }
    // P1 regression: only the e-mail reminder changed on an event inheriting the calendar's defaults (popup 10, e-mail 30),
    // while Google set explicit reminders meanwhile: the phone's e-mail goes out with Google's popup, not the inherited one.
    @Test fun emailOnlyEditOfInheritedRemindersKeepsGooglesExplicitPopup() {
        val base = event().copy(useDefaultReminders = true,
            raw = JSONObject(event().raw!!).put("reminders", JSONObject().put("useDefault", true)).toString())
        assertEquals(listOf(10), base.reminders); assertEquals(listOf(CalendarReminder("email", 30)), base.otherReminders)
        val phone = base.copy(useDefaultReminders = false, otherReminders = listOf(CalendarReminder("email", 45)))
        val latest = GoogleCalendarApi.parseEvent(JSONObject(event().raw!!).put("etag", "etag2").put("reminders", JSONObject()
            .put("useDefault", false).put("overrides", JSONArray()
                .put(JSONObject().put("method", "popup").put("minutes", 25))
                .put(JSONObject().put("method", "email").put("minutes", 30)))), calendar)
        val (api, store) = richFixture(base, phone, latest)
        api.calendarValue = calendar.copy(defaultReminders = listOf(CalendarReminder("popup", 10), CalendarReminder("email", 30)))
        assertEquals(1, run(api, store).uploaded)
        val reminders = api.payloads.single().getJSONObject("reminders")
        assertFalse(reminders.getBoolean("useDefault"))
        val sent = reminders.getJSONArray("overrides").objects()
        assertEquals(listOf(25), sent.filter { it.getString("method") == "popup" }.map { it.getInt("minutes") })
        assertEquals(listOf(45), sent.filter { it.getString("method") == "email" }.map { it.getInt("minutes") })
        assertEquals(listOf(25), api.remote["event"]!!.reminders)
        assertEquals(listOf(CalendarReminder("email", 45)), api.remote["event"]!!.otherReminders)
    }
    // A write reply that omits guests (more than maxAttendees) is not the event's guest list: the acknowledgement takes
    // Google's own copy, which lists them all.
    @Test fun replyWithOmittedGuestsIsAcknowledgedWithGooglesWholeList() {
        val base = rich()
        val (api, store) = richFixture(base, base.copy(title = "phone"))
        api.partialReplies = true
        assertEquals(1, run(api, store).uploaded)
        assertEquals(listOf("GET:event", "PATCH:event", "GET:event"), api.calls)
        val acknowledged = store.clean["event"]!!
        assertFalse(acknowledged.attendeesOmitted)
        assertEquals(setOf("me@example.invalid", "guest@example.invalid"), acknowledged.attendees.map { it.email }.toSet())
        assertEquals("phone", acknowledged.title)
    }
    @Test fun omittedGuestListSendsOnlyThisAccountsResponse() {
        val base = rich { it.put("attendees", JSONArray().put(JSONObject().put("email", "me@example.invalid").put("self", true)
            .put("responseStatus", "needsAction"))).put("attendeesOmitted", true) }
        val (api, store) = richFixture(base, base.copy(attendees = listOf(base.attendees.single().copy(responseStatus = "declined"))))
        assertEquals(1, run(api, store).uploaded)
        val patch = api.payloads.single()
        assertTrue(patch.getBoolean("attendeesOmitted"))
        assertEquals("declined", patch.getJSONArray("attendees").objects().single().getString("responseStatus"))
        assertEquals("declined", api.remote["event"]!!.attendees.single { it.self }.responseStatus)
        // Other guests cannot be changed from a partial list: reported, never a list that wipes Google's.
        val (other, otherStore) = richFixture(base, base.copy(attendees = base.attendees + RemoteAttendee("new@example.invalid")))
        val report = run(other, otherStore)
        assertEquals(1, report.failedUploads); assertEquals(listOf(0), otherStore.failures); assertTrue(other.payloads.isEmpty())
        assertEquals("new", otherStore.token)
    }
    @Test fun storeWithoutGuestsColoursOrPropertiesNeverSendsTheirAbsence() {
        val base = rich()
        val (api, store) = fixture(base, base.copy(title = "phone", attendees = emptyList(), colorId = "5", status = "tentative",
            sharedProperties = emptyMap(), privateProperties = emptyMap(), otherReminders = emptyList()))
        assertEquals(1, run(api, store).uploaded)
        assertEquals(setOf("summary", "sequence"), api.payloads.single().keySet())
        assertEquals(2, api.remote["event"]!!.attendees.size); assertEquals(mapOf("keep" to "g"), api.remote["event"]!!.sharedProperties)
    }
    @Test fun colourStatusAndRemindersOfEveryMethodUploadAndClear() {
        val base = rich()
        assertEquals(listOf(CalendarReminder("email", 30), CalendarReminder("alarm", 15)), base.otherReminders)
        val (api, store) = richFixture(base, base.copy(colorId = "5", status = "tentative",
            otherReminders = listOf(CalendarReminder("email", 60), CalendarReminder("alarm", 5), CalendarReminder("alarm", 30))))
        assertEquals(1, run(api, store).uploaded)
        val patch = api.payloads.single()
        assertEquals("5", patch.getString("colorId")); assertEquals("tentative", patch.getString("status"))
        assertEquals(listOf("email" to 60, "popup" to 10), patch.getJSONObject("reminders").getJSONArray("overrides").objects()
            .map { it.getString("method") to it.getInt("minutes") })
        assertEquals(mapOf("alarmReminder-0" to "5", "alarmReminder-1" to "30"),
            patch.getJSONObject("extendedProperties").getJSONObject("private").toMap())
        val uploaded = api.remote["event"]!!
        assertEquals("5", uploaded.colorId); assertEquals("tentative", uploaded.status)
        assertEquals(listOf(CalendarReminder("email", 60), CalendarReminder("alarm", 5), CalendarReminder("alarm", 30)), uploaded.otherReminders)
        assertEquals("1", uploaded.privateProperties["mine"])
        store.local[1] = local(uploaded, uploaded.copy(colorId = null, otherReminders = listOf(CalendarReminder("email", 60))))
            .copy(represented = CalendarEventFields.ALL)
        assertEquals(1, run(api, store).uploaded)
        val clear = api.payloads.last()
        assertTrue(clear.isNull("colorId")); assertFalse(clear.has("reminders"))
        val alarms = clear.getJSONObject("extendedProperties").getJSONObject("private")
        assertTrue(alarms.isNull("alarmReminder-0") && alarms.isNull("alarmReminder-1"))
        assertNull(api.remote["event"]!!.colorId); assertEquals(listOf(CalendarReminder("email", 60)), api.remote["event"]!!.otherReminders)
    }
    @Test fun extendedPropertiesChangeKeyByKey() {
        val base = rich()
        val (api, store) = richFixture(base, base.copy(sharedProperties = mapOf("keep" to "g", "add" to "p"),
            privateProperties = base.privateProperties - "mine"))
        assertEquals(1, run(api, store).uploaded)
        val properties = api.payloads.single().getJSONObject("extendedProperties")
        assertEquals(mapOf("add" to "p"), properties.getJSONObject("shared").toMap())
        assertTrue(properties.getJSONObject("private").isNull("mine")); assertEquals(1, properties.getJSONObject("private").length())
        val remote = api.remote["event"]!!
        assertEquals(mapOf("keep" to "g", "add" to "p"), remote.sharedProperties); assertFalse("mine" in remote.privateProperties)
        assertEquals(listOf(CalendarReminder("alarm", 15)), remote.otherReminders.filter { it.method == "alarm" })
    }
    @Test fun valuesTheApiCannotCarryAreReportedAndNeverStopTheCheckpoint() {
        for (edit in listOf<(RemoteEvent) -> RemoteEvent>({ it.copy(colorId = "99") },
            { it.copy(end = it.start!!.copy(millis = it.start!!.millis - 60_000)) },
            { it.copy(attendees = it.attendees + RemoteAttendee("", id = "profile-only")) })) {
            val base = rich()
            val (api, store) = richFixture(base, edit(base))
            val report = run(api, store)
            assertEquals(1, report.failedUploads); assertEquals(listOf(0), store.failures)
            assertTrue(api.payloads.isEmpty()); assertTrue(store.local[1]!!.dirty); assertEquals("new", store.token)
        }
    }
    @Test fun newEventCarriesEveryRepresentedField() {
        val api = Api(); val store = Store()
        val created = event("").copy(etag = "", colorId = "3", status = "tentative",
            attendees = listOf(RemoteAttendee("guest@example.invalid", "Guest")), sharedProperties = mapOf("a" to "b"),
            otherReminders = listOf(CalendarReminder("email", 30), CalendarReminder("alarm", 10)))
        store.local[1] = local(null, created).copy(represented = CalendarEventFields.ALL)
        assertEquals(1, run(api, store).uploaded)
        val insert = api.payloads.single()
        val id = insert.getJSONObject("extendedProperties").getJSONObject("private").getString("cyclonSyncCreate")
        assertEquals(mapOf("alarmReminder-0" to "10", "cyclonSyncCreate" to id), insert.getJSONObject("extendedProperties").getJSONObject("private").toMap())
        assertEquals(mapOf("a" to "b"), insert.getJSONObject("extendedProperties").getJSONObject("shared").toMap())
        assertEquals("3", insert.getString("colorId")); assertEquals("tentative", insert.getString("status"))
        assertEquals("guest@example.invalid", insert.getJSONArray("attendees").objects().single().getString("email"))
        assertEquals(id, api.remote.values.single().creationId)
        // An uncoloured new event without guests sends neither.
        val api2 = Api(); val store2 = Store()
        store2.local[1] = local(null, event("").copy(etag = "", attendees = emptyList())).copy(represented = CalendarEventFields.ALL)
        run(api2, store2); assertFalse(api2.payloads.single().has("colorId")); assertFalse(api2.payloads.single().has("attendees"))
    }
    @Test fun refusedEditTakesGooglesCopyBackAndRefusedCreateStaysOnThePhone() {
        val (api, store) = fixture()
        api.beforeWrite = { throw CalendarRequestException(403, reason = "forbiddenForNonOrganizer") }
        val report = run(api, store)
        assertEquals(1, report.failedUploads); assertTrue(store.local.isEmpty()); assertEquals("original", store.clean["event"]!!.title)
        assertEquals("new", store.token)
        // A create Google forbids is the owner's draft: the store keeps it (reported as failed), it is never removed.
        val created = Api(); val createStore = Store(); createStore.local[1] = local(null, event("").copy(etag = ""))
        created.beforeWrite = { throw CalendarRequestException(403, reason = "forbidden") }
        assertEquals(1, run(created, createStore).failedUploads); assertEquals(listOf(403), createStore.failures)
        assertNotNull(createStore.local[1]); assertNull(createStore.local[1]!!.pending); assertTrue(created.remote.isEmpty())
        assertEquals("new", createStore.token)
    }
    // A 403 for the account's authorization (the token's scope, its sign-in) is no refusal of one event: it stops the run like
    // a 401, rejects the journal, and neither the row nor the checkpoint moves.
    @Test fun anAccountLevelRefusalStopsTheRun() {
        for (reason in listOf("insufficientPermissions", "authError")) for (create in listOf(false, true)) {
            val (api, store) = if (create) Api() to Store().also { it.local[1] = local(null, event("").copy(etag = "")) } else fixture()
            val refusal = CalendarRequestException(403, reason = reason)
            assertTrue(refusal.unauthorized)
            api.beforeWrite = { throw refusal }
            try { run(api, store); fail() } catch (e: CalendarRequestException) { assertSame(refusal, e) }
            assertNull(store.local[1]!!.pending); assertTrue(store.local[1]!!.dirty)
            assertTrue(store.failures.isEmpty()); assertEquals("old", store.token)
        }
    }
    // A store error after Google took the change (an IllegalArgumentException of the acknowledgement) is no refusal: the row is
    // counted as failed, never reported to uploadFailed, and keeps its journal, which the next sync reads back without
    // writing again.
    @Test fun aStoreErrorAfterGoogleTookTheChangeKeepsTheJournal() {
        for (create in listOf(false, true)) {
            val (api, store) = if (create) Api() to Store().also { it.local[1] = local(null, event("").copy(etag = "")) } else fixture()
            store.ackError = IllegalArgumentException("store")
            val report = run(api, store)
            assertNull(report.failure); assertEquals(1, report.failedUploads)
            assertTrue(store.failures.isEmpty()); assertNotNull(store.local[1]!!.pending)
            store.ackError = null
            assertEquals(1, run(api, store).uploaded)
            assertEquals(1, api.calls.count { it.startsWith(if (create) "POST:" else "PATCH:") })
            assertTrue(store.local.isEmpty())
        }
    }
    // A failed upload of a row whose newer Google revision the download skipped holds the checkpoint, so that revision is
    // downloaded again; a revision the phone already had does not.
    @Test fun aFailedUploadHoldsTheCheckpointOnlyOverASkippedNewerRevision() {
        for (newer in listOf(false, true)) {
            val (api, store) = fixture()
            if (newer) api.remote["event"] = event(title = "web").copy(etag = "etag-web")
            api.beforeWrite = { throw CalendarRequestException(400, reason = "invalid") }
            assertEquals(1, run(api, store).failedUploads)
            assertEquals(if (newer) "old" else "new", store.token)
        }
    }
    @Test fun eventGoneBeforeTheEditArrivesFollowsGoogle() {
        for (status in listOf(404, 410)) {
            val (api, store) = fixture()
            api.beforeWrite = { throw CalendarRequestException(status) }
            val report = run(api, store)
            assertEquals(1, report.failedUploads); assertTrue(store.local.isEmpty()); assertEquals("new", store.token)
        }
    }
    @Test fun otherRefusalIsLeftToTheStoreAndRateLimitsStopTheRun() {
        val (api, store) = fixture()
        api.beforeWrite = { throw CalendarRequestException(400, reason = "invalid") }
        val report = run(api, store)
        assertEquals(1, report.failedUploads); assertEquals(listOf(400), store.failures)
        assertNull(store.local[1]!!.pending); assertTrue(store.local[1]!!.dirty); assertEquals("new", store.token)
        for (limit in listOf(CalendarRequestException(429), CalendarRequestException(403, rateLimited = true, reason = "quotaExceeded"))) {
            val (limited, limitedStore) = fixture()
            limited.beforeWrite = { throw limit }
            try { run(limited, limitedStore); fail() } catch (e: CalendarRequestException) { assertSame(limit, e) }
            assertNull(limitedStore.local[1]!!.pending); assertEquals("old", limitedStore.token)
        }
    }
    @Test fun unsupportedRowIsReportedAndNeverStopsTheCheckpoint() {
        val (api, store) = fixture(); store.local[1] = store.local[1]!!.copy(unsupported = true)
        val report = run(api, store)
        assertEquals(1, report.failedUploads); assertEquals(listOf(0), store.failures); assertTrue(api.payloads.isEmpty())
        assertEquals("new", store.token)
    }
    @Test fun seriesDeleteWithChangedOccurrencesSendsOneDelete() {
        val master = event("master").copy(recurrence = listOf("RRULE:FREQ=DAILY;COUNT=3"))
        val instance = event("instance").copy(masterId = "master", original = event().start)
        val api = Api(); api.remote["master"] = master; api.remote["instance"] = instance
        val store = Store()
        store.local[1] = LocalEvent(1, master, true, true, master, fingerprint = "master-v1")
        store.local[2] = LocalEvent(2, instance.copy(title = "moved"), false, true, instance, fingerprint = "instance-v1")
        store.local[3] = LocalEvent(3, instance.copy(id = "", title = "new exception", original = instance.start!!.copy(millis = instance.start.millis + 86_400_000)),
            false, true, null, fingerprint = "new-v1")
        val report = run(api, store)
        assertEquals(listOf("GET:master", "DELETE:master"), api.calls)
        assertEquals(0, report.conflicts); assertEquals(0, report.failedUploads); assertEquals(1, report.uploaded)
        assertTrue(store.local.isEmpty()); assertNull(store.clean["master"])
    }
    @Test fun refusedSeriesDeleteKeepsItsOccurrencesChanged() {
        val master = event("master").copy(recurrence = listOf("RRULE:FREQ=DAILY;COUNT=3"))
        val instance = event("instance").copy(masterId = "master", original = event().start)
        val api = Api(); api.remote["master"] = master; api.remote["instance"] = instance
        val store = Store()
        store.local[1] = LocalEvent(1, master, true, true, master, fingerprint = "master-v1")
        store.local[2] = LocalEvent(2, instance.copy(title = "moved"), false, true, instance, fingerprint = "instance-v1")
        api.beforeWrite = { throw CalendarRequestException(403) }
        val report = run(api, store)
        assertEquals(1, report.failedUploads); assertEquals(1, report.conflicts)
        assertEquals(master, store.clean["master"]); assertNull(store.local[1]); assertTrue(store.local[2]!!.dirty)
        assertTrue(api.calls.none { it.endsWith(":instance") })
    }
    @Test fun newOccurrenceExceptionWithoutSyncedCopyPatchesWhatItChanged() {
        val original = event().start!!
        val server = event("instance").copy(masterId = "master", original = original, raw = JSONObject(event().raw!!)
            .put("id", "instance").put("recurringEventId", "master").put("originalStartTime", GoogleCalendarApi.timeJson(original)).toString())
        val api = Api(); api.instance = server
        val store = Store(); store.local[1] = LocalEvent(1, server.copy(id = "", etag = "", title = "moved"), false, true, null, fingerprint = "x")
        val report = run(api, store)
        assertEquals(1, report.uploaded); assertEquals(0, report.conflicts)
        assertEquals(listOf("PATCH:instance"), api.calls.filter { it.startsWith("PATCH:") || it.startsWith("POST:") })
        assertEquals(setOf("summary", "sequence"), api.payloads.single().keySet())
    }

    @Test fun zeroLengthTimedEventUploadsWhileZeroLengthAllDayEventIsRejected() {
        val t = EventTime(1_760_000_000_000L, false, "UTC")
        val timed = event().copy(id = "", etag = "", title = "reminder ping", start = t, end = t)
        val api = Api()
        val store = Store()
        store.local[1] = LocalEvent(1, timed, false, true, null, fingerprint = "fp-timed")
        val report = run(api, store)
        assertEquals(1, report.uploaded); assertEquals(0, report.failedUploads)
        assertEquals(1, api.payloads.size)

        val day = EventTime(1_760_054_400_000L, true, "UTC")
        val allDay = event().copy(id = "", etag = "", title = "zero day", start = day, end = day)
        val api2 = Api()
        val store2 = Store()
        store2.local[2] = LocalEvent(2, allDay, false, true, null, fingerprint = "fp-day")
        val report2 = run(api2, store2)
        assertEquals(0, report2.uploaded); assertEquals(1, report2.failedUploads)
        assertTrue(api2.payloads.isEmpty())
    }
}
