// Scan in the Wi-Fi form (wifiInPicture): a picture of a join code gives the
// network for the form; a picture of another code, or of none, says why and
// gives nothing.
package com.vulti.desktop.ui

import com.vulti.desktop.core.QrCodes
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WifiScanTest {
    private fun picture(text: String?): Path {
        val file = Files.createTempFile("wifi-scan", ".png")
        val img = if (text != null) QrCodes.image(QrCodes.matrix(text)) else java.awt.image.BufferedImage(64, 64, java.awt.image.BufferedImage.TYPE_INT_RGB)
        ImageIO.write(img, "png", file.toFile())
        file.toFile().deleteOnExit()
        return file
    }

    @Test
    fun joinCode() {
        var note: String? = null
        val net = wifiInPicture(picture("WIFI:S:Home net;T:WPA;P:pa\\;ss;;")) { note = it }!!
        assertNull(note)
        assertEquals("Home net", net.fields["ssid"])
        assertEquals("pa;ss", net.fields["password"])
        assertEquals("WPA", net.fields["security"])
        assertEquals("Home net", net.title)
    }

    @Test
    fun otherCode() {
        var note: String? = null
        assertNull(wifiInPicture(picture("https://example.com")) { note = it })
        assertEquals(NOT_WIFI, note)
    }

    @Test
    fun noCode() {
        var note: String? = null
        assertNull(wifiInPicture(picture(null)) { note = it })
        assertEquals(NO_CODE, note)
    }
}
