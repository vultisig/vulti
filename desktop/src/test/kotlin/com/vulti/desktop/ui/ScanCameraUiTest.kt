// The Scan screen with a camera: the preview shows the latest frame (a
// spinner until one comes), "Open picture…" and "Paste" stay; without a
// camera there is no preview.
@file:OptIn(ExperimentalTestApi::class)

package com.vulti.desktop.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.vulti.desktop.core.QrCodes
import com.vulti.desktop.core.Screen
import com.vulti.desktop.core.UiState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.awt.Color
import java.awt.image.BufferedImage
import kotlin.test.Test

/** A desktop whose camera shows [frames]. */
class CameraEnv(val frames: MutableStateFlow<BufferedImage?> = MutableStateFlow(null)) : UiEnv {
    override val cameraFrames: StateFlow<BufferedImage?> get() = frames
    override fun now() = Fixtures.NOW
}

/** What a webcam might show: a code held up in front of a grey room. */
fun cameraFrame(): BufferedImage = BufferedImage(640, 480, BufferedImage.TYPE_INT_RGB).also { img ->
    img.createGraphics().apply {
        color = Color(96, 104, 112); fillRect(0, 0, 640, 480)
        color = Color.WHITE; fillRect(190, 110, 260, 260)
        drawImage(QrCodes.image(QrCodes.matrix("VULTI1:EXAMPLE-ONLY-NOT-A-REAL-CODE")), 205, 125, 230, 230, null)
        dispose()
    }
}

class ScanCameraUiTest {
    private val env = CameraEnv()

    @Test fun previewFollowsTheFrames() = uiTest(UiState(screen = Screen.Scan(camera = true)), env) {
        onNodeWithText("Hold the code up to the camera").assertExists()
        onNodeWithTag("camera-preview").assertDoesNotExist() // spinner until a frame
        env.frames.value = cameraFrame()
        mainClock.advanceTimeBy(300)
        onNodeWithTag("camera-preview").assertExists()
        onNodeWithText("Open picture…").assertExists()
        onNodeWithText("Paste").assertExists()
        // The camera stopped (a code was read, or it failed): the frame goes.
        env.frames.value = null
        mainClock.advanceTimeBy(300)
        onNodeWithTag("camera-preview").assertDoesNotExist()
    }

    @Test fun noCameraNoPreview() = uiTest(UiState(screen = Screen.Scan(camera = false)), CameraEnv(MutableStateFlow(cameraFrame()))) {
        onNodeWithTag("camera-preview").assertDoesNotExist()
        onNodeWithText("Open picture…").assertExists()
    }
}
