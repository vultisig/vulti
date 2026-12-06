// CameraX preview + ZXing core decoding (no Google Play services / ML Kit).
package com.vulti.app

import android.content.Context
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class QrScanner(
    private val context: Context,
    private val owner: LifecycleOwner,
    private val preview: PreviewView,
    /** Which decoded codes to accept. Default: a Vulti pairing QR. */
    private val accept: (String) -> Boolean = { it.startsWith("VULTI") },
    /** Called once, on the main thread, with the first accepted code. */
    private val onCode: (String) -> Unit,
) {
    private val analysisThread = Executors.newSingleThreadExecutor()
    private val delivered = AtomicBoolean(false)
    private var provider: ProcessCameraProvider? = null
    private val reader = MultiFormatReader().apply {
        setHints(mapOf(
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
            DecodeHintType.TRY_HARDER to true,
        ))
    }

    fun start() {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (delivered.get()) return@addListener
            val p = future.get()
            provider = p
            val previewUse = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(analysisThread) { image -> analyze(image) }
            p.unbindAll()
            p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, previewUse, analysis)
        }, ContextCompat.getMainExecutor(context))
    }

    fun stop() {
        delivered.set(true)
        provider?.unbindAll()
        analysisThread.shutdown()
    }

    private fun analyze(image: ImageProxy) {
        try {
            if (delivered.get()) return
            // Plane 0 of YUV_420_888 is the luminance; QR decoding is rotation-invariant.
            val plane = image.planes[0]
            val buffer = plane.buffer
            val stride = plane.rowStride
            val data = ByteArray(stride * image.height)
            buffer.get(data, 0, minOf(buffer.remaining(), data.size))
            val source = PlanarYUVLuminanceSource(data, stride, image.height, 0, 0, image.width, image.height, false)
            val text = try {
                reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
            } catch (e: NotFoundException) {
                null
            } finally {
                reader.reset()
            }
            if (text != null && accept(text) && delivered.compareAndSet(false, true)) {
                ContextCompat.getMainExecutor(context).execute {
                    preview.performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM)
                    onCode(text)
                }
            }
        } catch (_: Exception) {
        } finally {
            image.close()
        }
    }
}
