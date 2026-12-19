// Two-device vaults (docs/SPEC.md 6.21) over loopback: the desktop hosts the
// setup with one phone running the real Android engine, shows the emergency
// key, checks it read back from the saved image, keeps the "key not
// checked" flag until then, and takes part in a phone's export and Add
// device as the other device of the vault.
package com.vulti.desktop.core

import com.vulti.engine.Outcome
import uniffi.vulti_ffi.KeyShare
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TwoDeviceTest : LoopbackHarness() {
    private val dir: Path = Files.createTempDirectory("vkey")

    @AfterTest fun deleteDir() = Fs.deleteTree(dir)

    /**
     * Unlock, the name, Create vault with Two devices, the phone scans. The
     * desktop ends unlocked on Save your emergency key. Returns the phone's
     * open connection to the desktop (not started) and, with [keepPicture],
     * its picture key (the caller destroys it).
     */
    private fun setupTwo(d: Desk, p: Phone, name: String, keepPicture: Boolean = false): PhoneSide {
        d.model.startUnlock()
        d.screen<Screen.VaultName>("vault name")
        d.model.unlock(name)
        d.screen<Screen.NoVault>("no vault")
        d.model.createVault(name, twoDevices = true)
        val code = d.screen<Screen.ShowCode>("phone code") { it.title == "Scan with your other device" }
        val q = p.scan(code.qr)
        val o = q.next()
        assertTrue(o is Outcome.SetupDone && o.twoDevices, "phone set up: $o")
        // The phone has the key too (from `done`): the key's share, id 4, of this vault; the flag is set there as well.
        val em = assertNotNull((o as Outcome.SetupDone).emergency, "the phone holds the key's share")
        assertNotNull(o.check, "the phone's key screens end with the check")
        val picture = assertNotNull(o.picture, "the phone has the setup's picture key too")
        // The guest ends unlocked too: its own share and the key's opened the vault, which reads and writes.
        val opened = assertNotNull(o.vault, "the phone opened the vault with the key's share")
        assertTrue(opened.contents.entries.none { !it.deleted }, "a new vault is empty")
        opened.add("guest.example", "u", "fake-password", "")
        assertEquals("fake-password", login(opened.contents.entries, "guest.example")?.password, "the guest's vault is readable")
        p.approve()
        val at = p.vaults.locate(name)
        try {
            val st = at.slot.state!!
            assertEquals(4, em.deviceId().toInt())
            KeyShare.fromBytes(st.share).use { own -> assertTrue(own.vaultPublicKey().contentEquals(em.vaultPublicKey()), "the key is this vault's") }
            assertTrue(st.keyNotChecked(), "the phone's flag is set at setup")
            // The phone keeps the key's share sealed under the picture key: a picture with it hidden opens there.
            KeyShare.fromBytes(st.share).use { own ->
                assertNotNull(own.sealedKey(), "the phone keeps the key's share sealed")
                keyIn(picture).use { k -> assertTrue(k.isHidden()); k.shareFor(own).destroy() }
            }
        } finally { at.close() }
        em.destroy(); if (!keepPicture) picture.destroy(); o.check!!.close(); opened.lock()
        val link = assertNotNull(o.link, "the phone's connection stays open for the key screens")
        assertFalse(link.isHost)
        d.screen<Screen.KeyForm>("save your emergency key")
        // No Not now: back stays on the key screens.
        d.model.back()
        Thread.sleep(200)
        assertEquals(Screen.KeyForm, d.state.screen, "back stays on the key form")
        val s = d.state
        assertTrue(s.unlocked)
        assertEquals(1, s.deviceId)
        assertEquals(listOf(1, 2), s.devices.map { it.id }, "a two-device vault")
        // The setup's `names`: each side keeps the other's name.
        assertEquals(p.name, s.devices.first { it.id == 2 }.name)
        assertTrue(s.keyNotSaved, "the flag is set at setup")
        d.model.closeHelp()
        return PhoneSide(link, if (keepPicture) picture else null)
    }

    /** The phone's side of a two-device setup the desktop hosted. */
    class PhoneSide(val link: com.vulti.engine.PictureLink, val picture: uniffi.vulti_ffi.HiddenPicture?)

    /**
     * What a phone's open connection heard, in order: "picture_made:<by>",
     * "picture:<by>:<n>" (its PNG in [pictures]), "key_checked:<by>", "closed".
     */
    class Heard : com.vulti.engine.PictureLink.Listener {
        val events = java.util.concurrent.LinkedBlockingQueue<String>()
        val pictures = java.util.concurrent.ConcurrentHashMap<Int, ByteArray>()
        override fun onPictureMade(by: String, dropped: Boolean) { events.put("picture_made:$by") }
        override fun onKeyChecked(by: String) { events.put("key_checked:$by") }
        override fun onClosed() { events.put("closed") }
        override fun onPicture(by: String, n: Int, png: ByteArray, pixels: com.vulti.engine.PictureLink.Pixels) {
            pictures[n] = png; events.put("picture:$by:$n")
        }
    }

    /** The phone's connection, started; a picture that comes is decoded as the desktop decodes one. */
    private fun heard(link: com.vulti.engine.PictureLink?) = Heard().also {
        assertNotNull(link, "an open connection").start(it) { png ->
            EmergencyImages.pixels(png)?.let { px -> com.vulti.engine.PictureLink.Pixels(px.rgba, px.width, px.height) }
        }
    }

    /**
     * The phone made its picture ([pictureFile] of [key], gallery [index])
     * and sent it, as its [n]th: the desktop shows it as its key, "Made on
     * Pixel", no Choose another picture, the PNG byte for byte.
     */
    private fun phoneSends(d: Desk, link: com.vulti.engine.PictureLink, key: uniffi.vulti_ffi.HiddenPicture, index: Int, n: Int): ByteArray {
        val png = Files.readAllBytes(pictureFile(dir, key, index))
        assertTrue(png.size > KeyLink.PIECE, "a picture of several pieces: ${png.size} bytes")
        assertEquals(n, link.sendPicture(png), "the phone sends its picture as n = $n")
        val shown = d.screen<Screen.KeyShown>("the phone's picture $n here", 60_000) { it.madeOn == "Pixel" && it.png.contentEquals(png) }
        assertFalse(shown.another, "no Choose another picture on a picture made elsewhere")
        assertNotNull(shown.picture)
        return png
    }

    /** Make key (a picture: Upload a picture, gallery picture 1), Save to Files to [file]: the shown key. */
    private fun makeAndSave(d: Desk, picture: Boolean, passphrase: String, file: Path): Screen.KeyShown {
        d.model.makeEmergencyKey(picture, passphrase, passphrase)
        if (picture) {
            d.screen<Screen.ChoosePicture>("choose its picture") { !it.hiding && it.check }
            d.model.hideInPicture(galleryFile(dir))
        }
        val shown = d.screen<Screen.KeyShown>("the key", 60_000) { (it.picture != null) == picture }
        d.model.saveKeyImage(file)
        assertTrue(eventually { Files.isRegularFile(file) && Files.size(file) > 0 }, "image saved")
        return shown
    }

    private fun formError(d: Desk, line: String) = d.await(line) { it.formError == line }

    @Test fun setupKeyPictureAndItsCheck() {
        val d = desk(); val p = phone("Pixel")
        setupTwo(d, p, "home")

        // Another vault's key, for the check to refuse.
        val other = LocalNet()
        val d2 = desk("Other PC", other); val p2 = phone("Other Pixel", other)
        setupTwo(d2, p2, "work")
        val otherFile = dir.resolve("other.png")
        makeAndSave(d2, picture = true, passphrase = "", file = otherFile)

        val file = dir.resolve("picture.png")
        val shown = makeAndSave(d, picture = true, passphrase = "", file = file)
        // The chosen picture's shape (the core may scale it up to the size it hides a key at).
        assertEquals(shown.width * TEST_PICTURE_H, shown.height * TEST_PICTURE_W, "the chosen picture's shape: ${shown.width} x ${shown.height}")
        // The PNG holds the image and nothing else.
        val png = Files.readAllBytes(file)
        val chunks = EmergencyImages.chunks(png)
        assertEquals("IHDR", chunks.first()); assertEquals("IEND", chunks.last())
        assertTrue(chunks.all { it in setOf("IHDR", "PLTE", "IDAT", "IEND", "sRGB", "iCCP", "gAMA", "cHRM") }, "chunks $chunks")
        assertEquals(shown.width, ImageIO.read(file.toFile()).width)
        // Choose another picture: back to the choice, Back to the picture shown.
        d.model.chooseAnotherPicture()
        d.screen<Screen.ChoosePicture>("choose another") { it.back && it.check }
        d.model.back()
        assertTrue(d.screen<Screen.KeyShown>("back to the picture") === shown)
        d.model.chooseAnotherPicture()
        d.screen<Screen.ChoosePicture>("choose another again")
        // Not an image: a line, still choosing.
        d.model.hideInPicture(dir.resolve("notes.txt").also { Files.writeString(it, "not an image") })
        d.screen<Screen.ChoosePicture>("not a picture") { it.error == PICTURE_NOT_AN_IMAGE }
        // A gallery picture, made at 2048 x 1536: the same key in another picture.
        d.model.hideInGallery(2)
        val again = d.screen<Screen.KeyShown>("another picture", 120_000) { it !== shown && it.picture != null }
        assertEquals(DesktopModel.GALLERY_WIDTH to DesktopModel.GALLERY_HEIGHT, again.width to again.height)
        assertFalse(again.picture!!.contentEquals(shown.picture!!))
        val againFile = dir.resolve("again.png")
        d.model.saveKeyImage(againFile)
        assertTrue(eventually { Files.isRegularFile(againFile) && Files.size(againFile) > 0 }, "image saved")

        d.model.checkEmergencyKey()
        d.screen<Screen.CheckKey>("check") { !it.askPassphrase }
        // Not an image; an image with no key; another vault's key.
        val junk = dir.resolve("notes.txt").also { Files.writeString(it, "not an image") }
        d.model.keyImage(junk)
        formError(d, "This picture doesn't open a vault")
        val blank = dir.resolve("blank.png").also { ImageIO.write(java.awt.image.BufferedImage(300, 300, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", it.toFile()) }
        d.model.keyImage(blank)
        d.await("blank") { it.formError == "This picture doesn't open a vault" && it.screen is Screen.CheckKey }
        d.model.keyImage(otherFile)
        formError(d, "That isn't this vault's key")
        assertTrue(d.state.keyNotSaved, "a failed check keeps the flag")
        // Back to the key, then the real one (a drop goes the same way): the first picture
        // passes too, the same key.
        d.model.back()
        d.screen<Screen.KeyShown>("shown again")
        d.model.checkEmergencyKey()
        d.screen<Screen.CheckKey>("check again")
        d.model.keyImage(file)
        val ok = d.screen<Screen.Result>("checked") { it.ok }
        assertEquals("Emergency key checked", ok.title)
        assertEquals("Your vault is ready", ok.hint)
        assertFalse(d.state.keyNotSaved, "a pass clears the flag")
        d.model.done()
        d.await("list") { it.screen == Screen.VaultList }

        // Both devices unlock the vault, either way round; the flag stays cleared. What the
        // phone wrote while it was open there after setup comes over.
        d.lock()
        unlockHosted(d, p)
        assertFalse(d.state.keyNotSaved)
        d.await("the guest's login") { login(it.entries, "guest.example") != null }
        lockBoth(d, p)
        unlockScanned(d, p)
        lockBoth(d, p)

        // The saved pictures and either device open the vault: here, the phone's share.
        val key = EmergencyImages.read(file) as KeyRead.Picture
        val key2 = EmergencyImages.read(againFile) as KeyRead.Picture
        p.approve()
        val at = p.vaults.locate("home")
        KeyShare.fromBytes(at.slot.state!!.share).use { own -> key.key.shareFor(own).destroy(); key2.key.shareFor(own).destroy() }
        at.close(); key.key.destroy(); key2.key.destroy()
    }

    @Test fun keyQrUnderAPassphrase() {
        val d = desk(); val p = phone("Pixel")
        setupTwo(d, p, "longvaultname")
        d.model.makeEmergencyKey(false, "short", "short")
        formError(d, "At least ${uniffi.vulti_ffi.minPassphraseLength()} characters")
        d.model.makeEmergencyKey(false, "a long passphrase", "a long passphrasf")
        formError(d, "Not the same passphrase")
        d.model.makeEmergencyKey(false, "LongVaultName", "LongVaultName")
        formError(d, "Use something other than the vault's name")
        val file = dir.resolve("emergency-key.png")
        val shown = makeAndSave(d, picture = false, passphrase = "correct horse battery", file = file)
        assertTrue(shown.qr!!.startsWith("VULTIK1:"))
        // The saved image is the QR, as the app draws pairing codes.
        assertEquals(shown.qr, QrCodes.decode(file))

        d.model.checkEmergencyKey()
        d.screen<Screen.CheckKey>("check")
        // Scan: something that is not a key, then Cancel back to the check, then the printed QR.
        d.model.scanForCheck()
        d.screen<Screen.Scan>("scan for the check") { it.forKey }
        d.model.scanned("VULTI1:not-a-key")
        d.await("not a key") { it.screen == Screen.CheckKey(picture = false) && it.formError == "That isn't this vault's key" }
        d.model.scanForCheck()
        d.screen<Screen.Scan>("scan again") { it.forKey }
        d.model.back()
        d.screen<Screen.CheckKey>("back to the check") { !it.askPassphrase }
        d.model.scanForCheck()
        d.screen<Screen.Scan>("scan the QR") { it.forKey }
        d.model.scanned(shown.qr!!)
        d.screen<Screen.CheckKey>("asks the passphrase after a scan") { it.askPassphrase }
        d.model.back()
        d.screen<Screen.KeyShown>("shown again")
        d.model.checkEmergencyKey()
        d.screen<Screen.CheckKey>("check by image")
        d.model.keyImage(file)
        d.screen<Screen.CheckKey>("asks the passphrase") { it.askPassphrase }
        d.model.keyPassphrase("not the passphrase")
        formError(d, "Wrong passphrase")
        assertTrue(d.state.keyNotSaved)
        d.model.keyPassphrase("correct horse battery")
        assertEquals("Emergency key checked", d.screen<Screen.Result>("checked") { it.ok }.title)
        assertFalse(d.state.keyNotSaved)
    }

    @Test fun leavingBeforeTheCheckKeepsTheFlagUntilAnExportFromThePhone() {
        val d = desk(); val p = phone("Pixel")
        setupTwo(d, p, "home")
        // Locking before the check (there is no Not now): the key's share is gone.
        d.lock()
        assertFalse(d.state.keyNotSaved)
        d.model.checkEmergencyKey()
        Thread.sleep(200)
        assertTrue(d.state.screen is Screen.Home, "no key screens without the key")

        // After each unlock while the flag holds.
        unlockHosted(d, p)
        assertTrue(d.state.keyNotSaved, "the line after an unlock")
        lockBoth(d, p)

        // The phone exports (participants 1 and 2); the desktop is its one guest.
        val host = p.exportKey("home", null)
        val (step, qr) = p.emergencyQrs.next()
        assertEquals(1, step)
        d.model.startScan(); d.screen<Screen.Scan>("scan")
        d.model.scanned(qr)
        val made = host.next()
        assertTrue(made is Outcome.EmergencyPictureMade, "exported: $made")
        // The host handed the picture key over: the guest offers the same picture choice, with Cancel (no check of its own yet).
        val choice = d.screen<Screen.ChoosePicture>("guest: the picture choice") { !it.hiding }
        assertFalse(choice.check, "the guest's run ends with the check only if the picture is made here")
        assertNull(p.emergencyQrs.poll(), "one guest only")
        // The host's key screens end with no picture made here: the guest says where to make it.
        assertTrue(made.link!!.isHost)
        made.link!!.close()
        val lost = d.screen<Screen.Result>("no picture here") { it.title == NO_PICTURE_MADE }
        assertFalse(lost.ok)
        assertEquals("Make it on Pixel, or export the emergency key again", lost.hint)
        // Nothing to make it with any more.
        d.model.hideInGallery(1)
        Thread.sleep(200)
        assertTrue(d.state.screen is Screen.Result)
        lockOpened(made)
        d.model.done()
        // Both ended unlocked (APP-PROTOCOL.md "Ending unlocked"): the list, then locked for the unlock below.
        d.await("the list after the export") { it.unlocked && it.screen == Screen.VaultList }
        d.lock()

        // The new key opens with the desktop's new share: both unlock, and the epoch moved on, so no line.
        unlockHosted(d, p)
        assertFalse(d.state.keyNotSaved, "the export moved the epoch on")
        lockBoth(d, p)
        // The phone's share opens a picture with the key hidden in it.
        val png = pictureFile(dir, made.picture)
        made.picture.destroy(); made.check?.close()
        val key = (EmergencyImages.read(png) as KeyRead.Picture).key
        p.approve()
        val at = p.vaults.locate("home")
        KeyShare.fromBytes(at.slot.state!!.share).use { own ->
            assertEquals(listOf(1, 2, 4), own.members().map { it.toInt() })
            key.shareFor(own).destroy()
        }
        at.close(); key.destroy()
        // The desktop kept the key's share sealed under it from `emergency_commit`: the picture opens the vault here.
        d.model.startScan(); d.screen<Screen.Scan>("scan the picture")
        d.model.scanImage(png)
        assertFalse(d.screen<Screen.OpenKey>("the picture key").passphrase)
        d.model.openWithKey("", "home")
        assertTrue(d.await("opened with the picture here") { it.unlocked && it.ready }.openedWithKey)
        d.lock()
    }

    /** The phone hosts "Setup with two devices"; the desktop scans and ends unlocked on Save your emergency key. */
    private fun phoneHostsTwo(d: Desk, p: Phone, name: String): Outcome.SetupHosted {
        val host = p.hostSetup(name, 2)
        val qr = p.setupQrs.next()
        d.model.startScan(); d.screen<Screen.Scan>("scan")
        d.model.scanned(qr)
        val hosted = host.next()
        assertTrue(hosted is Outcome.SetupHosted && hosted.emergency != null && hosted.check != null, "phone hosted: $hosted")
        d.screen<Screen.KeyForm>("the desktop, guest, saves the key too")
        // Its own share and the key's opened the vault here, with no link and no emergency line.
        val s = d.state
        assertTrue(s.unlocked, "the guest ends unlocked")
        assertNull(s.linkedTo)
        assertEquals(listOf(1, 2), s.devices.map { it.id })
        assertTrue(s.keyNotSaved, "the guest's flag is set at setup")
        d.model.closeHelp()
        return hosted as Outcome.SetupHosted
    }

    /**
     * Setup hosted here: the phone makes the picture first. The desktop, on
     * the form choice, drops its picture key for "Picture key made on
     * Pixel" with Check key; its check of the phone's picture passes and
     * goes back as `key_checked`; then its key screens end and the
     * connection closes.
     */
    @Test fun aPictureMadeOnThePhoneIsCheckedHere() {
        val d = desk(); val p = phone("Pixel")
        val side = setupTwo(d, p, "home", keepPicture = true)
        val heard = heard(side.link)
        val png = pictureFile(dir, side.picture!!)
        side.link.hidden(true)  // the phone made a picture
        val made = d.screen<Screen.PictureMade>("made on the phone") { it.by == "Pixel" }
        assertTrue(made.check, "setup's key screens end with the check on both devices")
        // No picture choice here any more.
        d.model.makeEmergencyKey(true)
        Thread.sleep(200)
        assertEquals(made, d.state.screen)
        d.model.back()
        Thread.sleep(200)
        assertEquals(made, d.state.screen, "no way out but the check")
        d.model.checkEmergencyKey()
        d.screen<Screen.CheckKey>("the check reads the phone's picture") { it.picture && !it.askPassphrase }
        d.model.back()
        d.screen<Screen.PictureMade>("back to the line")
        d.model.checkEmergencyKey()
        d.screen<Screen.CheckKey>("check again")
        d.model.keyImage(png)
        assertEquals("Emergency key checked", d.screen<Screen.Result>("checked here") { it.ok }.title)
        assertEquals("key_checked:${d.name}", heard.events.next(), "the phone hears the check")
        assertEquals("closed", heard.events.next(), "the host's key screens ended: the connection closes")
        assertFalse(d.state.keyNotSaved)
        side.picture.destroy(); side.link.close()
        d.model.done()
        d.await("unlocked list") { it.screen == Screen.VaultList }
    }

    /**
     * Setup hosted here: the picture is made here first; the phone hears it.
     * A later `picture_made` from the phone changes nothing here (a picture
     * made here is kept). The phone's check ticks here, "Checked on Pixel",
     * and clears this computer's flag.
     */
    @Test fun aPictureMadeHereIsCheckedOnThePhone() {
        val d = desk(); val p = phone("Pixel")
        val side = setupTwo(d, p, "home")
        val heard = heard(side.link)
        val shown = makeAndSave(d, picture = true, passphrase = "", file = dir.resolve("here.png"))
        assertEquals("picture_made:${d.name}", heard.events.next(), "sent once the picture is made")
        side.link.hidden(true)  // the phone made a picture
        Thread.sleep(300)
        assertTrue(d.state.screen === shown, "a picture made here stays")
        // Choose another picture: the same key, and no second picture_made.
        d.model.chooseAnotherPicture()
        d.screen<Screen.ChoosePicture>("choose another") { it.back }
        d.model.hideInGallery(2)
        d.screen<Screen.KeyShown>("another picture", 120_000) { it !== shown && it.picture != null }
        assertTrue(d.state.keyNotSaved)
        side.link.keyChecked()
        val tick = d.screen<Screen.Result>("checked on the phone") { it.ok }
        assertEquals("Emergency key checked", tick.title)
        assertEquals("Checked on Pixel", tick.hint)
        assertTrue(eventually { !d.state.keyNotSaved }, "the phone's check cleared the flag here")
        assertEquals("closed", heard.events.next(), "only one picture_made; then the connection closes")
        side.link.close()
        d.model.done()
        // The flag stays cleared after the next unlock.
        d.lock()
        unlockHosted(d, p)
        assertFalse(d.state.keyNotSaved)
        lockBoth(d, p)
    }

    /**
     * The phone hosts setup; this computer is the guest. The host's key
     * screens end while this computer shows the picture choice with no
     * picture made: "No picture was made here", "Make it on your other device".
     */
    @Test fun theGuestShowsNoPictureWhenTheHostCloses() {
        val d = desk(); val p = phone("Pixel")
        val hosted = phoneHostsTwo(d, p, "home")
        val link = assertNotNull(hosted.link, "the host keeps the connection open")
        assertTrue(link.isHost)
        val heard = heard(link)
        d.model.makeEmergencyKey(true)
        d.screen<Screen.ChoosePicture>("the picture choice") { !it.hiding && it.check }
        link.close()
        val lost = d.screen<Screen.Result>("no picture here") { it.title == NO_PICTURE_MADE }
        assertFalse(lost.ok)
        assertEquals("Make it on your other device", lost.hint)
        assertNull(heard.events.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS), "a host is never told of a close")
        d.model.done()
        d.await("unlocked list") { it.screen == Screen.VaultList }
        assertTrue(d.state.keyNotSaved, "nothing was checked")
        hosted.emergency!!.destroy(); hosted.check!!.close(); hosted.picture?.destroy(); hosted.vault.lock()
    }

    /**
     * The phone hosts setup and makes the picture; this computer, on the
     * form choice, goes to "Picture key made on <phone>" with Check key; the
     * phone's check then ticks here.
     */
    @Test fun theGuestHearsThePictureAndTheCheck() {
        val d = desk(); val p = phone("Pixel")
        val hosted = phoneHostsTwo(d, p, "home")
        val link = hosted.link!!
        val heard = heard(link)
        link.hidden(true)  // the phone made a picture
        val made = d.screen<Screen.PictureMade>("made on the host") { it.by == "Pixel" }
        assertTrue(made.check)
        link.keyChecked()
        assertEquals("Checked on Pixel", d.screen<Screen.Result>("checked on the host") { it.ok }.hint)
        assertTrue(eventually { !d.state.keyNotSaved })
        // The guest's key screens ended: it closed its connection (the host is not told).
        assertNull(heard.events.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS))
        link.close()
        hosted.emergency!!.destroy(); hosted.check!!.close(); hosted.picture?.destroy(); hosted.vault.lock()
        d.model.done()
    }

    /**
     * The phone exports a picture (a two-device vault); this computer, its
     * guest, gets the same picture choice and makes the picture: the host
     * hears `picture_made`, and the guest's run ends with the check, whose
     * pass goes back as `key_checked`.
     */
    @Test fun anExportGuestMakesThePictureAndChecksIt() {
        val d = desk(); val p = phone("Pixel")
        setupTwo(d, p, "home")
        d.model.keySavedElsewhere()
        d.await("list") { it.screen == Screen.VaultList }
        d.lock()
        val host = p.exportKey("home", null)
        val (_, qr) = p.emergencyQrs.next()
        d.model.startScan(); d.screen<Screen.Scan>("scan")
        d.model.scanned(qr)
        val made = host.next()
        assertTrue(made is Outcome.EmergencyPictureMade, "exported: $made")
        val heard = heard(made.link)
        d.screen<Screen.ChoosePicture>("guest: the picture choice") { !it.check }
        d.model.hideInPicture(galleryFile(dir))
        val shown = d.screen<Screen.KeyShown>("made on the guest", 60_000) { it.picture != null }
        assertTrue(shown.check, "an export guest that made the picture in a two-device vault checks it")
        assertEquals("picture_made:${d.name}", heard.events.next())
        // An export guest's picture goes to the host too (the engine's guest link here).
        assertEquals("picture:${d.name}:1", heard.events.next(60), "the host gets the guest's picture")
        val file = dir.resolve("guest-export.png")
        d.model.saveKeyImage(file)
        assertTrue(eventually { Files.isRegularFile(file) && Files.size(file) > 0 })
        assertSentAsJpeg(heard.pictures[1]!!, file)
        d.model.checkEmergencyKey()
        d.screen<Screen.CheckKey>("check") { it.picture }
        d.model.keyImage(file)
        assertEquals("Emergency key checked", d.screen<Screen.Result>("checked on the guest") { it.ok }.title)
        assertEquals("key_checked:${d.name}", heard.events.next())
        // The guest's key screens ended: it closed its connection (a host is not told).
        assertNull(heard.events.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS))
        made.link?.close(); made.check?.close(); made.picture.destroy()
        d.model.done()
    }

    @Test fun theGuestEndsUnlockedWithTheVaultReadable() {
        val d = desk(); val p = phone("Pixel")
        val hosted = phoneHostsTwo(d, p, "home")
        // What the host wrote before the guest's key screens, and what the guest writes now.
        hosted.vault.add("host.example", "u", "fake-host-password", "")
        d.model.keySavedElsewhere()
        d.await("unlocked list") { it.screen == Screen.VaultList && it.ready }
        assertTrue(d.state.unlocked)
        d.add("desk.example", password = "fake-desk-password")
        assertEquals("fake-desk-password", login(d.state.entries, "desk.example")?.password)
        hosted.emergency!!.destroy(); hosted.check!!.close(); hosted.vault.lock()
        d.lock()
        // Both unlock: each side's login is in the vault.
        unlockHosted(d, p)
        d.await("both logins") { login(it.entries, "desk.example") != null && login(it.entries, "host.example") != null }
        assertEquals("fake-host-password", login(d.state.entries, "host.example")?.password)
        lockBoth(d, p)
    }

    @Test fun theGuestShowsTheKeyAndChecksIt() {
        val d = desk(); val p = phone("Pixel")
        val hosted = phoneHostsTwo(d, p, "home")
        val file = dir.resolve("guest-picture.png")
        makeAndSave(d, picture = true, passphrase = "", file = file)
        assertTrue(d.state.unlocked)
        d.model.checkEmergencyKey()
        d.screen<Screen.CheckKey>("check")
        d.model.keyImage(file)
        assertEquals("Emergency key checked", d.screen<Screen.Result>("checked on the guest") { it.ok }.title)
        assertFalse(d.state.keyNotSaved, "the check cleared the open vault's flag")
        d.model.done()
        d.await("unlocked, empty list") { it.screen == Screen.VaultList }
        assertTrue(d.state.unlocked)
        d.lock()
        // The key the guest saved is the host's key too: it passes the phone's check.
        val read = EmergencyImages.read(file) as KeyRead.Picture
        hosted.check!!.check(read.key)
        read.key.destroy()
        hosted.emergency!!.destroy(); hosted.check!!.close(); hosted.vault.lock()

        // Both unlock: the desktop's flag went with its check.
        unlockHosted(d, p)
        assertFalse(d.state.keyNotSaved, "checked on the desktop")
        lockBoth(d, p)
    }

    @Test fun savedOnMyOtherDeviceClearsThisDevicesFlag() {
        val d = desk(); val p = phone("Pixel")
        val hosted = phoneHostsTwo(d, p, "home")
        d.model.keySavedElsewhere()
        d.await("unlocked list") { it.screen == Screen.VaultList }
        assertTrue(d.state.unlocked)
        assertFalse(d.state.keyNotSaved, "\"Saved on my other device\" cleared the open vault's flag")
        d.lock()
        // The phone (which saved nothing) keeps its flag.
        hosted.emergency!!.destroy(); hosted.check!!.close()
        assertTrue(hosted.vault.slot.state!!.keyNotChecked(), "the host keeps its flag")
        hosted.vault.lock()
        unlockHosted(d, p)
        assertFalse(d.state.keyNotSaved, "\"Saved on my other device\" cleared the desktop's flag")
        lockBoth(d, p)
    }

    @Test fun renameATwoDeviceVaultTakesOneScan() {
        val d = desk(); val p = phone("Pixel")
        setupTwo(d, p, "home")
        // The phone kept the desktop's name from the setup's `names`.
        p.approve()
        val at = p.vaults.locate("home")
        assertEquals(d.name, at.slot.state!!.names[1])
        at.close()
        d.model.done()
        d.await("list") { it.screen == Screen.VaultList }
        d.add("keep.com")

        d.model.openSettings(); d.model.openRename()
        d.screen<Screen.Rename>("rename")
        d.model.renameVault("cottage", "cottage")
        val code = d.screen<Screen.ShowCode>("rename code") { it.title == "Scan with another device" }
        val q = p.scan(code.qr)
        val rp = q.next()
        assertTrue(rp is Outcome.Renamed && rp.vault?.slot?.name == "cottage", "the phone renamed, and open ($rp)")
        (rp as Outcome.Renamed).vault!!.lock()
        d.await("renamed after one scan, the list again") { it.unlocked && it.screen == Screen.VaultList && login(it.entries, "keep.com") != null }
        d.lock()

        // The new name opens the vault on both; the old one only the decoy.
        unlockHosted(d, p, name = "cottage")
        d.await("renamed vault") { login(it.entries, "keep.com") != null }
        lockBoth(d, p)
        unlockHosted(d, p, name = "home")
        assertNull(login(d.await("old name") { it.ready }.entries, "keep.com"))
        lockBoth(d, p)
    }

    /** Export emergency key from the list's line: the desktop hosts, the phone scans, and the desktop's key screens end with the check. */
    @Test fun theDesktopExportsTheKeyAndChecksIt() {
        val d = desk(); val p = phone("Pixel")
        setupTwo(d, p, "home")
        d.lock()
        unlockHosted(d, p)
        assertTrue(d.state.keyNotSaved)

        d.model.openExportKey()
        d.screen<Screen.ExportKey>("export form")
        // The same passphrase rules as Make key.
        d.model.makeEmergencyKey(false, "short", "short")
        formError(d, "At least ${uniffi.vulti_ffi.minPassphraseLength()} characters")
        d.model.makeEmergencyKey(true)
        val code = d.screen<Screen.ShowCode>("export code") { it.title == "Scan with your other device" }
        // The vault locked for the export: the phone's link ended.
        assertTrue(eventually { p.link?.linked != true }, "the link ended")
        p.lock()
        val guest = p.scan(code.qr).next()
        assertTrue(guest is Outcome.EmergencyPictureMade, "the phone took part, with the same picture choice: $guest")
        assertNotNull(guest.check, "a two-device vault's guest checks if the picture is made there")
        val heard = heard(guest.link)
        // First the picture to hide the key in; no way back from there.
        val choice = d.screen<Screen.ChoosePicture>("choose the picture")
        assertTrue(choice.check && !choice.back)
        d.model.back()
        Thread.sleep(200)
        assertTrue(d.state.screen is Screen.ChoosePicture, "back stays on the choice")
        d.model.hideInPicture(galleryFile(dir))
        val shown = d.screen<Screen.KeyShown>("the new key", 60_000) { it.picture != null }
        assertTrue(shown.check, "a two-device vault's key is checked")
        assertEquals("picture_made:${d.name}", heard.events.next(), "the guest hears where the picture was made")
        // The export's host (the engine's link here) sends the picture too: the guest checks it and has it whole.
        assertEquals("picture:${d.name}:1", heard.events.next(60), "the guest gets the picture")
        val file = dir.resolve("exported.png")
        d.model.saveKeyImage(file)
        assertTrue(eventually { Files.isRegularFile(file) && Files.size(file) > 0 })
        assertSentAsJpeg(heard.pictures[1]!!, file)
        // No way out but the check.
        d.model.back()
        Thread.sleep(200)
        assertTrue(d.state.screen is Screen.KeyShown, "back stays on the key")
        d.model.checkEmergencyKey()
        d.screen<Screen.CheckKey>("check")
        d.model.keyImage(file)
        assertEquals("Emergency key checked", d.screen<Screen.Result>("checked") { it.ok }.title)
        assertEquals("key_checked:${d.name}", heard.events.next(), "the check passed here goes to the guest")
        // The host's key screens ended: its connections close.
        assertEquals("closed", heard.events.next())
        // The phone was handed the same picture key: the saved picture is a picture of it.
        (EmergencyImages.read(file) as KeyRead.Picture).key.use { assertTrue(it.isKeyOf(guest.picture), "the same picture key on the guest") }
        guest.picture.destroy(); guest.check?.close(); guest.link?.close(); lockOpened(guest)
        d.model.done()
        // Both ended unlocked (APP-PROTOCOL.md "Ending unlocked"): the list, then locked for the unlock below.
        d.await("the list after the check") { it.unlocked && it.screen == Screen.VaultList }
        d.lock()

        // The new key opens with either device's share, and the line is gone.
        unlockHosted(d, p)
        assertFalse(d.state.keyNotSaved)
        lockBoth(d, p)
        val key = EmergencyImages.read(file) as KeyRead.Picture
        p.approve()
        val at = p.vaults.locate("home")
        KeyShare.fromBytes(at.slot.state!!.share).use { own -> key.key.shareFor(own).destroy() }
        at.close(); key.key.destroy()
    }

    /**
     * Export emergency key from the decoy vault, as a picture: the same
     * screens, a picture that passes its check, and nothing saved; the
     * picture opens nothing.
     */
    @Test fun aDecoyPictureExportPassesItsCheckAndOpensNothing() {
        val d = desk(); val p = phone("Pixel")
        setupTwo(d, p, "home")
        d.model.done()
        d.lock()
        p.approve()
        val before = p.vaults.locate("home").let { at -> KeyShare.fromBytes(at.slot.state!!.share).use { it.epoch() }.also { at.close() } }
        // A name that is not the vault's opens the decoy vault.
        unlockHosted(d, p, name = "not the name")

        d.model.openExportKey()
        d.screen<Screen.ExportKey>("export form")
        d.model.makeEmergencyKey(true)
        val code = d.screen<Screen.ShowCode>("export code") { it.title == "Scan with your other device" }
        assertTrue(eventually { p.link?.linked != true }, "the link ended")
        p.lock()
        val guest = p.scan(code.qr).next()
        // The same as from the real vault: the picture key (the decoy one) handed over, the connection open.
        assertTrue(guest is Outcome.EmergencyPictureMade, "the phone took part, with the same picture choice: $guest")
        val heard = heard(guest.link)
        d.screen<Screen.ChoosePicture>("choose the picture") { it.check }
        d.model.hideInPicture(galleryFile(dir))
        d.screen<Screen.KeyShown>("the decoy key", 60_000) { it.picture != null && it.check }
        assertEquals("picture_made:${d.name}", heard.events.next(), "the decoy sends picture_made as the real vault does")
        assertEquals("picture:${d.name}:1", heard.events.next(60), "and the picture")
        val file = dir.resolve("decoy.png")
        d.model.saveKeyImage(file)
        assertTrue(eventually { Files.isRegularFile(file) && Files.size(file) > 0 })
        d.model.checkEmergencyKey()
        d.screen<Screen.CheckKey>("check")
        d.model.keyImage(file)
        assertEquals("Emergency key checked", d.screen<Screen.Result>("the decoy picture passes its check") { it.ok }.title)
        assertEquals("key_checked:${d.name}", heard.events.next(), "and key_checked")
        assertEquals("closed", heard.events.next())
        (EmergencyImages.read(file) as KeyRead.Picture).key.use { assertTrue(it.isKeyOf(guest.picture), "the decoy picture key went to the guest") }
        guest.picture.destroy(); guest.check?.close(); guest.link?.close()
        d.model.done()

        // Nothing was saved: the real vault keeps its epoch, and the picture opens nothing.
        p.approve()
        val at = p.vaults.locate("home")
        val read = EmergencyImages.read(file) as KeyRead.Picture
        KeyShare.fromBytes(at.slot.state!!.share).use { own ->
            assertEquals(before, own.epoch(), "the real vault's share is as it was")
            assertTrue(try { read.key.shareFor(own).destroy(); false } catch (e: uniffi.vulti_ffi.VultiException) { true },
                "the decoy picture opens nothing")
        }
        at.close(); read.key.destroy()
    }

    /** A scanned emergency key's QR, its passphrase and the vault name: the vault opens here alone; then Add device replaces the phone. */
    @Test fun openWithTheKeyThenAddADevice() {
        val d = desk(); val p = phone("Pixel")
        setupTwo(d, p, "home")
        val shown = makeAndSave(d, picture = false, passphrase = "a long example passphrase", file = dir.resolve("key.png"))
        val qr = shown.qr!!
        d.model.checkEmergencyKey()
        d.screen<Screen.CheckKey>("check")
        d.model.scanForCheck()
        d.screen<Screen.Scan>("scan for check")
        d.model.scanned(qr)
        d.screen<Screen.CheckKey>("passphrase") { it.askPassphrase }
        d.model.keyPassphrase("a long example passphrase")
        d.screen<Screen.Result>("checked") { it.ok }
        d.model.done()
        d.add("before.example", "alex", "fake-password-before")
        d.lock()

        // The phone is lost. Scan reads the key: Emergency key, passphrase and name.
        d.model.startScan(); d.screen<Screen.Scan>("scan")
        d.model.scanned(qr)
        assertTrue(d.screen<Screen.OpenKey>("emergency key").passphrase)
        d.model.openWithKey("wrong passphrase", "home")
        assertEquals("Wrong passphrase", d.screen<Screen.Result>("wrong") { !it.ok }.title)
        d.model.done()
        d.model.startScan(); d.screen<Screen.Scan>("scan again")
        d.model.scanned(qr)
        d.screen<Screen.OpenKey>("emergency key again")
        d.model.openWithKey("a long example passphrase", "home")
        val s = d.await("opened") { it.unlocked && it.screen == Screen.VaultList && it.ready }
        assertTrue(s.openedWithKey, "says it was opened with the key")
        assertNull(s.linkedTo)
        assertFalse(s.keyNotSaved)
        assertEquals("fake-password-before", login(s.entries, "before.example")?.password, "the vault reads")
        d.add("opened.example", "alex", "fake-password-opened")

        // Add device: no other device scans, the new phone takes the lost one's place.
        val c = phone("Pixel C")
        d.model.addDevice()
        val code = d.screen<Screen.ShowCode>("new device code") { it.title == "Scan with the new device" }
        val qc = c.scan(code.qr)
        assertTrue(qc.next().let { it is Outcome.AddedHere && lockOpened(it) }, "the new phone joined, and is open")
        // Open with the new share and the new phone's partial, no longer with the key.
        d.await("added: the list again") { it.unlocked && it.screen == Screen.VaultList }
        assertFalse(d.state.openedWithKey)
        d.lock()

        // The desktop and the new phone unlock together; the old phone no longer can.
        unlockHosted(d, c)
        assertEquals(listOf(1, 2), d.state.devices.map { it.id })
        assertNotNull(login(d.state.entries, "opened.example"))
        lockBoth(d, c)
    }

    /** A picture key read from its image on the Scan screen asks only the vault's name. */
    @Test fun aKeyPictureOpensTheVault() {
        val d = desk(); val p = phone("Pixel")
        setupTwo(d, p, "home")
        val file = dir.resolve("picture.png")
        makeAndSave(d, picture = true, passphrase = "", file = file)
        d.model.checkEmergencyKey()
        d.screen<Screen.CheckKey>("check")
        d.model.keyImage(file)
        d.screen<Screen.Result>("checked") { it.ok }
        d.model.done()
        d.lock()

        d.model.startScan(); d.screen<Screen.Scan>("scan")
        d.model.scanImage(file)
        assertFalse(d.screen<Screen.OpenKey>("emergency key").passphrase)
        // Cancel: back home, the key dropped.
        d.model.done()
        d.screen<Screen.Home>("home")
        d.model.openWithKey("", "home")
        Thread.sleep(200)
        assertFalse(d.state.unlocked, "nothing to open after Cancel")

        d.model.startScan(); d.screen<Screen.Scan>("scan again")
        d.model.scanImage(file)
        d.screen<Screen.OpenKey>("emergency key again")
        d.model.openWithKey("", "home")
        assertTrue(d.await("opened") { it.unlocked && it.ready }.openedWithKey)
        d.lock()
        assertFalse(d.state.openedWithKey)
    }

    /**
     * Setup hosted here: the phone makes the picture first and sends it. The
     * desktop's own host link puts the pieces back together, checks them
     * against its picture key and shows the picture as its key, "Made on
     * Pixel"; the phone's next picture (n = 2) replaces it. Save to Files
     * writes it as it came, and its check passes here.
     */
    @Test fun thePhonesPictureComesToTheSetupHost() {
        val d = desk(); val p = phone("Pixel")
        val side = setupTwo(d, p, "home", keepPicture = true)
        val heard = heard(side.link)
        side.link.hidden(true)  // the phone made a picture
        assertTrue(d.screen<Screen.PictureMade>("made on the phone") { it.by == "Pixel" }.receiving, "Receiving the picture")
        phoneSends(d, side.link, side.picture!!, index = 1, n = 1)
        val png = phoneSends(d, side.link, side.picture, index = 2, n = 2)
        receivedThenChecked(d, png, heard)
        side.picture.destroy(); side.link.close()
        d.model.done()
    }

    /**
     * The phone hosts setup, makes the picture and sends it: this computer,
     * its guest (the engine's link), shows it as its key, "Made on Pixel";
     * n = 2 replaces it; saved as it came, its check passes here.
     */
    @Test fun thePhonesPictureComesToTheGuest() {
        val d = desk(); val p = phone("Pixel")
        val hosted = phoneHostsTwo(d, p, "home")
        val link = hosted.link!!
        val heard = heard(link)
        link.hidden(true)  // the phone made a picture
        assertTrue(d.screen<Screen.PictureMade>("made on the host") { it.by == "Pixel" }.receiving, "Receiving the picture")
        phoneSends(d, link, hosted.picture!!, index = 1, n = 1)
        val png = phoneSends(d, link, hosted.picture!!, index = 2, n = 2)
        receivedThenChecked(d, png, null)
        link.close()
        hosted.emergency!!.destroy(); hosted.check!!.close(); hosted.picture?.destroy(); hosted.vault.lock()
        d.model.done()
    }

    /**
     * A picture made here, as another device got it ([sent]): a JPEG of the
     * PNG Save to Files wrote ([saved]), the same size in pixels and far
     * smaller. The engine's link reports it only once it read this vault's
     * picture key out of it (isKeyOf).
     */
    private fun assertSentAsJpeg(sent: ByteArray, saved: java.nio.file.Path) {
        val png = Files.readAllBytes(saved)
        assertTrue(EmergencyImages.isPng(png), "Save to Files writes the maker's PNG")
        assertTrue(sent.size > 2 && sent[0] == 0xFF.toByte() && sent[1] == 0xD8.toByte(), "the other device gets a JPEG")
        assertTrue(sent.size * 2 < png.size, "and a much smaller one: ${sent.size} against ${png.size} bytes")
        val a = javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(sent)); val b = javax.imageio.ImageIO.read(saved.toFile())
        assertEquals(b.width to b.height, a.width to a.height, "of the same picture")
    }

    /** On a received picture [png]: no other picture, Save to Files writes it byte for byte, and its check passes (the phone hears it, when [heard]). */
    private fun receivedThenChecked(d: Desk, png: ByteArray, heard: Heard?) {
        d.model.chooseAnotherPicture()
        Thread.sleep(200)
        assertTrue((d.state.screen as? Screen.KeyShown)?.madeOn == "Pixel", "no other picture here")
        val file = dir.resolve("received.png")
        d.model.saveKeyImage(file)
        assertTrue(eventually { Files.isRegularFile(file) && Files.readAllBytes(file).contentEquals(png) }, "saved as it came")
        d.model.checkEmergencyKey()
        d.screen<Screen.CheckKey>("the check reads a picture") { it.picture && !it.askPassphrase }
        d.model.back()
        d.screen<Screen.KeyShown>("back to the received picture") { it.png.contentEquals(png) }
        d.model.checkEmergencyKey()
        d.screen<Screen.CheckKey>("check again")
        d.model.keyImage(file)
        assertEquals("Emergency key checked", d.screen<Screen.Result>("checked here") { it.ok }.title)
        if (heard != null) assertEquals("key_checked:${d.name}", heard.events.next(), "the phone hears the check")
        assertFalse(d.state.keyNotSaved)
    }

    /**
     * Setup hosted here: the picture is made here; the desktop's host link
     * sends it to the phone in pieces, as a JPEG of the PNG Save to Files
     * writes, which the phone puts back together; Choose another picture
     * sends n = 2, which replaces it there.
     */
    @Test fun aPictureMadeHereGoesToThePhoneWhole() {
        val d = desk(); val p = phone("Pixel")
        val side = setupTwo(d, p, "home", keepPicture = true)
        val heard = heard(side.link)
        val file = dir.resolve("here.png")
        val shown = makeAndSave(d, picture = true, passphrase = "", file = file)
        assertEquals("picture_made:${d.name}", heard.events.next())
        assertEquals("picture:${d.name}:1", heard.events.next(60), "the phone has the picture")
        val sent = heard.pictures[1]!!
        assertTrue(sent.size > KeyLink.PIECE, "several pieces: ${sent.size} bytes")
        assertSentAsJpeg(sent, file)
        assertTrue(Files.readAllBytes(file).contentEquals(shown.png), "Save to Files writes the shown key's PNG")
        // Choose another picture: n = 2.
        d.model.chooseAnotherPicture()
        d.screen<Screen.ChoosePicture>("choose another") { it.back }
        d.model.hideInGallery(2)
        d.screen<Screen.KeyShown>("another picture", 120_000) { it !== shown && it.picture != null }
        val again = dir.resolve("again.png")
        d.model.saveKeyImage(again)
        assertTrue(eventually { Files.isRegularFile(again) && Files.size(again) > 0 })
        assertEquals("picture:${d.name}:2", heard.events.next(120), "the phone has the other picture")
        assertSentAsJpeg(heard.pictures[2]!!, again)
        assertFalse(heard.pictures[2]!!.contentEquals(sent))
        side.link.keyChecked()
        assertEquals("Checked on Pixel", d.screen<Screen.Result>("checked on the phone") { it.ok }.hint)
        assertEquals("closed", heard.events.next())
        side.picture!!.destroy(); side.link.close()
        d.model.done()
    }

    /**
     * The desktop's setup host link alone, with two guests: each guest's
     * message goes on, unchanged, to the other; pieces from the guest that
     * made the picture first are put back together and checked (a skipped
     * or repeated `seq`, a picture past 16 MiB, or a picture of another key
     * shows nothing; a lower `n` is ignored); its own picture goes to both
     * guests in pieces of at most PIECE bytes.
     */
    @Test fun theSetupHostLinkPassesOnAndPutsPicturesTogether() {
        val key = uniffi.vulti_ffi.HiddenPicture()
        val other = uniffi.vulti_ffi.HiddenPicture()
        val a = Any(); val b = Any()
        val toA = java.util.concurrent.LinkedBlockingQueue<com.vulti.engine.JsonObject>()
        val toB = java.util.concurrent.LinkedBlockingQueue<com.vulti.engine.JsonObject>()
        var from: ((Any, com.vulti.engine.JsonObject) -> Unit)? = null
        var shut = false
        val link = HostKeyLink({ listOf(a to { m: com.vulti.engine.JsonObject -> toA.put(m) }, b to { m: com.vulti.engine.JsonObject -> toB.put(m) }) },
            { on, _ -> from = on }, { shut = true }, key)
        val events = java.util.concurrent.LinkedBlockingQueue<String>()
        val got = java.util.concurrent.ConcurrentHashMap<Int, ByteArray>()
        link.start(object : KeyLink.Listener {
            override fun onPictureMade(by: String) { events.put("picture_made:$by") }
            override fun onKeyChecked(by: String) { events.put("key_checked:$by") }
            override fun onPicture(by: String, n: Int, png: ByteArray, pixels: EmergencyImages.Pixels) { got[n] = png; events.put("picture:$by:$n") }
        })
        val fromA = { m: com.vulti.engine.JsonObject -> from!!(a, m) }
        try {
            // A picture before any picture_made is not taken.
            val png1 = Files.readAllBytes(pictureFile(dir, key, 1))
            KeyLink.pieces("A", 1, png1).forEach(fromA)
            fromA(KeyLink.pictureMade("A"))
            assertEquals("picture_made:A", events.next())
            // Passed on to B only, unchanged.
            assertEquals(KeyLink.pictureMade("A"), toB.drainedUntil { it["t"] == "picture_made" })
            assertTrue(toA.none { it["t"] == "picture_made" }, "never back to the guest it came from")
            // A seq skipped: that n is dropped, even with its last piece.
            val p1 = KeyLink.pieces("A", 1, png1)
            assertTrue(p1.size > 1, "several pieces")
            fromA(p1[0]); fromA(p1[2]); p1.drop(3).forEach(fromA)
            // A seq repeated: n = 2 is dropped.
            val p2 = KeyLink.pieces("A", 2, png1)
            fromA(p2[0]); fromA(p2[0]); p2.drop(1).forEach(fromA)
            // Past 16 MiB: n = 3 is dropped.
            fromA(mapOf("t" to "picture", "by" to "A", "n" to 3L, "seq" to 0L, "last" to true,
                "data" to com.vulti.engine.B64.encode(ByteArray(KeyLink.MAX_PICTURE + 1))))
            // A picture of another key: whole, but not shown.
            KeyLink.pieces("A", 4, Files.readAllBytes(pictureFile(dir, other, 1))).forEach(fromA)
            // From a device other than the one that made it first: not taken.
            KeyLink.pieces("B", 5, png1).forEach { from!!(b, it) }
            // A whole picture of this key: shown, as it came.
            KeyLink.pieces("A", 6, png1).forEach(fromA)
            assertEquals("picture:A:6", events.next(60))
            assertTrue(got[6]!!.contentEquals(png1))
            // A lower n than the last whole one: ignored; a higher one replaces it.
            KeyLink.pieces("A", 5, png1).forEach(fromA)
            val png2 = Files.readAllBytes(pictureFile(dir, key, 2))
            KeyLink.pieces("A", 7, png2).forEach(fromA)
            assertEquals("picture:A:7", events.next(60), "only n = 6 and 7 were shown")
            assertTrue(got[7]!!.contentEquals(png2))
            // Every piece went on to B as it came, in order.
            val relayed = mutableListOf<com.vulti.engine.JsonObject>()
            assertTrue(eventually { toB.drainTo(relayed); relayed.count { it["t"] == "picture" && it["n"] == 7L && it["last"] == true } == 1 })
            val sevens = relayed.filter { it["t"] == "picture" && it["n"] == 7L }
            assertEquals(KeyLink.pieces("A", 7, png2), sevens, "passed on unchanged")
            fromA(KeyLink.keyChecked("A"))
            assertEquals("key_checked:A", events.next())
            assertNull(events.poll(300, java.util.concurrent.TimeUnit.MILLISECONDS), "nothing else was shown")
        } finally {
            link.close()
            key.destroy(); other.destroy()
        }
        assertTrue(eventually { shut }, "close closes every connection")
    }

    /**
     * The setup host link's own picture: nothing before a picture is made
     * here; then pieces to every guest, `n` = 1, 2, each picture's pieces
     * together and in `seq` order, `last` on the final one.
     */
    @Test fun theSetupHostLinkSendsItsOwnPictureInPieces() {
        val key = uniffi.vulti_ffi.HiddenPicture()
        val a = Any(); val b = Any()
        val toA = java.util.concurrent.LinkedBlockingQueue<com.vulti.engine.JsonObject>()
        val toB = java.util.concurrent.LinkedBlockingQueue<com.vulti.engine.JsonObject>()
        val link = HostKeyLink({ listOf(a to { m: com.vulti.engine.JsonObject -> toA.put(m) }, b to { m: com.vulti.engine.JsonObject -> toB.put(m) }) },
            { _, _ -> }, {}, key)
        link.start(object : KeyLink.Listener {
            override fun onPictureMade(by: String) {}
            override fun onKeyChecked(by: String) {}
        })
        try {
            val png1 = Files.readAllBytes(pictureFile(dir, key, 1))
            val png2 = Files.readAllBytes(pictureFile(dir, key, 2))
            assertEquals(0, link.sendPicture("Desk", png1), "no picture made here yet")
            link.startHiding()
            link.pictureMade("Desk")
            assertEquals(1, link.sendPicture("Desk", png1))
            link.startHiding()
            assertEquals(2, link.sendPicture("Desk", png2))
            for (q in listOf(toA, toB)) {
                assertEquals(KeyLink.pictureMade("Desk"), q.next())
                for ((n, png) in listOf(1 to png1, 2 to png2)) {
                    val pieces = KeyLink.pieces("Desk", n, png)
                    assertTrue(pieces.size > 1)
                    val out = java.io.ByteArrayOutputStream()
                    for ((i, want) in pieces.withIndex()) {
                        val m = q.next()
                        assertEquals(want, m)
                        assertEquals(setOf("t", "by", "n", "seq", "last", "data"), m.keys)
                        assertEquals(i.toLong(), m["seq"]); assertEquals(i == pieces.size - 1, m["last"])
                        val data = com.vulti.engine.B64.decode(m["data"] as String)
                        assertTrue(data.size <= KeyLink.PIECE)
                        out.write(data)
                    }
                    assertTrue(out.toByteArray().contentEquals(png), "n = $n whole")
                }
            }
        } finally {
            link.close(); key.destroy()
        }
    }

    /**
     * Not settled until every device has the picture (APP-PROTOCOL.md "The
     * picture on every device"): the host's own picture `n` = 1 waits for
     * both guests' `picture_got`; then `picture_everywhere` to both, once,
     * and Done here. Another picture waits again; a guest gone is counted
     * without it.
     */
    @Test fun theSetupHostLinkWaitsForEveryDevice() {
        val key = uniffi.vulti_ffi.HiddenPicture()
        val a = Any(); val b = Any()
        val toA = java.util.concurrent.LinkedBlockingQueue<com.vulti.engine.JsonObject>()
        val toB = java.util.concurrent.LinkedBlockingQueue<com.vulti.engine.JsonObject>()
        var guests = listOf(a, b)
        var from: ((Any, com.vulti.engine.JsonObject) -> Unit)? = null
        var gone: (() -> Unit)? = null
        val link = HostKeyLink({ guests.map { g -> g to { m: com.vulti.engine.JsonObject -> (if (g === a) toA else toB).put(m) } } },
            { on, off -> from = on; gone = off }, {}, key)
        val everywhere = java.util.concurrent.LinkedBlockingQueue<Int>()
        link.start(object : KeyLink.Listener {
            override fun onPictureMade(by: String) {}
            override fun onKeyChecked(by: String) {}
            override fun onEverywhere(n: Int) { everywhere.put(n) }
        })
        fun got(g: Any, n: Long) = from!!(g, mapOf("t" to "picture_got", "by" to "G", "n" to n))
        fun everywhereTo(q: java.util.concurrent.LinkedBlockingQueue<com.vulti.engine.JsonObject>) =
            q.drainedUntil { it["t"] == "picture_everywhere" }["n"]
        try {
            val png = Files.readAllBytes(pictureFile(dir, key, 1))
            link.startHiding(); link.pictureMade("Desk")
            assertFalse(link.settled, "no picture yet")
            assertEquals(1, link.sendPicture("Desk", png))
            assertFalse(link.settled, "no guest has it")
            got(a, 1)
            assertFalse(link.settled, "one guest has it")
            assertTrue(toB.none { it["t"] == "picture_got" }, "picture_got is not passed on")
            got(b, 1)
            assertEquals(1, everywhere.poll(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(link.settled)
            assertEquals(1L, everywhereTo(toA)); assertEquals(1L, everywhereTo(toB))
            // Another picture: waiting again; B leaves, A has it.
            assertEquals(2, link.sendPicture("Desk", png))
            assertFalse(link.settled)
            got(a, 2)
            assertFalse(link.settled, "B has not got n = 2")
            guests = listOf(a); gone!!()
            assertEquals(2, everywhere.poll(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(link.settled)
            assertNull(everywhere.poll(300, java.util.concurrent.TimeUnit.MILLISECONDS), "once per n")
        } finally {
            link.close(); key.destroy()
        }
    }

    /** Takes from this queue until [cond] holds; that message. */
    private fun java.util.concurrent.LinkedBlockingQueue<com.vulti.engine.JsonObject>.drainedUntil(cond: (com.vulti.engine.JsonObject) -> Boolean): com.vulti.engine.JsonObject {
        while (true) { val m = next(); if (cond(m)) return m }
    }

    @Test fun aThirdDeviceJoinsATwoDeviceVault() {
        val d = desk(); val p = phone("Pixel")
        setupTwo(d, p, "home")
        d.model.done()
        d.lock()

        // The phone hosts Add device, the desktop is the other device, the new phone takes id 3.
        val c = phone("Pixel C")
        val host = p.addDevice("home")
        val (_, qr1) = p.addQrs.next()
        d.model.startScan(); d.screen<Screen.Scan>("scan")
        d.model.scanned(qr1)
        d.screen<Screen.Busy>("adding a device") { it.title == "Adding a device" }
        val (_, qr2) = p.addQrs.next()
        val qc = c.scan(qr2)
        val added = host.next()
        assertTrue(added is Outcome.AddedDevice && added.deviceId == 3 && lockOpened(added), "added: $added")
        assertTrue(qc.next().let { it is Outcome.AddedHere && lockOpened(it) })
        d.await("survivor done: the list") { it.unlocked && it.screen == Screen.VaultList }
        d.lock()

        // A three-device vault now, with no flag; the new phone unlocks with the desktop.
        unlockHosted(d, c)
        assertEquals(listOf(1, 2, 3), d.state.devices.map { it.id })
        assertFalse(d.state.keyNotSaved)
        lockBoth(d, c)
    }
}
