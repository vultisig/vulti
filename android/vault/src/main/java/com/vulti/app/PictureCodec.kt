// The emergency key's picture as files (APP-PROTOCOL.md "The emergency key",
// "The picture"): the core's RGBA to a Bitmap and a PNG with no metadata, and
// any image the user picks back to RGBA for the core to read. In memory.

package com.vulti.app

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

object PictureCodec {
    class Pixels(val rgba: ByteArray, val width: Int, val height: Int)

    /** Opaque RGBA from the core as a Bitmap of [size] x [size]. */
    fun bitmap(rgba: ByteArray, size: Int): Bitmap = bitmap(rgba, size, size)

    /** Opaque RGBA from the core as a Bitmap of [width] x [height]. */
    fun bitmap(rgba: ByteArray, width: Int, height: Int): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(ByteBuffer.wrap(rgba)) // ARGB_8888 is laid out R, G, B, A in memory
        return bmp
    }

    /** PNG: pixels only (Android writes no text, time or EXIF chunks). */
    fun png(bmp: Bitmap): ByteArray =
        ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()

    /**
     * What a picture made here is sent to the other devices as
     * (APP-PROTOCOL.md "The picture on every device"): a JPEG at quality 90,
     * a fifth of the PNG or less, which holds the key as well. No EXIF.
     */
    fun jpeg(bmp: Bitmap): ByteArray =
        ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()

    /** [bytes] begin as a PNG file does. */
    fun isPng(bytes: ByteArray): Boolean =
        bytes.size > 8 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4e.toByte() && bytes[3] == 0x47.toByte()

    /**
     * Any image file's pixels as opaque sRGB RGBA, upright (EXIF
     * orientation applied), at most 4096 pixels on the long side. Null if
     * it is not an image.
     */
    /** The text of a QR code in [px] (a screenshot of a device's code, a saved QR code), or null. */
    fun qrText(px: Pixels): String? = try {
        val argb = IntArray(px.width * px.height) { i ->
            val o = i * 4
            (0xFF shl 24) or ((px.rgba[o].toInt() and 255) shl 16) or ((px.rgba[o + 1].toInt() and 255) shl 8) or (px.rgba[o + 2].toInt() and 255)
        }
        val source = com.google.zxing.RGBLuminanceSource(px.width, px.height, argb)
        val bitmap = com.google.zxing.BinaryBitmap(com.google.zxing.common.HybridBinarizer(source))
        com.google.zxing.MultiFormatReader().decode(bitmap, mapOf(
            com.google.zxing.DecodeHintType.POSSIBLE_FORMATS to listOf(com.google.zxing.BarcodeFormat.QR_CODE),
            com.google.zxing.DecodeHintType.TRY_HARDER to true,
        )).text
    } catch (e: Exception) { null }

    fun rgba(bytes: ByteArray): Pixels? = try {
        val src = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
        val bmp = ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            val long = maxOf(info.size.width, info.size.height)
            if (long > 4096) {
                val k = 4096.0 / long
                decoder.setTargetSize((info.size.width * k).toInt(), (info.size.height * k).toInt())
            }
        }
        val argb = if (bmp.config == Bitmap.Config.ARGB_8888) bmp else bmp.copy(Bitmap.Config.ARGB_8888, false)
        val (w, h) = argb.width to argb.height
        val out = ByteArray(w * h * 4)
        val row = IntArray(w)
        for (y in 0 until h) {
            argb.getPixels(row, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val p = row[x]
                val a = p ushr 24
                val i = (y * w + x) * 4
                // Over white, as the Apple side draws it.
                fun ch(v: Int) = ((v * a + 255 * (255 - a)) / 255).toByte()
                out[i] = ch(p shr 16 and 255); out[i + 1] = ch(p shr 8 and 255); out[i + 2] = ch(p and 255); out[i + 3] = -1
            }
        }
        Pixels(out, w, h)
    } catch (e: Exception) { null }
}
