// A card's or ID's photos on its form and detail, on FakeActions: Scan ID
// fills the form from a licence's barcode and keeps the photo; a photo is
// removed on the form; the detail shows those whose entry is there, opens
// the gallery (arrows and keys move, Esc closes), and Delete says the photos
// go too. An ID's dates: readable, picked, cleared. Add photo is the card's; a locked
// Add keeps the photo too, saved with the item into the inbox.
@file:OptIn(ExperimentalTestApi::class)

package com.vulti.desktop.ui

import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.pdf417.PDF417Writer
import com.vulti.desktop.core.DELETES_WITH_PHOTOS
import com.vulti.desktop.core.Screen
import com.vulti.desktop.core.UiState
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertTrue
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.FileRef
import uniffi.vulti_ffi.Item

class ItemPhotosUiTest {
    private val t = (Fixtures.NOW / 1000).toULong()

    /** An ID with two photos: "p1" is here, "p9" is gone. */
    private fun withId(screen: Screen): UiState {
        val s = Fixtures.withItems(screen)
        return s.copy(entries = s.entries + listOf(
            Entry("id1", "", "", "", "", false, t, t, false,
                item = Item("identity", "Example licence", mapOf("number" to "D1234562", "photos" to "p1,p9"))),
            Entry("p1", "", "", "", "", false, t, t, false,
                FileRef("Example licence photo", "Photo.jpg", "image/jpeg", 1000u, "blob-p1", "key-p1", folder = "Scans"), null),
        ))
    }

