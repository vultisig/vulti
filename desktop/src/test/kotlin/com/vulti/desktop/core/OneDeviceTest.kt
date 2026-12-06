// One-device vaults on the desktop (docs/SPEC.md 6.27; docs/APP-UI.md
// "Adding a vault", One device): setup here alone with a QR code and a
// picture key, both checked before anything is saved; Unlock opens with the
// key; Make a new code and key replaces both; Rename moves it here alone; and
// Restore on a new device brings it back from a backup and both keys.
package com.vulti.desktop.core

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OneDeviceTest : LoopbackHarness() {
    private val dir: Path = Files.createTempDirectory("vone")
    private val pass = "correct horse battery"

    @AfterTest fun deleteDir() = Fs.deleteTree(dir)

    /** The key shown, saved with Save to Files. */
    private fun save(d: Desk, name: String): Path {
        val f = dir.resolve(name)
        d.model.saveKeyImage(f)
        assertTrue(eventually { Files.exists(f) }, "$name saved")
        return f
    }

    /** From "Your QR code" to both keys checked: the QR code, then the picture key, then their checks. Returns (QR file, picture file). */
    private fun makeKeys(d: Desk, tag: String): Pair<Path, Path> {
        d.screen<Screen.KeyForm>("your QR code")
        assertEquals(OneStep.QR, d.state.oneStep)
        d.model.makeEmergencyKey(false, pass, pass)
        d.screen<Screen.KeyShown>("the QR code") { it.qr != null }
        val qr = save(d, "$tag-qr.png")
        d.model.nextKey()
        d.screen<Screen.ChoosePicture>("the picture key's picture")
        assertEquals(OneStep.PICTURE, d.state.oneStep)
        d.model.hideInGallery(1)
        d.screen<Screen.KeyShown>("the picture key", 60_000) { it.picture != null }
        val picture = save(d, "$tag-picture.png")
        d.model.nextKey()
        d.screen<Screen.CheckKey>("check the QR code") { !it.picture }
        assertEquals(OneStep.CHECK_QR, d.state.oneStep)
        // The wrong kind of key is refused, by name.
        d.model.keyImage(picture)
        d.await("the picture refused") { it.formError == "That's your picture key. Check your QR code here." }
        d.model.keyImage(qr)
        d.screen<Screen.CheckKey>("its passphrase") { it.askPassphrase }
        d.model.keyPassphrase(pass)
        d.screen<Screen.CheckKey>("check the picture key") { it.picture && !it.askPassphrase }
        assertEquals(OneStep.CHECK_PICTURE, d.state.oneStep)
        d.model.keyImage(picture)
        return qr to picture
    }

    @Test
    fun setUpOpenWithTheKeyMakeNewKeysAndRestoreOnANewDevice() {
        val d = desk()
        d.model.startUnlock()
        d.screen<Screen.VaultName>("vault name")
        d.model.unlock("solo")
        d.screen<Screen.NoVault>("no vault")
        d.model.createVault("solo", twoDevices = false, oneDevice = true)
        val (qr, picture) = makeKeys(d, "first")

        // Saved only now, and open: Back up your vault, then Add a second device.
        d.screen<Screen.KeepBackup>("back up your vault")
        val s = d.state
        assertTrue(s.unlocked && s.oneDevice && s.openedWithKey, "open, one device, with the key held")
        val backup = dir.resolve("solo.vultibackup")
        d.model.saveBackup(backup, false)
        d.screen<Screen.SecondDevice>("add a second device")
        d.model.done()
        d.screen<Screen.VaultList>("the list")
        assertFalse(d.state.backupDue, "just backed up")
        d.add("bank.example", "me", "pw-1")
        d.model.back()
        d.lock()

        // Locked: Unlock opens with the key; the hint says so.
        assertTrue(d.await("main is one device") { it.mainOneDevice }.mainOneDevice)
        d.model.startUnlock()
        d.screen<Screen.KeyOpen>("open with your key")
        d.model.chooseKey(picture)
        assertFalse(d.screen<Screen.OpenKey>("the picture's vault name").passphrase)
        d.model.openWithKey("", "solo")
        val opened = d.await("opened with the key") { it.unlocked && it.ready && it.openedWithKey }
        assertTrue(opened.openedWithKey && opened.oneDevice)
        assertEquals("pw-1", login(opened.entries, "bank.example")?.password)
        // A backup after the change, for the restore below.
        val later = dir.resolve("later.vultibackup")
        d.model.openBackup(); d.screen<Screen.Backup>("backup page")
        d.model.saveBackup(later, false)
        assertTrue(eventually { d.state.lastBackupAt != null && Files.exists(later) }, "backed up, and the page says when")

        // Make a new code and key: the old ones stop working once the new ones are checked.
        d.model.makeNewKeys()
        val (qr2, picture2) = makeKeys(d, "new")
        // Saved, then open again with the new code's share (APP-PROTOCOL.md "Ending unlocked").
        d.await("new keys checked: the list again") { it.unlocked && it.screen == Screen.VaultList && it.openedWithKey }
        d.lock()
        d.model.startUnlock(); d.screen<Screen.KeyOpen>("open with your key")
        d.model.chooseKey(picture)
        d.screen<Screen.OpenKey>("old picture")
        d.model.openWithKey("", "solo")
        d.screen<Screen.Result>("the old key is refused") { !it.ok && it.title == STALE_KEY }
        d.model.done()
        // The code is the backup way in: Lost your key? Use your code (Scan, or its image).
        d.model.startUnlock(); d.screen<Screen.KeyOpen>("open with your key")
        d.model.startScan(); d.screen<Screen.Scan>("scan the code")
        d.model.scanImage(qr2)
        assertTrue(d.screen<Screen.OpenKey>("the code's passphrase and name").passphrase)
        d.model.openWithKey(pass, "solo")
        d.await("opened with the new code") { it.unlocked && it.ready && it.openedWithKey }

        // Rename needs only this computer.
        d.model.openRename()
        d.model.renameVault("alone", "alone")
        d.screen<Screen.Result>("renamed") { it.ok && it.title == "Renamed" }
        d.model.done()

        // Restore on a new device: a computer with no vault, the new code, the backup, then the new picture key.
        val e = desk("New PC")
        e.model.startScan(); e.screen<Screen.Scan>("scan")
        e.model.scanImage(qr2)
        e.screen<Screen.OpenKey>("the code")
        e.model.openWithKey(pass, "alone")
        e.screen<Screen.RestoreOffer>("no vault here")
        e.model.restoreChooseBackup(later)
        e.screen<Screen.CheckKey>("the other key") { it.picture }
        assertEquals(OneStep.RESTORE_PICTURE, e.state.oneStep)
        // The same kind of key again is refused.
        e.model.keyImage(qr2)
        e.screen<Screen.CheckKey>("its passphrase") { it.askPassphrase }
        e.model.keyPassphrase(pass)
        e.await("the same code refused") { it.formError == "That's the same code. Use your picture key" }
        e.model.keyImage(picture2)
        makeKeys(e, "restored")
        val back = e.await("restored and open") { it.unlocked && it.ready && it.openedWithKey && it.entries.any { x -> x.host == "bank.example" } }
        assertTrue(back.oneDevice && back.openedWithKey)
        assertNull(back.error)
        e.model.lock()
        e.screen<Screen.Home>("locked")
        e.close(); d.close()
    }

    /**
     * Add device from a one-device vault: no other device scans; the new
     * phone takes id 2 and both get a new emergency key (a QR code: no picture
     * key is made), as at the end of a two-device setup.
     */
    @Test
    fun addDeviceMakesItATwoDeviceVault() {
        val d = desk()
        d.model.startUnlock(); d.screen<Screen.VaultName>("vault name")
        d.model.unlock("solo"); d.screen<Screen.NoVault>("no vault")
        d.model.createVault("solo", twoDevices = false, oneDevice = true)
        makeKeys(d, "add")
        d.screen<Screen.KeepBackup>("back up your vault")
        d.model.backupStepDone()
        d.screen<Screen.SecondDevice>("add a second device")
        val c = phone("Pixel C")
        d.model.addDevice()
        val code = d.screen<Screen.ShowCode>("new device code") { it.title == "Scan with the new device" }
        val added = c.scan(code.qr).next()
        assertTrue(added is com.vulti.engine.Outcome.AddedHere && added.key != null, "the new phone joined, with the new key: $added")
        (added as com.vulti.engine.Outcome.AddedHere).key?.destroy(); added.check?.close(); lockOpened(added)
        d.screen<Screen.KeyForm>("make an emergency key")
        assertFalse(d.state.keyPictureOffered, "no picture key here: a QR code")
        assertTrue(d.state.unlocked, "the vault is open behind the key screens (APP-PROTOCOL.md \"Ending unlocked\")")
        d.model.makeEmergencyKey(false, pass, pass)
        d.screen<Screen.KeyShown>("the key") { it.qr != null && it.check }
        val qr = save(d, "add-key.png")
        d.model.checkEmergencyKey()
        d.screen<Screen.CheckKey>("check")
        d.model.keyImage(qr)
        d.screen<Screen.CheckKey>("its passphrase") { it.askPassphrase }
        d.model.keyPassphrase(pass)
        d.screen<Screen.Result>("checked") { it.ok }
        d.model.done()
        // Done goes to the list: the vault stayed open, a two-device vault now.
        d.await("the list after the check") { it.unlocked && it.screen == Screen.VaultList }
        assertEquals(listOf(1, 2), d.state.devices.map { it.id })
        assertFalse(d.state.oneDevice)
        d.lock()
        // Unlock asks for the name, and the phone opens it with the desktop.
        d.await("main has two devices") { it.screen is Screen.Home && it.hasMain && !it.mainOneDevice }
        unlockHosted(d, c, "solo")
        assertEquals(listOf(1, 2), d.state.devices.map { it.id })
        assertFalse(d.state.oneDevice)
        lockBoth(d, c)
    }

    @Test
    fun cancellingBeforeTheChecksLeavesNothing() {
        val d = desk()
        d.model.startUnlock(); d.screen<Screen.VaultName>("vault name")
        d.model.unlock("gone"); d.screen<Screen.NoVault>("no vault")
        d.model.createVault("gone", twoDevices = false, oneDevice = true)
        d.screen<Screen.KeyForm>("your QR code")
        d.model.back()
        d.screen<Screen.Home>("home")
        assertNull(d.state.oneStep)
        // Nothing was saved: the name is still free.
        d.model.startUnlock(); d.screen<Screen.VaultName>("vault name")
        d.model.unlock("gone"); d.screen<Screen.NoVault>("still no vault")
        d.close()
    }
}
