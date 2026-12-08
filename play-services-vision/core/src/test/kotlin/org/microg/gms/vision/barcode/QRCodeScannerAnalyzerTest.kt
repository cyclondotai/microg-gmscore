/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.vision.barcode

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer

class QRCodeScannerAnalyzerTest {

    /**
     * A 2,003-character alphanumeric payload matching the exact size, character set, and L error-correction density
     * of a full 10-key ContactKeys verification QR code (1,284 binary payload bytes + 1 marker byte -> 1,989 base-36
     * characters + `CONTACTKEYS://` prefix = 2,003 chars, QR Version 27 = 125x125 modules, 133x133 with 4-module
     * quiet zone).
     */
    private val tenKeyPayload: String = buildString(2003) {
        append("CONTACTKEYS://")
        val alphabet = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"
        var state = 0x12345678
        while (length < 2003) {
            state = state * 1664525 + 1013904223
            append(alphabet[(state ushr 16) % alphabet.length])
        }
    }

    /** Renders [text] centered inside a [width] x [height] Y plane with optional [rowStride] padding and [pixelStride]. */
    private fun renderQrToYPlane(
        text: String,
        width: Int,
        height: Int,
        rowStride: Int = width,
        pixelStride: Int = 1,
        omitLastRowPadding: Boolean = false,
        moduleSize: Int = 4,
    ): ByteBuffer {
        val hints = mapOf(
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L,
            EncodeHintType.MARGIN to 4,
        )
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, hints)
        val qrWidth = matrix.width * moduleSize
        val qrHeight = matrix.height * moduleSize
        require(qrWidth <= width && qrHeight <= height) {
            "QR ${qrWidth}x${qrHeight} does not fit inside ${width}x${height}"
        }
        val left = (width - qrWidth) / 2
        val top = (height - qrHeight) / 2

        val lastRowBytes = (width - 1) * pixelStride + 1
        val totalBytes = if (omitLastRowPadding) {
            (height - 1) * rowStride + lastRowBytes
        } else {
            height * rowStride
        }
        // Fill unused stride padding with non-uniform sentinel bytes to ensure any stride bug corrupts decoding.
        val bytes = ByteArray(totalBytes) { i -> ((i * 73) and 0xFF).toByte() }
        for (y in 0 until height) {
            val rowOffset = y * rowStride
            val qrY = y - top
            val my = if (qrY in 0 until qrHeight) qrY / moduleSize else -1
            for (x in 0 until width) {
                val qrX = x - left
                val dark = my >= 0 && qrX in 0 until qrWidth && matrix[qrX / moduleSize, my]
                bytes[rowOffset + x * pixelStride] = if (dark) 0x10.toByte() else 0xF0.toByte()
            }
        }
        return ByteBuffer.wrap(bytes)
    }

    @Test
    fun decodesDenseTenKeyQrAt1280x960TightlyPacked() {
        val width = 1280
        val height = 960
        // 133 modules (Version 27 + 4-module quiet zone) * 4 px/module = 532x532 px (~55% of 960px frame height).
        val buffer = renderQrToYPlane(tenKeyPayload, width, height, rowStride = width, pixelStride = 1, moduleSize = 4)
        val result = decodeQrFromYPlane(buffer, width, height, rowStride = width, pixelStride = 1)
        assertNotNull("10-key dense QR must decode at 1280x960", result)
        assertEquals(tenKeyPayload, result!!.text)
    }

    @Test
    fun decodesDenseTenKeyQrWithPaddedRowStrideAndShortLastRow() {
        val width = 1280
        val height = 960
        val rowStride = width + 64
        val buffer = renderQrToYPlane(
            tenKeyPayload,
            width,
            height,
            rowStride = rowStride,
            pixelStride = 1,
            omitLastRowPadding = true,
            moduleSize = 4,
        )
        val result = decodeQrFromYPlane(buffer, width, height, rowStride = rowStride, pixelStride = 1)
        assertNotNull("10-key dense QR must decode with padded rowStride and short last row", result)
        assertEquals(tenKeyPayload, result!!.text)
    }

    @Test
    fun extractsInterleavedPixelStrideAndDecodesQr() {
        val width = 640
        val height = 480
        val pixelStride = 2
        val rowStride = width * pixelStride + 32
        val payload = "CONTACTKEYS://0123456789ABCDEF"
        val buffer = renderQrToYPlane(
            payload,
            width,
            height,
            rowStride = rowStride,
            pixelStride = pixelStride,
            omitLastRowPadding = true,
            moduleSize = 6,
        )
        val result = decodeQrFromYPlane(buffer, width, height, rowStride = rowStride, pixelStride = pixelStride)
        assertNotNull(result)
        assertEquals(payload, result!!.text)
    }

    @Test
    fun extractYPlaneLuminanceDoesNotMutateBufferPosition() {
        val data = byteArrayOf(
            1, 2, 3, 99, 99,
            4, 5, 6, 99, 99,
            7, 8, 9,
        )
        val buffer = ByteBuffer.wrap(data)
        buffer.position(0)
        val extracted = extractYPlaneLuminance(buffer, width = 3, height = 3, rowStride = 5, pixelStride = 1)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9), extracted)
        assertEquals(0, buffer.position())
    }

    @Test
    fun readerSurvivesEmptyFrameAndDecodesFollowingDenseQr() {
        val reader = qrCodeReader()
        val blank = ByteBuffer.wrap(ByteArray(320 * 240) { 0xF0.toByte() })
        assertNull(decodeQrFromYPlane(blank, 320, 240, 320, 1, reader))

        val dense = renderQrToYPlane(tenKeyPayload, 1280, 960, rowStride = 1344, pixelStride = 1, omitLastRowPadding = true, moduleSize = 4)
        val result = decodeQrFromYPlane(dense, 1280, 960, 1344, 1, reader)
        assertNotNull(result)
        assertEquals(tenKeyPayload, result!!.text)
    }
}
