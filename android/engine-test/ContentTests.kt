// What a vault holds: files, items, backups and the CSV export.
import com.vulti.engine.*
import uniffi.vulti_ffi.*

/** Files: the entry syncs with the log, the blob is asked for and sent in pieces over the link. */
fun filesTest(hub: TestHub, a: Device, b: Device) {
    // ---- with the Mac (written from the document) ----
    var link = unlockWithHub(hub, b)
    check(eventually { same(b.entries(), hub.entries()) }, "files: phone linked to the Mac")
    val deedBytes = "%PDF-1.7 the deed".toByteArray()
    val deed = link.addFile("deed", deedBytes)
    val deedBlob = deed.file!!.blob
    check(eventually { b.entry(deed.id)?.let { b.vault!!.hasFile(it) } == true } &&
        b.vault!!.readFile(b.entry(deed.id)!!)!!.contentEquals(deedBytes),
        "files: a file added on the Mac arrives on the phone and opens to the same bytes")
    check(b.entry(deed.id)!!.file == deed.file && link.wanted.toList() == listOf(deedBlob), "files: the phone asked for exactly the blob it was missing")

    val bigBytes = randomBytes(700_000)
    val passport = b.vault!!.addFile(" Passport ", "passport.pdf", "application/pdf", bigBytes, "expires 2031")
    val pf = passport.file!!
    check(passport.host == "" && passport.username == "" && passport.password == "" && !passport.quick && pf.label == "Passport" &&
        pf.size == 700_000uL && b.store.blobs.containsKey(pf.blob), "files: a file entry has no site, no quick access, and its blob is stored first")
    check(eventually { hub.blobs.containsKey(pf.blob) } && openFile(pf, hub.blobs.getValue(pf.blob)).contentEquals(bigBytes) &&
        link.piecesIn[pf.blob] == 3, "files: a 700 KB file goes to the Mac in 3 pieces of at most 262144 bytes, in order (${link.piecesIn[pf.blob]})")
    check(throws<VultiException> { b.vault!!.addFile("huge", "huge.bin", "", ByteArray(maxFileSize().toInt() + 1), "") } &&
        b.entries().none { it.file?.label == "huge" }, "files: a file over 16 MiB is refused")

    // Blobs the phone must not keep; the link stays up.
    hub.blobMode = "wronghash"
    val bad1 = link.addFile("wrong hash", randomBytes(4_000))
    check(eventually { bad1.file!!.blob in link.answered }, "files: the Mac answered with a blob that has the wrong hash")
    hub.blobMode = "gap"
    val bad2 = link.addFile("gap", randomBytes(4_000))
    check(eventually { bad2.file!!.blob in link.answered }, "files: the Mac answered with a gap in seq")
    hub.blobMode = "none"
    val bad3 = link.addFile("not held", randomBytes(4_000))
    check(eventually { bad3.file!!.blob in link.answered }, "files: the Mac answered blob_none")
    val stray = sealFile(randomBytes(4_000))
    link.sendBlob(stray.blobId, stray.blob)
    link.sendBlob(deedBlob, hub.blobs.getValue(deedBlob)) // already here: not asked for any more
    link.p.send(mapOf("t" to "blob", "id" to "../../x", "seq" to 0, "last" to true, "data" to "AAAA"))
    link.p.send(mapOf("t" to "blob_want", "ids" to listOf("../../x", stray.blobId)))
    // Messages are handled in order: once this edit is on the phone, everything above was handled.
    val marker = login("marker.example", "m", "1")
    link.save(marker)
    check(eventually { b.entry(marker.id) != null } && b.link!!.linked && eventually { link.piecesIn.isNotEmpty() && b.link!!.linked },
        "files: after a wrong hash, a gap, blob_none and blobs nobody asked for, the link is still up")
    val missing = listOf(bad1, bad2, bad3).map { it.file!!.blob }.toSet()
    check(b.vault!!.missingBlobs().toSet() == missing && missing.none { b.store.blobs.containsKey(it) } &&
        !b.store.blobs.containsKey(stray.blobId) && b.store.blobs.keys.all { isFileBlobId(it) },
        "files: none of them was kept; the three entries are shown as not on this device yet")
    check(!b.vault!!.hasFile(b.entry(bad1.id)!!) && b.vault!!.readFile(b.entry(bad1.id)!!) == null, "files: a missing file cannot be opened")
    check(link.wanted.count { it in missing } == 3 && link.wanted.toSet().size == link.wanted.size,
        "files: each id is asked for at most once per link, also after later deltas")
    b.lock()
    waitFor("the Mac's link ends") { link.ended == "bye" }

    // The next link with a device that has them brings them.
    hub.blobMode = "ok"
    link = unlockWithHub(hub, b)
    check(eventually { listOf(bad1, bad2, bad3).all { e -> b.entry(e.id)?.let { b.vault!!.hasFile(it) } == true } } && b.vault!!.missingBlobs().isEmpty() &&
        link.wanted.toSet() == missing, "files: blobs missing after one link arrive on the next link with a device that holds them")

    // Delete, on either side, removes the blob on both.
    link.save(deed.copy(deleted = true, updatedAt = deed.updatedAt + 10u))
    check(eventually { b.entry(deed.id) == null && !b.store.blobs.containsKey(deedBlob) } && !hub.blobs.containsKey(deedBlob),
        "files: a delete on the Mac removes the blob from the phone")
    b.vault!!.delete(b.entry(passport.id)!!)
    check(!b.store.blobs.containsKey(pf.blob) && eventually { !hub.blobs.containsKey(pf.blob) },
        "files: a delete on the phone removes the blob there and (the marker keeps the file) on the Mac")

    // Mac to phone: piece 0 of a 700 KB blob, then logins both ways and a wait past the lost-after time, then the rest.
    hub.blobMode = "slow"
    val slowBytes = randomBytes(700_000)
    val slow = link.addFile("slow", slowBytes)
    check(eventually { link.slowStarted }, "files: the Mac sent the first piece of a 700 KB blob and holds back the rest")
    val midPhone = b.vault!!.add("mid.example", "p", "1", "")
    val midMac = login("macmid.example", "m", "2")
    link.save(midMac)
    check(eventually { hub.entries().any { it.id == midPhone.id } && b.entry(midMac.id) != null },
        "files: logins saved on both sides in the middle of an incoming blob still sync")
    Thread.sleep(fast.deadMs + 300)
    check(b.link!!.linked && link.ended == null && !b.store.blobs.containsKey(slow.file!!.blob),
        "files: the link stays up past the lost-after time (${fast.deadMs / 1000.0} s here) with a blob half received")
    link.resume.countDown()
    check(eventually { b.entry(slow.id)?.let { b.vault!!.hasFile(it) } == true } &&
        b.vault!!.readFile(b.entry(slow.id)!!)!!.contentEquals(slowBytes) && b.link!!.linked,
        "files: the rest of the pieces arrive after the other messages and the blob is intact")
    hub.blobMode = "ok"

    // Phone to Mac: an 8 MB blob; the phone must answer the Mac's `changed` between its pieces.
    val outBytes = randomBytes(8_000_000)
    link.changedOnFirstPiece = true
    val out = b.vault!!.addFile("big", "big.bin", "", outBytes, "")
    val outPieces = (8_000_000 + 40 + 262_143) / 262_144
    check(eventually(30_000) { hub.blobs.containsKey(out.file!!.blob) } && openFile(out.file!!, hub.blobs.getValue(out.file!!.blob)).contentEquals(outBytes) &&
        link.piecesIn[out.file!!.blob] == outPieces, "files: an 8 MB file goes to the Mac intact in $outPieces pieces (${link.piecesIn[out.file!!.blob]})")
    check(link.summaryDuringBlob == true, "files: the sending phone answered `changed` with a summary before its last piece (${link.summaryDuringBlob})")
    check(!link.mixed && b.link!!.linked && link.ended == null, "files: pieces of two blobs were never mixed; the link is up")
    b.vault!!.delete(b.entry(out.id)!!)
    check(eventually { !hub.blobs.containsKey(out.file!!.blob) }, "files: and its delete reaches the Mac")

    // The Mac leaves; the phone stays unlocked and adds a file while not linked.
    link.bye()
    check(eventually { b.link?.linked == false } && b.vault != null, "files: the Mac sent bye; the phone stays unlocked, not linked")
    val offlineBytes = "written while not linked".toByteArray()
    val offline = b.vault!!.addFile("offline", "offline.txt", "text/plain", offlineBytes, "")
    val offlineBlob = offline.file!!.blob
    check(b.vault!!.hasFile(offline) && !a.store.blobs.containsKey(offlineBlob) && !hub.blobs.containsKey(offlineBlob),
        "files: a file added while not linked is only on that phone")
    b.lock()

    // ---- phone with phone ----
    check(unlockBoth(a, b), "files: two phones linked")
    val expectBlobs = missing + slow.file!!.blob + offlineBlob
    check(eventually { same(a.entries(), b.entries()) && a.vault!!.contents.blobs.toSet() == expectBlobs && a.vault!!.missingBlobs().isEmpty() } &&
        a.vault!!.readFile(a.entry(offline.id)!!)!!.contentEquals(offlineBytes),
        "files: a device that was not there gets the blobs (also the one added while not linked) from the device that holds them")
    val big = (1..3).map { randomBytes(700_000 + it) }
    val bigEntries = big.mapIndexed { i, bytes -> a.vault!!.addFile("scan $i", "scan$i.png", "image/png", bytes, "") }
    val during1 = b.vault!!.add("during.example", "b", "1", "")
    val during2 = a.vault!!.add("meanwhile.example", "a", "2", "")
    check(eventually { a.entry(during1.id) != null && b.entry(during2.id) != null }, "files: logins saved on both sides while blobs transfer still sync")
    check(eventually { bigEntries.all { e -> b.entry(e.id)?.let { b.vault!!.hasFile(it) } == true } } &&
        bigEntries.indices.all { b.vault!!.readFile(b.entry(bigEntries[it].id)!!)!!.contentEquals(big[it]) },
        "files: three blobs larger than one piece arrive intact")
    check(a.link!!.linked && b.link!!.linked, "files: the link did not time out while blobs went over it (lost-after 1.2 s)")
    val renamed = b.vault!!.editFile(b.entry(bigEntries[0].id)!!, "Front door", "spare key under the mat")
    check(eventually { a.entry(renamed.id)?.file?.label == "Front door" && a.entry(renamed.id)?.notes == "spare key under the mat" } &&
        a.entry(renamed.id)!!.file!!.copy(label = "scan 0") == bigEntries[0].file && a.vault!!.hasFile(a.entry(renamed.id)!!) &&
        a.entry(renamed.id)!!.createdAt == bigEntries[0].createdAt,
        "files: Edit changes the label and notes only; the blob stays")
    val goneBlob = bigEntries[1].file!!.blob
    a.vault!!.delete(a.entry(bigEntries[1].id)!!)
    check(!a.store.blobs.containsKey(goneBlob) && eventually { b.entry(bigEntries[1].id) == null && !b.store.blobs.containsKey(goneBlob) },
        "files: a delete on one phone removes the blob on both")
    check(a.store.blobs.keys == b.store.blobs.keys && a.store.blobs.keys == a.vault!!.contents.blobs.toSet(),
        "files: both phones hold exactly the blobs of the live files (${a.store.blobs.size})")
    a.rebuildQuick()
    a.biometrics()
    val door = a.quick.find("Front  Door")
    check(door.size == 1 && door[0].file == "scan0.png" && door[0].site == "Front door" &&
        door[0].username.isEmpty() && door[0].password.isEmpty(), "files: Get finds a file by its label, as its name only")
    a.biometrics()
    check(a.quick.find("scan").isEmpty(), "files: a file's label must be typed whole")
    check(a.quick.lookup("front door").isEmpty(), "files: autofill's exact lookup never sees a file")
    a.lock(); b.lock()
}

