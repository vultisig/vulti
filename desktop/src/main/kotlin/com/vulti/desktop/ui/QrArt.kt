// A Vulti code drawn to be looked at (as on Apple, Common.swift QRImage):
// round dots, rounded corner squares and Vulti's shield in the middle, dark
// on a white card in both themes. Error correction Q leaves room for the
// shield. A code saved as a picture stays plain (QrCodes.image).
package com.vulti.desktop.ui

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
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.vulti.desktop.core.QrCodes
import com.vulti.desktop.core.QrMatrix
import kotlin.math.abs
import com.vulti.engine.tr

/** The dark of a drawn code: a warm near-black. */
val QrInk = Color(0xFF1F1810)

/** The card around a code: white, rounded, a thin gold edge and a soft shadow; at most [side] (360 dp). */
@Composable
fun QrCard(text: String, side: Dp = 360.dp) {
    val m = remember(text) { try { QrCodes.matrix(text, ErrorCorrectionLevel.Q) } catch (e: Exception) { null } }
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val s = minOf(maxWidth, maxHeight, side)
        val card = RoundedCornerShape(20.dp)
        Box(
            Modifier.size(s).shadow(14.dp, card, ambientColor = Color.Black.copy(alpha = 0.12f), spotColor = Color.Black.copy(alpha = 0.12f))
                .background(Color.White, card).border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f), card)
                .padding(18.dp).semantics { contentDescription = tr("Vulti code") },
        ) {
            if (m != null) QrArt(m, Modifier.fillMaxSize())
        }
    }
}

/** The modules, then the shield on a white rounded square in the middle (20% of the side). */
@Composable
fun QrArt(m: QrMatrix, modifier: Modifier = Modifier) {
    BoxWithConstraints(modifier.aspectRatio(1f), contentAlignment = Alignment.Center) {
        val side = minOf(maxWidth, maxHeight)
        Canvas(Modifier.size(side)) { drawQr(m, size.minDimension) }
        Box(Modifier.size(side * 0.2f).background(Color.White, RoundedCornerShape(side * 0.04f)).padding(side * 0.02f)) {
            VultiMark(Modifier.fillMaxSize(), paper = Color.White)
        }
    }
}

/** In one of the three 7x7 corner squares. */
private fun QrMatrix.inFinder(x: Int, y: Int): Boolean =
    (x < 7 && y < 7) || (x >= size - 7 && y < 7) || (x < 7 && y >= size - 7)

/** Under the shield in the middle: left light, so it reads as a gap. */
private fun QrMatrix.inMiddle(x: Int, y: Int): Boolean {
    val half = size * 0.11
    val c = size / 2.0
    return abs(x + 0.5 - c) < half && abs(y + 0.5 - c) < half
}

/** [m] in a [side] square: touching slightly rounded squares (round dots read badly on a webcam), the corner squares as a rounded ring and centre. */
fun DrawScope.drawQr(m: QrMatrix, side: Float) {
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
