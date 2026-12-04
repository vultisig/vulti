// The inbox of locked saves across the two implementations
// (scripts/interop-inbox.sh): the Kotlin engine here, the Swift apps' code in
// the Apple harness (`--interop <dir>`, apple/Harness/InteropTest.swift),
// each in its own process over 127.0.0.1. They take turns through files in a
// shared folder: one writes `<step>`, the other waits for it.
import com.vulti.engine.*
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
    // A version 1 vault, which the last step migrates to version 3.
    MigrateV3.setUpVersion1 = true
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
    check(rows.any { it.startsWith("Saved on ") && it.endsWith("|Not in the vault yet") }, "interop: listed as Saved on the Mac: $rows")
    put("c.done", if (carried) "ok" else "unsynced ${k.vaults.unsyncedCount()}")
    take("c.swift")
    k.auto.stop()

    // ---- the one-shot migration: the Swift Mac hosts; the Swift phone, then this device, scan ----
    net.fixed += HubCandidate("Interop Mac migrate", loopback(take("d.port").toInt()))
    val migrated = k.scan(take("d.qr")).next()
    check(migrated is Outcome.Migrated, "interop: migrated as a guest of the Swift Mac ($migrated)")
    put("d.done", if (migrated is Outcome.Migrated) "ok" else "$migrated")
    // The new vault: unlocked with the Swift phone, everything is there.
    take("e.ready")
    val again = k.host("main")
    val qrAgain = k.qrs.next()
    put("e.port", (net.advertised[k.name]?.port ?: error("the unlock host is not advertised")).toString())
    put("e.qr", qrAgain)
    val opened = again.next()
    check(k.adopt(opened), "interop: the new vault unlocks with the Swift phone ($opened)")
    val all = eventually(20_000) { k.entries().map { it.host }.containsAll(listOf(site, swiftSite)) }
    check(all, "interop: the new vault holds the logins from before (${k.entries().map { it.host }})")
    put("e.done", if (all) "ok" else "missing: ${k.entries().map { it.host }}")
    Thread.sleep(2_000)
    k.lock()
}
