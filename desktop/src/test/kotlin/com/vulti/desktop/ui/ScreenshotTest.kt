// Draws every screen of Fixtures.all() offscreen, light and dark, to
// desktop/build/screens/<name>-<light|dark>.png, for a person to look at.
// It checks only that each one draws; the pictures are the point.
@file:OptIn(ExperimentalTestApi::class)

package com.vulti.desktop.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import com.vulti.desktop.core.UiState
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertTrue

class ScreenshotTest {
    private val out = File(System.getProperty("user.dir"), "build/screens").apply { mkdirs() }

    /** 560 x 720 dp, the window's default size, at 1.25x. */
    private val scale = 1.25f
    private val w = (560 * scale).toInt()
    private val h = (720 * scale).toInt()

    private fun shoot(name: String, state: UiState, dark: Boolean, before: (androidx.compose.ui.test.DesktopComposeUiTest.() -> Unit)? = null) =
        runDesktopComposeUiTest(w, h) {
            val fake = FakeActions(state)
            mainClock.autoAdvance = false
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(scale)) {
                    VultiApp(fake.state, fake, FixedEnv, dark = dark)
                }
            }
            mainClock.advanceTimeBy(800)
            before?.invoke(this)
            mainClock.advanceTimeBy(800)
            val img = onRoot().captureToImage().toAwtImage()
            val f = File(out, "$name-${if (dark) "dark" else "light"}.png")
            ImageIO.write(img, "png", f)
            assertTrue(f.length() > 0)
        }

    @Test
    fun everyScreen() {
        for ((name, state) in Fixtures.all()) for (dark in listOf(false, true)) shoot(name, state, dark)
    }

    /** Generate password's options and strength only show once it was used. */
    @Test
    fun generator() {
        for (dark in listOf(false, true)) shoot("38b-new-login-generated", Fixtures.unlocked(screen = com.vulti.desktop.core.Screen.Edit(null)), dark) {
            onNodeWithTag("generate").performClick()
        }
    }
}
