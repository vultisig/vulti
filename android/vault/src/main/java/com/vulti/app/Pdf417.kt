// Scan ID's barcode reading (docs/APP-UI.md "Cards, IDs, Wi-Fi, notes and SSH
// keys"): the PDF417 on the back of a US or Canadian driver's licence or state
// ID, read with ZXing from the photo's pixels on the device. A licence is often
// shot sideways, so a quarter-turned copy is read too. The text goes to the
// core (`idFromBarcode`); nothing is kept or logged. Plain Kotlin, tested on the JVM.
package com.vulti.app

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.ReaderException
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer

object Pdf417 {
    private val hints = mapOf(
        DecodeHintType.TRY_HARDER to true,
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.PDF_417),
    )

    /** The text of the PDF417 in an ARGB image [w] x [h], as it is or turned a quarter; null when none reads. */
    fun decode(argb: IntArray, w: Int, h: Int): String? {
        if (w <= 0 || h <= 0 || argb.size < w * h) return null
        return read(RGBLuminanceSource(w, h, argb)) ?: read(RGBLuminanceSource(h, w, quarterTurn(argb, w, h)))
    }

    private fun read(source: LuminanceSource): String? {
        val reader = MultiFormatReader().apply { setHints(hints) }
        for (bin in listOf(HybridBinarizer(source), GlobalHistogramBinarizer(source))) {
            try {
                return reader.decodeWithState(BinaryBitmap(bin)).text
            } catch (e: ReaderException) {
                // not found here: the next binarizer, or none
            } finally {
                reader.reset()
            }
        }
        return null
    }

    /** [argb] turned a quarter clockwise: [h] wide and [w] high. */
    fun quarterTurn(argb: IntArray, w: Int, h: Int): IntArray {
        val out = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) out[x * h + (h - 1 - y)] = argb[y * w + x]
        return out
    }
}
