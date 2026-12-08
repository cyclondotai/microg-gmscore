/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.calendar.sync

import org.junit.Assert.*
import org.junit.Test

class CalendarEventMergeTest {
    private val sent = RemoteEvent("event", "sent-etag", "phone first", "description", "room",
        EventTime(1_793_052_000_000, false, "America/Los_Angeles"),
        EventTime(1_793_055_600_000, false, "America/Los_Angeles"),
        listOf("RRULE:FREQ=DAILY;COUNT=3"), null, null, false, listOf(10, 30),
        sequence = 1, useDefaultReminders = false, raw = "{\"attendees\":[{\"email\":\"fixture@example.invalid\"}]}")

    @Test fun laterPhoneTitleDoesNotRevertDisjointGoogleLocation() {
        val current = sent.copy(title = "phone later")
        val remote = sent.copy(etag = "ack-etag", location = "web", sequence = 2)
        val merged = CalendarEventMerge.acknowledge(sent, current, remote)
        assertEquals("phone later", merged.title)
        assertEquals("web", merged.location)
        assertEquals("ack-etag", merged.etag)
        assertEquals(2, merged.sequence)
    }

    @Test fun laterStartEditDoesNotCopyOldRecurrenceOrEndOverGoogleChanges() {
        val current = sent.copy(start = sent.start!!.copy(millis = sent.start!!.millis + 60_000))
        val remote = sent.copy(recurrence = listOf("RRULE:FREQ=WEEKLY;COUNT=3"),
            end = sent.end!!.copy(millis = sent.end!!.millis + 3_600_000))
        val merged = CalendarEventMerge.acknowledge(sent, current, remote)
        assertEquals(current.start, merged.start)
        assertEquals(remote.end, merged.end)
        assertEquals(remote.recurrence, merged.recurrence)
    }

    @Test fun googleRemindersSurviveUnrelatedPhoneTitleAndReminderReordering() {
        val current = sent.copy(title = "phone later", reminders = listOf(30, 10))
        val remote = sent.copy(reminders = listOf(5), useDefaultReminders = true)
        val merged = CalendarEventMerge.acknowledge(sent, current, remote)
        assertEquals("phone later", merged.title)
        assertEquals(listOf(5), merged.reminders)
        assertTrue(merged.useDefaultReminders)
    }

    @Test fun laterPhoneReminderEditKeepsReminderValuesAndDefaultChoiceTogether() {
        val current = sent.copy(reminders = listOf(5), useDefaultReminders = true)
        val remote = sent.copy(location = "web")
        val merged = CalendarEventMerge.acknowledge(sent, current, remote)
        assertEquals(listOf(5), merged.reminders)
        assertTrue(merged.useDefaultReminders)
        assertEquals("web", merged.location)
    }

    @Test fun laterDefaultReminderChoiceIsAnEditEvenWhenPopupMinutesMatch() {
        val current = sent.copy(useDefaultReminders = true)
        val remote = sent.copy(location = "web")
        val merged = CalendarEventMerge.acknowledge(sent, current, remote)
        assertEquals(sent.reminders, merged.reminders)
        assertTrue(merged.useDefaultReminders)
    }

    @Test fun laterCancellationAndRestorationRemainLocalIntent() {
        assertTrue(CalendarEventMerge.acknowledge(sent, sent.copy(cancelled = true), sent).cancelled)
        val cancelled = sent.copy(cancelled = true)
        assertFalse(CalendarEventMerge.acknowledge(cancelled, sent, cancelled).cancelled)
        assertTrue(CalendarEventMerge.acknowledge(sent, sent, cancelled).cancelled)
    }

