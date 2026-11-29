// A photo, from the camera or the system photo picker, made ready to seal
// (APP-UI.md "Photos"): decoded, turned upright, scaled to at most
// PhotoClean.MAX_PIXELS on its longest side, re-encoded as a JPEG (which
// writes no EXIF) and passed through PhotoClean.strip. All in memory.
package com.vulti.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import com.vulti.engine.PhotoClean
import uniffi.vulti_ffi.maxFileSize
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

object PhotoPrep {
    /**
     * [input] (JPEG, HEIC, PNG ...) as a metadata-free JPEG. [rotation]:
     * degrees to turn it. [exif]: also turn it as its EXIF orientation says
     * (a picked photo); the camera instead reports its rotation in [rotation].
     */
    fun clean(input: ByteArray, rotation: Int = 0, exif: Boolean = true): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(input, 0, input.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) throw IOException("not an image")
        var side = PhotoClean.targetSide(w, h)
        val orientation = if (!exif) ExifInterface.ORIENTATION_NORMAL else try {
            ExifInterface(ByteArrayInputStream(input)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (e: Exception) { ExifInterface.ORIENTATION_NORMAL }
        while (side >= 256) {
            // Decode at about twice the size needed, then scale exactly: less memory for a 48 MP photo.
            var sample = 1
            while (maxOf(w, h) / (sample * 2) >= side * 2) sample *= 2
            val decoded = BitmapFactory.decodeByteArray(input, 0, input.size, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: throw IOException("not an image")
            val m = Matrix()
            val scale = side.toFloat() / maxOf(decoded.width, decoded.height)
            if (scale < 1f) m.postScale(scale, scale)
            orient(m, orientation)
            if (rotation % 360 != 0) m.postRotate(rotation.toFloat())
            val turned = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true)
            if (turned !== decoded) decoded.recycle()
            val opaque = if (turned.hasAlpha()) onWhite(turned).also { turned.recycle() } else turned
            val out = ByteArrayOutputStream()
            opaque.compress(Bitmap.CompressFormat.JPEG, PhotoClean.QUALITY, out)
            opaque.recycle()
            val jpeg = PhotoClean.strip(out.toByteArray())
            if (jpeg.size.toULong() <= maxFileSize()) return jpeg
            side = side * 3 / 4
        }
        throw IOException("too large")
    }

    private fun orient(m: Matrix, o: Int) {
        when (o) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(-90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
        }
    }

    /** A JPEG has no alpha: transparent parts go white rather than black. */
    private fun onWhite(b: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888)
        Canvas(out).apply { drawColor(Color.WHITE); drawBitmap(b, 0f, 0f, null) }
        return out
    }
}
