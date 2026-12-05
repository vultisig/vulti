// Scan ID and Add photo in the item form (idInPicture, photoInPicture): a
// picture of a licence's PDF417 gives the ID's fields (upright or on its
// side) and its photo, cleaned; a picture without one gives the photo only;
// a file that is not a picture gives nothing.
package com.vulti.desktop.ui

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.pdf417.PDF417Writer
import com.vulti.engine.PhotoClean
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IdScanTest {
    /** A made-up California licence's barcode text (AAMVA). */
    private val sample = "@\n\u001e\rANSI 636014090102DL00410288ZC03290024DLDAQD1234562\nDCSSAMPLE\nDACJOHN\nDBA08312026\nDBD08312019\nDAJCA\nDCGUSA\r"

    private fun barcode(text: String, scale: Int = 3): BufferedImage {
        val m = PDF417Writer().encode(text, BarcodeFormat.PDF_417, 0, 0, mapOf(EncodeHintType.MARGIN to 10))
        val img = BufferedImage(m.width * scale, m.height * scale, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until img.height) for (x in 0 until img.width) img.setRGB(x, y, if (m.get(x / scale, y / scale)) 0 else 0xffffff)
        return img
    }

    private fun turned(img: BufferedImage): BufferedImage {
        val out = BufferedImage(img.height, img.width, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until img.height) for (x in 0 until img.width) out.setRGB(img.height - 1 - y, x, img.getRGB(x, y))
        return out
    }

    private fun file(img: BufferedImage?, suffix: String = ".png"): Path {
        val f = Files.createTempFile("id-scan", suffix)
        f.toFile().deleteOnExit()
        if (img != null) ImageIO.write(img, "png", f.toFile()) else Files.writeString(f, "not a picture")
        return f
    }

    private fun assertLicence(scan: PictureScan) {
        val id = assertNotNull(scan.id, "the barcode is read")
        assertEquals("identity", id.kind)
        assertEquals("Driver's licence", id.fields["document"])
        assertEquals("John Sample", id.fields["name"])
        assertEquals("D1234562", id.fields["number"])
        assertEquals("CA, USA", id.fields["issuer"])
        assertEquals("2019-08-31", id.fields["issued"])
        assertEquals("2026-08-31", id.fields["expires"])
    }

    @Test
    fun licenceBarcode() {
        val scan = idInPicture(file(barcode(sample)), keep = true)
        assertLicence(scan)
        val photo = assertNotNull(scan.photo, "the photo is kept")
        assertEquals(emptyList(), PhotoClean.metadata(photo), "cleaned: a JPEG with no metadata")
    }

    @Test
    fun licenceOnItsSide() = assertLicence(idInPicture(file(turned(barcode(sample))), keep = false))

    @Test
    fun photoNotKeptWhenAskedNot() = assertNull(idInPicture(file(barcode(sample)), keep = false).photo)

    @Test
    fun noBarcodeKeepsThePhoto() {
        val scan = idInPicture(file(BufferedImage(200, 120, BufferedImage.TYPE_INT_RGB)), keep = true)
        assertNull(scan.id)
        assertNotNull(scan.photo)
    }

    @Test
    fun anotherBarcodeIsNotAnId() {
        val scan = idInPicture(file(barcode("just some example text")), keep = true)
        assertNull(scan.id)
        assertNotNull(scan.photo)
    }

    @Test
    fun notAPicture() {
        val scan = idInPicture(file(null, ".txt"), keep = true)
        assertNull(scan.id)
        assertNull(scan.photo)
        assertNull(photoInPicture(file(null, ".txt")).photo)
    }

    @Test
    fun addPhotoReadsNothing() {
        val scan = photoInPicture(file(barcode(sample)))
        assertNull(scan.id)
        assertTrue(assertNotNull(scan.photo).size > 100)
    }
}
