// A stand-in camera for development and tests: the same frames again and
// again, about [intervalMs] apart, like a webcam pointed at a still picture.
// With VULTI_DEV_CAMERA=<picture file> the dev app's Scan screen shows it
// (hold a code up by putting a screenshot of one there); without it the dev
// platform has no camera, as before.
package com.vulti.desktop.platform.dev

import com.vulti.desktop.platform.Camera
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO

class DevCamera(
    private val frames: List<BufferedImage>,
    private val intervalMs: Long = 100,
) : Camera {
    @Volatile var closed = false
        private set
    /** How many times close() was called (tests: once is enough, more must be harmless). */
    val closes = AtomicInteger()
    private var next = 0

    override fun frame(): BufferedImage? {
        Thread.sleep(intervalMs)
        if (closed || frames.isEmpty()) return null
        val f = frames[next % frames.size]
        next++
        // A new image each time, as a real camera gives (the UI keys its bitmap on the frame).
        return BufferedImage(f.width, f.height, BufferedImage.TYPE_INT_RGB).also { it.createGraphics().apply { drawImage(f, 0, 0, null); dispose() } }
    }

    override fun close() {
        closes.incrementAndGet()
        closed = true
    }

    companion object {
        /** VULTI_DEV_CAMERA's picture, or null (unset, unreadable). */
        fun fromEnv(): Camera? {
            val path = System.getenv("VULTI_DEV_CAMERA")?.takeIf { it.isNotBlank() } ?: return null
            val img = try { Files.newInputStream(Paths.get(path)).use { ImageIO.read(it) } } catch (e: Exception) { null } ?: return null
            return DevCamera(listOf(img))
        }
    }
}
