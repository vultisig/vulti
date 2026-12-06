// Open (APP-UI.md "Files"): images, text and PDF are shown inside Vulti. The
// decrypted file stays in memory only: an image is decoded from the bytes, a
// text is a String, and a PDF is handed to PdfRenderer through an anonymous
// memory file (memfd), so no decrypted copy is ever written to storage. The
// preview is closed (and the memory file with it) when the preview screen
// goes, which includes every lock; at app start there is nothing to remove.
package com.vulti.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import androidx.compose.ui.graphics.asImageBitmap
import com.vulti.app.ui.FilePeek
import com.vulti.app.ui.FilePreview
import com.vulti.engine.Preview
import com.vulti.engine.peekText
import com.vulti.engine.previewOf
import uniffi.vulti_ffi.FileRef

/** Longest text shown; a longer file is cut (Export has all of it). */
private const val MAX_TEXT = 500_000
/** Largest image side decoded. */
private const val MAX_IMAGE_SIDE = 4096

/** The preview for [bytes] (the decrypted [file]), or null: "No preview. Use Export". */
fun buildPreview(file: FileRef, bytes: ByteArray): FilePreview? = try {
    when (previewOf(file)) {
        Preview.IMAGE -> image(bytes)
        Preview.TEXT -> FilePreview.Text(String(bytes, Charsets.UTF_8).let { if (it.length > MAX_TEXT) it.take(MAX_TEXT) + "\n…" else it })
        Preview.PDF -> pdf(bytes)
        Preview.NONE -> null
    }
} catch (e: Exception) {
    null // not an image / PDF after all
}

/**
 * The detail's preview of [bytes] (the decrypted [file]): an image or a PDF's
 * first page [px] wide at most, or a text's first lines; null when there is
 * nothing to show. In memory only, like Open.
 */
fun peek(file: FileRef, bytes: ByteArray, px: Int): FilePeek? = try {
    when (previewOf(file)) {
        Preview.IMAGE -> thumbnail(bytes, px)?.let { FilePeek.Picture(it.asImageBitmap()) }
        Preview.PDF -> (pdf(bytes) as? PdfPreview)?.let { p ->
            try { p.render(0, px)?.let { FilePeek.Picture(it.asImageBitmap(), page = true) } } finally { p.close() }
        }
        Preview.TEXT -> peekText(bytes)?.let { FilePeek.Text(it) }
        Preview.NONE -> null
    }
} catch (e: Exception) {
    null
}

private fun image(bytes: ByteArray): FilePreview? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_IMAGE_SIDE) sample *= 2
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        ?: return null
    return FilePreview.Image(bitmap.asImageBitmap())
}

/**
 * A small copy of a photo (JPEG bytes), [px] on its longest side, turned by
 * [rotation] degrees: a card's or ID's photo in its form and detail. In memory only.
 */
fun thumbnail(bytes: ByteArray, px: Int, rotation: Int = 0): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || px <= 0) return null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= px) sample *= 2
    val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
    val m = android.graphics.Matrix()
    val scale = px.toFloat() / maxOf(b.width, b.height)
    if (scale < 1f) m.postScale(scale, scale)
    if (rotation % 360 != 0) m.postRotate(rotation.toFloat())
    return if (m.isIdentity) b else Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true)
}

private fun pdf(bytes: ByteArray): FilePreview? {
    val fd = Os.memfd_create("vulti-preview", OsConstants.MFD_CLOEXEC)
    val pfd = try {
        var off = 0
        while (off < bytes.size) off += Os.write(fd, bytes, off, bytes.size - off)
        Os.lseek(fd, 0, OsConstants.SEEK_SET)
        ParcelFileDescriptor.dup(fd)
    } finally {
        Os.close(fd)
    }
    val renderer = try { PdfRenderer(pfd) } catch (e: Exception) { pfd.close(); throw e }
    if (renderer.pageCount == 0) { renderer.close(); pfd.close(); return null }
    return PdfPreview(renderer, pfd)
}

/** PdfRenderer opens one page at a time: every use holds its lock. */
private class PdfPreview(private val renderer: PdfRenderer, private val pfd: ParcelFileDescriptor) :
    FilePreview.Pdf(renderer.pageCount) {
    private var closed = false

    override fun render(page: Int, widthPx: Int): Bitmap? = synchronized(this) {
        if (closed || page !in 0 until pageCount || widthPx <= 0) null
        else renderer.openPage(page).use { p ->
            val w = minOf(widthPx, 2048)
            val h = (w.toLong() * p.height / p.width.coerceAtLeast(1)).toInt().coerceIn(1, 4 * 2048)
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
                it.eraseColor(Color.WHITE)
                p.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            }
        }
    }

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
            try { renderer.close() } catch (_: Exception) {}
            try { pfd.close() } catch (_: Exception) {}
        }
    }
}
