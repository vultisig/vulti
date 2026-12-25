// The previous key share (kept after a key change until every device confirmed
// the new one), the unlock that falls back to it, and a device left behind
// rejoining through Add device with its data kept.
import com.vulti.engine.*
import uniffi.vulti_ffi.*

private fun epochOf(share: ByteArray) = KeyShare.fromBytes(share).epoch()

/** The previous share's pending set in [d]'s vault slot and in its decoy slot; null: no previous share there. */
private fun pendingOf(d: Device, name: String = "main"): List<Set<Int>?> =
    listOf(d.stored(name)!!, d.decoyStored()!!).map { it.prev?.pending }

/** The previous shares' epochs in the vault slot and the decoy slot. */
private fun prevEpochs(d: Device, name: String = "main"): List<UInt?> =
    listOf(d.stored(name)!!, d.decoyStored()!!).map { st -> st.prev?.let { epochOf(it.share) } }

/** Earlier stored states put back: the vault slot's and the decoy slot's. */
private fun putBack(d: Device, real: VaultState, decoy: VaultState, name: String = "main") {
    d.biometrics()
    val at = d.vaults.locate(name)
    // As files put back from before: a slot never saves an older share over the one it holds.
    d.store.deleteSlot(at.slot.tag); d.store.deleteSlot(at.decoy!!.tag)
    at.slot.save(real); at.decoy!!.save(decoy)
    at.close()
}

/** Both slots hold exactly what they held: [real] and [decoy] as read before. */
private fun unchanged(d: Device, real: VaultState, decoy: VaultState, name: String = "main") =
    d.stored(name)!!.toBlob().contentEquals(real.toBlob()) && d.decoyStored()!!.toBlob().contentEquals(decoy.toBlob())

/** The log [after] holds every record [before] held (a run that ends with the vault open writes its log again, never less). */
private fun holdsAll(vault: ByteArray, after: ByteArray, before: ByteArray): Boolean {
    // Everything [before] would send a device with [after] changes nothing there.
    val log = VaultLog.fromBytes(after)
    val had = log.summary()
    val v = Vault.fromBytes(vault)
    for (part in VaultLog.fromBytes(before).deltaPartsFor(had, 1_000_000uL)) log.apply(v, part)
    return log.summary().contentEquals(had)
}

/**
 * As [unchanged], after a run that ended with the vault open ("Ending unlocked"): opening wrote
 * the log again, with all it held; everything else in both slots is exactly what it was.
 */
private fun unchangedButOpened(d: Device, real: VaultState, decoy: VaultState, name: String = "main"): Boolean {
    val r = d.stored(name)!!; val dc = d.decoyStored()!!
    return holdsAll(real.vault, r.log, real.log) && holdsAll(decoy.vault, dc.log, decoy.log) &&
        r.with(log = real.log).toBlob().contentEquals(real.toBlob()) && dc.with(log = decoy.log).toBlob().contentEquals(decoy.toBlob())
}

/** The device that did not confirm, as an export's host names it; null: none, or no key was made. */
private fun unconfirmedOf(o: Outcome): String? = when (o) {
    is Outcome.EmergencyKeyMade -> o.unconfirmed
    is Outcome.EmergencyPictureMade -> o.unconfirmed
    else -> null
}

/**
 * Add device on [host] as [phoneAddDevice], for a new device that may refuse before it
 * connects: the host, still waiting for it then, is cancelled.
 */
private fun addDeviceRefused(host: Device, survivor: Device, newDevice: Device, vaultName: String): Triple<Outcome, Outcome, Outcome> {
    host.addQrs.clear()
    val outH = host.addDevice(vaultName)
    val outS = survivor.scan(host.addQrs.next().second)
    val n = newDevice.scan(host.addQrs.next().second).next()
    var h = outH.poll(2, java.util.concurrent.TimeUnit.SECONDS)
    if (h == null) { host.engine.cancel(); h = outH.next() }
    // What a run opened at its end is locked again, as [phoneAddDevice] does.
    val (hs, ss, ns) = settle(listOf(h!!, outS.next(), n))
    return Triple(hs, ss, ns)
}

/** The previous share forgotten, as if every device had confirmed. */
private fun forgetPrev(d: Device, name: String = "main") {
    d.biometrics()
    val at = d.vaults.locate(name)
    d.vaults.dropPrev(at)
    at.close()
}

/**
 * [host] hosts an unlock and [guest] scans. Both open the vault and see [id]: the
 * names each says is behind (null: an unlock at the current key), then both
 * lock. Null when the unlock failed (the outcomes are printed).
 */
