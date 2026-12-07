/*
 * SPDX-FileCopyrightText: 2023 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.vision.barcode

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.media.Image
import android.os.Build.VERSION.SDK_INT
import android.util.Log
import androidx.annotation.RequiresApi
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.ChecksumException
import com.google.zxing.DecodeHintType
import com.google.zxing.FormatException
import com.google.zxing.LuminanceSource
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.Result
import com.google.zxing.ResultPoint
import com.google.zxing.common.HybridBinarizer
import java.nio.ByteBuffer
import kotlin.math.min
import kotlin.math.sqrt

private const val TAG = "BarcodeDecodeHelper"

class BarcodeDecodeHelper(formats: List<BarcodeFormat>, multi: Boolean = true) {
    private val reader = MultiBarcodeReader(
        mapOf(
            DecodeHintType.TRY_HARDER to true,
            DecodeHintType.ALSO_INVERTED to true,
            DecodeHintType.POSSIBLE_FORMATS to formats
        )
    )

    fun decodeFromSource(source: LuminanceSource): List<Result> {
        return try {
            reader.multiDecode(BinaryBitmap(HybridBinarizer(source))).also {
                if (it.isNotEmpty()) reader.reset()
            }
        } catch (e: NotFoundException) {
            emptyList()
        } catch (e: FormatException) {
            emptyList()
        } catch (e: ChecksumException) {
            emptyList()
        } catch (e: Exception) {
            Log.w(TAG, "Exception with $this: $e")
            emptyList()
        }
    }

    fun decodeFromLuminanceBytes(rawBarcodeData: RawBarcodeData, rotate: Int): List<Result> {
        Log.d(TAG, "decodeFromLuminanceBytes rotate:")
        rawBarcodeData.rotateDetail(rotate)
        return decodeFromSource(
            PlanarYUVLuminanceSource(
                rawBarcodeData.bytes, rawBarcodeData.width, rawBarcodeData.height,
                0, 0, rawBarcodeData.width, rawBarcodeData.height, false
            )
        )
    }

    fun decodeFromLuminanceBytes(buffer: ByteBuffer, width: Int, height: Int, rotate: Int = 0): List<Result> {
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        buffer.rewind()
        val rawBarcodeData = RawBarcodeData(bytes, width, height)
        return decodeFromLuminanceBytes(rawBarcodeData, rotate)
    }

    @RequiresApi(19)
    fun decodeFromImage(image: Image, rotate: Int = 0): List<Result> {
        if (image.format !in SUPPORTED_IMAGE_FORMATS) return emptyList()
        val rawBarcodeData =RawBarcodeData(getYUVBytesFromImage(image), image.width, image.height)
        return decodeFromLuminanceBytes(rawBarcodeData, rotate)
    }

    private fun getYUVBytesFromImage(image: Image): ByteArray {
        val planes = image.planes
        val width = image.width
        val height = image.height
        val yuvBytes = ByteArray(width * height * 3 / 2)
        var offset = 0

        for (i in planes.indices) {
            val buffer = planes[i].buffer
            val rowStride = planes[i].rowStride
            val pixelStride = planes[i].pixelStride
            val planeWidth = if ((i == 0)) width else width / 2
            val planeHeight = if ((i == 0)) height else height / 2

            val planeBytes = ByteArray(buffer.capacity())
            buffer[planeBytes]

            for (row in 0 until planeHeight) {
                for (col in 0 until planeWidth) {
                    yuvBytes[offset++] = planeBytes[row * rowStride + col * pixelStride]
                }
            }
        }
        return yuvBytes
    }

    /**
     * Decodes barcodes in [bitmap]. Bitmaps above [MAX_DECODE_PIXELS] are decoded from a scaled-down
     * copy; result points are always in [bitmap]'s own coordinates.
     */
    fun decodeFromBitmap(bitmap: Bitmap): List<Result> = decodeFromBitmap(bitmap, MAX_DECODE_PIXELS)

    internal fun decodeFromBitmap(bitmap: Bitmap, maxPixels: Int): List<Result> {
        // This runs inside the calling app's process (Google Messages in CYCLON-ANDROID-TX): skip
        // the frame rather than crash the app.
        val (source, pixels) = try {
            val pixels = readBitmapPixels(bitmap, maxPixels) ?: return emptyList()
            RGBLuminanceSource(pixels.width, pixels.height, pixels.argb) to pixels
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "Out of memory reading ${bitmap.width}x${bitmap.height} ${bitmap.config} bitmap", e)
            return emptyList()
        } catch (e: IllegalStateException) {
            // Recycled by its owner while we were reading it.
            Log.w(TAG, "Cannot read pixels of bitmap: $e")
            return emptyList()
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Cannot read pixels of bitmap: $e")
            return emptyList()
        }
        val results = decodeFromSource(source)
        if (!pixels.isScaled) return results
        return results.map { it.withScaledPoints(pixels.scaleX, pixels.scaleY) }
    }

    companion object {
        /**
         * Largest number of pixels decoded from a bitmap (2048 x 2048, about 4.2 MP): a 16 MiB ARGB
         * buffer and a 4 MiB luminance copy at most. Barcodes stay readable at this size, while
         * full-size photos (12 MP or more, possibly 8 bytes per pixel as RGBA_F16) would not fit the
         * heap of the app calling us. A pixel budget rather than a side limit keeps long, thin images
         * such as 1D barcode strips at full resolution.
         */
        const val MAX_DECODE_PIXELS = 2048 * 2048

        @RequiresApi(19)
        val SUPPORTED_IMAGE_FORMATS =
            listOfNotNull(ImageFormat.YUV_420_888, if (SDK_INT >= 23) ImageFormat.YUV_422_888 else null, if (SDK_INT >= 23) ImageFormat.YUV_444_888 else null)
    }
}

