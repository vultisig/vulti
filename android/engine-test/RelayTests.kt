import com.vulti.engine.*

/**
 * "Changes by way of a locked device" (docs/APP-PROTOCOL.md): locked C never
 * meets unlocked A. Locked B meets C, tells A what C last saw, and carries
 * A's list for C back to it, so C's locked home lists what changed.
 */
fun relayTest(net: LocalNet) {
    val hub = net.hub("Relay Mac")
    val a = Device("Relay A", net)
    val b = Device("Relay B", net)
    val c = Device("Relay C", net)
    val setUp = setupVault(hub, a, b, "relay")
    val (hH, hS, hN) = phoneAddDevice(a, b, c, "relay")
    check(setUp && hH == Outcome.AddedDevice(1) && hS is Outcome.Added && hN == Outcome.AddedHere(1),
        "relay: a vault on three phones ($hH / $hS / $hN)")
    listOf(a, b, c).forEach { it.lock() }
    c.store.inboxLog = byteArrayOf(1)
    check(c.vaults.newsShown() == 0, "relay: records with no list from an unlocked device show no line: every line opens a list (${c.vaults.newsShown()})")
    c.store.inboxLog = null
    check(unlockBoth(a, b, "relay") && eventually { a.vault!!.ready && b.vault!!.ready }, "relay: A and B unlock")
    b.lock()
    Thread.sleep(1_100) // a change in the second B and C last saved their vault counts as seen
    val z = a.vault!!.add("relayed.example", "z", "r3layed", "")

    // ---- B and C, both locked, meet: each learns what the other last saw ----
    b.auto.start(); c.auto.start()
    check(eventually { b.vaults.relayAsks(null).size == 1 && c.vaults.relayAsks(null).size == 1 },
        "relay: two locked phones tell each other what they last saw (${b.vaults.relayAsks(null).size} / ${c.vaults.relayAsks(null).size})")
    check(c.vaults.news() == 0 && c.vaults.newsNotes().isEmpty(), "relay: C knows of no change yet")
    c.auto.stop()
    Thread.sleep(300)

    // ---- B meets unlocked A, without C: A makes a list for C too ----
    a.auto.start()
    check(eventually { b.vaults.news() == 1 }, "relay: B is told of the login added on A (${b.vaults.news()})")
    check(eventually { b.vaults.relayLists(null).size == 1 }, "relay: and carries A's list for C (${b.vaults.relayLists(null).size})")
    val carried = b.vaults.relayLists(null).first()
    check(carried.to == Vaults.keyId(c.key.publicKey) && carried.news == 1 && carried.changes.size == 1,
        "relay: the list is for C's key: one change (${carried.news}, ${carried.changes.size} notes)")
    a.auto.stop()
    Thread.sleep(300)

    // ---- B meets C again, A away: C's locked home lists the change ----
    c.auto.start()
    check(eventually { c.vaults.news() == 1 && c.vaults.newsNotes().size == 1 } && c.vaults.newsShown() == 1,
        "relay: C, which never met A, has the count and the note (${c.vaults.news()}, ${c.vaults.newsNotes().size})")
    c.biometrics()
    val list = c.quick.news()
    check(list.changes.size == 1 && list.changes[0].kind == "add" && list.changes[0].username == "z",
        "relay: and lists the login added on A (${list.changes.map { "${it.site} ${it.what}" }})")
    // The Inbox opens both lists under one approval, and says who is connected.
    c.biometrics()
    val (arrived, waiting) = c.quick.inbox()
    check(arrived.changes.map { it.username } == listOf("z") && waiting.changes.isEmpty(),
        "relay: the Inbox lists what arrived and what waits under one approval (${arrived.changes.size}, ${waiting.changes.size})")
    check(throws<NotApprovedException> { c.quick.inbox() }, "relay: and needs a new approval the next time")
    check(eventually { Connections.now().any { it.name == "Relay B" && it.way == "local" } },
        "relay: the session between two locked phones shows as a connection, by name (${Connections.now()})")

    // ---- an older list never replaces a newer one; one for another `seen` is not taken ----
    val own = c.key.publicKey
    val seen = c.vaults.seenAndMine()!!.first
    check(!c.vaults.takeLists(listOf(carried.copy(at = carried.at - 5, news = 7)), own) && c.vaults.news() == 1,
        "relay: an older list does not replace what C has")
    check(!c.vaults.takeLists(listOf(carried.copy(at = carried.at + 5, seen = seen - 1, news = 7, ats = emptyList(), n = 0)), own) && c.vaults.news() == 1,
        "relay: nor one made for another time C saved its vault that does not say when each change was")
    check(carried.ats.size == 1 && carried.n == 1, "relay: the list says when each change was (${carried.ats.size}, ${carried.n})")
    check(c.vaults.takeLists(listOf(carried.copy(at = carried.at + 5, seen = seen - 1, news = 7)), own) && c.vaults.news() == 1 && c.vaults.newsNotes().size == 1,
        "relay: one made for an earlier time is counted by what C has not seen (${c.vaults.news()})")
    check(carried.counted(carried.ats[0]) == (0 to emptyList<String>()), "relay: and what C has seen since is left out")
    check(carried.counted(carried.seen - 1) == null, "relay: a list made for a later time than C has is not for it")
    val nothing = RelayList(carried.to, carried.seen - 60, carried.at, 0, emptyList())
    check(nothing.counted(carried.seen) == (0 to emptyList<String>()),
        "relay: a list that says nothing changed since an earlier time says so for now too")
    check(nothing.copy(news = 3).counted(carried.seen) == null, "relay: a count with no notes, for an earlier time, is not usable")
    check(!c.vaults.takeLists(listOf(carried.copy(at = nowSeconds() + 7200, news = 7)), own) && c.vaults.news() == 1,
        "relay: nor one dated hours ahead")
    // A list that says nothing changed is the unlocked device's word: records alone show no line.
    check(c.vaults.takeLists(listOf(carried.copy(at = carried.at + 6, news = 0, changes = emptyList(), ats = emptyList(), n = 0)), own),
        "relay: a list that says nothing changed is taken")
    c.store.inboxLog = byteArrayOf(1)
    check(c.vaults.newsShown() == 0, "relay: then records that are no change show no line (${c.vaults.newsShown()})")
    c.store.inboxLog = null

    // ---- C unlocks: its count and list go, and B drops the list it carried once C says so ----
    b.auto.stop(); c.auto.stop()
    Thread.sleep(300)
    check(unlockBoth(a, c, "relay") && eventually { c.vault!!.ready && c.entry(z.id) != null }, "relay: C unlocks and has the login")
    check(c.vaults.news() == 0 && c.vaults.newsNotes().isEmpty(), "relay: nothing is news on C after the unlock")
    // ---- every device locked: A made its list before it locked, and hands it over locked ----
    c.lock()
    Thread.sleep(1_100)
    a.vault!!.add("standing.example", "s", "st4nding", "")
    a.lock()
    check(a.vaults.relayLists(a.key.publicKey).any { it.to == Vaults.keyId(own) },
        "relay: A, locked, holds a list for C (${a.vaults.relayLists(a.key.publicKey).size})")
    a.auto.start(); c.auto.start()
    check(eventually { c.vaults.news() == 1 && c.vaults.newsNotes().size == 1 },
        "relay: with every device locked, C has the count and the note, less what it saw at its unlock (${c.vaults.news()}, ${c.vaults.newsNotes().size})")
    c.biometrics()
    val all = c.quick.news()
    check(all.changes.map { it.username } == listOf("s"), "relay: and one check on C lists it (${all.changes.map { it.username }})")
    b.auto.start()

    // ---- a login used on locked B: locked C lists it, with nothing unlocked ----
    b.biometrics()
    b.quick.ownName = { "Test phone" }
    b.quick.used("used.example", "u")
    b.quick.used("standing.example", "s")
    check(b.vaults.relayUses().count { it.to == Vaults.keyId(own) } == 2 && b.vaults.newsUses().isEmpty(),
        "relay: B, locked, seals each use to C's key (${b.vaults.relayUses().size})")
    check(eventually { c.vaults.newsUses().size == 2 }, "relay: locked C is told of them (${c.vaults.newsUses().size})")
    c.biometrics()
    val withUses = c.quick.news()
    check(withUses.used.map { it.username } == listOf("u") && withUses.used.first().what == "Used on Test phone" && withUses.changes.size == 1,
        "relay: and lists the one that is no change under Used, with the device (${withUses.used.map { it.what }})")
    check(c.vaults.relayUses().none { it.to == Vaults.keyId(own) }, "relay: it carries none that are for itself")
    val one = b.vaults.relayUses().first { it.to == Vaults.keyId(own) }
    check(!c.vaults.takeUses(listOf(one.copy(at = c.vaults.seenAndMine()!!.first, note = one.note + "A"),
        one.copy(at = nowSeconds() + 7200, note = one.note + "B")), own) && c.vaults.newsUses().size == 2,
        "relay: a use from before C last had the vault, or dated hours ahead, is not taken")

    // ---- a copy that could not be written is offered again at the next session ----
    c.store.failInbox = true
    b.biometrics()
    b.quick.saveLocked("retry.example", "r", "retry-pw")
    Thread.sleep(3_000)
    check(c.vaults.unsyncedCount() == 0, "relay: C's storage refuses the copy of B's locked save (${c.vaults.unsyncedCount()})")
    c.store.failInbox = false
    check(eventually(90_000) { c.vaults.unsyncedCount() == 1 },
        "relay: that session ended, and the next one offers the copy again (${c.vaults.unsyncedCount()})")
    listOf(a, b, c).forEach { it.auto.stop() }
    Thread.sleep(300)
    // The copy C holds shows there as unsynced: it is among C's own, so no device counts it for C again.
    val holding = c.vaults.ownAsk(own)!!
    // Its record's two ids and, as B said, the login's own (from its site and username).
    check(holding.mine.size == 3, "relay: the copy C holds is among the saves it says are its own (${holding.mine.size})")

    // ---- an inbox log that cannot be read goes at the unlock, and does not stop it ----
    c.store.inboxLog = byteArrayOf(1, 2, 3)
    check(unlockBoth(a, c, "relay") && eventually { c.vault!!.ready } && c.store.inboxLog == null,
        "relay: C unlocks with an inbox log that cannot be read, and it is gone")
    check(eventually { c.entries().any { it.host == "retry.example" } }, "relay: and the copy C carried is in the vault")
    // A has it a moment after C: wait for it there too, not only on C.
    check(eventually { a.vault!!.contents.entries.any { it.host == "retry.example" } }, "relay: and in A's vault, over the link")
    val retried = a.vault!!.contents.entries.first { it.host == "retry.example" }
    check(!holding.isNew(retried, holding.mine.toSet()) && RelayAsk(own, holding.seen, emptyList()).isNew(retried, emptySet()),
        "relay: once it is in the vault it is no change from another device for C, which showed it as unsynced")
    c.lock(); a.lock()

    // ---- a change made before B last saved its vault, which B never had, is news to B ----
    check(unlockBoth(a, b, "relay") && eventually { a.vault!!.ready && b.vault!!.ready }, "relay: A and B unlock again")
    b.lock()
    val late = a.vault!!.add("late.example", "l", "l4te", "")
    Thread.sleep(1_100)
    // B opens its vault again with C, which never had the change either, and saves it.
    check(unlockBoth(c, b, "relay") && eventually { b.vault!!.ready }, "relay: B unlocks with C, A's change not there")
    b.vault!!.add("after.example", "m", "aft3r", "")
    check(b.entry(late.id) == null, "relay: B does not have A's change")
    val said = b.vaults.ownAsk(b.key.publicKey)!!
    check(said.seen > late.updatedAt.toLong() && said.from in 1..said.seen && said.have.isNotEmpty(),
        "relay: B saved its vault after the change was made, and says what it has (${said.have.size} since ${said.from})")
    check(said.isNew(late, emptySet()) && !RelayAsk(b.key.publicKey, said.seen, emptyList()).isNew(late, emptySet()),
        "relay: the change is new to B by what it has, though not by when it was made")
    b.lock(); c.lock()
    a.auto.start(); b.auto.start()
    check(eventually { b.vaults.news() == 1 && b.vaults.newsNotes().size == 1 },
        "relay: B is told of the change it never had, made before it last saved its vault (${b.vaults.news()}, ${b.vaults.newsNotes().size})")
    b.biometrics()
    val lateList = b.quick.news()
    check(lateList.changes.map { it.username } == listOf("l"), "relay: and lists it (${lateList.changes.map { it.username }})")
    listOf(a, b).forEach { it.auto.stop() }
    Thread.sleep(300)
    // ---- a used login says which device used it last ----
    val uc = a.vault!!.contents
    val ue = uc.entries.first { !it.deleted && it.retiredAt == 0uL && it.host == "late.example" }
    val ut = nowSeconds().toULong()
    val usedOn = uc.copy(lastUsed = listOf(uniffi.vulti_ffi.RecentUse(ue.id, ut)),
        usage = listOf(uniffi.vulti_ffi.UsageRecord(1u, """{"v":1,"since":1,"u":{"${ue.id}":[${ut - 50u},1,1]}}"""),
            uniffi.vulti_ffi.UsageRecord(2u, """{"v":1,"since":1,"u":{"${ue.id}":[$ut,1,1]}}""")),
        devices = listOf(uniffi.vulti_ffi.DeviceSeen(1u, "One", 0u), uniffi.vulti_ffi.DeviceSeen(2u, "Two", 0u)))
    check(newsUsed(usedOn, 0, emptySet()).map { it.by } == listOf("Two"),
        "activity: a used login names the device that used it last (${newsUsed(usedOn, 0, emptySet()).map { it.by }})")
    check(newsUsed(usedOn, 0, emptySet(), notBy = 2u).isEmpty() && newsUsed(usedOn, 0, emptySet(), notBy = 1u).size == 1
        && newsUsed(usedOn, 0, setOf(ue.id)).isEmpty(), "activity: without a device's own uses, and without what is skipped")
    check(newsUsed(usedOn.copy(usage = emptyList()), 0, emptySet(), notBy = 1u).map { it.by } == listOf(""),
        "activity: with no history of it, the use is listed and names no device")
    a.lock()
    // Too many to say: the newest, back to the oldest of them, and nothing older is claimed.
    check(NewsTag.isTag(said.have.first()) && !NewsTag.isTag("xyz") && RelayAsk(own, 10, emptyList(), listOf("0011aabb"), 11).from == 0L,
        "relay: a tag is eight hex characters, and what a device had never reaches past when it last saved")
}
