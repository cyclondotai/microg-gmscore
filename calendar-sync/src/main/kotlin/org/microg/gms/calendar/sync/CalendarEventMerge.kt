/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.calendar.sync

/** Thrown only by a strict [CalendarEventMerge.acknowledge]: the phone and Google changed the same field differently. */
class CalendarAcknowledgementConflict(val fields: Set<String>) :
    IllegalStateException("Concurrent calendar changes require an owner choice")

/**
 * Merges by field, as Google's adapter does (annh.c, HTTP 412): a field the phone changed takes the phone's value, every
 * other field takes Google's, so neither side's unrelated changes are lost.
 */
object CalendarEventMerge {
    /** Field names as conflicts report them; "title" is the API's summary. */
    private fun name(field: String) = if (field == CalendarEventFields.SUMMARY) "title" else field

    fun conflictingFields(sent: RemoteEvent, current: RemoteEvent, remote: RemoteEvent): Set<String> = buildSet {
        for (field in CalendarEventFields.ALL) {
            val dispatched = CalendarEventFields.value(sent, field)
            val phone = CalendarEventFields.value(current, field)
            val google = CalendarEventFields.value(remote, field)
            if (phone != dispatched && google != dispatched && phone != google) add(name(field))
        }
        if (current.cancelled != sent.cancelled && remote.cancelled != sent.cancelled && current.cancelled != remote.cancelled) add("cancelled")
    }

    /**
     * Merge an acknowledged server revision [remote] with only the phone edits made after dispatch ([current] against
     * [sent]). Those edits win (the row stays changed and is uploaded next); Google's identity, metadata and every other
     * field come from [remote]. Guests and extended properties merge item by item so a guest or property Google added
     * survives alongside a phone edit. [localWins] false restores the old rule: overlapping edits throw instead.
     */
    fun acknowledge(sent: RemoteEvent, current: RemoteEvent, remote: RemoteEvent, localWins: Boolean = true): RemoteEvent {
        if (!localWins) {
            val conflicts = conflictingFields(sent, current, remote)
            if (conflicts.isNotEmpty()) throw CalendarAcknowledgementConflict(conflicts)
        }
        var merged = remote
        for (field in CalendarEventFields.changed(current, sent)) merged = mergeField(merged, sent, current, field)
        if (current.cancelled != sent.cancelled) merged = merged.copy(cancelled = current.cancelled)
        return merged
    }

    /**
     * The phone's upload intent on top of Google's [latest] revision: [fields] the phone changed since [base] keep the
     * phone's value, all else is Google's ("local wins field by field", item by item for guests and extended properties).
     */
    fun rebase(local: RemoteEvent, base: RemoteEvent, latest: RemoteEvent, fields: Set<String> = CalendarEventFields.ALL): RemoteEvent {
        var merged = latest
        for (field in CalendarEventFields.changed(local, base, fields)) merged = mergeField(merged, base, local, field)
        return merged.copy(cancelled = if (local.cancelled != base.cancelled) local.cancelled else latest.cancelled)
    }

    private fun mergeField(target: RemoteEvent, base: RemoteEvent, local: RemoteEvent, field: String): RemoteEvent = when (field) {
        CalendarEventFields.ATTENDEES -> mergeAttendees(target, base, local)
        CalendarEventFields.EXTENDED_PROPERTIES -> mergeProperties(target, base, local)
        CalendarEventFields.REMINDERS -> mergeReminders(target, base, local)
        else -> CalendarEventFields.take(target, local, field)
    }

    /** An e-mail-only edit of an event that inherited the calendar's defaults clears [RemoteEvent.useDefaultReminders]
     * without changing popups: keep Google's concurrent popup reminders while carrying the explicit mode forward. */
    private fun mergeReminders(target: RemoteEvent, base: RemoteEvent, local: RemoteEvent): RemoteEvent {
        val popupMinutesChanged = local.reminders.sorted() != base.reminders.sorted()
        val emailMinutesChanged = CalendarEventFields.value(local, CalendarEventFields.OTHER_REMINDERS) !=
            CalendarEventFields.value(base, CalendarEventFields.OTHER_REMINDERS)
        return if (!local.useDefaultReminders && base.useDefaultReminders && !popupMinutesChanged && emailMinutesChanged) {
            target.copy(useDefaultReminders = false)
        } else {
            CalendarEventFields.take(target, local, CalendarEventFields.REMINDERS)
        }
    }

