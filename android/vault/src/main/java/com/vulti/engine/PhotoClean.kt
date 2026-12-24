// Photos added to the vault (APP-UI.md "Photos"). The app decodes a photo
// and re-encodes it as a JPEG (app/PhotoPrep.kt), which writes no EXIF; this
// last step then drops every metadata segment that could still be in the
// file, so no location, time, camera or comment is ever sealed. Plain Kotlin,
// so it is tested on the JVM with a photo that carries GPS EXIF.
package com.vulti.engine

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object PhotoClean {
    /** The longest side kept, in pixels: a 12 MP photo (4032 px) keeps its size. */
    const val MAX_PIXELS = 4096
    /** JPEG quality of the re-encoded photo. */
    const val QUALITY = 85
    const val MIME = "image/jpeg"
    /** The most photos one pick takes. */
    const val PICK_LIMIT = 20

    class NotJpeg : Exception("not a JPEG")

    private const val SOI = 0xD8
    private const val SOS = 0xDA
    private const val EOI = 0xD9
    private const val APP0 = 0xE0
    private const val APP2 = 0xE2
    private const val COM = 0xFE

    private fun isApp(m: Int) = m in 0xE0..0xEF

    /** APP2 carrying a colour profile: kept, it says nothing about the photo's origin. */
    private fun isIcc(jpeg: ByteArray, at: Int, len: Int): Boolean {
        val tag = "ICC_PROFILE\u0000".toByteArray(Charsets.US_ASCII)
        return len - 2 >= tag.size && tag.indices.all { jpeg[at + 4 + it] == tag[it] }
    }

    /**
     * [jpeg] without its metadata: every APP1 to APP15 segment (EXIF with
     * GPS, XMP, IPTC, maker notes, MPF ...) except an ICC colour profile,
     * and every comment. APP0 (JFIF) and the image itself are kept byte for
     * byte. Throws [NotJpeg] for anything that is not a well-formed JPEG.
     */
    fun strip(jpeg: ByteArray): ByteArray {
        if (jpeg.size < 4 || u(jpeg, 0) != 0xFF || u(jpeg, 1) != SOI) throw NotJpeg()
        val out = java.io.ByteArrayOutputStream(jpeg.size)
        out.write(jpeg, 0, 2)
        var i = 2
        while (true) {
            if (i + 1 >= jpeg.size || u(jpeg, i) != 0xFF) throw NotJpeg()
            val marker = u(jpeg, i + 1)
            if (marker == 0xFF) { i++; continue } // fill byte
            if (marker == EOI) { out.write(jpeg, i, 2); return out.toByteArray() }
            if (marker == 0x01 || marker in 0xD0..0xD7) { out.write(jpeg, i, 2); i += 2; continue } // no length
            if (i + 3 >= jpeg.size) throw NotJpeg()
            val len = (u(jpeg, i + 2) shl 8) or u(jpeg, i + 3)
            if (len < 2 || i + 2 + len > jpeg.size) throw NotJpeg()
            val keep = when {
                marker == APP0 -> true
                marker == APP2 -> isIcc(jpeg, i, len)
                isApp(marker) || marker == COM -> false
                else -> true
            }
            if (keep) out.write(jpeg, i, 2 + len)
            i += 2 + len
            if (marker == SOS) {
                // The entropy-coded image and everything after it: kept as is.
                out.write(jpeg, i, jpeg.size - i)
                return out.toByteArray()
            }
        }
    }

    /** The metadata segments in [jpeg], e.g. ["APP1 Exif", "COM"]; empty when there are none. */
    fun metadata(jpeg: ByteArray): List<String> {
        val found = mutableListOf<String>()
        if (jpeg.size < 4 || u(jpeg, 0) != 0xFF || u(jpeg, 1) != SOI) return listOf("not a JPEG")
        var i = 2
        while (i + 3 < jpeg.size && u(jpeg, i) == 0xFF) {
            val marker = u(jpeg, i + 1)
            if (marker == SOS || marker == EOI) break
            val len = (u(jpeg, i + 2) shl 8) or u(jpeg, i + 3)
            if (len < 2) break
            if (marker == COM) found += "COM"
            else if (isApp(marker) && marker != APP0 && !(marker == APP2 && isIcc(jpeg, i, len))) {
                val head = String(jpeg, i + 4, minOf(len - 2, 12), Charsets.ISO_8859_1).takeWhile { it.code in 32..126 }
                found += "APP${marker - APP0} $head".trim()
            }
            i += 2 + len
        }
        return found
    }

    /** "Photo 2026-11-28 140312.jpg", with "-2", "-3", ... for the later photos of one pick. */
    fun name(atMillis: Long = System.currentTimeMillis(), index: Int = 0): String {
        val stamp = SimpleDateFormat("yyyy-MM-dd HHmmss", Locale.US).format(Date(atMillis))
        return "Photo $stamp${if (index > 0) "-${index + 1}" else ""}.jpg"
    }

    /** The side the longest edge is scaled to: at most [MAX_PIXELS], never up. */
    fun targetSide(width: Int, height: Int, max: Int = MAX_PIXELS): Int = minOf(maxOf(width, height), max)

    private fun u(b: ByteArray, i: Int) = b[i].toInt() and 0xFF
}
