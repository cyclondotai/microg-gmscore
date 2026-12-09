/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.contactkeys

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/** Draws verification codes as QR codes at error correction level L, as Key Verifier does, with a quiet zone. */
internal object ContactKeyQrRenderer {
    const val QUIET_ZONE_MODULES = 4

    /** One bit per module, quiet zone included. */
    fun matrix(text: String): BitMatrix = QRCodeWriter().encode(
        text, BarcodeFormat.QR_CODE, 0, 0,
        mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L, EncodeHintType.MARGIN to QUIET_ZONE_MODULES),
    )

    /** A black on white bitmap of at least [minSizePx] pixels a side, every module the same whole number of pixels. */
    fun bitmap(text: String, minSizePx: Int): Bitmap {
        val matrix = matrix(text)
        val scale = maxOf(1, (minSizePx + matrix.width - 1) / matrix.width)
        val size = matrix.width * scale
        val pixels = IntArray(size * size)
        for (y in 0 until size) {
            val row = y * size
            for (x in 0 until size) {
                pixels[row + x] = if (matrix[x / scale, y / scale]) Color.BLACK else Color.WHITE
            }
        }
        return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
    }
}
