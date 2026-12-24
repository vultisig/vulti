package com.vulti.desktop.core

import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import uniffi.vulti_ffi.FileRef
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** APP-UI.md "Files": the detail's preview of an image, a PDF and a text file. */
class FilePeekTest {
    private fun ref(name: String, mime: String = "") = FileRef("Example", name, mime, 1u, "blob", "key")

    @Test
    fun aTextShowsItsFirstTwelveLines() {
        val p = filePeek(ref("notes.txt"), (1..30).joinToString("\n") { "line $it" }.toByteArray(), 560)
        val lines = assertIs<FilePeek.Text>(p).text.lines()
        assertEquals(13, lines.size)
        assertEquals("line 12", lines[11])
        assertEquals("…", lines[12])
        assertEquals("short", (filePeek(ref("a.md"), "short\n\n".toByteArray(), 560) as FilePeek.Text).text)
        assertNull(filePeek(ref("blank.txt"), " \n \n".toByteArray(), 560))
    }

    @Test
    fun anImageIsMadeSmall() {
        val img = BufferedImage(2000, 1000, BufferedImage.TYPE_INT_RGB)
        val png = ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
        val p = assertIs<FilePeek.Picture>(filePeek(ref("photo.png"), png, 560))
        assertEquals(560, p.image.width)
        assertEquals(280, p.image.height)
        assertTrue(!p.page)
    }

    @Test
    fun aPdfShowsItsFirstPage() {
        val pdf = PDDocument().use { d -> d.addPage(PDPage()); d.addPage(PDPage()); ByteArrayOutputStream().also { d.save(it) }.toByteArray() }
        val p = assertIs<FilePeek.Picture>(filePeek(ref("lease.pdf"), pdf, 560))
        assertEquals(560, p.image.height)
        assertTrue(p.page)
        assertNull(filePeek(ref("broken.pdf"), "not a pdf".toByteArray(), 560))
    }

    @Test
    fun anyOtherTypeHasNone() {
        assertNull(filePeek(ref("lease.docx"), ByteArray(10), 560))
    }
}
