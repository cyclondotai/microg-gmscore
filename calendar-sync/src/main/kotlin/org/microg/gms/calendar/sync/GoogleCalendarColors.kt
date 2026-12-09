/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.calendar.sync

/**
 * Google Calendar's colour palettes, as ARGB, keyed by the API's colorId. Google's adapter writes them into
 * CalendarContract.Colors (anme.H/anme.v from cal/lzw: calendar colours as COLOR_TYPE 0, event colours as COLOR_TYPE 1) and
 * sets Events.EVENT_COLOR_KEY from an event's colorId. They equal the API's colors.get.
 */
object GoogleCalendarColors {
    /** Calendar colours ("1" cocoa … "24" amethyst; lzw.d). */
    val calendar: Map<String, Int> = linkedMapOf(
        "1" to 0xFFAC725E, "2" to 0xFFD06B64, "3" to 0xFFF83A22, "4" to 0xFFFA573C, "5" to 0xFFFF7537, "6" to 0xFFFFAD46,
        "7" to 0xFF42D692, "8" to 0xFF16A765, "9" to 0xFF7BD148, "10" to 0xFFB3DC6C, "11" to 0xFFFBE983, "12" to 0xFFFAD165,
        "13" to 0xFF92E1C0, "14" to 0xFF9FE1E7, "15" to 0xFF9FC6E7, "16" to 0xFF4986E7, "17" to 0xFF9A9CFF, "18" to 0xFFB99AFF,
        "19" to 0xFFC2C2C2, "20" to 0xFFCABDBF, "21" to 0xFFCCA6AC, "22" to 0xFFF691B2, "23" to 0xFFCD74E6, "24" to 0xFFA47AE2,
    ).mapValues { it.value.toInt() }
    /** Event colours ("1" lavender … "11" tomato; lzw.e). */
    val event: Map<String, Int> = linkedMapOf(
        "1" to 0xFFA4BDFC, "2" to 0xFF7AE7BF, "3" to 0xFFDBADFF, "4" to 0xFFFF887C, "5" to 0xFFFBD75B, "6" to 0xFFFFB878,
        "7" to 0xFF46D6DB, "8" to 0xFFE1E1E1, "9" to 0xFF5484ED, "10" to 0xFF51B749, "11" to 0xFFDC2127,
    ).mapValues { it.value.toInt() }

    /** ARGB of a "#rrggbb" colour, or null. */
    fun argb(color: String): Int? = color.removePrefix("#").takeIf { it.length == 6 }?.toLongOrNull(16)?.let { (it or 0xFF000000).toInt() }

    /** Calendars.CALENDAR_COLOR_KEY as Google's adapter writes it (anlu.f): the colorId while the calendar's colour is still
     * that palette entry, else "" (a custom colour). */
    fun calendarColorKey(calendar: RemoteCalendar): String {
        val key = calendar.colorId ?: return ""
        return if (this.calendar[key] != null && this.calendar[key] == argb(calendar.color)) key else ""
    }
}