/** ARGB pixels read for decoding; [scaleX] and [scaleY] map their coordinates back to the source bitmap. */
internal class BitmapPixels(val argb: IntArray, val width: Int, val height: Int, val scaleX: Float, val scaleY: Float) {
    val isScaled: Boolean get() = scaleX != 1f || scaleY != 1f
}

/**
 * Reads [bitmap]'s pixels as one ARGB int per pixel (`width * height` ints, whatever the bitmap's
 * config and byte size), scaled down to at most [maxPixels] pixels. Returns null for a recycled or
 * empty bitmap. [bitmap] itself is never modified or recycled; temporary copies are.
 */
internal fun readBitmapPixels(bitmap: Bitmap, maxPixels: Int = BarcodeDecodeHelper.MAX_DECODE_PIXELS): BitmapPixels? {
    if (bitmap.isRecycled) {
        Log.w(TAG, "Ignoring recycled bitmap")
        return null
    }
    val width = bitmap.width
    val height = bitmap.height
    if (width <= 0 || height <= 0) return null
    val (targetWidth, targetHeight) = decodeSize(width, height, maxPixels)

    var softwareCopy: Bitmap? = null
    var scaledCopy: Bitmap? = null
    try {
        var source = bitmap
        if (SDK_INT >= 26 && source.config == Bitmap.Config.HARDWARE) {
            // Pixels of hardware bitmaps can't be read directly.
            source = source.copy(Bitmap.Config.ARGB_8888, false) ?: return null
            softwareCopy = source
        }
        if (targetWidth != width || targetHeight != height) {
            val scaled = Bitmap.createScaledBitmap(source, targetWidth, targetHeight, true)
            if (scaled !== source) {
                // Free the full-size copy before allocating the pixel buffer.
                softwareCopy?.recycle()
                softwareCopy = null
                if (scaled !== bitmap) scaledCopy = scaled
            }
            source = scaled
        }
        // getPixels converts every config (RGB_565, RGBA_F16, ...) to ARGB_8888 ints.
        val sourceWidth = source.width
        val sourceHeight = source.height
        val argb = IntArray(sourceWidth * sourceHeight)
        source.getPixels(argb, 0, sourceWidth, 0, 0, sourceWidth, sourceHeight)
        return BitmapPixels(
            argb, sourceWidth, sourceHeight,
            width.toFloat() / sourceWidth, height.toFloat() / sourceHeight
        )
    } finally {
        scaledCopy?.recycle()
        softwareCopy?.recycle()
    }
}

/**
 * Size to decode a [width] x [height] image at: unchanged if it has at most [maxPixels] pixels,
 * otherwise scaled down with its aspect ratio kept so that it has at most [maxPixels].
 */
internal fun decodeSize(width: Int, height: Int, maxPixels: Int): Pair<Int, Int> {
    require(width > 0 && height > 0 && maxPixels > 0)
    if (width.toLong() * height <= maxPixels) return width to height
    val scale = sqrt(maxPixels.toDouble() / (width.toLong() * height))
    val scaledWidth = width * scale
    val scaledHeight = height * scale
    return when {
        // Extreme aspect ratios: keep the short side at one pixel and cut the long side instead.
        scaledWidth < 1 -> 1 to min(height, maxPixels)
        scaledHeight < 1 -> min(width, maxPixels) to 1
        else -> scaledWidth.toInt() to scaledHeight.toInt()
    }
}

/** A copy of this result with its points scaled by [scaleX] and [scaleY]. */
internal fun Result.withScaledPoints(scaleX: Float, scaleY: Float): Result {
    val points = resultPoints ?: return this
    val scaledPoints = arrayOfNulls<ResultPoint>(points.size)
    for (i in points.indices) {
        val point = points[i] ?: continue
        scaledPoints[i] = ResultPoint(point.x * scaleX, point.y * scaleY)
    }
    return Result(text, rawBytes, numBits, scaledPoints, barcodeFormat, timestamp).also {
        it.putAllMetadata(resultMetadata)
    }
}
