package com.vulti.app

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test

// On a device or emulator (./gradlew :vault:connectedDebugAndroidTest): the
// models load in our ONNX Runtime build (a missing operator fails here) and
// read a made-up card (assets/sample.jpg, rendered text, no real data).
class PaddleOcrDeviceTest {
    @Test fun readsMadeUpCard() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val jpeg = inst.context.assets.open("sample.jpg").use { it.readBytes() }
        assertEquals(
            listOf("DRIVER LICENCE", "4111 1111 1111 1111", "JOHN SMITH", "EXP 08/29"),
            PaddleOcr.lines(inst.targetContext, jpeg, 0),
        )
    }
}
