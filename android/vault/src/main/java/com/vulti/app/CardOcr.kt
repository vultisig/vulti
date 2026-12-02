// Scan card's text reading (docs/APP-UI.md "Cards, IDs, Wi-Fi, notes and SSH
// keys"): Tesseract on the device, with the tessdata_fast English model
// bundled in assets. Two passes over the photo: as taken, and after a local
// contrast cleanup that brings out embossed and low-contrast digits (where
// the first pass reads little). CardScan.read takes the lines of both and
// keeps what checks out (the number must pass Luhn). Nothing leaves the
// device and nothing is kept: the photo is in memory only.
package com.vulti.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File
import kotlin.math.sqrt

object CardOcr {
    /** The longest side the photo is read at: enough for card text, quick to read. */
    private const val MAX_SIDE = 1600

    /** The lines of text in a JPEG photo, turned upright by [rotation] degrees. */
    fun lines(context: Context, jpeg: ByteArray, rotation: Int): List<String> {
        val photo = upright(decode(jpeg) ?: return emptyList(), rotation)
        val tess = TessBaseAPI()
        return try {
            if (!tess.init(dataDir(context).path, "eng")) return emptyList()
            tess.pageSegMode = TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT
            val w = photo.width; val h = photo.height
            val px = IntArray(w * h).also { photo.getPixels(it, 0, w, 0, 0, w, h) }
            val clean = Bitmap.createBitmap(cleanup(px, w, h), w, h, Bitmap.Config.ARGB_8888)
            listOf(photo, clean).flatMap { b ->
                tess.setImage(b)
                tess.utF8Text.orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }
            }
        } catch (e: Exception) {
            emptyList()
        } finally {
            tess.recycle()
        }
    }

    private fun decode(jpeg: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_SIDE) sample *= 2
        val b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply {
            inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888
        }) ?: return null
        val scale = MAX_SIDE.toFloat() / maxOf(b.width, b.height)
        return if (scale < 1f) Bitmap.createScaledBitmap(b, (b.width * scale).toInt(), (b.height * scale).toInt(), true) else b
    }

    private fun upright(b: Bitmap, rotation: Int): Bitmap =
        if (rotation % 360 == 0) b else Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(rotation.toFloat()) }, true)

    /** The model, copied once from the app's assets to a folder Tesseract can read (it needs a file path). */
    private fun dataDir(context: Context): File {
        val dir = File(context.noBackupFilesDir, "tesseract")
        val model = File(dir, "tessdata/eng.traineddata")
        val size = context.assets.openFd("tessdata/eng.traineddata").use { it.length }
        if (model.length() != size) {
            model.parentFile?.mkdirs()
            val tmp = File(model.path + ".tmp")
            context.assets.open("tessdata/eng.traineddata").use { i -> tmp.outputStream().use { i.copyTo(it) } }
            tmp.renameTo(model)
        }
        return dir
    }

    /**
     * Local contrast cleanup, ARGB in and grey ARGB out: each pixel's grey
     * value minus the mean of the 51x51 box around it, divided by that box's
     * deviation. Uneven light, glare and a low-contrast card all come out as
     * even text on an even ground.
     */
    fun cleanup(argb: IntArray, w: Int, h: Int, radius: Int = 25): IntArray {
        val g = DoubleArray(w * h) { i ->
            val p = argb[i]
            0.299 * ((p shr 16) and 0xFF) + 0.587 * ((p shr 8) and 0xFF) + 0.114 * (p and 0xFF)
        }
        val mean = boxMean(g, w, h, radius)
        val d = DoubleArray(w * h) { g[it] - mean[it] }
        val dev = boxMean(DoubleArray(w * h) { d[it] * d[it] }, w, h, radius)
        return IntArray(w * h) { i ->
            val v = (128 + 50 * d[i] / (sqrt(dev[i]) + 4)).toInt().coerceIn(0, 255)
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
    }

    /** The mean of the (2r+1)-square box around each pixel, from a summed-area table. */
    private fun boxMean(a: DoubleArray, w: Int, h: Int, r: Int): DoubleArray {
        val sum = DoubleArray((w + 1) * (h + 1))
        for (y in 0 until h) {
            var row = 0.0
            for (x in 0 until w) {
                row += a[y * w + x]
                sum[(y + 1) * (w + 1) + x + 1] = sum[y * (w + 1) + x + 1] + row
            }
        }
        return DoubleArray(w * h) { i ->
            val x = i % w; val y = i / w
            val x0 = maxOf(0, x - r); val x1 = minOf(w, x + r + 1)
            val y0 = maxOf(0, y - r); val y1 = minOf(h, y + r + 1)
            val s = sum[y1 * (w + 1) + x1] - sum[y0 * (w + 1) + x1] - sum[y1 * (w + 1) + x0] + sum[y0 * (w + 1) + x0]
            s / ((x1 - x0) * (y1 - y0))
        }
    }
}
