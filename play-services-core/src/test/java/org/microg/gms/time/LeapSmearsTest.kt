/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.time

import com.google.android.gms.time.trustedtime.dto.ParcelableClockAdjustmentPeriod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class LeapSmearsTest {
    private val hour = 3_600_000L
    private val smearPhysical = 24 * hour + 1_000
    private val lastLeap = Instant.parse("2017-01-01T00:00:00Z").toEpochMilli()
    private val acquisition = Instant.parse("2026-12-07T11:23:20Z").toEpochMilli()

    @Test
    fun tableHasTheTwentySevenIersLeapSeconds() {
        assertEquals(27, LeapSmears.LEAP_UNIX_MILLIS.size)
        assertEquals(Instant.parse("1972-07-01T00:00:00Z").toEpochMilli(), LeapSmears.LEAP_UNIX_MILLIS.first())
        assertEquals(lastLeap, LeapSmears.LEAP_UNIX_MILLIS.last())
        assertEquals(LeapSmears.LEAP_UNIX_MILLIS.sorted(), LeapSmears.LEAP_UNIX_MILLIS)
    }

    @Test
    fun pastSmearsCountBackFromTheAcquisition() {
        val past = LeapSmears.past(acquisition)
        assertEquals(27, past.size)
        past.forEachIndexed { laterLeaps, period ->
            val leap = LeapSmears.LEAP_UNIX_MILLIS[26 - laterLeaps]
            assertEquals(leap + 12 * hour - acquisition - laterLeaps * 1_000L, period.beginRelativePhysical.toMillis())
            assertEquals(-smearPhysical, period.durationPhysical.toMillis())
            assertEquals(1_000L, period.deltaClock.toMillis())
            assertEquals(0L, period.deltaClockError.toMillis())
        }
        assertTrue(LeapSmears.future(acquisition).isEmpty())
    }

    @Test
    fun aSmearInProgressIsInNeitherList() {
        assertEquals(26, LeapSmears.past(lastLeap).size)
        assertTrue(LeapSmears.future(lastLeap).isEmpty())
    }

    @Test
    fun announcedLeapsBecomeFutureSmears() {
        val first = acquisition + 30 * 24 * hour
        val second = first + 180 * 24 * hour
        val future = LeapSmears.future(acquisition, listOf(second, first))
        assertEquals(2, future.size)
        assertEquals(first - 12 * hour - acquisition, future[0].beginRelativePhysical.toMillis())
        assertEquals(second - 12 * hour - acquisition + 1_000, future[1].beginRelativePhysical.toMillis())
        future.forEach {
            assertEquals(smearPhysical, it.durationPhysical.toMillis())
            assertEquals(-1_000L, it.deltaClock.toMillis())
        }
    }

    @Test
    fun projectingBackAcrossASmearLandsOnUtc() {
        // Acquired a day after the 2017 leap; go back to the start of its smear (noon UTC on 2016-12-31).
        val acquiredAt = lastLeap + 24 * hour
        val past = LeapSmears.past(acquiredAt)
        val physicalOffset = -(12 * hour + smearPhysical)
        assertEquals(lastLeap - 12 * hour, project(acquiredAt, physicalOffset, past))
        // Physically halfway through the smear, the smeared clock reads the leap instant itself.
        assertEquals(lastLeap, project(acquiredAt, -(12 * hour + smearPhysical / 2), past))
        // After the smear ended nothing is adjusted.
        assertEquals(acquiredAt - hour, project(acquiredAt, -hour, past))
    }

    @Test
    fun projectingForwardAcrossAnAnnouncedSmearLandsOnUtc() {
        val leap = acquisition + 10 * 24 * hour
        val future = LeapSmears.future(acquisition, listOf(leap))
        val toSmearEnd = leap + 12 * hour - acquisition + 1_000
        assertEquals(leap + 12 * hour, project(acquisition, toSmearEnd, future))
    }

    /** Unix time at [physicalOffset] from the acquisition, applying the periods piecewise linearly. */
    private fun project(acquiredAt: Long, physicalOffset: Long, periods: List<ParcelableClockAdjustmentPeriod>): Long {
        var adjustment = 0.0
        for (period in periods) {
            val begin = period.beginRelativePhysical.toMillis()
            val duration = period.durationPhysical.toMillis()
            if (abs(begin) >= abs(physicalOffset)) break
            val covered = if (abs(begin + duration) <= abs(physicalOffset)) duration else physicalOffset - begin
            adjustment += period.deltaClock.toMillis() * (covered.toDouble() / duration)
        }
        return acquiredAt + physicalOffset + Math.round(adjustment)
    }
}
