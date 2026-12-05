// Scan card's and Scan ID's frame (docs/APP-UI.md "Cards, IDs, Wi-Fi, notes and
// SSH keys"): where the card- or passport-shaped frame sits over the camera
// preview, and cropping the photo to it. The preview shows the whole camera
// picture fitted to the view (PreviewView FIT_CENTER), so a point in the view
// maps to the photo by the same fit.
package com.vulti.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object ScanFrame {
    /** A payment card, driver's licence or ID card (ID-1, 85.6 × 54 mm). */
    const val CARD = 85.6f / 54f
    /** A passport's photo page (125 × 88 mm). */
    const val PASSPORT = 125f / 88f
    /** How much of the view's width the frame takes. */
    private const val WIDTH = 0.88f
    /** Kept around the frame when cropping, as a share of its size, so an edge is never cut. */
    private const val MARGIN = 0.04f

    class Box(val left: Float, val top: Float, val right: Float, val bottom: Float)

    /**
     * The frame of shape [ratio] (width / height) in a [w] × [h] view,
     * centred across, its middle at [middle] of the height and at most
     * [tallest] of it high.
     */
    fun rect(w: Int, h: Int, ratio: Float, middle: Float = 0.45f, tallest: Float = 0.7f, width: Float = WIDTH): Box {
        var fw = w * width
        var fh = fw / ratio
        if (fh > h * tallest) { fh = h * tallest; fw = fh * ratio }
        val cx = w / 2f
        val cy = h * middle
        return Box(cx - fw / 2, cy - fh / 2, cx + fw / 2, cy + fh / 2)
    }

    /** Scan ID's two card frames, front above back, leaving room for the buttons below. */
    fun front(w: Int, h: Int): Box = rect(w, h, CARD, middle = 0.29f, tallest = 0.3f, width = 0.8f)
    fun back(w: Int, h: Int): Box = rect(w, h, CARD, middle = 0.64f, tallest = 0.3f, width = 0.8f)

    /**
     * The frame [f]'s part of an upright [pw] × [ph] photo shown fitted in a
     * [w] × [h] view, with the margin, in the photo's pixels (left, top, width, height).
     */
    fun cropBox(pw: Int, ph: Int, w: Int, h: Int, f: Box): IntArray {
        val scale = min(w.toFloat() / pw, h.toFloat() / ph)
        val ox = (w - pw * scale) / 2
        val oy = (h - ph * scale) / 2
        val mx = (f.right - f.left) * MARGIN
        val my = (f.bottom - f.top) * MARGIN
        val l = max(0, ((f.left - mx - ox) / scale).roundToInt())
        val t = max(0, ((f.top - my - oy) / scale).roundToInt())
        val r = min(pw, ((f.right + mx - ox) / scale).roundToInt())
        val b = min(ph, ((f.bottom + my - oy) / scale).roundToInt())
        return intArrayOf(l, t, max(1, r - l), max(1, b - t))
    }

    /** [jpeg] turned upright by [rotation] and cropped to the frame [f] of a [w] × [h] view; null if it can't be read. */
    fun crop(jpeg: ByteArray, rotation: Int, w: Int, h: Int, f: Box): ByteArray? {
        if (w <= 0 || h <= 0) return null
        val raw = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return null
        val upright = if (rotation % 360 == 0) raw
        else Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(rotation.toFloat()) }, true)
        if (upright !== raw) raw.recycle()
        val (l, t, cw, ch) = cropBox(upright.width, upright.height, w, h, f).let { listOf(it[0], it[1], it[2], it[3]) }
        val cut = Bitmap.createBitmap(upright, l, t, min(cw, upright.width - l), min(ch, upright.height - t))
        if (cut !== upright) upright.recycle()
        return ByteArrayOutputStream().use { out ->
            cut.compress(Bitmap.CompressFormat.JPEG, 95, out)
            cut.recycle()
            out.toByteArray()
        }
    }
}
