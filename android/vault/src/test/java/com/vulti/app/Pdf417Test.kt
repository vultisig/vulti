package com.vulti.app

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.pdf417.PDF417Writer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Pdf417Test {
    /** A made-up AAMVA licence text, with the control characters a real one carries. */
    private val licence = "@\n\u001e\rANSI 636014090002DL00410278ZC03190024DLDAQD1234567\nDCSSMITH\nDACALICE\nDBA08292030\n\r"

    /** The barcode as ARGB pixels, on a white margin like a photo of the card's back. */
    private fun image(text: String): Triple<IntArray, Int, Int> {
        val m = PDF417Writer().encode(text, BarcodeFormat.PDF_417, 600, 200, mapOf(EncodeHintType.MARGIN to 30))
        val w = m.width; val h = m.height
        return Triple(IntArray(w * h) { i -> if (m.get(i % w, i / w)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }, w, h)
    }

    @Test fun readsALicenceBarcode() {
        val (px, w, h) = image(licence)
        assertEquals(licence, Pdf417.decode(px, w, h))
    }

    @Test fun readsOneShotSideways() {
        val (px, w, h) = image(licence)
        assertEquals(licence, Pdf417.decode(Pdf417.quarterTurn(px, w, h), h, w))
    }

    @Test fun noBarcodeReadsNothing() {
        assertNull(Pdf417.decode(IntArray(300 * 200) { 0xFFFFFFFF.toInt() }, 300, 200))
        assertNull(Pdf417.decode(IntArray(0), 0, 0))
    }

    @Test fun quarterTurnMovesTheTopLeftToTheTopRight() {
        // 3 wide, 2 high: 1 2 3 / 4 5 6 turned clockwise is 4 1 / 5 2 / 6 3.
        assertArrayEquals(intArrayOf(4, 1, 5, 2, 6, 3), Pdf417.quarterTurn(intArrayOf(1, 2, 3, 4, 5, 6), 3, 2))
    }
}