/**
 * Cards, IDs, Wi-Fi networks, secure notes and SSH keys (APP-PROTOCOL.md
 * "Items"): each kind is saved, syncs with the test Mac and between the two
 * phones, is edited, reads back from storage at the next unlock, can be in
 * the decoy, and never reaches the quick tier or a member. Older entries
 * read unchanged.
 */
fun itemsTest(hub: TestHub, a: Device, b: Device) {
    // ---- with the Mac (written from the document): an item is an entry like any other ----
    unlockWithHub(hub, b)
    check(eventually { same(b.entries(), hub.entries()) }, "items: phone linked to the Mac")
    val loginsBefore = b.entries()
    check(loginsBefore.isNotEmpty() && loginsBefore.all { it.item == null },
        "items: entries saved before items existed (and by the Mac, which has no items) read with no item (${loginsBefore.size})")
    val v = b.vault!!
    val card = v.addItem("card", " Visa ", mapOf("cardholder" to "A Smith", "number" to "4111 1111 1111 1111",
        "expiry" to "08/29", "cvv" to "123", "pin" to ""), "travel card")
    val passport = v.addItem("identity", "", mapOf("document" to "Passport", "name" to "Alice Smith", "number" to "PA1234567",
        "issuer" to "New Zealand", "issued" to "2021-03-01", "expires" to "2031-03-01"), "")
    val wifi = v.addItem("wifi", "", mapOf("ssid" to "Home;5G", "password" to "correct horse"), "")
    val note = v.addItem("note", "Safe", emptyMap(), "12-34-56\nturn left first")
    val ssh = v.addItem("ssh", "github", mapOf(
        "private_key" to "-----BEGIN OPENSSH PRIVATE KEY-----\nb3BlbnNzaC1rZXk\n-----END OPENSSH PRIVATE KEY-----\n",
        "public_key" to "ssh-ed25519 AAAAC3NzaC1 alice@pixel", "passphrase" to "hunter2"), "")
    val made = listOf(card, passport, wifi, note, ssh)
    check(made.all { it.host.isEmpty() && it.username.isEmpty() && it.password.isEmpty() && !it.quick && it.file == null } &&
        card.item!!.title == "Visa" && "pin" !in card.item!!.fields,
        "items: an item entry has no site, username or password, is not quick, its title is trimmed and empty fields are left out")
    check(Items.kinds.map { it.kind } == listOf("card", "identity", "wifi", "note", "secret", "ssh") &&
        Items.kind("ssh")!!.group == "secret" && Items.kind("secret")!!.titled && Items.kind("secret")!!.types == listOf("Private key", "API key") &&
        Items.kind("secret")!!.fields.filter { it.secret }.map { it.key } == listOf("secret", "passphrase") &&
        Items.kind("card")!!.fields.filter { it.secret }.map { it.key } == listOf("number", "cvv", "pin") &&
        Items.kind("ssh")!!.fields.filter { it.secret }.map { it.key } == listOf("private_key", "passphrase") &&
        Items.kind("wifi")!!.fields.filter { it.secret }.map { it.key } == listOf("password"),
        "items: six kinds, SSH keys among secret keys; card number, CVV, PIN, Wi-Fi password, private key and passphrase are secret")
    check(eventually { made.all { e -> hub.entries().any { it.id == e.id && it.item == e.item && it.notes == e.notes && it.createdAt == e.createdAt } } },
        "items: all five kinds reach the test Mac unchanged")
    b.lock()

    // ---- phone with phone: the other phone gets them from this one ----
    check(unlockBoth(a, b), "items: two phones linked")
    check(eventually { made.all { e -> a.entry(e.id)?.let { it.item == e.item && it.notes == e.notes } == true } },
        "items: every kind (${made.joinToString { Items.subtitle(it.item!!) }}) arrives on the other phone unchanged")
    val all = a.entries()
    check(titleOf(card) == "Visa" && titleOf(passport) == "Alice Passport New Zealand" && titleOf(wifi) == "Home;5G" && titleOf(note) == "Safe",
        "items: an item is called by its title, else by its own fields (an ID's first name, kind and issuer; a network's name)")
    val byKind = mapOf(Kind.CARDS to card.id, Kind.IDS to passport.id, Kind.WIFI to wifi.id, Kind.NOTES to note.id, Kind.SECRETS to ssh.id)
    check(byKind.all { (k, id) -> visibleEntries(all, "", Sort.NAME, k).map { it.id } == listOf(id) },
        "items: each item filter shows exactly its kind")
    check(visibleEntries(all, "", Sort.NAME, Kind.PASSWORDS).none { it.item != null } && visibleEntries(all, "", Sort.NAME, Kind.FILES).none { it.item != null },
        "items: Passwords and Files show no items")
    check(hasFiles(made) && Kind.SECRETS in shownKinds(all, Kind.ALL) && Kind.CARDS !in shownKinds(loginsBefore, Kind.ALL) &&
        Kind.CARDS in shownKinds(loginsBefore, Kind.CARDS),
        "items: the filter offers an item kind once the vault holds one")
    check(visibleEntries(all, "new zealand", Sort.NAME).map { it.id } == listOf(passport.id) &&
        visibleEntries(all, "wi-fi", Sort.NAME).map { it.id } == listOf(wifi.id) &&
        visibleEntries(all, "turn left", Sort.NAME).map { it.id } == listOf(note.id),
        "items: search finds an item by a field, its kind or its notes")
    check(visibleEntries(all, "4111", Sort.NAME).isEmpty() && visibleEntries(all, "hunter2", Sort.NAME).isEmpty() &&
        visibleEntries(all, "correct horse", Sort.NAME).isEmpty(), "items: search never looks in a secret")
    val names = visibleEntries(made, "", Sort.NAME).map(::titleOf)
    check(names == listOf("Alice Passport New Zealand", "github", "Home;5G", "Safe", "Visa"), "items: items sort by their title ($names)")
    check(wifiQr(wifi.item!!) == "WIFI:T:WPA;S:Home\\;5G;P:correct horse;;" && wifiQr(card.item!!) == null,
        "items: Show QR gives the standard Wi-Fi join code, escaped")

    // ---- edit on one phone, seen on the other; unknown fields kept ----
    val withUnknown = card.copy(item = card.item!!.copy(fields = card.item!!.fields + ("billing_zip" to "1010")))
    val keep = Items.edited(withUnknown, "Visa", mapOf("cvv" to "999"), "x", 1u)
    check(keep.item!!.fields["billing_zip"] == "1010" && keep.item!!.fields["cardholder"] == null && keep.item!!.fields["cvv"] == "999",
        "items: an edit replaces the kind's fields and keeps unknown ones")
    val edited = a.vault!!.editItem(a.entry(card.id)!!, "Visa Gold", a.entry(card.id)!!.item!!.fields + ("cvv" to "999"), "travel card")
    check(eventually { b.entry(card.id)?.item?.fields?.get("cvv") == "999" && b.entry(card.id)?.item?.title == "Visa Gold" } &&
        b.entry(card.id)!!.createdAt == card.createdAt && b.entry(card.id)!!.updatedAt > card.updatedAt,
        "items: an edited card syncs, with the same id and date added")
    check(throws<ProtocolException> { a.vault!!.editItem(a.entries().first { it.item == null && it.file == null }, "x", emptyMap(), "") },
        "items: a login is not edited as an item")

    // ---- in a locked Get without their secrets (SPEC 6.24, 6.25); never shared ----
    a.rebuildQuick()
    a.biometrics()
    val visa = a.quick.find("visa gold")
    a.biometrics()
    val keys = a.quick.find("github").mapNotNull { it.item }.filter { "public_key" in it.fields }
    check(visa.mapNotNull { it.card }.firstOrNull()?.number?.filter(Char::isDigit) == "4111111111111111" &&
        keys.singleOrNull()?.fields?.get("public_key") == "ssh-ed25519 AAAAC3NzaC1 alice@pixel",
        "items: Get finds an item by its title")
    check(keys.none { "private_key" in it.fields || "passphrase" in it.fields } &&
        visa.none { it.item?.fields?.containsKey("pin") == true || it.item?.fields?.containsKey("cvv") == true },
        "items: Get never gives an SSH private key, its passphrase, or a card's PIN or whole CVV")
    // Any item can be shared when marked (SPEC.md 6.11), cut down to what a locked Get shows; the Logins switch shares no item.
    val sharedItems = sharedLogins(SharedState(false, made.map { it.id }, emptyList(), 0u, 0u), a.entries()).mapNotNull { it.item }.associateBy { it.kind }
    check(sharedItems.keys == setOf("card", "identity", "wifi", "note", "ssh") && sharedItems.getValue("note").fields.isEmpty() &&
        sharedItems.getValue("card").fields.keys == setOf("cardholder", "number", "expiry") && sharedItems.getValue("ssh").fields.keys == setOf("public_key") &&
        sharedLogins(SharedState(true, emptyList(), emptyList(), 0u, 0u), a.entries()).none { it.item != null } &&
        a.vault!!.setShared(a.entry(wifi.id)!!, true) && wifi.id in a.vault!!.sharedIds() && a.vault!!.setShared(a.entry(wifi.id)!!, false),
        "items: every kind of item is shared when marked, a card without CVV and PIN and an SSH key as its public key; the Logins switch shares no item")

    // ---- in the decoy, like a login ----
    check(a.vault!!.setInDecoy(a.entry(wifi.id)!!, true) && eventually { b.vault!!.decoyIds().contains(wifi.id) },
        "items: putting the Wi-Fi network in the decoy syncs")
    check(eventually { decoyShows(hub, a)?.any { it.id == wifi.id && it.item == wifi.item && !it.quick } == true },
        "items: the decoy vault holds a copy of the item")
    a.lock(); b.lock()

    // ---- read back from storage at the next unlock, the other way round ----
    check(unlockBoth(b, a), "items: the phones link again")
    check(eventually { a.vault!!.ready && b.vault!!.ready } &&
        listOf(edited, passport, wifi, note, ssh).all { e -> b.entry(e.id)?.item == e.item && a.entry(e.id)?.item == e.item },
        "items: every kind reads back from storage unchanged on both phones")
    check(loginsBefore.all { l -> a.entry(l.id)?.let { it.item == null && it.password == l.password } == true },
        "items: the logins are unchanged by all this")

    // ---- delete: gone everywhere, and out of the decoy ----
    check(b.vault!!.setInDecoy(b.entry(wifi.id)!!, false), "items: the Wi-Fi network leaves the decoy")
    for (e in made) b.vault!!.delete(b.entry(e.id)!!)
    check(eventually { a.entries().none { it.item != null } } && b.entries().none { it.item != null },
        "items: a delete on one phone removes the item on the other")
    check(eventually { decoyShows(hub, b)?.none { it.id == wifi.id } == true }, "items: and from the decoy vault")
    a.lock(); b.lock()
}

