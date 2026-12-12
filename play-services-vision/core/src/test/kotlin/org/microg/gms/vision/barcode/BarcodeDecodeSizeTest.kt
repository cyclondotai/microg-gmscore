/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.vision.barcode

import com.google.zxing.BarcodeFormat
import com.google.zxing.Result
import com.google.zxing.ResultMetadataType
import com.google.zxing.ResultPoint
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** Plain JVM tests of the size and coordinate math behind [BarcodeDecodeHelper.decodeFromBitmap]. */
class BarcodeDecodeSizeTest {
    private val max = BarcodeDecodeHelper.MAX_DECODE_PIXELS

    @Test
    fun imagesWithinTheBudgetKeepTheirSize() {
        assertEquals(640 to 480, decodeSize(640, 480, max))
        assertEquals(1 to 1, decodeSize(1, 1, max))
        assertEquals(2048 to 2048, decodeSize(2048, 2048, max))
        assertEquals(4096 to 1024, decodeSize(4096, 1024, max))
    }

    @Test
    fun crashSizedPhotoIsScaledToTheBudgetKeepingAspectRatio() {
        // CYCLON-ANDROID-TX: a 12 MP photo, 97.5 MB as RGBA_F16.
        assertScaledWithinBudget(3024, 4032)
        assertScaledWithinBudget(4032, 3024)
        // 50 MP and 200 MP sensors.
        assertScaledWithinBudget(8160, 6120)
        assertScaledWithinBudget(16320, 12240)
        // Just above the budget.
        assertScaledWithinBudget(2049, 2048)
    }

    @Test
    fun longThinImagesKeepTheirFullWidthWhenTheyFit() {
        // A 1D barcode strip: 6000 x 400 = 2.4 MP is within budget, so no side is shrunk.
        assertEquals(6000 to 400, decodeSize(6000, 400, max))
    }

    @Test
    fun extremeAspectRatiosStayWithinTheBudget() {
        for ((w, h) in listOf(1 to 100_000_000, 100_000_000 to 1, 3 to 50_000_000, 50_000_000 to 3, 20_000 to 20_000)) {
            val (tw, th) = decodeSize(w, h, max)
            assertTrue("$w x $h -> $tw x $th", tw >= 1 && th >= 1)
            assertTrue("$w x $h -> $tw x $th", tw.toLong() * th <= max)
            assertTrue("$w x $h -> $tw x $th", tw <= w && th <= h)
        }
    }

    @Test
    fun smallBudgets() {
        assertEquals(10 to 10, decodeSize(100, 100, 100))
        assertEquals(1 to 1, decodeSize(5, 5, 1))
        val (tw, th) = decodeSize(1000, 10, 50)
        assertTrue(tw.toLong() * th <= 50)
    }

    @Test(expected = IllegalArgumentException::class)
    fun zeroWidthIsRejected() {
        decodeSize(0, 10, max)
    }

    @Test(expected = IllegalArgumentException::class)
    fun zeroHeightIsRejected() {
        decodeSize(10, 0, max)
    }

    @Test
    fun scaledResultMapsPointsAndKeepsEverythingElse() {
        val raw = byteArrayOf(1, 2, 3)
        val original = Result(
            "hello", raw, 24,
            arrayOf(ResultPoint(10f, 20f), null, ResultPoint(0f, 5.5f)),
            BarcodeFormat.QR_CODE, 1234L
        ).apply {
            putMetadata(ResultMetadataType.ERROR_CORRECTION_LEVEL, "M")
        }

        val scaled = original.withScaledPoints(1.5f, 2f)

        assertEquals("hello", scaled.text)
        assertArrayEquals(raw, scaled.rawBytes)
        assertEquals(24, scaled.numBits)
        assertEquals(BarcodeFormat.QR_CODE, scaled.barcodeFormat)
        assertEquals(1234L, scaled.timestamp)
        assertEquals("M", scaled.resultMetadata[ResultMetadataType.ERROR_CORRECTION_LEVEL])
        assertEquals(3, scaled.resultPoints.size)
        assertEquals(15f, scaled.resultPoints[0].x, 0f)
        assertEquals(40f, scaled.resultPoints[0].y, 0f)
        assertNull(scaled.resultPoints[1])
        assertEquals(0f, scaled.resultPoints[2].x, 0f)
        assertEquals(11f, scaled.resultPoints[2].y, 0f)
        // The original result is left alone.
        assertEquals(10f, original.resultPoints[0].x, 0f)
    }

    @Test
    fun resultWithoutPointsIsReturnedAsIs() {
        val result = Result("x", null, null, BarcodeFormat.QR_CODE)
        assertSame(result, result.withScaledPoints(2f, 2f))
    }

    private fun assertScaledWithinBudget(width: Int, height: Int) {
        val (tw, th) = decodeSize(width, height, max)
        val label = "$width x $height -> $tw x $th"
        assertTrue(label, tw.toLong() * th <= max)
        // Uses at least 99% of the budget, so barcodes lose no more resolution than needed.
        assertTrue(label, tw.toLong() * th >= max * 0.99)
        val ratio = width.toDouble() / height
        assertTrue(label, abs(tw.toDouble() / th - ratio) / ratio < 0.002)
    }
}
