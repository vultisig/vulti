// "+ Take Photo": the camera inside Vulti (CameraX, the library the QR
// scanner uses). The photo is captured into memory (OnImageCapturedCallback),
// never into a file, the gallery or the system camera app. Scan card and
// Scan ID pass a frame: the preview is dimmed around a card- or
// passport-shaped frame, and the photo is cropped to it (ScanFrame).
package com.vulti.app

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.vulti.engine.tr

/**
 * The preview and a shutter. [onPhoto] gets the camera's JPEG and how far
 * to turn it; [onDenied] runs when the camera permission is refused.
 * [frame] (width / height): a frame of that shape over the preview, with
 * [hint] under it and [top] above it; the photo is cropped to the frame and
 * comes upright (turn 0).
 */
@Composable
fun PhotoCamera(
    owner: LifecycleOwner,
    onPhoto: (ByteArray, Int) -> Unit,
    onDenied: () -> Unit,
    frame: Float? = null,
    hint: String? = null,
    top: @Composable () -> Unit = {},
) {
    val context = LocalContext.current
    if (!cameraAllowed(onDenied)) return
    val capture = remember { ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build() }
    var busy by remember { mutableStateOf(false) }
    var view by remember { mutableStateOf(IntSize.Zero) }
    val scope = rememberCoroutineScope()
    Box(Modifier.fillMaxSize().onSizeChanged { view = it }) {
        CameraPreview(owner, capture)
        if (frame != null && view != IntSize.Zero) FrameOverlay(listOf(ScanFrame.rect(view.width, view.height, frame)), hint, top)
        Button(
            onClick = {
                busy = true
                takePhoto(context, capture, onFailed = { busy = false }) { bytes, rotation ->
                    val f = frame
                    if (f == null) onPhoto(bytes, rotation)
                    else {
                        val w = view.width
                        val h = view.height
                        scope.launch {
                            val box = ScanFrame.rect(w, h, f)
                            val cropped = withContext(Dispatchers.Default) { ScanFrame.crop(bytes, rotation, w, h, box) }
                            if (cropped != null) onPhoto(cropped, 0) else onPhoto(bytes, rotation)
                        }
                    }
                }
            },
            enabled = !busy,
            modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(32.dp),
        ) { Text(tr("Take Photo")) }
    }
}

/** The dimmed preview around [frames] (in the view's pixels), their outlines, [hint] under the last and [top] above. */
@Composable
internal fun FrameOverlay(frames: List<ScanFrame.Box>, hint: String?, top: @Composable () -> Unit) {
    val r = frames.last()
    val density = androidx.compose.ui.platform.LocalDensity.current
    Canvas(Modifier.fillMaxSize()) {
        val radius = CornerRadius(12.dp.toPx())
        val hole = Path().apply {
            fillType = PathFillType.EvenOdd
            addRect(androidx.compose.ui.geometry.Rect(Offset.Zero, size))
            frames.forEach { f -> addRoundRect(androidx.compose.ui.geometry.RoundRect(f.left, f.top, f.right, f.bottom, radius)) }
        }
        drawPath(hole, Color.Black.copy(alpha = 0.55f))
        frames.forEach { f ->
            drawRoundRect(Color.White, Offset(f.left, f.top), Size(f.right - f.left, f.bottom - f.top), radius, style = Stroke(2.dp.toPx()))
        }
    }
    Column(Modifier.fillMaxSize().statusBarsPadding().padding(top = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) { top() }
    if (hint != null) {
        val y = with(density) { r.bottom.toDp() } + 16.dp
        Text(
            hint,
            color = Color.White,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxSize().padding(top = y, start = 24.dp, end = 24.dp),
        )
    }
}

/** The back camera's preview, fitted whole in the view (so the frames map to the photo), bound with [capture]. */
@Composable
internal fun CameraPreview(owner: LifecycleOwner, capture: ImageCapture) {
    AndroidView(
        factory = { ctx ->
            PreviewView(ctx).apply { scaleType = PreviewView.ScaleType.FIT_CENTER }.also { pv ->
                val future = ProcessCameraProvider.getInstance(ctx)
                future.addListener({
                    val p = future.get()
                    val preview = androidx.camera.core.Preview.Builder().build().also { it.setSurfaceProvider(pv.surfaceProvider) }
                    p.unbindAll()
                    p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture)
                    pv.tag = p
                }, ContextCompat.getMainExecutor(ctx))
            }
        },
        modifier = Modifier.fillMaxSize(),
        onRelease = { pv -> (pv.tag as? ProcessCameraProvider)?.unbindAll() },
    )
}

/** A photo into memory: [done] gets the JPEG and how far to turn it; [onFailed] if none was taken. */
internal fun takePhoto(context: android.content.Context, capture: ImageCapture, onFailed: () -> Unit, done: (ByteArray, Int) -> Unit) {
    capture.takePicture(ContextCompat.getMainExecutor(context), object : ImageCapture.OnImageCapturedCallback() {
        override fun onCaptureSuccess(image: ImageProxy) {
            val rotation = image.imageInfo.rotationDegrees
            val bytes = try {
                val buf = image.planes[0].buffer
                ByteArray(buf.remaining()).also { buf.get(it) }
            } finally {
                image.close()
            }
            done(bytes, rotation)
        }

        override fun onError(exception: ImageCaptureException) = onFailed()
    })
}

/** Whether the camera may be used, asking once; [onDenied] when refused. */
@Composable
internal fun cameraAllowed(onDenied: () -> Unit): Boolean {
    val context = LocalContext.current
    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
        if (!it) onDenied()
    }
    LaunchedEffect(Unit) { if (!granted) launcher.launch(Manifest.permission.CAMERA) }
    return granted
}
