// Draws every screen of Fixtures.all() offscreen, light and dark, to
// desktop/build/screens/<name>-<light|dark>.png, for a person to look at.
// It checks only that each one draws; the pictures are the point.
@file:OptIn(ExperimentalTestApi::class)

package com.vulti.desktop.ui

import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.vulti.desktop.core.Screen
import com.vulti.desktop.core.UiState
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertTrue

class ScreenshotTest {
    private val out = File(System.getProperty("user.dir"), "build/screens").apply { mkdirs() }

    /** 560 x 720 dp, the window's default size, at 1.25x. */
    private val scale = 1.25f

    private fun shoot(name: String, state: UiState, env: UiEnv = FixedEnv, before: (DesktopComposeUiTest.() -> Unit)? = null) {
        for (dark in listOf(false, true)) {
            uiTest(state, env, (560 * scale).toInt(), (720 * scale).toInt(), scale, dark) {
                mainClock.advanceTimeBy(200)
                before?.invoke(this)
                mainClock.advanceTimeBy(800)
                val f = File(out, "$name-${if (dark) "dark" else "light"}.png")
                ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", f)
                assertTrue(f.length() > 0)
            }
        }
    }

    @Test
    fun everyScreen() {
        for ((name, state) in Fixtures.all()) shoot(name, state)
    }

    /** Generate password's options and strength only show once it was used. */
    @Test
    fun generator() = shoot("38b-new-login-generated", Fixtures.unlocked(screen = Screen.Edit(null))) {
        onNodeWithTag("generate").performClick()
    }

    /** Scan with a camera frame in the preview. */
    @Test
    fun scanWithAFrame() =
        shoot("14b-scan-camera-frame", UiState(screen = Screen.Scan(camera = true)), CameraEnv(MutableStateFlow(cameraFrame())))
}
