// CameraX preview + ZXing core decoding (no Google Play services / ML Kit).
package com.vulti.app

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import android.widget.Toast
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
import com.vulti.engine.tr

class QrScanner(
    private val context: Context,
    private val owner: LifecycleOwner,
    private val preview: PreviewView,
    /** Which decoded codes to accept. Default: a Vulti code, bare or under its vulti.org link. */
    private val accept: (String) -> Boolean = { it.startsWith("VULTI") || uniffi.vulti_ffi.codeFromLink(it) != null },
    /** Called once, on the main thread, with the first accepted code. */
    private val onCode: (String) -> Unit,
) {
    private val analysisThread = Executors.newSingleThreadExecutor()
    private val delivered = AtomicBoolean(false)
    private val passkeyNoted = AtomicBoolean(false)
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

    /**
     * Hands a passkey sign-in code to the system, as the camera app does when
     * it reads one: Google Play services runs the Bluetooth sign-in and offers
     * the passkey. With nothing to take it, the camera app opens instead, to
     * scan it there.
     */
    private fun handOffPasskey(code: String) {
        val view = Intent(Intent.ACTION_VIEW, Uri.parse(code)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(view)
            return
        } catch (_: ActivityNotFoundException) {
        }
        try {
            context.startActivity(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            Toast.makeText(context, PASSKEY_NOTE, Toast.LENGTH_LONG).show()
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, PASSKEY_NOTE, Toast.LENGTH_LONG).show()
        }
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
            if (text != null && text.uppercase().startsWith("FIDO:/")) {
                // A browser's passkey sign-in code: once, straight to the system.
                if (passkeyNoted.compareAndSet(false, true)) {
                    ContextCompat.getMainExecutor(context).execute { handOffPasskey(text.trim()) }
                }
                return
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

private val PASSKEY_NOTE: String get() = tr("That's a passkey sign-in code: scan it here, in the camera app.")
