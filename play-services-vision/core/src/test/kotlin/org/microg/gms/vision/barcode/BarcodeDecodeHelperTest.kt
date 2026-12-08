/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.vision.barcode

import android.graphics.Bitmap
import android.graphics.Color
import com.google.android.gms.dynamic.ObjectWrapper
import com.google.mlkit.vision.barcode.internal.Barcode
import com.google.mlkit.vision.barcode.internal.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.internal.ImageMetadata
import com.google.zxing.BarcodeFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.hypot

/**
 * CYCLON-ANDROID-TX: decodeFromBitmap allocated `IntBuffer.allocate(bitmap.byteCount)`, i.e. one
 * int per *byte* (16 B/px for ARGB_8888, 32 B/px for RGBA_F16), and ran Google Messages out of
 * heap on a 98 MB photo. These tests decode real QR codes drawn into bitmaps of every config.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BarcodeDecodeHelperTest {
    private val helper = BarcodeDecodeHelper(listOf(BarcodeFormat.QR_CODE))

    @Test
    fun decodesQrCodeFromArgb8888Bitmap() {
        val qr = TestQr(TEXT, moduleSize = 8, left = 40, top = 40)
        val bitmap = qr.draw(400, 400, Bitmap.Config.ARGB_8888)

        val results = helper.decodeFromBitmap(bitmap)

        qr.assertDecoded(results)
        qr.assertFinderPatterns(results.single(), tolerance = 4f)
    }

    @Test
    fun decodesQrCodeFromRgb565Bitmap() {
        val qr = TestQr(TEXT, moduleSize = 8, left = 24, top = 56)
        val bitmap = qr.draw(360, 420, Bitmap.Config.RGB_565)
        assertEquals(2 * 360 * 420, bitmap.byteCount)

        val results = helper.decodeFromBitmap(bitmap)

        qr.assertDecoded(results)
        qr.assertFinderPatterns(results.single(), tolerance = 4f)
    }

    @Test
    fun decodesQrCodeFromRgbaF16Bitmap() {
        val qr = TestQr(TEXT, moduleSize = 8, left = 40, top = 40)
        val bitmap = qr.draw(400, 400, Bitmap.Config.RGBA_F16)
        assertEquals(Bitmap.Config.RGBA_F16, bitmap.config)
        assertEquals(8 * 400 * 400, bitmap.byteCount)

        val results = helper.decodeFromBitmap(bitmap)

        qr.assertDecoded(results)
        qr.assertFinderPatterns(results.single(), tolerance = 4f)
    }

    @Test
    fun pixelBufferHoldsOneIntPerPixelForEveryConfig() {
        for (config in listOf(Bitmap.Config.ARGB_8888, Bitmap.Config.RGB_565, Bitmap.Config.RGBA_F16, Bitmap.Config.ALPHA_8)) {
            val bitmap = Bitmap.createBitmap(300, 200, config)
            val pixels = readBitmapPixels(bitmap)!!

            assertEquals("$config", 300 * 200, pixels.argb.size)
            assertEquals("$config", 300, pixels.width)
            assertEquals("$config", 200, pixels.height)
            assertFalse("$config", pixels.isScaled)
            // The old code allocated bitmap.byteCount ints: 4x (ARGB_8888), 2x (RGB_565) or 8x (RGBA_F16) too many.
            assertTrue("$config", pixels.argb.size <= bitmap.byteCount)
        }
    }

    @Test
    fun pixelBufferHoldsTheBitmapsColors() {
        val bitmap = Bitmap.createBitmap(3, 2, Bitmap.Config.ARGB_8888)
        val colors = intArrayOf(Color.RED, Color.GREEN, Color.BLUE, Color.WHITE, Color.BLACK, Color.YELLOW)
        bitmap.setPixels(colors, 0, 3, 0, 0, 3, 2)

        val pixels = readBitmapPixels(bitmap)!!

        assertEquals(colors.toList(), pixels.argb.toList())
    }

    @Test
    fun oversizedBitmapIsDecodedScaledDownWithPointsInOriginalCoordinates() {
        val qr = TestQr(TEXT, moduleSize = 24, left = 1100, top = 700)
        val bitmap = qr.draw(3000, 3000, Bitmap.Config.ARGB_8888)

        val pixels = readBitmapPixels(bitmap)!!
        assertTrue(pixels.isScaled)
        assertTrue(pixels.width.toLong() * pixels.height <= BarcodeDecodeHelper.MAX_DECODE_PIXELS)
        assertEquals(pixels.width * pixels.height, pixels.argb.size)

        val scaled = helper.decodeFromBitmap(bitmap)
        qr.assertDecoded(scaled)
        qr.assertFinderPatterns(scaled.single(), tolerance = 12f)

        // Decoding the same bitmap at full size finds the same points.
        val fullSize = helper.decodeFromBitmap(bitmap, Int.MAX_VALUE)
        qr.assertDecoded(fullSize)
        for (point in fullSize.single().resultPoints.take(3)) {
            val nearest = scaled.single().resultPoints.minOf { hypot(it.x - point.x, it.y - point.y) }
            assertTrue("full-size point $point has no scaled match (off by $nearest px)", nearest < 12f)
        }
        assertFalse(bitmap.isRecycled)
    }

    @Test
    fun smallBudgetStillMapsPointsBack() {
        // A custom budget: the 600 x 450 bitmap is decoded at a fifth of its pixels.
        val qr = TestQr(TEXT, moduleSize = 10, left = 120, top = 60)
        val bitmap = qr.draw(600, 450, Bitmap.Config.ARGB_8888)

        val results = helper.decodeFromBitmap(bitmap, 600 * 450 / 5)

        qr.assertDecoded(results)
        qr.assertFinderPatterns(results.single(), tolerance = 6f)
    }

    @Test
    fun crashSizedRgbaF16PhotoDecodesWithinTheBudget() {
        // CYCLON-ANDROID-TX: 12 MP at 8 bytes per pixel is 97.5 MB; the old code asked for 390 MB.
        val qr = TestQr(TEXT, moduleSize = 32, left = 900, top = 1500)
        val bitmap = qr.draw(3024, 4032, Bitmap.Config.RGBA_F16)
        assertEquals(97_542_144, bitmap.byteCount)

        val pixels = readBitmapPixels(bitmap)!!
        assertTrue(pixels.argb.size <= BarcodeDecodeHelper.MAX_DECODE_PIXELS)
        assertEquals(pixels.width * pixels.height, pixels.argb.size)

        val results = helper.decodeFromBitmap(bitmap)
        qr.assertDecoded(results)
        qr.assertFinderPatterns(results.single(), tolerance = 16f)
        assertFalse(bitmap.isRecycled)
    }

    @Test
    fun mlKitScannerReturnsCornerPointsInOriginalBitmapCoordinates() {
        val qr = TestQr(TEXT, moduleSize = 24, left = 1100, top = 700)
        val bitmap = qr.draw(3000, 2600, Bitmap.Config.ARGB_8888)
        val scanner = BarcodeScanner(
            RuntimeEnvironment.getApplication(),
            BarcodeScannerOptions().apply { supportedFormats = Barcode.QR_CODE }
        )

        val upright = scanner.detect(ObjectWrapper.wrap(bitmap), bitmapMetadata(bitmap, rotation = 0)).single()
        assertEquals(TEXT, upright.rawValue)
        for ((x, y) in qr.finderCenters()) {
            val nearest = upright.cornerPoints.minOf { hypot(it.x - x, it.y - y) }
            assertTrue("no corner point near ($x, $y): ${upright.cornerPoints.toList()}", nearest < 12f)
        }

        // Rotation is applied with the metadata's (original) size, so it needs original coordinates too.
        val rotated = scanner.detect(ObjectWrapper.wrap(bitmap), bitmapMetadata(bitmap, rotation = 1)).single()
        for ((x, y) in qr.finderCenters()) {
            val nearest = rotated.cornerPoints.minOf { hypot(it.x - (bitmap.height - y), it.y - x) }
            assertTrue("no rotated corner point for ($x, $y): ${rotated.cornerPoints.toList()}", nearest < 12f)
        }
    }

    @Test
    fun blankBitmapHasNoBarcodes() {
        val bitmap = Bitmap.createBitmap(500, 500, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        assertTrue(helper.decodeFromBitmap(bitmap).isEmpty())
    }

    @Test
    fun recycledBitmapReturnsNothing() {
        val bitmap = TestQr(TEXT, moduleSize = 8, left = 40, top = 40).draw(400, 400, Bitmap.Config.ARGB_8888)
        bitmap.recycle()

        assertNull(readBitmapPixels(bitmap))
        assertTrue(helper.decodeFromBitmap(bitmap).isEmpty())
    }

    private fun bitmapMetadata(bitmap: Bitmap, rotation: Int) = ImageMetadata().apply {
        format = -1
        width = bitmap.width
        height = bitmap.height
        this.rotation = rotation
    }

    private companion object {
        const val TEXT = "https://example.com/cyclon?scan=CYCLON-ANDROID-TX"
    }
}
