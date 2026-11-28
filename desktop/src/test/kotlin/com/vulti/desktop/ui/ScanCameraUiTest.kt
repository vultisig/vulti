// The Scan screen with a camera: the preview shows the latest frame (a
// spinner until one comes), "Open picture…" and "Paste" stay; without a
// camera there is no preview. Also draws the preview to
// build/screens/14b-scan-camera-frame-<light|dark>.png.
@file:OptIn(ExperimentalTestApi::class)

package com.vulti.desktop.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import com.vulti.desktop.core.QrCodes
import com.vulti.desktop.core.Screen
import com.vulti.desktop.core.UiState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertTrue

class ScanCameraUiTest {
    private class CameraEnv(val frames: MutableStateFlow<BufferedImage?> = MutableStateFlow(null)) : UiEnv {
        override val cameraFrames: StateFlow<BufferedImage?> get() = frames
        override fun now() = Fixtures.NOW
    }

    /** What a webcam might show: a code held up in front of a grey room. */
    private fun frame(): BufferedImage = BufferedImage(640, 480, BufferedImage.TYPE_INT_RGB).also { img ->
        img.createGraphics().apply {
            color = Color(96, 104, 112); fillRect(0, 0, 640, 480)
            color = Color.WHITE; fillRect(190, 110, 260, 260)
            drawImage(QrCodes.image(QrCodes.matrix("VULTI1:EXAMPLE-ONLY-NOT-A-REAL-CODE")), 205, 125, 230, 230, null)
            dispose()
        }
    }

    @Test fun previewFollowsTheFrames() = runDesktopComposeUiTest(700, 900) {
        val env = CameraEnv()
        val fake = FakeActions(UiState(screen = Screen.Scan(camera = true)))
        mainClock.autoAdvance = false
        setContent { VultiApp(fake.state, fake, env) }
        mainClock.advanceTimeBy(600)
        onNodeWithText("Hold the code up to the camera").assertExists()
        onNodeWithTag("camera-preview").assertDoesNotExist() // spinner until a frame
        env.frames.value = frame()
        mainClock.advanceTimeBy(300)
        onNodeWithTag("camera-preview").assertExists()
        onNodeWithText("Open picture…").assertExists()
        onNodeWithText("Paste").assertExists()
        // The camera stopped (a code was read, or it failed): the frame goes.
        env.frames.value = null
        mainClock.advanceTimeBy(300)
        onNodeWithTag("camera-preview").assertDoesNotExist()
    }

    @Test fun noCameraNoPreview() = runDesktopComposeUiTest(700, 900) {
        val env = CameraEnv(MutableStateFlow(frame()))
        val fake = FakeActions(UiState(screen = Screen.Scan(camera = false)))
        mainClock.autoAdvance = false
        setContent { VultiApp(fake.state, fake, env) }
        mainClock.advanceTimeBy(600)
        onNodeWithTag("camera-preview").assertDoesNotExist()
        onNodeWithText("Open picture…").assertExists()
    }

    @Test fun screenshot() {
        val out = File(System.getProperty("user.dir"), "build/screens").apply { mkdirs() }
        val scale = 1.25f
        for (dark in listOf(false, true)) runDesktopComposeUiTest((560 * scale).toInt(), (720 * scale).toInt()) {
            val env = CameraEnv(MutableStateFlow(frame()))
            val fake = FakeActions(UiState(screen = Screen.Scan(camera = true)))
            mainClock.autoAdvance = false
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(scale)) { VultiApp(fake.state, fake, env, dark = dark) }
            }
            mainClock.advanceTimeBy(1_600)
            val f = File(out, "14b-scan-camera-frame-${if (dark) "dark" else "light"}.png")
            ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", f)
            assertTrue(f.length() > 0)
        }
    }
}
