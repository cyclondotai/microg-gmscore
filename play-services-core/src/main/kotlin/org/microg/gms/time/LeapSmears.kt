/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.time

import com.google.android.gms.time.dto.ParcelableDuration
import com.google.android.gms.time.trustedtime.dto.ParcelableClockAdjustmentPeriod
import java.time.LocalDate

/**
 * Leap seconds as a time signal's clock adjustment lists.
 *
 * The signal's time comes from Google's NTP servers, which smear each leap second linearly over the 24 hours from
 * noon UTC before it to noon UTC after it: Unix epoch time on them never steps, it advances 86,400 seconds while
 * 86,401 physical seconds pass. A client projecting the signal across a smear corrects for it with these periods.
 * Offsets and durations are physical (elapsed realtime) and relative to the acquisition; the past list counts
 * backwards, so its offsets and durations are negative.
 */
internal object LeapSmears {
    private const val HALF_SMEAR_MILLIS = 12 * 3_600_000L
    private const val SMEAR_PHYSICAL_MILLIS = 24 * 3_600_000L + 1_000L
    private val NO_ERROR = ParcelableDuration(0, 0)

    /**
     * The UTC midnights right after each leap second, from the public IERS list (leap-seconds.list; its first line,
     * 1972-01-01, is UTC's starting offset, not a leap second). Every one inserted a second; none is announced after
     * 2017-01-01. A newly announced one is added here.
     */
    private val LEAP_DATES = listOf(
        "1972-07-01", "1973-01-01", "1974-01-01", "1975-01-01", "1976-01-01", "1977-01-01", "1978-01-01",
        "1979-01-01", "1980-01-01", "1981-07-01", "1982-07-01", "1983-07-01", "1985-07-01", "1988-01-01",
        "1990-01-01", "1991-01-01", "1992-07-01", "1993-07-01", "1994-07-01", "1996-01-01", "1997-07-01",
        "1999-01-01", "2006-01-01", "2009-01-01", "2012-07-01", "2015-07-01", "2017-01-01",
    )

    val LEAP_UNIX_MILLIS: List<Long> = LEAP_DATES.map { LocalDate.parse(it).toEpochDay() * 86_400_000L }

    /** Smears that ended before [acquisitionUnixMillis], most recent first. */
    fun past(acquisitionUnixMillis: Long, leaps: List<Long> = LEAP_UNIX_MILLIS): List<ParcelableClockAdjustmentPeriod> =
        leaps.filter { it + HALF_SMEAR_MILLIS <= acquisitionUnixMillis }.sortedDescending().mapIndexed { laterLeaps, leap ->
            // Each later smear stretched physical time by one second, so the end of this one lies further back.
            ParcelableClockAdjustmentPeriod(
                ParcelableDuration.ofMillis(leap + HALF_SMEAR_MILLIS - acquisitionUnixMillis - laterLeaps * 1_000L),
                ParcelableDuration.ofMillis(-SMEAR_PHYSICAL_MILLIS),
                ParcelableDuration.ofMillis(1_000L),
                NO_ERROR,
            )
        }

    /** Smears that start after [acquisitionUnixMillis], soonest first. A smear in progress is in neither list. */
    fun future(acquisitionUnixMillis: Long, leaps: List<Long> = LEAP_UNIX_MILLIS): List<ParcelableClockAdjustmentPeriod> =
        leaps.filter { it - HALF_SMEAR_MILLIS >= acquisitionUnixMillis }.sorted().mapIndexed { earlierLeaps, leap ->
            ParcelableClockAdjustmentPeriod(
                ParcelableDuration.ofMillis(leap - HALF_SMEAR_MILLIS - acquisitionUnixMillis + earlierLeaps * 1_000L),
                ParcelableDuration.ofMillis(SMEAR_PHYSICAL_MILLIS),
                ParcelableDuration.ofMillis(-1_000L),
                NO_ERROR,
            )
        }
}
