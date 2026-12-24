// Take Photo (docs/APP-UI.md "Photos"), and a card's or ID's photo: a frame or picture re-encoded as a JPEG
// in memory, as the other apps store a photo: no metadata, at most 4096
// pixels on its longest side, quality 0.85.
package com.vulti.desktop.core

import com.vulti.engine.PhotoClean
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

fun photoJpeg(frame: BufferedImage): ByteArray {
    val side = PhotoClean.targetSide(frame.width, frame.height)
    val scale = side.toDouble() / maxOf(frame.width, frame.height)
    val w = maxOf(1, Math.round(frame.width * scale).toInt())
    val h = maxOf(1, Math.round(frame.height * scale).toInt())
    // JPEG has no alpha: drawn onto plain RGB (and scaled, if it must be).
    val rgb = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
    val g = rgb.createGraphics()
    try {
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        g.drawImage(frame, 0, 0, w, h, null)
    } finally { g.dispose() }
    val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
    val out = java.io.ByteArrayOutputStream()
    try {
        // In memory: ImageIO's own stream may cache to a temporary file.
        javax.imageio.stream.MemoryCacheImageOutputStream(out).use { ios ->
            writer.output = ios
            val p = writer.defaultWriteParam.apply {
                compressionMode = ImageWriteParam.MODE_EXPLICIT
                compressionQuality = PhotoClean.QUALITY / 100f
            }
            writer.write(null, IIOImage(rgb, null, null), p)
        }
    } finally { writer.dispose() }
    return PhotoClean.strip(out.toByteArray())
}

/** A picture file (PNG, JPEG, ...) as an image; null when it is not one ImageIO reads. */
fun readPicture(file: java.nio.file.Path): BufferedImage? = try {
    java.nio.file.Files.newInputStream(file).use { ImageIO.read(it) }
} catch (e: Exception) {
    null
}

/** A photo's thumbnail, [side] pixels on its longest side; null when [bytes] is not a picture. */
fun photoThumb(bytes: ByteArray, side: Int): BufferedImage? {
    val img = try { ImageIO.read(java.io.ByteArrayInputStream(bytes)) } catch (e: Exception) { null } ?: return null
    return photoThumbOf(img, side)
}

/** [img] made smaller, [side] pixels on its longest side; never larger than it is. */
fun photoThumbOf(img: BufferedImage, side: Int): BufferedImage {
    val scale = minOf(1.0, side.toDouble() / maxOf(img.width, img.height))
    val w = maxOf(1, Math.round(img.width * scale).toInt())
    val h = maxOf(1, Math.round(img.height * scale).toInt())
    val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
    val g = out.createGraphics()
    try {
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.drawImage(img, 0, 0, w, h, null)
    } finally { g.dispose() }
    return out
}
