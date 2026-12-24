// Scan with a camera, on the real model and a stand-in camera (DevCamera):
// frames reach cameraFrames, a code read stops and closes the camera, a
// camera that fails falls back to picture and paste, leaving Scan closes it,
// and a slow camera shows the preview at once.
package com.vulti.desktop.core

import com.vulti.desktop.platform.Camera
import com.vulti.desktop.platform.dev.DevCamera
import java.awt.Color
import java.awt.image.BufferedImage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CameraScanTest : LoopbackHarness() {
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
        d.model.startScan()
        d.screen<Screen.Scan>("scan with the camera") { it.camera }
        assertEquals("Not a Vulti code", d.screen<Screen.Result>("read").title)
        assertTrue(eventually(5_000) { cam.closed }, "camera closed")
        assertTrue(eventually(5_000) { d.model.cameraFrames.value == null }, "no frame after the camera stopped")
        Thread.sleep(300)
        assertEquals(1, cam.closes.get(), "closed once")
    }

    @Test fun aPasskeySignInCodeSaysWhereToScanIt() {
        val d = desk()
        val cam = DevCamera(listOf(blank(), frameShowing("FIDO:/1234567890123456789012345678901234567890")), intervalMs = 20)
        d.platform.camera = { cam }
        d.model.startScan()
        d.screen<Screen.Scan>("scan with the camera") { it.camera }
        val r = d.screen<Screen.Result>("read")
        assertEquals("That's a passkey sign-in code", r.title)
        assertEquals("Scan it with your phone's Camera app, then choose Vulti.", r.hint)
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

    /**
     * Take Photo (APP-UI.md "Photos"): the camera without reading codes (a
     * code in view is no Scan), the shutter's frame a JPEG with no metadata
     * in the file form, the camera closed; saved as "Photo <date>".
     */
    @Test fun takePhotoSavesAPhoto() {
        val (d, a, _) = newVault()
        val cam = DevCamera(listOf(frameShowing("NOT-A-VULTI-CODE")), intervalMs = 20)
        d.platform.camera = { cam }
        d.model.startPhoto()
        d.screen<Screen.TakePhoto>("the camera") { it.camera }
        assertTrue(eventually(5_000) { d.model.cameraFrames.value != null }, "frames arrive")
        Thread.sleep(300)
        assertTrue(d.state.screen is Screen.TakePhoto, "a code in view is not read")
        d.model.takePhoto()
        val form = d.screen<Screen.AddFile>("the file form")
        assertTrue(form.name.startsWith("Photo ") && form.name.endsWith(".jpg"), form.name)
        assertTrue(eventually(5_000) { cam.closed }, "camera closed")
        d.model.saveFile(null, form.name.removeSuffix(".jpg"), "")
        d.screen<Screen.Detail>("saved")
        val e = d.state.entries.first { it.file != null }
        assertEquals("image/jpeg", e.file!!.mime)
        val bytes = d.model.let { m -> var b: ByteArray? = null; val out = java.nio.file.Files.createTempFile("vp", ".jpg"); m.exportFile(e.id, out); assertTrue(eventually { java.nio.file.Files.size(out) > 0 }); b = java.nio.file.Files.readAllBytes(out); java.nio.file.Files.delete(out); b!! }
        assertEquals(emptyList(), com.vulti.engine.PhotoClean.metadata(bytes))
        val img = javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(bytes))
        assertEquals(640 to 480, img.width to img.height)
        lockBoth(d, a)
    }

    @Test fun takePhotoWithNoCameraSaysSo() {
        val (d, a, _) = newVault()
        d.platform.camera = { null }
        d.model.startPhoto()
        assertFalse(d.screen<Screen.TakePhoto>("no camera").camera)
        d.model.back()
        d.screen<Screen.VaultList>("back to the list")
        lockBoth(d, a)
    }

    @Test fun aBigFrameIsScaledTo4096() {
        val jpeg = photoJpeg(BufferedImage(5000, 2500, BufferedImage.TYPE_INT_ARGB))
        val img = javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(jpeg))
        assertEquals(4096 to 2048, img.width to img.height)
    }
}
