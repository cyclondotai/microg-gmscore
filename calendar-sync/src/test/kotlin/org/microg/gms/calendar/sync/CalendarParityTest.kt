/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.calendar.sync

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.microg.gms.people.sync.HttpReply
import java.net.URLDecoder

/** What Google's own adapter (com.google.android.syncadapters.calendar) reads, requests and writes, and this engine now too. */
class CalendarParityTest {
    private val calendar = RemoteCalendar("me@example.invalid", "Me", "UTC", "#9fc6e7", listOf(10), accessRole = "owner",
        defaultReminders = listOf(CalendarReminder("popup", 10), CalendarReminder("email", 30)))
    private fun query(url: String): Map<String, String> = url.substringAfter('?', "").split('&').filter(String::isNotBlank)
        .associate { URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8") }

    @Test fun calendarListAsksForEveryCalendarAndReadsTheOwnersNamesColoursAndRoles() {
        val urls = mutableListOf<String>()
        val api = GoogleCalendarApi(CalendarTransport { _, url, _, _ -> urls += url; HttpReply(200, """{"items":[
            {"id":"me@example.invalid","summary":"me@example.invalid","summaryOverride":"Personal","accessRole":"owner","primary":true,
             "colorId":"15","backgroundColor":"#9fc6e7","selected":true},
            {"id":"busy@example.invalid","summary":"Colleague","accessRole":"freeBusyReader","selected":true},
            {"id":"en.german#holiday@group.v.calendar.google.com","summary":"Holidays","accessRole":"reader","selected":true},
            {"id":"de.german.official@holiday.calendar.google.com","summary":"Official","accessRole":"reader","selected":true},
            {"id":"family01@group.calendar.google.com","summary":"Family","accessRole":"reader","selected":true,"categories":["family"]},
            {"id":"custom","summary":"Custom","summaryOverride":"","accessRole":"writer","colorId":"15","backgroundColor":"#123456","selected":true}
            ]}""", 0) })
        val calendars = api.calendars(null).calendars.associateBy { it.id }
        // No minAccessRole and showHidden=true: free/busy and hidden calendars get a row as with Google's adapter.
        val params = query(urls.single())
        assertFalse(params.containsKey("minAccessRole")); assertEquals("250", params["maxResults"]); assertEquals("true", params["showHidden"])
        val me = calendars.getValue("me@example.invalid")
        assertEquals("Personal", me.title); assertEquals("me@example.invalid", me.summary); assertEquals("15", me.colorId)
        assertEquals(700, me.accessLevel); assertTrue(me.syncByDefault)
        assertEquals("15", GoogleCalendarColors.calendarColorKey(me))
        val busy = calendars.getValue("busy@example.invalid")
        assertEquals(100, busy.accessLevel); assertFalse(busy.writable); assertFalse(busy.syncByDefault)
        assertTrue(calendars.getValue("en.german#holiday@group.v.calendar.google.com").let { it.holiday && it.syncByDefault })
        assertTrue(calendars.getValue("de.german.official@holiday.calendar.google.com").let { it.holiday && it.syncByDefault })
        val family = calendars.getValue("family01@group.calendar.google.com")
        assertEquals(listOf("family"), family.categories); assertTrue(family.family); assertTrue(family.syncByDefault)
        val custom = calendars.getValue("custom")
        assertEquals("Custom", custom.title); assertEquals(600, custom.accessLevel)
        // A colour the owner picked outside the palette has no colour key.
        assertEquals("", GoogleCalendarColors.calendarColorKey(custom))
    }

    @Test fun paletteMatchesGooglesColoursAndArgbParses() {
        assertEquals(24, GoogleCalendarColors.calendar.size); assertEquals(11, GoogleCalendarColors.event.size)
        assertEquals(0xFF9FC6E7.toInt(), GoogleCalendarColors.calendar["15"]); assertEquals(0xFFDC2127.toInt(), GoogleCalendarColors.event["11"])
        assertEquals(0xFF9FC6E7.toInt(), GoogleCalendarColors.argb("#9fc6e7")); assertNull(GoogleCalendarColors.argb("blue"))
    }

    private val full = JSONObject("""{"id":"e","etag":"\"x\"","status":"tentative","colorId":"11","summary":"s","sequence":2,
        "start":{"dateTime":"2026-12-07T09:00:00Z"},"end":{"dateTime":"2026-12-07T10:00:00Z"},
        "reminders":{"useDefault":false,"overrides":[{"method":"popup","minutes":10},{"method":"email","minutes":1440},{"method":"sms","minutes":5}]},
        "attendees":[{"email":"Me@Example.invalid","self":true,"organizer":true,"responseStatus":"tentative"},
          {"email":"guest@example.invalid","displayName":"Guest","responseStatus":"accepted","optional":true,"id":"4711"},
          {"email":"room@resource.calendar.google.com","resource":true,"responseStatus":"accepted"},
          {"id":"123","displayName":"no address"},{"displayName":"nothing to match"}],
        "attendeesOmitted":true,
        "extendedProperties":{"shared":{"s":"1"},"private":{"p":"2","alarmReminder-0":"15","alarmReminder-1":"bogus","cyclonSyncCreate":"nonce"}},
        "hangoutLink":"https://meet.google.com/abc-defg-hij","conferenceData":{"conferenceId":"abc-defg-hij"}}""")

    @Test fun eventsCarryGuestsStatusColourEveryReminderPropertiesAndMeetLink() {
        val event = GoogleCalendarApi.parseEvent(full, calendar)
        assertEquals("tentative", event.status); assertFalse(event.cancelled); assertEquals("tentative", event.apiStatus)
        assertEquals("11", event.colorId)
        assertEquals(listOf(10), event.reminders)
        assertEquals(listOf(CalendarReminder("email", 1440), CalendarReminder("alarm", 15)), event.otherReminders)
        assertEquals(listOf(CalendarReminder("popup", 10), CalendarReminder("email", 1440), CalendarReminder("alarm", 15)), event.reminderEntries)
        val guests = event.attendees.associateBy { it.key }
        assertEquals(setOf("email:me@example.invalid", "email:guest@example.invalid", "email:room@resource.calendar.google.com", "id:123"), guests.keys)
        assertTrue(guests.getValue("email:me@example.invalid").let { it.self && it.organizer && it.responseStatus == "tentative" })
        assertTrue(guests.getValue("email:guest@example.invalid").let { it.optional && it.displayName == "Guest" && it.id == "4711" })
        assertTrue(guests.getValue("email:room@resource.calendar.google.com").resource)
        assertEquals("needsAction", guests.getValue("id:123").responseStatus)
        assertTrue(event.attendeesOmitted); assertFalse(event.hasAttendeeData)
        assertEquals(mapOf("s" to "1"), event.sharedProperties)
        assertEquals(mapOf("p" to "2", "cyclonSyncCreate" to "nonce"), event.privateProperties)
        assertEquals("nonce", event.creationId); assertEquals("https://meet.google.com/abc-defg-hij", event.hangoutLink)
        assertEquals("cancelled", GoogleCalendarApi.parseEvent(JSONObject("""{"id":"c","status":"cancelled"}"""), calendar).apiStatus)
    }

    @Test fun inheritedRemindersAreTheCalendarsDefaultsOfEveryMethod() {
        val event = GoogleCalendarApi.parseEvent(JSONObject("""{"id":"d","reminders":{"useDefault":true},
            "start":{"dateTime":"2026-12-07T09:00:00Z"},"end":{"dateTime":"2026-12-07T10:00:00Z"}}"""), calendar)
        assertTrue(event.useDefaultReminders); assertEquals(listOf(10), event.reminders)
        assertEquals(listOf(CalendarReminder("email", 30)), event.otherReminders)
    }

    // The calendar's defaults are timed-event defaults: an all-day event that inherits them gets none (no alert at 23:50 the
    // night before), while its own alarm property stays.
    @Test fun anAllDayEventInheritsNoTimedDefaultReminders() {
        val event = GoogleCalendarApi.parseEvent(JSONObject("""{"id":"d","reminders":{"useDefault":true},
            "start":{"date":"2026-12-07"},"end":{"date":"2026-12-08"}}"""), calendar)
        assertTrue(event.useDefaultReminders)
        assertEquals(emptyList<Int>(), event.reminders)
        assertEquals(emptyList<CalendarReminder>(), event.otherReminders)
        val alarm = GoogleCalendarApi.parseEvent(JSONObject("""{"id":"e","reminders":{"useDefault":true},
            "start":{"date":"2026-12-07"},"end":{"date":"2026-12-08"},
            "extendedProperties":{"private":{"alarmReminder-0":"600"}}}"""), calendar)
        assertEquals(emptyList<Int>(), alarm.reminders)
        assertEquals(listOf(CalendarReminder("alarm", 600)), alarm.otherReminders)
        // Its own overrides stay its own.
        val own = GoogleCalendarApi.parseEvent(JSONObject("""{"id":"f","reminders":{"useDefault":false,
            "overrides":[{"method":"popup","minutes":900},{"method":"email","minutes":1440}]},
            "start":{"date":"2026-12-07"},"end":{"date":"2026-12-08"}}"""), calendar)
        assertEquals(listOf(900), own.reminders)
        assertEquals(listOf(CalendarReminder("email", 1440)), own.otherReminders)
    }

    @Test fun codecRoundTripsTheFullModelAndReadsOldBaselinesAsDefaults() {
        val event = GoogleCalendarApi.parseEvent(full, calendar)
        assertEquals(event, CalendarEventCodec.decode(CalendarEventCodec.encode(event)))
        val old = CalendarEventCodec.encode(event)
        for (key in listOf("status", "colorId", "attendees", "attendeesOmitted", "otherReminders", "sharedProperties", "privateProperties", "hangoutLink"))
            old.remove(key)
        val decoded = CalendarEventCodec.decode(old)
        assertEquals("confirmed", decoded.status); assertNull(decoded.colorId); assertTrue(decoded.attendees.isEmpty())
        assertFalse(decoded.attendeesOmitted); assertTrue(decoded.otherReminders.isEmpty()); assertTrue(decoded.sharedProperties.isEmpty())
        assertTrue(decoded.privateProperties.isEmpty()); assertNull(decoded.hangoutLink)
        // An old baseline equals a new download in every field a legacy store reads back.
        assertTrue(CalendarEventFields.changed(decoded, event, CalendarEventFields.LEGACY).isEmpty())
    }

    @Test fun fullDownloadAsksForAYearBackAndIncrementalsOnlyTheToken() {
        val urls = mutableListOf<String>()
        val api = GoogleCalendarApi(CalendarTransport { _, url, _, _ ->
            urls += url
            HttpReply(200, if (url.contains("calendarList")) """{"items":[{"id":"primary","accessRole":"owner","primary":true}]}"""
                else """{"items":[],"nextSyncToken":"next"}""")
        })
        var token: String? = null
        val store = object : CalendarStore {
            override fun calendar(calendar: RemoteCalendar) = Unit
            override fun checkpoint(calendar: String) = token
            override fun checkpoint(calendar: String, value: String) { token = value }
            override fun event(calendar: RemoteCalendar, event: RemoteEvent) = true
            override fun reconcile(calendar: RemoteCalendar, present: Set<String>) = 0
        }
        val now = 1_796_558_400_000L // 2026-12-06T12:00:00Z
        val sync = CalendarSync(api, store, { true }, { false }, clock = { now })
        sync.sync(); sync.sync()
        val (fullSync, incremental) = urls.filter { "/events" in it }.map(::query)
        assertEquals("2025-12-06T12:00:00.000Z", fullSync["timeMin"]); assertNull(fullSync["syncToken"]); assertNull(fullSync["timeMax"])
        assertEquals("next", incremental["syncToken"]); assertNull(incremental["timeMin"])
        for (params in listOf(fullSync, incremental)) {
            assertEquals("50", params["maxAttendees"]); assertEquals("250", params["maxResults"])
            assertEquals("false", params["singleEvents"]); assertEquals("true", params["showDeleted"])
        }
        assertEquals(1_765_022_400_000L, CalendarSync.windowStart(now))
        assertEquals(1_803_772_800_000L, CalendarSync.windowStart(1_835_395_200_000L)) // 2028-02-29 → 2027-02-28
        try { api.events(calendar, "token", null, now); fail() } catch (_: IllegalArgumentException) { }
    }

    @Test fun expiredTokenRefetchesWithTheWindow() {
        val windows = mutableListOf<Long?>()
        var token: String? = "stale"
        val api = object : CalendarApi {
            override fun calendars(page: String?) = CalendarPage(listOf(calendar), null)
            override fun events(calendar: RemoteCalendar, checkpoint: String?, page: String?) = error("unused")
            override fun events(calendar: RemoteCalendar, checkpoint: String?, page: String?, timeMin: Long?): EventPage {
                windows += timeMin
                if (checkpoint != null) throw CalendarRequestException(410)
                return EventPage(emptyList(), null, "fresh")
            }
        }
        val store = object : CalendarStore {
            override fun calendar(calendar: RemoteCalendar) = Unit
            override fun checkpoint(calendar: String) = token
            override fun checkpoint(calendar: String, value: String) { token = value }
            override fun event(calendar: RemoteCalendar, event: RemoteEvent) = true
            override fun reconcile(calendar: RemoteCalendar, present: Set<String>) = 0
        }
        CalendarSync(api, store, { true }, { false }, clock = { 1_796_558_400_000L }).sync()
        assertEquals(listOf(null, CalendarSync.windowStart(1_796_558_400_000L)), windows); assertEquals("fresh", token)
    }

    // The old engine refused calendars of more than 10,000 events; pages now stream into the store.
    @Test fun calendarOfAnySizeStreamsPageByPage() {
        val pages = 60
        val stored = mutableSetOf<String>()
        var token: String? = null
        var kept = emptySet<String>()
        val api = object : CalendarApi {
            override fun calendars(page: String?) = CalendarPage(listOf(calendar), null)
            override fun events(calendar: RemoteCalendar, checkpoint: String?, page: String?): EventPage {
                val index = page?.toInt() ?: 0
                val events = (0 until 250).map { RemoteEvent("e${index}x$it", "etag", "t", "", "", null, null, emptyList(), null, null, false, emptyList()) }
                return EventPage(events, (index + 1).takeIf { it < pages }?.toString(), if (index + 1 == pages) "token" else null)
            }
        }
        val store = object : CalendarStore {
            override fun calendar(calendar: RemoteCalendar) = Unit
            override fun checkpoint(calendar: String) = token
            override fun checkpoint(calendar: String, value: String) { token = value }
            override fun event(calendar: RemoteCalendar, event: RemoteEvent): Boolean { stored += event.id; return true }
            override fun reconcile(calendar: RemoteCalendar, present: Set<String>): Int { kept = present; return 0 }
        }
        val report = CalendarSync(api, store) { true }.sync()
        assertEquals(15_000, report.events); assertEquals(15_000, stored.size); assertEquals(15_000, kept.size)
        assertEquals("token", token); assertNull(report.failure)
    }

    @Test fun writesCarryGooglesParametersAndNotifyGuestsLikeIt() {
        val requests = mutableListOf<Triple<String, Map<String, String>, String?>>()
        val api = GoogleCalendarApi(CalendarTransport { method, url, body, _ ->
            requests += Triple(method, query(url), body)
            if (method == "DELETE") HttpReply(204, "") else HttpReply(200, JSONObject(full.toString()).put("id", "abcde12345").toString())
        })
        api.create(calendar, "abcde12345", JSONObject().put("summary", "new"))
        api.update(calendar, "e", "\"x\"", JSONObject().put("summary", "edit").put("sequence", 2))
        api.update(calendar, "e", "\"x\"", JSONObject().put("reminders", JSONObject().put("useDefault", true)).put("sequence", 2))
        api.update(calendar, "e", "\"x\"", JSONObject().put("extendedProperties", JSONObject()))
        api.update(calendar, "e", "\"x\"", JSONObject().put("attendees", JSONArray()).put("attendeesOmitted", true))
        api.delete(calendar, "e", "\"x\"")
        assertEquals(listOf("all", "all", "externalOnly", "externalOnly", "all", "all"), requests.map { it.second["sendUpdates"] })
        for ((method, params, _) in requests.dropLast(1)) {
            assertEquals(method, "true", params["supportsAttachments"]); assertEquals(method, "1", params["conferenceDataVersion"])
            assertEquals(method, "50", params["maxAttendees"])
        }
        assertEquals("abcde12345", JSONObject(requests.first().third!!).getString("id"))
    }

    @Test fun refusalsCarryTheirReasonAndRateLimits() {
        for ((status, reason, limited) in listOf(Triple(403, "quotaExceeded", true), Triple(403, "forbiddenForNonOrganizer", false),
            Triple(400, "invalid", false), Triple(429, "anything", true))) {
            val api = GoogleCalendarApi(CalendarTransport { _, _, _, _ -> HttpReply(status, """{"error":{"errors":[{"reason":"$reason"}]}}""") })
            try { api.update(calendar, "e", "\"x\"", JSONObject().put("summary", "x")); fail() } catch (e: CalendarRequestException) {
                assertEquals(status, e.status); assertEquals(reason, limited, e.rateLimited); assertEquals(reason, e.reason)
            }
        }
    }
}
