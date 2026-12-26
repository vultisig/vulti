// "Records while locked" and "A member, while locked" (APP-PROTOCOL.md):
// every change keeps going from device to device, locked or not, until all
// of the vault's devices hold it; a locked device keeps what came in its
// inbox log, and its next unlock merges it; a member's saves reach a locked
// owner device, which carries them to an unlocked one.
import com.vulti.engine.*
import uniffi.vulti_ffi.*

/** How many records of [log] the holder of [summary] lacks. */
private fun lacking(log: ByteArray?, summary: ByteArray?): Int {
    val l = VaultLog.fromBytes(log ?: return -1)
    val d = l.deltaFor(summary ?: return -1)
    return (Json.parseObject(String(d, Charsets.UTF_8))["records"] as? List<*>)?.size ?: -1
}

private fun inboxRecords(d: Device): Int = d.store.inboxLog?.let { VaultLog.fromBytes(it).count().toInt() } ?: 0

fun recordsTest(net: LocalNet) {
    val hub = net.hub("Records Mac")
    val a = Device("Rec A", net)
    val b = Device("Rec B", net)
    val c = Device("Rec C", net)
    val setUp = setupVault(hub, a, b, "records")
    val (hH, hS, hN) = phoneAddDevice(a, b, c, "records")
    check(setUp && hH == Outcome.AddedDevice(1) && hS is Outcome.Added && hN == Outcome.AddedHere(1),
        "records: a vault on three phones ($hH / $hS / $hN)")
    check(listOf(a, b, c).all { it.store.mainLog != null },
        "records: each phone keeps a plain copy of its main vault's log, written when the vault is saved")
    listOf(a, b, c).forEach { it.lock() }

    // ---- a change on an unlocked phone reaches a locked one, into its inbox log ----
    check(unlockBoth(a, b, "records") && eventually { a.vault!!.ready && b.vault!!.ready }, "records: A and B unlock")
    Thread.sleep(1_100) // a change in the second C last saved its vault counts as seen
    val x = a.vault!!.add("first.example", "x", "f1rst", "")
    waitFor("B has it") { b.entry(x.id) != null }

    // ---- a change taken back while the quick store is still being rebuilt for it ----
    check(eventually { a.biometrics(); a.quick.rebuildIfApproved(); !a.quick.isDirty }, "quick store: up to date before the change")
    val asItWas = a.entries()
    val moved = asItWas.map { if (it.id == x.id) it.copy(host = "moved.example") else it }
    a.key.slowMs = 400 // a slow key: the rebuild for the new site is still running when the change is taken back
    a.biometrics()
    a.quick.noteEntries(a.vault!!.vaultBytes, moved, a.vault)
    val rebuild = kotlin.concurrent.thread { a.quick.rebuildIfApproved() }
    check(eventually { a.quick.building }, "quick store: the rebuild for the moved login is running")
    a.quick.noteEntries(a.vault!!.vaultBytes, asItWas, a.vault)
    rebuild.join()
    a.key.slowMs = 0
    a.biometrics(); a.quick.rebuildIfApproved()
    a.biometrics()
    // (Asked by the site it left: a Get that found the login would be a line of activity, counted below.)
    check(!a.quick.isDirty && a.quick.lookup("moved.example").isEmpty(),
        "quick store: a change taken back during its rebuild leaves the store as the vault is, not as it was in between")
    listOf(a, b, c).forEach { it.auto.start() }
    check(eventually { inboxRecords(c) > 0 && lacking(a.store.mainLog, c.vaults.heldSummary()) == 0 },
        "records: locked C took what it lacked of the log into its inbox log (${inboxRecords(c)} records)")
    check(eventually { c.vaults.news() == 1 }, "records: and the host counts the new login for C's locked home (${c.vaults.news()})")

    // ---- a change made while locked C is connected reaches it at once, with no new session ----
    val inboxBefore = inboxRecords(c)
    a.vault!!.add("pushed.example", "p", "pu5hed", "")
    check(eventually { inboxRecords(c) > inboxBefore && lacking(a.store.mainLog, c.vaults.heldSummary()) == 0 },
        "records: a change on A while locked C is connected reaches C's inbox log on the same session")

    // ---- A and B lock: A still sends what it holds, from its copy, to locked C ----
    c.auto.stop()
    Thread.sleep(300)
    val y = a.vault!!.add("second.example", "y", "s3cond", "")
    waitFor("B has the second") { b.entry(y.id) != null }
    b.auto.stop()
    a.lock(); b.lock()
    check(lacking(a.store.mainLog, c.vaults.heldSummary()) > 0, "records: C lacks A's latest change while it is away")
    c.auto.start()
    check(eventually { lacking(a.store.mainLog, c.vaults.heldSummary()) == 0 },
        "records: two locked phones: A sends C what C lacks, from the copy of its log")
    check(lacking(c.store.mainLog, a.vaults.heldSummary()) == 0, "records: and A lacks nothing of C's")
    val held = inboxRecords(c)

    // ---- C unlocks: the inbox log joins its vault and goes ----
    a.auto.stop(); c.auto.stop()
    check(unlockBoth(c, a, "records") && eventually { c.vault!!.ready && a.vault!!.ready && a.entry(x.id) != null }, "records: C and A unlock")
    check(c.store.inboxLog == null && c.entry(x.id) != null && c.entry(y.id) != null,
        "records: C's unlock merged its inbox log ($held records) into the vault, and it is gone")
    check(eventually { c.vaults.news() == 0 }, "records: nothing is news after the unlock")
    check(c.vaults.newsNotes().isEmpty() && c.vaults.newsShown() == 0, "records: and the list of what changed went with the count")
    check(newsLabel(-1) == "Used on your other devices" && newsLabel(2) == "2 changes from your other devices",
        "records: the locked home's line for uses only, and for a count")

    // ---- activity while locked: a locked Get and a use on C reach the vault before C unlocks ----
    fun gets(d: Device, site: String) = d.vault?.contents?.activity.orEmpty().count { (it.kind == "get" || it.kind == "fill") && it.site.contains(site) }
    // Another login is the vault's latest use, so C's use of x below changes Recent's order and is written to the
    // vault. (A reuse of the top login within the hour is not written again, REUSE_WRITE_AFTER: x can lead
    // Recent from the unlocks above, tied in the same second with y and ordered by id.)
    Thread.sleep(1_000)
    a.vault!!.noteUsedAt(mapOf(y.id to nowSeconds()))
    check(eventually { a.vault!!.shareRecent(); a.vault!!.contents.recent.firstOrNull()?.id == y.id }, "activity: another login is the vault's latest use")
    a.lock(); c.lock()
    val cId = 1 // C joined as device 1 (above)
    val heldBefore = b.vaults.peerBoxes()[cId]?.seq ?: 0L
    Thread.sleep(1_100) // C's box changes in a later second: a higher number
    val usedAt = nowSeconds()
    c.biometrics()
    check(c.quick.lookup("first.example").isNotEmpty(), "activity: locked C's Get finds the login")
    c.quick.used("first.example", "x")
    // Filled on a site it is not saved for (SPEC.md 6.32): noted in the box as well.
    check(c.quick.usedOn("first.example", "x", "https://login.alt-site.example/signin") && !c.quick.usedOn("first.example", "x", "www.first.example"),
        "alternate site: a locked fill on another site is noted; on the login's own site, nothing")
    b.auto.start(); c.auto.start()
    check(eventually { (b.vaults.peerBoxes()[cId]?.seq ?: 0L) > heldBefore },
        "activity: two locked phones: B keeps C's newer activity box (and those C carried: ${b.vaults.peerBoxes().keys})")
    c.auto.stop(); b.auto.stop()
    check(unlockBoth(a, b, "records") && eventually { a.vault?.ready == true && b.vault?.ready == true }, "activity: A and B unlock, C still locked")
    a.auto.start(); b.auto.start()
    check(eventually { gets(a, "first.example") == 1 }, "activity: A shows C's locked Get (B kept C's box)")
    check(eventually { (a.vault!!.recent[x.id] ?: 0L) >= usedAt },
        "activity: and C's locked use of the login is in A's Recent (${a.vault!!.recent[x.id]} >= $usedAt)")
    check(a.vault!!.contents.activity.none { it.kind == USED }, "activity: a use is Recent, never a line of activity")
    check(eventually {
        a.vault!!.contents.entries.firstOrNull { it.id == x.id }?.altHosts == listOf("alt-site.example") &&
            b.vault!!.contents.entries.firstOrNull { it.id == x.id }?.altHosts == listOf("alt-site.example")
    }, "alternate site: the unlock adds the site to the login, on both devices")
    check(a.vault!!.contents.activity.none { it.kind == ALT_SITE }, "alternate site: never a line of activity")
    a.auto.stop(); b.auto.stop()
    b.lock()

    // ---- the same carried by a locked phone to an unlocked one ----
    val seqBefore = b.vaults.peerBoxes()[cId]!!.seq
    c.biometrics()
    check(c.quick.lookup("second.example").isNotEmpty(), "activity: another locked Get on C")
    b.auto.start(); c.auto.start()
    check(eventually { b.vaults.peerBoxes()[cId]!!.seq > seqBefore }, "activity: B keeps C's newer box")
    c.auto.stop(); b.auto.stop()
    Thread.sleep(300)
    a.auto.start(); b.auto.start()
    check(eventually { gets(a, "second.example") == 1 }, "activity: locked B carried it to unlocked A, with C away")
    a.auto.stop(); b.auto.stop()
    check(unlockBoth(c, a, "records") && eventually { c.vault?.ready == true }, "activity: C unlocks")
    Thread.sleep(1_500)
    check(gets(c, "first.example") == 1 && gets(c, "second.example") == 1 && gets(a, "second.example") == 1,
        "activity: C's own unlock reads the same Gets again: each shows once")

    // Unlocked A met locked B above (B carried C's box to it): A keeps B's quick key, so the package it seals names B's too.
    check(a.vaults.peerKeys().any { it.contentEquals(b.key.publicKey) }, "member: unlocked A kept the quick key of B, which it met as host")
    // ---- a member reaches a locked owner phone, which carries its save to an unlocked one ----
    val m = Device("Rec M", net, windowMs = 14_000)
    a.vault!!.setShared(a.entry(x.id)!!, true)
    val (hm, gm, askedM) = shareWith(a, m)
    check(askedM == "Rec M" && hm is Outcome.SharedWith && gm is Outcome.SharedBy, "member: M joins ($hm / $gm)")
    val mId = m.vaults.membership()!!.member
    check(eventually { a.vaults.mainRoster()?.members?.any { it.id == mId } == true },
        "member: the unlocked main vault keeps its phone members beside the roster")
    b.auto.start(); a.auto.start(); c.auto.start()
    check(eventually { b.vaults.mainRoster()?.members?.any { it.id == mId } == true },
        "member: locked B learned the member from an unlocked host's package")
    a.auto.stop(); c.auto.stop()
    a.lock(); c.lock()
    m.biometrics()
    m.quick.saveLocked("member.example", "mm", "m3mber")
    m.auto.start()
    check(eventually { b.vaults.memberSaves().size == 1 } && b.vaults.unsyncedCount() == 1,
        "member: M's save reached locked B, kept as the member's (${b.vaults.memberSaves().size})")
    Thread.sleep(1_000)
    check(m.store.inboxCount == 1, "member: M keeps its own until an unlocked owner phone takes it (share_held)")
    m.auto.stop()
    b.biometrics()
    check(m.vaults.ownerKeys().any { it.contentEquals(b.key.publicKey) },
        "member: the package named the owner's phones' note keys, B's among them (${m.vaults.ownerKeys().map { k -> listOf(a, b, c).firstOrNull { it.key.publicKey.contentEquals(k) }?.name }})")
    val memberRows = b.quick.unsynced().changes.map { "${it.title}|${it.what}" }
    check(memberRows.contains("member.example|Added") && memberRows.none { it.startsWith("Saved on ") },
        "member: B's locked home lists the member's save by site, from the note M sealed to B's key: $memberRows")

    check(unlockBoth(a, c, "records") && eventually { a.vault!!.ready && c.vault!!.ready }, "member: A and C unlock, M away")
    a.auto.start(); c.auto.start()
    check(eventually { a.entries().any { it.host == "member.example" && it.password == "m3mber" } },
        "member: B handed the member's save to unlocked A, which took it in through the member checks")
    check(eventually { b.store.inboxCount == 0 }, "member: and B is done with it")
    val taken = a.entries().first { it.host == "member.example" }
    check(eventually { a.vault!!.sharedState().ids.contains(taken.id) }, "member: the new login is shared at once, as a member's Add is")
    m.auto.start()
    check(eventually { m.store.inboxCount == 0 && m.vaults.unsyncedCount() == 0 },
        "member: M meets an unlocked owner phone and lets its save go")

    // ---- a member's edit is news for a locked owner phone ----
    m.biometrics()
    val shared = m.quick.lookup("first.example").single()
    check(shared.password == "f1rst", "member: M has the shared login")
    b.auto.start()
    Thread.sleep(500)
    m.biometrics()
    m.quick.saveLocked("first.example", "x", "ch4nged")
    m.auto.stop(); m.auto.start()
    check(eventually { a.vault!!.contents.pending.any { it.host == "first.example" && it.password == "ch4nged" } },
        "member: M's edit waits on A as a pending save")
    check(eventually { b.vaults.news() >= 1 }, "member: and locked B's count of changes includes it (${b.vaults.news()})")

    // ---- every change is a use: Recent lists it, wherever it was made ----
    fun topRecent(d: Device) = d.vault?.contents?.recent?.firstOrNull()?.id
    val p = a.vault!!.contents.pending.first { it.host == "first.example" && it.password == "ch4nged" }
    Thread.sleep(1_100) // later than any open so far
    a.vault!!.resolve(p, SaveResolution.Update(updateTarget(p.matches)!!))
    check(eventually { topRecent(a) == x.id && topRecent(c) == x.id },
        "recent: the member's edit, once accepted, puts the login on top of Recent on every unlocked phone")
    Thread.sleep(1_100)
    b.biometrics()
    b.quick.saveLocked("third.example", "z", "l0cked-add")
    check(eventually { a.entries().any { it.host == "third.example" } }, "recent: B's locked Add reaches unlocked A")
    val z = a.entries().first { it.host == "third.example" }
    check(eventually { topRecent(a) == z.id && topRecent(c) == z.id }, "recent: and tops Recent there and on C, with nobody opening it")
    val template = a.entry(x.id)!!
    val at = nowSeconds() + 5
    a.vault!!.addAll((1..6).map { i ->
        template.copy(id = "import-$i-" + java.util.UUID.randomUUID(), host = "import$i.example", createdAt = at.toULong(), updatedAt = at.toULong())
    })
    check(eventually { a.entries().count { it.host.startsWith("import") } == 6 } && topRecent(a) == z.id,
        "recent: an import (entries made together) does not fill Recent")

    // ---- the membership keeps its owner's tailcat addresses ----
    val ms = m.vaults.membership()!!
    val withTc = Membership(ms.member, ms.from, ms.seq, ms.key, ms.roster, ms.mark, ms.owner, ms.version, mapOf(2 to "tc1example"))
    check(Membership.fromBytes(withTc.toBytes()).tcs == mapOf(2 to "tc1example"), "member: a membership keeps the owner's tailcat addresses")
    val stamped = Membership(ms.member, ms.from, ms.seq, ms.key, ms.roster, ms.mark, ms.owner, ms.version, mapOf(2 to "tc1example"), mapOf(2 to 500L))
    check(Membership.fromBytes(stamped.toBytes()).tcsAt == mapOf(2 to 500L), "member: and when each was first used (tcs_at)")

    // ---- address gossip: the newest address for each device wins (APP-PROTOCOL.md "Over tailcat") ----
    val known = mapOf(2 to "tcOld2", 3 to "tcOld3"); val knownAt = mapOf(2 to 100L, 3 to 100L)
    check(Tailcat.merge(known, knownAt, mapOf(2 to "tcNew2"), mapOf(2 to 200L)) { true } == (mapOf(2 to "tcNew2", 3 to "tcOld3") to mapOf(2 to 200L, 3 to 100L)),
        "tcs: a heard address stamped later replaces the known one")
    check(Tailcat.merge(known, knownAt, mapOf(2 to "tcStale2"), mapOf(2 to 50L)) { true } == null &&
        Tailcat.merge(known, knownAt, mapOf(2 to "tcSame2"), mapOf(2 to 100L)) { true } == null,
        "tcs: an older or equally old one never undoes it")
    check(Tailcat.merge(known, knownAt, mapOf(2 to "tcBare2", 1 to "tcBare1"), emptyMap()) { true } == (known + (1 to "tcBare1") to knownAt),
        "tcs: an unstamped one (an older app) only fills a gap")
    check(Tailcat.merge(known, knownAt, mapOf(1 to "tcMine"), mapOf(1 to 900L)) { it != 1 } == null, "tcs: an id not allowed (this device's own) is never kept")
    check(Tailcat.direct(known, knownAt, 2, "tcSelf2", 0)?.let { (t, at) -> t[2] == "tcSelf2" && at[2]!! > 100L } == true &&
        Tailcat.direct(known, knownAt, 2, "tcSelf2", 150L)?.second?.get(2) == 150L,
        "tcs: a device's own address is taken as sent, stamped with its tc_at (or now)")
    check(Tailcat.fields(mapOf(2 to "tcA"), mapOf(2 to 7L, 3 to 9L)) == mapOf("tcs" to mapOf("2" to "tcA"), "tcs_at" to mapOf("2" to 7L)) &&
        Tailcat.parseAt(mapOf("2" to 7L, "3" to 1.5, "4" to 9L, "1" to -1L)) == mapOf(2 to 7L),
        "tcs: tcs_at carries a whole positive number per device id, 1 to 3")
    listOf(a, b, c, m).forEach { it.auto.stop() }

    // ---- a locked phone carries each member's saves as that member's ----
    a.lock(); c.lock()
    /** M saves [site] while A and C are locked: locked B keeps it, and nobody else has it. */
    fun keptByB(site: String) {
        val before = b.vaults.memberSaves().size
        m.biometrics()
        m.quick.saveLocked(site, "mm", "c4rried")
        b.auto.start(); m.auto.start()
        check(eventually { b.vaults.memberSaves().size > before }, "carried: locked B keeps M's save for $site")
        m.auto.stop(); b.auto.stop()
        check(unlockBoth(a, c, "records") && eventually { a.vault!!.ready && c.vault!!.ready }, "carried: A and C unlock, M and B away")
    }
    keptByB("own-choice.example")
    check(a.vault!!.setOwnChoice(mId, true), "carried: M gets logins of its own choice")
    a.auto.start(); b.auto.start()
    check(eventually { a.entries().any { it.host == "own-choice.example" } && b.vaults.memberSaves().isEmpty() }, "carried: A takes M's save from B")
    val ownId = a.entries().first { it.host == "own-choice.example" }.id
    check(eventually { ownId in a.vault!!.sharedState(mId).ids } && ownId !in a.vault!!.sharedState().ids,
        "carried: the new login is shared with M alone, as when M brings it itself")
    a.auto.stop(); b.auto.stop()
    a.lock(); c.lock()
    keptByB("after-removal.example")
    check(a.vault!!.removeMember(mId), "carried: the owner removes M, and B has not heard")
    a.auto.start(); b.auto.start()
    check(eventually { b.vaults.memberSaves().isEmpty() }, "carried: B hands what it kept to A and lets it go")
    check(a.vault!!.contents.let { v -> (v.entries.map { it.host } + v.pending.map { it.host }).none { it == "after-removal.example" } },
        "carried: a removed member's save is not taken in")
    a.auto.stop(); b.auto.stop()

    // ---- records that come in the locked role while the vault is open join it, not the next unlock ----
    c.lock()
    val late = a.vault!!.add("late.example", "l", "l4te", "")
    val parts = a.vault!!.deltaPartsFor(c.vaults.heldSummary()!!)
    check(unlockBoth(c, b, "records") && eventually { c.vault!!.ready && b.vault!!.ready } && c.entry(late.id) == null,
        "late: C unlocks with B; neither has A's newest login")
    // As a session C opened while locked would hand them over, still open after the unlock.
    parts.forEach { c.vaults.takeRecords(it) }
    check(inboxRecords(c) > 0, "late: A's records reach C in the locked role, after its unlock read the inbox log")
    c.vault!!.add("nudge.example", "n", "nudg3", "")
    check(eventually { c.entry(late.id) != null && c.store.inboxLog == null },
        "late: they join the open vault at its next change, and the inbox log goes")
    check(eventually { b.entry(late.id) != null }, "late: and go on to the device C is linked with")
    listOf(a, b, c).forEach { it.lock() }
}
