// QR codes with ZXing: the modules of a code to draw (setup, unlock, rename,
// Add device), and reading a code from a camera frame, a picture or the
// clipboard (Scan); and the PDF417 on the back of a driver's licence (Scan ID).
package com.vulti.desktop.core

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.NotFoundException
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.pdf417.PDF417Reader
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
     * The modules for [text]. A Vulti code is drawn under its vulti.org link
     * (`qrLink`), so a phone's Camera app opens Vulti with it; QR_COMPACT keeps
     * the upper-case hex after the link in the dense alphanumeric mode. Level M
     * keeps them readable from a screen. A code drawn to be looked at (QrCard)
     * uses Q, which leaves room for the shield in its middle.
     */
    fun matrix(text: String, level: ErrorCorrectionLevel = ErrorCorrectionLevel.M): QrMatrix {
        val m = QRCodeWriter().encode(uniffi.vulti_ffi.qrLink(text), BarcodeFormat.QR_CODE, 0, 0,
            mapOf(EncodeHintType.ERROR_CORRECTION to level, EncodeHintType.MARGIN to 0,
                EncodeHintType.CHARACTER_SET to "UTF-8", EncodeHintType.QR_COMPACT to true))
        val n = m.width
        return QrMatrix(n, BooleanArray(n * n) { m.get(it % n, it / n) })
    }

    /** The text of every QR code in [image]: the one [decode] reads, then the others beside it. */
    fun decodeAll(image: BufferedImage): List<String> {
        val px = image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
        val bitmap = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(image.width, image.height, px)))
        val all = try {
            com.google.zxing.multi.qrcode.QRCodeMultiReader().decodeMultiple(bitmap, mapOf(DecodeHintType.TRY_HARDER to true)).map { it.text }
        } catch (e: com.google.zxing.ReaderException) { emptyList() }
        return (listOfNotNull(decode(image)) + all).distinct()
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

    /**
     * The text of the PDF417 barcode in [image] (the back of a US or Canadian
     * driver's licence), or null. The picture as it is, then turned a
     * quarter: a licence photographed upright has its barcode on its side.
     */
    fun decodePdf417(image: BufferedImage): String? {
        val hints = mapOf(DecodeHintType.TRY_HARDER to true, DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.PDF_417))
        for (img in listOf(image, quarterTurn(image))) {
            val w = img.width
            val h = img.height
            val px = IntArray(w * h)
            img.getRGB(0, 0, w, h, px, 0, w)
            val source = RGBLuminanceSource(w, h, px)
            for (binarizer in listOf(HybridBinarizer(source), GlobalHistogramBinarizer(source))) {
                try {
                    return PDF417Reader().decode(BinaryBitmap(binarizer), hints).text
                } catch (e: com.google.zxing.ReaderException) {
                }
            }
        }
        return null
    }

    private fun quarterTurn(image: BufferedImage): BufferedImage {
        val out = BufferedImage(image.height, image.width, BufferedImage.TYPE_INT_RGB)
        val g = out.createGraphics()
        try {
            g.translate(image.height, 0)
            g.rotate(Math.PI / 2)
            g.drawImage(image, 0, 0, null)
        } finally { g.dispose() }
        return out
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
