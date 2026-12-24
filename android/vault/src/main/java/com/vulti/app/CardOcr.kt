// Scan card's and Scan ID's text reading (docs/APP-UI.md "Cards, IDs, Wi-Fi, notes and SSH
// keys"): PaddleOCR on the device (PaddleOcr), plus the photo decoding that
// Scan ID's barcode reader shares. CardScan.read keeps what checks out (the
// number must pass Luhn). Nothing leaves the device; the photo is in memory only.
package com.vulti.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix

object CardOcr {
    /** The longest side the photo is read at by default. */
    private const val MAX_SIDE = 1600

    /** The lines of text in a JPEG photo, turned upright by [rotation] degrees. */
    fun lines(context: Context, jpeg: ByteArray, rotation: Int): List<String> = PaddleOcr.lines(context, jpeg, rotation)

    internal fun decode(jpeg: ByteArray, maxSide: Int = MAX_SIDE): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
        val b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply {
            inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888
        }) ?: return null
        val scale = maxSide.toFloat() / maxOf(b.width, b.height)
        return if (scale < 1f) Bitmap.createScaledBitmap(b, (b.width * scale).toInt(), (b.height * scale).toInt(), true) else b
    }

    internal fun upright(b: Bitmap, rotation: Int): Bitmap =
        if (rotation % 360 == 0) b else Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(rotation.toFloat()) }, true)
}
