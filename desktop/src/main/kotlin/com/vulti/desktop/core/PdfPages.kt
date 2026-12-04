// Open on a PDF (docs/APP-UI.md "Files"): its pages drawn from the decrypted
// bytes in memory, one at a time as they scroll into view. PDFBox keeps the
// document in memory only (no scratch file); a PDF with a password does not
// open, and Open says "No preview. Use Export".
package com.vulti.desktop.core

import java.awt.image.BufferedImage
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer

class PdfPages private constructor(private val doc: PDDocument) : AutoCloseable {
    private val renderer = PDFRenderer(doc)
    private var closed = false

    val count: Int = doc.numberOfPages

    /** Width over height of page [i], for its place before it is drawn. */
    fun aspect(i: Int): Float = synchronized(this) {
        if (closed) return 0.75f
        val box = doc.getPage(i).cropBox
        val rotated = doc.getPage(i).rotation % 180 != 0
        val w = if (rotated) box.height else box.width
        val h = if (rotated) box.width else box.height
        if (w > 0 && h > 0) w / h else 0.75f
    }

    /** Page [i] at [dpi]; null once closed or when the page can't be drawn. One page at a time (PDFBox is not thread-safe). */
    fun render(i: Int, dpi: Float = 110f): BufferedImage? = synchronized(this) {
        if (closed) return null
        try { renderer.renderImageWithDPI(i, dpi, ImageType.RGB) } catch (e: Exception) { null }
    }

    override fun close() = synchronized(this) {
        if (!closed) { closed = true; try { doc.close() } catch (_: Exception) {} }
    }

    companion object {
        /** Throws on a PDF that can't be read, or one with a password. */
        fun open(bytes: ByteArray): PdfPages {
            val doc = Loader.loadPDF(bytes)
            if (doc.numberOfPages == 0) { doc.close(); throw IllegalArgumentException("no pages") }
            return PdfPages(doc)
        }
    }
}
