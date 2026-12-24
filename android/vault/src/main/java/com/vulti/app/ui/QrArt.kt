// A Vulti code drawn to be looked at (as on Apple, Common.swift QRImage):
// round dots, rounded corner squares and Vulti's shield in the middle, dark
// on a white card in both themes. Error correction Q leaves room for the
// shield. A code saved as a picture stays plain (qrBitmap).
package com.vulti.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlin.math.abs
import com.vulti.engine.tr

/** The dark of a drawn code: a warm near-black. */
internal val QrInk = Color(0xFF1F1810)

/** A QR code's modules, [size] x [size], no quiet zone; error correction Q. */
internal class QrModules(text: String) {
    // A Vulti code is drawn under its vulti.org link, so the phone's Camera
    // app opens Vulti with it; QR_COMPACT keeps the hex after the link in
    // the dense alphanumeric mode.
    private val bits = QRCodeWriter().encode(uniffi.vulti_ffi.qrLink(text), BarcodeFormat.QR_CODE, 0, 0,
        mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.Q, EncodeHintType.MARGIN to 0,
            EncodeHintType.CHARACTER_SET to "UTF-8", EncodeHintType.QR_COMPACT to true))
    val size: Int = bits.width
    operator fun get(x: Int, y: Int): Boolean = bits[x, y]

    /** In one of the three 7x7 corner squares. */
    fun inFinder(x: Int, y: Int): Boolean = (x < 7 && y < 7) || (x >= size - 7 && y < 7) || (x < 7 && y >= size - 7)

    /** Under the shield in the middle: left light, so it reads as a gap. */
    fun inMiddle(x: Int, y: Int): Boolean {
        val half = size * 0.11
        val c = size / 2.0
        return abs(x + 0.5 - c) < half && abs(y + 0.5 - c) < half
    }
}

/** Large and centred: the code on a white rounded card with a thin gold edge and a soft shadow, at most [max]. */
@Composable
internal fun QrCard(text: String, max: Dp = 360.dp) {
    val m = remember(text) { try { QrModules(text) } catch (e: Exception) { null } }
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val side = minOf(maxWidth, maxHeight, max)
        val card = RoundedCornerShape(20.dp)
        Box(
            Modifier.size(side).shadow(14.dp, card, ambientColor = Color.Black.copy(alpha = 0.12f), spotColor = Color.Black.copy(alpha = 0.12f))
                .background(Color.White, card).border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f), card)
                .padding(18.dp).semantics { contentDescription = tr("Vulti code") },
        ) {
            if (m != null) QrArt(m, Modifier.fillMaxSize())
        }
    }
}

/** The modules, then the shield on a white rounded square in the middle (20% of the side). */
@Composable
private fun QrArt(m: QrModules, modifier: Modifier = Modifier) {
    BoxWithConstraints(modifier.aspectRatio(1f), contentAlignment = Alignment.Center) {
        val side = minOf(maxWidth, maxHeight)
        Canvas(Modifier.size(side)) { drawQr(m, size.minDimension) }
        Box(Modifier.size(side * 0.2f).background(Color.White, RoundedCornerShape(side * 0.04f)).padding(side * 0.02f)) {
            VultiMark(Modifier.fillMaxSize(), paper = Color.White)
        }
    }
}

/** [m] in a [side] square: touching slightly rounded squares (round dots read badly on a webcam), the corner squares as a rounded ring and centre. */
private fun DrawScope.drawQr(m: QrModules, side: Float) {
    val n = m.size
    val u = side / n
    val corner = CornerRadius(u * 0.3f)
    for (y in 0 until n) for (x in 0 until n) {
        if (!m[x, y] || m.inFinder(x, y) || m.inMiddle(x, y)) continue
        drawRoundRect(QrInk, Offset(x * u, y * u), Size(u, u), corner)
    }
    for ((fx, fy) in listOf(0 to 0, n - 7 to 0, 0 to n - 7)) {
        val outer = Rect(Offset(fx * u, fy * u), Size(7 * u, 7 * u))
        val ring = Path().apply {
            fillType = PathFillType.EvenOdd
            addRoundRect(RoundRect(outer, CornerRadius(u * 2)))
            addRoundRect(RoundRect(outer.deflate(u), CornerRadius(u * 1.3f)))
        }
        drawPath(ring, QrInk)
        val centre = outer.deflate(2 * u)
        drawRoundRect(QrInk, centre.topLeft, centre.size, CornerRadius(u))
    }
}
