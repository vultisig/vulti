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

    // ------------------------------------------------------------- sharing

    /** Show share code; [m] scans it. The desktop is left where the run ends. */
    private fun showCode(d: Desk): String {
        d.model.showShareCode()
        val code = d.screen<Screen.ShowCode>("share code") { it.title == "Scan with their phone" }
        assertEquals("A phone that already shares scans it again to update", code.hint)
        return code.qr
    }

    private fun row(d: Desk, name: String) = row(d.state, name)
    private fun row(s: UiState, name: String) = s.members.firstOrNull { it.name == name }

    @Test fun sharingWithAPhone() {
        val d = desk(); val a = phone("Phone A"); val b = phone("Phone B")
        val m = phone("Member One")
        setup(d, a, b)
        d.model.saveEntry(null, "share-a.example", "ann", "a-pw", "", true, null)
        d.screen<Screen.Detail>("a")
        d.model.saveEntry(null, "share-b.example", "ben", "b-pw", "", true, null)
        d.await("b") { login(it.entries, "share-b.example") != null }
        val ea = login(d.state.entries, "share-a.example")!!
        val eb = login(d.state.entries, "share-b.example")!!
        d.model.setShared(ea.id, true)
        d.await("marked") { ea.id in it.sharedIds }
        d.model.setPill(Pill.SHARED)
        assertEquals(listOf(ea.id), d.await("shared segment") { it.visible.size == 1 }.visible.map { it.id })
        assertTrue(d.state.members.isEmpty())
        d.model.back()

        // One of the vault's own phones is refused: its own vault is not shared with it.
        d.model.openSettings()
        val ownQr = showCode(d)
        assertEquals(Outcome.NotShared, a.joinShare(ownQr).next())
        d.model.done()

        // Don't: nothing is shared, nobody is added.
        d.model.openSettings()
        d.screen<Screen.Settings>("settings")
        val q0 = m.joinShare(showCode(d))
        assertEquals("Member One", d.screen<Screen.ShareAsk>("asked").name)
        d.model.answerShare(false)
        assertTrue(q0.next() is Outcome.NotShared, "Don't: Not shared")
        d.screen<Screen.Settings>("back to settings after Don't")
        assertTrue(d.state.members.isEmpty() && !m.vaults.isMember())

        // Share: the phone joins, and is tracked once it said share_done.
        val q1 = m.joinShare(showCode(d))
        d.screen<Screen.ShareAsk>("asked again")
        d.model.answerShare(true)
        val joined = q1.next() as Outcome.SharedBy
        assertEquals("Test PC", joined.from)
        assertFalse(joined.updated)
        assertEquals("Shared with Member One", d.screen<Screen.Result>("shared with") { it.ok }.title)
        val r1 = d.await("tracked") { row(it, "Member One")?.status == ShareStatus.UP_TO_DATE }.let { row(it, "Member One")!! }
        assertEquals("Phone", r1.kind)
        assertTrue(r1.lastSeenMs > 0)
        assertEquals("Phone · Up to date · Last connected now", r1.line { "now" })
        assertEquals(1, m.shareApprovals, "one approval on the phone")
        assertEquals(listOf("a-pw"), m.get("share-a").map { it.password })
        assertTrue(m.get("share-b").isEmpty(), "nothing that is not shared")
        d.model.done()

        // A newly shared login: the member holds an older set until it scans.
        d.model.setShared(eb.id, true)
        d.await("update waiting") { row(it, "Member One")?.status == ShareStatus.UPDATE_WAITING }
        m.addLocked("member-new.example", "mo", "m-pw")
        assertEquals(1, m.vaults.sharedSaves().size)
        // The update: no question, its save taken in and shared at once.
        val q2 = m.joinShare(showCode(d))
        assertTrue((q2.next() as Outcome.SharedBy).updated, "Updated")
        d.screen<Screen.Result>("updated") { it.ok && it.title == "Shared with Member One" }
        val taken = d.await("save taken in") { login(it.entries, "member-new.example") != null }
        assertTrue(login(taken.entries, "member-new.example")!!.id in taken.sharedIds, "and shared")
        d.await("up to date again") { row(it, "Member One")?.status == ShareStatus.UP_TO_DATE }
        assertTrue(m.vaults.sharedSaves().isEmpty(), "delivered saves leave the phone")
        assertEquals(listOf("ben"), m.get("share-b").map { it.username })
        d.model.done()
        // Every device of the owner shows the same.
        unlockHostedAgain(d, a)
        assertTrue(eventually { a.vault?.sharedState()?.members?.singleOrNull()?.synced?.isNotEmpty() == true }, "tracking syncs")
        lockBoth(d, a)

        // The decoy vault: the member is denied by the mark and keeps everything.
        unlockHosted(d, a, name = "not my vault")
        val before = m.vaults.membership()!!.seq
        val q3 = m.joinShare(showCode(d))
        assertTrue(q3.next() is Outcome.NotShared, "decoy: Not shared")
        assertEquals("Not shared", d.screen<Screen.Result>("decoy denied") { !it.ok }.title)
        assertEquals(before, m.vaults.membership()!!.seq)
        assertEquals(listOf("a-pw"), m.get("share-a").map { it.password })
        assertTrue(d.state.members.isEmpty(), "the decoy has its own state")
        d.model.done()
        lockBoth(d, a)

        // Removed: the next scan says so, and the phone leaves.
        unlockHosted(d, a)
        d.model.removeMember(row(d, "Member One")!!.id)
        d.await("removed") { it.members.isEmpty() }
        val q4 = m.joinShare(showCode(d))
        assertTrue(q4.next() is Outcome.NoLongerShared)
        assertFalse(m.vaults.isMember() || m.vaults.hasMain(), "the phone has no vault now")
        d.model.done()
        lockBoth(d, a)
    }

    /** As [unlockHosted], from a screen other than the list: lock first. */
    private fun unlockHostedAgain(d: Desk, p: Phone) {
        d.model.lock()
        d.screen<Screen.Home>("locked")
        unlockHosted(d, p)
    }

    @Test fun sharingWithAnotherAccount() {
        val root = Files.createTempDirectory("vshared").resolve("Vulti")
        val owners = TestOwners()
        val names = mapOf(7001L to "Owner Account", 7002L to "Member Account")
        val d = Desk(net, "Test PC", sharedDir = root, accounts = owners.account(7001, names)).also { desks += it }
        val acct = Desk(net, "Test PC", sharedDir = root, accounts = owners.account(7002, names)).also { desks += it }
        val folder = SharedFolder(root, owners.account(7002, names))
        val a = phone("Phone A"); val b = phone("Phone B")

        // The account with no vault publishes its card; the owner sees it.
        assertTrue(eventually { Files.exists(folder.card(7002)) }, "card written")
        fun mode(p: java.nio.file.Path) = java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(p))
        assertEquals("rwxrwxrwx", mode(root))
        assertEquals("rwxrwxrwx", mode(folder.people))
        assertEquals("rw-r--r--", mode(folder.card(7002)))
        // A card not owned by its account does not count.
        val fake = folder.card(7003)
        Files.write(fake, Files.readAllBytes(folder.card(7002)).toString(Charsets.UTF_8).replace("7002", "7003").toByteArray())
        owners.set(fake, 7002)
        setup(d, a, b)
        d.model.saveEntry(null, "share-a.example", "ann", "a-pw", "", true, null)
        d.screen<Screen.Detail>("a")
        d.model.saveEntry(null, "share-d.example", "dan", "d-pw", "", true, null)
        d.await("d") { login(it.entries, "share-d.example") != null }
        d.model.setShared(login(d.state.entries, "share-a.example")!!.id, true)
        d.model.cameToFront()
        assertEquals(listOf(AccountRow(7002, "Member Account")), d.await("accounts") { it.shareAccounts.isNotEmpty() }.shareAccounts)
        assertTrue(d.state.accountSharing)
        assertTrue(acct.state.offers.isEmpty(), "nothing offered before the owner shares")

        // Share with the account: its package is written, and it is a member that has nothing yet.
        val mark = com.vulti.engine.vaultMark(d.model.vaults.mainVault()!!)
        d.model.shareWithAccount(7002)
        assertTrue(eventually { Files.exists(folder.packageFile(7002, mark)) }, "package written")
        assertEquals("rw-r--r--", mode(folder.packageFile(7002, mark)))
        assertEquals("rwxrwxrwx", mode(folder.shares(7002)))
        val r0 = d.await("member row") { row(it, "Member Account") != null }.let { row(it, "Member Account")!! }
        assertEquals(d.state.accountLabel, r0.kind)
        assertEquals(ShareStatus.NOTHING_YET, r0.status)
        assertEquals("${r0.kind} · Nothing received yet · Never connected", r0.line { "" })
        assertTrue(d.state.shareAccounts.isEmpty(), "a member is no longer offered")

        // The account: "Owner Account shared logins with you", Use.
        acct.model.cameToFront()
        val offer = acct.await("offer") { it.offers.isNotEmpty() }.offers.single()
        assertEquals(SharedFolder.Offer(7001, "Owner Account", mark), offer)
        acct.model.useOffer(offer)
        assertEquals("Owner Account", acct.await("member") { it.sharedBy != null }.sharedBy)
        assertEquals(7001L, acct.model.vaults.membership()!!.owner)
        assertTrue(acct.state.offers.isEmpty())
        acct.model.get("share-a")
        assertEquals(listOf("a-pw"), acct.screen<Screen.Home>("found") { it.found != null }.found!!.logins.map { it.password })
        acct.model.get("share-d.example")
        acct.screen<Screen.Home>("not shared") { it.notFound == "share-d.example" }
        assertNotNull(folder.seen(7002, mark), ".seen written")

        // The owner reads .seen: up to date.
        d.model.cameToFront()
        val r1 = d.await("up to date") { row(it, "Member Account")?.status == ShareStatus.UP_TO_DATE }.let { row(it, "Member Account")!! }
        assertTrue(r1.lastSeenMs > 0)

        // A change is written as a new package; the next Get opens it first.
        val pkgBefore = Files.readAllBytes(folder.packageFile(7002, mark))
        val seqBefore = acct.model.vaults.membership()!!.seq
        d.model.setShared(login(d.state.entries, "share-d.example")!!.id, true)
        assertTrue(eventually { !Files.readAllBytes(folder.packageFile(7002, mark)).contentEquals(pkgBefore) }, "new package")
        d.await("update waiting") { row(it, "Member Account")?.status == ShareStatus.UPDATE_WAITING }
        acct.model.get("share-d")
        assertEquals(listOf("dan"), acct.screen<Screen.Home>("refreshed") { it.found != null }.found!!.logins.map { it.username })
        assertTrue(acct.model.vaults.membership()!!.seq > seqBefore, "and stores the newer seq")
        d.model.cameToFront()
        d.await("up to date again") { row(it, "Member Account")?.status == ShareStatus.UP_TO_DATE }

        // Files that must not count: a package not owned by the owner, a link.
        val pkg = folder.packageFile(7002, mark)
        owners.set(pkg, 7002)
        assertNull(folder.packageFrom(mark, 7001), "a package not owned by the owner is ignored")
        owners.set(pkg, 7001)
        val elsewhere = Files.createTempFile("vd", ".bin").also { Files.write(it, pkgBefore) }
        val link = folder.shares(7002).resolve("${"0".repeat(16)}.bin")
        Files.createSymbolicLink(link, elsewhere)
        owners.set(link, 7001)
        assertNull(folder.packageFrom("0".repeat(16), 7001), "a link is ignored")
        Files.delete(link)
        assertNotNull(folder.packageFrom(mark, 7001))

        // The account's Add goes to the owner's inbox, and is taken in when the owner comes to the front.
        acct.model.get("acct-new.example")
        acct.screen<Screen.Home>("none") { it.notFound == "acct-new.example" }
        acct.model.openAddLocked("acct-new.example")
        acct.screen<Screen.AddLocked>("add")
        acct.model.saveLocked("acct-new.example", "ac", "ac-pw")
        acct.screen<Screen.Home>("saved") { it.note == "Saved. Owner Account gets it at their next unlock." }
        val inbox = folder.inbox(mark, setOf(7002))
        assertEquals(1, inbox.size)
        assertEquals("rw-r--r--", mode(inbox.single().first))
        assertTrue(acct.model.vaults.sharedSaves().isEmpty(), "and leaves the account's own inbox")
        d.model.cameToFront()
        val took = d.await("taken in") { login(it.entries, "acct-new.example") != null }
        assertTrue(login(took.entries, "acct-new.example")!!.id in took.sharedIds)
        assertTrue(eventually { !Files.exists(inbox.single().first) }, "the inbox file is deleted")

        // A .removed not owned by the owner is ignored; the owner's makes the account leave.
        Files.write(folder.removedFile(7002, mark), ByteArray(0))
        owners.set(folder.removedFile(7002, mark), 7002)
        acct.model.cameToFront()
        Thread.sleep(300)
        assertEquals("Owner Account", acct.state.sharedBy)
        Files.delete(folder.removedFile(7002, mark))
        d.model.removeMember(row(d, "Member Account")!!.id)
        assertTrue(eventually { !Files.exists(pkg) && Files.exists(folder.removedFile(7002, mark)) }, "package gone, .removed written")
        assertEquals(7001L, owners.of(folder.removedFile(7002, mark)))
        d.await("offered again") { it.shareAccounts.isNotEmpty() }
        acct.model.cameToFront()
        acct.screen<Screen.Home>("no longer shared") { it.note == "No longer shared" }
        assertNull(acct.state.sharedBy)
        assertFalse(acct.state.hasMain)
    }

    @Test fun generatePasswordAndLockedEdit() {
        val d = desk(); val a = phone("Phone A"); val b = phone("Phone B")
        setup(d, a, b)
        assertEquals(GenStyle(3, true, true), d.state.genStyle)
        val pw = d.model.generatePassword()
        assertTrue(Regex("^([A-Z][a-z]+){3}[0-9]{3}[!@#$%&*?]$").matches(pw), pw)
        d.model.setGenStyle(GenStyle(2, digits = false, special = false))
        assertTrue(Regex("^([A-Z][a-z]+){2}$").matches(d.model.generatePassword()))
        assertTrue(d.await("style") { it.genStyle.words == 2 }.genStyle.strengthLine.startsWith("If a site's password list leaks, guessing this takes under a second where the site stored it carelessly, about 21 seconds"))
        d.model.saveEntry(null, "site.com", "old", "p0", "old notes", true, null)
        d.screen<Screen.Detail>("saved")
        d.model.lock()
        d.screen<Screen.Home>("locked")

        // Locked Edit: username, password and notes, approved at the next unlock.
        d.model.get("site.com")
        val found = d.screen<Screen.Home>("found") { it.found != null }.found!!.logins.single()
        d.model.editLocked(found)
        val form = d.screen<Screen.AddLocked>("edit") { it.edit }
        assertEquals(Triple("old", "p0", "old notes"), Triple(form.username, form.password, form.notes))
        d.model.saveLocked("site.com", "old", "p0", "old notes")
        assertEquals("Nothing changed", d.await("unchanged") { it.formError != null }.formError)
        d.model.saveLocked("site.com", "new", "p1", "new notes")
        d.screen<Screen.Home>("saved edit") { it.note == "Saved. Approve it at next unlock." }
        d.model.get("site.com")
        assertEquals(listOf("new" to "p1"), d.screen<Screen.Home>("found edit") { it.found != null }.found!!.logins.map { it.username to it.password })

        unlockHosted(d, a)
        val pending = d.await("pending") { it.pending.isNotEmpty() }
        assertEquals(listOf("old → new", "New password", "Notes: new notes"), pendingChanges(pending.pending.single(), pending.entries))
        lockBoth(d, a)

        // The options were kept.
        val again = Desk(net, "Again", dir = d.dir).also { desks += it }
        assertEquals(GenStyle(2, false, false), again.state.genStyle)
    }

    @Test fun desktopJoinsByScanningAPhonesShareCode() {
        val d = desk(); val a = phone("Phone A"); val b = phone("Phone B")
        setup(d, a, b)
        d.model.saveEntry(null, "shared.example", "sue", "s-pw", "", true, null)
        d.await("saved") { login(it.entries, "shared.example") != null }
        d.model.setShared(login(d.state.entries, "shared.example")!!.id, true)
        d.await("marked") { it.sharedIds.isNotEmpty() }
        lockBoth(d, a)
        unlockHosted(d, a)

        // Another computer with no vault scans the owner phone's share code.
        val other = desk("Other PC")
        a.qrs.clear()
        val host = a.hostShare()
        other.model.startScan()
        other.screen<Screen.Scan>("scan")
        other.model.scanned(a.qrs.next())
        assertEquals("Other PC", a.shareAsks.next())
        a.engine.answerShare(true)
        assertTrue(host.next() is Outcome.SharedWith)
        assertEquals("Shared by Phone A", other.screen<Screen.Result>("shared by") { it.ok }.title)
        assertTrue(other.platform.userCheck.asked.contains("Get shared logins?"), "one check when the package arrived")
        other.model.done()
        assertEquals("Phone A", other.await("member home") { it.sharedBy != null }.sharedBy)
        assertTrue(other.state.hasMain)
        other.model.get("shared")
        assertEquals(listOf("s-pw"), other.screen<Screen.Home>("found") { it.found != null }.found!!.logins.map { it.password })
        other.model.openAddLocked("other-new.example")
        other.screen<Screen.AddLocked>("add")
        other.model.saveLocked("other-new.example", "o", "o-pw")
        other.screen<Screen.Home>("saved") { it.note == "Saved. Scan Phone A's code to send it." }

        // A computer of the same vault is refused: its own vault is not shared with it.
        a.qrs.clear()
        val again = a.hostShare()
        d.model.lock()
        d.screen<Screen.Home>("owner computer locked")
        d.model.startScan()
        d.screen<Screen.Scan>("scan")
        d.model.scanned(a.qrs.next())
        assertEquals("Not shared", d.screen<Screen.Result>("own vault") { !it.ok }.title)
        assertEquals(Outcome.Failed("own vault"), again.next())

        // Leave: the shared logins go.
        other.model.leaveSharing()
        other.await("left") { it.sharedBy == null && !it.hasMain }
        assertFalse(other.model.vaults.isMember())
    }
}
