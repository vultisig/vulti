// A couple across the two implementations (docs/SPEC.md 6.37,
// docs/APP-PROTOCOL.md "Homes"): the Kotlin engine here is device K, the
// Swift apps' code in the Apple harness is device S (`--interop-couple <dir>`,
// apple/Harness/InteropCoupleTest.swift), each in its own process over
// 127.0.0.1. They take turns through files in a shared folder, as `interop`
// does: one writes `<step>`, the other waits for it.
//
// Each device is in BOTH vaults: "alpha" (A) is made on S with K as its
// other device; "beta" (B) is made here, in a home (+) made here, with S
// joining in a home (+) made there. The same site and username are in both,
// with different passwords and different one-time code secrets.
import com.vulti.engine.*
import uniffi.vulti_ffi.Totp
import uniffi.vulti_ffi.readOffer
import uniffi.vulti_ffi.totpCode
import uniffi.vulti_ffi.totpFromSecret
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private lateinit var coupleDir: File

/** Writes a step's file whole (the other side polls for it). */
private fun put(name: String, text: String) {
    val t = File(coupleDir, ".$name.tmp")
    t.writeText(text)
    check(t.renameTo(File(coupleDir, name))) { "could not write $name" }
}

/** Waits for the other side's step; the run fails if it never comes. */
private fun take(name: String, timeoutMs: Long = 90_000): String {
    val f = File(coupleDir, name)
    val end = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < end) {
        if (f.isFile) return f.readText().trim()
        Thread.sleep(100)
    }
    error("timed out waiting for $name from the Swift side")
}

private fun loopback(port: Int) = InetSocketAddress(InetAddress.getLoopbackAddress(), port)

private const val SITE = "couple.example"
private const val USER = "sam"
/** The sites saved while locked, by the vault they are saved in. */
private val SITES_A = setOf("k-in-a.example", "s-in-a.example", "s-f-a.example", "k-f-a.example")
private val SITES_B = setOf("k-in-b.example", "s-in-b.example", "k-f-b.example", "k-d-b.example", "s-d-b.example")

