package com.vulti.app

import com.vulti.app.PaddleOcr.Word
import org.junit.Assert.assertEquals
import org.junit.Test

class PaddleOcrTest {
    private val chars = listOf("blank", "A", "B", "C", " ")

    /** Probabilities for one class per step (0.9 on it, the rest shared). */
    private fun steps(vararg best: Int): FloatArray {
        val c = chars.size
        return FloatArray(best.size * c) { i -> if (i % c == best[i / c]) 0.9f else 0.025f }
    }

    @Test fun ctcMergesRepeatsAndDropsBlanks() {
        // A A blank A B B blank blank C -> "AABC": a blank splits the repeated A.
        val (text, conf) = PaddleOcr.ctcDecode(steps(1, 1, 0, 1, 2, 2, 0, 0, 3), 9, chars.size, chars)
        assertEquals("AABC", text)
        assertEquals(0.9f, conf, 1e-5f)
    }

    @Test fun ctcOfOnlyBlanksIsEmpty() {
        val (text, conf) = PaddleOcr.ctcDecode(steps(0, 0, 0), 3, chars.size, chars)
        assertEquals("", text)
        assertEquals(0f, conf, 0f)
    }

    @Test fun ctcIgnoresClassesPastTheList() {
        val (text, _) = PaddleOcr.ctcDecode(FloatArray(2 * 7) { if (it == 6 || it == 7 + 1) 1f else 0f }, 2, 7, chars)
        assertEquals("A", text)
    }

    @Test fun boxesAreConnectedRegionsGrownByTheirHeight() {
        val w = 40; val h = 20
        val prob = FloatArray(w * h)
        fun fill(x0: Int, y0: Int, x1: Int, y1: Int, p: Float) { for (y in y0..y1) for (x in x0..x1) prob[y * w + x] = p }
        fill(2, 2, 11, 4, 0.9f) // a word: 10 x 3
        fill(20, 10, 34, 13, 0.8f) // another: 15 x 4
        fill(38, 0, 38, 2, 0.9f) // too small: 3 pixels
        fill(2, 15, 11, 17, 0.35f) // over the threshold but weak
        val boxes = PaddleOcr.textBoxes(prob, w, h).sortedBy { it.x1 }
        assertEquals(2, boxes.size)
        val e1 = 3 * 0.6f; val e2 = 4 * 0.6f
        assertEquals(PaddleOcr.Box(2 - e1, 2 - e1, 11 + e1, 4 + e1), boxes[0])
        assertEquals(PaddleOcr.Box(20 - e2, 10 - e2, 34 + e2, 13 + e2), boxes[1])
    }

    @Test fun boxesFollowWindingRegionsWithoutRecursion() {
        // A serpentine over a large map: one region, too long for a recursive fill.
        val w = 400; val h = 400
        val prob = FloatArray(w * h)
        for (y in 0 until h step 2) for (x in 0 until w) prob[y * w + x] = 0.9f
        for (y in 1 until h step 2) prob[y * w + if ((y / 2) % 2 == 0) w - 1 else 0] = 0.9f
        assertEquals(1, PaddleOcr.textBoxes(prob, w, h).size)
    }

    @Test fun wordsGroupIntoLinesTopToBottomLeftToRight() {
        val words = listOf(
            Word(300f, 102f, 140f, "SMITH"),
            Word(10f, 10f, 50f, "DRIVER"),
            Word(120f, 14f, 52f, "LICENCE"),
            Word(10f, 100f, 138f, "JOHN"),
            Word(10f, 200f, 220f, "035188466"),
        )
        assertEquals(listOf("DRIVER LICENCE", "JOHN SMITH", "035188466"), PaddleOcr.groupLines(words))
    }

    @Test fun pixelsBecomeColourPlanes() {
        val out = PaddleOcr.chw(intArrayOf(0xFF102030.toInt(), 0xFFA0B0C0.toInt()), 2, 1)
        assertEquals(listOf(16f, 160f, 32f, 176f, 48f, 192f), out.toList())
    }
}
