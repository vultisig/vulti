// The unlocked vault's newer pages over loopback, on the real model: cards
// and other items, a login's login page and Open site, Password health with
// the breach check (a made-up range reply, never the network), Activity
// with a locked Get, and Backup and export (encrypted backup, restore, CSV).
package com.vulti.desktop.core

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VaultFeaturesTest : LoopbackHarness() {
    private val dir: Path = Files.createTempDirectory("vfeat")

    @AfterTest fun deleteDir() = Fs.deleteTree(dir)

    @Test fun itemsAreAddedAndEdited() {
        val (d, a, _) = newVault()
        d.model.openAddItem("card")
        d.screen<Screen.Edit>("new card form") { it.kind == "card" && it.id == null }
        d.model.saveItem(null, "card", "Example Visa", mapOf("number" to "4111111111111111", "cvv" to "123"), "example notes")
        val shown = d.screen<Screen.Detail>("card detail")
        val card = d.await("card saved") { s -> s.entries.any { it.id == shown.id } }.entries.first { it.id == shown.id }
        val item = assertNotNull(card.item)
        assertEquals("card", item.kind)
        assertEquals("Example Visa", item.title)
        assertEquals("4111111111111111", item.fields["number"])
        assertEquals("example notes", card.notes)
        assertEquals("", card.host, "an item is not a login")
        // Back from the detail goes to the list.
        d.model.back()
        d.await("list") { it.screen == Screen.VaultList }

        // Edit: the kind's fields are replaced, the rest kept.
        d.model.openEdit(card.id)
        d.screen<Screen.Edit>("edit") { it.id == card.id }
        d.model.saveItem(card.id, "card", "Example Visa 2", mapOf("number" to "4111111111111111", "expiry" to "12/29"), "")
        val edited = d.await("edited") { s -> s.entries.any { it.id == card.id && it.item?.title == "Example Visa 2" } }
            .entries.first { it.id == card.id }
        assertEquals("12/29", edited.item!!.fields["expiry"])
        assertNull(edited.item!!.fields["cvv"], "an emptied field is gone")
        assertEquals(card.createdAt, edited.createdAt)

        // A Wi-Fi network with its choice, and a note with only its text.
        d.model.saveItem(null, "wifi", "Home", mapOf("ssid" to "Example-Home", "password" to "fake-wifi"), "")
        d.await("wifi") { s -> s.entries.any { it.item?.kind == "wifi" && it.item?.fields?.get("password") == "fake-wifi" } }
        d.model.saveItem(null, "note", "", emptyMap(), "just some example text")
        d.await("note") { s -> s.entries.any { it.item?.kind == "note" && it.notes == "just some example text" } }

        // The phone gets them at the next unlock.
        d.lock()
        unlockHosted(d, a)
        assertTrue(eventually { a.entries().count { it.item != null && !it.deleted } == 3 }, "the phone has the items")
        lockBoth(d, a)
    }

    /**
     * A card's or ID's photos (APP-UI.md "Scan card and Scan ID"): saved as photo
     * files in "Scans" named by the item's `photos` field; an edit keeps them,
     * one removed on the form is deleted, and deleting the item deletes them.
     */
    @Test fun itemPhotosAreKeptAndDeletedWithTheItem() {
        val (d, _, _) = newVault()
        val jpeg = photoJpeg(java.awt.image.BufferedImage(40, 30, java.awt.image.BufferedImage.TYPE_INT_RGB))
        val fields = mapOf("document" to "Driver's licence", "number" to "D1234562", "name" to "Sam Lee", "issuer" to "NT, AUS")
        fun live(s: UiState, id: String) = s.entries.firstOrNull { it.id == id && !it.deleted }
        d.model.saveItemPhotos(null, "identity", "Example licence", fields, "", emptyList(), listOf(jpeg))
        val shown = d.screen<Screen.Detail>("ID detail")
        var s = d.await("ID saved") { st -> live(st, shown.id) != null }
        val id = live(s, shown.id)!!
        val photos = uniffi.vulti_ffi.itemPhotos(id.item!!)
        assertEquals(1, photos.size)
        val photo = assertNotNull(live(s, photos[0])?.file, "the photo is a file entry")
        assertEquals("Sam Driver's licence NT photo", photo.label)
        assertEquals("Scans", photo.folder)
        assertEquals("image/jpeg", photo.mime)
        assertEquals("D1234562", id.item!!.fields["number"])
        val read = java.util.concurrent.LinkedBlockingQueue<java.util.Optional<ByteArray>>()
        d.model.photoBytes(photos[0]) { read.put(java.util.Optional.ofNullable(it)) }
        assertTrue(read.poll(5, java.util.concurrent.TimeUnit.SECONDS)!!.get().contentEquals(jpeg), "the thumbnail reads the photo")

        // An edit keeps it; a second photo joins it, oldest first.
        d.model.saveItemPhotos(id.id, "identity", "Example licence", fields + ("issuer" to "CA, USA"), "", photos, listOf(jpeg))
        s = d.await("edited") { st -> live(st, id.id)?.item?.let { uniffi.vulti_ffi.itemPhotos(it).size } == 2 }
        val two = uniffi.vulti_ffi.itemPhotos(live(s, id.id)!!.item!!)
        assertEquals(photos[0], two[0])
        assertEquals("CA, USA", live(s, id.id)!!.item!!.fields["issuer"])
        // A plain save (no photos given) keeps them too.
        d.model.saveItem(id.id, "identity", "Example licence", fields, "")
        Thread.sleep(300)
        assertEquals(two, uniffi.vulti_ffi.itemPhotos(live(d.state, id.id)!!.item!!))

        // Removed on the form: deleted at Save.
        d.model.saveItemPhotos(id.id, "identity", "Example licence", fields, "", listOf(two[0]), emptyList())
        d.await("one removed") { st -> live(st, two[1]) == null && live(st, id.id)?.item?.let { uniffi.vulti_ffi.itemPhotos(it) } == listOf(two[0]) }

        // Delete: the item and its photo.
        d.model.delete(id.id)
        d.await("deleted with its photo") { st -> live(st, id.id) == null && live(st, two[0]) == null }
    }

    /** Join on a Wi-Fi item: the network as stored goes to the system; the line says how it went. */
    @Test fun wifiJoin() {
        val (d, a, _) = newVault()
        val joined = java.util.concurrent.LinkedBlockingQueue<com.vulti.desktop.platform.WifiNetwork>()
        var why: String? = null
        d.platform.wifiJoin = com.vulti.desktop.platform.WifiJoin { n -> joined.put(n); why }
        d.lock(); unlockHosted(d, a)
        d.await("Join offered") { it.canJoinWifi }
        d.model.saveItem(null, "wifi", "Home", mapOf("ssid" to "Example-Home", "password" to "fake-wifi"), "")
        d.screen<Screen.Detail>("detail")
        d.model.joinWifi("Example-Home", "fake-wifi")
        val n = joined.poll(5, java.util.concurrent.TimeUnit.SECONDS)!!
        assertEquals(Triple("Example-Home", "fake-wifi", "WPA"), Triple(n.ssid, n.password, n.security))
        d.await("joined") { it.joinLine == "Joined Example-Home" }
        why = "Insufficient privileges"
        d.model.joinWifi("Example-Home", "fake-wifi")
        d.await("refused") { it.joinLine == "Couldn't join Example-Home: Insufficient privileges" }
        d.model.back()
        d.await("the line goes with the screen") { it.screen == Screen.VaultList && it.joinLine == null }
        lockBoth(d, a)
    }

    @Test fun loginPageIsKeptAndOpened() {
        val (d, _, _) = newVault()
        d.model.saveEntry(null, "example.com", "alex", "fake-password", "", true, null, "accounts.example.com/signin")
        val shown = d.screen<Screen.Detail>("detail")
        val e = d.await("saved") { s -> s.entries.any { it.id == shown.id } }.entries.first { it.id == shown.id }
        assertEquals("https://accounts.example.com/signin", e.loginUrl)
        // Open site: that page.
        val open = uniffi.vulti_ffi.openSiteUrl(e.host, e.loginUrl)!!
        d.model.openSite(open)
        assertTrue(eventually { d.opened.contains("https://accounts.example.com/signin") }, "opened ${d.opened}")
        // Not a web address: nothing opens.
        d.model.openSite("file:///etc/passwd")
        Thread.sleep(100)
        assertEquals(1, d.opened.size)
        // A mail link in a note: its address, without a file to attach.
        d.model.openSite("mailto:sam@example.com?attach=/etc/passwd")
        assertTrue(eventually { d.opened.contains("mailto:sam@example.com") }, "opened ${d.opened}")

        // Edit: emptied, the login page is gone and Open site is the site's own page.
        d.model.saveEntry(e.id, "example.com", "alex", "fake-password", "", true, null, "")
        val cleared = d.await("cleared") { s -> s.entries.any { it.id == e.id && it.loginUrl == null } }.entries.first { it.id == e.id }
        assertEquals("https://example.com/", uniffi.vulti_ffi.openSiteUrl(cleared.host, cleared.loginUrl))
        // The site's own page alone is not kept.
        d.model.saveEntry(e.id, "example.com", "alex", "fake-password", "", true, null, "https://example.com/")
        Thread.sleep(300)
        assertNull(d.state.entries.first { it.id == e.id }.loginUrl)
        // A one-time code added later keeps the login page.
        d.model.saveEntry(e.id, "example.com", "alex", "fake-password", "", true, null, "https://example.com/login")
        d.await("page again") { s -> s.entries.any { it.id == e.id && it.loginUrl == "https://example.com/login" } }
        d.model.addCode(e.id, uniffi.vulti_ffi.totpFromSecret("JBSWY3DPEHPK3PXP", "Example", "alex"))
        d.await("code added") { s -> s.entries.any { it.id == e.id && it.totp != null } }
        assertEquals("https://example.com/login", d.state.entries.first { it.id == e.id }.loginUrl)
    }

    /** SPEC.md 6.28: a second factor is kept and quiets "No one-time code"; Retire hides a login everywhere but Retired, Restore brings it back. */
    @Test fun secondFactorAndRetire() {
        val (d, _, _) = newVault()
        d.model.saveEntry(null, "example.com", "alex", "fake-password-1", "", true, null, "",
            uniffi.vulti_ffi.SecondFactor("sms", "+1 555 0100"))
        val shown = d.screen<Screen.Detail>("detail")
        val e = d.await("saved") { s -> s.entries.any { it.id == shown.id } }.entries.first { it.id == shown.id }
        assertEquals("sms", e.secondFactor?.method)
        assertEquals("+1 555 0100", e.secondFactor?.detail)
        val r = d.await("health") { s -> (s.health?.checked ?: 0u) == 1u }.health!!
        assertEquals(0u, r.noTotp, "a text-message second factor is two-factor")
        // An edit without a change keeps it.
        d.model.saveEntry(e.id, "example.com", "alex", "fake-password-2", "", true, null, "", e.secondFactor)
        d.await("edited") { s -> s.entries.any { it.id == e.id && it.password == "fake-password-2" && it.secondFactor?.method == "sms" } }

        d.model.setRetired(e.id, true)
        d.await("retired") { s -> s.entries.any { it.id == e.id && it.retiredAt != 0uL } && s.visible.none { it.id == e.id } }
        assertEquals(0u, d.await("health again") { (it.health?.checked ?: 1u) == 0u }.health?.checked ?: 0u, "health leaves out a retired login")
        d.model.setSort(com.vulti.engine.Sort.RETIRED)
        d.await("under sort Retired") { s -> s.visible.map { it.id } == listOf(e.id) }
        d.model.setRetired(e.id, false)
        d.model.setSort(com.vulti.engine.Sort.NAME)
        d.await("restored") { s -> s.visible.any { it.id == e.id && it.retiredAt == 0uL } }
    }

    private fun sha1(s: String) = MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02X".format(it) }

    @Test fun passwordHealthAndTheBreachCheck() {
        val leaked = "fake-reused-password"
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val d = desk(breachFetch = { prefix ->
            asked.add(prefix)
            val h = sha1(leaked)
            if (h.startsWith(prefix)) "0000000000000000000000000000000000A:1\r\n${h.substring(5)}:42\r\n" else "0000000000000000000000000000000000A:1\r\n"
        })
        val (_, _, _) = newVault(d)
        d.add("one.example", "alex", leaked)
        d.add("two.example", "alex", leaked)
        d.add("three.example", "alex", "Correct-Horse-Battery-Staple-77")
        val r = d.await("report") { (it.health?.checked ?: 0u) == 3u }.health!!
        assertEquals(2u, r.reused)
        assertEquals(0u, r.breached)
        assertTrue(r.atRisk >= 2u)
        assertTrue(asked.isEmpty(), "nothing is sent while the check is off")
        assertFalse(d.state.breachCheck)

        d.model.openHealth()
        d.await("health page") { it.screen == Screen.Health }

        // The switch: one range per prefix, and the breached logins are flagged.
        d.model.setBreachCheck(true)
        val after = d.await("breached") { it.breachCheck && (it.health?.breached ?: 0u) == 2u }.health!!
        val one = d.state.entries.first { it.host == "one.example" }
        assertEquals(42uL, after.logins.first { it.id == one.id }.breaches)
        assertTrue(asked.none { it.length != 5 }, "only 5-character prefixes: $asked")
        assertTrue(asked.contains(sha1(leaked).substring(0, 5)))

        // Off: what was fetched is dropped.
        d.model.setBreachCheck(false)
        d.await("off") { !it.breachCheck && (it.health?.breached ?: 1u) == 0u }

        // Locked: no report.
        d.lock()
        assertNull(d.state.health)
    }

    @Test fun activityShowsALockedGet() {
        val (d, a, _) = newVault()
        d.add("bank.example", "alex", "fake-password")
        d.lock()
        // A Get while locked is written to the activity box ...
        d.model.get("bank.example")
        d.await("found") { (it.screen as? Screen.Home)?.found != null }
        assertTrue(Files.isRegularFile(d.dir.resolve("activity.bin")) || Files.walk(d.dir).anyMatch { it.fileName.toString() == "activity.bin" },
            "the activity box is kept")
        // ... and shows on Activity after the next unlock.
        unlockHosted(d, a)
        d.model.openActivity()
        val rows = d.await("activity") { it.screen == Screen.Activity && it.activity.any { r -> "bank.example" in r.text } }.activity
        assertTrue(rows.all { it.device.isNotEmpty() && it.atMs > 0 })
        assertEquals(d.name, rows.first { "bank.example" in it.text }.device)
        lockBoth(d, a)
    }

    /** A login copied from a locked Get comes first in the next Get with several, once the vault has been unlocked. */
    @Test fun aLoginCopiedFromGetComesFirst() {
        val (d, a, _) = newVault()
        d.add("bank.example", "alex")
        d.add("bank.example", "bob")
        // The rebuild after each save runs on the io thread: done before the lock.
        repeat(3) { d.model.awaitIo(); Thread.sleep(200) }
        d.lock()
        fun get(): List<String> {
            d.model.get("bank.example")
            return d.await("found") { (it.screen as? Screen.Home)?.found != null }.let { s ->
                (s.screen as Screen.Home).found!!.logins.map { it.username }
            }
        }
        val before = get()
        assertEquals(setOf("alex", "bob"), before.toSet())
        val last = before.last()
        // Copy from the one shown last: a sealed note until the next unlock. Uses are kept in
        // seconds: a second after the adds, so the copy is later than both, not a tie.
        Thread.sleep(1_100)
        d.model.usedLogin("bank.example", last)
        val uses = d.dir.resolve("store/homes/0").resolve("uses.bin")
        assertTrue(eventually { Files.isRegularFile(uses) }, "the use is kept")
        assertEquals(before, get(), "a locked Get keeps its order until the next unlock")
        // The unlock reads it into Recent and empties it; the quick store is rebuilt in that order.
        unlockHosted(d, a)
        assertTrue(eventually { !Files.exists(uses) }, "the uses were read")
        repeat(3) { d.model.awaitIo(); Thread.sleep(200) }
        lockBoth(d, a)
        assertEquals(last, get().first())
    }

    @Test fun backupRestoreAndCsv() {
        val (d, _, _) = newVault()
        d.add("keep.example", "alex", "fake-password-keep")
        d.model.openSettings()
        d.model.openBackup()
        d.await("backup page") { it.screen == Screen.Backup }

        val file = dir.resolve("example.vultibackup")
        d.model.saveBackup(file, withFiles = true)
        val note = d.await("saved") { !it.exportBusy && it.exportNote != null }.exportNote!!
        assertEquals("Backup saved as example.vultibackup.", note)
        assertTrue(Files.size(file) > 0)
        assertFalse(String(Files.readAllBytes(file), Charsets.ISO_8859_1).contains("fake-password-keep"), "the backup is encrypted")
        assertTrue(Files.list(dir).use { s -> s.noneMatch { it.fileName.toString().endsWith(".tmp") } }, "no temporary file left")

        // Restore into the same vault: nothing missing, nothing undone.
        d.model.restoreBackup(file)
        d.await("restored") { !it.exportBusy && it.exportNote != null && it.exportNote != note }
        assertNull(d.state.error)
        assertNotNull(login(d.state.entries, "keep.example"))
        // Not a backup: the reason, and the vault as it was.
        val junk = dir.resolve("junk.vultibackup").also { Files.writeString(it, "not a backup") }
        d.model.restoreBackup(junk)
        d.await("refused") { !it.exportBusy && it.error != null }
        d.model.dismissError()

        // The CSV: in plain text, then Move CSV to Trash.
        val csv = dir.resolve("passwords.csv")
        d.model.exportCsv(csv)
        assertEquals(csv, d.await("csv saved") { it.csvSaved != null }.csvSaved)
        assertTrue(String(Files.readAllBytes(csv)).contains("fake-password-keep"))
        d.model.doneWithCsv(delete = true)
        d.await("gone") { it.csvSaved == null && it.exportNote == "The CSV is gone." }
        assertFalse(Files.exists(csv))
        // Keep: the note says to delete it.
        d.model.exportCsv(csv)
        d.await("csv again") { it.csvSaved != null }
        d.model.doneWithCsv(delete = false)
        d.await("kept") { it.exportNote == "Delete passwords.csv when you are done with it." }
        assertTrue(Files.exists(csv))
        // Leaving the page clears the note.
        d.model.back()
        d.await("settings") { it.screen == Screen.Settings && it.exportNote == null }
    }

    /** Export emergency key in a three-device vault: both phones scan the desktop's codes in turn; the key is a QR under a passphrase. */
    @Test fun threeDevicesExportTheKey() {
        val (d, a, b) = newVault()
        d.model.openSettings()
        d.model.openBackup()
        d.model.openExportKey()
        d.screen<Screen.ExportKey>("export form")
        d.model.makeEmergencyKey(false, "a long example passphrase", "a long example passphrasf")
        d.await("not the same") { it.formError == "Not the same passphrase" }
        d.model.makeEmergencyKey(false, "a long example passphrase", "a long example passphrase")
        val first = d.screen<Screen.ShowCode>("first code") { it.title == "Scan with your other device" }
        val qa = a.scan(first.qr)
        val second = d.screen<Screen.ShowCode>("second code") { it.title == "Now scan with your third device" }
        val qb = b.scan(second.qr)
        val shown = d.screen<Screen.KeyShown>("the key") { it.qr != null }
        assertFalse(shown.check, "a three-device vault's key is not checked")
        // Every device ends unlocked (APP-PROTOCOL.md "Ending unlocked"); the phones are locked
        // here so the test goes on from locked phones as before.
        listOf(qa.next(), qb.next()).forEach {
            assertFalse(it is com.vulti.engine.Outcome.Failed, "a phone took part: $it")
            assertTrue(lockOpened(it), "a phone ended open: $it")
        }
        d.model.done()
        // Done goes to the list: the vault stayed open; then locked for the unlock below.
        d.await("the list after the export") { it.unlocked && it.screen == Screen.VaultList }
        d.lock()

        // The QR and its passphrase, with a phone's share.
        val key = com.vulti.engine.Emergency.open(shown.qr!!, "a long example passphrase")
        a.approve()
        val at = a.vaults.locate("home")
        uniffi.vulti_ffi.KeyShare.fromBytes(at.slot.state!!.share).use { own -> key.shareFor(own).destroy() }
        at.close(); key.destroy()
        // The vault still unlocks as before.
        unlockHosted(d, a)
        lockBoth(d, a)
    }

    @Test fun anotherVaultsBackupIsRefused() {
        val (d, _, _) = newVault()
        d.add("mine.example")
        val file = dir.resolve("mine.vultibackup")
        d.model.openBackup()
        d.model.saveBackup(file, withFiles = false)
        d.await("saved") { it.exportNote?.startsWith("Backup saved") == true }
        d.lock()

        val other = LocalNet()
        val d2 = desk("Other PC", other)
        val a2 = phone("Other A", other); val b2 = phone("Other B", other)
        setup(d2, a2, b2, "work")
        d2.model.openBackup()
        d2.model.restoreBackup(file)
        d2.await("refused") { !it.exportBusy && it.error != null }
        assertNull(login(d2.state.entries, "mine.example"))
        assertTrue(d2.state.entries.none { !it.deleted }, "nothing came over: ${d2.state.entries.map { it.host }}")
    }
}
