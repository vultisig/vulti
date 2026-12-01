// Files from another app while locked (docs/APP-UI.md "Files from other
// apps"): one approval, each file a locked save whose blob stays on this
// device, counted and listed as an unsynced change, then a file entry with
// that blob after the next unlock, which the other phone asks for.
import com.vulti.engine.*
import uniffi.vulti_ffi.*

fun lockedFilesTest(net: LocalNet) {
    val hub = net.hub("Files Mac")
    val a = Device("Files A", net)
    val b = Device("Files B", net)
    check(setupVault(hub, a, b, "files"), "locked files: a vault on two phones")
    a.quick.locked() // setup's approval is not left for what follows
    val scan = "%PDF-1.7 locked-scan-contents".toByteArray()
    val heldBefore = a.store.blobs.size
    val quickWrites = a.store.quickWrites

    check(throws<NotApprovedException> { a.quick.saveFilesLocked(listOf(LockedFile("locked-scan.pdf", "application/pdf", scan))) } &&
        a.vaults.unsyncedCount() == 0 && a.store.blobs.size == heldBefore,
        "locked files: not approved, nothing is saved and no blob is written")
    a.biometrics()
    val uses = a.key.uses
    check(a.quick.saveFilesLocked(listOf(LockedFile("locked-scan.pdf", "application/pdf", scan))) == 1 && a.key.uses == uses,
        "locked files: one file under one approval, with no key operation")
    check(a.vaults.unsyncedCount() == 1 && unsyncedLabel(1) == "1 unsynced change", "locked files: it is one unsynced change")
    check(a.store.blobs.size == heldBefore + 1 && a.store.quickWrites == quickWrites, "locked files: its blob is stored here; nothing goes into the quick store")
    check(throws<NotApprovedException> { a.quick.saveFilesLocked(listOf(LockedFile("a.txt", "text/plain", "x".toByteArray()))) },
        "locked files: an approval is used once")
    a.biometrics()
    check(a.quick.saveFilesLocked(listOf(LockedFile("a.txt", "text/plain", "locked-a".toByteArray()),
            LockedFile("b.txt", "text/plain", "locked-b".toByteArray()))) == 2 && a.vaults.unsyncedCount() == 3,
        "locked files: several under one approval, each its own change")
    check(a.store.inboxNotes().values.none { String(it, Charsets.ISO_8859_1).contains("locked-") },
        "locked files: no note shows a file's name or contents")
    a.biometrics()
    val rows = a.quick.unsynced().changes.map { "${it.site}|${it.username}|${it.what}" }.toSet()
    check(rows == setOf("locked-scan.pdf||File added", "a.txt||File added", "b.txt||File added"),
        "locked files: listed by file name as \"File added\" ($rows)")
    check(lockedFilesNote(1, 1) == "Saved. Joins the vault at next unlock." &&
        lockedFilesNote(3, 3) == "Saved 3 files. They join the vault at next unlock." &&
        lockedFilesNote(1, 2) == "Saved 1 of 2 files. It joins the vault at next unlock.",
        "locked files: the line after saving")

    // The next unlock takes them in; the file opens from the blob kept here, and B asks for it.
    check(unlockBoth(a, b, "files"), "locked files: the two phones unlock")
    check(eventually { a.entries().count { it.file != null } == 3 } && a.vaults.unsyncedCount() == 0,
        "locked files: the saves joined the vault; nothing is unsynced (${a.entries().count { it.file != null }} files, ${a.vaults.unsyncedCount()})")
    val e = a.entries().first { it.file?.name == "locked-scan.pdf" }
    val f = e.file!!
    check(f.label == "locked-scan" && f.mime == "application/pdf" && f.folder == "" && f.size == scan.size.toULong() &&
        e.host == "" && !e.quick && a.vault!!.hasFile(e),
        "locked files: a file entry, its label the name without extension, naming the blob kept here")
    check(a.vault!!.readFile(e)?.contentEquals(scan) == true, "locked files: it opens to the same bytes")
    check(eventually { b.vault?.entry(e.id) != null && b.vault!!.hasFile(e) }, "locked files: B gets the entry and asks A for the blob")
    check(b.vault!!.readFile(e)?.contentEquals(scan) == true, "locked files: and opens it there")
    a.lock(); b.lock()
}
