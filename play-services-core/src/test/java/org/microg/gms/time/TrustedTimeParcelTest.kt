/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.time

import android.os.Parcel
import com.google.android.gms.common.internal.safeparcel.SafeParcelReader
import com.google.android.gms.common.internal.safeparcel.SafeParcelableSerializer
import com.google.android.gms.time.dto.ParcelableDuration
import com.google.android.gms.time.dto.ParcelableInstant
import com.google.android.gms.time.trustedtime.dto.GlobalState
import com.google.android.gms.time.trustedtime.dto.ParcelableClockAdjustmentPeriod
import com.google.android.gms.time.trustedtime.dto.ParcelableTicks
import com.google.android.gms.time.trustedtime.dto.TimeSignalResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class TrustedTimeParcelTest {
    private val period = ParcelableClockAdjustmentPeriod(
        ParcelableDuration.ofMillis(-5_000), ParcelableDuration.ofMillis(-86_401_000), ParcelableDuration.ofMillis(1_000), ParcelableDuration(0, 0)
    )
    private val signal = TimeSignalResult(
        ParcelableDuration.ofMillis(65), ParcelableInstant.ofEpochMilli(1_796_644_800_123), ParcelableTicks.elapsedRealtime(42_000),
        listOf(period), emptyList()
    )

    @Test
    fun durationKeepsNegativeMillisWithPositiveNanos() {
        val duration = ParcelableDuration.ofMillis(-1_500)
        assertEquals(-2L, duration.seconds)
        assertEquals(500_000_000, duration.nanos)
        assertEquals(-1_500L, roundTrip(duration, ParcelableDuration.CREATOR).toMillis())
        assertEquals(listOf(1, 2), wireFieldIds(duration))
        assertThrows(IllegalArgumentException::class.java) { ParcelableDuration(0, 1_000_000_000) }
    }

    @Test
    fun instantRoundTrips() {
        val instant = ParcelableInstant.ofEpochMilli(1_796_644_800_123)
        assertEquals(1_796_644_800L, instant.epochSecond)
        assertEquals(123_000_000, instant.nanos)
        assertEquals(instant, roundTrip(instant, ParcelableInstant.CREATOR))
        assertEquals(listOf(1, 2), wireFieldIds(instant))
    }

    @Test
    fun ticksAreElapsedRealtimeOnly() {
        val ticks = ParcelableTicks.elapsedRealtime(987_654)
        assertEquals(ParcelableTicks.TICKER_BASIC_PHYSICAL, ticks.tickerType)
        assertEquals(ticks, roundTrip(ticks, ParcelableTicks.CREATOR))
        assertEquals(listOf(1, 2), wireFieldIds(ticks))
        assertThrows(IllegalArgumentException::class.java) { ParcelableTicks(2, 1) }
    }

    @Test
    fun clockAdjustmentPeriodRoundTripsAndRejectsEmptyAdjustments() {
        assertEquals(period, roundTrip(period, ParcelableClockAdjustmentPeriod.CREATOR))
        assertEquals(listOf(1, 2, 3, 4), wireFieldIds(period))
        assertThrows(IllegalArgumentException::class.java) {
            ParcelableClockAdjustmentPeriod(ParcelableDuration(1, 0), ParcelableDuration(1, 0), ParcelableDuration(0, 0), ParcelableDuration(0, 0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ParcelableClockAdjustmentPeriod(ParcelableDuration(1, 0), ParcelableDuration(1, 0), ParcelableDuration(1, 0), ParcelableDuration.ofMillis(-1))
        }
    }

    @Test
    fun timeSignalResultRoundTripsWithFieldsOneToFive() {
        val read = roundTrip(signal, TimeSignalResult.CREATOR)
        assertEquals(signal, read)
        assertEquals(listOf(period), read.pastUnixEpochClockAdjustments)
        assertTrue(read.futureUnixEpochClockAdjustments.isEmpty())
        assertEquals(listOf(1, 2, 3, 4, 5), wireFieldIds(signal))
    }

    @Test
    fun timeSignalResultTreatsMissingListsAsEmpty() {
        val result = TimeSignalResult(signal.estimatedError, signal.currentTime, signal.acquisitionTicks, null, null)
        val read = roundTrip(result, TimeSignalResult.CREATOR)
        assertTrue(read.pastUnixEpochClockAdjustments.isEmpty())
        assertTrue(read.futureUnixEpochClockAdjustments.isEmpty())
    }

    @Test
    fun timeSignalResultSurvivesTheBroadcastSerialization() {
        val bytes = SafeParcelableSerializer.serializeToBytes(signal)
        assertEquals(signal, SafeParcelableSerializer.deserializeFromBytes(bytes, TimeSignalResult.CREATOR))
    }

    @Test
    fun globalStateLeavesAnUnknownRateOffTheWire() {
        val known = GlobalState(50L, GlobalState.ACTION_NEW_TIME_SIGNAL, 100)
        assertEquals(known, roundTrip(known, GlobalState.CREATOR))
        assertEquals(listOf(1, 2, 3), wireFieldIds(known))

        val unknown = GlobalState(null, GlobalState.ACTION_NEW_TIME_SIGNAL, 0)
        val read = roundTrip(unknown, GlobalState.CREATOR)
        assertNull(read.basicPhysicalTickerErrorRateMicrosPerSecond)
        assertEquals("com.google.android.gms.time.NEW_TIME_SIGNAL", read.timeSignalIntentAction)
        assertEquals(listOf(2, 3), wireFieldIds(unknown))
    }

    @Test
    fun globalStateRateIsALongOnTheWire() {
        val parcel = Parcel.obtain()
        try {
            GlobalState(50L, GlobalState.ACTION_NEW_TIME_SIGNAL, 0).writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            SafeParcelReader.readObjectHeader(parcel)
            val header = SafeParcelReader.readHeader(parcel)
            assertEquals(1, SafeParcelReader.getFieldId(header))
            assertEquals(50L, SafeParcelReader.readLong(parcel, header))
        } finally {
            parcel.recycle()
        }
    }
}
