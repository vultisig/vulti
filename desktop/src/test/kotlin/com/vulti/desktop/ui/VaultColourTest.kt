// A second vault's screens hold nothing of the gold vault: every screen is
// drawn in violet, light and dark, and no pixel of it may be gold or amber.
// scripts/colours.py looks for the same thing in the source.
@file:OptIn(ExperimentalTestApi::class)

package com.vulti.desktop.ui

import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import com.vulti.desktop.core.UiState
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class VaultColourTest {
    private val out = File(System.getProperty("user.dir"), "build/screens-violet").apply { mkdirs() }

    private fun draw(name: String, state: UiState, colour: String): Map<String, BufferedImage> {
        val shots = LinkedHashMap<String, BufferedImage>()
        for (dark in listOf(false, true)) uiTest(state.copy(homes = state.homes.copy(colour = colour)), FixedEnv, 560, 720, 1f, dark) {
            mainClock.advanceTimeBy(1000)
            val mode = if (dark) "dark" else "light"
            val image = onRoot().captureToImage().toAwtImage()
            if (colour == "violet") ImageIO.write(image, "png", File(out, "$name-$mode.png"))
            shots[mode] = image
        }
        return shots
    }

    /** Pixels of gold's hue that are more than a tint: the accent, amber, their containers. Error's rust (hue 12) is not one. */
    private fun gold(i: BufferedImage): Int {
        var n = 0
        val hsb = FloatArray(3)
        for (y in 0 until i.height) for (x in 0 until i.width) {
            val c = i.getRGB(x, y)
            Color.RGBtoHSB((c shr 16) and 0xFF, (c shr 8) and 0xFF, c and 0xFF, hsb)
            if (hsb[0] * 360 in 24f..52f && hsb[1] > 0.3f && hsb[2] > 0.3f) n++
        }
        return n
    }

    @Test
    fun aSecondVaultHasNoGold() {
        // These show the sample landscapes, which hold every colour.
        val photos = setOf("61-key-picture", "85-key-choose-picture", "86-key-picture-cant-hold")
        val bad = Fixtures.all().filter { it.first !in photos }.flatMap { (name, state) -> draw(name, state, "violet").map { (mode, i) -> "$name-$mode" to gold(i) } }
            .filter { it.second > 12 }
        assertEquals(emptyList(), bad, "gold pixels in a violet vault's screens (build/screens-violet)")
    }

    /** The count does see gold: the same screens in the gold vault are full of it. */
    @Test
    fun theGoldVaultIsGold() {
        for ((name, state) in Fixtures.all().toList().take(6)) for ((mode, i) in draw(name, state, "gold"))
            assertTrue(gold(i) > 12, "$name-$mode: no gold seen")
    }
}
