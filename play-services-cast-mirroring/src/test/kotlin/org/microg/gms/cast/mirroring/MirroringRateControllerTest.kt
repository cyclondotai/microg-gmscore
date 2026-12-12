/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MirroringRateControllerTest {
    private var nowMs = 0L
    private val rate = MirroringRateController { nowMs }

    /** @return the bit rate that the 30 frames end with, `null` if it stays */
    private fun step(drops: Int = 0, bandwidth: Int = 0): Int? {
        val results = List(30) { rate.onFrame(it < drops, bandwidth) }
        assertTrue("It only changes after 30 frames", results.dropLast(1).all { it == null })
        return results.last()
    }

    @Test
    fun startsAtMaximumAndStaysThere() {
        assertEquals(6_000_000, rate.bitRate)
        repeat(10) { assertNull(step()) }
        assertEquals(6_000_000, rate.bitRate)
    }

    @Test
    fun oneDropLowersIt() {
        assertEquals(4_200_000, step(drops = 1))
        assertEquals(2_940_000, step(drops = 30))
        assertEquals(2_058_000, step(drops = 5))
        assertEquals(1_440_600, step(drops = 5))
    }

    @Test
    fun doesNotGoBelowMinimum() {
        repeat(50) { step(drops = 30) }
        // A change from there to 1000000 is too small.
        assertEquals(1_440_600, rate.bitRate)
        // It starts from 1000000 though: 1.1, 1.21, 1.331, 1.4641, 1.61051, 1.771561.
        repeat(6) { assertNull(step()) }
        assertEquals(1_948_716, step())
    }

    @Test
    fun bandwidthBelowMinimumMeansMinimum() {
        assertEquals(1_000_000, step(bandwidth = 200_000))
    }

    @Test
    fun risesAgain() {
        step(drops = 1)
        // 4.62, 5.082, 5.5902, 6
        assertNull(step())
        assertEquals(5_082_000, step())
        assertEquals(5_590_200, step())
        assertEquals("The maximum is reached even by a small change", 6_000_000, step())
        assertNull(step())
    }

    @Test
    fun smallChangesAreNotWorthIt() {
        assertNull(step(bandwidth = 5_500_001))
        assertEquals(5_500_000, step(bandwidth = 5_500_000))
        assertNull(step(bandwidth = 5_000_001))
        assertEquals(5_000_000, step(bandwidth = 5_000_000))
        assertNull(step(bandwidth = 5_499_999))
        assertEquals(5_500_000, step(bandwidth = 5_500_000))
    }

    @Test
    fun networkLimitsIt() {
        assertEquals(3_000_000, step(bandwidth = 3_000_000))
        assertEquals("Not known any more", 6_000_000, step(bandwidth = 0))
        assertNull("More than needed", step(bandwidth = 50_000_000))
    }

    @Test
    fun keyFramesOncePerSecond() {
        assertTrue(rate.mayRequestKeyFrame())
        assertFalse(rate.mayRequestKeyFrame())
        nowMs = 999
        assertFalse(rate.mayRequestKeyFrame())
        nowMs = 1000
        assertTrue(rate.mayRequestKeyFrame())
        nowMs = 1999
        assertFalse(rate.mayRequestKeyFrame())
        nowMs = 10_000
        assertTrue(rate.mayRequestKeyFrame())
        assertFalse(rate.mayRequestKeyFrame())
    }
}