private fun unlockPair(host: Device, guest: Device, id: String, name: String = "main"): Pair<String?, String?>? {
    val (h, g) = hostAndJoin(host, guest, name)
    val hu = h as? Outcome.Unlocked
    val gu = g as? Outcome.Unlocked
    if (hu == null || gu == null) {
        println("      unlock ${host.name} / ${guest.name}: $h / $g")
        hu?.let { it.link.bye(); it.vault.lock() }; gu?.let { it.link.bye(); it.vault.lock() }
        return null
    }
    host.adopt(h); guest.adopt(g)
    val ok = eventually { host.entry(id) != null && guest.entry(id) != null }
    host.lock(); guest.lock()
    if (!ok) { println("      unlock ${host.name} / ${guest.name}: the login is missing"); return null }
    return hu.behind to gu.behind
}

fun prevShareTest(net: LocalNet) {
    // ---- three phones with one vault ----
    val hub = net.hub("Prev Mac")
    // The first hosts the exports: its wait for `saved` is short, for the guest that stays silent.
    val savedMs = 2_000L
    val a = Device("Prev A", net, config = EngineConfig(helloTimeoutMs = 5_000, pingMs = 300, deadMs = 5_000,
        bindAddress = java.net.InetAddress.getLoopbackAddress(), autoYieldMs = 300, autoRetryMs = 500, tailcat = false, savedTimeoutMs = savedMs))
    val b = Device("Prev B", net)
    val c = Device("Prev C", net)
    val setUp = setupVault(hub, a, b, "main")
    val (hR, sR, nR) = phoneAddDevice(a, b, c, "main")
    check(setUp && hR == Outcome.AddedDevice(1) && nR == Outcome.AddedHere(1), "previous share: a vault on three phones ($hR $sR $nR)")
    val idA = a.stored("main")!!.deviceId; val idB = b.stored("main")!!.deviceId; val idC = c.stored("main")!!.deviceId
    check(listOf(a, b, c).all { pendingOf(it) == listOf(null, null) },
        "add device: once the other device confirmed, nobody keeps a previous share (host, survivor, new device)")
    check(unlockBoth(a, b), "previous share: two phones unlock")
    val kept = a.vault!!.add("prev.example", "pv", "s3cret", "")
    check(eventually { b.entry(kept.id) != null }, "previous share: the login reaches the second phone")
    a.lock(); b.lock()
    check(unlockPair(a, c, kept.id) == (null to null), "previous share: and the third")
    val pass = "correct horse battery"
    val e0 = epochsOf(a).first()

    // ---- a clean export: nobody keeps the old share ----
    val clean = phoneExport(a, listOf(b, c), "main", pass)
    check(clean[0] is Outcome.EmergencyKeyMade && listOf(a, b, c).all { epochsOf(it) == listOf(e0 + 1u, e0 + 1u) && pendingOf(it) == listOf(null, null) },
        "clean export: every device moved on and none keeps a previous share (host after both saved, guests after done) ($clean)")

    // ---- an export whose commit never took on one guest: it stays a key change behind ----
    val oldA = a.stored("main")!!.share
    c.store.beforeSlotWrite = { throw IllegalStateException("disk full") }
    // A copy of the host's slots read before the key change (an open vault would hold one).
    a.biometrics()
    val before = a.vaults.locate("main")
    val cut = phoneExport(a, listOf(b, c), "main", pass)
    c.store.beforeSlotWrite = null
    check(cut[0] is Outcome.EmergencyKeyMade && unconfirmedOf(cut[0]) == c.name && cut[2] is Outcome.Failed,
        "cut export: the host still gets the key, with the device that did not confirm ($cut ${unconfirmedOf(cut[0])})")
    check((cut[1] as? Outcome.EmergencyKeyMade)?.let { it.qr == (cut[0] as? Outcome.EmergencyKeyMade)?.qr && it.unconfirmed == null } == true,
        "cut export: the guest that saved gets the key in `done` all the same (${cut[1]})")
    check(notConfirmed("Pixel", picture = false) == "Pixel did not confirm the new code. Bring it back with Add device" &&
        notConfirmed("Pixel", picture = true) == "Pixel did not confirm the new key. Bring it back with Add device" &&
        outOfStep("Pixel") == "Pixel and this device are out of step: one missed the last key change. Unlock with another of your devices, then bring the one left out back with Add device",
        "wording: the line under a key one device did not confirm, and the out-of-step line")
    check(epochsOf(a) == listOf(e0 + 2u, e0 + 2u) && epochsOf(b) == listOf(e0 + 2u, e0 + 2u) && epochsOf(c) == listOf(e0 + 1u, e0 + 1u),
        "cut export: the host and the guest that saved hold the new key, the other the old one")
    check(pendingOf(a) == listOf(setOf(idC), setOf(idC)) && pendingOf(b) == listOf(setOf(idA, idC), setOf(idA, idC)) && pendingOf(c) == listOf(null, null) &&
        prevEpochs(a) == listOf(e0 + 1u, e0 + 1u) && prevEpochs(b) == listOf(e0 + 1u, e0 + 1u) && a.stored("main")!!.prev!!.share.contentEquals(oldA),
        "cut export: the host keeps its old share for the guest that did not confirm; the guest that saved, told that not all did (\"all\": false), for both others; in both slots (${pendingOf(a)} ${pendingOf(b)} ${pendingOf(c)})")
    run {
        val shareNow = a.stored("main")!!.share
        // What a key change writes with the share, set in the slot since the copy was read: the
        // "key not checked" flag (a two-device export sets it), a name, an address.
        a.biometrics()
        a.vaults.locate("main").let { now ->
            val st = now.slot.state!!
            now.slot.save(st.with(keyUnchecked = e0 + 2u, names = st.names + (idB to "B, as the key change wrote it"),
                addrs = st.addrs + (idB to listOf("100.64.0.9")), tcs = st.tcs + (idB to "tc-now")))
            now.close()
        }
        val held = a.stored("main")!!
        // The copy's own name for that device, from before; then its log.
        before.slot.setName(idB, "B, from before")
        val afterName = a.stored("main")!!
        val log = before.slot.state!!.log
        before.slot.saveLog(log); before.decoy!!.saveLog(before.decoy!!.state!!.log)
        val st = a.stored("main")!!
        check(epochsOf(a) == listOf(e0 + 2u, e0 + 2u) && st.share.contentEquals(shareNow) && prevEpochs(a) == listOf(e0 + 1u, e0 + 1u) &&
            pendingOf(a) == listOf(setOf(idC), setOf(idC)) && before.slot.state!!.share.contentEquals(shareNow),
            "stale copy: a slot read before the key change saves its log, and the share, roster and previous share stay the slot's (${epochsOf(a)} ${pendingOf(a)})")
        check(held.keyNotChecked() && afterName.keyNotChecked() && st.keyNotChecked() && st.keyUnchecked == e0 + 2u &&
            afterName.names == held.names && st.names[idB] == "B, as the key change wrote it" &&
            st.addrs == held.addrs && st.tcs == held.tcs && st.tcs[idB] == "tc-now",
            "stale copy: it does not drop the \"key not checked\" flag set since, or write its names and addresses over the slot's (${st.keyUnchecked} ${st.names[idB]})")
        // Once it has saved, the copy holds the slot's key: a name it learns now is written.
        before.slot.setName(idB, "B, renamed")
        check(a.stored("main")!!.names[idB] == "B, renamed" && a.stored("main")!!.keyNotChecked(),
            "stale copy: after that save it is no longer a copy from before, and saves a name as ever")
        // The flag was this check's own: a three-device vault has none.
        before.slot.save(before.slot.state!!.with(keyUnchecked = null))
        check(a.stored("main")!!.keyUnchecked == null, "stale copy: (the flag cleared again)")
        before.close()
    }
    run {
        // The slot's format: "prev": {"share": base64 as "share", "pending": [ids]}, v still 1; absent with none.
        val st = a.stored("main")!!
        val j = Json.parseObject(String(st.toBlob(), Charsets.UTF_8))
        val p = j["prev"] as? Map<*, *>
        check((j["v"] as Number).toInt() == 1 && p?.keys == setOf("share", "pending") && p["share"] == B64.encode(oldA) &&
            (p["pending"] as List<*>).map { (it as Number).toInt() } == listOf(idC) &&
            !Json.parseObject(String(c.stored("main")!!.toBlob(), Charsets.UTF_8)).containsKey("prev"),
            "slot: the previous share is \"prev\": {\"share\", \"pending\"} in a v 1 blob, and absent when there is none")
        val back = VaultState.fromBlob(st.toBlob()).with(names = st.names + (idB to "renamed")).withRecent(mapOf("x" to 1L))
        check(back.prev?.share?.contentEquals(oldA) == true && back.prev?.pending == setOf(idC), "slot: it is read back and carried through every copy")
    }
    // Every pair still unlocks, in both roles; the one behind is named, and nothing is confirmed by such an unlock.
    check(unlockPair(a, c, kept.id) == (c.name to null), "cut export: the host unlocks the device left behind with its previous share (host ahead)")
    check(unlockPair(c, a, kept.id) == (null to c.name), "cut export: and scanning its code (guest ahead, from the request's epoch)")
    check(unlockPair(b, c, kept.id) == (c.name to null) && unlockPair(c, b, kept.id) == (null to c.name),
        "cut export: the guest that saved unlocks with the device left behind, in both roles")
    check(pendingOf(a) == listOf(setOf(idC), setOf(idC)) && pendingOf(b) == listOf(setOf(idA, idC), setOf(idA, idC)),
        "cut export: an unlock with the previous share confirms nobody (${pendingOf(a)} ${pendingOf(b)})")
    check(unlockPair(a, b, kept.id) == (null to null) && pendingOf(a) == listOf(setOf(idC), setOf(idC)) && pendingOf(b) == listOf(setOf(idC), setOf(idC)),
        "cut export: the two on the new key unlock with it, which confirms each to the other; the share stays for the third (${pendingOf(b)})")
    // The open vault's code shown again: the same fallback.
    run {
        check(unlockBoth(a, b), "link again, behind: two phones open")
        b.lock()
        check(eventually { a.link?.linked != true }, "link again, behind: one locks")
        a.qrs.clear()
        val h = a.async { it.hostLink(a.vault!!) }
        val g = c.scan(a.qrs.next())
        val ho = h.next(); val go = g.next()
        check((ho as? Outcome.Linked)?.behind == c.name && go is Outcome.Unlocked && go.behind == null && pendingOf(a) == listOf(setOf(idC), setOf(idC)),
            "link again, behind: the open vault's code opens the device left behind, with the previous share ($ho / $go)")
        (ho as? Outcome.Linked)?.link?.bye(); (go as? Outcome.Unlocked)?.let { it.link.bye(); it.vault.lock() }
        a.lock()
    }

    // ---- rejoin: the others no longer hold the old share, so the device left behind opens with nobody ----
    forgetPrev(a); forgetPrev(b)
    val stale = hostAndJoin(a, c)
    val stale2 = hostAndJoin(c, b)
    check(stale.first == Outcome.Failed(outOfStep(c.name)) && stale.second == Outcome.Failed(outOfStep(a.name)) &&
        stale2.first == Outcome.Failed(outOfStep(b.name)) && stale2.second == Outcome.Failed(outOfStep(c.name)),
        "left behind: with no previous share anywhere the device is out of step with both others ($stale / $stale2)")
    // A device that holds a vault takes a share only from a device in the roster it has stored:
    // one that holds another vault under this name, and one whose decoy vault the name finds,
    // refuse any other host before any connection, with "Already set up", and nothing changes.
    val hub2 = net.hub("Prev Mac 2")
    val d = Device("Prev D", net)
    val d2 = Device("Prev D2", net)
    check(setupVault(hub2, d, d2, "main"), "rejoin: another vault of the same name on two other phones")
    val dBefore = d.stored("main")!! to d.decoyStored()!!
    val cBefore = c.stored("main")!!
    val cDecoyBefore = c.decoyStored()!!
    val other = addDeviceRefused(a, b, d, "main")
    check(other.third == Outcome.Failed("Already set up") && other.first !is Outcome.AddedDevice && other.second !is Outcome.Added &&
        epochsOf(a) == listOf(e0 + 2u, e0 + 2u) && epochsOf(b) == listOf(e0 + 2u, e0 + 2u) && unchanged(d, dBefore.first, dBefore.second),
        "rejoin: a device holding a different vault under that name refuses a host that is not in its roster, and nothing is saved anywhere ($other)")
    val stranger = addDeviceRefused(d, d2, c, "main")
    check(stranger.third == Outcome.Failed("Already set up") && unchanged(c, cBefore, cDecoyBefore) && unchanged(d, dBefore.first, dBefore.second),
        "rejoin: a host that is not in the stored roster is refused though the name is the vault's, the slot unchanged ($stranger)")
    run {
        // The name in the code finds the decoy vault on the scanning device: the same pin (the decoy slot's copy of the roster).
        val h2 = Device("Prev H", net); val s2 = Device("Prev S", net)
        val hub3 = net.hub("Prev Mac 3")
        check(setupVault(hub3, h2, s2, "elsewhere"), "rejoin: a vault under another name")
        val viaDecoy = addDeviceRefused(h2, s2, c, "elsewhere")
        check(viaDecoy.third == other.third && viaDecoy.third == stranger.third && unchanged(c, cBefore, cDecoyBefore) && c.stored("elsewhere") == null,
            "rejoin: a code whose name finds the decoy vault is refused at the same step with the same words ($viaDecoy)")
    }
    run {
        // A host that is in the stored roster passes the pin. The decoy vault and a different vault
        // then both run to step 7 and end there the same way, on all three devices, nothing saved.
        val aBefore = a.stored("main")!! to a.decoyStored()!!
        val bBefore = b.stored("main")!! to b.decoyStored()!!
        val viaDecoy = phoneAddDevice(a, b, c, "not the name")
        check(viaDecoy.third == Outcome.Failed("Already set up") && unchanged(c, cBefore, cDecoyBefore) &&
            unchanged(a, aBefore.first, aBefore.second) && unchanged(b, bBefore.first, bBefore.second),
            "rejoin, decoy: its roster's devices host from their decoy vaults; the run ends at step 7 with \"Already set up\", nothing saved ($viaDecoy)")
        // Another vault whose stored roster names the two hosts (made up here: no run leaves one so).
        val st = dBefore.first
        val keys = listOf(aBefore.first.roster.getValue(idA), aBefore.first.roster.getValue(idB)).iterator()
        val made = st.reshared(st.share, st.roster.mapValues { (id, k) -> if (id == st.deviceId) k else keys.next() })
        putBack(d, made, dBefore.second)
        val madeDecoy = d.decoyStored()!!
        val different = phoneAddDevice(a, b, d, "main")
        check(different == viaDecoy && unchanged(d, made, madeDecoy) && unchanged(a, aBefore.first, aBefore.second) && unchanged(b, bBefore.first, bBefore.second),
            "rejoin, a different vault: the same end at the same step, in the same words on all three devices, nothing saved ($different)")
        putBack(d, dBefore.first, dBefore.second)
    }
    // The real thing: the other two host Add device, the device left behind scans the second code.
    val (jH, jS, jN) = phoneAddDevice(a, b, c, "main")
    val cAfter = c.stored("main")!!
    check(jH == Outcome.AddedDevice(idC) && jS is Outcome.Added && jN == Outcome.AddedHere(idC), "rejoin: Add device hosted by the other two takes the device back ($jH $jS $jN)")
    check(cAfter.deviceId == idC && sameRoster(cAfter.roster, cBefore.roster) && cAfter.vault.contentEquals(cBefore.vault) &&
        holdsAll(cBefore.vault, cAfter.log, cBefore.log) && !holdsAll(cBefore.vault, VaultLog().toBytes(), cBefore.log) &&
        cAfter.recent == cBefore.recent && cAfter.names == cBefore.names &&
        VaultLog.fromBytes(cAfter.log).toBytes().size > VaultLog().toBytes().size,
        "rejoin: the device keeps its id, its records and its log (opened at the end, with all it held); only the share changed")
    check(listOf(a, b, c).all { epochsOf(it) == listOf(e0 + 3u, e0 + 3u) && pendingOf(it) == listOf(null, null) },
        "rejoin: all three hold the new key, in both slots, and nobody a previous share (${listOf(a, b, c).map { epochsOf(it) }})")
    check(unlockPair(c, a, kept.id) == (null to null) && unlockPair(b, c, kept.id) == (null to null) && unlockPair(a, b, kept.id) == (null to null),
        "rejoin: the device unlocks with each of the others again")

    // ---- an export every device saved but whose end never came: all keep the old share until unlocks confirm ----
    fun cutAfterSaving(): List<Outcome> {
        var writes = 0
        // The second write is the decoy slot's: both are saved, then the device fails before it says so.
        c.store.afterSlotWrite = { if (++writes == 2) throw IllegalStateException("stopped") }
        return phoneExport(a, listOf(b, c), "main", pass).also { c.store.afterSlotWrite = null }
    }
    val late = cutAfterSaving()
    check(late[0] is Outcome.EmergencyKeyMade && unconfirmedOf(late[0]) == c.name && late[1] is Outcome.EmergencyKeyMade &&
        listOf(a, b, c).all { epochsOf(it) == listOf(e0 + 4u, e0 + 4u) } &&
        pendingOf(a) == listOf(setOf(idC), setOf(idC)) && pendingOf(b) == listOf(setOf(idA, idC), setOf(idA, idC)) &&
        pendingOf(c) == listOf(setOf(idA, idB), setOf(idA, idB)),
        "unconfirmed export: all three saved; each keeps its old share for those it has no word from ($late ${pendingOf(a)} ${pendingOf(b)} ${pendingOf(c)})")
    run {
        // An export from the decoy vault makes no share: the copy of the previous share in the decoy slot stays as it is.
        val before = listOf(a, b, c).map { it.stored("main")!! to it.decoyStored()!! }
        val decoy = phoneExport(a, listOf(b, c), "not the name", pass)
        check(decoy.all { it is Outcome.EmergencyKeyMade } && unconfirmedOf(decoy[0]) == null &&
            listOf(a, b, c).zip(before).all { (dev, st) -> unchangedButOpened(dev, st.first, st.second) } &&
            pendingOf(a) == listOf(setOf(idC), setOf(idC)) && pendingOf(b) == listOf(setOf(idA, idC), setOf(idA, idC)) && pendingOf(c) == listOf(setOf(idA, idB), setOf(idA, idB)),
            "decoy export: nobody is confirmed by it, and no slot changes but the log of a vault opened at the end ($decoy ${pendingOf(a)} ${pendingOf(b)} ${pendingOf(c)})")
    }
    check(unlockPair(a, b, kept.id) == (null to null) && pendingOf(a) == listOf(setOf(idC), setOf(idC)) && pendingOf(b) == listOf(setOf(idC), setOf(idC)),
        "unconfirmed export: an unlock at the new key confirms the peer; the old share stays while another is pending")
    check(unlockPair(c, a, kept.id) == (null to null) && pendingOf(a) == listOf(null, null) && pendingOf(c) == listOf(setOf(idB), setOf(idB)),
        "unconfirmed export: the host's goes once its last pending device unlocked with it (${pendingOf(a)} ${pendingOf(c)})")
    check(unlockPair(b, c, kept.id) == (null to null) && listOf(a, b, c).all { pendingOf(it) == listOf(null, null) },
        "unconfirmed export: after unlocks with every pending device no previous share is left anywhere")

    // ---- the host stopped right after the commit, before it saved (its earlier state put back): it is the one behind ----
    val aEarlier = a.stored("main")!! to a.decoyStored()!!
    val late2 = cutAfterSaving()
    check(unconfirmedOf(late2[0]) == c.name && listOf(a, b, c).all { epochsOf(it) == listOf(e0 + 5u, e0 + 5u) }, "host cut: another export all three saved ($late2)")
    // a as it was before this export: the key from before, and no previous share.
    putBack(a, aEarlier.first, aEarlier.second)
    check(epochsOf(a) == listOf(e0 + 4u, e0 + 4u) && pendingOf(a) == listOf(null, null) && epochsOf(b) == listOf(e0 + 5u, e0 + 5u) && epochsOf(c) == listOf(e0 + 5u, e0 + 5u),
        "host cut: the host is on the old key with no previous share, the guests on the new one")
    check(unlockPair(a, b, kept.id) == (null to a.name) && unlockPair(b, a, kept.id) == (a.name to null) &&
        unlockPair(a, c, kept.id) == (null to a.name) && unlockPair(c, a, kept.id) == (a.name to null),
        "host cut: the host unlocks with each guest, in both roles, by their previous shares")
    check(unlockPair(b, c, kept.id) == (null to null) && pendingOf(b) == listOf(setOf(idA), setOf(idA)) && pendingOf(c) == listOf(setOf(idA), setOf(idA)),
        "host cut: the guests unlock at the new key and keep the old share for the host only (${pendingOf(b)} ${pendingOf(c)})")
    // The decoy vault's unlock falls back the same way (its slot holds the copy).
    run {
        val (h, g) = hostAndJoin(a, b, "not the name")
        check(h is Outcome.Unlocked && g is Outcome.Unlocked && g.behind == a.name && h.vault.isDecoy && g.vault.isDecoy,
            "host cut: the decoy vault opens between them the same way ($h / $g)")
        (h as? Outcome.Unlocked)?.let { it.link.bye(); it.vault.lock() }; (g as? Outcome.Unlocked)?.let { it.link.bye(); it.vault.lock() }
    }
    // A new key change replaces the previous share: only ever the one before the current share.
    run {
        val st = b.stored("main")!!
        val next = st.reshared(st.share, st.roster, pending = setOf(idC, idB))
        check(next.prev!!.share.contentEquals(st.share) && next.prev!!.pending == setOf(idC) && st.reshared(st.share, st.roster).prev == null,
            "reshared: the share it replaces becomes the previous one (never this device pending), and with nobody pending none is kept")
    }

    // ---- the host left behind comes back through Add device on the other two ----
    val (bH, bS, bN) = phoneAddDevice(b, c, a, "main")
    val e1 = e0 + 6u
    check(bH == Outcome.AddedDevice(idA) && bS is Outcome.Added && bN == Outcome.AddedHere(idA) &&
        listOf(a, b, c).all { epochsOf(it) == listOf(e1, e1) && pendingOf(it) == listOf(null, null) },
        "rejoin: the host left behind is taken back by the other two; a new key, and nobody keeps a previous share ($bH $bS $bN)")

    // ---- Add device whose survivor never confirms: the host and the new device have saved ----
    b.store.beforeSlotWrite = { throw IllegalStateException("disk full") }
    val (nH, nS, nN) = phoneAddDevice(a, b, c, "main")
    b.store.beforeSlotWrite = null
    check(nH == Outcome.Failed(survivorNotConfirmed(b.name)) && nS is Outcome.Failed && nN == Outcome.AddedHere(idC),
        "add device, survivor silent: the host names it; the new device, which saved, is told the run is done ($nH $nS $nN)")
    check(epochsOf(a) == listOf(e1 + 1u, e1 + 1u) && epochsOf(c) == listOf(e1 + 1u, e1 + 1u) && epochsOf(b) == listOf(e1, e1) &&
        prevEpochs(a) == listOf(e1, e1) && pendingOf(a) == listOf(setOf(idB), setOf(idB)) && pendingOf(c) == listOf(null, null) && pendingOf(b) == listOf(null, null),
        "add device, survivor silent: the host keeps its previous share for the survivor, in both slots (${pendingOf(a)} ${prevEpochs(a)})")
    check(unlockPair(a, b, kept.id) == (b.name to null) && unlockPair(b, a, kept.id) == (null to b.name) && pendingOf(a) == listOf(setOf(idB), setOf(idB)),
        "add device, survivor silent: the host still unlocks with the survivor, in both roles, by its previous share")
    check(unlockPair(a, c, kept.id) == (null to null) && pendingOf(a) == listOf(setOf(idB), setOf(idB)),
        "add device, survivor silent: and with the new device at the new key")
    val (rH, rS, rN) = phoneAddDevice(a, c, b, "main")
    val e2 = e1 + 2u
    check(rH == Outcome.AddedDevice(idB) && rS is Outcome.Added && rN == Outcome.AddedHere(idB) &&
        listOf(a, b, c).all { epochsOf(it) == listOf(e2, e2) && pendingOf(it) == listOf(null, null) },
        "add device, survivor silent: the survivor comes back with Add device ($rH $rS $rN)")

    // ---- rejoin: never a share of a key change this device already has (or an older one) ----
    run {
        val older = listOf(a, b).map { it.stored("main")!! to it.decoyStored()!! }
        val moved = phoneExport(a, listOf(b, c), "main", pass)
        check(moved[0] is Outcome.EmergencyKeyMade && unconfirmedOf(moved[0]) == null && listOf(a, b, c).all { epochsOf(it) == listOf(e2 + 1u, e2 + 1u) && pendingOf(it) == listOf(null, null) },
            "rejoin, epoch: a clean export first ($moved)")
        val newer = listOf(a, b).map { it.stored("main")!! to it.decoyStored()!! }
        val cNow = c.stored("main")!! to c.decoyStored()!!
        // The two hosts as they were before that export: the share they deal is of the key change the device holds.
        putBack(a, older[0].first, older[0].second); putBack(b, older[1].first, older[1].second)
        val same = phoneAddDevice(a, b, c, "main")
        check(same.third == Outcome.Failed("Already set up") && same.first is Outcome.Failed && same.second is Outcome.Failed &&
            unchanged(c, cNow.first, cNow.second) && unchanged(a, older[0].first, older[0].second) && unchanged(b, older[1].first, older[1].second),
            "rejoin, epoch: a share whose epoch is not greater than the held one is refused, the slot unchanged ($same)")
        putBack(a, newer[0].first, newer[0].second); putBack(b, newer[1].first, newer[1].second)
        check(unlockPair(a, c, kept.id) == (null to null) && unlockPair(b, c, kept.id) == (null to null), "rejoin, epoch: the device still unlocks with both")
    }

    // ---- an export with a guest that stays silent on an open connection: the wait for `saved` ends ----
    run {
        var first = true
        // The guest's save takes longer than the host waits: no `saved`, no error, the connection open.
        c.store.beforeSlotWrite = { if (first) { first = false; Thread.sleep(savedMs + 6_000) } }
        a.emergencyQrs.clear()
        val outH = a.async { a.biometrics(); it.exportEmergencyKey(a.vaults.locate("main"), pass) }
        val outB = b.scan(a.emergencyQrs.next().second)
        val outC = c.scan(a.emergencyQrs.next().second)
        // The wait, and time for the work around it: a passphrase takes two thirds of a second on a CPU without SHA instructions.
        val t0 = System.currentTimeMillis()
        val h = outH.poll(savedMs + 5_000, java.util.concurrent.TimeUnit.MILLISECONDS)
        val took = System.currentTimeMillis() - t0
        val g = outB.next(); val late3 = outC.next()
        c.store.beforeSlotWrite = null
        // The host and the guest that saved end with the vault open: locked again for what follows.
        settle(listOfNotNull(h, g, late3))
        check(h is Outcome.EmergencyKeyMade && h.unconfirmed == c.name && g is Outcome.EmergencyKeyMade && g.qr == h.qr && took < savedMs + 4_000,
            "silent guest: the host stops waiting, and it and the guest that saved have the key, with the silent device's name ($h $g $late3, $took ms)")
        check(listOf(a, b, c).all { epochsOf(it) == listOf(e2 + 2u, e2 + 2u) } && pendingOf(a) == listOf(setOf(idC), setOf(idC)) &&
            pendingOf(b) == listOf(setOf(idA, idC), setOf(idA, idC)) && pendingOf(c) == listOf(setOf(idA, idB), setOf(idA, idB)),
            "silent guest: it saved after all; each keeps its previous share for those it has no word from (${pendingOf(a)} ${pendingOf(b)} ${pendingOf(c)})")
        check(unlockPair(a, c, kept.id) == (null to null) && unlockPair(b, c, kept.id) == (null to null) && unlockPair(a, b, kept.id) == (null to null) &&
            listOf(a, b, c).all { pendingOf(it) == listOf(null, null) },
            "silent guest: unlocks at the new key confirm every device, and no previous share is left")
    }

    // ---- an export neither guest confirms: the host names both, in id order ----
    run {
        val eNow = epochsOf(a).first()
        b.store.beforeSlotWrite = { throw IllegalStateException("disk full") }
        c.store.beforeSlotWrite = { throw IllegalStateException("disk full") }
        val both = phoneExport(a, listOf(b, c), "main", pass)
        b.store.beforeSlotWrite = null; c.store.beforeSlotWrite = null
        val h = both[0] as? Outcome.EmergencyKeyMade
        val names = listOf(idB to b.name, idC to c.name).sortedBy { it.first }.map { it.second }
        check(h != null && h.unconfirmed == "${names[0]} and ${names[1]}" && h.unconfirmedSeveral &&
            h.unconfirmedLine == "${names[0]} and ${names[1]} did not confirm the new code. Bring them back with Add device" &&
            both[1] is Outcome.Failed && both[2] is Outcome.Failed,
            "both silent: the host still gets the key and names both devices, \"Bring them back\" ($both ${h?.unconfirmedLine})")
        check(notConfirmed("Pixel and iPhone", picture = true, several = true) == "Pixel and iPhone did not confirm the new key. Bring them back with Add device" &&
            notConfirmed("Pixel", picture = false, several = false) == "Pixel did not confirm the new code. Bring it back with Add device" &&
            Outcome.EmergencyKeyMade("qr", null, "Pixel").unconfirmedLine == "Pixel did not confirm the new code. Bring it back with Add device" &&
            Outcome.EmergencyKeyMade("qr").unconfirmedLine == null,
            "wording: two devices are \"them\", one is \"it\", for a key and for a code")
        check(epochsOf(a) == listOf(eNow + 1u, eNow + 1u) && epochsOf(b) == listOf(eNow, eNow) && epochsOf(c) == listOf(eNow, eNow) &&
            pendingOf(a) == listOf(setOf(idB, idC), setOf(idB, idC)) && pendingOf(b) == listOf(null, null) && pendingOf(c) == listOf(null, null),
            "both silent: the host holds the new key and its previous share for both; the guests are as they were (${pendingOf(a)})")
        check(unlockPair(a, b, kept.id) == (b.name to null) && unlockPair(c, a, kept.id) == (null to c.name),
            "both silent: the host still unlocks with each of them by its previous share")
    }
}
