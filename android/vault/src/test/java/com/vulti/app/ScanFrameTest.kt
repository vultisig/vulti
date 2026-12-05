package com.vulti.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanFrameTest {
    @Test fun frameIsCardShapedAndCentred() {
        val r = ScanFrame.rect(1000, 2000, ScanFrame.CARD)
        assertEquals(880f, r.right - r.left, 0.5f)
        assertEquals(880f / ScanFrame.CARD, r.bottom - r.top, 0.5f)
        assertEquals(500f, (r.left + r.right) / 2, 0.5f)
    }

    @Test fun cropFollowsTheFittedPreview() {
        // A 3000 x 4000 upright photo fitted in a 1080 x 2200 view: 0.36 scale, 380 px bands above and below.
        val (l, t, w, h) = ScanFrame.cropBox(3000, 4000, 1080, 2200, ScanFrame.rect(1080, 2200, ScanFrame.CARD)).toList()
        val f = ScanFrame.rect(1080, 2200, ScanFrame.CARD)
        val scale = 1080f / 3000
        val frameW = (f.right - f.left) / scale
        assertTrue("wider than the frame by the margin", w > frameW && w < frameW * 1.1f)
        assertEquals((w.toFloat() / h), ScanFrame.CARD, 0.05f)
        val my = (f.bottom - f.top) * 0.04f
        assertEquals((f.top - my - 380) / scale, t.toFloat(), 2f)
        assertTrue(l >= 0 && l + w <= 3000 && t >= 0 && t + h <= 4000)
    }

    @Test fun frontAndBackDoNotOverlap() {
        val f = ScanFrame.front(1080, 2100)
        val b = ScanFrame.back(1080, 2100)
        assertTrue(f.bottom < b.top)
        assertEquals(ScanFrame.CARD, (f.right - f.left) / (f.bottom - f.top), 0.01f)
        assertTrue("room for the buttons below", b.bottom < 2100 * 0.82f)
    }

    @Test fun passportIsTaller() {
        val c = ScanFrame.rect(1080, 2200, ScanFrame.CARD)
        val p = ScanFrame.rect(1080, 2200, ScanFrame.PASSPORT)
        assertTrue(p.bottom - p.top > c.bottom - c.top)
    }
}
