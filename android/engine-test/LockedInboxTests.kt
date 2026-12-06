// Two locked devices carry each other's saves (docs/APP-PROTOCOL.md "Two
// locked devices"), and a locked device's file reaches an unlocked host with
// its blob ("A locked device of the vault", step 2).
import com.vulti.engine.*
import uniffi.vulti_ffi.SaveResolution

fun lockedInboxTest(net: LocalNet) {
    val hub = net.hub("Carry Mac")
    val a = Device("Carry A", net)
    val b = Device("Carry B", net)
    val c = Device("Carry C", net)
    val setUp = setupVault(hub, a, b, "carry")
    val (hH, hS, hN) = phoneAddDevice(a, b, c, "carry")
    check(setUp && hH == Outcome.AddedDevice(1) && hS is Outcome.Added && hN == Outcome.AddedHere(1),
        "carry: a vault on three phones ($hH / $hS / $hN)")
    listOf(a, b, c).forEach { it.lock() }

    // ---- two locked phones: each keeps a copy of the other's saves, files with their blobs ----
    a.biometrics()
    a.quick.saveLocked("carried.example", "a", "c4rried")
    val doc = ByteArray(700_000) { (it % 241).toByte() } // three pieces
    val blobsBefore = b.store.blobs.keys.toSet()
    b.quick.saveLockedFile("Lease.pdf", "application/pdf", doc)
    val leaseBlob = (b.store.blobs.keys - blobsBefore).single()
    a.auto.start(); b.auto.start()
    check(eventually { a.auto.instance != null && b.auto.instance != null },
        "carry: locked owner phones advertise auto=1 too")
    check(eventually { a.vaults.unsyncedCount() == 2 && b.vaults.unsyncedCount() == 2 },
        "carry: each locked phone carries the other's save (${a.vaults.unsyncedCount()} / ${b.vaults.unsyncedCount()})")
    check(eventually { a.vaults.blobs.has(leaseBlob) } && a.vaults.blobs.read(leaseBlob).contentEquals(b.vaults.blobs.read(leaseBlob)),
        "carry: the file's blob came with its save")
    check(a.vaults.ownSaveIds().size == 1 && b.vaults.ownSaveIds().size == 1,
        "carry: a copy is marked as carried, so the daily reminder counts only the phone's own save")
    a.biometrics()
    val rows = a.quick.unsynced().changes.map { "${it.title}|${it.what}" }
    check(rows.contains("Saved on Carry B|Not in the vault yet") && rows.contains("carried.example|Added"),
        "carry: the locked home lists the copy as Saved on <the other phone>: $rows")
    Thread.sleep(6_000) // a few inbox checks
    check(a.vaults.unsyncedCount() == 2 && b.vaults.unsyncedCount() == 2 && a.deviceSynced > 0 && b.deviceSynced > 0,
        "carry: nothing is carried twice, and both show Synced")
    b.biometrics()
    b.quick.saveLocked("later.example", "b", "l4ter")
    check(eventually { a.vaults.unsyncedCount() == 3 }, "carry: a save made while connected goes across within seconds")
    // They met: each knows the other's quick key, so B's new save carries a note A can open.
    a.biometrics()
    val after = a.quick.unsynced().changes.map { "${it.title}|${it.what}" }
    check(after.contains("later.example|Added") && after.count { it.startsWith("Saved on ") } == 1,
        "carry: a save made after the two met lists on A as on B (site, Added): $after")

    // ---- B and C unlock: B takes in what it carries; A, still locked, hands over and is done ----
    check(unlockBoth(b, c, "carry"), "carry: B and C unlock")
    check(eventually { b.entries().any { it.host == "carried.example" && it.password == "c4rried" } &&
        b.entries().any { it.host == "later.example" } && b.entries().any { it.file?.name == "Lease.pdf" } },
        "carry: B's unlock takes in A's save it carried, with its own")
    val lease = b.entries().first { it.file?.name == "Lease.pdf" }
    check(b.vault!!.readFile(lease).contentEquals(doc), "carry: the file opens")
    check(eventually { a.store.inboxCount == 0 && a.vaults.unsyncedCount() == 0 },
        "carry: A hands over to unlocked B; its own save and its copies are done (${a.store.inboxCount} left)")
    check(a.vaults.inboxDone().size >= 3, "carry: A keeps their hashes on its done list (${a.vaults.inboxDone().size})")

    // ---- a locked phone's file reaches an unlocked host with its blob ----
    val before = a.store.blobs.keys.toSet()
    a.quick.saveLockedFile("Photo.jpg", "image/jpeg", ByteArray(90_000) { 3 })
    val photoBlob = (a.store.blobs.keys - before).single()
    a.auto.stop(); a.auto.start() // the next appearance delivers it
    check(eventually { b.entries().any { it.file?.name == "Photo.jpg" } && b.vaults.blobs.has(photoBlob) },
        "carry: the unlocked host asks the locked phone for the file's blob, and gets it")

    // ---- the done list clears a copy between two locked phones ----
    b.auto.stop()
    b.lock(); c.lock()
    a.biometrics()
    a.quick.saveLocked("third.example", "a", "th1rd")
    b.auto.start()
    check(eventually { b.vaults.unsyncedCount() == 1 }, "carry: B, locked again, carries A's new save")
    b.biometrics()
    val third = b.quick.unsynced().changes.map { "${it.title}|${it.what}" }
    check(third == listOf("third.example|Added"), "carry: A's save, noted for B's key, lists on B as on A: $third")
    b.auto.stop()
    check(unlockBoth(a, c, "carry"), "carry: A and C unlock (B away)")
    check(eventually { a.entries().any { it.host == "third.example" } } && a.vaults.inboxDone().isNotEmpty(),
        "carry: A's unlock takes its save in")
    a.lock(); c.lock()
    b.auto.start()
    check(eventually { b.vaults.unsyncedCount() == 0 && b.store.inboxCount == 0 },
        "carry: B meets A, both locked: A's done list clears B's copy")

    // ---- a save that needs review, carried by A and B: resolved on A, done on B and on C ----
    c.biometrics()
    c.quick.saveLocked("carried.example", "a", "rev1ewed")
    a.auto.start(); c.auto.start()
    check(eventually { a.vaults.unsyncedCount() == 1 && b.vaults.unsyncedCount() == 1 },
        "review: A and B carry C's save (${a.vaults.unsyncedCount()} / ${b.vaults.unsyncedCount()})")
    c.auto.stop()
    listOf(a, b).forEach { it.auto.stop() }
    check(unlockBoth(a, b, "carry"), "review: A and B unlock")
    check(eventually { a.vault!!.contents.pending.size == 1 && b.vault!!.contents.pending.size == 1 },
        "review: both list it for review (${a.vault?.contents?.pending?.size} / ${b.vault?.contents?.pending?.size})")
    val p = a.vault!!.contents.pending.first()
    a.vault!!.resolve(p, SaveResolution.Update(updateTarget(p.matches)!!))
    check(eventually { a.vault!!.contents.pending.isEmpty() && b.vault!!.contents.pending.isEmpty() },
        "review: resolved on A, B's review goes too (${b.vault?.contents?.pending?.size})")
    check(eventually { b.entries().any { it.host == "carried.example" && it.password == "rev1ewed" } },
        "review: B has the new password")
    a.auto.start(); c.auto.start()
    check(eventually { c.vaults.unsyncedCount() == 0 && c.store.inboxCount == 0 },
        "review: C, still locked, meets unlocked A: its save is done (${c.vaults.unsyncedCount()})")
    listOf(a, b, c).forEach { it.auto.stop() }
}
