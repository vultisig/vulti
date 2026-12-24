// "Scan card" and "Scan ID" in the card and ID forms (docs/APP-UI.md "Cards,
// IDs, Wi-Fi, notes and SSH keys"): Vulti's own camera (PhotoCamera, as "+,
// Take Photo"; the photo stays in memory) with a card- or passport-shaped
// frame the photo is cropped to (ScanFrame), and reading on the device: a card's
// text with PaddleOCR (CardOcr: the bundled models; no network), an
// ID's licence barcode with ZXing or its machine-readable lines (IdScan). The
// values read go into the form for the user to check; the CVV is never read.
// The photo is kept on the form (ScanPhoto) until Save or Cancel.
package com.vulti.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.IconButton
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.vulti.app.CardOcr
import com.vulti.app.CardScan
import com.vulti.app.IdScan
import com.vulti.app.PhotoCamera
import com.vulti.app.ScanFrame
import com.vulti.app.thumbnail
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.vulti.engine.tr

/** Material "PhotoCamera". */
private val CameraIcon: ImageVector =
    ImageVector.Builder(name = "Camera", defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
        .addPath(addPathNodes("M12,12m-3.2,0a3.2,3.2 0,1 1,6.4 0a3.2,3.2 0,1 1,-6.4 0"), fill = SolidColor(Color.Black))
        .addPath(addPathNodes("M9,2L7.17,4H4c-1.1,0 -2,0.9 -2,2v12c0,1.1 0.9,2 2,2h16c1.1,0 2,-0.9 2,-2V6c0,-1.1 -0.9,-2 -2,-2h-3.17L15,2H9zM12,17c-2.76,0 -5,-2.24 -5,-5s2.24,-5 5,-5 5,2.24 5,5 -2.24,5 -5,5z"), fill = SolidColor(Color.Black))
        .build()

internal val SCAN_CHECK: String get() = tr("Check the details, then add the CVV")
internal val SCAN_FAILED: String get() = tr("Couldn't read the card. Type it in instead.")
internal val SCAN_ID_CHECK: String get() = tr("Check the details")
internal val SCAN_ID_FAILED: String get() = tr("Couldn't read the ID. Type it in instead.")

/** What a scan read: the fields to put in the form, and whether to reveal the card number. */
/** [title]: the name the core gives a scanned ID ("AJ Passport AUS"), for an empty Name. */
internal class ScanFound(val fields: Map<String, String>, val revealNumber: Boolean, val title: String = "")

/** Scan card / Scan ID in one form: the camera up, reading, and the line after. */
internal class ScanCardState(private val scope: CoroutineScope, private val context: android.content.Context, private val kind: String) {
    var scanning by mutableStateOf(false)
    var reading by mutableStateOf(false)
    var note by mutableStateOf<String?>(null)
    val isId get() = kind == "identity"
    val label get() = if (isId) tr("Scan ID") else tr("Scan card")

    /**
     * Scan ID: the sides taken (a passport's photo page as [front]), upright,
     * read on the device; then [onFound] with what was found and [onPhoto]
     * with each photo, front first.
     */
    fun readId(front: ByteArray?, back: ByteArray?, passport: Boolean, onFound: (ScanFound) -> Unit, onPhoto: (ScanPhoto) -> Unit) {
        scanning = false
        reading = true
        scope.launch {
            val found = withContext(Dispatchers.Default) {
                IdScan.read(context, front, back, passport)?.let { item ->
                    ScanFound(item.fields.filterValues { it.isNotEmpty() }, false, item.title)
                }
            }
            reading = false
            note = if (found == null || found.fields.isEmpty()) SCAN_ID_FAILED else SCAN_ID_CHECK
            if (found != null && found.fields.isNotEmpty()) onFound(found)
            listOfNotNull(front, back).forEach { onPhoto(ScanPhoto(it, 0)) }
        }
    }

    /** The card photo's text, read on the device, then [onFound] with what was found and [onPhoto] with the photo. */
    fun read(jpeg: ByteArray, rotation: Int, onFound: (ScanFound) -> Unit, onPhoto: (ScanPhoto) -> Unit) {
        scanning = false
        reading = true
        scope.launch {
            val found = withContext(Dispatchers.Default) {
                CardScan.read(CardOcr.lines(context, jpeg, rotation)).takeIf { !it.isEmpty }?.let { ScanFound(it.fields, it.number != null) }
            }
            reading = false
            note = if (found == null || found.fields.isEmpty()) SCAN_FAILED else SCAN_CHECK
            if (found != null && found.fields.isNotEmpty()) onFound(found)
            onPhoto(ScanPhoto(jpeg, rotation))
        }
    }
}

@Composable
internal fun rememberScanCard(key: Any, kind: String): ScanCardState {
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    return remember(key) { ScanCardState(scope, context, kind) }
}

/** The button at the top of the card or ID form, and the line under it after a scan. */
@Composable
internal fun ScanCardButton(s: ScanCardState) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedButton(onClick = { s.note = null; s.scanning = true }, enabled = !s.reading, modifier = Modifier.fillMaxWidth()) {
            if (s.reading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            else Icon(CameraIcon, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(s.label)
        }
        s.note?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The camera in place of the form; Back (or Close) returns to it. */
@Composable
internal fun ScanCardCamera(s: ScanCardState, onFound: (ScanFound) -> Unit, onPhoto: (ScanPhoto) -> Unit) {
    BackHandler { s.scanning = false }
    val denied = { s.scanning = false; s.note = if (s.isId) SCAN_ID_FAILED else SCAN_FAILED }
    if (s.isId) IdCamera(
        LocalLifecycleOwner.current,
        onCard = { front, back -> s.readId(front, back, passport = false, onFound, onPhoto) },
        onPassport = { page -> s.readId(page, null, passport = true, onFound, onPhoto) },
        onDenied = denied,
    )
    else PhotoCamera(
        LocalLifecycleOwner.current,
        onPhoto = { jpeg, rotation -> s.read(jpeg, rotation, onFound, onPhoto) },
        onDenied = denied,
        frame = ScanFrame.CARD,
        hint = tr("Fit the card in the frame"),
    )
}

/** One photo in a Photos row: a kept photo entry ([id]) or one taken on the form, not saved yet ([pending]). */
internal class PhotoTile(val id: String?, val pending: ScanPhoto?)

/**
 * A card's or ID's Photos: a row of thumbnails, each opening the photo
 * ([onOpen], kept ones only) or, on the form, with a remove button ([onRemove]).
 */
@Composable
internal fun PhotosRow(tiles: List<PhotoTile>, a: Actions, onOpen: ((String) -> Unit)?, onRemove: ((PhotoTile) -> Unit)?) {
    if (tiles.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("Photos"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            tiles.forEach { t -> key(t.id ?: t.pending) { PhotoThumb(t, a, onOpen, onRemove) } }
        }
    }
}

private const val THUMB_DP = 88

@Composable
private fun PhotoThumb(t: PhotoTile, a: Actions, onOpen: ((String) -> Unit)?, onRemove: ((PhotoTile) -> Unit)?) {
    val px = with(LocalDensity.current) { THUMB_DP.dp.roundToPx() }
    val image by produceState<ImageBitmap?>(null, t.id, t.pending) {
        value = withContext(Dispatchers.IO) {
            val p = t.pending
            (if (p != null) thumbnail(p.jpeg, px, p.rotation) else t.id?.let { a.photoThumb(it, px) })?.asImageBitmap()
        }
    }
    Box(Modifier.size(THUMB_DP.dp)) {
        val open = t.id?.let { id -> onOpen?.let { { it(id) } } }
        Box(
            Modifier.fillMaxSize().clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant)
                .then(if (open != null) Modifier.clickable(onClickLabel = tr("Open"), onClick = open) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            image?.let { Image(it, contentDescription = tr("Photo"), Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                ?: Icon(CameraIcon, contentDescription = tr("Photo"), tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(24.dp))
        }
        if (onRemove != null) {
            IconButton(onClick = { onRemove(t) }, modifier = Modifier.align(Alignment.TopEnd).size(32.dp)) {
                Box(Modifier.size(22.dp).clip(CircleShape).background(MaterialTheme.colorScheme.inverseSurface), contentAlignment = Alignment.Center) {
                    Icon(Icons.Close, contentDescription = tr("Remove photo"), tint = MaterialTheme.colorScheme.inverseOnSurface, modifier = Modifier.size(14.dp))
                }
            }
        }
    }
}

/**
 * A card's or ID's kept photos full screen: swipe between them in order,
 * starting at [start]; pinch (or double-tap) to zoom; "Front · 1 of 2"; X or
 * Back closes it. Each photo is decrypted into memory only (as its thumbnail)
 * and dropped with the page. The dialog keeps the screen's FLAG_SECURE.
 */
@Composable
internal fun PhotoGallery(ids: List<String>, start: Int, a: Actions, onClose: () -> Unit) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val pager = rememberPagerState(initialPage = start) { ids.size }
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            HorizontalPager(pager, Modifier.fillMaxSize(), key = { ids[it] }) { i ->
                GalleryPage(ids[i], a, current = pager.currentPage == i)
            }
            IconButton(onClick = onClose, modifier = Modifier.align(Alignment.TopStart).safeDrawingPadding().padding(4.dp)) {
                Icon(Icons.Close, contentDescription = tr("Close"), tint = Color.White)
            }
            val side = if (ids.size == 2) (if (pager.currentPage == 0) tr("Front") else tr("Back||of a card")) + " · " else ""
            if (ids.size > 1) Text(side + tr("{0} of {1}", pager.currentPage + 1, ids.size), color = Color.White,
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.align(Alignment.TopCenter).safeDrawingPadding().padding(top = 16.dp))
        }
    }
}

/** Largest side a gallery photo is decoded at, as a multiple of the screen's longest side, and at most. */
private const val GALLERY_SCALE = 1.5f
private const val GALLERY_MAX_PX = 3000
private const val MAX_ZOOM = 5f

/** One photo in the gallery: loading, the photo (zoomable), or "Not on this device yet". */
@Composable
private fun GalleryPage(id: String, a: Actions, current: Boolean) {
    val window = LocalWindowInfo.current.containerSize
    val px = (maxOf(window.width, window.height) * GALLERY_SCALE).toInt().coerceIn(1, GALLERY_MAX_PX)
    // null while loading; then the photo, or null inside when it is not on this device.
    val loaded by produceState<Array<ImageBitmap?>?>(null, id) {
        value = arrayOf(withContext(Dispatchers.IO) { a.photoThumb(id, px)?.asImageBitmap() })
    }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    LaunchedEffect(current) { if (!current) { scale = 1f; offset = Offset.Zero } }
    Box(Modifier.fillMaxSize().clipToBounds(), contentAlignment = Alignment.Center) {
        val l = loaded
        val image = l?.get(0)
        when {
            l == null -> CircularProgressIndicator(color = Color.White)
            image == null -> Text(tr("Not on this device yet"), color = Color.White, style = MaterialTheme.typography.bodyLarge)
            else -> Image(image, contentDescription = tr("Photo"), contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize()
                    .pointerInput(Unit) {
                        detectTapGestures(onDoubleTap = { if (scale > 1f) { scale = 1f; offset = Offset.Zero } else scale = 2.5f })
                    }
                    .pointerInput(Unit) {
                        // Two fingers zoom; one finger pans only when zoomed in, so swiping still turns the page.
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            do {
                                val event = awaitPointerEvent()
                                if (event.changes.size > 1 || scale > 1f) {
                                    scale = (scale * event.calculateZoom()).coerceIn(1f, MAX_ZOOM)
                                    val maxX = size.width * (scale - 1) / 2
                                    val maxY = size.height * (scale - 1) / 2
                                    val o = offset + event.calculatePan()
                                    offset = if (scale == 1f) Offset.Zero else Offset(o.x.coerceIn(-maxX, maxX), o.y.coerceIn(-maxY, maxY))
                                    event.changes.forEach { if (it.positionChanged()) it.consume() }
                                }
                            } while (event.changes.any { it.pressed })
                        }
                    }
                    .graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y })
        }
    }
}
