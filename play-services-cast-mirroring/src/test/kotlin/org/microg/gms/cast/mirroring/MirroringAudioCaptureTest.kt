/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class MirroringAudioCaptureTest {
    @Test
    fun adtsHeader() {
        fun bytes(vararg values: Int) = values.map { it.toByte() }.toByteArray()
        assertArrayEquals(bytes(0xff, 0xf1, 0x4c, 0x80, 0x00, 0xff, 0xfc), adtsHeader(0))
        assertArrayEquals(bytes(0xff, 0xf1, 0x4c, 0x80, 0x01, 0x1f, 0xfc), adtsHeader(1))
        // 341 bytes + 7 = 348 = 0b00_00101011_100
        assertArrayEquals(bytes(0xff, 0xf1, 0x4c, 0x80, 0x2b, 0x9f, 0xfc), adtsHeader(341))
        // The largest size in 13 bits.
        assertArrayEquals(bytes(0xff, 0xf1, 0x4c, 0x83, 0xff, 0xff, 0xfc), adtsHeader(8184))
    }

    @Test
    fun adtsHeaderHasItsFields() {
        for (size in 0..8184) {
            val bits = adtsHeader(size).joinToString("") { (it.toInt() and 0xff).toString(2).padStart(8, '0') }
            fun field(from: Int, count: Int) = bits.substring(from, from + count).toInt(2)
            assertEquals(0xfff, field(0, 12))
            assertEquals("AAC LC", 1, field(16, 2))
            assertEquals("48 kHz", 3, field(18, 4))
            assertEquals("stereo", 2, field(23, 3))
            assertEquals("size", size + 7, field(30, 13))
        }
    }

    private val clock = AudioClock(48000)
    private fun durationUs(frames: Int) = frames * 1024 * 1_000_000L / 48000

    @Test
    fun soundPlaysWithoutGaps() {
        // Reads return up to 8 ms late.
        for (i in 0 until 1000) {
            val ptsUs = clock.next(1024, 1_000_000 + durationUs(i + 1) + i * 7919 % 8000)
            assertEquals(1_000_000 + durationUs(i), ptsUs)
        }
    }

    @Test
    fun captureTimeFollowsTheClockOfTheDevice() {
        // The sound card is slow by 0.02 %, which is 120 ms after 10 minutes.
        var ptsUs = 0L
        var capturedUs = 0L
        for (i in 0 until 28_125) {
            capturedUs = 1_000_000 + durationUs(i) * 10002 / 10000
            ptsUs = clock.next(1024, capturedUs + durationUs(1))
        }
        assertEquals(1_000_000 + durationUs(28_124), ptsUs)
        assertTrue("${clock.captureTimeMs(ptsUs)} instead of ${capturedUs / 1000}", abs(clock.captureTimeMs(ptsUs) - capturedUs / 1000) <= 2)
    }

    @Test
    fun startsAgainAfterGap() {
        clock.next(1024, 1_000_000 + durationUs(1))
        assertEquals(1_500_000, clock.next(1024, 1_500_000 + durationUs(1)))
        assertEquals(1_500_000 + durationUs(1), clock.next(1024, 1_500_000 + durationUs(2)))
        assertEquals(1500, clock.captureTimeMs(1_500_000))
    }
}