    private fun DesktopComposeUiTest.until(what: String, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!ok()) {
            check(System.currentTimeMillis() < end) { "timed out: $what" }
            mainClock.advanceTimeBy(100)
            Thread.sleep(20)
        }
    }

    @Test
    fun detailShowsThePhotosAndDeletesThem() = uiTest(withId(Screen.Detail("id1")), height = 1400) { fake ->
        onNodeWithText("Photos").assertExists()
        onNodeWithTag("photo-p1").assertExists()
        onNodeWithTag("photo-p9").assertDoesNotExist()
        onNodeWithText("p1,p9").assertDoesNotExist() // not an "other field"
        onNodeWithTag("photo-p1").performClick()
        mainClock.advanceTimeBy(300)
        // The gallery, not the file: Close shuts it.
        assertTrue("openFile" !in fake.calls, "${fake.calls}")
        onNodeWithTag("gallery-count").assertTextEquals("1 of 1")
        onNodeWithTag("gallery-close").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithTag("gallery").assertDoesNotExist()
        onNodeWithText("Delete").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithText(DELETES_WITH_PHOTOS).assertExists()
        onAllNodesWithText("Delete")[1].performClick()
        assertTrue("delete:id1" in fake.calls, "${fake.calls}")
    }

    /** An ID with two photos taken by Scan ID, both here. */
    private fun withTwo(screen: Screen): UiState {
        val s = Fixtures.withItems(screen)
        fun photo(id: String) = Entry(id, "", "", "", "", false, t, t, false,
            FileRef("Example licence photo", "Photo.jpg", "image/jpeg", 1000u, "blob-$id", "key-$id", folder = "Scans"), null)
        return s.copy(entries = s.entries + listOf(
            Entry("id2", "", "", "", "", false, t, t, false,
                item = Item("identity", "Example licence", mapOf("number" to "D1234562", "photos" to "p1,p2"))),
            photo("p1"), photo("p2"),
        ))
    }

    @Test
    fun theGalleryMovesThroughThePhotos() = uiTest(withTwo(Screen.Detail("id2")), height = 1400) { fake ->
        onNodeWithTag("photo-p2").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithTag("gallery-count").assertTextEquals("2 of 2")
        onNodeWithText("Back").assertExists()
        onNodeWithTag("gallery-previous").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithTag("gallery-count").assertTextEquals("1 of 2")
        onNodeWithText("Front").assertExists()
        // The arrow keys too; it stops at the ends.
        onNodeWithTag("gallery").performKeyInput { pressKey(Key.DirectionLeft) }
        mainClock.advanceTimeBy(300)
        onNodeWithTag("gallery-count").assertTextEquals("1 of 2")
        onNodeWithTag("gallery").performKeyInput { pressKey(Key.DirectionRight) }
        mainClock.advanceTimeBy(300)
        onNodeWithTag("gallery-count").assertTextEquals("2 of 2")
        onNodeWithTag("gallery").performKeyInput { pressKey(Key.Escape) }
        mainClock.advanceTimeBy(300)
        onNodeWithTag("gallery").assertDoesNotExist()
        assertTrue("openFile" !in fake.calls, "${fake.calls}")
    }

    @Test
    fun theFormOpensTheGalleryForAKeptPhoto() = uiTest(withTwo(Screen.Edit("id2")), height = 1400) { _ ->
        onNodeWithTag("photo-p1").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithTag("gallery-count").assertTextEquals("1 of 2")
        onNodeWithTag("gallery-next").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithTag("gallery-count").assertTextEquals("2 of 2")
        onNodeWithTag("gallery-close").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithTag("gallery").assertDoesNotExist()
        onNodeWithTag("photo-p1").assertExists()
    }

    /** An ID that expires on 8 Jul 2031. */
    private fun withDates(screen: Screen): UiState {
        val s = Fixtures.withItems(screen)
        return s.copy(entries = s.entries + Entry("id3", "", "", "", "", false, t, t, false,
            item = Item("identity", "Example licence", mapOf("number" to "D1234562", "expires" to "2031-07-08"))))
    }

    @Test
    fun aDateIsReadableAndPicked() = uiTest(withDates(Screen.Edit("id3")), height = 1400) { fake ->
        onNodeWithText("8 Jul 2031").assertExists()
        onNodeWithText("Date of birth").assertExists()
        onNodeWithTag("field-birth-clear").assertDoesNotExist()
        onNodeWithTag("field-expires").performClick()
        mainClock.advanceTimeBy(300)
        // Cancel leaves it.
        onNodeWithTag("date-cancel").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithText("8 Jul 2031").assertExists()
        onNodeWithTag("field-expires").performClick()
        mainClock.advanceTimeBy(300)
        // The day's name says the date in full ("Tuesday, 15 July 2031" or "Tuesday, July 15, 2031").
        onAllNodes(hasText(" 15", substring = true) and hasText("2031", substring = true), useUnmergedTree = true).onFirst().performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithTag("date-ok").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithText("15 Jul 2031").assertExists()
        onNodeWithTag("save").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue(fake.calls.any { it.startsWith("saveItem:id3:identity:") && "expires=2031-07-15" in it }, "${fake.calls}")
    }

    @Test
    fun aDateIsCleared() = uiTest(withDates(Screen.Edit("id3")), height = 1400) { fake ->
        onNodeWithTag("field-expires-clear").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithText("8 Jul 2031").assertDoesNotExist()
        onNodeWithTag("field-expires-clear").assertDoesNotExist()
        onNodeWithTag("save").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue(fake.calls.any { it.startsWith("saveItem:id3:identity:") && "expires=2031" !in it }, "${fake.calls}")
    }

    @Test
    fun theDetailShowsADateForReading() = uiTest(withDates(Screen.Detail("id3")), height = 1400) { fake ->
        onNodeWithText("8 Jul 2031").assertExists()
        onNodeWithText("2031-07-08").assertDoesNotExist()
        onNodeWithContentDescription("Copy expires").performClick()
        assertTrue("copy:false" in fake.calls, "${fake.calls}")
    }

    @Test
    fun aDateThatIsNotOneShowsAsItIs() {
        kotlin.test.assertEquals("8 Jul 2031", readableDate("2031-07-08"))
        kotlin.test.assertEquals("31/08/2026", readableDate("31/08/2026"))
        kotlin.test.assertEquals("2026-02-30", readableDate("2026-02-30"))
        kotlin.test.assertEquals("", readableDate(""))
    }

    @Test
    fun aPhotoIsRemovedOnTheForm() = uiTest(withId(Screen.Edit("id1")), height = 1400) { fake ->
        onNodeWithText("Scan ID").assertExists()
        onNodeWithTag("photo-p1").assertExists()
        onNodeWithTag("photo-p1-remove").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithTag("photo-p1").assertDoesNotExist()
        onNodeWithTag("save").performClick()
        mainClock.advanceTimeBy(300)
        // p9 (gone) was kept too, so the remove of p1 leaves only it.
        assertTrue(fake.calls.any { it.startsWith("saveItem:id1:identity::") && "photos" !in it }, "${fake.calls}")
        assertTrue("photos:[p9]:0" in fake.calls, "${fake.calls}")
    }

    @Test
    fun scanIdFillsTheFormAndKeepsThePhoto() {
        val text = "@\n\u001e\rANSI 636014090102DL00410288ZC03290024DLDAQD1234562\nDCSSAMPLE\nDACJOHN\nDBA08312026\nDBD08312019\nDAJCA\nDCGUSA\r"
        val m = PDF417Writer().encode(text, BarcodeFormat.PDF_417, 0, 0, mapOf(EncodeHintType.MARGIN to 10))
        val img = BufferedImage(m.width * 3, m.height * 3, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until img.height) for (x in 0 until img.width) img.setRGB(x, y, if (m.get(x / 3, y / 3)) 0 else 0xffffff)
        val file = Files.createTempFile("licence", ".png").also { it.toFile().deleteOnExit() }
        ImageIO.write(img, "png", file.toFile())
        val env = object : UiEnv {
            override fun openFile(title: String, csv: Boolean, picture: Boolean): Path? = file
        }
        uiTest(Fixtures.withItems(Screen.Edit(null, kind = "identity")), env = env, height = 1400) { fake ->
            // No name: the row is named from the ID's own fields.
            onNodeWithTag("title").assertDoesNotExist()
            onNodeWithTag("scan-id").performClick()
            until("read") { onAllNodesWithText(ID_READ).fetchSemanticsNodes().isNotEmpty() }
            onNodeWithText("D1234562").assertExists()
            onNodeWithText("John Sample").assertExists()
            onNodeWithTag("photo-new-0").assertExists()
            onNodeWithTag("save").performClick()
            mainClock.advanceTimeBy(300)
            assertTrue(fake.calls.any { it.startsWith("saveItem:null:identity::") && "number=D1234562" in it && "issuer=CA, USA" in it }, "${fake.calls}")
            assertTrue("photos:[]:1" in fake.calls, "${fake.calls}")
        }
    }

    @Test
    fun aSecretKeyHasATabBarForItsType() =
        uiTest(Fixtures.withItems(Screen.Edit(null, kind = "secret")), height = 1200) { fake ->
            for (t in listOf("Private key", "API key", "SSH key")) onNodeWithTag("tab-$t").assertExists()
            onNodeWithTag("tab-Private key").assertIsSelected()
            onNodeWithTag("field-type").assertDoesNotExist()
            onNodeWithTag("title").performTextInput("Ledger")
            onNodeWithTag("tab-API key").performClick()
            mainClock.advanceTimeBy(300)
            onNodeWithTag("field-public").performTextInput("bc1qxyz")
            onNodeWithTag("field-secret").performTextInput("alpha beta")
            onNodeWithTag("save").performClick()
            mainClock.advanceTimeBy(300)
            assertTrue("saveItem:null:secret:Ledger:{public=bc1qxyz, secret=alpha beta, type=API key}" in fake.calls, "${fake.calls}")
        }

    @Test
    fun aNewSecretKeysSshTabIsAnSshKey() =
        uiTest(Fixtures.withItems(Screen.Edit(null, kind = "secret")), height = 1200) { fake ->
            onNodeWithTag("tab-SSH key").performClick()
            mainClock.advanceTimeBy(300)
            onNodeWithTag("title").assertDoesNotExist()
            onNodeWithTag("field-private_key").performTextInput("-----BEGIN OPENSSH PRIVATE KEY-----")
            onNodeWithTag("save").performClick()
            mainClock.advanceTimeBy(300)
            assertTrue(fake.calls.any { it.startsWith("saveItem:null:ssh::{private_key=") && "type=" !in it }, "${fake.calls}")
        }

    @Test
    fun lockedScanIdKeepsThePhoto() {
        val text = "@\n\u001e\rANSI 636014090102DL00410288ZC03290024DLDAQD1234562\nDCSSAMPLE\nDACJOHN\nDBA08312026\nDBD08312019\nDAJCA\nDCGUSA\r"
        val m = PDF417Writer().encode(text, BarcodeFormat.PDF_417, 0, 0, mapOf(EncodeHintType.MARGIN to 10))
        val img = BufferedImage(m.width * 3, m.height * 3, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until img.height) for (x in 0 until img.width) img.setRGB(x, y, if (m.get(x / 3, y / 3)) 0 else 0xffffff)
        val file = Files.createTempFile("licence", ".png").also { it.toFile().deleteOnExit() }
        ImageIO.write(img, "png", file.toFile())
        val env = object : UiEnv {
            override fun openFile(title: String, csv: Boolean, picture: Boolean): Path? = file
        }
        uiTest(Fixtures.locked.copy(hasOwnVault = true, screen = Screen.AddItemLocked("identity")), env = env, height = 1400) { fake ->
            onNodeWithTag("scan-id").performClick()
            until("read") { onAllNodesWithText(ID_READ).fetchSemanticsNodes().isNotEmpty() }
            onNodeWithTag("photo-new-0").assertExists()
            onNodeWithTag("save").performClick()
            mainClock.advanceTimeBy(300)
            assertTrue(fake.calls.any { it.startsWith("saveLockedItem:identity::") && "number=D1234562" in it && it.endsWith(":photos=1") },
                "${fake.calls}")
            assertTrue(fake.calls.none { it.startsWith("saveItem:") }, "${fake.calls}")
        }
    }

    @Test
    fun addPhotoIsTheCardsLockedOrNot() {
        uiTest(Fixtures.withItems(Screen.Edit(null, kind = "card")), height = 1200) {
            onNodeWithText("Add photo").assertExists()
            onNodeWithText("Scan ID").assertDoesNotExist()
        }
        uiTest(Fixtures.locked.copy(hasOwnVault = true, screen = Screen.AddItemLocked("card")), height = 1200) {
            onNodeWithText("Add photo").assertExists()
        }
        uiTest(Fixtures.withItems(Screen.Edit(null, kind = "wifi")), height = 1200) {
            onNodeWithText("Add photo").assertDoesNotExist()
            onNodeWithText("Scan ID").assertDoesNotExist()
        }
    }
}
