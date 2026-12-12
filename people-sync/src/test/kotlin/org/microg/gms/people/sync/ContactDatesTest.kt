/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.people.sync

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class ContactDatesTest {
    @Test fun isoAndYearlessDatesRoundTrip() {
        for (text in listOf("1980-01-02", "2000-02-29", "--02-29")) {
            assertEquals(text, ContactDates.format(ContactDates.parse(text)!!))
        }
        assertEquals("--05-12", ContactDates.format(ContactDates.parse("05/12")!!))
        for (text in listOf("2001-02-29", "--04-31", "--00-01", "bad", "1980-1-2", "13/01", "March 5")) assertNull(ContactDates.parse(text))
        assertNull(ContactDates.format(JSONObject().put("year", 1980)))
    }
    @Test fun epochMillisConvertsRegularAndYearlessUtcDates() {
        assertNull(ContactDates.fromEpochMillis(0L))
        // 1985-07-14T00:00:00Z
        val regular = java.util.GregorianCalendar(java.util.TimeZone.getTimeZone("UTC"), Locale.ROOT).apply {
            gregorianChange = java.util.Date(Long.MIN_VALUE); clear(); set(1985, 6, 14, 0, 0, 0)
        }.timeInMillis
        assertEquals("1985-07-14", ContactDates.format(ContactDates.fromEpochMillis(regular)!!))
        // Proleptic year 0 (ERA=BC, YEAR=1) -> yearless --03-09, matching GMS fxsa.g
        val yearless = java.util.GregorianCalendar(java.util.TimeZone.getTimeZone("UTC"), Locale.ROOT).apply {
            gregorianChange = java.util.Date(Long.MIN_VALUE); clear()
            set(java.util.GregorianCalendar.ERA, java.util.GregorianCalendar.BC)
            set(1, 2, 9, 0, 0, 0)
        }.timeInMillis
        assertEquals("--03-09", ContactDates.format(ContactDates.fromEpochMillis(yearless)!!))
        // Earlier BC date (YEAR=2 BC) is also treated as yearless, matching GMS fxsa.g
        val earlierBc = java.util.GregorianCalendar(java.util.TimeZone.getTimeZone("UTC"), Locale.ROOT).apply {
            gregorianChange = java.util.Date(Long.MIN_VALUE); clear()
            set(java.util.GregorianCalendar.ERA, java.util.GregorianCalendar.BC)
            set(2, 2, 9, 0, 0, 0)
        }.timeInMillis
        assertEquals("--03-09", ContactDates.format(ContactDates.fromEpochMillis(earlierBc)!!))
        // Round-trip toEpochMillis for regular, yearless, and 1970-01-01 (encoded as 1L per GMS fxsa.a)
        assertEquals(regular, ContactDates.toEpochMillis(ContactDates.parse("1985-07-14")!!))
        assertEquals(yearless, ContactDates.toEpochMillis(ContactDates.parse("--03-09")!!))
        assertEquals(1L, ContactDates.toEpochMillis(ContactDates.parse("1970-01-01")!!))
        assertEquals("1970-01-01", ContactDates.format(ContactDates.fromEpochMillis(1L)!!))
    }
    @Test fun serializedDatesRemainAsciiInNonLatinLocales() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar"))
            assertEquals("--03-07", ContactDates.format(JSONObject().put("month", 3).put("day", 7)))
        } finally { Locale.setDefault(previous) }
    }
}
