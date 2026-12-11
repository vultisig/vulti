// The inbox of locked saves across the two implementations
// (scripts/interop-inbox.sh): the Kotlin engine here, the Swift apps' code in
// the Apple harness (`--interop <dir>`, apple/Harness/InteropTest.swift),
// each in its own process over 127.0.0.1. They take turns through files in a
// shared folder: one writes `<step>`, the other waits for it.
import com.vulti.engine.*
import uniffi.vulti_ffi.UnsyncedNote
import uniffi.vulti_ffi.sealUnsyncedNote
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress

private lateinit var interopDir: File

/** Writes a step's file whole (the other side polls for it). */
private fun put(name: String, text: String) {
    val t = File(interopDir, ".$name.tmp")
    t.writeText(text)
    check(t.renameTo(File(interopDir, name))) { "could not write $name" }
}

/** Waits for the other side's step; the run fails if it never comes. */
private fun take(name: String, timeoutMs: Long = 90_000): String {
    val f = File(interopDir, name)
    val end = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < end) {
        if (f.isFile) return f.readText().trim()
        Thread.sleep(100)
    }
    error("timed out waiting for $name from the Swift side")
}

private fun loopback(port: Int) = InetSocketAddress(InetAddress.getLoopbackAddress(), port)

fun interopTest(dir: File) {
    interopDir = dir
    put("kotlin.ready", "1") // compiled and running: the script starts the Swift side now
    val net = LocalNet()
    val k = Device("Kotlin Android", net, windowMs = 14_000)
    val site = "interop-kotlin.example"
    val swiftSite = "interop-swift.example"

    // ---- setup: the Swift Mac hosts; this device scans third ----
    net.fixed += HubCandidate("Interop Mac", loopback(take("setup.port").toInt()))
    val setup = k.scan(take("setup.qr")).next()
    check(setup is Outcome.SetupDone && setup.deviceId == 3, "interop: joined the Swift Mac's setup as device 3 ($setup)")
    // Setup ends unlocked; this device is the locked one for the first hand-over.
    (setup as? Outcome.SetupDone)?.vault?.lock()
    check(k.vaults.hasMain() && k.vaults.mainRoster()?.roster?.size == 3, "interop: it is this device's main vault, with its roster")
    put("setup.done", if (setup is Outcome.SetupDone) setup.deviceId.toString() else "$setup")

    // ---- Kotlin locked -> Swift unlocked ----
    k.biometrics()
    k.quick.saveLocked(site, "kim", "k-pw")
    val unsynced = k.vaults.unsyncedCount()
    check(unsynced == 1 && k.store.noteCount == 1, "interop: the locked save is one unsynced change, with its note ($unsynced)")
    // The Swift Mac's automatic-sync host, as browsing would find it.
    val swiftHost = "5a1f7e0000000001"
    net.autoAds[swiftHost] = loopback(take("a.host").toInt())
    k.auto.start()
    val handed = eventually(20_000) { k.store.inboxCount == 0 && k.deviceSynced > 0 }
    val clear = k.vaults.unsyncedCount() == 0 && k.store.noteCount == 0
    check(handed, "interop: the Swift host took the inbox (${k.store.inboxCount} left, ${k.deviceSynced} syncs)")
    check(clear, "interop: the notes went with it: nothing unsynced here")
    put("a.done", if (handed && clear) "ok" else "inbox ${k.store.inboxCount}, notes ${k.store.noteCount}, syncs ${k.deviceSynced}")
    k.auto.stop()
    net.autoAds.remove(swiftHost)

    // ---- Swift locked -> Kotlin unlocked ----
    take("b.ready")
    val hosting = k.host("main")
    val qr = k.qrs.next()
    val port = net.advertised[k.name]?.port ?: error("the unlock host is not advertised")
    put("b.port", port.toString())
    put("b.qr", qr)
    val unlocked = hosting.next()
    check(k.adopt(unlocked), "interop: unlocked with the Swift phone ($unlocked)")
    k.auto.start()
    waitFor("the automatic-sync host") { k.auto.instance != null && net.autoAds[k.auto.instance!!] != null }
    put("b.auto", net.autoAds[k.auto.instance!!]!!.port.toString())
    val swift = take("b.swift")
    check(swift == "ok", "interop: the Swift Mac says its inbox was handed over ($swift)")
    val arrived = eventually(20_000) { k.entries().any { it.host == swiftSite && it.password == "s-pw" } }
    check(arrived, "interop: the Swift Mac's locked save is in this vault")
    put("b.done", if (arrived) "ok" else "missing: ${k.entries().map { it.host }}")
    Thread.sleep(2_000) // the Swift side checks its linked phone meanwhile
    k.auto.stop()
    k.lock()

    // ---- both locked: each carries the other's saves ("Two locked devices") ----
    k.biometrics()
    k.quick.saveLocked("carry-kotlin.example", "kim", "kc-pw")
    val blobsBefore = k.store.blobs.keys.toSet()
    k.quick.saveLockedFile("Interop.pdf", "application/pdf", ByteArray(300_000) { (it % 199).toByte() })
    val blob = (k.store.blobs.keys - blobsBefore).single()
    put("c.blob", blob)
    // The locked Swift Mac's host, as browsing would find it.
    val swiftLocked = "5a1f7e0000000003"
    net.autoAds[swiftLocked] = loopback(take("c.host").toInt())
    k.auto.start()
    val carried = eventually(30_000) { k.vaults.unsyncedCount() == 3 && k.vaults.ownSaveIds().size == 2 }
    check(carried, "interop: locked, this device carries the locked Swift Mac's save (${k.vaults.unsyncedCount()} unsynced)")
    k.biometrics()
    val rows = k.quick.unsynced().changes.map { "${it.title}|${it.what}" }
    // A carried copy shows the same row as on the device that saved it.
    check(rows.contains("carry-swift.example|Added"), "interop: the Swift Mac's save is listed as there: $rows")
    put("c.done", if (carried) "ok" else "unsynced ${k.vaults.unsyncedCount()}")

    // ---- Drops ("Drops"): one each way between the two implementations, both locked ----
    val own = k.key.publicKey
    val dropHub = k.vaults.drops!!
    val (swiftDrop, swiftHash) = take("c.drop").split(" ")
    check(eventually(20_000) { dropHub.hasPeers(own) }, "interop: this device learned the Swift Mac's quick key from its `drops`")
    val kd = dropHub.drop(ByteArray(600_000) { (it % 197).toByte() }, "kotlin.bin", "application/octet-stream", "Kotlin Android", own)
    put("c.kdrop", kd.id)
    check(eventually(30_000) { dropHub.store.get(swiftDrop) != null }, "interop: this device hears of the Swift Mac's drop")
    k.biometrics()
    val st = dropHub.store.ticket(swiftDrop, k.key, own)
    val sha = java.security.MessageDigest.getInstance("SHA-256")
    for (i in 0 until uniffi.vulti_ffi.fileChunkCount(st.file.size).toLong()) sha.update(dropHub.read(st, i))
    check(st.file.name == "swift.bin" && B64.encode(sha.digest()) == swiftHash, "interop: and reads it, the same bytes (${st.file.name}, ${st.file.size})")
    check(eventually(30_000) { dropHub.store.get(kd.id) == null && kd.id in dropHub.store.gone() },
        "interop: this device deletes its drop once the Swift Mac has it")
    // A large drop each way, timed: both devices still locked.
    val bigMb = 48
    val swiftBig = take("c.bigdrop")
    val kb = dropHub.drop(ByteArray(bigMb * 1024 * 1024) { (it % 199).toByte() }, "kbig.bin", "application/octet-stream", "Kotlin Android", own)
    put("c.kbig", kb.id)
    check(eventually(30_000) { dropHub.store.get(swiftBig) != null }, "interop: this device hears of the Swift Mac's large drop")
    val bigAt = System.nanoTime()
    dropHub.take(swiftBig)
    check(eventually(180_000) { dropHub.store.get(swiftBig)?.have == true }, "interop: and takes it whole")
    println("interop bench: Swift to Kotlin ${"%.1f".format(bigMb / ((System.nanoTime() - bigAt) / 1e9))} MB/s")
    check(eventually(180_000) { dropHub.store.get(kb.id) == null }, "interop: this device deletes its large drop once the Swift Mac has it")

    // ---- "Changes by way of a locked device": asks and lists cross the two implementations ----
    val asked = eventually(20_000) { k.vaults.relayAsks(own).isNotEmpty() }
    check(asked, "interop: the locked Swift Mac told this device what it last saw")
    k.vaults.relayAsks(own).firstOrNull()?.let { ask ->
        val note = sealUnsyncedNote(ask.key, UnsyncedNote("relay-kotlin.example", "kim", "add", nowSeconds().toULong()))
        k.vaults.takeLists(listOf(RelayList(ask.id, ask.seen, nowSeconds(), 4, listOf(B64.encode(note)))), own)
        // "Uses told by a locked device": a login used here, told to the Swift Mac.
        val use = sealUnsyncedNote(ask.key, UnsyncedNote("use-kotlin.example", "kit", "used", nowSeconds().toULong()))
        k.vaults.takeUses(listOf(RelayUse(ask.id, nowSeconds(), B64.encode(use))), own)
    }
    val listed = eventually(30_000) { k.vaults.news() == 3 && k.vaults.newsNotes().size == 1 }
    check(listed, "interop: a list the Swift Mac carried for this device reached it (${k.vaults.news()})")
    k.biometrics()
    val named = try { k.quick.news().changes.map { it.username } } catch (e: Exception) { listOf("$e") }
    check(named == listOf("sam"), "interop: and its note opens here ($named)")
    val told = eventually(30_000) { k.vaults.newsUses().size == 1 }
    check(told, "interop: a login used on the locked Swift Mac was told to this device")
    k.biometrics()
    val used = try { k.quick.news().used.map { it.username } } catch (e: Exception) { listOf("$e") }
    check(used == listOf("uma"), "interop: and it is listed here as used ($used)")
    val swiftC = take("c.swift")
    check(swiftC == "ok", "interop: the Swift Mac says the same of this device's list ($swiftC)")
    k.auto.stop()
}