    @Test fun writableFieldsMergeIndependentlyAndServerOwnsIdentityAndRawMetadata() {
        val current = sent.copy(description = "phone description", visibility = "private", transparency = "transparent",
            id = "stale-local-id", etag = "stale-etag", masterId = "stale-master", original = sent.start,
            creationId = "stale-nonce", raw = "{\"stale\":true}", sequence = 99)
        val remote = sent.copy(id = "server-id", etag = "server-etag", location = "web", masterId = "server-master",
            original = sent.start!!.copy(millis = sent.start!!.millis - 86_400_000), creationId = "server-nonce",
            raw = "{\"attendees\":[{\"email\":\"server@example.invalid\"}],\"conferenceData\":{}}", sequence = 2)
        val merged = CalendarEventMerge.acknowledge(sent, current, remote)
        assertEquals("phone description", merged.description)
        assertEquals("private", merged.visibility)
        assertEquals("transparent", merged.transparency)
        assertEquals("web", merged.location)
        assertEquals(remote.id, merged.id)
        assertEquals(remote.etag, merged.etag)
        assertEquals(remote.masterId, merged.masterId)
        assertEquals(remote.original, merged.original)
        assertEquals(remote.creationId, merged.creationId)
        assertEquals(remote.raw, merged.raw)
        assertEquals(remote.sequence, merged.sequence)
    }

    private val overlapping: List<Triple<String, RemoteEvent, RemoteEvent>> get() = listOf(
            Triple("title", sent.copy(title = "phone later"), sent.copy(title = "newer Google title")),
            Triple("description", sent.copy(description = "phone details"), sent.copy(description = "Google details")),
            Triple("location", sent.copy(location = "phone room"), sent.copy(location = "newest cloud room")),
            Triple("visibility", sent.copy(visibility = "private"), sent.copy(visibility = "public")),
            Triple("start", sent.copy(start = sent.start!!.copy(millis = sent.start!!.millis + 60_000)),
                sent.copy(start = sent.start!!.copy(millis = sent.start!!.millis + 120_000))),
            Triple("end", sent.copy(end = sent.end!!.copy(millis = sent.end!!.millis + 60_000)),
                sent.copy(end = sent.end!!.copy(millis = sent.end!!.millis + 120_000))),
            Triple("recurrence", sent.copy(recurrence = listOf("RRULE:FREQ=WEEKLY;COUNT=3")),
                sent.copy(recurrence = listOf("RRULE:FREQ=MONTHLY;COUNT=3"))),
            Triple("reminders", sent.copy(reminders = listOf(5)), sent.copy(reminders = listOf(15))),
            Triple("colorId", sent.copy(colorId = "5"), sent.copy(colorId = "11")),
            Triple("attendees", sent.copy(attendees = listOf(RemoteAttendee("a@example.invalid", responseStatus = "accepted"))),
                sent.copy(attendees = listOf(RemoteAttendee("a@example.invalid", responseStatus = "declined")))),
            Triple("extendedProperties", sent.copy(sharedProperties = mapOf("k" to "phone")), sent.copy(sharedProperties = mapOf("k" to "web"))),
            Triple("otherReminders", sent.copy(otherReminders = listOf(CalendarReminder("email", 5))),
                sent.copy(otherReminders = listOf(CalendarReminder("email", 15)))),
            Triple("alarmReminders", sent.copy(otherReminders = listOf(CalendarReminder("alarm", 5))),
                sent.copy(otherReminders = listOf(CalendarReminder("alarm", 15)))))

    @Test fun overlappingWritableFieldsConflictInStrictMode() {
        for ((field, current, remote) in overlapping) {
            val conflict = assertThrows(CalendarAcknowledgementConflict::class.java) {
                CalendarEventMerge.acknowledge(sent, current, remote, localWins = false)
            }
            assertEquals(field, setOf(field), conflict.fields)
        }
    }

    // Google's adapter after HTTP 412 (annh.c): a field the phone changed keeps the phone's value.
    @Test fun overlappingWritableFieldsTakeThePhonesValueByDefault() {
        for ((field, current, remote) in overlapping) {
            val merged = CalendarEventMerge.acknowledge(sent, current, remote.copy(etag = "newest-etag"))
            val key = if (field == "title") CalendarEventFields.SUMMARY else field
            assertEquals(field, CalendarEventFields.value(current, key), CalendarEventFields.value(merged, key))
            assertEquals("newest-etag", merged.etag)
        }
    }

