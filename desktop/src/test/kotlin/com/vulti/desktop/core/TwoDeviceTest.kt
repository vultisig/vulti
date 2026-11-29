// Two-device vaults (docs/SPEC.md 6.21) over loopback: the desktop hosts the
// setup with one phone running the real Android engine, shows the emergency
// key, checks it read back from the saved image, keeps the "key not
// checked" flag until then, and takes part in a phone's export and Add
// device as the other device of the vault.
package com.vulti.desktop.core

import com.vulti.engine.Outcome
import uniffi.vulti_ffi.EmergencyKey
import uniffi.vulti_ffi.KeyShare
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TwoDeviceTest {
    private val net = LocalNet()
    private val desks = mutableListOf<Desk>()
    private val phones = mutableListOf<Phone>()
    private val dir: Path = Files.createTempDirectory("vkey")

    private fun desk(name: String = "Test PC", on: LocalNet = net) = Desk(on, name).also { desks += it }
    private fun phone(name: String, on: LocalNet = net) = Phone(name, on).also { phones += it }

    @AfterTest fun tearDown() {
        phones.forEach { it.auto.stop(); it.lock() }
        desks.forEach { it.close() }
        Fs.deleteTree(dir)
    }

    /** Unlock, the name, Create vault with Two devices, the phone scans. The desktop ends unlocked on Save your emergency key. */
    private fun setupTwo(d: Desk, p: Phone, name: String) {
        d.model.startUnlock()
        d.screen<Screen.VaultName>("vault name")
        d.model.unlock(name)
        d.screen<Screen.NoVault>("no vault")
        d.model.createVault(name, twoDevices = true)
        val code = d.screen<Screen.ShowCode>("phone code") { it.title == "Scan with your phone" }
        val q = p.scan(code.qr)
        val o = q.next()
        assertTrue(o is Outcome.SetupDone, "phone set up: $o")
        d.screen<Screen.KeyForm>("save your emergency key")
        val s = d.state
        assertTrue(s.unlocked)
        assertEquals(1, s.deviceId)
        assertEquals(listOf(1, 2), s.devices.map { it.id }, "a two-device vault")
        assertTrue(s.keyNotSaved, "the flag is set at setup")
        d.model.closeHelp()
    }

    private fun unlockHosted(d: Desk, p: Phone, name: String) {
        d.model.startUnlock()
        d.screen<Screen.VaultName>("vault name")
        d.model.unlock(name)
        val code = d.screen<Screen.ShowCode>("unlock code") { it.title == "Scan with your other device" }
        val q = p.scan(code.qr)
        assertTrue(p.adopt(q.next()), "phone unlocked")
        d.await("linked") { it.screen == Screen.VaultList && it.linkedTo == p.name && it.ready }
    }

    private fun lockBoth(d: Desk, p: Phone) {
        d.model.lock()
        d.screen<Screen.Home>("locked")
        assertTrue(eventually { p.link?.linked != true }, "the phone's link ended")
        p.lock()
    }

    /** Make key, Save image to [file]: the shown key. */
    private fun makeAndSave(d: Desk, picture: Boolean, passphrase: String, file: Path): Screen.KeyShown {
        d.model.makeEmergencyKey(picture, passphrase, passphrase)
        val shown = d.screen<Screen.KeyShown>("the key") { (it.picture != null) == picture }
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
        assertEquals(uniffi.vulti_ffi.emergencyPictureSize().toInt(), shown.size)
        // The PNG holds the image and nothing else.
        val png = Files.readAllBytes(file)
        val chunks = EmergencyImages.chunks(png)
        assertEquals("IHDR", chunks.first()); assertEquals("IEND", chunks.last())
        assertTrue(chunks.all { it in setOf("IHDR", "PLTE", "IDAT", "IEND", "sRGB", "iCCP", "gAMA", "cHRM") }, "chunks $chunks")
        assertEquals(shown.size, ImageIO.read(file.toFile()).width)
        // Another: the same key drawn again.
        d.model.anotherKeyPicture()
        d.await("another picture") { (it.screen as? Screen.KeyShown)?.let { s -> s !== shown && s.picture != null } == true }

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
        // Show key again, then the real one (a drop goes the same way).
        d.model.showKeyAgain()
        d.screen<Screen.KeyShown>("shown again")
        d.model.checkEmergencyKey()
        d.screen<Screen.CheckKey>("check again")
        d.model.keyImage(file)
        val ok = d.screen<Screen.Result>("checked") { it.ok }
        assertEquals("Emergency key checked", ok.title)
        assertEquals("Keep it away from your devices.", ok.hint)
        assertFalse(d.state.keyNotSaved, "a pass clears the flag")
        d.model.done()
        d.await("list") { it.screen == Screen.VaultList }

        // Both devices unlock the vault, either way round; the flag stays cleared.
        d.model.lock(); d.screen<Screen.Home>("locked")
        unlockHosted(d, p, "home")
        assertFalse(d.state.keyNotSaved)
        lockBoth(d, p)
        val q = p.host("home")
        val qr = p.qrs.next()
        d.model.startScan(); d.screen<Screen.Scan>("scan")
        d.model.scanned(qr)
        assertTrue(p.adopt(q.next()), "phone unlocked as host")
        d.await("linked as guest") { it.screen == Screen.VaultList && it.linkedTo == p.name && it.ready }
        lockBoth(d, p)

        // The saved picture and either device open the vault: here, the phone's share.
        val key = EmergencyImages.read(file) as KeyRead.Picture
        p.approve()
        val at = p.vaults.locate("home")
        KeyShare.fromBytes(at.slot.state!!.share).use { own -> key.key.shareFor(own).destroy() }
        at.close(); key.key.destroy()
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
        d.model.keyImage(file)
        d.screen<Screen.CheckKey>("asks the passphrase") { it.askPassphrase }
        d.model.keyPassphrase("not the passphrase")
        formError(d, "Wrong passphrase")
        assertTrue(d.state.keyNotSaved)
        d.model.keyPassphrase("correct horse battery")
        assertEquals("Emergency key checked", d.screen<Screen.Result>("checked") { it.ok }.title)
        assertFalse(d.state.keyNotSaved)
    }

    @Test fun notNowKeepsTheFlagUntilAnExportFromThePhone() {
        val d = desk(); val p = phone("Pixel")
        setupTwo(d, p, "home")
        // Not now: the key's share is gone; the list says the key is not saved.
        d.model.done()
        val list = d.await("list") { it.screen == Screen.VaultList }
        assertTrue(list.keyNotSaved)
        d.model.checkEmergencyKey()
        Thread.sleep(200)
        assertEquals(Screen.VaultList, d.state.screen, "no key screens without the key")
        d.model.lock(); d.screen<Screen.Home>("locked")
        assertFalse(d.state.keyNotSaved)

        // After each unlock while the flag holds.
        unlockHosted(d, p, "home")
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
        assertEquals("Emergency key made", d.screen<Screen.Result>("guest done") { it.ok }.title)
        assertNull(p.emergencyQrs.poll(), "one guest only")
        d.model.done()

        // The new key opens with the desktop's new share: both unlock, and the epoch moved on, so no line.
        unlockHosted(d, p, "home")
        assertFalse(d.state.keyNotSaved, "the export moved the epoch on")
        lockBoth(d, p)
        val picture = (made as Outcome.EmergencyPictureMade).picture
        val size = uniffi.vulti_ffi.emergencyPictureSize()
        val key = EmergencyKey.fromPicture(picture.render(size), size, size)
        p.approve()
        val at = p.vaults.locate("home")
        KeyShare.fromBytes(at.slot.state!!.share).use { own ->
            assertEquals(listOf(1, 2, 4), own.members().map { it.toInt() })
            key.shareFor(own).destroy()
        }
        at.close(); key.destroy()
        made.check?.close()
    }

    @Test fun aThirdDeviceJoinsATwoDeviceVault() {
        val d = desk(); val p = phone("Pixel")
        setupTwo(d, p, "home")
        d.model.done()
        d.model.lock(); d.screen<Screen.Home>("locked")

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
        assertTrue(added is Outcome.AddedDevice && added.deviceId == 3, "added: $added")
        assertTrue(qc.next() is Outcome.AddedHere)
        assertEquals("Device added", d.screen<Screen.Result>("survivor done") { it.ok }.title)
        d.model.done()

        // A three-device vault now, with no flag; the new phone unlocks with the desktop.
        unlockHosted(d, c, "home")
        assertEquals(listOf(1, 2, 3), d.state.devices.map { it.id })
        assertFalse(d.state.keyNotSaved)
        lockBoth(d, c)
    }
}