    /** Applies the phone's per-guest delta ([local] vs [base]) onto [target], keeping guests Google added meanwhile. */
    private fun mergeAttendees(target: RemoteEvent, base: RemoteEvent, local: RemoteEvent): RemoteEvent {
        val before = base.attendees.associateBy { it.key }
        val phone = local.attendees.associateBy { it.key }
        if (target.attendeesOmitted) return mergeIntoPartialList(target, base, local)
        val seen = mutableSetOf<String>()
        val merged = buildList {
            for (google in target.attendees) {
                seen += google.key
                val prev = before[google.key]
                val mine = phone[google.key]
                if (mine == null && prev != null) continue
                add(if (mine == null) google else mergeGuest(google, prev, mine))
            }
            for (mine in local.attendees) if (mine.key !in seen && mine.key !in before) add(mine)
        }
        return target.copy(attendees = merged)
    }

    /**
     * [target] lists only part of Google's guests (attendeesOmitted: more than maxAttendees, or guests hidden from this
     * account). This account's entry (matched by its self flag) takes the phone's change; every other guest the phone
     * added, changed or removed since [base] is applied on top as well, since a guest missing from a partial list is not
     * one Google removed. No phone edit is lost; the upload reports what it cannot send from such a list.
     */
    private fun mergeIntoPartialList(target: RemoteEvent, base: RemoteEvent, local: RemoteEvent): RemoteEvent {
        val mine = local.attendees.firstOrNull { it.self }
        val prev = base.attendees.firstOrNull { it.self }
        val before = base.attendees.filterNot { it.self }.associateBy { it.key }
        val phone = local.attendees.filterNot { it.self }.associateBy { it.key }
        val listed = mutableSetOf<String>()
        val merged = buildList {
            for (google in target.attendees) {
                if (google.self) { add(if (mine == null) google else mergeGuest(google, prev, mine)); continue }
                listed += google.key
                val was = before[google.key]
                val now = phone[google.key]
                when {
                    now == null && was != null -> Unit // the phone removed this guest
                    now == null -> add(google)
                    else -> add(mergeGuest(google, was, now))
                }
            }
            for ((key, now) in phone) if (key !in listed) {
                val was = before[key]
                if (was == null || CalendarEventFields.guest(was) != CalendarEventFields.guest(now)) add(now)
            }
        }
        return target.copy(attendees = merged)
    }

    private fun mergeGuest(google: RemoteAttendee, prev: RemoteAttendee?, mine: RemoteAttendee): RemoteAttendee {
        val response = if (prev != null && mine.responseStatus != prev.responseStatus ||
            prev == null && mine.responseStatus != "needsAction") mine.responseStatus else google.responseStatus
        val optional = if (prev == null || mine.optional != prev.optional) mine.optional else google.optional
        val name = if ((prev == null || mine.displayName != prev.displayName) && mine.displayName.isNotBlank()) mine.displayName else google.displayName
        return google.copy(responseStatus = response, optional = optional, displayName = name)
    }

    /** Applies the phone's per-key extended-property delta ([local] vs [base]) onto [target], keeping keys Google added. */
    private fun mergeProperties(target: RemoteEvent, base: RemoteEvent, local: RemoteEvent): RemoteEvent {
        fun mergeMap(remoteMap: Map<String, String>, baseMap: Map<String, String>, localMap: Map<String, String>): Map<String, String> =
            remoteMap.toMutableMap().apply {
                for (key in localMap.keys + baseMap.keys) if (localMap[key] != baseMap[key]) {
                    val value = localMap[key]
                    if (value != null) put(key, value) else remove(key)
                }
            }
        val shared = mergeMap(target.sharedProperties, base.sharedProperties, local.sharedProperties)
        val ownerPrivate = mergeMap(
            target.privateProperties.filterKeys(CalendarEventFields::ownerProperty),
            base.privateProperties.filterKeys(CalendarEventFields::ownerProperty),
            local.privateProperties.filterKeys(CalendarEventFields::ownerProperty))
        val private = ownerPrivate + target.privateProperties.filterKeys { !CalendarEventFields.ownerProperty(it) }
        return target.copy(sharedProperties = shared, privateProperties = private)
    }
}
