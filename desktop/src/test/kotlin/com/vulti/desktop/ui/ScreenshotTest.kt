// Draws every screen of Fixtures.all() offscreen, light and dark, to
// desktop/build/screens/<name>-<light|dark>.png, for a person to look at.
// It checks only that each one draws; the pictures are the point.
// VULTI_LANG=de draws them in German, to build/screens-de.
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
import com.vulti.engine.Words
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.util.Locale
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

class ScreenshotTest {
    private val lang = System.getenv("VULTI_LANG")
    private val out = File(System.getProperty("user.dir"), if (lang == null) "build/screens" else "build/screens-$lang").apply { mkdirs() }
    private val before = Words.preferred

    @BeforeTest fun speak() { if (lang != null) Words.preferred = { listOf(Locale.forLanguageTag(lang)) } }
    @AfterTest fun back() { Words.preferred = before }

    /** Native fixture names -> the canonical stems every platform shares (flows/screens.py). */
    private val CANONICAL = mapOf(
        "02-home" to "locked-home",
        "27-list" to "vault-list",
        "35-detail-login" to "login-detail",
        "45-settings" to "settings",
    )

    /** 560 x 720 dp, the window's default size, at 1.25x. */
    private val scale = 1.25f

    private fun shoot(name: String, state: UiState, env: UiEnv = FixedEnv, before: (DesktopComposeUiTest.() -> Unit)? = null) {
        for (dark in listOf(false, true)) {
            uiTest(state, env, (560 * scale).toInt(), (720 * scale).toInt(), scale, dark) {
                mainClock.advanceTimeBy(200)
                before?.invoke(this)
                mainClock.advanceTimeBy(800)
                val mode = if (dark) "dark" else "light"
                val image = onRoot().captureToImage().toAwtImage()
                val f = File(out, "$name-$mode.png")
                ImageIO.write(image, "png", f)
                assertTrue(f.length() > 0)
                CANONICAL[name]?.let { canon ->
                    ImageIO.write(image, "png", File(out, "$canon-$mode.png"))
                }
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

    /** One site's accounts: two of them share a username, told apart by their dates. */
    @Test
    fun sitePage() {
        val base = Fixtures.unlocked()
        val more = listOf(
            uniffi.vulti_ffi.Entry("s1", "mail.example", "work@example.com", "fake-1", "", true, 1_700_000_000u, 1_760_000_000u, false),
            uniffi.vulti_ffi.Entry("s2", "mail.example", "work@example.com", "fake-2", "", true, 1_720_000_000u, 1_720_000_000u, false),
            uniffi.vulti_ffi.Entry("s3", "login.mail.example", "me", "fake-3", "", true, 1_710_000_000u, 1_710_000_000u, false),
        )
        val entries = base.entries + more
        shoot("site-page", base.copy(entries = entries, screen = Screen.Site("mail.example"), sharedIds = setOf("s2")))
    }

    /** Scan with a camera frame in the preview. */
    @Test
    fun scanWithAFrame() =
        shoot("14b-scan-camera-frame", UiState(screen = Screen.Scan(camera = true)), CameraEnv(MutableStateFlow(cameraFrame())))
}
