/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.vision.barcode

import android.graphics.Bitmap
import com.google.zxing.BarcodeFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowLegacyBitmap
import java.nio.Buffer

/**
 * HARDWARE bitmaps keep their pixels in GPU memory and refuse getPixels() and copyPixelsToBuffer().
 * Robolectric's native graphics cannot create them, so these tests use legacy graphics, which can,
 * with a shadow that refuses pixel reads of HARDWARE bitmaps the way a phone does.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [BarcodeDecodeHardwareBitmapTest.StrictHardwareBitmap::class])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class BarcodeDecodeHardwareBitmapTest {
    private val helper = BarcodeDecodeHelper(listOf(BarcodeFormat.QR_CODE))

    @Test
    fun hardwareBitmapPixelsCannotBeReadDirectly() {
        val hardware = TestQr(TEXT, 8, 40, 40).draw(400, 400, Bitmap.Config.ARGB_8888).copy(Bitmap.Config.HARDWARE, false)
        assertEquals(Bitmap.Config.HARDWARE, hardware.config)

        val error = runCatching { hardware.getPixels(IntArray(1), 0, 1, 0, 0, 1, 1) }.exceptionOrNull()
        assertTrue("$error", error is IllegalStateException)
    }

    @Test
    fun decodesHardwareBitmap() {
        val qr = TestQr(TEXT, moduleSize = 8, left = 40, top = 40)
        val hardware = qr.draw(400, 400, Bitmap.Config.ARGB_8888).copy(Bitmap.Config.HARDWARE, false)

        val results = helper.decodeFromBitmap(hardware)

        qr.assertDecoded(results)
        qr.assertFinderPatterns(results.single(), tolerance = 4f)
        assertFalse(hardware.isRecycled)
    }

    @Test
    fun decodesOversizedHardwareBitmapWithPointsInOriginalCoordinates() {
        // Scaling a HARDWARE bitmap gives another HARDWARE bitmap, so it must be copied to software first.
        val qr = TestQr(TEXT, moduleSize = 24, left = 1100, top = 700)
        val hardware = qr.draw(3000, 2400, Bitmap.Config.ARGB_8888).copy(Bitmap.Config.HARDWARE, false)

        val pixels = readBitmapPixels(hardware)!!
        assertTrue(pixels.isScaled)
        assertEquals(pixels.width * pixels.height, pixels.argb.size)

        val results = helper.decodeFromBitmap(hardware)
        qr.assertDecoded(results)
        qr.assertFinderPatterns(results.single(), tolerance = 12f)
        assertFalse(hardware.isRecycled)
    }

    /** Legacy Bitmap shadow that, like a phone, refuses to read the pixels of HARDWARE bitmaps. */
    @Implements(Bitmap::class)
    class StrictHardwareBitmap : ShadowLegacyBitmap() {
        @Implementation
        override fun getPixels(pixels: IntArray?, offset: Int, stride: Int, x: Int, y: Int, width: Int, height: Int) {
            checkNotHardware("getPixels()")
            super.getPixels(pixels, offset, stride, x, y, width, height)
        }

        @Implementation
        override fun copyPixelsToBuffer(dst: Buffer?) {
            checkNotHardware("copyPixelsToBuffer()")
            super.copyPixelsToBuffer(dst)
        }

        private fun checkNotHardware(call: String) = check(getConfig() != Bitmap.Config.HARDWARE) {
            "unable to $call, pixel access is not supported on Config#HARDWARE bitmaps"
        }
    }

    private companion object {
        const val TEXT = "https://example.com/cyclon?scan=hardware"
    }
}
