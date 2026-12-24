// Scan ID's camera (docs/APP-UI.md "Cards, IDs, Wi-Fi, notes and SSH keys"):
// "ID card" shows two card-shaped frames, Front above Back, each taken with
// the Take in its middle and cropped to its frame (a trash button empties
// it again), then Done; "Passport" shows one
// photo-page frame and a shutter. The photos stay in memory.
package com.vulti.app.ui

import android.graphics.BitmapFactory
import androidx.camera.core.ImageCapture
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.LifecycleOwner
import com.vulti.app.CameraPreview
import com.vulti.app.FrameOverlay
import com.vulti.app.ScanFrame
import com.vulti.app.cameraAllowed
import com.vulti.app.takePhoto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.vulti.engine.tr

/** One side taken: the cropped upright JPEG, and a small copy to show in its frame. */
private class Side(val jpeg: ByteArray, val shown: ImageBitmap?)

internal val ID_HINT: String get() = tr("Line up each side in its frame, then tap Take")
internal val PASSPORT_HINT: String get() = tr("Fit the photo page in the frame")

/**
 * [onCard]: the ID card's front and back (either may be missing), upright and
 * cropped. [onPassport]: the photo page.
 */
@Composable
internal fun IdCamera(
    owner: LifecycleOwner,
    onCard: (front: ByteArray?, back: ByteArray?) -> Unit,
    onPassport: (ByteArray) -> Unit,
    onDenied: () -> Unit,
) {
    val context = LocalContext.current
    if (!cameraAllowed(onDenied)) return
    val capture = remember { ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build() }
    val scope = rememberCoroutineScope()
    var view by remember { mutableStateOf(IntSize.Zero) }
    var passport by remember { mutableStateOf(false) }
    var front by remember { mutableStateOf<Side?>(null) }
    var back by remember { mutableStateOf<Side?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun take(box: (Int, Int) -> ScanFrame.Box, done: (Side) -> Unit) {
        val w = view.width
        val h = view.height
        if (busy || w == 0) return
        busy = true
        takePhoto(context, capture, onFailed = { busy = false }) { bytes, rotation ->
            scope.launch {
                val side = withContext(Dispatchers.Default) {
                    ScanFrame.crop(bytes, rotation, w, h, box(w, h))?.let { jpeg ->
                        val small = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = 4 })
                        Side(jpeg, small?.asImageBitmap())
                    }
                }
                busy = false
                if (side != null) done(side)
            }
        }
    }

    Box(Modifier.fillMaxSize().onSizeChanged { view = it }) {
        CameraPreview(owner, capture)
        if (view == IntSize.Zero) return@Box
        val w = view.width
        val h = view.height
        val frames = if (passport) listOf(ScanFrame.rect(w, h, ScanFrame.PASSPORT)) else listOf(ScanFrame.front(w, h), ScanFrame.back(w, h))
        FrameOverlay(frames, if (passport) PASSPORT_HINT else ID_HINT) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = !passport, onClick = { passport = false }, label = { Text(tr("ID card")) }, colors = overChipColors())
                FilterChip(selected = passport, onClick = { passport = true }, label = { Text(tr("Passport")) }, colors = overChipColors())
            }
        }
        if (!passport) {
            SideInFrame(true, frames[0], front, busy, take = { take(ScanFrame::front) { front = it } }, clear = { front = null })
            SideInFrame(false, frames[1], back, busy, take = { take(ScanFrame::back) { back = it } }, clear = { back = null })
        }
        Box(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(24.dp)) {
            if (passport) {
                Button(onClick = { take({ a, b -> ScanFrame.rect(a, b, ScanFrame.PASSPORT) }) { onPassport(it.jpeg) } }, enabled = !busy) { Text(tr("Take Photo")) }
            } else {
                Button(onClick = { onCard(front?.jpeg, back?.jpeg) }, enabled = !busy && (front != null || back != null)) { Text(tr("Done")) }
            }
        }
    }
}

/**
 * A side's label above its frame; while it is empty, Take in the frame's
 * middle; once taken, its photo in the frame and a trash button at the
 * bottom right that empties it.
 */
@Composable
private fun SideInFrame(isFront: Boolean, f: ScanFrame.Box, side: Side?, busy: Boolean, take: () -> Unit, clear: () -> Unit) {
    val d = LocalDensity.current
    with(d) {
        Text(
            if (isFront) tr("Front") else tr("Back||of a card"),
            color = Color.White,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.offset(f.left.toDp(), f.top.toDp() - 24.dp),
        )
        Box(
            Modifier.offset(f.left.toDp(), f.top.toDp()).size((f.right - f.left).toDp(), (f.bottom - f.top).toDp()),
            contentAlignment = Alignment.Center,
        ) {
            if (side == null) {
                FilledTonalButton(onClick = take, enabled = !busy, modifier = Modifier.semantics { contentDescription = if (isFront) tr("Take front") else tr("Take back") }) {
                    if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text(tr("Take"))
                }
            } else {
                side.shown?.let {
                    Image(it, contentDescription = if (isFront) tr("Front of the ID") else tr("Back of the ID"), contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(12.dp)))
                }
                IconButton(onClick = clear, modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp)) {
                    Box(Modifier.size(36.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.6f)), contentAlignment = Alignment.Center) {
                        Icon(Icons.Delete, contentDescription = if (isFront) tr("Remove front") else tr("Remove back"), tint = Color.White, modifier = Modifier.size(20.dp))
                    }
                }
            }
        }
    }
}

@Composable
internal fun overChipColors() = FilterChipDefaults.filterChipColors(
    containerColor = Color.Black.copy(alpha = 0.4f),
    labelColor = Color.White,
    selectedContainerColor = Color.White,
    selectedLabelColor = Color.Black,
)
