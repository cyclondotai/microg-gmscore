/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.calendar.sync

import org.json.JSONArray
import org.json.JSONObject

/**
 * Versioned provider journal/baseline encoding, independent of Google's response and Android's columns. Fields added after
 * version 1 are optional keys of the same version: older readers ignore them, and older baselines decode them as their
 * defaults (no guests, no colour, …), which compare equal to a store that has not written them yet.
 */
object CalendarEventCodec {
    private fun time(value: EventTime?) = value?.let {
        JSONObject().put("millis", it.millis).put("allDay", it.allDay).put("zone", it.zone)
    } ?: JSONObject.NULL
    private fun time(value: JSONObject?): EventTime? = value?.let { EventTime(it.getLong("millis"), it.getBoolean("allDay"), it.getString("zone")) }
    private fun attendee(value: RemoteAttendee) = JSONObject().put("email", value.email).put("displayName", value.displayName)
        .put("responseStatus", value.responseStatus).put("optional", value.optional).put("resource", value.resource)
        .put("organizer", value.organizer).put("self", value.self).put("id", value.id ?: JSONObject.NULL)
    private fun attendee(value: JSONObject) = RemoteAttendee(value.getString("email"), value.optString("displayName"),
        value.optString("responseStatus", "needsAction"), value.optBoolean("optional"), value.optBoolean("resource"),
        value.optBoolean("organizer"), value.optBoolean("self"), if (value.isNull("id")) null else value.optString("id").takeIf(String::isNotBlank))
    private fun strings(value: JSONObject?): Map<String, String> =
        value?.keys()?.asSequence()?.associateWith { value.getString(it) }?.toSortedMap() ?: emptyMap()
    fun encode(value: RemoteEvent): JSONObject = JSONObject().put("version", 1)
        .put("id", value.id).put("etag", value.etag).put("title", value.title).put("description", value.description)
        .put("location", value.location).put("start", time(value.start)).put("end", time(value.end))
        .put("recurrence", JSONArray(value.recurrence)).put("masterId", value.masterId ?: JSONObject.NULL)
        .put("original", time(value.original)).put("cancelled", value.cancelled).put("reminders", JSONArray(value.reminders))
        .put("sequence", value.sequence).put("useDefaultReminders", value.useDefaultReminders)
        .put("creationId", value.creationId ?: JSONObject.NULL).put("raw", value.raw ?: JSONObject.NULL)
        .put("visibility", value.visibility).put("transparency", value.transparency)
        .put("status", value.status).put("colorId", value.colorId ?: JSONObject.NULL)
        .put("attendees", JSONArray(value.attendees.map(::attendee))).put("attendeesOmitted", value.attendeesOmitted)
        .put("otherReminders", JSONArray(value.otherReminders.map { JSONObject().put("method", it.method).put("minutes", it.minutes) }))
        .put("sharedProperties", JSONObject(value.sharedProperties)).put("privateProperties", JSONObject(value.privateProperties))
        .put("hangoutLink", value.hangoutLink ?: JSONObject.NULL)
    fun decode(value: JSONObject): RemoteEvent {
        require(value.getInt("version") == 1)
        fun string(key: String) = if (value.isNull(key)) null else value.getString(key)
        val recurrence = value.getJSONArray("recurrence"); val reminders = value.getJSONArray("reminders")
        val attendees = value.optJSONArray("attendees")
        val others = value.optJSONArray("otherReminders")
        return RemoteEvent(value.getString("id"), value.getString("etag"), value.getString("title"), value.getString("description"),
            value.getString("location"), time(value.optJSONObject("start")), time(value.optJSONObject("end")),
            (0 until recurrence.length()).map { recurrence.getString(it) }, string("masterId"), time(value.optJSONObject("original")),
            value.getBoolean("cancelled"), (0 until reminders.length()).map { reminders.getInt(it) }, value.getInt("sequence"),
            value.getBoolean("useDefaultReminders"), string("creationId"), string("raw"),
            value.optString("visibility", "default"), value.optString("transparency", "opaque"),
            status = value.optString("status", "confirmed"),
            colorId = if (value.has("colorId")) string("colorId") else null,
            attendees = (0 until (attendees?.length() ?: 0)).map { attendee(attendees!!.getJSONObject(it)) },
            attendeesOmitted = value.optBoolean("attendeesOmitted"),
            otherReminders = (0 until (others?.length() ?: 0)).map { others!!.getJSONObject(it).let { r -> CalendarReminder(r.getString("method"), r.getInt("minutes")) } },
            sharedProperties = strings(value.optJSONObject("sharedProperties")),
            privateProperties = strings(value.optJSONObject("privateProperties")),
            hangoutLink = if (value.has("hangoutLink")) string("hangoutLink") else null)
    }
}
