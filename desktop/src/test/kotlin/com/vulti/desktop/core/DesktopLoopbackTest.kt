// End to end over loopback TCP: the real desktop core (DesktopModel, its
// setup and rename hosts, the store on disk) against two phones running the
// real Android engine in process, as in android/engine-test/LoopbackTest.kt.
// Codes go from screen to scanner as text, once through a picture (QrCodes).
package com.vulti.desktop.core

import com.vulti.engine.Outcome
import com.vulti.engine.GetThrottle
import uniffi.vulti_ffi.Entry
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopLoopbackTest {
    private val net = LocalNet()
    private val desks = mutableListOf<Desk>()
    private val phones = mutableListOf<Phone>()

    private fun desk(name: String = "Test PC") = Desk(net, name).also { desks += it }
    private fun phone(name: String) = Phone(name, net).also { phones += it }

    @AfterTest fun tearDown() {
        phones.forEach { it.lock() }
        desks.forEach { it.close() }
    }

    // --------------------------------------------------------------- helpers

    /** Unlock, the name, "No vault on this computer", Create vault, phone 1 and phone 2 scan. The desktop ends unlocked. */
    private fun setup(d: Desk, a: Phone, b: Phone, name: String = "home") {
        d.model.startUnlock()
        d.screen<Screen.VaultName>("vault name")
        d.model.unlock(name)
        d.screen<Screen.NoVault>("no vault")
        assertFalse(d.model.matchesTypedName("hom"))
        assertTrue(d.model.matchesTypedName(name.uppercase()))
        d.model.createVault(name)
        val first = d.screen<Screen.ShowCode>("phone 1 code") { it.title == "Scan with phone 1" }
        // Phone 1 reads the code from a picture of it, as a camera would.
        val read = QrCodes.decode(QrCodes.image(QrCodes.matrix(first.qr)))
        assertEquals(first.qr, read)
        val qa = a.scan(read!!)
        val second = d.screen<Screen.ShowCode>("phone 2 code") { it.title == "Now scan with phone 2" }
        val qb = b.scan(second.qr)
        assertTrue(qa.next() is Outcome.SetupDone, "phone 1 set up")
        assertTrue(qb.next() is Outcome.SetupDone, "phone 2 set up")
        val s = d.await("unlocked after setup") { it.screen == Screen.VaultList && it.ready }
        assertTrue(s.unlocked)
        assertTrue(s.hasMain)
        assertEquals(1, s.deviceId)
        assertEquals(name, s.vaultName)
        assertNull(s.linkedTo)
        d.model.closeHelp()
    }

    /** The desktop hosts the unlock with [name]; [p] scans. Both end unlocked and linked. */
    private fun unlockHosted(d: Desk, p: Phone, name: String = "home") {
        d.model.startUnlock()
        d.screen<Screen.VaultName>("vault name")
        d.model.unlock(name)
        val code = d.screen<Screen.ShowCode>("unlock code") { it.title == "Scan with your other device" }
        val q = p.scan(code.qr)
        assertTrue(p.adopt(q.next()), "phone unlocked")
        d.await("linked") { it.screen == Screen.VaultList && it.linkedTo == p.name && it.ready }
        assertEquals(d.name, p.unlockingWith)
    }

    /** [p] hosts the unlock; the desktop scans. */
    private fun unlockScanned(d: Desk, p: Phone, name: String = "home") {
        val q = p.host(name)
        val qr = p.qrs.next()
        d.model.startScan()
        d.screen<Screen.Scan>("scan")
        d.model.scanned(qr)
        assertTrue(p.adopt(q.next()), "phone unlocked as host")
        d.await("linked as guest") { it.screen == Screen.VaultList && it.linkedTo == p.name && it.ready }
    }

    private fun lockBoth(d: Desk, p: Phone) {
        d.model.lock()
        d.screen<Screen.Home>("locked")
        assertTrue(eventually { p.link?.linked != true }, "the phone's link ended")
        p.lock()
    }

    private fun login(entries: List<Entry>, host: String) = entries.firstOrNull { it.host == host && !it.deleted }

    // ----------------------------------------------------------------- tests

    @Test fun setupUnlockBothWaysAndSync() {
        val d = desk(); val a = phone("Phone A"); val b = phone("Phone B")
        setup(d, a, b)
        // Straight after setup: add a login and a file, unlinked.
        d.model.openEdit(null)
        d.model.saveEntry(null, "https://bank.com/login", "me", "pw1", "", true, null)
        d.screen<Screen.Detail>("saved login")
        val pic = Files.createTempFile("vd", ".txt").also { Files.writeString(it, "hello from the desktop") }
        d.model.filePicked(pic)
        d.screen<Screen.AddFile>("file form") { !it.tooLarge }
        d.model.saveFile(null, "Note", "")
        d.screen<Screen.Detail>("saved file")
        d.model.lock()
        d.screen<Screen.Home>("locked")

        // Unlock, desktop hosting: the phone gets both, the blob too.
        unlockHosted(d, a)
        assertTrue(eventually { login(a.entries(), "bank.com")?.password == "pw1" }, "login reached the phone")
        val file = d.state.entries.first { it.file != null }
        assertTrue(eventually { a.store.blobs.containsKey(file.file!!.blob) }, "blob reached the phone")
        assertTrue(file.file!!.blob in d.state.held)

        // The phone adds a login and a file: they reach the desktop, the blob too.
        val pv = a.vault!!
        pv.add("mail.com", "me", "pw2", "")
        val pf = pv.addFile("Scan", "scan.png", "image/png", ByteArray(5000) { it.toByte() }, "")
        d.await("phone's login") { login(it.entries, "mail.com") != null }
        d.await("phone's blob") { pf.file!!.blob in it.held }
        // Open shows it inside Vulti; Export writes it out.
        d.model.openDetail(pf.id)
        d.model.openFile(pf.id)
        d.screen<Screen.Preview>("preview")
        assertTrue(d.state.preview is FilePreview.Image)
        d.model.back()
        d.screen<Screen.Detail>("back to detail")
        assertNull(d.state.preview)
        val out = Files.createTempFile("vd", ".png")
        d.model.exportFile(pf.id, out)
        assertTrue(eventually { Files.size(out) == 5000L }, "exported")
        lockBoth(d, a)

        // Unlock the other way: the phone hosts, the desktop scans.
        unlockScanned(d, b)
        assertTrue(eventually { login(b.entries(), "mail.com") != null && login(b.entries(), "bank.com") != null }, "all on phone B")
        assertEquals(4, d.state.entries.count { !it.deleted })
        lockBoth(d, b)
    }

    @Test fun lockedAddGetAndRateLimit() {
        val d = desk(); val a = phone("Phone A"); val b = phone("Phone B")
        setup(d, a, b)
        d.model.saveEntry(null, "site.com", "u", "p0", "", true, null)
        d.screen<Screen.Detail>("saved")
        d.model.lock()
        d.screen<Screen.Home>("locked")

        // Get finds it here, locked.
        d.model.get("site")
        val found = d.screen<Screen.Home>("found") { it.found != null }.found!!
        assertEquals(listOf("site.com" to "p0"), found.logins.map { it.site to it.password })

        // Locked Add: into the inbox, and Get finds it at once.
        d.model.get("new.com")
        d.screen<Screen.Home>("none found") { it.notFound == "new.com" }
        d.model.openAddLocked("new")
        assertEquals("new.com", d.screen<Screen.AddLocked>("locked add").site)
        d.model.saveLocked("new.com", "x", "locked-pw")
        d.screen<Screen.Home>("saved locked") { it.note == "Saved. Joins the vault at next unlock." }
        d.model.get("new.com")
        assertEquals("locked-pw", d.screen<Screen.Home>("found locked save") { it.found != null }.found!!.logins.single().password)

        // At the next unlock it joins the vault, and reaches the phone.
        unlockHosted(d, a)
        d.await("inbox taken in") { login(it.entries, "new.com")?.password == "locked-pw" }
        assertTrue(eventually { login(a.entries(), "new.com") != null }, "the phone has it")
        lockBoth(d, a)

        // 5 misses, then refused before the user check.
        val asked = d.platform.userCheck.asked
        // "new.com" above was the first miss.
        repeat(GetThrottle.MISS_CAP.toInt() - 1) { i ->
            d.model.get("nothing$i.com")
            d.screen<Screen.Home>("miss $i") { it.notFound == "nothing$i.com" }
        }
        val before = asked.size
        d.model.get("one-more.com")
        val note = d.screen<Screen.Home>("throttled") { it.note != null }.note!!
        assertTrue(note.startsWith("Too many tries"), note)
        assertEquals(before, asked.size, "no user check for a refused Get")
    }

    @Test fun wrongNameOpensTheDecoy() {
        val d = desk(); val a = phone("Phone A"); val b = phone("Phone B")
        setup(d, a, b)
        d.model.saveEntry(null, "shown.com", "u", "p", "", true, null)
        d.screen<Screen.Detail>("one")
        d.model.saveEntry(null, "hidden.com", "u", "p", "", true, null)
        d.screen<Screen.Detail>("two")
        val shown = login(d.state.entries, "shown.com")!!
        d.model.setInDecoy(shown.id, true)
        d.await("in decoy") { shown.id in it.decoyIds }
        lockBoth(d, a)

        // Any other name: the decoy vault, on both, looking the same.
        unlockHosted(d, a, name = "not my vault")
        val s = d.await("decoy contents") { it.ready && it.entries.isNotEmpty() }
        assertEquals(listOf("shown.com"), s.entries.filter { !it.deleted }.map { it.host })
        assertEquals("not my vault", s.vaultName)
        assertTrue(eventually { a.entries().filter { !it.deleted }.map { it.host } == listOf("shown.com") }, "the phone's decoy shows the same")
        lockBoth(d, a)
    }

    @Test fun renameVault() {
        val d = desk(); val a = phone("Phone A"); val b = phone("Phone B")
        setup(d, a, b)
        d.model.saveEntry(null, "keep.com", "u", "p", "", true, null)
        d.screen<Screen.Detail>("saved")
        d.model.openSettings(); d.model.openRename()
        d.screen<Screen.Rename>("rename")
        d.model.renameVault("cottage", "cottag")
        d.await("names differ") { it.formError == "The two names are not the same" }
        d.model.renameVault("Cottage", "cottage")
        val c1 = d.screen<Screen.ShowCode>("rename phone 1") { it.title == "Scan with phone 1" }
        val qa = a.scan(c1.qr)
        val c2 = d.screen<Screen.ShowCode>("rename phone 2") { it.title == "Now scan with phone 2" }
        val qb = b.scan(c2.qr)
        assertTrue(qa.next() is Outcome.Renamed); assertTrue(qb.next() is Outcome.Renamed)
        val r = d.screen<Screen.Result>("renamed") { it.ok }
        assertEquals("Unlock with cottage from now on", r.hint)
        assertFalse(d.state.unlocked)
        d.model.done()

        // The new name opens the vault; the old one only the decoy.
        unlockHosted(d, a, name = "cottage")
        d.await("renamed vault") { login(it.entries, "keep.com") != null }
        lockBoth(d, a)
        unlockHosted(d, b, name = "home")
        val decoy = d.await("old name") { it.ready }
        assertNull(login(decoy.entries, "keep.com"))
        lockBoth(d, b)
    }

    @Test fun addDeviceAsHost() {
        val d = desk(); val a = phone("Phone A"); val b = phone("Phone B")
        setup(d, a, b)
        d.model.saveEntry(null, "x.com", "u", "p", "", true, null)
        d.screen<Screen.Detail>("saved")
        // Phone B is lost; Phone C takes its place. A is the other device that has the vault.
        val c = phone("Phone C")
        d.model.addDevice()
        val s1 = d.screen<Screen.ShowCode>("step 1") { it.title == "Scan with your other device" }
        assertFalse(d.state.unlocked, "locked as the codes show")
        val qa = a.scan(s1.qr)
        val s2 = d.screen<Screen.ShowCode>("step 2") { it.title == "Now scan with the new device" }
        val qc = c.scan(s2.qr)
        assertTrue(qa.next() is Outcome.Added)
        assertTrue(qc.next() is Outcome.AddedHere)
        assertEquals("Device added", d.screen<Screen.Result>("added") { it.ok }.title)
        d.model.done()

        // C unlocks with the desktop; lost B no longer can.
        unlockHosted(d, c)
        d.await("C has the vault") { login(it.entries, "x.com") != null }
        lockBoth(d, c)
        d.model.startUnlock(); d.screen<Screen.VaultName>("name")
        d.model.unlock("home")
        val code = d.screen<Screen.ShowCode>("code for B")
        val qb = b.scan(code.qr)
        assertFalse(qb.next() is Outcome.Unlocked, "the lost phone cannot unlock")
        d.model.done()
    }

    @Test fun addDeviceAsSurvivorAndAsNewDevice() {
        val d = desk(); val a = phone("Phone A"); val b = phone("Phone B")
        setup(d, a, b)
        d.model.lock(); d.screen<Screen.Home>("locked")

        // Survivor: Phone A hosts, the desktop scans as the device that has the vault, C is new.
        val c = phone("Phone C")
        val host = a.addDevice("home")
        val (step1, qr1) = a.addQrs.next()
        assertEquals(1, step1)
        d.model.startScan(); d.screen<Screen.Scan>("scan")
        d.model.scanned(qr1)
        d.screen<Screen.Busy>("adding a device") { it.title == "Adding a device" }
        val (_, qr2) = a.addQrs.next()
        val qc = c.scan(qr2)
        assertTrue(host.next() is Outcome.AddedDevice)
        assertTrue(qc.next() is Outcome.AddedHere)
        assertEquals("Device added", d.screen<Screen.Result>("survivor done") { it.ok }.title)
        d.model.done()
        unlockHosted(d, c)
        lockBoth(d, c)

        // New device: this computer is lost; a fresh one takes its place (device 1).
        val d2 = desk("New PC")
        val host2 = a.addDevice("home")
        val (_, q1) = a.addQrs.next()
        val qs = c.scan(q1)
        val (_, q2) = a.addQrs.next()
        d2.model.startScan(); d2.screen<Screen.Scan>("scan")
        d2.model.scanned(q2)
        val r = d2.screen<Screen.Result>("computer added") { it.ok }
        assertEquals("Computer added", r.title)
        assertTrue(host2.next() is Outcome.AddedDevice)
        assertTrue(qs.next() is Outcome.Added)
        assertTrue(d2.state.hasMain)
        d2.model.done()
        unlockHosted(d2, a)
        assertEquals(1, d2.state.deviceId)
        lockBoth(d2, a)
    }

    @Test fun passwordImport() {
        val d = desk(); val a = phone("Phone A"); val b = phone("Phone B")
        setup(d, a, b)
        d.model.lock(); d.screen<Screen.Home>("locked after setup")
        unlockHosted(d, a)
        d.model.saveEntry(null, "dup.com", "me", "same", "", true, null)
        d.screen<Screen.Detail>("saved")
        val csv = Files.createTempFile("vd", ".csv")
        Files.writeString(csv, "Title,URL,Username,Password,Notes,OTPAuth\n" +
            "Dup,https://dup.com,me,same,,\n" +
            "Shop,https://shop.example.com/x,buyer,\"p,w\"\"1\",note,\n" +
            ",,,,,\n" +
            "Wifi code,,,,the code is 1234,\n")
        d.model.importPicked(csv)
        val sheet = d.await("import sheet") { it.importSheet != null }.importSheet!!
        assertEquals(2, sheet.plan.entries.size)
        assertEquals(1, sheet.plan.duplicates)
        assertEquals(1, sheet.plan.unusable)
        d.model.confirmImport()
        assertEquals(2, d.await("imported") { it.importSheet?.imported != null }.importSheet!!.imported)
        assertEquals("p,w\"1", login(d.state.entries, "shop.example.com")!!.password)
        assertTrue(eventually { login(a.entries(), "shop.example.com") != null }, "imported logins sync")
        d.model.discardImportFile()
        d.await("discarded") { it.importSheet?.discarded == true }
        assertFalse(Files.exists(csv))
        d.model.closeImport()
        lockBoth(d, a)
    }

    @Test fun autoLockAndSessionLock() {
        val d = desk(); val a = phone("Phone A"); val b = phone("Phone B")
        setup(d, a, b)
        d.model.lock(); d.screen<Screen.Home>("locked after setup")
        unlockHosted(d, a)
        d.model.setAutoLock(1)
        d.await("1 minute") { it.autoLockMinutes == 1 }
        d.model.touch()
        d.model.idleCheckNow()
        Thread.sleep(200)
        assertTrue(d.state.unlocked, "not idle yet")
        d.now.addAndGet(61_000)
        d.model.idleCheckNow()
        d.screen<Screen.Home>("auto-locked")
        assertTrue(eventually { a.link?.linked != true }, "bye reached the phone")
        a.lock()

        unlockHosted(d, a)
        d.platform.lockSession()
        d.screen<Screen.Home>("locked by the session")
        assertFalse(d.state.unlocked)
        a.lock()

        // A flow on screen goes too: the code carries the vault name.
        d.model.startUnlock(); d.model.unlock("home")
        d.screen<Screen.ShowCode>("code")
        d.platform.lockSession()
        d.screen<Screen.Home>("code gone")
    }

    @Test fun clipboardIsClearedAfterCopy() {
        if (java.awt.GraphicsEnvironment.isHeadless()) return
        val d = desk()
        d.model.copy("secret-pw", secret = true)
        assertEquals("secret-pw", d.platform.clipboardText())
        assertTrue(eventually(3_000) { d.platform.clipboardText() != "secret-pw" }, "cleared")
        d.model.copy("mine", secret = true)
        d.platform.copyToClipboard("something else", false)
        Thread.sleep(600)
        assertEquals("something else", d.platform.clipboardText(), "only what Vulti put there is cleared")
    }

    @Test fun deleteVaultLeavesNoVault() {
        val d = desk(); val a = phone("Phone A"); val b = phone("Phone B")
        setup(d, a, b)
        d.model.deleteVault("delete")
        d.await("must type DELETE") { it.formError == "Type DELETE" }
        d.model.deleteVault("DELETE")
        d.await("deleted") { it.screen is Screen.Home && !it.hasMain }
        d.model.startUnlock(); d.model.unlock("home")
        d.screen<Screen.NoVault>("no vault after delete")
        assertNotNull(d.state)
    }
}
