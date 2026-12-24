// The drawn Vulti code (QrArt.kt: round dots, rounded corner squares, the
// middle left for the shield) still reads: drawn offscreen as the card
// shows it, with the middle covered by a dark square (the worst case for
// the shield), and decoded with ZXing.
package com.vulti.desktop.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.vulti.desktop.core.QrCodes
import kotlin.test.Test
import kotlin.test.assertEquals

class QrArtTest {
    /** [text] drawn as the 360 dp card at 2x: 36 px of white around a 648 px code, a dark square over the middle 20%. */
    private fun drawn(text: String): java.awt.image.BufferedImage {
        val m = QrCodes.matrix(text, ErrorCorrectionLevel.Q)
        val card = 720
        val pad = 36f
        val side = card - 2 * pad
        val bmp = ImageBitmap(card, card)
        CanvasDrawScope().draw(Density(2f), LayoutDirection.Ltr, androidx.compose.ui.graphics.Canvas(bmp), Size(card.toFloat(), card.toFloat())) {
            drawRect(Color.White)
            translate(pad, pad) {
                drawQr(m, side)
                val logo = side * 0.2f
                drawRect(QrInk, Offset((side - logo) / 2, (side - logo) / 2), Size(logo, logo))
            }
        }
        return bmp.toAwtImage()
    }

    /** A made-up payload of [n] characters, like a code's: "VULTI1:" and upper-case hex. */
    private fun payload(n: Int): String {
        val hex = "0123456789ABCDEF"
        var x = 12345L
        return "VULTI1:" + (0 until n - 7).map { x = x * 6364136223846793005L + 1442695040888963407L; hex[((x ushr 33) and 15).toInt()] }.joinToString("")
    }

    @Test fun drawnCodesStillRead() {
        for (n in listOf(40, 120, 300, 600)) {
            val text = payload(n)
            assertEquals(n, text.length)
            // Drawn under the vulti.org link, so a phone's Camera app opens Vulti.
            assertEquals("https://vulti.org/c#$text", QrCodes.decode(drawn(text)), "$n characters")
        }
    }

    @Test fun theLinkCostsLittleRoom() {
        // QR_COMPACT keeps the hex after the link alphanumeric: a 300-character
        // code grows by at most one version (4 modules) for the link's 20 characters.
        val text = payload(300)
        val bare = com.google.zxing.qrcode.QRCodeWriter().encode(text, com.google.zxing.BarcodeFormat.QR_CODE, 0, 0,
            mapOf(com.google.zxing.EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.Q,
                com.google.zxing.EncodeHintType.MARGIN to 0)).width
        val linked = QrCodes.matrix(text, ErrorCorrectionLevel.Q).size
        kotlin.test.assertTrue(linked <= bare + 4, "linked $linked, bare $bare")
    }

    @Test fun otherTextIsDrawnAsItIs() {
        assertEquals("VULTIK1:00FF", QrCodes.decode(drawn("VULTIK1:00FF")))
    }
}