    @Test fun rebaseKeepsThePhonesChangedFieldsOnGooglesRevision() {
        val base = sent
        val local = sent.copy(title = "phone", colorId = "4")
        val latest = sent.copy(etag = "latest", title = "web", location = "web room", sequence = 7)
        val rebased = CalendarEventMerge.rebase(local, base, latest)
        assertEquals("phone", rebased.title); assertEquals("4", rebased.colorId); assertEquals("web room", rebased.location)
        assertEquals("latest", rebased.etag); assertEquals(7, rebased.sequence)
        // A store that does not carry colours never takes its (empty) colour over Google's.
        assertNull(CalendarEventMerge.rebase(local, base, latest.copy(colorId = null), CalendarEventFields.LEGACY).colorId)
        assertEquals("9", CalendarEventMerge.rebase(local.copy(colorId = null), base, latest.copy(colorId = "9"), CalendarEventFields.LEGACY).colorId)
    }

    @Test fun samePhoneAndGoogleChangeConvergesWithoutConflict() {
        val common = sent.copy(title = "same title", description = "same details", location = "same room",
            visibility = "private", transparency = "transparent", start = sent.start!!.copy(millis = sent.start!!.millis + 60_000),
            end = sent.end!!.copy(millis = sent.end!!.millis + 60_000), recurrence = listOf("RRULE:FREQ=WEEKLY;COUNT=3"),
            cancelled = true, reminders = listOf(5, 15), useDefaultReminders = true)
        val remote = common.copy(etag = "newest-etag", sequence = 4)
        val current = common.copy(reminders = listOf(15, 5))
        assertTrue(CalendarEventMerge.conflictingFields(sent, current, remote).isEmpty())
        val merged = CalendarEventMerge.acknowledge(sent, current, remote)
        assertEquals(remote.copy(reminders = current.reminders), merged)
    }

    @Test fun acknowledgeAndRebaseMergeGuestsAndPropertiesItemByItem() {
        val base = sent.copy(
            attendees = listOf(RemoteAttendee("a@example.invalid", responseStatus = "needsAction", optional = false)),
            sharedProperties = mapOf("k1" to "v1"),
            privateProperties = mapOf("p1" to "v1"))
        val phone = base.copy(
            attendees = listOf(
                RemoteAttendee("a@example.invalid", responseStatus = "needsAction", optional = true),
                RemoteAttendee("b@example.invalid", responseStatus = "needsAction")),
            sharedProperties = mapOf("k1" to "v1-phone"),
            privateProperties = mapOf("p1" to "v1", "p2" to "phone"))
        val remote = base.copy(
            attendees = listOf(
                RemoteAttendee("a@example.invalid", responseStatus = "accepted", optional = false),
                RemoteAttendee("c@example.invalid", responseStatus = "needsAction")),
            sharedProperties = mapOf("k1" to "v1", "k2" to "v2"),
            privateProperties = mapOf("p1" to "v1", "p3" to "web"))
        for (merged in listOf(CalendarEventMerge.acknowledge(base, phone, remote), CalendarEventMerge.rebase(phone, base, remote))) {
            val guests = merged.attendees.associateBy { it.email }
            assertEquals(setOf("a@example.invalid", "b@example.invalid", "c@example.invalid"), guests.keys)
            assertEquals("accepted", guests.getValue("a@example.invalid").responseStatus)
            assertTrue(guests.getValue("a@example.invalid").optional)
            assertEquals(mapOf("k1" to "v1-phone", "k2" to "v2"), merged.sharedProperties)
            assertEquals(mapOf("p1" to "v1", "p2" to "phone", "p3" to "web"), merged.privateProperties)
        }
    }

