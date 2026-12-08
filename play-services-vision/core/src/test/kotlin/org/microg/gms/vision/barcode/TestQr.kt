/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.vision.barcode

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.Result
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import kotlin.math.hypot

/** A QR code drawn black on white with [moduleSize] pixels per module, its top-left module at ([left], [top]). */
internal class TestQr(val text: String, val moduleSize: Int, val left: Int, val top: Int) {
    private val matrix: BitMatrix =
        QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 0))

    /** Draws the code into a new [width] x [height] bitmap, row by row (works in native and legacy graphics). */
    fun draw(width: Int, height: Int, config: Bitmap.Config): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, config)
        val row = IntArray(width)
        for (y in 0 until height) {
            val moduleY = Math.floorDiv(y - top, moduleSize)
            for (x in 0 until width) {
                val moduleX = Math.floorDiv(x - left, moduleSize)
                val dark = moduleX in 0 until matrix.width && moduleY in 0 until matrix.height && matrix[moduleX, moduleY]
                row[x] = if (dark) Color.BLACK else Color.WHITE
            }
            bitmap.setPixels(row, 0, width, 0, y, width, 1)
        }
        return bitmap
    }

    /** Centres of the three finder patterns, in bitmap pixels. */
    fun finderCenters(): List<Pair<Float, Float>> {
        val near = 3.5f * moduleSize
        val far = (matrix.width - 3.5f) * moduleSize
        return listOf(left + near to top + near, left + far to top + near, left + near to top + far)
    }

    fun assertDecoded(results: List<Result>) {
        assertEquals(results.map { it.text }.toString(), 1, results.size)
        assertEquals(text, results.single().text)
        assertEquals(BarcodeFormat.QR_CODE, results.single().barcodeFormat)
    }

    /** Asserts that every finder pattern has a result point within [tolerance] pixels. */
    fun assertFinderPatterns(result: Result, tolerance: Float) {
        for ((x, y) in finderCenters()) {
            val nearest = result.resultPoints.filterNotNull().minOf { hypot(it.x - x, it.y - y) }
            assertTrue(
                "no result point near finder pattern ($x, $y), nearest off by $nearest px: " +
                    result.resultPoints.toList(),
                nearest <= tolerance
            )
        }
    }
}
