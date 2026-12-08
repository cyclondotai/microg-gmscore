/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.contactkeys

import android.graphics.Color
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ResultMetadataType
import com.google.zxing.common.BitMatrix
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.decoder.Mode
import com.google.zxing.qrcode.encoder.Encoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class ContactKeyQrRendererTest {
    private val oneKey = ContactKeyQrCodecTest.VECTOR_ONE_KEY
    private val fullCode = ContactKeyQrCodec.encode(
        (1..10).map { ContactKeyQrCodecTest.selfKey(MESSAGES, "device$it", ALICE, ByteArray(33) { i -> (i * it).toByte() }) }
    ).single().text

    @Test
    fun codesReadBackWithTheirText() {
        for (text in listOf(oneKey, fullCode)) {
            val result = read(ContactKeyQrRenderer.matrix(text))
            assertEquals(text, result.text)
            assertEquals("L", result.resultMetadata[ResultMetadataType.ERROR_CORRECTION_LEVEL])
            assertEquals(ContactKeyQrCodec.decode(text), ContactKeyQrCodec.decode(result.text))
        }
    }

    @Test
    fun codesUseAlphanumericModeAtLevelL() {
        val code = Encoder.encode(fullCode, ErrorCorrectionLevel.L)
        assertEquals(Mode.ALPHANUMERIC, code.mode)
        assertTrue(code.version.versionNumber <= 40)
    }

    @Test
    fun codesHaveAQuietZone() {
        val matrix = ContactKeyQrRenderer.matrix(oneKey)
        val zone = ContactKeyQrRenderer.QUIET_ZONE_MODULES
        for (i in 0 until matrix.width) {
            for (j in 0 until zone) {
                assertFalse(matrix[i, j])
                assertFalse(matrix[j, i])
            }
        }
        assertTrue(matrix[zone, zone]) // the corner of a finder pattern
    }

    @Test
    fun bitmapsUseWholePixelsPerModule() {
        val matrix = ContactKeyQrRenderer.matrix(oneKey)
        val bitmap = ContactKeyQrRenderer.bitmap(oneKey, 500)
        assertTrue(bitmap.width >= 500)
        assertEquals(0, bitmap.width % matrix.width)
        assertEquals(bitmap.width, bitmap.height)
        val scale = bitmap.width / matrix.width
        val zone = ContactKeyQrRenderer.QUIET_ZONE_MODULES
        assertEquals(Color.WHITE, bitmap.getPixel(0, 0))
        assertEquals(Color.BLACK, bitmap.getPixel(zone * scale, zone * scale))
        assertEquals(Color.BLACK, bitmap.getPixel(zone * scale + scale - 1, zone * scale + scale - 1))
    }

    private fun read(matrix: BitMatrix): com.google.zxing.Result {
        val scale = 4
        val size = matrix.width * scale
        val pixels = IntArray(size * size) { i -> if (matrix[(i % size) / scale, (i / size) / scale]) 0xff000000.toInt() else -1 }
        val bitmap = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(size, size, pixels)))
        return QRCodeReader().decode(bitmap, mapOf(DecodeHintType.PURE_BARCODE to true))
    }
}
