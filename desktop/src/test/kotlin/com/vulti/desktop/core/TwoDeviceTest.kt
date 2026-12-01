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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TwoDeviceTest : LoopbackHarness() {
    private val dir: Path = Files.createTempDirectory("vkey")

    @AfterTest fun deleteDir() = Fs.deleteTree(dir)

    /** Unlock, the name, Create vault with Two devices, the phone scans. The desktop ends unlocked on Save your emergency key. */
    private fun setupTwo(d: Desk, p: Phone, name: String) {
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
        } finally { at.close() }
        em.destroy(); o.check!!.close(); opened.lock()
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
    }

    /** Make key, Save to Files to [file]: the shown key. */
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
        // Back to the key, then the real one (a drop goes the same way).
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
        // The desktop shows the key too, with Done instead of Check key.
        val shown = d.screen<Screen.KeyShown>("guest shows the key") { it.picture != null }
        assertFalse(shown.check, "the host runs the check")
        val shownPicture = shown.picture!!
        assertNull(p.emergencyQrs.poll(), "one guest only")
        d.model.anotherKeyPicture()
        val other = d.screen<Screen.KeyShown>("another") { it !== shown && it.picture != null }
        assertFalse(other.picture!!.contentEquals(shownPicture), "Another draws it anew")
        d.model.done()

        // The new key opens with the desktop's new share: both unlock, and the epoch moved on, so no line.
        unlockHosted(d, p)
        assertFalse(d.state.keyNotSaved, "the export moved the epoch on")
        lockBoth(d, p)
        val picture = made.picture
        val size = uniffi.vulti_ffi.emergencyPictureSize()
        val key = EmergencyKey.fromPicture(picture.render(size), size, size)
        p.approve()
        val at = p.vaults.locate("home")
        KeyShare.fromBytes(at.slot.state!!.share).use { own ->
            assertEquals(listOf(1, 2, 4), own.members().map { it.toInt() })
            key.shareFor(own).destroy()
        }
        // The picture the desktop showed is the same key.
        val theirs = EmergencyKey.fromPicture(shownPicture, size, size)
        KeyShare.fromBytes(at.slot.state!!.share).use { own -> theirs.shareFor(own).destroy() }
        at.close(); key.destroy(); theirs.destroy()
        made.check?.close()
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
        assertTrue(q.next() is Outcome.Renamed, "the phone renamed")
        val r = d.screen<Screen.Result>("renamed after one scan") { it.ok }
        assertEquals("Unlock with cottage from now on", r.hint)
        assertFalse(d.state.unlocked)
        d.model.done()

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
        assertFalse(guest is Outcome.Failed, "the phone took part: $guest")
        val shown = d.screen<Screen.KeyShown>("the new key") { it.picture != null }
        assertTrue(shown.check, "a two-device vault's key is checked")
        val file = dir.resolve("exported.png")
        d.model.saveKeyImage(file)
        assertTrue(eventually { Files.isRegularFile(file) && Files.size(file) > 0 })
        // No way out but the check.
        d.model.back()
        Thread.sleep(200)
        assertTrue(d.state.screen is Screen.KeyShown, "back stays on the key")
        d.model.checkEmergencyKey()
        d.screen<Screen.CheckKey>("check")
        d.model.keyImage(file)
        assertEquals("Emergency key checked", d.screen<Screen.Result>("checked") { it.ok }.title)
        d.model.done()

        // The new key opens with either device's share, and the line is gone.
        unlockHosted(d, p)
        assertFalse(d.state.keyNotSaved)
        lockBoth(d, p)
        val key = EmergencyImages.read(file) as KeyRead.Picture
        p.approve()
        val at = p.vaults.locate("home")
        KeyShare.fromBytes(at.slot.state!!.share).use { own -> key.key.shareFor(own).destroy() }
        at.close(); key.key.destroy()
        (guest as? Outcome.EmergencyPictureMade)?.check?.close()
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
        assertTrue(qc.next() is Outcome.AddedHere, "the new phone joined")
        val done = d.screen<Screen.Result>("added") { it.ok }
        assertEquals("Now export a new emergency key with both devices", done.hint)
        d.model.done()
        d.await("locked after Add device") { !it.unlocked }
        assertFalse(d.state.openedWithKey)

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
        assertTrue(added is Outcome.AddedDevice && added.deviceId == 3, "added: $added")
        assertTrue(qc.next() is Outcome.AddedHere)
        assertEquals("Device added", d.screen<Screen.Result>("survivor done") { it.ok }.title)
        d.model.done()

        // A three-device vault now, with no flag; the new phone unlocks with the desktop.
        unlockHosted(d, c)
        assertEquals(listOf(1, 2, 3), d.state.devices.map { it.id })
        assertFalse(d.state.keyNotSaved)
        lockBoth(d, c)
    }
}
