// Files dropped on the locked app (docs/APP-UI.md "Files from other apps"),
// as Windows and Linux save them through the engine: into the inbox with a
// note, then into the vault, file and all, at the next unlock.
import com.vulti.engine.*
import uniffi.vulti_ffi.*

fun lockedDropTest(net: LocalNet) {
    val hub = net.hub("Drop Mac")
    val a = Device("Drop A", net)
    val b = Device("Drop B", net)
    check(setupVault(hub, a, b, "drops"), "drop: a vault on two devices")
    val before = a.vaults.unsyncedCount()
    val pdf = ByteArray(5_000) { (it % 251).toByte() }
    val blobsBefore = a.store.blobs.keys.toSet()
    val approvalsBefore = a.approvals
    a.quick.saveLockedFile("Tax return.pdf", "application/pdf", pdf, "Taxes/2025")
    a.quick.saveLockedFile("note.txt", "text/plain", "dropped while locked".toByteArray())
    a.quick.saveLockedFile("scan.jpg", "image/jpeg", ByteArray(300) { 7 }, label = " Passport scan ", notes = "for the visa")
    check(a.vaults.unsyncedCount() == before + 3 && a.approvals == approvalsBefore, "drop: each dropped file is an unsynced change; the engine asks no key")
    val newBlobs = a.store.blobs.keys.toSet() - blobsBefore
    check(newBlobs.size == 3 && newBlobs.none { id -> a.vaults.blobs.read(id)!!.let { b -> b.size >= 64 && b.copyOfRange(0, 64).contentEquals(pdf.copyOfRange(0, 64)) } },
        "drop: each file is encrypted into the blob store at once")
    check(throws<ProtocolException> { a.quick.saveLockedFile("big.bin", "", ByteArray(maxFileSize().toInt() + 1)) } &&
        a.vaults.unsyncedCount() == before + 3, "drop: a file over the size limit is not saved")
    a.biometrics()
    val rows = a.quick.unsynced().changes.take(3).map { "${it.site}|${it.username}|${it.what}" }
    check(rows == listOf("Passport scan|scan.jpg|File added", "note|note.txt|File added", "Tax return|Tax return.pdf|File added"),
        "drop: listed as File added, with the label and the file name: $rows")

    check(unlockBoth(a, b, "drops"), "drop: the next unlock")
    check(a.vaults.unsyncedCount() == 0, "drop: the unlock took the dropped files in: nothing unsynced")
    check(eventually { a.entries().any { it.file?.label == "Tax return" } }, "drop: the file reaches the open vault")
    val tax = a.entries().firstOrNull { it.file?.label == "Tax return" }
    check(tax?.file?.name == "Tax return.pdf" && tax.file?.mime == "application/pdf" && tax.file?.folder == "Taxes/2025",
        "drop: the file entry is in the vault with its label, name, type and folder")
    check(tax != null && a.vault!!.readFile(tax).contentEquals(pdf), "drop: and it opens to the same bytes")
    check(eventually { tax != null && b.vaults.blobs.has(tax.file!!.blob) }, "drop: the other device gets the file over the link")
    val scan = a.entries().firstOrNull { it.file?.name == "scan.jpg" }
    check(scan?.file?.label == "Passport scan" && scan.notes == "for the visa",
        "drop: the Add form's label (trimmed) and notes come in with the file")
    a.lock(); b.lock()
}
