/**
 * SPDX-FileCopyrightText: 2025 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.vision.barcode

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.util.Size
import android.view.View
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.common.util.concurrent.ListenableFuture
import com.google.mlkit.vision.barcode.internal.Barcode
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.Result
import com.google.zxing.common.HybridBinarizer
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

@RequiresApi(21)
class QRCodeScannerView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private var cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private lateinit var cameraProviderFuture: ListenableFuture<ProcessCameraProvider>
    private var onQRCodeScanned: ((Barcode?) -> Unit)? = null
    private var onCameraError: ((Exception) -> Unit)? = null
    private var qrOnly: Boolean = false
    private val previewView: PreviewView = PreviewView(context).apply {
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
    }

    init {
        addView(previewView)
        addView(ScanOverlayView(context))
    }

    fun startScanner(onScanned: (Barcode?) -> Unit) = startScanner(onScanned, null, false)

    fun startScanner(onScanned: (Barcode?) -> Unit, onError: ((Exception) -> Unit)?, qrOnly: Boolean = false) {
        this.onQRCodeScanned = onScanned
        this.onCameraError = onError
        this.qrOnly = qrOnly
        startCamera()
    }

    private fun startCamera() {
        cameraProviderFuture = ProcessCameraProvider.getInstance(context)
        cameraProviderFuture.addListener({
            try {
                val cameraProvider = cameraProviderFuture.get()

                val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }

                val resolutionSelector = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            ANALYSIS_TARGET_RESOLUTION,
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                        )
                    )
                    .build()

                val imageAnalyzer = ImageAnalysis.Builder()
                    .setResolutionSelector(resolutionSelector)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .also {
                        it.setAnalyzer(cameraExecutor, QRCodeAnalyzer(qrOnly) { result ->
                            post { onQRCodeScanned?.invoke(result) }
                        })
                    }

                val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA

                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(context as androidx.lifecycle.LifecycleOwner, cameraSelector, preview, imageAnalyzer)
            } catch (e: Exception) {
                e.printStackTrace()
                onCameraError?.invoke(e)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        cameraExecutor.shutdown()
    }

    private companion object {
        val ANALYSIS_TARGET_RESOLUTION = Size(1280, 960)
    }
}

private class ScanOverlayView(context: Context) : View(context) {
    private val cornerLength = 160f
    private val cornerThickness = 10f
    private val paint = Paint().apply {
        isAntiAlias = true
        strokeWidth = cornerThickness
        style = Paint.Style.STROKE
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val frameSize = width.coerceAtMost(height) * 0.6f
        val left = (width - frameSize) / 2f
        val top = (height - frameSize) / 2f
        val right = left + frameSize
        val bottom = top + frameSize
        val frame = RectF(left, top, right, bottom)

        val colors = listOf(0xFF4285F4.toInt(), 0xFFEA4335.toInt(), 0xFFFBBC05.toInt(), 0xFF34A853.toInt())

        paint.color = colors[0]
        canvas.drawLine(frame.left, frame.top, frame.left + cornerLength, frame.top, paint)
        canvas.drawLine(frame.left, frame.top, frame.left, frame.top + cornerLength, paint)

        paint.color = colors[1]
        canvas.drawLine(frame.right, frame.top, frame.right - cornerLength, frame.top, paint)
        canvas.drawLine(frame.right, frame.top, frame.right, frame.top + cornerLength, paint)

        paint.color = colors[2]
        canvas.drawLine(frame.left, frame.bottom, frame.left + cornerLength, frame.bottom, paint)
        canvas.drawLine(frame.left, frame.bottom, frame.left, frame.bottom - cornerLength, paint)

        paint.color = colors[3]
        canvas.drawLine(frame.right, frame.bottom, frame.right - cornerLength, frame.bottom, paint)
        canvas.drawLine(frame.right, frame.bottom, frame.right, frame.bottom - cornerLength, paint)
    }
}

internal fun barcodeReader(qrOnly: Boolean = false): MultiFormatReader = MultiFormatReader().apply {
    val hints = mutableMapOf<DecodeHintType, Any>(DecodeHintType.TRY_HARDER to true)
    if (qrOnly) {
        hints[DecodeHintType.POSSIBLE_FORMATS] = listOf(BarcodeFormat.QR_CODE)
    }
    setHints(hints)
}

/**
 * Copies the luminance (Y) plane into a tightly packed [width] x [height] byte array, honoring [rowStride] padding
 * (including hardware buffers whose final row omits trailing stride padding) and [pixelStride].
 */
internal fun extractYPlaneLuminance(
    buffer: ByteBuffer,
    width: Int,
    height: Int,
    rowStride: Int,
    pixelStride: Int,
): ByteArray {
    require(width > 0 && height > 0) { "Invalid dimensions: ${width}x${height}" }
    require(pixelStride > 0) { "Invalid pixelStride: $pixelStride" }
    val minRowBytes = (width - 1) * pixelStride + 1
    require(rowStride >= minRowBytes) { "rowStride $rowStride smaller than row span $minRowBytes" }

    val dup = buffer.duplicate()
    val basePos = dup.position()
    val requiredBytes = (height - 1) * rowStride + minRowBytes
    require(dup.remaining() >= requiredBytes) {
        "Y plane buffer too small: ${dup.remaining()} < $requiredBytes"
    }

    val out = ByteArray(width * height)
    if (pixelStride == 1 && rowStride == width) {
        dup.get(out)
        return out
    }
    if (pixelStride == 1) {
        for (y in 0 until height) {
            dup.position(basePos + y * rowStride)
            dup.get(out, y * width, width)
        }
        return out
    }
    var dst = 0
    for (y in 0 until height) {
        val rowStart = basePos + y * rowStride
        for (x in 0 until width) {
            out[dst++] = dup.get(rowStart + x * pixelStride)
        }
    }
    return out
}

internal fun decodeBarcodeFromYPlane(
    buffer: ByteBuffer,
    width: Int,
    height: Int,
    rowStride: Int,
    pixelStride: Int,
    reader: MultiFormatReader = barcodeReader(qrOnly = false),
): Result? {
    val bytes = extractYPlaneLuminance(buffer, width, height, rowStride, pixelStride)
    val source = PlanarYUVLuminanceSource(bytes, width, height, 0, 0, width, height, false)
    val binaryBitmap = BinaryBitmap(HybridBinarizer(source))
    return try {
        reader.decodeWithState(binaryBitmap)
    } catch (e: NotFoundException) {
        null
    } finally {
        reader.reset()
    }
}

@RequiresApi(21)
private class QRCodeAnalyzer(
    qrOnly: Boolean,
    private val onQRCodeScanned: (Barcode?) -> Unit,
) : ImageAnalysis.Analyzer {

    private val reader = barcodeReader(qrOnly)

    override fun analyze(image: ImageProxy) {
        try {
            val plane = image.planes[0]
            val result = decodeBarcodeFromYPlane(
                plane.buffer,
                image.width,
                image.height,
                plane.rowStride,
                plane.pixelStride,
                reader,
            )
            onQRCodeScanned(result?.toMlKit())
        } finally {
            image.close()
        }
    }
}