    // Google's copy lists only part of the guests (attendeesOmitted): a guest missing from it is not one Google removed, so
    // every guest change the phone made after dispatch stays on top of it: this account's response, a changed and a new
    // guest, and a removal.
    @Test fun phoneGuestEditsStayOnTopOfAPartialGuestList() {
        val me = RemoteAttendee("me@example.invalid", self = true)
        val a = RemoteAttendee("a@example.invalid")
        val c = RemoteAttendee("c@example.invalid", responseStatus = "accepted")
        val d = RemoteAttendee("d@example.invalid", responseStatus = "accepted")
        val dispatched = sent.copy(attendees = listOf(me, a, c, d))
        val current = dispatched.copy(attendees = listOf(me.copy(responseStatus = "accepted"), a.copy(optional = true), c,
            RemoteAttendee("b@example.invalid", "New")))
        val remote = dispatched.copy(etag = "ack-etag", attendees = listOf(me, d), attendeesOmitted = true)
        for (merged in listOf(CalendarEventMerge.acknowledge(dispatched, current, remote), CalendarEventMerge.rebase(current, dispatched, remote))) {
            val guests = merged.attendees.associateBy { it.email }
            assertEquals(setOf("me@example.invalid", "a@example.invalid", "b@example.invalid"), guests.keys)
            assertEquals("accepted", guests.getValue("me@example.invalid").responseStatus)
            assertTrue(guests.getValue("me@example.invalid").self)
            assertTrue(guests.getValue("a@example.invalid").optional)
            assertEquals("New", guests.getValue("b@example.invalid").displayName)
            assertTrue(merged.attendeesOmitted)
        }
        // Without a phone change since dispatch the partial list stands as Google sent it.
        assertEquals(listOf(me, d), CalendarEventMerge.acknowledge(dispatched, dispatched, remote).attendees)
    }

    @Test fun reminderModeAndMinutesOverlapsAreOneConflict() {
        val current = sent.copy(useDefaultReminders = true)
        val remote = sent.copy(reminders = listOf(15))
        val conflict = assertThrows(CalendarAcknowledgementConflict::class.java) {
            CalendarEventMerge.acknowledge(sent, current, remote, localWins = false)
        }
        assertEquals(setOf("reminders"), conflict.fields)
        val merged = CalendarEventMerge.acknowledge(sent, current, remote)
        assertTrue(merged.useDefaultReminders); assertEquals(sent.reminders, merged.reminders)
    }

    @Test fun allConflictingFieldsAreReportedBeforeAnyMerge() {
        val current = sent.copy(title = "phone title", location = "phone room", reminders = listOf(5))
        val remote = sent.copy(title = "Google title", location = "Google room", reminders = listOf(15), etag = "newest-etag")
        val conflict = assertThrows(CalendarAcknowledgementConflict::class.java) {
            CalendarEventMerge.acknowledge(sent, current, remote, localWins = false)
        }
        assertEquals(setOf("title", "location", "reminders"), conflict.fields)
        assertEquals("newest-etag", remote.etag)
        assertEquals("phone title", current.title)
    }

    @Test fun emailOnlyEditFromInheritedDefaultsKeepsGooglesConcurrentPopups() {
        val base = sent.copy(reminders = listOf(10), useDefaultReminders = true, otherReminders = emptyList())
        val phone = base.copy(useDefaultReminders = false, otherReminders = listOf(CalendarReminder(CalendarReminder.EMAIL, 60)))
        val remote = base.copy(etag = "web-etag", reminders = listOf(30), useDefaultReminders = false, otherReminders = emptyList())
        for (merged in listOf(CalendarEventMerge.acknowledge(base, phone, remote), CalendarEventMerge.rebase(phone, base, remote))) {
            assertFalse(merged.useDefaultReminders)
            assertEquals(listOf(30), merged.reminders)
            assertEquals(listOf(CalendarReminder(CalendarReminder.EMAIL, 60)), merged.otherReminders)
        }
        // Changing popup minutes alongside e-mail still takes the phone's popups.
        val both = phone.copy(reminders = listOf(5))
        assertEquals(listOf(5), CalendarEventMerge.acknowledge(base, both, remote).reminders)
        assertEquals(listOf(5), CalendarEventMerge.rebase(both, base, remote).reminders)
    }
}
