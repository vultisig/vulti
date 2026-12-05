// Scan ID (docs/APP-UI.md "Cards, IDs, Wi-Fi, notes and SSH keys"): first the
// PDF417 on the back of a US or Canadian licence (Pdf417, ZXing; core
// `idFromBarcode`), else the machine-readable lines of a passport or ID card
// (CardOcr, PaddleOCR; core `idFromText`,
// which checks the number's and expiry's check digits), else a licence's
// printed text (core `idFromPrintedText`: a Medicare card, a licence
// with no barcode it reads, another card's labelled number and expiry). All on the device;
// the photo stays in memory and nothing read is logged.
package com.vulti.app

import android.content.Context
import uniffi.vulti_ffi.Item
import uniffi.vulti_ffi.idFromBarcode
import uniffi.vulti_ffi.idFromPrintedText
import uniffi.vulti_ffi.idFromText

object IdScan {
    /** A licence barcode is dense: it is read at a larger size than text. */
    private const val BARCODE_SIDE = 2400

    /**
     * The ID fields in upright JPEG photos of its [front] and [back] (a
     * passport's photo page as [front]), or null when none read.
     */
    fun read(context: Context, front: ByteArray?, back: ByteArray?, passport: Boolean): Item? {
        if (passport) {
            val lines = front?.let { CardOcr.lines(context, it, 0) }.orEmpty()
            return if (lines.isEmpty()) null else idFromText(lines)
        }
        for (side in listOfNotNull(back, front)) barcode(side, 0)?.let { text -> idFromBarcode(text)?.let { return it } }
        val frontLines = front?.let { CardOcr.lines(context, it, 0) }.orEmpty()
        val backLines = back?.let { CardOcr.lines(context, it, 0) }.orEmpty()
        if (frontLines.isEmpty() && backLines.isEmpty()) return null
        return idFromText(frontLines + backLines) ?: idFromPrintedText(frontLines, backLines)
    }

    private fun barcode(jpeg: ByteArray, rotation: Int): String? = try {
        val b = CardOcr.upright(CardOcr.decode(jpeg, BARCODE_SIDE) ?: return null, rotation)
        val px = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
        Pdf417.decode(px, b.width, b.height)
    } catch (e: Exception) {
        null
    } catch (e: OutOfMemoryError) {
        null
    }
}
