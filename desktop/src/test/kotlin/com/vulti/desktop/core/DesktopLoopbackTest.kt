// End to end over loopback TCP: the real desktop core (DesktopModel, its
// setup and rename hosts, the store on disk) against two phones running the
// real Android engine in process, as in android/engine-test/LoopbackTest.kt.
// Codes go from screen to scanner as text, once through a picture (QrCodes).
package com.vulti.desktop.core

import com.vulti.engine.Outcome
import com.vulti.engine.GetThrottle
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopLoopbackTest : LoopbackHarness() {
    // ----------------------------------------------------------------- tests

    @Test fun setupUnlockBothWaysAndSync() {
        val (d, a, b) = newVault()
        // Straight after setup: add a login and a file, unlinked.
        d.model.openEdit(null)
        d.model.saveEntry(null, "https://bank.com/login", "me", "pw1", "", true, null)
        d.screen<Screen.Detail>("saved login")
        val pic = Files.createTempFile("vd", ".txt").also { Files.writeString(it, "hello from the desktop") }
        d.model.filePicked(pic)
        d.screen<Screen.AddFile>("file form") { !it.tooLarge }
        d.model.saveFile(null, "Note", "")
        d.screen<Screen.Detail>("saved file")
        d.lock()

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
        // The image is decoded off the main thread: the screen can come first.
        assertTrue(eventually { d.state.preview is FilePreview.Image }, "preview decoded")
        d.model.back()
        d.screen<Screen.Detail>("back to detail")
        assertNull(d.state.preview)
        val out = Files.createTempFile("vd", ".png")
        d.model.exportFile(pf.id, out)
        assertTrue(eventually { Files.size(out) == 5000L }, "exported")
        // A PDF opens inside Vulti too, its pages drawn from memory; closing it closes the document.
        val pdf = java.io.ByteArrayOutputStream().also { o ->
            org.apache.pdfbox.pdmodel.PDDocument().use { doc -> repeat(2) { doc.addPage(org.apache.pdfbox.pdmodel.PDPage()) }; doc.save(o) }
        }.toByteArray()
        val pp = pv.addFile("Return", "return.pdf", "application/pdf", pdf, "")
        d.await("phone's PDF") { pp.file!!.blob in it.held }
        d.model.openDetail(pp.id)
        d.model.openFile(pp.id)
        d.screen<Screen.Preview>("PDF preview")
        assertTrue(eventually { d.state.preview is FilePreview.Pdf }, "PDF opened")
        val pages = (d.state.preview as FilePreview.Pdf).pages
        assertEquals(2, pages.count)
        assertTrue(pages.render(1)!!.width > 0, "a page is drawn")
        d.model.back()
        d.screen<Screen.Detail>("back to detail")
        assertNull(pages.render(0), "closed with the preview")
        lockBoth(d, a)

        // Unlock the other way: the phone hosts, the desktop scans.
        unlockScanned(d, b)
        assertTrue(eventually { login(b.entries(), "mail.com") != null && login(b.entries(), "bank.com") != null }, "all on phone B")
        assertEquals(5, d.state.entries.count { !it.deleted })
        lockBoth(d, b)
    }

    @Test fun lockedAddGetAndRateLimit() {
        val (d, a, b) = newVault()
        d.add("site.com", "u", "p0")
        d.lock()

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
        val (d, a, b) = newVault()
        d.add("shown.com")
        d.add("hidden.com")
        val shown = login(d.state.entries, "shown.com")!!
        d.model.setInDecoy(shown.id, true)
        d.await("in decoy") { shown.id in it.decoyIds }
        lockBoth(d, a)

        // Locked, holding Get finds only what the decoy shows; a click, everything.
        d.model.get("hidden.com", decoy = true)
        d.screen<Screen.Home>("decoy get: not in the decoy") { it.notFound == "hidden.com" }
        d.model.get("shown.com", decoy = true)
        assertEquals(listOf("shown.com"), d.screen<Screen.Home>("decoy get: in the decoy") { it.found?.site == "shown.com" }.found!!.logins.map { it.site })
        d.model.get("hidden.com")
        assertEquals(listOf("hidden.com"), d.screen<Screen.Home>("get: everything") { it.found?.site == "hidden.com" }.found!!.logins.map { it.site })

        // Any other name: the decoy vault, on both, looking the same.
        unlockHosted(d, a, name = "not my vault")
        val s = d.await("decoy contents") { it.ready && it.entries.isNotEmpty() }
        assertEquals(listOf("shown.com"), s.entries.filter { !it.deleted }.map { it.host })
        assertEquals("not my vault", s.vaultName)
        assertTrue(eventually { a.entries().filter { !it.deleted }.map { it.host } == listOf("shown.com") }, "the phone's decoy shows the same")
        lockBoth(d, a)
    }

    @Test fun renameVault() {
        val (d, a, b) = newVault()
        d.add("keep.com")
        d.model.openSettings(); d.model.openRename()
        d.screen<Screen.Rename>("rename")
        d.model.renameVault("cottage", "cottag")
        d.await("names differ") { it.formError == "Names don't match" }
        d.model.renameVault("Cottage", "cottage")
        val c1 = d.screen<Screen.ShowCode>("rename phone 1") { it.title == "Scan with another device" }
        val qa = a.scan(c1.qr)
        val c2 = d.screen<Screen.ShowCode>("rename phone 2") { it.title == "Now scan with the third device" }
        val qb = b.scan(c2.qr)
        // Every device ends unlocked under the new name (APP-PROTOCOL.md "Ending unlocked").
        val ra = qa.next(); val rb = qb.next()
        assertTrue(ra is Outcome.Renamed && ra.vault?.slot?.name == "cottage" && rb is Outcome.Renamed && rb.vault?.slot?.name == "cottage",
            "both phones renamed and open ($ra / $rb)")
        (ra as Outcome.Renamed).vault!!.lock(); (rb as Outcome.Renamed).vault!!.lock()
        d.await("renamed, the list again") { it.unlocked && it.screen == Screen.VaultList && login(it.entries, "keep.com") != null }
        d.lock()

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
        val (d, a, b) = newVault()
        d.add("x.com")
        // Phone B is lost; Phone C takes its place. A is the other device that has the vault.
        val c = phone("Phone C")
        d.model.addDevice()
        val s1 = d.screen<Screen.ShowCode>("step 1") { it.title == "Scan with your other device" }
        assertFalse(d.state.unlocked, "locked as the codes show")
        val qa = a.scan(s1.qr)
        val s2 = d.screen<Screen.ShowCode>("step 2") { it.title == "Now scan with the new device" }
        val qc = c.scan(s2.qr)
        // Every device ends unlocked (APP-PROTOCOL.md "Ending unlocked").
        assertTrue(qa.next().let { it is Outcome.Added && lockOpened(it) })
        assertTrue(qc.next().let { it is Outcome.AddedHere && lockOpened(it) })
        d.await("added: the list again") { it.unlocked && it.screen == Screen.VaultList && login(it.entries, "x.com") != null }
        d.lock()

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
        val (d, a, b) = newVault()
        d.lock()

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
        assertTrue(host.next().let { it is Outcome.AddedDevice && lockOpened(it) })
        assertTrue(qc.next().let { it is Outcome.AddedHere && lockOpened(it) })
        d.await("survivor done: the list") { it.unlocked && it.screen == Screen.VaultList }
        d.lock()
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
        d2.await("computer added: the list") { it.unlocked && it.screen == Screen.VaultList }
        assertTrue(host2.next().let { it is Outcome.AddedDevice && lockOpened(it) })
        assertTrue(qs.next().let { it is Outcome.Added && lockOpened(it) })
        assertTrue(d2.state.hasMain)
        d2.lock()
        unlockHosted(d2, a)
        assertEquals(1, d2.state.deviceId)
        lockBoth(d2, a)
    }

    @Test fun passwordImport() {
        val (d, a, b) = newVault()
        d.lock()
        unlockHosted(d, a)
        d.add("dup.com", "me", "same")
        val csv = Files.createTempFile("vd", ".csv")
        Files.writeString(csv, "Title,URL,Username,Password,Notes,OTPAuth\n" +
            "Dup,https://dup.com,me,same,,\n" +
            "Shop,https://shop.example.com/x,buyer,\"p,w\"\"1\",note,\n" +
            ",,,,,\n" +
            "Wifi code,,,,the code is 1234,\n")
        d.model.importPicked(csv)
        val sheet = d.await("import sheet") { it.importSheet != null }.importSheet!!
        assertEquals(2, sheet.plan.count)
        assertEquals(1, sheet.plan.duplicates)
        assertEquals(1, sheet.plan.unusable)
        d.model.confirmImport()
        assertEquals(2, d.await("imported") { it.importSheet?.imported != null }.importSheet!!.imported)
        if (com.vulti.engine.RustCore.imports) assertFailsWith<uniffi.vulti_ffi.VultiException.NotFound>("saved, the plan is let go of") { sheet.plan.entries }
        assertEquals("p,w\"1", login(d.state.entries, "shop.example.com")!!.password)
        assertTrue(eventually { login(a.entries(), "shop.example.com") != null }, "imported logins sync")
        d.model.discardImportFile()
        d.await("discarded") { it.importSheet?.discarded == true }
        assertFalse(Files.exists(csv))
        d.model.closeImport()
        lockBoth(d, a)
    }

    @Test fun autoLockAndSessionLock() {
        val (d, a, b) = newVault()
        d.lock()
        unlockHosted(d, a)
        // The unlock's own sync counts as use until it goes quiet.
        assertTrue(eventually(20_000) { !d.model.syncingNow() }, "the sync went quiet")
        d.model.touch()
        d.now.addAndGet(AUTO_LOCK_MS - 1_000)
        d.model.idleCheckNow()
        Thread.sleep(200)
        assertTrue(d.state.unlocked, "not idle yet")
        d.now.addAndGet(2_000)
        d.model.idleCheckNow()
        d.screen<Screen.Home>("auto-locked")
        assertTrue(eventually { a.link?.linked != true }, "bye reached the phone")
        a.lock()

        unlockHosted(d, a)
        d.platform.lockSession()
        d.screen<Screen.Home>("locked by the session")
        assertFalse(d.state.unlocked)
        a.lock()

        // With a share code up, waiting for the other phone, idle time does not lock; once it is closed it does.
        unlockHosted(d, a)
        a.lock()
        assertTrue(eventually(20_000) { !d.model.syncingNow() }, "the sync went quiet")
        d.model.touch()
        d.model.showShareCode()
        d.screen<Screen.ShowCode>("share code")
        d.now.addAndGet(AUTO_LOCK_MS + 1_000)
        d.model.idleCheckNow()
        Thread.sleep(200)
        assertTrue(d.state.unlocked && d.state.screen is Screen.ShowCode, "a share keeps the vault open")
        d.model.back()
        d.await("code closed") { it.screen !is Screen.ShowCode }
        d.model.idleCheckNow()
        d.screen<Screen.Home>("auto-locked once the share is over")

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
        val (d, a, b) = newVault()
        d.model.deleteVault("delete")
        d.await("must type DELETE") { it.formError == "Type DELETE" }
        d.model.deleteVault("DELETE")
        d.await("deleted") { it.screen is Screen.Home && !it.hasMain }
        d.model.startUnlock(); d.model.unlock("home")
        d.screen<Screen.NoVault>("no vault after delete")
    }

    // ------------------------------------------------------------- sharing

    /** Show share code; [m] scans it. The desktop is left where the run ends. */
    private fun showCode(d: Desk): String {
        d.model.showShareCode()
        val code = d.screen<Screen.ShowCode>("share code") { it.title == "Scan with their device" }
        assertEquals("Only the first time. After that it updates on its own while both have Vulti open", code.hint)
        return code.qr
    }

    private fun row(d: Desk, name: String) = row(d.state, name)
    private fun row(s: UiState, name: String) = s.members.firstOrNull { it.name == name }

    @Test fun sharingWithAPhone() {
        val (d, a, b) = newVault()
        val m = phone("Member One")
        d.add("share-a.example", "ann", "a-pw")
        d.add("share-b.example", "ben", "b-pw")
        val ea = login(d.state.entries, "share-a.example")!!
        val eb = login(d.state.entries, "share-b.example")!!
        d.model.setShared(ea.id, true)
        d.await("marked") { ea.id in it.sharedIds }
        d.model.setPill(Pill.SHARED)
        assertEquals(listOf(ea.id), d.await("shared segment") { it.list.visible.size == 1 }.list.visible.map { it.id })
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
        // The share picture ends ticked, its bar full of what the phone reported (share_progress).
        val shared = d.screen<Screen.Sharing>("shared with") { it.end == true }
        assertEquals("Shared with Member One", shared.title)
        assertEquals("Member One", shared.progress.owner)
        assertTrue(shared.progress.total >= 1 && shared.progress.done == shared.progress.total, "the bar is full")
        val r1 = d.await("tracked") { row(it, "Member One")?.status == ShareStatus.UP_TO_DATE }.let { row(it, "Member One")!! }
        assertEquals("Device", r1.kind)
        assertTrue(r1.lastSeenMs > 0)
        assertEquals("Device · Up to date · Last connected now", r1.line { "now" })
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
        d.screen<Screen.Sharing>("updated") { it.end == true && it.title == "Shared with Member One" }
        val taken = d.await("save taken in") { login(it.entries, "member-new.example") != null }
        assertTrue(login(taken.entries, "member-new.example")!!.id in taken.sharedIds, "and shared")
        d.await("up to date again") { row(it, "Member One")?.status == ShareStatus.UP_TO_DATE }
        assertTrue(m.vaults.sharedSaves().isEmpty(), "delivered saves leave the phone")
        assertEquals(listOf("ben"), m.get("share-b").map { it.username })
        d.model.done()
        // Every device of the owner shows the same.
        d.lock()
        unlockHosted(d, a)
        assertTrue(eventually { a.vault?.sharedState()?.members?.singleOrNull()?.synced?.isNotEmpty() == true }, "tracking syncs")
        lockBoth(d, a)

        // The decoy vault: a member of the real vault is asked about like a new phone
        // (its mark is another vault's); on Don't it is not shared and keeps everything.
        unlockHosted(d, a, name = "not my vault")
        val before = m.vaults.membership()!!.seq
        val q3 = m.joinShare(showCode(d))
        assertEquals("Member One", d.screen<Screen.ShareAsk>("decoy asks").name)
        d.model.answerShare(false)
        assertTrue(q3.next() is Outcome.NotShared, "decoy, Don't: Not shared")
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

    @Test fun folderSaveCarriesItsNotes() {
        // A member account's save in `inbox/<mark>/` with its `.notes` for the owner's devices: read with it (cleaned), deleted with it.
        if (LocalSocket.isWindows) return
        val root = Files.createTempDirectory("vshared").resolve("Vulti")
        val owners = TestOwners()
        val names = mapOf(7001L to "Owner Account", 7002L to "Member Account")
        val member = SharedFolder(root, owners.account(7002, names))
        val owner = SharedFolder(root, owners.account(7001, names))
        val mark = "0123456789abcdef"
        val id = "00112233445566aa"
        member.deliver(byteArrayOf(1, 2, 3), mark, mapOf(id to "c2VhbGVk", "not-a-key-id" to "eA==", "ffeeddccbbaa9988" to "x".repeat(1025)))
        member.deliver(byteArrayOf(4, 5, 6), mark)
        val saves = owner.inbox(mark, setOf(7002))
        assertEquals(2, saves.size)
        val withNotes = saves.single { it.save.contentEquals(byteArrayOf(1, 2, 3)) }
        assertEquals(mapOf(id to "c2VhbGVk"), withNotes.notes, "only well-formed notes are kept")
        assertTrue(Files.exists(withNotes.notesFile) && withNotes.notesFile.fileName.toString() ==
            withNotes.file.fileName.toString().removeSuffix(".bin") + ".notes")
        val plain = saves.single { it.save.contentEquals(byteArrayOf(4, 5, 6)) }
        assertTrue(plain.notes.isEmpty() && !Files.exists(plain.notesFile), "a save without notes has no .notes")
        assertTrue(owner.inbox(mark, setOf(7001)).isEmpty(), "another account's saves are not read")
        saves.forEach { owner.removeSave(it) }
        assertTrue(!Files.exists(withNotes.file) && !Files.exists(withNotes.notesFile), "the .notes goes with its .bin")
    }

    /** Two owner devices of one vault on the same version: each keeps its own folder's package current, then rests. */
    @Test fun twoOwnersEachKeepTheirFolderCurrent() = twoOwners { it }

    /** The same with a second owner whose version digests the same contents differently: neither writes for ever. */
    @Test fun twoOwnersOfDifferentVersionsStopWriting() = twoOwners { "other version: $it" }

    /**
     * The desktop's own share loop (DesktopModel, FolderOwner) and a second
     * one as DesktopModel runs it, on the linked phone's session with a
     * folder of its own, each waking the other over the real link.
     */
    private fun twoOwners(digested: (String) -> String) {
        if (LocalSocket.isWindows) return
        val names = mapOf(7001L to "Owner Account", 7002L to "Member Account")
        /** One computer: its folder, how many packages the owner wrote there, and the member's side. */
        class Computer {
            val root = Files.createTempDirectory("vshared").resolve("Vulti")
            val owners = TestOwners()
            val written = java.util.concurrent.atomic.AtomicInteger()
            val account = owners.account(7001, names)
            val owner = object : com.vulti.desktop.platform.Accounts by account {
                override fun makeSharedFile(path: java.nio.file.Path, data: ByteArray) {
                    if (path.toString().endsWith(".bin")) written.incrementAndGet()
                    account.makeSharedFile(path, data)
                }
            }
            val folder = SharedFolder(root, owner)
            val member = SharedFolder(root, owners.account(7002, names))
        }
        val one = Computer(); val two = Computer()
        val d = Desk(net, "Test PC", sharedDir = one.root, accounts = one.owner).also { desks += it }
        val a = phone("Phone A"); val b = phone("Phone B")
        setup(d, a, b)
        d.add("share-a.example", "ann", "a-pw")
        d.add("share-b.example", "ben", "b-pw")
        d.model.setShared(login(d.state.entries, "share-a.example")!!.id, true)
        d.lock()
        unlockHosted(d, a)
        val second = a.vault!!
        val loop = FolderOwner(two.folder, "Second Owner", digested = digested)
        val io = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            second.listeners.add(object : com.vulti.engine.VaultSession.Listener {
                override fun onContents(contents: uniffi.vulti_ffi.VaultContents) { io.execute { loop.keep(second) } }
            })
            /** Each has written more packages than [before] and none for two seconds; the counts. */
            fun rest(before: Pair<Int, Int>, what: String): Pair<Int, Int> {
                var last = one.written.get() to two.written.get()
                var since = System.currentTimeMillis()
                val ok = eventually(20_000) {
                    val now = one.written.get() to two.written.get()
                    if (now != last) { last = now; since = System.currentTimeMillis() }
                    now.first > before.first && now.second > before.second && System.currentTimeMillis() - since > 2_000
                }
                assertTrue(ok, "$what: no rest, or no package: $last packages written, $before before")
                return last
            }
            val key = com.vulti.desktop.platform.dev.SoftwareDeviceKey.ephemeral().publicKey
            val member = uniffi.vulti_ffi.SharedMember("m1", "Member Account", "mac", key, ByteArray(0), 7002u, com.vulti.engine.nowSeconds().toULong())
            second.addMember(member)
            val first = rest(0 to 0, "a new member")
            assertTrue(first.first <= 2 && first.second <= 2, "one package a folder, or two when both start at once: $first")

            // A change on one: the package in the other's folder is made again too.
            val mark = com.vulti.engine.vaultMark(second.vaultBytes)
            val was = listOf(one, two).map { Files.readAllBytes(it.folder.packageFile(7002, mark)) }
            d.model.setShared(login(d.state.entries, "share-b.example")!!.id, true)
            val changed = rest(first, "a change") // Each its own count: one may have started with two, the other with one.
            for ((c, old) in listOf(one, two).zip(was))
                assertFalse(Files.readAllBytes(c.folder.packageFile(7002, mark)).contentEquals(old), "a change reaches both folders")
            assertTrue(changed.first - first.first <= 2 && changed.second - first.second <= 2, "and is not written again and again: $first, $changed")

            // The member takes each: every owner sees its own package taken, and nothing more is written.
            val sig = second.packageSig("m1")
            for ((c, device) in listOf(one to 1, two to 2)) {
                val own = second.contents.shareStatus.first { it.device.toInt() == device }.members.single()
                c.member.writeSeen(mark, own.sentSeq.toLong(), com.vulti.engine.nowSeconds())
            }
            d.model.cameToFront()
            io.submit { loop.cameToFront(second) }.get()
            assertTrue(eventually { second.sharedState().members.single().let { it.synced.isNotEmpty() && it.lastSeen > 0uL } }, "taken")
            var records = second.contents.shareStatus
            var since = System.currentTimeMillis()
            assertTrue(eventually(20_000) {
                val now = second.contents.shareStatus
                if (now != records) { records = now; since = System.currentTimeMillis() }
                System.currentTimeMillis() - since > 2_000
            }, "the status records rest too")
            assertEquals(changed, one.written.get() to two.written.get(), "a package taken is not sent again")
            assertEquals(sig, second.packageSig("m1"), "a phone member's package does not change with what was sent")
            assertTrue(second.sharedState().members.single().synced in records.map { it.members.single().sent }, "what it took is one of the two")
        } finally {
            io.shutdownNow()
        }
        lockBoth(d, a)
    }

    @Test fun sharingWithAnotherAccount() {
        // Accounts on one computer through a shared folder: POSIX owners and modes (Windows has its own, untested here).
        if (LocalSocket.isWindows) return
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
        // makeSharedFile writes the file whole (owner-only), then opens it to all: wait for the second step.
        fun fileMode(p: java.nio.file.Path): String { eventually(2_000) { mode(p) == "rw-r--r--" }; return mode(p) }
        assertEquals("rwxrwxrwx", mode(root))
        assertEquals("rwxrwxrwx", mode(folder.people))
        assertEquals("rw-r--r--", fileMode(folder.card(7002)))
        // A card not owned by its account does not count.
        val fake = folder.card(7003)
        Files.write(fake, Files.readAllBytes(folder.card(7002)).toString(Charsets.UTF_8).replace("7002", "7003").toByteArray())
        owners.set(fake, 7002)
        setup(d, a, b)
        d.add("share-a.example", "ann", "a-pw")
        d.add("share-d.example", "dan", "d-pw")
        d.model.setShared(login(d.state.entries, "share-a.example")!!.id, true)
        d.model.cameToFront()
        assertEquals(listOf(AccountRow(7002, "Member Account")), d.await("accounts") { it.shareAccounts.isNotEmpty() }.shareAccounts)
        assertTrue(d.state.accountSharing)
        assertTrue(acct.state.offers.isEmpty(), "nothing offered before the owner shares")

        // Share with the account: its package is written, and it is a member that has nothing yet.
        val mark = com.vulti.engine.vaultMark(d.model.vaults.mainVault()!!)
        d.model.shareWithAccount(7002)
        assertTrue(eventually { Files.exists(folder.packageFile(7002, mark)) }, "package written")
        assertEquals("rw-r--r--", fileMode(folder.packageFile(7002, mark)))
        assertEquals("rwxrwxrwx", mode(folder.shares(7002)))
        val r0 = d.await("member row") { row(it, "Member Account") != null }.let { row(it, "Member Account")!! }
        assertEquals("Account here", r0.kind)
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
        assertEquals("rw-r--r--", fileMode(inbox.single().file))
        assertTrue(acct.model.vaults.sharedSaves().isEmpty(), "and leaves the account's own inbox")
        d.model.cameToFront()
        val took = d.await("taken in") { login(it.entries, "acct-new.example") != null }
        assertTrue(login(took.entries, "acct-new.example")!!.id in took.sharedIds)
        assertTrue(eventually { !Files.exists(inbox.single().file) }, "the inbox file is deleted")

        // A shared file (docs/APP-PROTOCOL.md "Files for a member"): its blob goes to <mark>.blobs/<blob id>,
        // over 1 MiB too, and the account opens it in place to the same bytes.
        val big = ByteArray(1_500_000) { (it % 251).toByte() }
        d.model.filePicked(Files.createTempFile("vd", ".bin").also { Files.write(it, big) })
        d.screen<Screen.AddFile>("file form") { !it.tooLarge }
        d.model.saveFile(null, "Shared manual", "")
        val fe = d.await("file saved") { s -> s.entries.any { it.file?.label == "Shared manual" } }.entries.first { it.file?.label == "Shared manual" }
        val blobId = fe.file!!.blob
        val blobFile = folder.blobsDir(7002, mark).resolve(blobId)
        assertFalse(Files.exists(blobFile), "nothing in the folder before the file is shared")
        d.model.setShared(fe.id, true)
        assertTrue(eventually { Files.exists(blobFile) }, "blob written")
        assertEquals("rw-r--r--", fileMode(blobFile))
        assertEquals(7001L, owners.of(blobFile))
        assertTrue(Files.size(blobFile) > 1024 * 1024)
        assertNull(folder.readAny(blobFile), "every other file keeps the 1 MiB rule")
        assertNotNull(folder.blobFrom(mark, 7001, blobId), "a blob may be larger")
        acct.model.get("Shared manual")
        val got = acct.screen<Screen.Home>("shared file found") { it.found != null }.found!!.logins.single()
        assertTrue(got.shared)
        val ref = got.fileRef!!
        assertEquals(blobId, ref.blob)
        assertTrue(acct.model.sharedFileHere(ref))
        assertTrue(acct.model.vaults.memberBlobs.read(blobId) == null, "read in place, not copied")
        val saved = Files.createTempDirectory("vd").resolve("out.bin")
        acct.model.exportSharedFile(ref, saved)
        assertTrue(eventually { Files.exists(saved) && Files.size(saved) == big.size.toLong() }, "exported")
        assertTrue(Files.readAllBytes(saved).contentEquals(big), "the same bytes")
        // A blob file whose hash is not its name does not count; neither does one the owner does not own.
        val right = Files.readAllBytes(blobFile)
        Files.write(blobFile, right.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() })
        assertNull(folder.blobFrom(mark, 7001, blobId), "a wrong-hash blob is ignored")
        Files.write(blobFile, right)
        assertNotNull(folder.blobFrom(mark, 7001, blobId))
        owners.set(blobFile, 7002)
        assertNull(folder.blobFrom(mark, 7001, blobId), "a blob not owned by the owner is ignored")
        assertFalse(acct.model.sharedFileHere(ref))
        owners.set(blobFile, 7001)
        // The owner's app, sharing meanwhile, takes away a blob that is not its own and writes it again.
        assertTrue(eventually { acct.model.sharedFileHere(ref) })
        // One over maxBlobSize() is not read at all.
        val huge = folder.blobsDir(7002, mark).resolve("a".repeat(64))
        java.io.RandomAccessFile(huge.toFile(), "rw").use { it.setLength(uniffi.vulti_ffi.maxBlobSize().toLong() + 1) }
        owners.set(huge, 7001)
        assertFalse(folder.hasBlobFrom(mark, 7001, "a".repeat(64)), "too large")
        assertNull(folder.blobFrom(mark, 7001, "a".repeat(64)))
        // Un-sharing the file deletes its blob (and anything else there) from the folder; the account no longer finds it.
        d.model.setShared(fe.id, false)
        assertTrue(eventually { !Files.exists(blobFile) && !Files.exists(huge) }, "blob deleted when no longer shared")
        // The account takes the new package in a moment after the blob goes: ask until it has.
        assertTrue(eventually(20_000) {
            acct.model.get("Shared manual")
            Thread.sleep(200)
            (acct.state.screen as? Screen.Home)?.notFound == "shared manual"
        }, "no longer shared file")
        d.model.setShared(fe.id, true)
        assertTrue(eventually { Files.exists(blobFile) }, "shared again")

        // A .removed not owned by the owner is ignored; the owner's makes the account leave.
        Files.write(folder.removedFile(7002, mark), ByteArray(0))
        owners.set(folder.removedFile(7002, mark), 7002)
        acct.model.cameToFront()
        Thread.sleep(300)
        assertEquals("Owner Account", acct.state.sharedBy)
        Files.delete(folder.removedFile(7002, mark))
        d.model.removeMember(row(d, "Member Account")!!.id)
        assertTrue(eventually { !Files.exists(pkg) && Files.exists(folder.removedFile(7002, mark)) }, "package gone, .removed written")
        assertFalse(Files.exists(folder.blobsDir(7002, mark)), "the member's blobs go with its package")
        assertEquals(7001L, owners.of(folder.removedFile(7002, mark)))
        d.await("offered again") { it.shareAccounts.isNotEmpty() }
        acct.model.cameToFront()
        acct.screen<Screen.Home>("no longer shared") { it.note == "No longer shared" }
        assertNull(acct.state.sharedBy)
        assertFalse(acct.state.hasMain)
    }

    @Test fun generatePasswordAndLockedEdit() {
        val (d, a, b) = newVault()
        assertEquals(GenStyle(3, true, true), d.state.genStyle)
        val pw = d.model.generatePassword()
        assertTrue(Regex("^([A-Z][a-z]+){3}[0-9]{3}[!@#$%&*?]$").matches(pw), pw)
        d.model.setGenStyle(GenStyle(2, digits = false, special = false))
        assertTrue(Regex("^([A-Z][a-z]+){2}$").matches(d.model.generatePassword()))
        assertEquals("Takes about 21 seconds to guess. Turn off what a site does not allow; add a word to make up for it.", d.await("style") { it.genStyle.words == 2 }.genStyle.strengthLine)
        d.model.saveEntry(null, "site.com", "old", "p0", "old notes", true, null)
        d.screen<Screen.Detail>("saved")
        d.lock()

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

    @Test fun lockedEditOfUsernameAndNotesSaysNoNewPassword() {
        val (d, a, _) = newVault()
        d.model.saveEntry(null, "site.com", "old", "p0", "old notes", true, null)
        d.screen<Screen.Detail>("saved")
        d.lock()
        d.model.get("site.com")
        val found = d.screen<Screen.Home>("found") { it.found != null }.found!!.logins.single()
        d.model.editLocked(found)
        val form = d.screen<Screen.AddLocked>("edit") { it.edit }
        d.model.saveLocked("site.com", "new", form.password, "new notes")
        d.screen<Screen.Home>("saved edit") { it.note == "Saved. Approve it at next unlock." }
        unlockHosted(d, a)
        val pending = d.await("pending") { it.pending.isNotEmpty() }
        val p = pending.pending.single()
        assertTrue(p.keepsPassword, "the form's password was left alone")
        assertEquals(listOf("old → new", "Notes: new notes"), pendingChanges(p, pending.entries))
        lockBoth(d, a)
    }

    /** SPEC.md 6.23: unlocked, the browser fills the vault's whole code; locked, only this device's piece, so no code. */
    @Test fun browserFillsTheCodeOnlyWhileUnlocked() {
        val (d, a, _) = newVault()
        d.model.saveEntry(null, "site.com", "old", "p0", "", true, uniffi.vulti_ffi.totpFromSecret("JBSWY3DPEHPK3PXP", "Site", "old"))
        d.screen<Screen.Detail>("saved")
        val open = d.model.browserActions.query("site.com").getOrThrow().single()
        assertTrue(open.totp?.let { it.piece.toInt() == 0 && it.secret.isNotEmpty() } == true, "unlocked: the whole code")
        assertTrue(BrowserRequests.credential(open).containsKey("totp"), "the extension gets the code")
        d.lock()
        val locked = d.model.browserActions.query("site.com").getOrThrow().single()
        assertTrue((locked.totp?.piece?.toInt() ?: 0) != 0, "locked: only this device's piece, not ${locked.totp?.let { "piece ${it.piece}" } ?: "no code"}")
        assertEquals(true, BrowserRequests.credential(locked)["codeElsewhere"], "the code shows on the other device")
        unlockHosted(d, a)
        lockBoth(d, a)
    }

    /** The page a login was saved on stays with it as its login page, as the Mac keeps it: unlocked, locked, and from the decoy vault. */
    @Test fun aSaveFromTheBrowserKeepsItsPage() {
        val (d, a, _) = newVault()
        fun save(host: String, url: String?) = assertEquals(true, BrowserRequests.handle(mapOf("type" to "save", "host" to host,
            "username" to "me", "password" to "pw") + (url?.let { mapOf("url" to it) } ?: emptyMap()), d.model.browserActions)["ok"], host)
        fun page(host: String): String? = d.await("saved $host") { login(it.entries, host) != null }.let { login(it.entries, host)!!.loginUrl }
        save("open.example", "https://open.example/account/login")
        assertEquals("https://open.example/account/login", page("open.example"))
        save("www.plain.example", null)
        assertEquals("https://www.plain.example/", page("plain.example"), "no page given: the host it was saved on, as on the Mac")
        save("front.example", "https://front.example/")
        assertNull(page("front.example"), "the site's own front page says nothing")
        d.lock()
        save("later.example", "https://accounts.later.example/signin")
        unlockHosted(d, a, name = "not my vault")
        save("decoy.example", "https://decoy.example/signin")
        assertEquals("https://decoy.example/signin", page("decoy.example"))
        lockBoth(d, a)
        unlockHosted(d, a)
        assertEquals("https://accounts.later.example/signin", page("later.example"), "saved while locked")
        assertEquals("https://decoy.example/signin", page("decoy.example"), "saved in the decoy vault, kept for the main one")
        lockBoth(d, a)
    }

    /**
     * Fill finds a login on every page of its site; Edit and Save 2FA code from such a page find the same one,
     * as on the Mac, and never a retired login or a passkey with that username.
     */
    @Test fun browserEditFindsWhatFillFound() {
        val (d, a, _) = newVault()
        val actions = d.model.browserActions
        fun edit(host: String, password: String, vararg more: Pair<String, String>) =
            BrowserRequests.handle(mapOf("type" to "edit", "host" to host, "username" to "me", "password" to password) + more, actions)
        fun now(host: String, username: String = "me") = d.model.state.value.entries.filter { it.host == host && it.username == username && !it.deleted }
        d.add("bank.com", "me", "p0")
        for (page in listOf("www.bank.com", "login.bank.com", "bank.com")) {
            assertEquals(listOf("me"), actions.query(page).getOrThrow().map { it.username }, "Fill on $page")
            assertEquals(true, edit(page, "on $page")["ok"], "Edit on $page")
            assertTrue(eventually { now("bank.com").single().password == "on $page" }, "changed from $page")
        }
        // Two on one site: the one saved for this very host.
        d.add("login.bank.com", "me", "q0")
        assertEquals(true, edit("login.bank.com", "q1")["ok"])
        assertTrue(eventually { now("login.bank.com").single().password == "q1" && now("bank.com").single().password == "on bank.com" }, "the host's own")
        // A retired login with the same username stays as it is.
        d.add("old.example", "me", "r-old")
        d.model.setRetired(now("old.example").single().id, true)
        d.await("retired") { st -> st.entries.any { it.host == "old.example" && it.retiredAt > 0uL } }
        assertEquals("This login is no longer in the vault.", edit("old.example", "x")["error"])
        d.add("old.example", "me", "r-new")
        d.await("the new one beside it") { now("old.example").size == 2 }
        assertEquals(true, edit("www.old.example", "r-new2")["ok"])
        assertTrue(eventually { now("old.example").map { it.password }.toSet() == setOf("r-old", "r-new2") }, "only the live one changes")
        // Save 2FA code, unlocked, from a page of the site.
        val code = uniffi.vulti_ffi.totpFromSecret("JBSWY3DPEHPK3PXP", "Old", "me")
        assertTrue(actions.addCode(code, "www.old.example", "me").getOrNull() is AddedCode.Saved, "the code goes on it")
        // With the vault open, a page of the site gets the whole code, not this computer's piece.
        assertTrue(eventually { now("old.example").any { it.totp != null } }, "the code is on the login")
        val open = actions.query("www.old.example").getOrThrow().first { it.username == "me" }
        assertEquals(0, open.totp!!.piece.toInt(), "unlocked: the whole code")
        // Locked, the same page edits the same login.
        d.lock()
        assertEquals(true, edit("www.old.example", "r-new3")["ok"])
        unlockHosted(d, a)
        val p = d.await("pending") { it.pending.isNotEmpty() }.pending.single()
        assertTrue(now("old.example").single { it.retiredAt == 0uL }.id in p.matches, "it is for the login")
        lockBoth(d, a)
    }

    /** A picture with two QR codes (the authenticator app's own link beside the setup code): the setup code is found. */
    @Test fun saves2faCodeFromAPictureWithTwoQrCodes() {
        val link = "otpauth://totp/Shop:me?secret=JBSWY3DPEHPK3PXP&issuer=Shop"
        fun qr(text: String): java.awt.image.BufferedImage {
            val m = com.google.zxing.qrcode.QRCodeWriter().encode(text, com.google.zxing.BarcodeFormat.QR_CODE, 260, 260)
            return java.awt.image.BufferedImage(260, 260, java.awt.image.BufferedImage.TYPE_INT_RGB).also { i ->
                for (y in 0 until 260) for (x in 0 until 260) i.setRGB(x, y, if (m.get(x, y)) 0 else 0xffffff)
            }
        }
        fun picture(vararg texts: String): ByteArray {
            val all = java.awt.image.BufferedImage(300 * texts.size + 40, 340, java.awt.image.BufferedImage.TYPE_INT_RGB)
            val g = all.createGraphics()
            g.color = java.awt.Color.WHITE; g.fillRect(0, 0, all.width, all.height)
            texts.forEachIndexed { i, t -> g.drawImage(qr(t), 40 + 300 * i, 40, null) }
            g.dispose()
            return java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(all, "png", it) }.toByteArray()
        }
        val app = "https://apps.example/authenticator"
        assertEquals("me", SetupCode.find(listOf(picture(link)), "", "shop.example")?.account)
        assertEquals("me", SetupCode.find(listOf(picture(app, link)), "", "shop.example")?.account, "beside another code")
        assertEquals("me", SetupCode.find(listOf(picture(link, app)), "", "shop.example")?.account, "on either side")
        assertNull(SetupCode.find(listOf(picture(app)), "", "shop.example"))
    }

    @Test fun lockedSave2faCodeAddsOnlyTheCode() {
        val (d, a, _) = newVault()
        d.model.saveEntry(null, "site.com", "old", "p0", "old notes", true, null)
        d.screen<Screen.Detail>("saved")
        d.lock()
        val saved = d.model.browserActions.addCode(uniffi.vulti_ffi.totpFromSecret("JBSWY3DPEHPK3PXP", "Site", "old"), "site.com", "old")
        assertTrue(saved.getOrNull() is AddedCode.Saved, "saved while locked: $saved")
        unlockHosted(d, a)
        val pending = d.await("pending") { it.pending.isNotEmpty() }
        val p = pending.pending.single()
        assertEquals(listOf("totp"), p.changes)
        assertEquals(listOf("old", "2FA code added"), pendingChanges(p, pending.entries))
        d.model.resolve(p, uniffi.vulti_ffi.SaveResolution.Update(p.matches.single()))
        val done = d.await("the code is on the login") { st -> login(st.entries, "site.com")?.let { it.totp != null || it.ownerCode } == true }
        val e = login(done.entries, "site.com")!!
        assertEquals(listOf("old", "p0", "old notes"), listOf(e.username, e.password, e.notes), "nothing else changes")
        lockBoth(d, a)
    }

    @Test fun desktopJoinsByScanningAPhonesShareCode() {
        val (d, a, b) = newVault()
        d.add("shared.example", "sue", "s-pw")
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
        d.lock()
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

    // ------------------------------------------------------- automatic sync

    /** The desktop's own auto=1 instance: advertised while its vault is unlocked, under 16 random hex characters. */
    private fun deskInstance(d: Desk): String? = net.autoAds.keys.firstOrNull { k -> phones.none { it.auto.instance == k } }

    /**
     * A camera ask that comes late (APP-PROTOCOL.md "Opening the camera on
     * the other devices"): its code went up before the vault here was
     * opened, so that unlock was what it asked for, and the list stays open.
     * One that went up after the vault was opened locks it and opens the
     * camera, as before.
     */
    @Test fun aLateCameraAskDoesNotLockAVaultJustOpened() {
        val (d, a, b) = newVault()
        d.lock(); a.lock(); b.lock()
        // A's code goes up while it reaches no one (its automatic sync is off): the ask waits to be sent.
        val early = a.auto.scanAsk("unlock", a.name)
        Thread.sleep(3_000)
        unlockHosted(d, b)
        // A connects now: its ask, still open, goes to the desktop on that session, 3 s old.
        a.auto.start()
        assertTrue(eventually { a.auto.instance != null }, "A's automatic sync runs")
        Thread.sleep(4_000)
        assertEquals(Screen.VaultList, d.state.screen, "the ask from before the unlock leaves the list open")
        assertTrue(d.state.unlocked, "and the vault unlocked")
        a.auto.scanAskEnd(early)
        // A code that goes up now, the vault opened well before it: the list locks and the camera opens.
        val now = a.auto.scanAsk("export", a.name)
        d.screen<Screen.Scan>("an ask from after the unlock opens the camera", 30_000)
        assertFalse(d.state.unlocked, "locked first")
        a.auto.scanAskEnd(now)
        d.screen<Screen.Home>("its end closes the camera it opened", 30_000)
        a.auto.stop()
    }

    /**
     * The desktop as the automatic host (APP-PROTOCOL.md "Automatic sync"),
     * with the engine's own SyncAdvertiser / SyncBrowser over the in-memory
     * network: a locked phone's inbox and Get, a member's update with no
     * scan, two unlocked devices linking by themselves, the decoy vault
     * giving nothing, and QR unlocks still working.
     */
    @Test fun automaticSyncWithTheDesktopAsHost() {
        val (d, a, b) = newVault()
        val m = phone("Member One")
        assertTrue(eventually { deskInstance(d) != null }, "the unlocked desktop advertises auto=1")
        assertTrue(deskInstance(d)!!.matches(Regex("[0-9a-f]{16}")))
        d.add("kept.example", "k", "k33p")

        // ---- a locked phone: its inbox reaches the desktop's vault, a device package comes back
        assertTrue(a.vaults.mainRoster() != null, "the phone keeps its roster beside its main vault")
        a.addLocked("phone-locked.example", "pa", "pl0cked")
        assertEquals(1, a.store.inboxCount)
        val approvalsBefore = a.approvals
        a.auto.start()
        d.await("the phone's locked save joined the vault") { login(it.entries, "phone-locked.example")?.password == "pl0cked" }
        assertTrue(eventually { a.store.devicePackage != null && a.store.inboxCount == 0 && a.deviceSynced > 0 }, "package stored, inbox taken")
        // A locked owner device hosts too, for the vault's other locked devices (APP-PROTOCOL.md "Two locked devices").
        assertNotNull(a.auto.instance, "a locked owner phone advertises too")
        d.await("Settings shows the phone's sync") { s -> s.devices.firstOrNull { it.id == 2 }?.syncedAtMs != null }
        // A change while connected: a new package, and the phone's next Get finds it.
        val first = a.store.devicePackage
        d.add("desk-new.example", "dn", "d3sk")
        assertTrue(eventually { a.store.devicePackage != null && !a.store.devicePackage!!.contentEquals(first) }, "a new package while connected")
        assertEquals(listOf("d3sk"), a.get("desk-new.example").map { it.password }, "the phone's Get opens the package first")
        assertNull(a.store.devicePackage, "used, then deleted")
        assertEquals(listOf("k33p"), a.get("kept.example").map { it.password })
        assertEquals(approvalsBefore + 2, a.approvals, "nothing asked but the phone's own Gets")

        // ---- a member: joins by the share code once, then is updated with no scan
        val ek = login(d.state.entries, "kept.example")!!
        val en = login(d.state.entries, "desk-new.example")!!
        d.model.setShared(ek.id, true)
        d.await("shared") { ek.id in it.sharedIds }
        d.model.openSettings()
        d.screen<Screen.Settings>("settings")
        val q = m.joinShare(showCode(d))
        d.screen<Screen.ShareAsk>("asked")
        d.model.answerShare(true)
        assertTrue(q.next() is Outcome.SharedBy, "joined")
        // The share run has ended here (and with it the pause of automatic sync) once its result shows.
        // A guest that connects while the host is paused is closed and does not retry that appearance (AutoSync).
        d.screen<Screen.Sharing>("shared with") { it.end == true && it.title == "Shared with Member One" }
        Thread.sleep(300)
        d.model.done()
        m.auto.start()
        assertTrue(eventually { m.memberUpdated > 0 }, "the member connects to the desktop by itself")
        val updates = m.memberUpdated
        d.model.setShared(en.id, true)
        assertTrue(eventually { m.memberUpdated > updates && m.store.waitingShare != null }, "a change to what is shared reaches it, stored sealed")
        val sent = m.memberUpdated
        Thread.sleep(1_500)
        assertEquals(sent, m.memberUpdated, "recording that it took the package sends no other")
        assertEquals(listOf("d3sk"), m.get("desk-new.example").map { it.password }, "its next Get opens the waiting package")
        assertNull(m.store.waitingShare)
        d.await("the owner's row: up to date") { row(it, "Member One")?.status == ShareStatus.UP_TO_DATE }
        assertEquals(1, m.shareApprovals, "the member was asked once, at the scan")

        // ---- a QR unlock between the phones while the desktop advertises: the guest gets past it
        a.auto.paused = true // a QR session comes first
        a.qrs.clear()
        val hq = a.host("home")
        val gq = b.scan(a.qrs.next())
        val ho = hq.next(); val go = gq.next()
        a.auto.paused = false
        assertTrue(net.autoAds.isNotEmpty() && b.adopt(go) && a.adopt(ho), "QR unlock with an automatic host on the network ($ho / $go)")
        // Two unlocked devices of the vault link by themselves; the desktop shows it like the unlock's link.
        // The desktop's setup records no device names, so the name is the one the phone recorded in the vault, else "phone".
        d.await("linked by automatic sync") { it.linkedTo != null }
        assertTrue(eventually { a.liveAutoLinks().singleOrNull()?.peerId == 1 }, "one link, with device 1")
        d.model.saveEntry(null, "over-auto.example", "o", "0ver", "", true, null)
        assertTrue(eventually { login(a.entries(), "over-auto.example") != null }, "the automatic link syncs")
        d.await("Synced <time>") { it.syncedAtMs > 0 }
        a.lock(); b.lock()
        d.await("the link ends when the phone locks") { it.linkedTo == null }

        // ---- the desktop in its decoy vault: nothing taken, nothing stored, nothing shown
        val unlockedAs = deskInstance(d)
        d.lock()
        // Locked owner devices host too ("Two locked devices"), under a new instance name.
        assertTrue(eventually { deskInstance(d).let { it != null && it != unlockedAs } }, "the locked desktop advertises under a new name")
        a.addLocked("waits.example", "w", "w8")
        unlockHosted(d, b, name = "not my vault")
        assertTrue(eventually { deskInstance(d) != null }, "the decoy vault advertises like any vault")
        // From here on (the locked desktop and phone may have swapped saves before): the decoy gives and takes nothing.
        val synced = a.deviceSynced
        val pkg = a.store.devicePackage
        val mSeq = m.vaults.membership()!!.seq
        val mUpdated = m.memberUpdated
        Thread.sleep(1_500)
        assertEquals(1, a.store.inboxCount, "the phone's save stays in its inbox")
        assertEquals(synced, a.deviceSynced)
        assertTrue(a.store.devicePackage.contentEquals(pkg))
        assertNull(login(d.state.entries, "waits.example"))
        assertEquals(mSeq, m.vaults.membership()!!.seq)
        assertEquals(mUpdated, m.memberUpdated)
        assertTrue(m.vaults.isMember())
        lockBoth(d, b)

        // ---- the real vault again (a QR unlock while the phones browse): now the save is taken
        unlockHosted(d, b)
        d.await("the waiting save arrives") { login(it.entries, "waits.example") != null }
        assertTrue(eventually { a.store.inboxCount == 0 && m.memberUpdated > mUpdated }, "and the member is updated again")
        lockBoth(d, b)
    }

    /** The desktop locked, as a guest: its locked saves reach an unlocked phone, and its next Get sees the phone's new login. */
    @Test fun automaticSyncWithTheDesktopAsGuest() {
        val (d, a, b) = newVault()
        d.add("first.example", "f", "f1rst")
        d.lock()
        assertTrue(Files.isRegularFile(d.dir.resolve("store/main.roster")), "the roster beside the main vault")
        d.model.openAddLocked("desk-locked.example")
        d.screen<Screen.AddLocked>("add")
        d.model.saveLocked("desk-locked.example", "dl", "dl0cked")
        d.screen<Screen.Home>("saved") { it.note == "Saved. Joins the vault at next unlock." }
        // The locked home says so, and the save has its note beside it.
        val inbox = d.dir.resolve("store/inbox")
        fun notes() = Files.list(inbox).use { s -> s.filter { it.fileName.toString().endsWith(".note") }.count() }
        assertTrue(eventually { d.model.state.value.unsynced == 1 } && notes() == 1L, "one unsynced change, with its note")
        d.model.openInbox()
        val listed = d.screen<Screen.Inbox>("inbox").waiting
        assertEquals(listOf("desk-locked.example dl Added"), listed.changes.map { "${it.site} ${it.username} ${it.what}" })
        d.model.back()
        d.screen<Screen.Home>("home again")

        // The phones unlock with each other; phone A hosts automatic sync.
        a.auto.start()
        a.qrs.clear()
        val hq = a.host("home")
        val gq = b.scan(a.qrs.next())
        assertTrue(a.adopt(hq.next()) && b.adopt(gq.next()), "the phones unlock")
        assertTrue(eventually { login(a.entries(), "desk-locked.example")?.password == "dl0cked" }, "the desktop's locked save reached the phone")
        assertTrue(eventually { DesktopStore.unsyncedSaves(d.dir.resolve("store")).isEmpty() && Files.isRegularFile(d.dir.resolve("store/device.bin")) },
            "the desktop's inbox was taken and its device package stored")
        assertTrue(eventually { d.model.state.value.unsynced == 0 } && notes() == 0L,
            "the note went with the save, and the label is gone without anything done here")
        val pkg = d.dir.resolve("store/device.bin")
        val before = Files.readAllBytes(pkg)
        a.vault!!.add("phone-new.example", "pn", "ph0ne", "")
        assertTrue(eventually { Files.isRegularFile(pkg) && !Files.readAllBytes(pkg).contentEquals(before) }, "a new package while connected")
        val asked = d.platform.userCheck.asked.size
        d.model.get("phone-new.example")
        assertEquals(listOf("ph0ne"), d.screen<Screen.Home>("found the phone's login") { it.found != null }.found!!.logins.map { it.password })
        assertEquals(asked + 1, d.platform.userCheck.asked.size, "one check: the Get's own")
        assertTrue(eventually { !Files.exists(pkg) }, "the package was used and deleted (after the answer)")
    }

    /**
     * Files dropped on the window while locked (docs/APP-UI.md "Files from
     * other apps"), through the model: one user check for all, each a
     * locked save listed as "File added"; at the next unlock a file entry
     * naming the blob kept here, which the phone asks for. A no saves nothing.
     */
    @Test fun filesDroppedWhileLocked() {
        val (d, a, _) = newVault()
        d.lock()
        val tmp = Files.createTempDirectory("vd-drop")
        val scan = tmp.resolve("locked-scan.pdf").also { Files.writeString(it, "%PDF locked drop contents") }
        val other = tmp.resolve("other.txt").also { Files.writeString(it, "other contents") }
        val blobs = d.dir.resolve("store/blobs")
        fun blobCount() = if (Files.isDirectory(blobs)) Files.list(blobs).use { it.count() } else 0L
        val held = blobCount()

        // Two files (one on its own opens the locked Add form instead).
        val refused = d.platform.userCheck.asked.size
        d.platform.userCheck.answer = { false }
        d.model.filesDropped(listOf(scan, other))
        assertTrue(eventually { d.platform.userCheck.asked.size == refused + 1 }, "the drop asks its user check")
        Thread.sleep(300)
        assertEquals(0, d.state.unsynced)
        assertEquals(held, blobCount(), "no blob written after a no")
        d.platform.userCheck.answer = { true }

        val asked = d.platform.userCheck.asked.size
        d.model.filesDropped(listOf(scan, other))
        d.screen<Screen.Home>("saved") { it.note == "2 files saved. They join the vault at next unlock" }
        assertEquals(listOf("Add 2 files"), d.platform.userCheck.asked.drop(asked), "one user check for both")
        assertTrue(eventually { d.model.state.value.unsynced == 2 }, "two unsynced changes")
        assertEquals(held + 2, blobCount(), "both blobs are kept here")
        d.model.openInbox()
        val listed = d.screen<Screen.Inbox>("inbox").waiting
        assertEquals(setOf("locked-scan|locked-scan.pdf|File added", "other|other.txt|File added"),
            listed.changes.map { "${it.site}|${it.username}|${it.what}" }.toSet())
        d.model.back()
        d.screen<Screen.Home>("home again")

        unlockHosted(d, a)
        val file = d.await("the files joined the vault") { s -> s.entries.count { it.file != null && !it.deleted } == 2 }
            .entries.first { it.file?.name == "locked-scan.pdf" }
        assertEquals("locked-scan", file.file!!.label)
        assertEquals("", file.file!!.folder)
        assertTrue(file.file!!.blob in d.state.held, "its blob is the one kept here")
        assertTrue(DesktopStore.unsyncedSaves(d.dir.resolve("store")).isEmpty(), "the inbox was taken in")
        assertTrue(eventually { a.store.blobs.containsKey(file.file!!.blob) }, "the phone asks for the blob and gets it")
        lockBoth(d, a)
    }

    /** The daily reminder: a locked save older than 12 hours at 10:00 shows it once that day; the inbox emptying removes it. */
    @Test fun dailyReminder() {
        val (d, a, b) = newVault()
        d.lock()
        d.model.openAddLocked("later.example")
        d.screen<Screen.AddLocked>("add")
        d.model.saveLocked("later.example", "l", "l8r")
        d.screen<Screen.Home>("saved") { it.note != null }
        val reminders = d.platform.reminders
        Thread.sleep(300)
        assertTrue(reminders.none { it != null }, "not yet: the save is new")

        // Two days later at 10:05.
        val zone = java.time.ZoneId.systemDefault()
        val at = java.time.LocalDate.now(zone).plusDays(2).atTime(10, 5).atZone(zone).toInstant().toEpochMilli()
        d.now.set(at)
        d.model.reminderCheckNow()
        assertTrue(eventually { reminders.lastOrNull() == Reminder.text(1) }, "shown: $reminders")
        d.model.reminderCheckNow()
        d.now.set(at + 3 * 60 * 60_000)
        d.model.reminderCheckNow()
        Thread.sleep(300)
        assertEquals(1, reminders.count { it != null }, "once a day")
        // The next day again, while it waits.
        d.now.set(at + 24 * 60 * 60_000)
        d.model.reminderCheckNow()
        assertTrue(eventually { reminders.count { it != null } == 2 }, "again the next day")

        // Off: removed, and not shown.
        d.model.setRemindUnsynced(false)
        d.await("switch off") { !it.remindUnsynced }
        assertTrue(eventually { reminders.lastOrNull() == null }, "removed when switched off")
        d.now.set(at + 2 * 24 * 60 * 60_000)
        d.model.reminderCheckNow()
        Thread.sleep(300)
        assertEquals(2, reminders.count { it != null })
        d.model.setRemindUnsynced(true)
        assertTrue(eventually { reminders.count { it != null } == 3 }, "on again: today's")

        // The unlock takes the inbox in: the reminder goes.
        unlockHosted(d, a)
        assertTrue(eventually { reminders.lastOrNull() == null }, "cancelled when the inbox is empty")
        lockBoth(d, a)
    }
}
