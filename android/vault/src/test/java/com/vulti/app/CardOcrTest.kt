package com.vulti.app

import org.junit.Assert.assertTrue
import org.junit.Test

class CardOcrTest {
    private fun grey(p: Int) = p and 0xFF

    /** Faint silver-on-silver strokes under a strong light gradient come out as even, high-contrast text. */
    @Test fun cleanupEvensOutLightAndRaisesFaintText() {
        val w = 200; val h = 100
        val px = IntArray(w * h) { i ->
            val x = i % w; val y = i / w
            val light = 100 + x / 3 // the light rises left to right, 100 to 166
            val stroke = if (y in 45..55 && (x / 10) % 2 == 0) 12 else 0 // faint embossed strokes
            val v = (light + stroke).coerceAtMost(255)
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val out = CardOcr.cleanup(px, w, h)
        fun at(x: Int, y: Int) = grey(out[y * w + x])
        // Strokes stand well above the ground just above them, at both ends of the gradient.
        for (x in listOf(20, 140)) assertTrue("stroke at $x", at(x + 2, 50) - at(x + 2, 30) > 40) // 12 levels before
        // The ground is even: left and right (away from the borders and strokes) read alike.
        assertTrue(kotlin.math.abs(at(40, 20) - at(160, 20)) < 10)
    }
}
