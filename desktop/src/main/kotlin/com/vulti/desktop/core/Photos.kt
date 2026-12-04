// Take Photo (docs/APP-UI.md "Photos"): a camera frame re-encoded as a JPEG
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