/** RFC 4180, as other password managers read the exported CSV. */
fun parseCsv(text: String): List<List<String>> {
    val rows = mutableListOf<List<String>>()
    var row = mutableListOf<String>()
    val field = StringBuilder()
    var quoted = false
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (quoted) {
            if (c == '"') { if (i + 1 < text.length && text[i + 1] == '"') { field.append('"'); i++ } else quoted = false }
            else field.append(c)
        } else when (c) {
            '"' -> quoted = true
            ',' -> { row.add(field.toString()); field.clear() }
            '\r' -> {}
            '\n' -> { row.add(field.toString()); field.clear(); rows.add(row); row = mutableListOf() }
            else -> field.append(c)
        }
        i++
    }
    return rows
}

/** Export (SPEC.md 6.17, APP-UI.md "Settings"): the encrypted backup, restore, refusals, the decoy, the CSV. */
fun backupTest(net: LocalNet) {
    val hub = net.hub("Backup Mac")
    val a = Device("Backup A", net)
    val b = Device("Backup B", net)
    check(setupVault(hub, a, b, "safe") && unlockBoth(a, b, "safe"), "backup: a vault on two phones, unlocked")
    val keep = a.vault!!.add("keep.example", "k", "keep-old-secret", "")
    val gone = a.vault!!.add("gone.example", "g", "gone-secret", "")
    val doc = "backup me: contract text".toByteArray()
    val file = a.vault!!.addFile("Contract", "contract.txt", "text/plain", doc, "")
    val blobId = file.file!!.blob
    check(eventually { b.entry(file.id) != null && b.store.blobs.containsKey(blobId) && same(a.entries(), b.entries()) },
        "backup: two logins and a file on both phones")

    val full = java.io.ByteArrayOutputStream().also { out ->
        val made = a.vault!!.writeBackup(out, true)
        check(made.files == 1 && made.missing == 0, "backup: it holds the file")
    }.toByteArray()
    check(full.copyOf(8).contentEquals("VULTIBAK".toByteArray()), "backup: the file starts with its magic (${full.size} bytes)")
    check(a.vault!!.backupFiles() == (1 to doc.size.toLong()), "backup: Include files counts 1 file of ${doc.size} bytes")
    val asText = String(full, Charsets.ISO_8859_1)
    check(listOf("keep.example", "keep-old-secret", "gone-secret", "contract", "Contract").none { asText.contains(it) },
        "backup: no site, password or file name is readable in it")

    // After the backup: one login edited, one deleted, one added.
    a.vault!!.edit(a.entry(keep.id)!!, "keep.example", "k", "keep-new", "", true)
    a.vault!!.delete(a.entry(gone.id)!!)
    a.vault!!.add("after.example", "a", "after-pw", "")
    check(eventually { same(a.entries(), b.entries()) && b.entry(gone.id) == null }, "backup: the changes sync")
    val before = b.entries()
    val r = b.vault!!.restoreBackup(java.io.ByteArrayInputStream(full))
    check(r.added == 0 && r.files == 0 && r.withFiles && same(b.entries(), before), "restore: after newer changes it adds nothing ($r)")
    check(b.entry(keep.id)?.password == "keep-new" && b.entry(gone.id) == null, "restore: the edit keeps its new password, the deleted login stays gone")
    check(eventually { same(a.entries(), b.entries()) && a.vault!!.summary().contentEquals(b.vault!!.summary()) }, "restore: the phones stay in step")
    check(BackupText.restored(r).endsWith("nothing was missing."), "restore: Settings says nothing was missing")

    // The blob is lost on both phones: the backup brings it back.
    a.store.blobs.remove(blobId); b.store.blobs.remove(blobId)
    val r2 = b.vault!!.restoreBackup(java.io.ByteArrayInputStream(full))
    check(r2.files == 1 && b.store.blobs.containsKey(blobId) && b.vault!!.readFile(b.entry(file.id)!!)!!.contentEquals(doc),
        "restore: a lost file comes back and opens to the same bytes")

    // Files left out.
    // Phone A still lacks the blob: a backup made there says the file is not on it.
    val fromA = java.io.ByteArrayOutputStream().let { a.vault!!.writeBackup(it, true) }
    check(fromA.files == 0 && fromA.missing == 1, "backup: a file not on this phone is counted as missing, not written")
    val lean = java.io.ByteArrayOutputStream().also { b.vault!!.writeBackup(it, false) }.toByteArray()
    val now = java.io.ByteArrayOutputStream().also { b.vault!!.writeBackup(it, true) }.toByteArray()
    val rl = a.vault!!.restoreBackup(java.io.ByteArrayInputStream(lean))
    check(lean.size < now.size - doc.size && !rl.withFiles && rl.files == 0 && BackupText.restored(rl).endsWith("This backup has no files."),
        "backup: without files it is smaller (${lean.size} < ${now.size}) and says so when restored ($rl)")

    // Refused, with nothing changed.
    val summary = b.vault!!.summary()
    fun refused(bytes: ByteArray): String = try {
        b.vault!!.restoreBackup(java.io.ByteArrayInputStream(bytes)); "restored"
    } catch (e: Exception) { BackupText.describe(e) }
    val changed = full.copyOf().also { it[40] = (it[40].toInt() xor 1).toByte() }
    check(refused(changed) == "This backup is from another vault, or it was changed.", "restore: a changed byte in the header is refused")
    check(refused("Title,URL,Username,Password\r\nx,https://x.com,u,p\r\n".toByteArray()) == BackupText.NOT_BACKUP &&
        refused(full.copyOf(10)) == BackupText.NOT_BACKUP, "restore: a CSV or a stub is not a backup")
    check(refused(full.copyOf(full.size - 3)) == BackupText.CUT_SHORT, "restore: a backup cut short says its files are damaged")
    check(b.vault!!.summary().contentEquals(summary), "restore: a refused file changes nothing")
    val head = full.copyOf(16 + backupHeaderLength(full.copyOf(16)).toInt())
    val other = net.hub("Other Mac")
    setupVault(other, Device("Other A", net), Device("Other B", net), "other")
    check(throws<VultiException.Other> { other.unlocked.openBackup(other.vault, head) } &&
        throws<VultiException.Other> { other.unlocked.openBackup(hub.vault, head) },
        "restore: another vault's session cannot open it, even naming this vault")
    check(hub.unlocked.openBackup(hub.vault, head).log.count() > 0u, "restore: the vault's third device (the Mac) opens it")
    a.lock(); b.lock()

    // The decoy vault: the same format; only its own backups open in it.
    check(unlockBoth(a, b, "not safe") && a.vault!!.isDecoy && eventually { a.vault!!.ready && b.vault!!.ready }, "backup: the decoy vault unlocks")
    val decoyFile = java.io.ByteArrayOutputStream().also { a.vault!!.writeBackup(it, true) }.toByteArray()
    check(decoyFile.copyOf(12).contentEquals(full.copyOf(12)), "backup: a decoy backup has the same preamble as a real one")
    check(b.vault!!.restoreBackup(java.io.ByteArrayInputStream(decoyFile)).added == 0, "restore: the decoy restores its own backup")
    check(refused(full) == "This backup is from another vault, or it was changed.", "restore: the real vault's backup does not open in the decoy")
    a.lock(); b.lock()

    // CSV: every login, with commas, quotes and line breaks, reads back field for field.
    check(unlockBoth(a, b, "safe") && eventually { a.vault!!.ready }, "csv: the vault unlocks again")
    val code = parseOtpauth("otpauth://totp/Acme%20%26%20Co:me%40x.com?secret=GEZDGNBVGY3TQOJQ&issuer=Acme%20%26%20Co")
    val awkward = a.vault!!.add("comma.example", "a,b", "p\"w,\"x\" y", "line 1\nline 2, \"quoted\"", totp = code)
    a.vault!!.add("spaces.example", "s", "  spaced  ", "")
    a.vault!!.add("crlf.example", "c", "multi\nline", "a\r\nb")
    a.vault!!.add("", "", "", "a note alone", quick = false)
    a.vault!!.add("", "a username alone", "", "", quick = false)
    val rows = parseCsv(String(a.vault!!.loginsCsv(), Charsets.UTF_8))
    check(rows.first() == listOf("Title", "URL", "Username", "Password", "Notes", "OTPAuth"), "csv: Safari's columns")
    val logins = a.entries().filter { !it.deleted && it.file == null && it.item == null }
    val back = rows.drop(1).map { listOf(it[1].removePrefix("https://"), it[2], it[3], it[4]) }.toSet()
    check(back == logins.map { listOf(it.host, it.username, it.password, it.notes) }.toSet() && rows.size == logins.size + 1,
        "csv: every login reads back unchanged (${rows.size - 1})")
    val row = rows.first { it[0] == "comma.example" }
    val t = parseOtpauth(row[5])
    check(t.secret == "GEZDGNBVGY3TQOJQ" && t.issuer == "Acme & Co" && t.account == "me@x.com" &&
        totpCode(t, 59u).code == totpCode(awkward.totp!!, 59u).code, "csv: the one-time code reads back as the same code")
    check(listOf("", "", "", "", "a note alone", "") in rows && listOf("", "", "a username alone", "", "", "") in rows, "csv: a note alone and a username alone are exported")

    // The login page (SPEC.md 6.20): in the vault, through an edit, in the CSV; never in the quick store.
    check(normalizeLoginUrl("https://u:p@Accounts.Page.example/signin?next=1#top", "page.example") == "https://accounts.page.example/signin" &&
        normalizeLoginUrl("https://page.example/", "page.example") == null && normalizeLoginUrl("ftp://page.example/x", "page.example") == null &&
        normalizeLoginUrl("javascript:alert(1)", "page.example") == null,
        "login page: scheme, host and path only; https or http only; the site alone is nothing")
    val paged = a.vault!!.add("page.example", "p", "page-pw", "", loginUrl = normalizeLoginUrl("https://accounts.page.example/signin?x=1", "page.example"))
    val pagedEdit = a.vault!!.edit(a.vault!!.entry(paged.id)!!, "page.example", "p", "page-pw2", "", true)
    check(pagedEdit.loginUrl == "https://accounts.page.example/signin" && a.entry(paged.id)?.loginUrl == pagedEdit.loginUrl &&
        eventually { b.entry(paged.id)?.let { it.password == "page-pw2" && it.loginUrl == pagedEdit.loginUrl } == true },
        "login page: it round trips through the vault, an edit that does not touch it keeps it, and it syncs")
    check(parseCsv(String(a.vault!!.loginsCsv(), Charsets.UTF_8)).first { it[0] == "page.example" }[1] == "https://accounts.page.example/signin",
        "login page: the CSV's URL column")
    check(openSiteUrl("page.example", pagedEdit.loginUrl) == "https://accounts.page.example/signin" &&
        openSiteUrl("page.example", null) == "https://page.example/" && openSiteUrl("page.example", "javascript:alert(1)") == "https://page.example/",
        "login page: Open site opens it, or https://<site>/ without one")
    a.rebuildQuick()
    a.biometrics()
    val pageGot = a.quick.find("page.example")
    check(pageGot.map { it.site to it.password } == listOf("page.example" to "page-pw2") &&
        "signin" !in String(a.store.quick!!, Charsets.ISO_8859_1),
        "login page: Get returns the site, username and password; the quick store is built without it")
    check(a.vault!!.edit(a.vault!!.entry(paged.id)!!, "page.example", "p", "page-pw2", "", true, loginUrl = null).loginUrl == null,
        "login page: an edit can remove it")
    check(sharedAddress("https://shop.example/login?x=1") == "https://shop.example/login?x=1" &&
        sharedAddress("Sign in - Shop\nhttps://shop.example/login") == "https://shop.example/login" &&
        sharedAddress("just some text") == null && sharedAddress("ftp://shop.example/x") == null && sharedAddress("https:// shop.example") == null,
        "share: the web address in shared text, or none")
    a.lock(); b.lock()
}
