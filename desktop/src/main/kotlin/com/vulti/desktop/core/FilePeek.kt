package com.vulti.desktop.core

import com.vulti.engine.Preview
import com.vulti.engine.peekText
import com.vulti.engine.previewOf
import uniffi.vulti_ffi.FileRef
import java.awt.image.BufferedImage

/** A file's preview on its detail (APP-UI.md "Files"); a click opens it. */
sealed class FilePeek {
    /** An image, or a PDF's first page ([page]: drawn on white, with an edge). */
    class Picture(val image: BufferedImage, val page: Boolean = false) : FilePeek()
    /** A text file's first lines. */
    class Text(val text: String) : FilePeek()
}

/**
 * The detail's preview of [bytes] (the decrypted [file]): an image or a PDF's
 * first page, [side] pixels on its longest side at most, or a text's first
 * lines; null when there is nothing to show. In memory only, like Open.
 */
fun filePeek(file: FileRef, bytes: ByteArray, side: Int): FilePeek? = try {
    when (previewOf(file)) {
        Preview.IMAGE -> photoThumb(bytes, side)?.let { FilePeek.Picture(it) }
        Preview.PDF -> PdfPages.open(bytes).use { pages ->
            pages.render(0, dpi = 72f)?.let { photoThumbOf(it, side) }?.let { FilePeek.Picture(it, page = true) }
        }
        Preview.TEXT -> peekText(bytes)?.let { FilePeek.Text(it) }
        Preview.NONE -> null
    }
} catch (e: Exception) {
    null // not an image / a readable PDF after all
}
