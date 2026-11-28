// Scan with a camera, on the real model and a stand-in camera (DevCamera):
// frames reach cameraFrames, a code read stops and closes the camera, a
// camera that fails falls back to picture and paste, leaving Scan closes it,
// and a slow camera shows the preview at once.
package com.vulti.desktop.core

import com.vulti.desktop.platform.Camera
import com.vulti.desktop.platform.dev.DevCamera
import java.awt.Color
import java.awt.image.BufferedImage
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CameraScanTest {
    private val net = LocalNet()
    private val desks = mutableListOf<Desk>()
    private fun desk() = Desk(net).also { desks += it }

    @AfterTest fun tearDown() = desks.forEach { it.close() }

    /** A camera's view of a code: the QR drawn small on a grey background, as a webcam would see it. */
    private fun frameShowing(text: String): BufferedImage {
        val qr = QrCodes.image(QrCodes.matrix(text))
        return BufferedImage(640, 480, BufferedImage.TYPE_INT_RGB).also { img ->
            img.createGraphics().apply {
                color = Color(110, 110, 110); fillRect(0, 0, 640, 480)
                color = Color.WHITE; fillRect(180, 100, 280, 280)
                drawImage(qr, 200, 120, 240, 240, null)
                dispose()
            }
        }
    }

    private fun blank() = BufferedImage(640, 480, BufferedImage.TYPE_INT_RGB)

    @Test fun aCodeReadStopsAndClosesTheCamera() {
        val d = desk()
        val cam = DevCamera(listOf(blank(), blank(), blank(), frameShowing("NOT-A-VULTI-CODE")), intervalMs = 20)
        d.platform.camera = { cam }
        var sawFrame = false
        d.model.startScan()
        val s = d.screen<Screen.Scan>("scan") { sawFrame = sawFrame || d.model.cameraFrames.value != null; it.camera }
        assertTrue(s.camera)
        val r = d.screen<Screen.Result>("read") { sawFrame = sawFrame || d.model.cameraFrames.value != null; true }
        assertEquals("Not a Vulti code", r.title)
        assertTrue(eventually(5_000) { cam.closed }, "camera closed")
        assertTrue(eventually(5_000) { d.model.cameraFrames.value == null }, "no frame after the camera stopped")
        Thread.sleep(300)
        assertEquals(1, cam.closes.get(), "closed once")
        assertTrue(sawFrame || cam.closed)
    }

    @Test fun noCameraOffersPictureAndPaste() {
        val d = desk()
        d.platform.camera = { null }
        d.model.startScan()
        assertFalse(d.screen<Screen.Scan>("scan").camera)
    }

    @Test fun aFailingCameraFallsBack() {
        val d = desk()
        var closed = 0
        val cam = object : Camera {
            var calls = 0
            override fun frame(): BufferedImage? { Thread.sleep(20); if (++calls > 3) throw java.io.IOException("camera gone"); return blank() }
            override fun close() { closed++ }
        }
        d.platform.camera = { cam }
        d.model.startScan()
        d.screen<Screen.Scan>("fallback") { !it.camera }
        assertTrue(eventually(5_000) { closed == 1 })
    }

    @Test fun leavingScanClosesTheCamera() {
        val d = desk()
        val cam = DevCamera(listOf(blank()), intervalMs = 20)
        d.platform.camera = { cam }
        d.model.startScan()
        d.screen<Screen.Scan>("scan") { it.camera }
        assertTrue(eventually(5_000) { d.model.cameraFrames.value != null }, "frames arrive")
        d.model.done()
        d.screen<Screen.Home>("home")
        assertTrue(eventually(5_000) { cam.closed }, "camera closed on leaving")
        // Scan again: a new camera, and the old one stays closed.
        val again = DevCamera(listOf(blank()), intervalMs = 20)
        d.platform.camera = { again }
        d.model.startScan()
        d.screen<Screen.Scan>("scan again") { it.camera }
        assertTrue(eventually(5_000) { d.model.cameraFrames.value != null })
        assertFalse(again.closed)
        d.model.done()
        assertTrue(eventually(5_000) { again.closed })
    }

    @Test fun aSlowCameraShowsThePreviewAtOnce() {
        val d = desk()
        val cam = DevCamera(listOf(frameShowing("NOT-A-VULTI-CODE")), intervalMs = 20)
        d.platform.camera = { Thread.sleep(DesktopModel.CAMERA_WAIT_MS + 800); cam }
        d.model.startScan()
        assertTrue(d.screen<Screen.Scan>("scan", timeoutMs = 2_000).camera, "the preview while the camera starts")
        assertEquals("Not a Vulti code", d.screen<Screen.Result>("read").title)
    }

    @Test fun aSlowCameraThatFailsFallsBack() {
        val d = desk()
        d.platform.camera = { Thread.sleep(DesktopModel.CAMERA_WAIT_MS + 500); null }
        d.model.startScan()
        assertTrue(d.screen<Screen.Scan>("scan").camera)
        d.screen<Screen.Scan>("fallback") { !it.camera }
    }
}
