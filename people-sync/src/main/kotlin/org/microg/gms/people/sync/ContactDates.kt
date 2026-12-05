/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.people.sync

import org.json.JSONObject
import java.util.Date
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

/** ContactsProvider date strings use ASCII ISO dates, with --MM-dd for yearless dates. */
object ContactDates {
    fun format(date: JSONObject): String? {
        val year = date.optInt("year")
        val month = date.optInt("month")
        val day = date.optInt("day")
        if (year !in 0..9999 || month !in 1..12 || day !in 1..31) return null
        val calendar = GregorianCalendar(TimeZone.getTimeZone("UTC"), Locale.ROOT).apply {
            gregorianChange = Date(Long.MIN_VALUE)
            isLenient = false
            clear()
            set(if (year == 0) 2000 else year, month - 1, day)
        }
        if (runCatching { calendar.timeInMillis }.isFailure) return null
        return if (year == 0) String.format(Locale.ROOT, "--%02d-%02d", month, day)
            else String.format(Locale.ROOT, "%04d-%02d-%02d", year, month, day)
    }
    fun parse(text: String): JSONObject? {
        val normalized = when {
            text.matches(Regex("(?:[0-9]{4}|-)-[0-9]{2}-[0-9]{2}")) -> text
            text.matches(Regex("[0-9]{2}/[0-9]{2}")) -> "--${text.replace('/', '-')}"
            else -> return null
        }
        val parts = if (normalized.startsWith("--")) listOf("0") + normalized.drop(2).split('-') else normalized.split('-')
        val date = JSONObject().put("year", parts[0].toInt()).put("month", parts[1].toInt()).put("day", parts[2].toInt())
        return date.takeIf { format(it) != null }
    }
    /** Converts a Google People API UTC epoch-millisecond date (yearless = proleptic year 0 / BC 1, 0 = unset). */
    fun fromEpochMillis(millis: Long): JSONObject? {
        if (millis == 0L) return null
        val calendar = GregorianCalendar(TimeZone.getTimeZone("UTC"), Locale.ROOT).apply {
            gregorianChange = Date(Long.MIN_VALUE)
            timeInMillis = millis
        }
        val year = if (calendar.get(GregorianCalendar.ERA) == GregorianCalendar.BC) 0
        else calendar.get(GregorianCalendar.YEAR)
        val date = JSONObject().apply {
            if (year > 0) put("year", year)
            put("month", calendar.get(GregorianCalendar.MONTH) + 1)
            put("day", calendar.get(GregorianCalendar.DAY_OF_MONTH))
        }
        return date.takeIf { format(it) != null }
    }
    /** Converts a validated date to Google People API UTC epoch-millisecond format (yearless = BC 1, 1970-01-01 = 1L). */
    fun toEpochMillis(date: JSONObject): Long? {
        if (format(date) == null) return null
        val year = date.optInt("year")
        val month = date.optInt("month")
        val day = date.optInt("day")
        val calendar = GregorianCalendar(TimeZone.getTimeZone("UTC"), Locale.ROOT).apply {
            gregorianChange = Date(Long.MIN_VALUE)
            isLenient = false
            clear()
            if (year == 0) {
                set(GregorianCalendar.ERA, GregorianCalendar.BC)
                set(1, month - 1, day, 0, 0, 0)
            } else {
                set(year, month - 1, day, 0, 0, 0)
            }
            set(GregorianCalendar.MILLISECOND, 0)
        }
        val millis = calendar.timeInMillis
        return if (millis == 0L) 1L else millis
    }
}
