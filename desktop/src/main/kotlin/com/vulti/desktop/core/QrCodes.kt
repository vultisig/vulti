// QR codes with ZXing: the modules of a code to draw (setup, unlock, rename,
// Add device), and reading a code from a camera frame, a picture or the
// clipboard (Scan).
package com.vulti.desktop.core

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.NotFoundException
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

/** A QR code's modules, [size] × [size], quiet zone not included. */
class QrMatrix(val size: Int, private val bits: BooleanArray) {
    operator fun get(x: Int, y: Int): Boolean = bits[y * size + x]
}

object QrCodes {
    /**
     * The modules for [text]. Vulti codes are upper-case hex after "VULTI1:"
     * plus the vault name, so ZXing picks the densest mode that fits; level M
     * keeps them readable from a screen. A code drawn to be looked at (QrCard)
     * uses Q, which leaves room for the shield in its middle.
     */
    fun matrix(text: String, level: ErrorCorrectionLevel = ErrorCorrectionLevel.M): QrMatrix {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0,
            mapOf(EncodeHintType.ERROR_CORRECTION to level, EncodeHintType.MARGIN to 0,
                EncodeHintType.CHARACTER_SET to "UTF-8"))
        val n = m.width
        return QrMatrix(n, BooleanArray(n * n) { m.get(it % n, it / n) })
    }

    /** The text of the QR code in [image], or null when it holds none that reads. */
    fun decode(image: BufferedImage): String? {
        val w = image.width
        val h = image.height
        val px = IntArray(w * h)
        image.getRGB(0, 0, w, h, px, 0, w)
        val source = RGBLuminanceSource(w, h, px)
        val formats = DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)
        // ZXing's finder-pattern search misses about 2 in 100 clean codes with
        // any single setting, so try several: the usual one, then without
        // TRY_HARDER, the other binarizer, and a picture of just the code.
        val tries = listOf(
            HybridBinarizer(source) to mapOf(DecodeHintType.TRY_HARDER to true, formats),
            HybridBinarizer(source) to mapOf(formats),
            GlobalHistogramBinarizer(source) to mapOf(DecodeHintType.TRY_HARDER to true, formats),
            HybridBinarizer(source) to mapOf(DecodeHintType.PURE_BARCODE to true, formats),
        )
        for ((binarizer, hints) in tries) {
            try {
                return QRCodeReader().decode(BinaryBitmap(binarizer), hints).text
            } catch (e: NotFoundException) {
            } catch (e: com.google.zxing.ReaderException) {
            }
        }
        return null
    }

    /** A picture file (PNG, JPEG, ...) holding a code; null when it is not a picture or holds none. */
    fun decode(file: Path): String? = try {
        Files.newInputStream(file).use { ImageIO.read(it) }?.let { decode(it) }
    } catch (e: Exception) {
        null
    }

    /** Draws [m] as a picture, [scale] pixels per module, with a 4-module quiet zone (tests, and a code to save). */
    fun image(m: QrMatrix, scale: Int = 8): BufferedImage {
        val quiet = 4
        val n = (m.size + 2 * quiet) * scale
        val img = BufferedImage(n, n, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until n) for (x in 0 until n) {
            val mx = x / scale - quiet
            val my = y / scale - quiet
            val dark = mx in 0 until m.size && my in 0 until m.size && m[mx, my]
            img.setRGB(x, y, if (dark) 0x000000 else 0xffffff)
        }
        return img
    }
}