fun interopCoupleTest(dir: File) {
    coupleDir = dir
    put("kotlin.ready", "1") // compiled and running: the Swift side starts now
    val net = LocalNet()
    val phone = HomePhone("Interop K", net, windowMs = 14_000)
    val totA = totpFromSecret("JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP", "Couple", USER)
    val totB = totpFromSecret("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", "Couple", USER)
    val fixed = 1_800_000_015L
    fun codeOf(t: Totp, at: Long) = totpCode(t, at.toULong()).code
    // As the app: a home that is removed ends its sync first.
    phone.homes.leaving.add { going -> phone.auto.end(going.map { it.vaults }) }
    /** The front changes, as the app's `homeChanged` after `Homes.bringToFront`. */
    fun toFront(n: Int): Boolean = phone.homes.bringToFront(n).also { phone.auto.refresh() }
    /** A Get in [home], locked. */
    fun get(home: Home) = try { phone.biometrics(); home.quick.lookup(SITE) } catch (e: Exception) { emptyList() }
    /** The sites of what waits in [home]'s inbox: this device's saves and the copies it carries. */
    fun rows(home: Home): Set<String> = try { phone.biometrics(); home.quick.unsynced().changes.mapNotNull { it.site }.toSet() } catch (e: Exception) { setOf("$e") }
    /** A locked save from outside the app: it goes to the home in front. */
    fun save(site: String) { phone.biometrics(); phone.homes.front.quick.saveLocked(site, "kim", "pw-$site") }

    // ---- alpha: made on S; this device scans, in its first home ----
    val k0 = phone.homes.front
    net.fixed += HubCandidate("Interop S", loopback(take("a.port").toInt()))
    val setupA = phone.scan(k0, take("a.qr")).next()
    val doneA = setupA as? Outcome.SetupDone
    check(doneA != null && doneA.deviceId == 2 && doneA.twoDevices && k0.number == 0, "couple interop: joined alpha, made on S, as device 2, in home 0 ($setupA)")
    doneA?.vault?.lock(); doneA?.link?.close(); doneA?.check?.close(); doneA?.emergency?.destroy()
    put("a.done", doneA?.deviceId?.toString() ?: "$setupA")

    // ---- beta: (+) here, made here; S scans ----
    take("b.go")
    val k1 = phone.homes.addSecond() ?: error("(+) made no home")
    val setupQrs = LinkedBlockingQueue<Pair<Int, String>>()
    val hostedB = LinkedBlockingQueue<Outcome>()
    val maker = Engine(phone.identity, k1.vaults, net.finder, net.advertiser(), phone.name, object : EngineListener {
        override fun onSetupQr(step: Int, devices: Int, qr: String) { setupQrs.put(step to qr) }
    }, fast, k1.quick, { phone.key.publicKey })
    thread(name = "couple-setup", isDaemon = true) {
        hostedB.put(try { phone.biometrics(); maker.hostSetup(k1.vaults.locate("beta"), 2) } catch (e: Throwable) { Outcome.Failed("threw $e") })
    }
    val (stepB, qrB) = setupQrs.next()
    put("b.port", (net.advertised[phone.name]?.port ?: error("the setup host is not advertised")).toString())
    put("b.qr", qrB)
    val setupB = hostedB.poll(60, TimeUnit.SECONDS)
    val madeB = setupB as? Outcome.SetupHosted
    madeB?.vault?.lock(); madeB?.link?.close(); madeB?.check?.close(); madeB?.emergency?.destroy()
    val keptB = madeB != null && phone.homes.keepNew(k1)
    check(stepB == 1 && keptB && k1.number == 1 && phone.homes.front === k1 && phone.homes.all.size == 2,
        "couple interop: (+) made home 1; beta was made in it with S as its other device, and is in front ($setupB)")
    put("b.done", if (keptB) "ok" else "$setupB")
    val (markA, markB) = take("marks").split(" ")
    val mineA = k0.vaults.homeVault()?.let { vaultMark(it) }
    val mineB = k1.vaults.homeVault()?.let { vaultMark(it) }
    val marksOk = mineA == markA && mineB == markB && markA != markB && phone.homes.withMark(markA) === k0 && phone.homes.withMark(markB) === k1
    check(marksOk, "couple interop: this device holds the same two vaults as S, alpha in home 0 and beta in home 1")
    put("marks.k", if (marksOk) "ok" else "marks differ")

    // ---- automatic sync: S's door as browsing would find it; this device hosts too ----
    net.autoAds["5a1f7e00000000c1"] = loopback(take("s.door").toInt())
    phone.auto.start()
    waitFor("the automatic-sync host") { phone.auto.instance != null && net.autoAds[phone.auto.instance!!] != null }
    put("k.auto", net.autoAds[phone.auto.instance!!]!!.port.toString())

    /** S shows alpha's unlock code and asks this device to scan it, while beta is in front here. */
    fun scanAlpha(step: String): Boolean {
        val port = take("$step.port").toInt()
        val qr = take("$step.qr")
        val ask = take("$step.ask")
        if (phone.homes.front !== k1) toFront(1)
        net.fixed += HubCandidate("Interop S $step", loopback(port))
        val came = eventually(20_000) { phone.scanAsks.any { it.second == ask } }
        val asked = phone.scanAsks.filter { it.second == ask }
        check(came && asked == listOf(0 to ask) && phone.homes.front === k1,
            "couple interop [3]: S's ask to scan is alpha's, and reaches alpha's home here, once, though beta is in front (${asked.map { it.first }})")
        // As the app with a scanned unlock code: one user check, then the home the code is of.
        val s = readScan(qr)
        phone.biometrics()
        val found = phone.homes.find(s.vaultName, try { readOffer(s.qr).identity } catch (e: Exception) { null })
        val right = found.home === k0 && found.known && phone.homes.front === k1
        check(right, "couple interop [3]: the scanned code finds alpha's home, though beta is in front (home ${found.home.number})")
        if (!right) { found.at.close(); put("$step.joined", "home ${found.home.number}"); return false }
        toFront(0)
        val o = phone.run(k0) { it.answer(s, found.at) }.next()
        val opened = phone.adopt(k0, o)
        check(opened && phone.homes.front === k0, "couple interop [3]: alpha is unlocked here with S ($o)")
        put("$step.joined", if (opened && came && asked == listOf(0 to ask)) "ok" else "$o, asks ${asked.map { it.first }}")
        return opened
    }

    // ---- 3 + 1: S shows alpha's unlock code; this device scans with beta in front ----
    scanAlpha("u1")
    take("u1.saved")
    val gotA = eventually(20_000) { phone.entries().any { it.host == SITE && it.password == "pw-A" } }
    check(gotA && phone.entries().count { it.host == SITE } == 1, "couple interop [1]: alpha's login, saved on S, is in alpha here")
    put("u1.k", if (gotA) "ok" else "missing: ${phone.entries().size} entries")
    take("u1.lock")
    phone.biometrics(); k0.quick.noteEntries(phone.vault!!.vaultBytes, phone.entries(), phone.vault); k0.quick.rebuildIfApproved()
    phone.lock(k0)
    put("u1.locked", "1")
    val a0 = get(k0).map { it.password }; val a1 = get(k1).map { it.password }
    check(a0 == listOf("pw-A") && a1.isEmpty(), "couple interop [1]: locked, alpha's home gives the login and beta's home has none (${a0.size} / ${a1.size})")

    // ---- 3 + 1: this device shows beta's unlock code; S scans with alpha in front ----
    take("u2.go")
    toFront(1)
    phone.qrs.clear()
    val hosting = phone.run(k1) { phone.biometrics(); it.host(k1.vaults.locate("beta")) }
    val unlockQr = phone.qrs.next()
    put("u2.port", (net.advertised[phone.name]?.port ?: error("the unlock host is not advertised")).toString())
    put("u2.qr", unlockQr)
    val myAsk = phone.auto.home(1)!!.scanAsk("unlock", phone.name)
    put("u2.ask", myAsk)
    val unlockedB = hosting.poll(60, TimeUnit.SECONDS) ?: Outcome.Failed("no guest")
    phone.auto.scanAskEnd(myAsk)
    check(phone.adopt(k1, unlockedB), "couple interop [3]: beta is unlocked here with S, which scanned with alpha in front ($unlockedB)")
    take("u2.joined")
    val eB = phone.vault!!.add(SITE, USER, "pw-B", "", totp = totB)
    put("u2.saved", "1")
    check(phone.entries().none { it.password == "pw-A" } && phone.entries().count { it.host == SITE } == 1,
        "couple interop [1]: nothing of alpha is in beta here (${phone.entries().size} entries)")
    // 5, this way: this device shares from beta; S, with alpha in front there, scans.
    take("u2.share.go")
    phone.vault!!.setShared(phone.entries().first { it.id == eB.id }, true)
    phone.qrs.clear(); phone.asked.clear()
    val sharing = phone.hostShare(k1)
    val shareQr = phone.qrs.next()
    put("u2.share.port", (net.advertised[phone.name]?.port ?: error("the share host is not advertised")).toString())
    put("u2.share.qr", shareQr)
    var shared: Outcome? = null
    var askedName: String? = null
    val shareEnd = System.currentTimeMillis() + 40_000
    while (shared == null && System.currentTimeMillis() < shareEnd) {
        shared = sharing.poll(100, TimeUnit.MILLISECONDS)
        if (shared == null) phone.asked.poll()?.let { askedName = it; phone.engine!!.answerShare(true) }
    }
    val ownB = shared == Outcome.Failed("own vault") && askedName == null
    check(ownB, "couple interop [5]: S, which holds beta in its other home, scans this device's share of beta with alpha in front: refused as beta's own device, no question asked ($shared, asked ${askedName != null})")
    put("u2.share.k", if (ownB) "ok" else "$shared, asked ${askedName != null}")
    take("u2.lock")
    phone.biometrics(); k1.quick.noteEntries(phone.vault!!.vaultBytes, phone.entries(), phone.vault); k1.quick.rebuildIfApproved()
    phone.lock(k1)
    val b0 = get(k0).map { it.password }; val b1 = get(k1).map { it.password }
    check(b0 == listOf("pw-A") && b1 == listOf("pw-B"), "couple interop [1]: a Get in each home gives that vault's password and never the other's (${b0.size} / ${b1.size})")
    put("u2.locked", "1")

    // ---- 2: locked saves, each to the vault in front ----
    take("l.go")
    toFront(0)
    save("k-in-a.example")
    toFront(1)
    save("k-in-b.example")
    put("l.k.saved", "1")
    val landed = eventually(40_000) { rows(k0) == setOf("k-in-a.example", "s-in-a.example") && rows(k1) == setOf("k-in-b.example", "s-in-b.example") }
    val la = rows(k0); val lb = rows(k1)
    check(landed && k0.vaults.ownSaveIds().size == 1 && k1.vaults.ownSaveIds().size == 1 && k0.vaults.unsyncedCount() == 2 && k1.vaults.unsyncedCount() == 2,
        "couple interop [2]: S's locked save with alpha in front is in alpha's inbox here, its save with beta in front in beta's, and this device's own saves are where they were made (alpha ${la.sorted()}, beta ${lb.sorted()})")
    val ls = take("l.s")
    check(ls == "ok", "couple interop [2]: the same on S ($ls)")
    put("l.k", if (landed) "ok" else "alpha ${la.sorted()} beta ${lb.sorted()}")

    // ---- 4: a code piece that asks for the code back ----
    /** This device sends its piece of a vault's code and waits for the code. */
    fun ask(step: String, home: Home, whole: Totp, other: Totp, what: String) {
        take("$step.go")
        val piece = get(home).firstOrNull { it.username == USER }?.totp
        check(piece != null && piece.piece.toInt() != 0, "couple interop [4]: $what's home holds this device's piece of the code")
        val id = piece?.let { phone.auto.home(home.number)!!.askCodeBack(SITE, USER, it) }
        put("$step.id", id ?: "none")
        val given = take("$step.given")
        val came = eventually(20_000) { id != null && phone.auto.codeBack(id)?.state == MyAsk.State.GIVEN }
        val back = id?.let { phone.auto.codeBack(it) }
        val ok = given == "ok" && came && back != null && back.code == codeOf(whole, back.untilSec - 1) && back.code != codeOf(other, back.untilSec - 1) &&
            phone.auto.home(1 - home.number)!!.codeBack(id) == null
        check(ok, "couple interop [4]: the code that comes back for this device's piece of $what's code is $what's, made on S from S's piece of $what; the other home never hears of it ($given)")
        put("$step.k", if (ok) "ok" else "state ${back?.state}")
    }
    ask("c1", k0, totA, totB, "alpha")
    ask("c2", k1, totB, totA, "beta")
    /** S sent its piece of a vault's code and waits for the code: made here from this device's own piece of that vault. */
    fun answer(step: String, home: Home, whole: Totp, other: Totp, what: String) {
        val id = take("$step.id")
        val came = eventually(20_000) { phone.pieces.any { it.backId == id } }
        val got = phone.pieces.filter { it.backId == id }
        check(came && got.map { it.home } == listOf(home.number) && phone.homes.front !== home && got[0].host == SITE && got[0].username == USER,
            "couple interop [4]: S's piece of $what's code arrives for $what's home, once, which is not in front here (${got.map { it.home }})")
        // As the app: the code is made in the home the piece came for, never the one in front.
        val p = got.firstOrNull()
        val made = p?.let { phone.biometrics(); try { phone.homes.home(it.home)?.quick?.codeWith(it.host, it.username, it.piece) } catch (e: Exception) { null } }
        check(made != null && codeOf(made, fixed) == codeOf(whole, fixed) && codeOf(made, fixed) != codeOf(other, fixed),
            "couple interop [4]: joined with this device's own piece from $what's home it is $what's code secret, not the other vault's")
        val gave = made != null && p != null && phone.auto.giveCodeBack(id, made, home = p.home)
        check(gave, "couple interop [4]: Send code for it goes back through $what's home")
        put("$step.given", if (gave) "ok" else "no")
    }
    answer("c3", k0, totA, totB, "alpha")
    toFront(0)
    put("c4.go", "1")
    answer("c4", k1, totB, totA, "beta")

    // ---- 2, 5: alpha opens again; its inbox joined it; S shares from alpha ----
    scanAlpha("u3")
    take("u3.s")
    val joined = eventually(20_000) { phone.entries().map { it.host }.let { "k-in-a.example" in it && "s-in-a.example" in it } }
    val hostsA = phone.entries().map { it.host }.toSet()
    val restB = rows(k1)
    check(joined && hostsA == setOf(SITE, "k-in-a.example", "s-in-a.example") && restB == setOf("k-in-b.example", "s-in-b.example"),
        "couple interop [2]: unlocked, alpha holds both devices' saves made with alpha in front and none made with beta in front; beta's inbox is as it was (${hostsA.sorted()}, beta's inbox ${restB.sorted()})")
    phone.biometrics(); k0.quick.noteEntries(phone.vault!!.vaultBytes, phone.entries(), phone.vault); k0.quick.rebuildIfApproved()
    phone.lock(k0)
    toFront(1)
    put("u3.k.locked", "1")
    /** S shares from alpha; this device scans with [home] in front. */
    fun scanShare(step: String, home: Home, what: String) {
        net.fixed += HubCandidate("Interop S $step", loopback(take("$step.port").toInt()))
        val qr = take("$step.qr")
        if (phone.homes.front !== home) toFront(home.number)
        val out = phone.shareScan(home, qr).poll(40, TimeUnit.SECONDS)
        val none = phone.homes.all.all { h -> h.vaults.membership() == null && !h.vaults.isMember() && phone.store(h).membership == null && phone.store(h).shared == null }
        // "Not shared": the owner's device said no (`share_denied`).
        val ok = out == Outcome.NotShared && none
        check(ok, "couple interop [5]: this device, which holds alpha, scans S's share of alpha with $what in front: it is refused and no home holds a membership or a shared login ($out)")
        put("$step.k", if (ok) "ok" else "$out, member ${!none}")
    }
    scanShare("sh1", k1, "beta")
    scanShare("sh2", k0, "alpha")

    // ---- 6: the front ----
    take("f.go")
    // Something of the home in front is up outside the app: the switch is refused (the engine's refusal;
    // with a vault open the Android app locks it first, so there is no "open" refusal here).
    val hold = phone.homes.hold()
    val held = !phone.homes.bringToFront(1) && phone.homes.front === k0
    hold.close()
    check(held && toFront(1) && phone.homes.front === k1, "couple interop [6]: while something holds alpha in front the switch to beta is refused; once it ends, beta comes to the front")
    put("f.k.front", "1")
    take("f.s.saved")
    phone.synced.clear()
    val gotFA = eventually(40_000) { "s-f-a.example" in rows(k0) }
    check(gotFA && phone.homes.front === k1, "couple interop [6]: alpha, left behind here when beta came to the front, still takes S's save for alpha, by its mark")
    // Back and forth, then a save in beta.
    toFront(0); toFront(1)
    save("k-f-b.example")
    put("f.k.saved", "1")
    take("f.s.switched")
    toFront(0)
    save("k-f-a.example")
    put("f.k.saved2", "1")
    take("f.done")
    val fa = rows(k0); val fb = rows(k1)
    check(fa.none { it in SITES_B } && fb.none { it in SITES_A } && "k-f-a.example" in fa && "k-f-b.example" in fb,
        "couple interop [6]: neither inbox here holds the other vault's saves (alpha ${fa.sorted()}, beta ${fb.sorted()})")

    // ---- 7: this device deletes alpha ----
    val storeB = phone.files.store(1)
    val inboxB = storeB.inboxCount
    val kept = phone.homes.delete(k0)
    val deleted = phone.homes.all.size == 1 && kept === k1 && kept.number == 1 && phone.files.store(1) === storeB && !phone.files.has(0) &&
        String(phone.files.front!!) == "1" && kept.vaults.homeVault()?.let { vaultMark(it) } == markB && phone.homes.withMark(markA) == null &&
        storeB.inboxCount == inboxB && phone.auto.all.map { it.home } == listOf(1)
    check(deleted, "couple interop [7]: alpha is deleted here; beta stays home 1, the same files, in front, and its sync is the one left")
    put("d.deleted", if (deleted) "ok" else "homes ${phone.homes.all.map { it.number }}")
    // The same first message for beta, which this device still holds: taken by beta's home and answered.
    val control = take("d.control")
    val cameC = eventually(20_000) { phone.pieces.any { it.backId == control } }
    val gotC = phone.pieces.filter { it.backId == control }
    val madeC = gotC.firstOrNull()?.let { phone.biometrics(); try { phone.homes.home(it.home)?.quick?.codeWith(it.host, it.username, it.piece) } catch (e: Exception) { null } }
    val gaveC = madeC != null && phone.auto.giveCodeBack(control, madeC, home = 1)
    val controlOk = cameC && gotC.map { it.home } == listOf(1) && gaveC && codeOf(madeC!!, fixed) == codeOf(totB, fixed)
    check(controlOk, "couple interop [7]: a piece of beta's code, sent the same way, is taken by beta's home and answered (${gotC.map { it.home }})")
    put("d.control.k", if (controlOk) "ok" else "homes ${gotC.map { it.home }}, gave $gaveC")
    val stray = take("d.probed")
    // S's connections for alpha were closed by this device before S wrote that step: nothing of them was taken.
    check(phone.pieces.none { it.backId == stray }, "couple interop [7]: the piece of alpha's code S sent after the delete was given to no home (${phone.pieces.filter { it.backId == stray }.map { it.home }})")
    save("k-d-b.example")
    put("d.k.saved", "1")
    take("d.s")
    val gotDB = eventually(40_000) { "s-d-b.example" in rows(k1) }
    val last = get(k1).map { it.password }
    val db = rows(k1)
    val stillB = gotDB && last == listOf("pw-B") && db.none { it in SITES_A } && phone.homes.front === k1
    check(stillB, "couple interop [7]: beta still syncs: S's save after the delete reaches beta here, a Get gives beta's password, and nothing of alpha is in its inbox (${db.sorted()})")
    put("d.k", if (stillB) "ok" else "inbox ${db.sorted()}, get ${last.size}")
    take("done")
    phone.auto.stop()
}
