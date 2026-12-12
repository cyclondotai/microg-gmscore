/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.calendar.sync

/**
 * The writable parts of an event the engine compares, merges and uploads, by name. A store lists the ones its provider
 * projection carries in [LocalEvent.represented]; [LEGACY] is what the first two-way store read back.
 */
object CalendarEventFields {
    const val SUMMARY = "summary"
    const val DESCRIPTION = "description"
    const val LOCATION = "location"
    const val VISIBILITY = "visibility"
    const val TRANSPARENCY = "transparency"
    const val START = "start"
    const val END = "end"
    const val RECURRENCE = "recurrence"
    /** Whether the calendar's defaults apply, and the popup minutes. */
    const val REMINDERS = "reminders"
    /** Status "confirmed" or "tentative". */
    const val STATUS = "status"
    const val COLOR = "colorId"
    /** The guests and their responses, including this account's own (its RSVP). */
    const val ATTENDEES = "attendees"
    /** Shared and private extended properties, without this engine's create marker and Google's alarm keys. */
    const val EXTENDED_PROPERTIES = "extendedProperties"
    /** E-mail reminders (sent in Google's reminder overrides with the popups). */
    const val OTHER_REMINDERS = "otherReminders"
    /** Alarm reminders (Google's private `alarmReminder-<n>` properties). */
    const val ALARM_REMINDERS = "alarmReminders"

    /** The fields written by v1 download-only rows (before visibility, availability or v3 fields were stored). */
    val V1: Set<String> = linkedSetOf(SUMMARY, DESCRIPTION, LOCATION, START, END, RECURRENCE, REMINDERS)
    val LEGACY: Set<String> = V1 + linkedSetOf(VISIBILITY, TRANSPARENCY)
    val ALL: Set<String> = LEGACY + linkedSetOf(STATUS, COLOR, ATTENDEES, EXTENDED_PROPERTIES, OTHER_REMINDERS, ALARM_REMINDERS)

    /** Private properties the engine owns or that are reminders, never compared as the owner's properties. */
    internal const val CREATE_MARKER = "cyclonSyncCreate"
    internal fun ownerProperty(key: String) = key != CREATE_MARKER && !key.startsWith(ALARM_PREFIX)
    internal const val ALARM_PREFIX = "alarmReminder"

    internal data class Guest(val key: String, val displayName: String, val responseStatus: String, val optional: Boolean, val resource: Boolean)
    internal fun guest(attendee: RemoteAttendee) = Guest(attendee.key, attendee.displayName, attendee.responseStatus,
        attendee.optional, attendee.resource)

    /** The comparable value of [field] in [event]. */
    fun value(event: RemoteEvent, field: String): Any? = when (field) {
        SUMMARY -> event.title
        DESCRIPTION -> event.description
        LOCATION -> event.location
        VISIBILITY -> event.visibility
        TRANSPARENCY -> event.transparency
        START -> event.start?.let { GoogleCalendarApi.timeJson(it).toString() }
        END -> event.end?.let { GoogleCalendarApi.timeJson(it).toString() }
        RECURRENCE -> event.recurrence
        // The inherited/explicit choice and its popup minutes form one writable API field.
        REMINDERS -> event.useDefaultReminders to event.reminders.sorted()
        STATUS -> event.status
        COLOR -> event.colorId
        ATTENDEES -> event.attendees.map(::guest).sortedBy { it.key }
        EXTENDED_PROPERTIES -> event.sharedProperties.toSortedMap() to event.privateProperties.filterKeys(::ownerProperty).toSortedMap()
        OTHER_REMINDERS -> event.otherReminders.filter { it.method != CalendarReminder.ALARM }
            .sortedWith(compareBy({ it.method }, { it.minutes }))
        ALARM_REMINDERS -> event.otherReminders.filter { it.method == CalendarReminder.ALARM }.map { it.minutes }.sorted()
        else -> throw IllegalArgumentException("Unknown calendar field $field")
    }

    /** [target] with [field] as [source] has it. */
    fun take(target: RemoteEvent, source: RemoteEvent, field: String): RemoteEvent = when (field) {
        SUMMARY -> target.copy(title = source.title)
        DESCRIPTION -> target.copy(description = source.description)
        LOCATION -> target.copy(location = source.location)
        VISIBILITY -> target.copy(visibility = source.visibility)
        TRANSPARENCY -> target.copy(transparency = source.transparency)
        START -> target.copy(start = source.start)
        END -> target.copy(end = source.end)
        RECURRENCE -> target.copy(recurrence = source.recurrence)
        REMINDERS -> target.copy(reminders = source.reminders, useDefaultReminders = source.useDefaultReminders)
        STATUS -> target.copy(status = source.status)
        COLOR -> target.copy(colorId = source.colorId)
        ATTENDEES -> target.copy(attendees = source.attendees, attendeesOmitted = source.attendeesOmitted)
        EXTENDED_PROPERTIES -> target.copy(sharedProperties = source.sharedProperties,
            privateProperties = source.privateProperties.filterKeys(::ownerProperty) +
                target.privateProperties.filterKeys { !ownerProperty(it) })
        OTHER_REMINDERS -> target.copy(otherReminders = source.otherReminders.filter { it.method != CalendarReminder.ALARM } +
            target.otherReminders.filter { it.method == CalendarReminder.ALARM })
        ALARM_REMINDERS -> target.copy(otherReminders = target.otherReminders.filter { it.method != CalendarReminder.ALARM } +
            source.otherReminders.filter { it.method == CalendarReminder.ALARM })
        else -> throw IllegalArgumentException("Unknown calendar field $field")
    }

    /** The [fields] whose value differs between [a] and [b]. */
    fun changed(a: RemoteEvent, b: RemoteEvent, fields: Set<String> = ALL): Set<String> =
        fields.filterTo(linkedSetOf()) { value(a, it) != value(b, it) }
}
