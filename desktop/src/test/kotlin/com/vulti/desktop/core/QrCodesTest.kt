package com.vulti.desktop.core

import kotlin.test.Test
import kotlin.test.assertEquals

class QrCodesTest {
    /** ZXing alone misses about 2 in 100 of these; decode must read every one. */
    @Test
    fun everyCodeReadsBack() {
        val r = java.util.Random(1)
        repeat(500) {
            val hex = (1..196).map { "0123456789ABCDEF"[r.nextInt(16)] }.joinToString("")
            val text = "VULTI1:$hex.686F6D65"
            assertEquals(text, QrCodes.decode(QrCodes.image(QrCodes.matrix(text))), "code $it")
        }
    }
}
