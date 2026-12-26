// A vault's devices: rename, Add device, the main vault and delete, the
// emergency key, and two-device vaults.
import com.vulti.engine.*
import uniffi.vulti_ffi.*
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The Mac's side of "Renaming the vault", steps 1-2 for one phone: it shows an
 * unlock code carrying [qrName], and after the session opens sends
 * `rename_request` and waits for `rename_ready`.
 */
fun renameOffer(hub: TestHub, d: Device, qrName: String, newName: String, challenge: ByteArray = hub.vault.unlockChallenge()): Pair<HubPeer, LinkedBlockingQueue<Outcome>> {
    d.renaming = null
    val out = d.scan(hub.offer(SessionPurpose.UNLOCK, hub.others(), qrName))
    val p = hub.opened.next()
    p.send(mapOf("t" to "rename_request", "challenge" to B64.encode(challenge), "name" to newName, "host" to hub.name))
    hub.expect(p, "rename_ready")
    return p to out
}

/** Wait until every one of [peers] has sent [type], in whatever order they arrive. */
fun expectAll(hub: TestHub, peers: List<HubPeer>, type: String) {
    val waiting = peers.toMutableSet()
    while (waiting.isNotEmpty()) {
        val (p, m) = hub.inbox.next()
        if (p !in waiting) continue
        if (m.type == type) waiting.remove(p)
        else if (m.type == "error" || m.type == "_closed") error("phone sent ${m.type} ${m["reason"] ?: ""} while the Mac expected $type")
    }
}

/** Steps 3-4 for the phones that are ready: `rename_commit`, their `renamed`, then `rename_done`. */
fun renameCommit(hub: TestHub, peers: List<HubPeer>) {
    peers.forEach { it.send(mapOf("t" to "rename_commit")) }
    expectAll(hub, peers, "renamed")
    peers.forEach { it.send(mapOf("t" to "rename_done")) }
}

/** Rename vault (APP-PROTOCOL.md "Renaming the vault"): the Mac hosts, the phones are guests and stay locked. */
fun renameTest(net: LocalNet) {
    val hub = net.hub("Rename Mac")
    val a = Device("Pixel R", net)
    val b = Device("Pixel S", net)
    check(setupVault(hub, a, b, "alpha") && unlockBoth(a, b, "alpha"), "rename: a vault \"alpha\" on two phones, unlocked once")
    val kept = a.vault!!.add("kept.example", "k", "k3pt", "")
    a.vault!!.setInDecoy(a.entry(kept.id)!!, true)
    check(eventually { b.entry(kept.id) != null && b.vault!!.decoyIds() == setOf(kept.id) }, "rename: with a login, marked for the decoy")
    a.lock(); b.lock()
    val slotsA = a.store.slotCount
    val slotsB = b.store.slotCount
    val beforeA = a.stored("alpha")!!
    val beforeB = b.stored("alpha")!!
    val decoyA = a.decoyStored()!!
    val mainA = a.store.main
    fun sameState(x: VaultState?, y: VaultState) = x != null && x.vault.contentEquals(y.vault) && x.log.contentEquals(y.log) &&
        x.share.contentEquals(y.share) && x.deviceId == y.deviceId && x.names == y.names

    // ---- cancelled after only one phone is ready ----
    val (pC, outC) = renameOffer(hub, a, "alpha", "beta")
    check(a.renaming == "beta" && a.vault == null, "rename: the phone shows Renaming vault with the new name, and does not unlock")
    check(a.stored("beta") == null && a.store.slotCount == slotsA, "rename: ready, and nothing is written yet")
    a.engine.cancel()
    check(outC.next() == Outcome.Cancelled && sameState(a.stored("alpha"), beforeA) && a.stored("beta") == null && a.store.slotCount == slotsA,
        "rename: cancelled with one phone ready, nothing changed on that phone")
    pC.conn.close()
    val (pE, outE) = renameOffer(hub, a, "alpha", "beta")
    pE.send(mapOf("t" to "error", "reason" to "cancelled"))
    check(outE.next() == Outcome.Failed("cancelled") && sameState(a.stored("alpha"), beforeA) && a.stored("beta") == null && a.store.slotCount == slotsA,
        "rename: cancelled on the Mac before commit, nothing changed either")
    pE.conn.close()
    val outX = a.scan(hub.offer(SessionPurpose.UNLOCK, hub.others(), "alpha"))
    val pX = hub.opened.next()
    pX.send(mapOf("t" to "rename_request", "challenge" to B64.encode(hub.decoyVault.unlockChallenge()), "name" to "beta", "host" to hub.name))
    hub.expect(pX, "error")
    check(outX.next() == Outcome.Failed("challenge does not match this vault") && a.stored("beta") == null, "rename: a challenge that is not the found vault's is refused")
    pX.conn.close()

    // ---- started from the decoy (the Mac was unlocked with another name) ----
    val decoyChallenge = hub.decoyVault.unlockChallenge()
    val approvals = a.approvals
    val (pD1, outD1) = renameOffer(hub, a, "not alpha", "gamma", decoyChallenge)
    val (pD2, outD2) = renameOffer(hub, b, "not alpha", "gamma", decoyChallenge)
    renameCommit(hub, listOf(pD1, pD2))
    val rD1 = outD1.next(); val rD2 = outD2.next()
    check(rD1 is Outcome.Renamed && rD1.newName == "gamma" && rD2 is Outcome.Renamed && a.renaming == "gamma" && a.approvals - approvals == 1,
        "rename in the decoy: the same messages, screens and result, with one approval ($rD1 / $rD2)")
    val decoyAfter = a.decoyStored()!!
    check(a.stored("gamma") == null && b.stored("gamma") == null && sameState(a.stored("alpha"), beforeA) && sameState(b.stored("alpha"), beforeB) &&
        decoyAfter.vault.contentEquals(decoyA.vault) && decoyAfter.log.contentEquals(decoyA.log) &&
        a.store.slotCount == slotsA && b.store.slotCount == slotsB, "rename in the decoy: no phone wrote or removed anything")
    check("gamma" !in rD1.toString(), "rename: the outcome's text (which the app logs) does not hold the name")

    // ---- the real rename: both phones ----
    val (p1, out1) = renameOffer(hub, a, "alpha", "  Beta ")
    val (p2, out2) = renameOffer(hub, b, "alpha", "  Beta ")
    check(a.stored("beta") == null && b.stored("beta") == null, "rename: both phones ready, nothing written before commit")
    p1.send(mapOf("t" to "rename_commit")); p2.send(mapOf("t" to "rename_commit"))
    expectAll(hub, listOf(p1, p2), "renamed")
    check(sameState(a.stored("beta"), beforeA) && sameState(a.stored("alpha"), beforeA) && a.store.slotCount == slotsA + 1,
        "rename: after commit the vault is in the new slot and the old slot is still there")
    p1.send(mapOf("t" to "rename_done")); p2.send(mapOf("t" to "rename_done"))
    val r1 = out1.next(); val r2 = out2.next()
    check(r1 is Outcome.Renamed && r1.newName == "beta" && r2 is Outcome.Renamed && a.vault == null, "rename: both phones end with Renamed and the new name, still locked ($r1 / $r2)")
    check(sameState(a.stored("beta"), beforeA) && sameState(b.stored("beta"), beforeB) && a.stored("beta")!!.deviceId == 2 && b.stored("beta")!!.deviceId == 3,
        "rename: the new name opens the real vault, with the same log, share and device id")
    check(a.stored("alpha") == null && b.stored("alpha") == null && a.store.slotCount == slotsA && b.store.slotCount == slotsB,
        "rename: the old slot is gone and no filler is written: the slot count is what it was before the rename")
    a.biometrics()
    val oldNow = a.vaults.locate("alpha")
    val newNow = a.vaults.locate("beta")
    check(oldNow.isDecoy && oldNow.slot.state!!.vault.contentEquals(decoyA.vault) && !newNow.isDecoy && newNow.decoy?.state != null &&
        a.store.main === mainA && a.vaults.isHomeVault(beforeA.vault), "rename: the old name now opens the decoy; the decoy slot and the main vault's files stayed")
    oldNow.close(); newNow.close()
    check(unlockBoth(a, b, "beta") && !a.vault!!.isDecoy && eventually { a.entry(kept.id)?.password == "k3pt" && same(a.entries(), b.entries()) && a.vault!!.decoyIds() == setOf(kept.id) },
        "rename: an unlock under the new name works and has the vault's entries")
    a.lock(); b.lock()
    check(unlockBoth(b, a, "alpha") && a.vault!!.isDecoy && b.vault!!.isDecoy && eventually { a.entries().singleOrNull()?.id == kept.id },
        "rename: an unlock under the old name opens the decoy on both")
    a.lock(); b.lock()

    // ---- a new name that is the current name: nothing moves ----
    val nowA = a.stored("beta")!!
    val slotsNow = a.store.slotCount
    val (pS, outS) = renameOffer(hub, a, "beta", "BETA")
    renameCommit(hub, listOf(pS))
    val rS = outS.next()
    check(rS is Outcome.Renamed && sameState(a.stored("beta"), nowA) && a.store.slotCount == slotsNow, "rename to the same name: same messages, nothing written or removed ($rS)")

    // ---- the connection is lost after `renamed`, before `rename_done` ----
    val (pL, outL) = renameOffer(hub, a, "beta", "delta")
    pL.send(mapOf("t" to "rename_commit"))
    hub.expect(pL, "renamed")
    a.engine.cancel() // too late to cancel: the vault is in both slots
    pL.conn.close()
    val rL = outL.next()
    check(rL == Outcome.Failed("connection closed"), "rename: a connection lost after renamed ends as failed, not cancelled ($rL)")
    a.biometrics()
    val viaOld = a.vaults.locate("beta")
    val viaNew = a.vaults.locate("delta")
    check(!viaOld.isDecoy && !viaNew.isDecoy && sameState(viaOld.slot.state, nowA) && sameState(viaNew.slot.state, nowA) && a.store.slotCount == slotsNow + 1,
        "rename: without rename_done the phone keeps both slots, and both names open the real vault")
    viaOld.close(); viaNew.close()
    check(unlockBoth(a, b, "beta") && !a.vault!!.isDecoy && !b.vault!!.isDecoy && eventually { same(a.entries(), b.entries()) && a.entry(kept.id) != null },
        "rename: and the name both phones have still unlocks the vault between them")
    a.lock(); b.lock()
}

/**
 * The Mac's side of "Adding a device", written from the document: [survivor]
 * scans an unlock code carrying [qrName], then [newPhone] scans the reshare
 * code. [decoy]: the Mac has the decoy vault open, so it runs steps 1-7 and
 * then fails with "Could not add the device". Returns both phones' outcomes
 * and the id the new phone took.
 */
fun hubAddDevice(hub: TestHub, survivor: Device, newPhone: Device, qrName: String, decoy: Boolean): Triple<Outcome, Outcome, Int> {
    val vault = if (decoy) hub.decoyVault else hub.vault
    // 1. The phone that still has the vault: an ordinary unlock session.
    val outS = survivor.scan(hub.offer(SessionPurpose.UNLOCK, hub.others(), qrName))
    val pS = hub.opened.next()
    val s = hub.roster.entries.first { it.value.contentEquals(pS.session.peerIdentity()) }.key
    if (s != 2 && s != 3) error("survivor id $s")
    val lost = 5 - s
    pS.id = s
    pS.send(mapOf("t" to "add_request", "challenge" to B64.encode(vault.unlockChallenge()), "host" to hub.name))
    hub.expect(pS, "add_ready")

    // 2. The new phone: unpinned, like setup.
    val outN = newPhone.scan(hub.offer(SessionPurpose.RESHARE, null, qrName))
    val pN = hub.opened.next()
    hub.expect(pN, "confirmed")
    val newKey = pN.session.peerIdentity()
    if (newKey.contentEquals(ownIdentity(hub.identity)) || newKey.contentEquals(hub.roster.getValue(s))) error("not a new phone")
    pN.id = lost
    pN.send(mapOf("t" to "assigned", "device_id" to lost))

    // 3. The new roster, and the key shares as they are now.
    val roster = hub.roster + (lost to newKey)
    val oldPublic = hub.share.publicShares()
    val rosterMsg = mapOf("t" to "roster", "devices" to roster.mapKeys { it.key.toString() }.mapValues { B64.encode(it.value) },
        "public_shares" to B64.encode(oldPublic))
    pS.send(rosterMsg); pN.send(rosterMsg)

    // 4-7. Relay the peer link; the dealings; the shares; ready.
    val participants = byteArrayOf(1, s.toByte())
    val me = ReshareSession(hub.share, participants)
    val dealings = mutableMapOf(1 to me.dealing())
    val mine = mutableMapOf<UByte, ByteArray>(1u.toUByte() to me.shareFor(1u))
    val readyKeys = mutableMapOf<Int, ByteArray>()
    val peers = mapOf(s to pS, lost to pN)
    var relayed = 0
    while (readyKeys.size < 2 || mine.size < 2) {
        val (p, m) = hub.inbox.next()
        if (p !== pS && p !== pN) continue // earlier connections going away
        when (m.type) {
            "relay" -> {
                @Suppress("UNCHECKED_CAST")
                peers.getValue((m["to"] as Number).toInt()).send(mapOf("t" to "relay", "from" to p.id, "m" to (m["m"] as JsonObject)))
                relayed++
            }
            "dealing" -> {
                if (p !== pS) error("the new phone dealt")
                dealings[s] = m.bytes("dealing")
                val all = mapOf("t" to "dealings", "dealings" to dealings.mapKeys { it.key.toString() }.mapValues { B64.encode(it.value) })
                pS.send(all); pN.send(all)
                pS.send(mapOf("t" to "share", "from" to 1, "share" to B64.encode(me.shareFor(s.toUByte()))))
                pN.send(mapOf("t" to "share", "from" to 1, "share" to B64.encode(me.shareFor(lost.toUByte()))))
            }
            "share" -> {
                if (p !== pS || (m["from"] as Number).toInt() != s) error("share from the wrong device")
                mine[s.toUByte()] = m.bytes("share")
            }
            "ready" -> readyKeys[p.id] = m.bytes("vault_key")
            "error", "_closed" -> error("phone ${p.id} sent ${m.type} ${m["reason"] ?: ""}")
        }
    }
    val share = reshareFinalize(1u, oldPublic, participants, listOf(1, s).map { dealings.getValue(it) }, mine)
    if (!share.vaultPublicKey().contentEquals(hub.share.vaultPublicKey()) || readyKeys.values.any { !it.contentEquals(share.vaultPublicKey()) }) {
        error("vault key mismatch")
    }
    if (relayed != 4) error("expected 4 relayed peer messages (offer, response, finish, share), got $relayed")

    // The decoy vault ends here: nothing is saved anywhere.
    if (decoy) {
        listOf(pS, pN).forEach { it.send(mapOf("t" to "error", "reason" to "Could not add the device")); it.conn.close() }
        return Triple(outS.next(), outN.next(), lost)
    }

    // 8. The new phone saves first.
    pN.send(mapOf("t" to "vault", "vault" to B64.encode(hub.vault.toBytes()), "decoy" to B64.encode(hub.decoyVault.toBytes())))
    hub.expect(pN, "saved")
    // 9. The Mac, then the other phone.
    hub.share = share
    hub.roster = roster
    pS.send(mapOf("t" to "add_commit"))
    hub.expect(pS, "saved")
    // 10.
    listOf(pS, pN).forEach { it.send(mapOf("t" to "done")); it.conn.close() }
    return Triple(outS.next(), outN.next(), lost)
}

/** Add device (APP-PROTOCOL.md "Adding a device"): the Mac hosts; a new phone takes the lost phone's place. */
fun addDeviceTest(net: LocalNet) {
    val hub = net.hub("Add Mac")
    val a = Device("Pixel Kept", net)
    val lostPhone = Device("Pixel Lost", net)
    check(setupVault(hub, a, lostPhone, "main"), "add device: a vault on two phones")
    // The phones know each other's names; the Mac has a login.
    check(unlockBoth(a, lostPhone), "add device: the two phones unlock together once")
    a.lock(); lostPhone.lock()
    val l = unlockWithHub(hub, a)
    val kept = login("kept.example", "k", "k3pt")
    l.save(kept)
    check(eventually { a.entry(kept.id) != null && same(a.entries(), hub.entries()) }, "add device: the Mac and the phone share a login")
    a.lock()
    waitFor("the Mac's link ends") { l.ended != null }
    val epoch = hub.share.epoch()
    val key = hub.share.vaultPublicKey()
    val oldRoster = hub.roster
    val lostState = lostPhone.stored("main")!!
    val beforeA = a.stored("main")!!
    val decoyBeforeA = a.decoyStored()!!

    // ---- from the decoy vault: the same steps, then a failure, and nothing changes ----
    val spare = Device("Pixel Spare", net)
    val spareSlots = spare.store.slotCount
    val (dS, dN, _) = hubAddDevice(hub, a, spare, "not the name", decoy = true)
    check(dS == Outcome.Failed("Could not add the device") && dN == Outcome.Failed("Could not add the device") && a.adding && spare.addingHere,
        "add device from the decoy vault: the same screens, then \"Could not add the device\" on both phones ($dS / $dN)")
    val afterA = a.stored("main")!!
    val decoyAfterA = a.decoyStored()!!
    check(afterA.share.contentEquals(beforeA.share) && decoyAfterA.share.contentEquals(decoyBeforeA.share) &&
        spare.store.slotCount == spareSlots && spare.decoyStored() == null && spare.stored("main") == null && !spare.vaults.hasVault() &&
        hub.share.epoch() == epoch, "add device from the decoy vault: nothing was saved on any device")

    // ---- the real run ----
    a.adding = false
    val newPhone = Device("Pixel New", net)
    val approvals = a.approvals
    val newApprovals = newPhone.approvals
    val (rS, rN, lost) = hubAddDevice(hub, a, newPhone, "main", decoy = false)
    check(rS is Outcome.Added && rN == Outcome.AddedHere(3) && lost == 3 && a.adding && newPhone.addingHere,
        "add device: \"Phone added\" on the phone that has the vault and on the new phone ($rS / $rN)")
    check(a.approvals - approvals == 1 && newPhone.approvals - newApprovals == 1, "add device: one approval on each phone, right after its scan")
    check("main" !in rS.toString() && "main" !in rN.toString(), "add device: the outcomes' text (which the app logs) holds no vault name")
    val added = newPhone.stored("main")!!
    val kept2 = a.stored("main")!!
    check(added.deviceId == 3 && kept2.deviceId == 2, "add device: the new phone took the lost phone's id")
    check(sameRoster(hub.roster, kept2.roster) && sameRoster(hub.roster, added.roster) && hub.roster.getValue(3).contentEquals(ownIdentity(newPhone.identity)) &&
        hub.roster.getValue(1).contentEquals(oldRoster.getValue(1)) && hub.roster.getValue(2).contentEquals(oldRoster.getValue(2)),
        "add device: all three hold the new roster, with only the lost phone's key changed")
    val shares = listOf(hub.share, KeyShare.fromBytes(kept2.share), KeyShare.fromBytes(added.share))
    check(shares.all { it.epoch() == epoch + 1u && it.vaultPublicKey().contentEquals(key) },
        "add device: every share moved to the next epoch (${shares.map { it.epoch() }}); the vault key is the same")
    check(added.vault.contentEquals(hub.vault.toBytes()) && newPhone.vaults.isHomeVault(hub.vault.toBytes()) && VaultLog.fromBytes(added.log).count() == 0uL,
        "add device: the new phone holds the same vault, as its main vault, with an empty log")
    val keptLog = kept2.log.contentEquals(beforeA.log) && kept2.vault.contentEquals(beforeA.vault) && beforeA.names[3] == "Pixel Lost" && kept2.names[3] == null && kept2.names[1] == beforeA.names[1]
    check(keptLog, "add device: the phone that has the vault keeps its vault and log; the lost phone's name is dropped")
    val decoyA = a.decoyStored()!!
    val decoyN = newPhone.decoyStored()!!
    check(decoyA.share.contentEquals(kept2.share) && sameRoster(decoyA.roster, hub.roster) && decoyA.vault.contentEquals(decoyBeforeA.vault) &&
        decoyA.log.contentEquals(decoyBeforeA.log) && decoyN.vault.contentEquals(hub.decoyVault.toBytes()) && decoyN.share.contentEquals(added.share),
        "add device: the decoy slots hold the new share and roster (and the decoy vault the Mac sent, on the new phone)")

    // ---- the vault works with the new phone ----
    val fresh = unlockWithHub(hub, newPhone)
    check(eventually { newPhone.entry(kept.id)?.password == "k3pt" && same(newPhone.entries(), hub.entries()) },
        "add device: the Mac and the new phone unlock together, and the entries reach the new phone")
    newPhone.lock()
    waitFor("the Mac's link ends") { fresh.ended != null }
    check(unlockBoth(newPhone, a) && eventually { same(a.entries(), newPhone.entries()) && a.entry(kept.id) != null },
        "add device: the other phone and the new phone unlock together")
    newPhone.lock(); a.lock()
    check(unlockBoth(a, newPhone, "not the name") && a.vault!!.isDecoy && newPhone.vault!!.isDecoy, "add device: the decoy vault opens with the new phone too")
    a.lock(); newPhone.lock()

    // ---- Tailscale: addresses learned during an unlock ----
    check(Tailnet.isTailnet("100.64.0.1") && Tailnet.isTailnet("100.127.255.254") && !Tailnet.isTailnet("100.128.0.1") &&
        !Tailnet.isTailnet("192.168.1.2") && Tailnet.isTailnet("fd7a:115c:a1e0::1") && !Tailnet.isTailnet("fd00::1") &&
        !Tailnet.isTailnet("example.com"), "tailscale: only Tailscale's address ranges count")
    check(Tailnet.parse(listOf("100.64.0.1", "10.0.0.1", 5, "100.64.0.1", "100.64.0.2", "100.64.0.3", "100.64.0.4", "100.64.0.5")) ==
        listOf("100.64.0.1", "100.64.0.2", "100.64.0.3", "100.64.0.4"), "tailscale: received addresses are Tailscale only, no repeats, at most 4")
    check(a.stored("main")!!.addrs.isEmpty(), "tailscale: without it no addresses are kept")
    Tailnet.testAddresses = listOf("100.100.1.2", "fd7a:115c:a1e0::12")
    check(unlockBoth(a, newPhone), "tailscale: the phones unlock together")
    a.lock(); newPhone.lock()
    Tailnet.testAddresses = null
    val want = listOf("100.100.1.2", "fd7a:115c:a1e0::12")
    check(eventually { a.stored("main")!!.addrs[3] == want && newPhone.stored("main")!!.addrs[2] == want },
        "tailscale: each keeps the other's addresses, inside the slot")
    check(unlockBoth(a, newPhone), "tailscale: and again without Tailscale")
    a.lock(); newPhone.lock()
    check(a.stored("main")!!.addrs[3] == want && Tailnet.hubs(want, "x").all { it.address.port == Tailnet.PORT },
        "tailscale: the known addresses stay, tried on port ${Tailnet.PORT}")

    // ---- the lost phone can no longer unlock ----
    check(lostPhone.stored("main")!!.share.contentEquals(lostState.share) && KeyShare.fromBytes(lostState.share).epoch() == epoch,
        "add device: the lost phone still holds its old share")
    val outL = lostPhone.scan(hub.offer(SessionPurpose.UNLOCK, hub.others()))
    check(outL.next() is Outcome.Failed && hub.opened.isEmpty(), "add device: the lost phone can no longer unlock with the Mac")
    val challenge = hub.vault.unlockChallenge()
    check(throws<VultiException> {
        hub.vault.unlock(hub.share.publicShares(), listOf(hub.share.partialUnlock(challenge), KeyShare.fromBytes(lostState.share).partialUnlock(challenge)))
    }, "add device: and its old share no longer combines with the Mac's")
    val (h3, g3) = hostAndJoin(a, lostPhone)
    check(h3 == Outcome.Failed("unknown device") && g3 is Outcome.Failed, "add device: nor with the other phone ($h3 / $g3)")

    // ---- a phone hosts: the two phones replace the lost Mac ----
    // From the decoy vault first: every screen the same, then a failure everywhere, nothing saved.
    val standIn = Device("Pixel Stand-in", net)
    val hostedDecoy = phoneAddDevice(newPhone, a, standIn, "not the name")
    check(hostedDecoy.toList().all { it == Outcome.Failed("Could not add the device") } && standIn.stored("main") == null &&
        a.stored("main")!!.share.contentEquals(kept2.share) && newPhone.stored("main")!!.share.contentEquals(added.share),
        "add device hosted by a phone, from the decoy vault: \"Could not add the device\" on all three, nothing saved ($hostedDecoy)")
    a.adding = false; a.addingFor = null
    listOf(newPhone, a, standIn).forEach { it.joins.clear() }
    val (hH, hS, hN) = phoneAddDevice(newPhone, a, standIn, "main")
    val allJoined = JoinProgress(mapOf(1 to "Pixel Stand-in", 2 to "Pixel Kept", 3 to "Pixel New"), newcomer = 1, complete = true)
    check(listOf(newPhone, a, standIn).all { it.joins.last() == allJoined } &&
        listOf(newPhone, a, standIn).all { d -> d.joins.dropLast(1).none { it.complete || it.edge(1, 2) || it.edge(1, 3) } } &&
        standIn.joins.first() == JoinProgress(mapOf(1 to "Pixel Stand-in"), newcomer = 1),
        "add device hosted by a phone: the picture ends complete with all three names, the new device's lines last")
    check(a.stored("main")!!.names[1] == "Pixel Stand-in" && newPhone.stored("main")!!.names[1] == "Pixel Stand-in" &&
        standIn.stored("main")!!.names == mapOf(2 to "Pixel Kept", 3 to "Pixel New"),
        "add device: the new device's name is kept, and it learns the others'")
    check(hH == Outcome.AddedDevice(1) && hS is Outcome.Added && hN == Outcome.AddedHere(1) && a.addingFor == "Pixel New",
        "add device hosted by a phone: the new device takes the lost Mac's id 1 ($hH / $hS / $hN)")
    val openedAdd = lastOpened
    check(openedAdd.size == 3 && openedAdd.all { it != null && it.name == "main" && !it.isDecoy } &&
        openedAdd[2]!!.entries.isNotEmpty() && openedAdd[2]!!.entries == openedAdd[1]!!.entries && openedAdd[0]!!.entries == openedAdd[1]!!.entries,
        "add device: all three end with the vault open, the new device with the same passwords as the others ($openedAdd)")
    val m = standIn.stored("main")!!
    val p2 = a.stored("main")!!
    val p3 = newPhone.stored("main")!!
    check(sameRoster(m.roster, p2.roster) && sameRoster(m.roster, p3.roster) && m.roster.getValue(1).contentEquals(ownIdentity(standIn.identity)) &&
        m.roster.getValue(2).contentEquals(ownIdentity(a.identity)) && m.roster.getValue(3).contentEquals(ownIdentity(newPhone.identity)),
        "add device hosted by a phone: all three hold the roster with the replacement as device 1")
    val shares2 = listOf(m, p2, p3).map { KeyShare.fromBytes(it.share) }
    check(shares2.all { it.epoch() == epoch + 2u && it.vaultPublicKey().contentEquals(key) } && shares2.map { it.deviceId().toInt() } == listOf(1, 2, 3),
        "add device hosted by a phone: the shares moved on once more; the vault key is the same")
    check(m.vault.contentEquals(hub.vault.toBytes()) && standIn.decoyStored()!!.share.contentEquals(m.share),
        "add device hosted by a phone: the replacement holds the vault, and its decoy slot the new share")
    check(unlockBoth(standIn, a) && eventually { standIn.entry(kept.id)?.password == "k3pt" && same(standIn.entries(), a.entries()) },
        "add device hosted by a phone: the replacement unlocks with a phone and gets the entries")
    standIn.lock(); a.lock()
    val outM = a.scan(hub.offer(SessionPurpose.UNLOCK, hub.others()))
    check(outM.next() is Outcome.Failed && hub.opened.isEmpty(), "add device hosted by a phone: the lost Mac can no longer unlock")
}

/**
 * Settings, Add device on [host] (an Android phone): [survivor] scans the
 * first code, [newDevice] the second. Returns the three outcomes.
 */
/** What a run's end opened on a device (APP-PROTOCOL.md "Ending unlocked"): its name, decoy or not, and its live entries' ids. */
data class Opened(val name: String, val isDecoy: Boolean, val entries: Set<String>)

/** The vault [o] opened at its end, or null (left locked). */
fun openedBy(o: Outcome): VaultSession? = when (o) {
    is Outcome.Added -> o.vault
    is Outcome.AddedDevice -> o.vault
    is Outcome.AddedHere -> o.vault
    is Outcome.Renamed -> o.vault
    is Outcome.EmergencyKeyMade -> o.vault
    is Outcome.EmergencyPictureMade -> o.vault
    else -> null
}

/** The last run's [Opened], in the order of its outcomes (host first); null where it was left locked. */
var lastOpened: List<Opened?> = emptyList()

/** Vaults left open by [settle] because a key check uses their slots: locked at the next [settle]. */
private val heldByCheck = mutableListOf<VaultSession>()

/** The key check an outcome ends with, if any. */
private fun checkOf(o: Outcome): KeyCheck? = when (o) {
    is Outcome.AddedDevice -> o.check
    is Outcome.AddedHere -> o.check
    is Outcome.EmergencyKeyMade -> o.check
    is Outcome.EmergencyPictureMade -> o.check
    else -> null
}

/**
 * Records what each outcome opened, then locks it, so the next steps find the
 * vault as before. A vault whose run ends with a key check stays open, as in
 * the app (the check saves through its slots): the test closes the check, and
 * the next [settle] locks it.
 */
fun <T : List<Outcome>> settle(outs: T): T {
    heldByCheck.forEach { it.lock() }
    heldByCheck.clear()
    lastOpened = outs.map { o ->
        openedBy(o)?.let { v ->
            val seen = Opened(v.slot.name, v.isDecoy, v.contents.entries.filter { !it.deleted }.map { it.id }.toSet())
            if (checkOf(o) != null) heldByCheck += v else v.lock()
            seen
        }
    }
    return outs
}

fun phoneAddDevice(host: Device, survivor: Device, newDevice: Device, vaultName: String): Triple<Outcome, Outcome, Outcome> {
    host.addQrs.clear()
    val outH = host.addDevice(vaultName)
    val (step1, qr1) = host.addQrs.next()
    val outS = survivor.scan(qr1)
    val (step2, qr2) = host.addQrs.next()
    val outN = newDevice.scan(qr2)
    if (step1 != 1 || step2 != 2) error("add device codes out of order")
    val (h, sv, n) = settle(listOf(outH.next(), outS.next(), outN.next()))
    return Triple(h, sv, n)
}

/** The main vault's privileges, delete, and a vault from before slots. */
fun vaultsTest(net: LocalNet, a: Device, b: Device) {
    val slotsB = b.store.slotCount
    val mainBytes = a.stored("main")!!.vault

    // ---- Settings: Use for Get and Add ----
    check(unlockBoth(a, b) && eventually { same(a.entries(), b.entries()) && a.vault!!.ready }, "main vault unlocks again")
    check(eventually { !a.quick.isDirty }, "main: its unlock brings the quick store up to date")
    a.vaults.forgetVaultForTest(); a.quick.locked()
    a.quick.noteEntries(a.vault!!.vaultBytes, a.entries())
    check(!a.vaults.hasVault() && a.store.quick == null && !a.quick.isDirty, "Use for Get and Add off: no main vault and no quick store")
    val writesA = a.store.quickWrites
    val rebuildsA = a.quick.rebuilds
    a.vault!!.add("notmain.example", "n", "m", "")
    a.biometrics(); a.quick.rebuildIfApproved()
    check(!a.quick.isDirty && a.quick.rebuilds == rebuildsA && a.store.quickWrites == writesA && a.store.quick == null,
        "a vault that is not main never touches the quick store")
    a.biometrics()
    check(a.quick.lookup("bank.com").isEmpty() && throws<ProtocolException> { a.quick.saveLocked("x.example", "u", "p") },
        "without a main vault Get finds nothing and a locked save is refused")
    // No sync is left to rebuild the store first, or to note the entries for a home that had no vault: the link's last work is done once end() lets go.
    val linkA = a.link!!
    linkA.bye()
    check(eventually { !linkA.linked }, "Use for Get and Add on: the phone's link ends")
    synchronized(linkA) {}
    a.vaults.keepVault(a.vault!!.vaultBytes); a.quick.locked()
    a.quick.noteEntries(a.vault!!.vaultBytes, a.entries())
    // Last: its window is 2 s.
    a.biometrics()
    check(a.quick.rebuildIfApproved(), "Use for Get and Add on: the quick store is rebuilt from this vault")
    a.biometrics()
    check(a.quick.lookup("notmain.example").map { it.password } == listOf("m") && a.vaults.isHomeVault(mainBytes), "Use for Get and Add on: Get answers from it again")
    val vaultBlobsB = b.vault!!.contents.blobs
    a.lock(); b.lock()

    // ---- delete vault ----
    val foreign = sealFile(randomBytes(2_000)) // a blob that is not in this vault's list
    b.store.blobs[foreign.blobId] = foreign.blob
    b.biometrics()
    b.quick.saveLocked("gone.example", "x", "y")
    b.biometrics()
    val at = b.vaults.locate("main")
    b.vaults.delete(at.slot, vaultBlobsB, at.decoy)
    check(b.store.slotCount == slotsB, "delete: a filler takes the place of the vault and of its decoy vault, the slot count stays")
    check(vaultBlobsB.isNotEmpty() && b.store.blobs.keys == setOf(foreign.blobId) && vaultBlobsB.all { a.store.blobs.containsKey(it) },
        "delete: that vault's blobs go; a blob it does not list and the other phone's blobs stay")
    check(b.stored("main") == null && b.decoyStored() == null && !b.vaults.hasVault() && b.store.quick == null && b.store.inboxCount == 0,
        "delete the main vault: its marker, quick store and inbox go too")
    check(a.stored("main") != null && a.decoyStored() != null, "delete on one phone leaves the other phone's vault and decoy")
    val hub4 = net.hub("New Mac")
    check(setupVault(hub4, b, Device("Pixel G", net), "fresh") && b.store.slotCount == slotsB + 2 &&
        b.vaults.isHomeVault(hub4.vault.toBytes()), "delete: afterwards the phone can be set up with a new vault, which becomes its main vault")
}

// ------------------------------------------------------------- emergency key

/**
 * Settings, Export emergency key on [host]: each of [guests] scans the next
 * code (two in a vault of three devices, one in a vault of two). Returns the
 * host's outcome, then each guest's.
 */
fun phoneExport(host: Device, guests: List<Device>, vaultName: String, passphrase: String?): List<Outcome> {
    host.emergencyQrs.clear()
    val outH = host.async { host.biometrics(); it.exportEmergencyKey(host.vaults.locate(vaultName), passphrase) }
    val outs = guests.mapIndexed { i, g ->
        val (step, qr) = host.emergencyQrs.next()
        if (step != i + 1) error("emergency codes out of order")
        g.scan(qr)
    }
    return settle(listOf(outH.next()) + outs.map { it.next() })
}

/** "Opening with the emergency key" on [d]: open the key, one approval, the name, then unlock here alone. */
fun recoverOn(d: Device, qr: String, passphrase: String, vaultName: String = "main"): Outcome.Recovered =
    recoverWith(d, Emergency.open(qr, passphrase), vaultName)

/** One approval, the vault the name finds, then the vault unlocked here with [key] alone. */
fun recoverWith(d: Device, key: EmergencyKey, vaultName: String): Outcome.Recovered {
    d.biometrics()
    val at = d.vaults.locate(vaultName)
    return try { Emergency.recover(d.vaults, at, key) } catch (e: Throwable) { at.close(); throw e }
}

/**
 * Add device with the emergency key on [survivor], the only device left: it
 * opens the vault with the key, locks (the app does so before Add device),
 * and after a new approval shows one code, which [newDevice] scans. Returns
 * that code's step, then both outcomes.
 */
fun addWithKey(survivor: Device, qr: String, passphrase: String, newDevice: Device, vaultName: String): Triple<Int, Outcome, Outcome> {
    val r = recoverOn(survivor, qr, passphrase, vaultName)
    r.vault.lock()
    survivor.addQrs.clear()
    val outH = survivor.async { survivor.biometrics(); it.addDeviceWithKey(survivor.vaults.locate(vaultName), r.emergency) }
    val (step, code) = survivor.addQrs.next()
    val outN = newDevice.scan(code)
    val (h, n) = settle(listOf(outH.next(), outN.next()))
    return Triple(step, h, n)
}

/** "Choose image" on [d]: the picture file decoded to RGBA (javax.imageio here; the app uses android.graphics), no passphrase. */
fun recoverFromPicture(d: Device, file: ByteArray, vaultName: String = "main"): Outcome.Recovered {
    val img = javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(file)) ?: throw NoKeyInPictureException()
    val (w, h) = img.width to img.height
    val rgba = ByteArray(w * h * 4)
    for (y in 0 until h) for (x in 0 until w) {
        val p = img.getRGB(x, y)
        val i = (y * w + x) * 4
        rgba[i] = (p shr 16).toByte(); rgba[i + 1] = (p shr 8).toByte(); rgba[i + 2] = p.toByte(); rgba[i + 3] = -1
    }
    return recoverWith(d, Emergency.openPicture(rgba, w, h), vaultName)
}

/** RGBA from the core as an image of [w] x [h], scaled by [scale]. */
fun pictureImage(rgba: ByteArray, w: Int, h: Int, scale: Double = 1.0): java.awt.image.BufferedImage {
    val img = java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB)
    for (y in 0 until h) for (x in 0 until w) {
        val i = (y * w + x) * 4
        img.setRGB(x, y, (rgba[i].toInt() and 255 shl 16) or (rgba[i + 1].toInt() and 255 shl 8) or (rgba[i + 2].toInt() and 255))
    }
    if (scale == 1.0) return img
    val (nw, nh) = (w * scale).toInt() to (h * scale).toInt()
    val out = java.awt.image.BufferedImage(nw, nh, java.awt.image.BufferedImage.TYPE_INT_RGB)
    val g = out.createGraphics()
    g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR)
    g.drawImage(img, 0, 0, nw, nh, null)
    g.dispose()
    return out
}

/** [key] hidden in gallery picture [index] at 1024 x 768, as the picture key's screen makes it, scaled by [scale]. */
fun hiddenImage(key: HiddenPicture, index: Int = 1, scale: Double = 1.0): java.awt.image.BufferedImage {
    val (w, h) = 1024 to 768
    // A gallery picture now and then cannot hold a key at any step (about 1 key in 40): as the screen
    // offers then, the user picks another (index + 6: never the one index + 1 would give).
    val m = (0 until 6).firstNotNullOfOrNull { i ->
        try { Emergency.hide(key, Emergency.galleryPicture(index + 6 * i, w, h), w, h) } catch (_: PictureCantHoldException) { null }
    } ?: throw PictureCantHoldException()
    return pictureImage(m.rgba, m.width.toInt(), m.height.toInt(), scale)
}

/** The same, as the PNG Save image hands on. */
fun hiddenPng(key: HiddenPicture, index: Int = 1): ByteArray = pngOf(hiddenImage(key, index))

/** The key in a picture file, as Choose image reads it. */
fun keyOfPicture(file: ByteArray): EmergencyKey {
    val img = javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(file))
    val rgba = ByteArray(img.width * img.height * 4)
    for (y in 0 until img.height) for (x in 0 until img.width) {
        val p = img.getRGB(x, y); val i = (y * img.width + x) * 4
        rgba[i] = (p shr 16).toByte(); rgba[i + 1] = (p shr 8).toByte(); rgba[i + 2] = p.toByte(); rgba[i + 3] = -1
    }
    return Emergency.openPicture(rgba, img.width, img.height)
}

fun pngOf(img: java.awt.image.BufferedImage): ByteArray =
    java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(img, "png", it) }.toByteArray()

fun jpegOf(img: java.awt.image.BufferedImage, quality: Float): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val writer = javax.imageio.ImageIO.getImageWritersByFormatName("jpeg").next()
    val param = writer.defaultWriteParam.apply {
        compressionMode = javax.imageio.ImageWriteParam.MODE_EXPLICIT
        compressionQuality = quality
    }
    javax.imageio.ImageIO.createImageOutputStream(out).use { ios ->
        writer.output = ios
        writer.write(null, javax.imageio.IIOImage(img, null, null), param)
    }
    writer.dispose()
    return out.toByteArray()
}

/** The chunk types of a PNG file. */
fun pngChunks(png: ByteArray): List<String> {
    val out = mutableListOf<String>()
    var i = 8
    while (i + 8 <= png.size) {
        val len = ((png[i].toInt() and 255) shl 24) or ((png[i + 1].toInt() and 255) shl 16) or ((png[i + 2].toInt() and 255) shl 8) or (png[i + 3].toInt() and 255)
        out += String(png, i + 4, 4, Charsets.US_ASCII)
        i += 12 + len
    }
    return out
}

fun emergencyTest(net: LocalNet) {
    check(EMERGENCY_ID == emergencyDeviceId().toInt() && Emergency.minPassphrase == 8, "emergency key: id 4, passphrases of at least 8")
    // ---- three Android devices with one vault: a Mac set it up, then a phone replaced the Mac ----
    val hub = net.hub("Emergency Mac")
    val a = Device("Pixel E1", net)
    val b = Device("Pixel E2", net)
    val c = Device("Pixel E3", net)
    val setUp = setupVault(hub, a, b, "main")
    val (hR, sR, nR) = phoneAddDevice(a, b, c, "main")
    check(setUp && hR == Outcome.AddedDevice(1) && nR == Outcome.AddedHere(1),
        "emergency key: a vault on three phones ($hR $sR $nR)")
    val kept = run {
        check(unlockBoth(a, b), "emergency key: two phones unlock")
        val e = a.vault!!.add("emergency.example", "em", "s3cret", "")
        check(eventually { b.entry(e.id) != null }, "emergency key: the login reaches the second phone")
        a.lock(); b.lock()
        check(unlockBoth(a, c) && eventually { c.entry(e.id) != null }, "emergency key: and the third")
        a.lock(); c.lock()
        e
    }
    val key = KeyShare.fromBytes(a.stored("main")!!.share).vaultPublicKey()
    val epoch0 = epochsOf(a).first()
    val pass = "correct horse battery"

    // ---- a seal that fails (a passphrase too short) saves nothing anywhere ----
    val short = phoneExport(a, listOf(b, c), "main", "short")
    check(short.all { it is Outcome.Failed } &&
        listOf(a, b, c).all { epochsOf(it) == listOf(epoch0, epoch0) },
        "export: a key that cannot be sealed fails before anything is saved ($short)")

    // ---- export, hosted by a phone ----
    b.makingKeyFor = null; c.makingKeyFor = null
    listOf(a, b, c).forEach { it.joins.clear() }
    val (eH, e1, e2) = phoneExport(a, listOf(b, c), "main", pass)
    check(a.joins.first().stepsDone() == 1 && listOf(a, b, c).all { it.joins.last().stepsDone() == 3 } &&
        b.joins.first().stepsDone() == 2,
        "export: the steps start with the host, a guest joins with the host, all three end done (${a.joins} / ${b.joins})")
    val qr1 = (eH as? Outcome.EmergencyKeyMade)?.qr ?: error("export failed: $eH / $e1 / $e2")
    check(gotQr(e1, qr1) && gotQr(e2, qr1) && b.makingKeyFor == "Pixel E1" && c.makingKeyFor == "Pixel E1",
        "export: the host and both others show the same key, the others with no check ($eH / $e1 / $e2)")
    check(lastOpened.size == 3 && lastOpened.all { it != null && it.name == "main" && !it.isDecoy && it.entries.isNotEmpty() },
        "export: all three end with the vault open ($lastOpened)")
    // The key (docs/PQ-HYBRID.md 5.3): the P-384 scalar, the share of k and the
    // share of the signing root (docs/SPEC.md 6.31), 332 characters.
    check(Emergency.isKey(qr1) && qr1.length == 332, "export: the key is a VULTIK1 text of 332 characters (${qr1.length})")
    check(listOf(a, b, c).all { epochsOf(it) == listOf(epoch0 + 1u, epoch0 + 1u) } &&
        listOf(a, b, c).all { KeyShare.fromBytes(it.stored("main")!!.share).vaultPublicKey().contentEquals(key) },
        "export: every device holds a new share (vault slot and decoy slot); the vault key is the same")

    // ---- recover with the key and one device ----
    for (d in listOf(b, c)) {
        val r = recoverOn(d, qr1, pass)
        check(r.vault.entry(kept.id)?.password == "s3cret" && !r.vault.isDecoy && r.emergency.deviceId().toInt() == EMERGENCY_ID,
            "recover: the key, its passphrase and ${d.name} open the vault with its entries")
        // Opened with the key, it is its home's open vault like any other (a fill outside the app, Send code and sync go by that).
        check(r.vault.homeVaults === d.vaults && r.vault.home == d.vaults.home, "recover: the vault opened with the key is known as its home's")
        d.auto.setUnlocked(r.vault)
        check(d.auto.all.single().unlocked === r.vault, "recover: automatic sync takes it as that home's open vault")
        // Another device's sync is handed it by mistake: a vault that is no home's here is never taken for the one in front.
        val stranger = if (d === b) c else b
        stranger.auto.setUnlocked(r.vault)
        check(stranger.auto.all.none { it.unlocked != null }, "recover: a session that is no home's here is refused, not given to the home in front")
        d.auto.setUnlocked(null)
        r.vault.lock()
    }
    check(throws<WrongPassphraseException> { Emergency.open(qr1, "wrong passphrase") }, "recover: a wrong passphrase fails before anything else")
    run {
        val st = b.stored("main")!!
        val em = Emergency.open(qr1, pass).shareFor(KeyShare.fromBytes(st.share))
        val v = Vault.fromBytes(st.vault)
        val ch = v.unlockChallenge()
        check(throws<VultiException> { v.unlock(em.publicShares(), listOf(em.partialUnlock(ch))) }, "recover: the key alone does not open the vault")
    }

    // ---- export from the decoy vault: the same steps, nothing saved, a key of nothing ----
    val (dH, d1, d2) = phoneExport(c, listOf(a, b), "not the name", pass)
    val decoyQr = (dH as? Outcome.EmergencyKeyMade)?.qr ?: error("decoy export failed: $dH / $d1 / $d2")
    check(gotQr(d1, decoyQr) && gotQr(d2, decoyQr) && decoyQr.length == qr1.length && Emergency.isKey(decoyQr),
        "decoy export: every device shows the same screens, the host a key of the same length ($dH / $d1 / $d2)")
    check(lastOpened.size == 3 && lastOpened.all { it != null && it.name == "not the name" && it.isDecoy },
        "decoy export: all three end with the decoy vault open, as with the real one ($lastOpened)")
    check(listOf(a, b, c).all { epochsOf(it) == listOf(epoch0 + 1u, epoch0 + 1u) }, "decoy export: no device saves anything")
    check(runCatching { Emergency.open(decoyQr, pass) }.isSuccess && throws<StaleKeyException> { recoverOn(a, decoyQr, pass) },
        "decoy export: its key opens with the passphrase but opens no vault")
    check(recoverOn(a, qr1, pass).also { it.vault.lock() }.emergency.epoch() == epoch0 + 1u, "decoy export: the real key still opens the vault")

    // ---- the key as a picture: no passphrase ----
    val (pH, p1, p2) = phoneExport(a, listOf(b, c), "main", null)
    val pm = pH as? Outcome.EmergencyPictureMade ?: error("picture export failed: $pH / $p1 / $p2")
    val picture = pm.picture
    val (g1, g2) = listOf(p1, p2).map { it as? Outcome.EmergencyPictureMade ?: error("picture export guest: $it") }
    check(listOf(g1, g2).all { it.picture.bytes().contentEquals(picture.bytes()) && it.check == null && it.link?.isHost == false } &&
        listOf(a, b, c).all { epochsOf(it) == listOf(epoch0 + 2u, epoch0 + 2u) },
        "picture export: every share moves on; each guest gets the host's picture key (done's picture_key) for the same picture choice, no check with three devices ($pH / $p1 / $p2)")
    check(pm.link?.isHost == true && pm.check == null && pm.link.isOpen && g1.link!!.isOpen && g2.link!!.isOpen,
        "picture export: the connections stay open after done")
    // ---- the picture on every device: made on a guest, passed on ----
    run {
        val hA = hear(pm); val h1 = hear(g1); val h2 = hear(g2)
        // c is hiding a picture when b's comes: it keeps its key.
        val cKey = g2.link!!.startHiding()
        val bPng = makePicture(g1.link!!)
        check(eventually { hA.made.toList() == listOf(b.name to true) && h2.made.toList() == listOf(b.name to false) } && h1.made.isEmpty(),
            "picture_made: a guest's reaches the host and, passed on by it, the other guest (${hA.made} / ${h2.made})")
        check(pm.link!!.picture == null && pm.link.dropped && pm.link.madeOn == b.name && g1.link!!.made && g1.link.picture != null &&
            g2.link!!.picture != null && !g2.link.dropped,
            "picture_made: the host, with no picture made, drops its picture key (\"Picture key made on ${b.name}\"); the one hiding keeps it")
        val cPng = hiddenPng(cKey!!).also { g2.link!!.hidden(true) }
        check(eventually { h1.made.toList() == listOf(c.name to false) && hA.made.toList() == listOf(b.name to true, c.name to false) } &&
            g1.link!!.picture != null, "picture_made: the one that was hiding tells the others too; the device that made one keeps its key")
        for ((d, png) in listOf(a to bPng, c to cPng)) {
            val r = recoverFromPicture(d, png)
            check(r.vault.entry(kept.id)?.password == "s3cret", "picture made on a guest: it opens the vault with ${d.name} (two pictures of one key both do)")
            r.vault.lock()
        }
        // The host's key screens end: it closes every connection; each guest's picture key goes with its connection.
        pm.link.close()
        check(eventually { h1.closed && h2.closed } && g1.link!!.picture == null && g2.link!!.picture == null && !hA.closed && pm.link.picture == null,
            "live only: the host's Done closes every connection; each guest drops its picture key")
        g1.link!!.close(); g2.link!!.close()
    }
    check(listOf(a, b, c).all { d -> throws<StaleKeyException> { recoverOn(d, qr1, pass) } }, "picture export: it replaces the QR code")
    val image = hiddenImage(picture)
    val png = pngOf(image)
    check(pngChunks(png).toSet().all { it in setOf("IHDR", "IDAT", "IEND", "sRGB", "iCCP", "gAMA", "cHRM") },
        "picture export: the PNG holds pixels and colour only (${pngChunks(png).toSet()})")
    for (d in listOf(a, c)) {
        val r = recoverFromPicture(d, png)
        check(r.vault.entry(kept.id)?.password == "s3cret" && !r.vault.isDecoy, "picture: the saved PNG and ${d.name} open the vault, with no passphrase")
        r.vault.lock()
    }
    run {
        val r = recoverFromPicture(b, jpegOf(image, 0.7f))
        check(r.vault.entry(kept.id)?.password == "s3cret", "picture: a JPEG copy at quality 0.7 opens it too")
        // As another device gets and saves a picture made here: a JPEG at quality 0.9.
        check(recoverFromPicture(b, jpegOf(image, 0.9f)).vault.entry(kept.id)?.password == "s3cret",
            "picture: as sent to the other devices and saved there (a JPEG at 0.9), it opens the vault")
        r.vault.lock()
        val s = recoverFromPicture(c, jpegOf(hiddenImage(picture, scale = 0.45), 0.6f))
        check(s.vault.entry(kept.id) != null, "picture: and a JPEG copy at 45% size")
        s.vault.lock()
    }
    check(hiddenPng(picture, 2).let { other -> !other.contentEquals(png) && recoverFromPicture(b, other).let { r -> (r.vault.entry(kept.id) != null).also { r.vault.lock() } } },
        "picture: Choose another picture hides the same key in another picture, which opens it too")
    val gradient = java.awt.image.BufferedImage(700, 500, java.awt.image.BufferedImage.TYPE_INT_RGB).also { g ->
        for (y in 0 until 500) for (x in 0 until 700) g.setRGB(x, y, (x * 255 / 700 shl 16) or (y * 255 / 500 shl 8) or 90)
    }
    check(throws<NoKeyInPictureException> { recoverFromPicture(a, pngOf(gradient)) } &&
        throws<NoKeyInPictureException> { recoverFromPicture(a, "not an image".toByteArray()) } &&
        NoKeyInPictureException().message == "This picture doesn't open a vault",
        "picture: an image with no key says \"This picture doesn't open a vault\"")
    val (qH, q1, q2) = phoneExport(b, listOf(a, c), "not the name", null)
    val qm = qH as? Outcome.EmergencyPictureMade ?: error("decoy picture export failed: $qH")
    val decoyPicture = qm.picture
    val (r1, r2) = listOf(q1, q2).map { it as? Outcome.EmergencyPictureMade ?: error("decoy picture export guest: $it") }
    check(listOf(r1, r2).all { it.picture.bytes().contentEquals(decoyPicture.bytes()) && it.link?.isHost == false } &&
        listOf(a, b, c).all { epochsOf(it) == listOf(epoch0 + 2u, epoch0 + 2u) },
        "decoy picture export: the same screens, each guest handed the decoy picture key; nothing saved")
    // ---- live only: the host's key screens end before any picture is made ----
    run {
        val dB = hear(qm); val d1 = hear(r1); val d2 = hear(r2)
        qm.link!!.close()
        check(eventually { d1.closed && d2.closed } && listOf(r1, r2).all { it.link!!.picture == null && !it.link.made && it.link.startHiding() == null } &&
            r1.link!!.noPictureLine == "Make it on ${b.name}, or export the emergency key again" && !dB.closed && d1.made.isEmpty(),
            "live only: a guest whose connection closes with no picture made drops its picture key: \"No picture was made here\" / \"${r1.link!!.noPictureLine}\"")
        r1.link!!.close(); r2.link!!.close()
    }
    check(throws<StaleKeyException> { recoverFromPicture(a, hiddenPng(decoyPicture)) },
        "decoy picture export: its picture reads as a key and opens no vault")

    // ---- a second export replaces the first ----
    val pass2 = "another long passphrase"
    val fH = phoneExport(b, listOf(c, a), "main", pass2).first()
    val qr2 = (fH as? Outcome.EmergencyKeyMade)?.qr ?: error("second export failed: $fH")
    check(listOf(a, b, c).all { epochsOf(it) == listOf(epoch0 + 3u, epoch0 + 3u) }, "second export: the shares move on")
    check(listOf(a, b, c).all { d -> throws<StaleKeyException> { recoverFromPicture(d, png) } }, "second export: the picture no longer opens the vault on any device")

    // ---- Add device with the emergency key: only b is left ----
    val n = Device("Pixel Replacement", net)
    val (step, aH, aN) = addWithKey(b, qr2, pass2, n, "main")
    // The key stands in for the other device: the new device counts two steps, itself last.
    check(n.joins.last().steps().let { st -> st.size == 2 && st.all { it.state == JoinProgress.Step.State.DONE } && st.last().detail == "Added" },
        "add device with the key: the new device shows two steps and both end done (${n.joins.last().steps()})")
    check(step == 2 && aH == Outcome.AddedDevice(1) && aN == Outcome.AddedHere(1),
        "add device with the key: no first code, the new device takes the lower free id ($step / $aH / $aN)")
    val sN = n.stored("main")!!
    val sB2 = b.stored("main")!!
    check(sameRoster(sN.roster, sB2.roster) && sN.roster.getValue(1).contentEquals(ownIdentity(n.identity)) &&
        listOf(sN, sB2).map { KeyShare.fromBytes(it.share) }.all { it.epoch() == epoch0 + 4u && it.vaultPublicKey().contentEquals(key) },
        "add device with the key: both hold the new roster and shares of the same vault key")
    check(unlockBoth(n, b) && eventually { n.entry(kept.id)?.password == "s3cret" },
        "add device with the key: the new device unlocks with the survivor and gets the entries")
    n.lock(); b.lock()
    check(throws<StaleKeyException> { recoverOn(b, qr2, pass2) }, "add device with the key: the key is spent")
    val (oH, oG) = hostAndJoin(b, c)
    check(oH is Outcome.Failed && oG is Outcome.Failed, "add device with the key: the device it replaced can no longer unlock ($oH / $oG)")
}

// ------------------------------------------------------- two-device vaults

/** Add vault on [host] (id 1) with [guests] scanning its codes in turn: one guest for two devices, two for three. */
fun phoneSetup(host: Device, guests: List<Device>, vaultName: String): Pair<Outcome, List<Outcome>> {
    host.setupQrs.clear()
    val outH = host.async { host.biometrics(); it.hostSetup(host.vaults.locate(vaultName), guests.size + 1) }
    val outs = guests.mapIndexed { i, g ->
        val (step, qr) = host.setupQrs.next()
        if (step != i + 1) error("setup codes out of order")
        g.scan(qr)
    }
    return outH.next() to outs.map { it.next() }
}

fun twoDeviceTest(net: LocalNet) {
    val pass = "two devices passphrase"

    // ---- a phone hosts a three-device setup ----
    run {
        val g = Device("Pixel S1", net); val h = Device("Pixel S2", net); val i = Device("Pixel S3", net)
        val (oG, outs) = phoneSetup(g, listOf(h, i), "three")
        val hosted = oG as? Outcome.SetupHosted
        val dones = outs.map { it as? Outcome.SetupDone }
        check(hosted != null && hosted.emergency == null && hosted.check == null && dones.map { it?.deviceId } == listOf(2, 3) &&
            dones.all { it != null && !it.twoDevices && it.emergency == null && it.vault != null },
            "phone hosts setup, three devices: host unlocked, guests get ids 2 and 3 and open with the host's partial ($oG / $outs)")
        // The guests' lists, as the app would show them; locked again for the unlocks below.
        dones.forEach { it?.vault?.lock() }
        check(synchronized(h.stages) { h.stages.toList() } == listOf(Stage.WAITING_FOR_OTHER_PHONE, Stage.CREATING_VAULT),
            "phone hosts setup, three devices: the first guest waits for the third device")
        val e = hosted!!.vault.add("three.example", "u", "p3", "")
        hosted.vault.lock()
        val sG = g.stored("three")!!
        check(sG.roster.keys == setOf(1, 2, 3) && sG.deviceId == 1 && membersOf(sG) == listOf(1, 2, 3) && sG.keyUnchecked == null &&
            sG.names[2] == "Pixel S2" && sG.names[3] == "Pixel S3",
            "phone hosts setup, three devices: the host saved roster 1-3, no flag, the guests' names")
        check(h.stored("three")!!.names[1] == "Pixel S1", "phone hosts setup: a guest has the host's name from names")
        check(unlockBoth(h, g, "three") && eventually { h.entry(e.id)?.password == "p3" },
            "phone hosts setup, three devices: guest and host unlock, the host's entry arrives")
        h.lock(); g.lock()
        check(unlockBoth(h, i, "three"), "phone hosts setup, three devices: the two guests unlock together")
        h.lock(); i.lock()
    }

    // ---- a guest too old for two devices (a v2 guest written from the doc) ----
    run {
        val h = Device("Pixel Old Host", net)
        h.setupQrs.clear()
        val out = h.async { h.biometrics(); it.hostSetup(h.vaults.locate("old"), 2) }
        val qr = splitQr(h.setupQrs.next().second).qr
        val c = FrameConnection.connect(net.advertised.getValue("Pixel Old Host"))
        val responder = SessionResponder(qr, SoftwareIdentity(), null)
        c.send(mapOf("t" to "hello", "sid" to hex(readOffer(qr).sessionId), "response" to B64.encode(responder.response())))
        val session = responder.complete(c.receive().bytes("finish"))
        fun sendIn(m: JsonObject) = c.send(mapOf("t" to "s", "c" to B64.encode(session.seal(Json.write(m).toByteArray()))))
        fun nextIn(): JsonObject { while (true) { val f = c.receive(); if (f.type == "s") return Json.parseObject(String(session.open(f.bytes("c")))) } }
        sendIn(mapOf("t" to "confirmed", "name" to "Old Phone"))
        var m: JsonObject
        do { m = nextIn() } while (m.type != "roster")
        // It knows no `devices` and wants ids 1, 2 and 3: it refuses the roster.
        sendIn(mapOf("t" to "error", "reason" to "roster has the wrong devices"))
        val o = out.next()
        check(o == Outcome.Failed(UPDATE_OTHER_DEVICE), "two devices: a guest too old for two devices fails at the roster; the host says to update it ($o)")
        c.close()
    }

    // ---- a phone hosts a two-device setup ----
    val a = Device("Pixel T1", net)
    val b = Device("Pixel T2", net)
    val (oA, outsB) = phoneSetup(a, listOf(b), "two")
    val hosted = oA as? Outcome.SetupHosted ?: error("two-device setup failed: $oA / $outsB")
    val em = hosted.emergency
    val doneB = outsB.singleOrNull() as? Outcome.SetupDone
    check(em != null && em.deviceId().toInt() == EMERGENCY_ID && hosted.check != null && doneB != null && doneB.deviceId == 2 && doneB.twoDevices,
        "two devices: the host holds the key's share in memory, the guest is id 2 ($oA / $outsB)")
    // The guest has the key too (from `done`), in memory: the key's share, id 4, of this vault.
    val emB = doneB!!.emergency
    check(emB != null && emB.deviceId().toInt() == EMERGENCY_ID && emB.vaultPublicKey().contentEquals(em!!.vaultPublicKey()) && doneB.check != null,
        "two devices: the guest's outcome carries the key's share (id 4) of the vault, with its check")
    check(b.stored("two")!!.keyNotChecked(), "two devices: the guest sets the flag \"key not checked\" too")
    check(em!!.vaultPublicKey().size == 97 && listOf(a, b).all { d -> KeyShare.fromBytes(d.stored("two")!!.share).vaultPublicKey().size == 97 },
        "two devices: a P-384 vault key, on both devices and in its key")
    // The connection stays open through the key screens; the guest holds the picture key while it does.
    run {
        val sH = hear(hosted); val sG = hear(doneB)
        check(hosted.link?.isHost == true && doneB.link?.isHost == false && doneB.link.isOpen &&
            doneB.link.picture?.bytes()?.contentEquals(hosted.picture!!.bytes()) == true,
            "two devices: the connection stays open after done, the guest holding the picture key")
        hosted.link!!.close()
        check(eventually { sG.closed } && doneB.link!!.picture == null && !doneB.link.made && !sH.closed &&
            doneB.link.noPictureLine == "Make it on your other device",
            "two devices, live only: the host's key screens end; the guest, with no picture made, drops its picture key: \"No picture was made here\" / \"Make it on your other device\"")
        doneB.link!!.close()
    }
    // The guest ends unlocked, as the host: its share and the key's open the vault here, with no link.
    val openB = doneB.vault
    check(openB != null && !openB.isDecoy && openB.slot.state!!.keyNotChecked(),
        "two devices: the guest opens the vault with the key's share (unlocked, the flag on the open vault)")
    val fromB = openB!!.add("guest.example", "u", "guest-secret", "")
    check(openB.entry(fromB.id)?.password == "guest-secret", "two devices: the guest's open vault reads and writes entries")
    // Saved on my other device: the guest's flag goes, as a passed check clears it, on the open vault's copy too.
    doneB.check!!.savedElsewhere()
    check(b.stored("two")!!.keyUnchecked == null && !openB.slot.state!!.keyNotChecked(),
        "two devices: \"Saved on my other device\" clears the guest's flag")
    emB!!.destroy(); doneB.check!!.close(); openB.lock()
    check(synchronized(b.stages) { b.stages.toList() } == listOf(Stage.CREATING_VAULT),
        "two devices: the guest goes straight to \"Creating vault\" (no \"Now scan with your third device\")")
    val kept = hosted.vault.add("two.example", "u2", "s3cret2", "")
    // The key screens, while the host is unlocked: a QR under a passphrase.
    val qr0 = sealEmergencyKey(em!!, pass, "two")
    em.destroy()
    run {
        val sA = hosted.vault.slot.state!!
        check(sA.roster.keys == setOf(1, 2) && membersOf(sA) == listOf(1, 2, 4) && sA.keyUnchecked == 0u && sA.keyNotChecked() &&
            sA.devices() == listOf(1, 2), "two devices: roster 1 and 2, members 1, 2, 4, the flag \"key not checked\" at epoch 0")
        check(hosted.vault.decoySlot!!.state!!.keyUnchecked == null, "two devices: the decoy slot keeps no flag")
        val sB = b.stored("two")!!
        check(sB.roster.keys == setOf(1, 2) && membersOf(sB) == listOf(1, 2, 4) && sB.keyUnchecked == null,
            "two devices: the guest has the same roster and members, and no flag (saved on the other device)")
        check(throws<NotThisVaultKeyException> { hosted.check!!.check(Emergency.open(decoyEmergencyKey(1u, pass, "two"), pass)) } &&
            hosted.vault.slot.state!!.keyNotChecked(), "two devices: the check refuses a key that isn't this vault's; the flag stays")
        hosted.check!!.check(Emergency.open(qr0, pass))
        check(!hosted.vault.slot.state!!.keyNotChecked(), "two devices: the check passes with the saved key and clears the flag")
        hosted.check!!.close()
        hosted.vault.lock()
        check(a.stored("two")!!.keyUnchecked == null, "two devices: the cleared flag is saved")
    }

    // ---- both unlock; either device and the key open it ----
    check(unlockBoth(b, a, "two") && eventually { b.entry(kept.id)?.password == "s3cret2" && a.entry(fromB.id)?.password == "guest-secret" },
        "two devices: both devices unlock together and each one's entry arrives")
    b.lock(); a.lock()
    for (d in listOf(a, b)) {
        val r = recoverOn(d, qr0, pass, "two")
        check(r.vault.entry(kept.id)?.password == "s3cret2", "two devices: ${d.name} and the key open the vault")
        r.vault.lock()
    }
    // The picture key the setup made: both devices keep the key's share sealed under it.
    val setupPicture = hosted.picture
    check(setupPicture != null && doneB.picture?.bytes()?.contentEquals(setupPicture.bytes()) == true,
        "two devices: the host's done hands the guest the setup's picture key")
    val setupPng = hiddenPng(setupPicture!!)
    for (d in listOf(a, b)) {
        val r = recoverFromPicture(d, setupPng, "two")
        check(r.vault.entry(kept.id)?.password == "s3cret2", "two devices: so does a picture with the setup's picture key hidden in it, with ${d.name}")
        r.vault.lock()
    }

    // ---- export with one guest: the old key is revoked, the check ends it ----
    val (xH, xG) = phoneExport(b, listOf(a), "two", pass)
    val made = xH as? Outcome.EmergencyKeyMade ?: error("two-device export failed: $xH / $xG")
    check(gotQr(xG, made.qr) && made.check != null, "two-device export: one guest, which shows the key too; the host's run ends with the check ($xH / $xG)")
    check(listOf(a, b).all { d -> throws<StaleKeyException> { recoverOn(d, qr0, pass, "two") } }, "two-device export: the old key is revoked")
    val sB1 = b.stored("two")!!
    check(membersOf(sB1) == listOf(1, 2, 4) && sB1.keyNotChecked() && sB1.keyUnchecked == KeyShare.fromBytes(sB1.share).epoch() &&
        a.stored("two")!!.keyUnchecked == null, "two-device export: members 1, 2, 4 again; the host's flag at the new epoch")
    check(throws<NotThisVaultKeyException> { made.check!!.check(Emergency.open(qr0, pass)) }, "two-device export: the check refuses the old key")
    made.check!!.check(Emergency.open(made.qr, pass))
    made.check!!.close()
    check(!b.stored("two")!!.keyNotChecked(), "two-device export: the check clears the flag")
    val qr1 = made.qr
    check(recoverOn(a, qr1, pass, "two").also { it.vault.lock() }.vault.isDecoy.not(), "two-device export: the new key and the guest open it")

    // ---- the same export from the decoy vault: one scan, a check that passes, nothing saved ----
    run {
        val before = listOf(a, b).map { epochsOf(it, "two") }
        val (dH, dG) = phoneExport(a, listOf(b), "not the name", pass)
        val dm = dH as? Outcome.EmergencyKeyMade ?: error("decoy two-device export failed: $dH / $dG")
        check(gotQr(dG, dm.qr) && dm.check != null, "decoy two-device export: the same screens, with the check")
        dm.check!!.check(Emergency.open(dm.qr, pass))
        check(throws<NotThisVaultKeyException> { dm.check!!.check(Emergency.open(qr0, pass)) }, "decoy two-device export: the check answers as in the vault")
        dm.check!!.close()
        check(listOf(a, b).map { epochsOf(it, "two") } == before && a.stored("two")!!.keyUnchecked == null && a.decoyStored()!!.keyUnchecked == null,
            "decoy two-device export: nothing saved, no flag anywhere")
        // As a picture: its picture passes its check and opens nothing.
        val (pH, pG) = phoneExport(a, listOf(b), "not the name", null)
        val dp = pH as? Outcome.EmergencyPictureMade ?: error("decoy two-device picture export failed: $pH / $pG")
        val dg = pG as? Outcome.EmergencyPictureMade
        check(dg != null && dg.check != null && dp.check != null && dg.picture.bytes().contentEquals(dp.picture.bytes()),
            "decoy two-device picture export: the same screens on both, each with the check, the guest handed the decoy picture key")
        // The same messages as in the vault: the picture made on the guest, its check passed there.
        val hH = hear(dp); val hG = hear(dg)
        val gPng = makePicture(dg!!.link!!)
        check(runCatching { dg.check!!.check(keyOfPicture(gPng)) }.isSuccess, "decoy two-device picture export: the guest's picture passes the guest's check")
        dg.link.keyChecked()
        check(eventually { hH.made.toList() == listOf(b.name to true) && hH.checked.toList() == listOf(b.name) } && hG.made.isEmpty() && dp.link!!.dropped,
            "decoy two-device picture export: picture_made and key_checked reach the host as in the vault")
        dp.link!!.close()
        check(eventually { hG.closed }, "decoy two-device picture export: the host's Done closes the guest's connection")
        dg.link.close(); dg.check!!.close()
        val dPng = hiddenPng(dp.picture)
        check(runCatching { dp.check!!.check(keyOfPicture(dPng)) }.isSuccess &&
            throws<NotThisVaultKeyException> { dp.check!!.check(keyOfPicture(hiddenPng(HiddenPicture()))) } &&
            throws<StaleKeyException> { recoverFromPicture(a, dPng, "two") },
            "decoy two-device picture export: its picture passes its check and opens nothing")
        dp.check!!.close()
        check(listOf(a, b).map { epochsOf(it, "two") } == before, "decoy two-device picture export: nothing saved")
    }

    // ---- Add device with both: three devices, the key revoked ----
    val c = Device("Pixel T3", net)
    val (aH, aS, aN) = phoneAddDevice(a, b, c, "two")
    check(aH == Outcome.AddedDevice(3) && aS is Outcome.Added && aN == Outcome.AddedHere(3),
        "two devices, Add device: the new device takes id 3 ($aH / $aS / $aN)")
    check(listOf(a, b, c).all { d -> d.stored("two")!!.let { it.roster.keys == setOf(1, 2, 3) && membersOf(it) == listOf(1, 2, 3) && !it.keyNotChecked() } },
        "two devices, Add device: three devices now, members 1, 2, 3")
    check(listOf(a, b, c).all { d -> throws<StaleKeyException> { recoverOn(d, qr1, pass, "two") } }, "two devices, Add device: the key is revoked")
    check(unlockBoth(c, b, "two") && eventually { c.entry(kept.id) != null }, "two devices, Add device: the new device unlocks")
    c.lock(); b.lock()

    // ---- recovery in a two-device vault, then an export makes it a two-device vault with a key ----
    val d = Device("Pixel R1", net)
    val e = Device("Pixel R2", net)
    val (oD, outsE) = phoneSetup(d, listOf(e), "rec")
    val hd = oD as? Outcome.SetupHosted ?: error("second two-device setup failed: $oD")
    // The guest's key screens end at once: its key's share and the vault it opened go.
    (outsE.single() as? Outcome.SetupDone)?.let { it.link?.close(); it.emergency?.destroy(); it.check?.close(); it.vault?.lock() }
    hd.link?.close()
    val recKept = hd.vault.add("rec.example", "r", "rpw", "")
    val qrR = sealEmergencyKey(hd.emergency!!, pass, "rec")
    hd.emergency!!.destroy(); hd.check!!.close(); hd.vault.lock()
    // The host's entry reaches the other device at their first unlock together.
    run {
        check(unlockBoth(e, d, "rec") && eventually { e.entry(recKept.id) != null }, "two devices, recovery: the vault is on both")
        e.lock(); d.lock()
    }
    // d is lost: e and the key.
    val f = Device("Pixel R3", net)
    val (_, rH, rN) = addWithKey(e, qrR, pass, f, "rec")
    check(rH == Outcome.AddedDevice(1) && rN == Outcome.AddedHere(1), "two devices, recovery: the new device takes id 1 ($rH / $rN)")
    val sE = e.stored("rec")!!
    check(sE.roster.keys == setOf(1, 2) && membersOf(sE) == listOf(1, 2, 3) && sE.devices() == listOf(1, 2),
        "two devices, recovery: two devices again, no key")
    check(unlockBoth(f, e, "rec") && eventually { f.entry(recKept.id)?.password == "rpw" }, "two devices, recovery: the new device unlocks")
    f.lock(); e.lock()
    val (yH, yG) = phoneExport(f, listOf(e), "rec", null)
    val pic = yH as? Outcome.EmergencyPictureMade ?: error("export after recovery failed: $yH / $yG")
    val gPic = yG as? Outcome.EmergencyPictureMade
    check(gPic != null && gPic.check != null && pic.check != null && listOf(e, f).all { membersOf(it.stored("rec")) == listOf(1, 2, 4) },
        "two devices, recovery: the next export (both devices) makes it a two-device vault with a key; the guest shows the picture choice too")
    check(f.stored("rec")!!.keyNotChecked() && e.stored("rec")!!.keyUnchecked == null, "two-device picture export: the host keeps the flag \"key not checked\"")
    // The picture made on the guest, which then runs the check; a pass there clears the host's flag.
    val hF = hear(pic) { pic.check!!.savedElsewhere() }
    val hE = hear(gPic)
    val png = makePicture(gPic!!.link!!)
    check(eventually { hF.made.toList() == listOf(e.name to true) } && pic.link!!.dropped && !gPic.link.dropped,
        "two-device picture export: picture_made from the guest reaches the host, which drops its picture key (\"Picture key made on ${e.name}\", Check key)")
    gPic.check!!.check(keyOfPicture(png))
    gPic.link.keyChecked()
    check(eventually { hF.checked.toList() == listOf(e.name) && !f.stored("rec")!!.keyNotChecked() } && hE.checked.isEmpty(),
        "key_checked: the guest's passed check reaches the host, which clears its flag (\"Checked on ${e.name}\")")
    // The host's check reads the saved picture back too, with no picture key in memory.
    pic.check!!.check(keyOfPicture(png))
    pic.link!!.close()
    check(eventually { hE.closed }, "two-device picture export: the host's key screens end and close the guest's connection")
    gPic.link.close(); gPic.check!!.close()
    val rr = recoverFromPicture(e, png, "rec")
    check(rr.vault.entry(recKept.id)?.password == "rpw", "two devices, recovery: the new picture key, made on the guest, opens it")
    rr.vault.lock()
    pic.check!!.close()
}

/** An export's guest got the host's QR [qr] to show, with no check (the host runs it). */
private fun gotQr(o: Outcome, qr: String) = o is Outcome.EmergencyKeyMade && o.qr == qr && o.check == null

/** What a picture key's link heard ("The picture on every device"); [onChecked] does what the app does with `key_checked`. */
class Heard(private val onChecked: (String) -> Unit = {}) : PictureLink.Listener {
    val made = java.util.concurrent.CopyOnWriteArrayList<Pair<String, Boolean>>()
    val checked = java.util.concurrent.CopyOnWriteArrayList<String>()
    @Volatile var closed = false
    /** The pictures that came whole and checked: who made each, its n, its PNG. */
    val pictures = java.util.concurrent.CopyOnWriteArrayList<Triple<String, Int, ByteArray>>()
    override fun onPicture(by: String, n: Int, png: ByteArray, pixels: PictureLink.Pixels) { pictures += Triple(by, n, png) }
    override fun onPictureMade(by: String, dropped: Boolean) { made += by to dropped }
    override fun onKeyChecked(by: String) { checked += by; onChecked(by) }
    override fun onClosed() { closed = true }
    /** Each `n` every device had (`picture_everywhere`, or the host's own count), in order. */
    val everywhere = java.util.concurrent.CopyOnWriteArrayList<Int>()
    override fun onEverywhere(n: Int) { everywhere += n }
}

/** The picture key's link an outcome carries. */
fun linkOf(o: Outcome?): PictureLink? = when (o) {
    is Outcome.EmergencyPictureMade -> o.link
    is Outcome.SetupHosted -> o.link
    is Outcome.SetupDone -> o.link
    else -> null
}

/** Starts [o]'s link with a [Heard] (as the app does when its key screens begin), reading pictures as Choose image does. */
fun hear(o: Outcome?, onChecked: (String) -> Unit = {}): Heard = Heard(onChecked).also { linkOf(o)!!.start(it, ::pixelsOf) }

/** A picture file's pixels as opaque RGBA (the app's PictureCodec.rgba), or null. */
fun pixelsOf(file: ByteArray): PictureLink.Pixels? {
    val img = javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(file)) ?: return null
    val rgba = ByteArray(img.width * img.height * 4)
    for (y in 0 until img.height) for (x in 0 until img.width) {
        val p = img.getRGB(x, y); val i = (y * img.width + x) * 4
        rgba[i] = (p shr 16).toByte(); rgba[i + 1] = (p shr 8).toByte(); rgba[i + 2] = p.toByte(); rgba[i + 3] = -1
    }
    return PictureLink.Pixels(rgba, img.width, img.height)
}

/**
 * A picture made on [link]'s device: `hide` (gallery picture [index]), as
 * the picture key's screen does, then sent whole to the other devices; its PNG.
 */
fun makePicture(link: PictureLink, index: Int = 1): ByteArray {
    val key = link.startHiding() ?: error("no picture key here")
    val png = try { hiddenPng(key, index).also { link.hidden(true) } } catch (e: Throwable) { link.hidden(false); throw e }
    link.sendPicture(png)
    return png
}

/** [heard] got exactly [want] (by, n, the PNG byte for byte), in order. */
fun gotPictures(heard: Heard, vararg want: Triple<String, Int, ByteArray>): Boolean =
    heard.pictures.size == want.size && heard.pictures.zip(want).all { (g, w) -> g.first == w.first && g.second == w.second && g.third.contentEquals(w.third) }

/** The key read back from [png] is [key]. */
fun picturesKey(png: ByteArray, key: HiddenPicture): Boolean = keyOfPicture(png).let { k -> try { k.isKeyOf(key) } finally { k.destroy() } }

/**
 * The picture on every device (APP-PROTOCOL.md): the device that makes the
 * picture sends it whole, in pieces, after `picture_made`; the host passes
 * each piece on; the others show it once it checks against their picture key.
 */
fun pictureSentTest(net: LocalNet) {
    val a = Device("Pixel S1", net); val b = Device("Pixel S2", net); val c = Device("Pixel S3", net)
    val (oA, outs) = phoneSetup(a, listOf(b, c), "pics")
    (oA as? Outcome.SetupHosted)?.let { it.vault.lock(); it.link?.close(); it.check?.close(); it.emergency?.destroy() }
    outs.forEach { o -> (o as? Outcome.SetupDone)?.let { it.vault?.lock(); it.link?.close(); it.check?.close(); it.emergency?.destroy() } }
    check(oA is Outcome.SetupHosted && outs.all { it is Outcome.SetupDone }, "picture sent: a vault on three phones ($oA / $outs)")

    /** A picture export hosted by [host]: the host's outcome, then each guest's. */
    fun pictureExport(host: Device, guests: List<Device>, vaultName: String): List<Outcome.EmergencyPictureMade> =
        phoneExport(host, guests, vaultName, null).map { it as? Outcome.EmergencyPictureMade ?: error("picture export failed: $it") }

    // ---- made on the host: each guest gets it whole ----
    run {
        val (h, g1, g2) = pictureExport(a, listOf(b, c), "pics")
        val key = h.picture
        val hH = hear(h); val h1 = hear(g1); val h2 = hear(g2)
        val png = makePicture(h.link!!)
        check(png.size > PictureLink.PIECE, "picture sent: the test picture takes more than one piece (${png.size} bytes)")
        check(eventually(30_000) { gotPictures(h1, Triple(a.name, 1, png)) && gotPictures(h2, Triple(a.name, 1, png)) } && hH.pictures.isEmpty(),
            "picture sent, made on the host: both guests get it whole, byte for byte, as n 1; the maker gets nothing back")
        check(g1.link!!.dropped && g2.link!!.dropped && picturesKey(h1.pictures[0].third, key),
            "picture sent: what came holds the guests' picture key (isKeyOf)")
        check(eventually(30_000) { listOf(hH, h1, h2).all { it.everywhere == listOf(1) } && listOf(h, g1, g2).all { it.link!!.settled } },
            "picture sent: once both guests have it (picture_got), the host says picture_everywhere: Done shows on all three")
        // Choose another picture: n + 1 replaces it.
        val png2 = makePicture(h.link, 2)
        check(!png2.contentEquals(png) && eventually(30_000) {
            gotPictures(h1, Triple(a.name, 1, png), Triple(a.name, 2, png2)) && gotPictures(h2, Triple(a.name, 1, png), Triple(a.name, 2, png2))
        }, "picture sent: Choose another picture on the host sends it again as n 2, which the guests show in its place")
        check(eventually(30_000) { listOf(hH, h1, h2).all { it.everywhere == listOf(1, 2) } && listOf(h, g1, g2).all { it.link!!.settled } },
            "picture sent: Done waits again, until every device has n 2")
        h.link.close()
        check(eventually { h1.closed && h2.closed }, "picture sent: the host's Done closes both connections")
        g1.link!!.close(); g2.link!!.close()
    }

    // ---- made on a guest: the host shows it, and passes it on to the other guest ----
    run {
        val (h, g1, g2) = pictureExport(b, listOf(c, a), "pics")
        val key = h.picture
        val hH = hear(h); val h1 = hear(g1); val h2 = hear(g2)
        val png = makePicture(g2.link!!) // a, a guest
        check(eventually(30_000) { gotPictures(hH, Triple(a.name, 1, png)) && gotPictures(h1, Triple(a.name, 1, png)) } && h2.pictures.isEmpty(),
            "picture sent, made on a guest: the host and, through it, the other guest get it whole as n 1")
        check(picturesKey(hH.pictures[0].third, key) && picturesKey(h1.pictures[0].third, key), "picture sent through the host: it checks against the picture key")
        check(eventually(30_000) { listOf(hH, h1, h2).all { it.everywhere == listOf(1) } && listOf(h, g1, g2).all { it.link!!.settled } },
            "picture sent through the host: the maker, a guest, waits too until the host says every device has it")
        val png2 = makePicture(g2.link, 3)
        check(eventually(30_000) { hH.pictures.size == 2 && h1.pictures.size == 2 } &&
            gotPictures(h1, Triple(a.name, 1, png), Triple(a.name, 2, png2)) && gotPictures(hH, Triple(a.name, 1, png), Triple(a.name, 2, png2)),
            "picture sent through the host: n 2 replaces it on both")
        h.link!!.close()
        g1.link!!.close(); g2.link.close()
        val r = recoverFromPicture(c, png2, "pics")
        check(!r.vault.isDecoy, "picture sent: the picture that came opens the vault"); r.vault.lock()
    }

    // ---- the decoy vault: the same messages ----
    run {
        val before = listOf(a, b, c).map { epochsOf(it, "pics") }
        val (h, g1, g2) = pictureExport(c, listOf(a, b), "not the name")
        val key = h.picture
        val hH = hear(h); val h1 = hear(g1); val h2 = hear(g2)
        val png = makePicture(g1.link!!) // a, a guest
        check(eventually(30_000) { gotPictures(hH, Triple(a.name, 1, png)) && gotPictures(h2, Triple(a.name, 1, png)) } && h1.pictures.isEmpty() &&
            picturesKey(png, key), "picture sent, decoy vault: the host and the other guest get the decoy picture the same way")
        h.link!!.close(); g1.link.close(); g2.link!!.close()
        check(listOf(a, b, c).map { epochsOf(it, "pics") } == before, "picture sent, decoy vault: nothing saved")
    }

    // ---- what a receiver drops: a seq skipped or repeated, another key, another device ----
    run {
        val key = HiddenPicture()
        val png = hiddenPng(key)
        val inbox = LinkedBlockingQueue<Any>()
        val host = Any()
        val link = PictureLink("Pixel S9", key, inbox, { it as? PictureLink.Incoming }, listOf(PictureLink.Peer(host, {}, {})),
            isHost = false, setup = false, hostName = "Mac")
        val heard = Heard()
        link.start(heard, ::pixelsOf)
        fun put(m: JsonObject) = inbox.put(PictureLink.Incoming(host, m))
        fun pieces(by: String, n: Int, file: ByteArray, seqs: List<Int>? = null) {
            val count = (file.size + PictureLink.PIECE - 1) / PictureLink.PIECE
            val order = seqs ?: (0 until count).toList()
            for ((i, seq) in order.withIndex()) {
                val from = seq * PictureLink.PIECE
                put(mapOf("t" to "picture", "by" to by, "n" to n.toLong(), "seq" to seq.toLong(), "last" to (i == order.size - 1),
                    "data" to B64.encode(file.copyOfRange(from, minOf(file.size, from + PictureLink.PIECE)))))
            }
        }
        val count = (png.size + PictureLink.PIECE - 1) / PictureLink.PIECE
        pieces("Mac", 1, png) // before picture_made: not this device's to show
        put(mapOf("t" to "picture_made", "by" to "Mac"))
        pieces("Mac", 2, png, listOf(0) + (2 until count)) // a seq skipped
        pieces("Mac", 3, png, listOf(0, 0) + (1 until count)) // a seq repeated
        pieces("Pixel S7", 4, png) // another device than the one that made it first
        pieces("Mac", 5, hiddenPng(HiddenPicture())) // another key
        pieces("Mac", 6, png)
        pieces("Mac", 5, png) // older than the one shown
        check(count > 1 && eventually(30_000) { heard.pictures.isNotEmpty() } && Thread.sleep(500).let { true } && gotPictures(heard, Triple("Mac", 6, png)),
            "picture received: a seq skipped or repeated, another device's, another key's, or an older n is dropped; only the whole picture of the key shows (${heard.pictures.map { it.second }})")
        link.close()
    }
}

// ------------------------------------------------------- rename hosted by a phone

/** Rename vault on [host]: each of [guests] scans the next code. Returns the host's outcome, then each guest's. */
fun phoneRename(host: Device, guests: List<Device>, vaultName: String, newName: String): List<Outcome> {
    host.renameQrs.clear()
    val outH = host.async { host.biometrics(); it.renameVault(host.vaults.locate(vaultName), newName) }
    val outs = guests.mapIndexed { i, g ->
        val (step, qr) = host.renameQrs.next()
        if (step != i + 1) error("rename codes out of order")
        g.scan(qr)
    }
    return settle(listOf(outH.next()) + outs.map { it.next() })
}

/** Rename vault hosted by a phone (APP-UI.md "Where each feature exists": every platform hosts). */
fun phoneRenameTest(net: LocalNet) {
    val a = Device("Pixel N1", net); val b = Device("Pixel N2", net); val c = Device("Pixel N3", net)
    val (oA, outs) = phoneSetup(a, listOf(b, c), "alpha")
    (oA as? Outcome.SetupHosted)?.vault?.lock()
    outs.forEach { (it as? Outcome.SetupDone)?.vault?.lock() }
    check(oA is Outcome.SetupHosted && outs.all { it is Outcome.SetupDone }, "phone rename: a vault \"alpha\" on three phones ($oA / $outs)")
    check(unlockBoth(a, b, "alpha"), "phone rename: two phones unlock")
    val kept = a.vault!!.add("rename.example", "rn", "r3name", "")
    check(eventually { b.entry(kept.id) != null }, "phone rename: a login reaches the other phone")
    a.lock(); b.lock()
    val before = listOf(a, b, c).map { it.stored("alpha")!! }
    val slots = listOf(a, b, c).map { it.store.slotCount }

    listOf(a, b, c).forEach { it.joins.clear() }
    val r = phoneRename(a, listOf(b, c), "alpha", "  Beta ")
    check(r.all { it is Outcome.Renamed && it.newName == "beta" } && a.vault == null, "phone rename: host and both guests end with Renamed and the new name ($r)")
    // The third phone was not part of the sync above: open, with what it holds.
    check(lastOpened.size == 3 && lastOpened.all { it != null && it.name == "beta" && !it.isDecoy } &&
        lastOpened.take(2).all { kept.id in it!!.entries },
        "phone rename: all three end with the vault open under its new name ($lastOpened)")
    // The joining steps (APP-UI.md "Joining"): the host starts with itself, every device ends with all three.
    check(a.joins.first().stepsDone() == 1 && a.joins.first().steps()[0].title == "Pixel N1" &&
        listOf(a, b, c).all { d -> d.joins.last().stepsDone() == 3 && d.joins.last().steps().map { it.title } == listOf("Pixel N1", "Pixel N2", "Pixel N3") },
        "phone rename: the steps tick each device by name (${a.joins} / ${b.joins.last()} / ${c.joins.last()})")
    check(listOf(a, b, c).withIndex().all { (i, d) ->
        val now = d.stored("beta")
        now != null && now.vault.contentEquals(before[i].vault) && now.share.contentEquals(before[i].share) && now.deviceId == before[i].deviceId &&
            d.stored("alpha") == null && d.store.slotCount == slots[i]
    }, "phone rename: every phone has the vault under the new name only, with the same share and id, and no extra slot")
    check(unlockBoth(c, a, "beta") && !a.vault!!.isDecoy && eventually { a.entry(kept.id)?.password == "r3name" },
        "phone rename: an unlock under the new name opens the vault with its logins")
    a.lock(); c.lock()

    // ---- two-device vault: one guest ----
    val d = Device("Pixel N4", net); val e = Device("Pixel N5", net)
    val (oD, outsD) = phoneSetup(d, listOf(e), "pair")
    (oD as? Outcome.SetupHosted)?.vault?.lock()
    outsD.forEach { (it as? Outcome.SetupDone)?.vault?.lock() }
    (oD as? Outcome.SetupHosted)?.check?.close()
    val r2 = phoneRename(e, listOf(d), "pair", "couple")
    check(r2.all { it is Outcome.Renamed } && d.stored("couple") != null && e.stored("couple") != null && d.stored("pair") == null && e.stored("pair") == null,
        "phone rename, two devices: one code, both move ($r2)")
}

// ------------------------------------------------------- Recent across devices

/** Recent (APP-UI.md "Long lists") lists what was opened on any device of the vault. */
fun recentSyncTest(net: LocalNet) {
    val hub = net.hub("Recent Mac")
    val a = Device("Pixel R1", net); val b = Device("Pixel R2", net)
    check(setupVault(hub, a, b, "main") && unlockBoth(a, b), "recent: two phones unlocked and linked")
    val x = a.vault!!.add("x.example", "x", "x-pass", "")
    val y = a.vault!!.add("y.example", "y", "y-pass", "")
    check(eventually { b.entry(x.id) != null && b.entry(y.id) != null }, "recent: two logins on both")
    check(a.entries().none { it.id.startsWith("vulti-recent-") }, "recent: no record shows as an entry")
    // An added entry counts as a use (APP-UI.md "Recent"): open x in a later second than
    // their adding, so x is clearly on top and B's open of y below is not "the top one again".
    Thread.sleep(1100)

    a.vault!!.noteUsed(x.id)
    check(a.vault!!.shareRecent(), "recent: an open on A writes A's record")
    check(eventually { b.vault!!.recent.containsKey(x.id) }, "recent: B's Recent lists what A opened")
    check(!a.vault!!.shareRecent(), "recent: nothing new opened, nothing written")
    a.vault!!.noteUsed(x.id)
    check(!a.vault!!.shareRecent(), "recent: reopening the top entry writes nothing")

    Thread.sleep(1100) // a later second
    b.vault!!.noteUsed(y.id)
    check(b.vault!!.shareRecent(), "recent: an open on B writes B's record")
    check(eventually { val r = a.vault!!.recent; (r[y.id] ?: 0) > (r[x.id] ?: 0) }, "recent: A's Recent has B's open on top")
    // A login used while locked, taken in at the next unlock: shared, not kept to this device.
    a.vault!!.noteUsedAt(mapOf(x.id to System.currentTimeMillis() / 1000 + 5))
    check(a.vault!!.shareRecent(), "recent: a use taken in while unlocked writes A's record")
    check(eventually { val r = b.vault!!.recent; (r[x.id] ?: 0) > (r[y.id] ?: 0) }, "recent: B lists A's taken-in use on top")
    check(b.entries().none { it.id.startsWith("vulti-recent-") } && a.entries().size == b.entries().size,
        "recent: the records stay out of both lists")

    // Last used outlives Recent's 20 (APP-UI.md "Entry detail"): A never opened y, B did.
    val yUsed = b.vault!!.lastUsed(y.id)
    check(yUsed != null && eventually { a.vault!!.lastUsed(y.id) == yUsed }, "last used: both know when y was last used")
    val more = (0 until 21).map { a.vault!!.add("m$it.example", "m", "m-pass", "") }
    val base = System.currentTimeMillis() / 1000 + 10
    a.vault!!.noteUsedAt(more.withIndex().associate { (i, e) -> e.id to base + i })
    check(a.vault!!.shareRecent(), "last used: 21 more uses on A written")
    check(eventually { a.vault!!.contents.recent.none { it.id == y.id } && a.vault!!.contents.recent.size == 20 },
        "last used: y has left the vault's Recent of 20")
    check(a.vault!!.lastUsed(y.id) == yUsed && eventually { b.vault!!.contents.lastUsed.any { it.id == more[20].id } },
        "last used: y keeps its last use, and B has A's newest")
    a.vault!!.notePreviousUse(y.id)
    a.vault!!.noteUsed(y.id)
    check(a.vault!!.usedBefore[y.id] == yUsed, "last used: the detail shows the use before this open")
    a.vault!!.notePreviousUse(y.id)
    check(a.vault!!.usedBefore[y.id] == yUsed, "last used: back on the detail within a minute shows the same")
    val noon = 1_764_676_800L // 2 Dec 2025 12:00 UTC
    val utc = java.util.TimeZone.getTimeZone("UTC")
    check(lastUsedText(noon - 3600, noon, utc).startsWith("today ") && lastUsedText(noon - 86_400, noon, utc).startsWith("yesterday ")
        && !lastUsedText(noon - 3 * 86_400, noon, utc).startsWith("yesterday"), "last used: today, yesterday, then the day")

    // An open past the approval window: the quick store takes the new Recent with the key answers it has.
    val w = a.vault!!.add("w.example", "w", "w-pass", "")
    a.rebuildQuick()
    Thread.sleep(2_200)
    // Later than the uses the last-used checks put ahead of now.
    a.vault!!.noteUsedAt(mapOf(w.id to System.currentTimeMillis() / 1000 + 600))
    a.quick.noteEntries(a.vault!!.vaultBytes, a.entries(), a.vault)
    check(a.quick.rebuildIfApproved() && !a.quick.isDirty, "recent: past the window, an open marks the quick store with no key operation (no prompt)")
    a.biometrics()
    check(a.quick.find("w.example").firstOrNull()?.recent == true, "recent: a locked Get marks what was opened")
    Thread.sleep(2_200)
    a.vault!!.add("z.example", "z", "z-pass", "")
    a.quick.noteEntries(a.vault!!.vaultBytes, a.entries(), a.vault)
    check(a.quick.isDirty && !a.quick.needsApproval, "quick: noted but not yet tried: no prompt")
    check(!a.quick.rebuildIfApproved() && a.quick.isDirty, "recent: a new site still waits for an approval")
    check(a.quick.needsApproval, "quick: a rebuild that needed the key asks for an approval")
    // A sync noted again meanwhile (same contents): still the new site's approval, asked once more only after a try.
    a.quick.noteEntries(a.vault!!.vaultBytes, a.entries(), a.vault)
    check(a.quick.isDirty && !a.quick.needsApproval, "quick: a sync noted after the refusal waits for its own try")
    // An edit of a site the store has: past the window, no approval either.
    a.biometrics(); check(a.quick.rebuildIfApproved() && !a.quick.isDirty, "quick: the new site, under an approval")
    Thread.sleep(2_200)
    a.vault!!.edit(a.entry(w.id)!!, "w.example", "w", "w-pass-2", "", true)
    a.quick.noteEntries(a.vault!!.vaultBytes, a.entries(), a.vault)
    check(!a.quick.needsApproval, "quick: an edit of a known site is no reason to ask")
    a.quick.rebuildIfApproved()
    check(!a.quick.isDirty && !a.quick.needsApproval, "quick: past the window, an edit of a known site rebuilds with no prompt")
    a.biometrics()
    check(a.quick.find("w.example").firstOrNull()?.password == "w-pass-2", "quick: and a locked Get finds the new password")
    // A login used from a locked Get keeps its mark after Android ends the app.
    a.vault!!.add("v.example", "v1", "v1-pass", ""); a.vault!!.add("v.example", "v2", "v2-pass", "")
    a.rebuildQuick()
    val before = QuickTier(a.vaults, a.key, authWindowMs = 2_000, publicKey = { a.key.publicKey })
    a.key.authenticate(); before.approved()
    check(before.find("v.example").map { it.username to it.recent } == listOf("v1" to false, "v2" to false), "recent: two logins, neither recent")
    before.used("v.example", "v2")
    val sealed = a.store.lockedRecent
    check(sealed != null && "v.example" !in String(sealed, Charsets.ISO_8859_1), "recent: the use is kept sealed")
    val after = QuickTier(a.vaults, a.key, authWindowMs = 2_000, publicKey = { a.key.publicKey })
    a.key.authenticate(); after.approved()
    check(after.find("v.example").map { it.username to it.recent } == listOf("v2" to true, "v1" to false),
        "recent: after a restart, the next locked Get lists the used login first, marked")
    after.used("v.example", "v1")
    val third = QuickTier(a.vaults, a.key, authWindowMs = 2_000, publicKey = { a.key.publicKey })
    a.key.authenticate(); third.approved()
    check(third.find("v.example").map { it.username to it.recent } == listOf("v1" to true, "v2" to true),
        "recent: and a later use adds to it, newest first")

    // Fill in apps: the link is kept sealed, opened under an approval that the lookup still has, and gone with the vault.
    val shop = AppCaller("com.v.app", "V", listOf("ab".repeat(32)))
    val linker = QuickTier(a.vaults, a.key, authWindowMs = 2_000, publicKey = { a.key.publicKey })
    check(linker.appSiteKnown(shop, null) == null, "app links: none yet")
    linker.linkApp(shop, "www.v.example")
    val note = a.store.appLinks
    check(note != null && String(note, Charsets.ISO_8859_1).let { "v.example" !in it && "com.v.app" !in it }, "app links: kept sealed")
    val later = QuickTier(a.vaults, a.key, authWindowMs = 2_000, publicKey = { a.key.publicKey })
    check(later.appSiteKnown(shop, null) == null, "app links: after a restart, not known without the key")
    later.linkApp(AppCaller("com.w.app", "W", listOf("ab".repeat(32))), "w.example")
    check(note.contentEquals(a.store.appLinks), "app links: links not read yet are never written over")
    a.key.authenticate(); later.approved()
    check(later.appSite(shop, null) == "v.example" && later.lookup("v.example").size == 2, "app links: opened and looked up under one approval")
    check(later.appSite(AppCaller("com.v.app", "V", listOf("cd".repeat(32))), null) == null, "app links: not for a copy signed by someone else")
    a.store.saveAppLinks(null)
    check(later.appSiteKnown(shop, null) == null, "app links: gone from disk, gone from memory")


    // A card added while unlocked: the store is rebuilt, and a locked Get finds it by its title and by "card".
    a.rebuildQuick()
    Thread.sleep(2_200) // past the window: the sync's own rebuild waits, so the check sees what the add marked
    a.vault!!.addItem("card", "Southbank Visa", mapOf("cardholder" to "J Doe", "number" to "4111111111111111", "expiry" to "12/29"), "")
    a.biometrics()
    a.quick.noteEntries(a.vault!!.vaultBytes, a.entries(), a.vault)
    check(a.quick.isDirty && a.quick.rebuildIfApproved(), "cards: a new card rebuilds the quick store")
    a.biometrics()
    val southbank = a.quick.find("southbank visa")
    a.biometrics()
    val any = a.quick.find("card")
    check(southbank.singleOrNull()?.card?.number == "4111111111111111" && any.any { it.card != null },
        "cards: a locked Get finds it by its title and by \"card\" (${southbank.size}, ${any.size})")
    val card = a.entries().first { it.item?.title == "Southbank Visa" }
    a.vault!!.noteUsedAt(mapOf(card.id to System.currentTimeMillis() / 1000 + 900))
    a.quick.noteEntries(a.vault!!.vaultBytes, a.entries(), a.vault)
    a.biometrics()
    check(a.quick.isDirty && a.quick.rebuildIfApproved(), "cards: opening one rebuilds the store with its mark")
    a.biometrics()
    check(a.quick.find("southbank visa").singleOrNull()?.recent == true, "cards: a locked Get marks the card opened")
    // IDs, Wi-Fi, notes and SSH keys (SPEC.md 6.25).
    Thread.sleep(2_200)
    a.vault!!.addItem("wifi", "Home", mapOf("ssid" to "HomeNet", "password" to "w1f1"), "")
    a.vault!!.addItem("ssh", "Server", mapOf("private_key" to "-----BEGIN OPENSSH PRIVATE KEY-----x", "public_key" to "ssh-ed25519 AAAA"), "")
    a.biometrics()
    a.quick.noteEntries(a.vault!!.vaultBytes, a.entries(), a.vault)
    check(a.quick.isDirty && a.quick.rebuildIfApproved(), "items: a new Wi-Fi network and SSH key rebuild the quick store")
    a.biometrics()
    val wifi = a.quick.find("wifi").singleOrNull()
    a.biometrics()
    val ssh = a.quick.find("server").singleOrNull()
    check(wifi?.item?.fields?.get("password") == "w1f1" && ssh?.item?.fields?.get("public_key") == "ssh-ed25519 AAAA" &&
        ssh.item?.fields?.containsKey("private_key") == false,
        "items: a locked Get finds them, an SSH key with its public key only")

    a.vault!!.delete(a.entry(x.id)!!)
    check(eventually { !b.vault!!.recent.containsKey(x.id) || b.vault!!.contents.recent.none { it.id == x.id } },
        "recent: a deleted entry leaves the synced Recent")
    a.lock(); b.lock()
}

// ------------------------------------------------------- one-device vaults

/**
 * One-device vaults (SPEC.md 6.27, APP-PROTOCOL.md "Setup on one device"):
 * made alone with no network, nothing saved until the code and the key are checked, the
 * QR code (4) and the picture key (5) each opening the vault on that device,
 * another vault's key refused, a wrong name opening the decoy, and Add device
 * with the picture key, which makes it a two-device vault and spends the code and the key.
 */
fun oneDeviceTest(net: LocalNet) {
    val vault = "solo vault"
    val pass = "copper lantern 42"
    check(SPARE_ID == spareKeyId().toInt(), "one device: the picture key is id 5")
    val m = Device("Pixel Solo", net)
    m.biometrics()
    val a = OneDevice.prepare(m.vaults.locate(vault), ownIdentity(m.identity))
    check(m.stored(vault) == null, "one device: prepared but not saved, so leaving now leaves nothing behind")
    check(membersOf(VaultState(a.share.toBytes(), a.roster, a.vault.toBytes(), a.log.toBytes())) == listOf(1, EMERGENCY_ID, SPARE_ID) &&
        a.share.isOneDevice() && a.roster.keys == setOf(1),
        "one device: members 1, 4 and 5; the roster is this device alone")
    check(a.qrKey.deviceId().toInt() == EMERGENCY_ID && a.pictureKey.deviceId().toInt() == SPARE_ID &&
        a.qrKey.vaultPublicKey().contentEquals(a.share.vaultPublicKey()) && a.pictureKey.vaultPublicKey().contentEquals(a.share.vaultPublicKey()),
        "one device: the QR code's share (4) and the picture key's (5), with the same vault key")

    // The keys as the screens make them, and the checks that end those screens.
    var qr = a.qr(pass, a.vaultName)
    var png = hiddenPng(a.picture)
    fun pictureKey(file: ByteArray): EmergencyKey = keyOfPicture(file)
    check(a.share.sealedKey() != null, "one device: this device's share keeps the picture key's share sealed under the picture key")
    check(a.keyId(Emergency.open(qr, pass)) == EMERGENCY_ID, "one device: the QR code passes its check, as key 4")
    check(a.keyId(pictureKey(png)) == SPARE_ID, "one device: the picture key passes its check, as key 5")

    // Another one-device vault's key fails the check and opens nothing here.
    val o = Device("Pixel Solo Other", net)
    o.biometrics()
    val other = OneDevice.prepare(o.vaults.locate("other solo"), ownIdentity(o.identity))
    val otherQr = other.qr(pass, other.vaultName)
    check(throws<NotThisVaultKeyException> { a.keyId(Emergency.open(otherQr, pass)) }, "one device: another vault's key fails the check")
    val otherPng = hiddenPng(other.picture)
    other.discard()

    // Saved once both are checked: no flags, the main vault, open here.
    val s = OneDevice.commit(m.vaults, a)
    val st = m.stored(vault)!!
    check(st.keyUnchecked == null && membersOf(st) == listOf(1, EMERGENCY_ID, SPARE_ID) && st.roster.keys == setOf(1) &&
        m.vaults.mainRoster()?.roster?.size == 1,
        "one device: saved with no key flagged, as the main vault, on one device (Unlock goes to Scan)")
    check(st.backup == null && !BackupMark.due(null, s.contents.entries, 0), "backup reminder: no backup yet, an empty vault: not due")
    val e = s.add("solo.example", "ann", "pw-solo", "")
    check(BackupMark.due(null, s.contents.entries, 0), "backup reminder: no backup yet, a login: due")
    val day = 24L * 3600
    val t0 = 1_800_000_000L
    s.slot.setBackedUp(s.contents.entries, t0)
    val mark = m.stored(vault)!!.backup
    check(mark != null && mark.at == t0 && mark.count == s.contents.entries.size && !BackupMark.due(mark, s.contents.entries, t0 + 30 * day),
        "backup reminder: the mark is saved in the slot; unchanged, not due even 30 days on")
    s.add("later.example", "ann", "pw-later", "")
    check(!BackupMark.due(mark, s.contents.entries, t0 + 6 * day) && BackupMark.due(mark, s.contents.entries, t0 + 8 * day),
        "backup reminder: changed since, not due at 6 days, due at 8")
    check(m.stored(vault)!!.backup == mark, "backup reminder: later saves keep the mark")
    s.lock()
    a.qrKey.destroy()

    // Each key opens it on this device; a wrong passphrase does not.
    recoverOn(m, qr, pass, vault).let { r ->
        check(!r.vault.isDecoy && r.vault.entry(e.id)?.password == "pw-solo" && r.emergency.deviceId().toInt() == EMERGENCY_ID,
            "one device: the QR code opens the vault")
        r.vault.lock()
    }
    recoverFromPicture(m, png, vault).let { r ->
        check(!r.vault.isDecoy && r.vault.entry(e.id)?.password == "pw-solo" && r.emergency.deviceId().toInt() == SPARE_ID,
            "one device: so does the picture key, with no passphrase")
        r.vault.lock()
    }
    check(throws<WrongPassphraseException> { Emergency.open(qr, "not the passphrase") }, "one device: a wrong passphrase fails")
    check(runCatching { recoverOn(m, otherQr, pass, vault).also { it.vault.lock() } }.isFailure,
        "one device: another vault's key opens nothing")

    // Any other name opens the decoy, with the code or the key.
    recoverOn(m, qr, pass, "not the name").let { r ->
        check(r.vault.isDecoy && r.vault.entry(e.id) == null, "one device: a wrong name and a key open the empty decoy vault")
        r.vault.lock()
    }

    // Make a new code and key (the code or key was lost): this device and the QR code make a new
    // share and a new code and key. Nothing is saved until both are checked.
    val opened = recoverOn(m, qr, pass, vault)
    opened.vault.lock()
    val before = m.stored(vault)!!
    val nk = OneDevice.newKeys(m.vaults.locate(vault), opened.emergency)
    val newQr = nk.qr(pass, nk.vaultName)
    val newPng = hiddenPng(nk.picture)
    check(m.stored(vault)!!.share.contentEquals(before.share), "make new keys: made, nothing saved yet")
    check(runCatching { nk.check(Emergency.open(newQr, pass)); nk.check(pictureKey(newPng)) }.isSuccess &&
        throws<NotThisVaultKeyException> { nk.check(Emergency.open(qr, pass)) } &&
        throws<NotThisVaultKeyException> { nk.check(pictureKey(png)) },
        "make new keys: the new keys pass their checks; the old ones fail them")
    OneDevice.commitNewKeys(m.vaults, nk)
    val renewed = m.stored(vault)!!
    check(!renewed.share.contentEquals(before.share) && membersOf(renewed) == listOf(1, EMERGENCY_ID, SPARE_ID) &&
        KeyShare.fromBytes(renewed.share).epoch() > KeyShare.fromBytes(before.share).epoch() && renewed.roster.keys == setOf(1),
        "make new keys: saved, a new share of members 1, 4 and 5 at a later epoch, still on one device")
    recoverOn(m, newQr, pass, vault).let { r2 ->
        check(!r2.vault.isDecoy && r2.vault.entry(e.id)?.password == "pw-solo", "make new keys: the new QR code opens the vault")
        r2.vault.lock()
    }
    recoverFromPicture(m, newPng, vault).let { r2 ->
        check(!r2.vault.isDecoy && r2.vault.entry(e.id)?.password == "pw-solo", "make new keys: so does the new picture key")
        r2.vault.lock()
    }
    check(throws<StaleKeyException> { recoverOn(m, qr, pass, vault) } && throws<StaleKeyException> { recoverFromPicture(m, png, vault) },
        "make new keys: the old keys no longer open the vault")
    // In the decoy vault: keys of the same look, at the next epoch, and nothing saved.
    recoverOn(m, newQr, pass, "not the name").let { d ->
        d.vault.lock()
        val savedNow = m.stored(vault)!!.share
        val dk = OneDevice.newKeys(m.vaults.locate("not the name"), d.emergency)
        val dq = dk.qr(pass, dk.vaultName)
        check(Emergency.isKey(dq) && runCatching { dk.check(Emergency.open(dq, pass)); dk.check(pictureKey(hiddenPng(dk.picture))) }.isSuccess,
            "make new keys, decoy: keys of the same kind that pass their checks")
        OneDevice.commitNewKeys(m.vaults, dk)
        check(m.stored(vault)!!.share.contentEquals(savedNow), "make new keys, decoy: nothing saved")
    }
    val oldQr = qr
    qr = newQr
    png = newPng

    // Restore on a new device: a backup (version 2, with the vault's public
    // part) and the code and the key; this device is lost.
    val file = recoverOn(m, qr, pass, vault).let { r2 ->
        val out = java.io.ByteArrayOutputStream()
        r2.vault.writeBackup(out, true)
        r2.vault.lock()
        out.toByteArray()
    }
    val head = RestoreOnNewDevice.head(java.io.ByteArrayInputStream(file))
    val fresh = Device("Pixel Solo Replacement", net)
    fresh.biometrics()
    check(fresh.stored(vault) == null && !fresh.vaults.locate(vault).let { l -> l.hasVault.also { l.close() } },
        "restore: the new device has no vault: No vault here")
    val kQr = Emergency.open(qr, pass)
    val kPic = pictureKey(png)
    fun refused(h: ByteArray, x: EmergencyKey, y: EmergencyKey): String? {
        fresh.biometrics()
        val at = fresh.vaults.locate(vault)
        return try { RestoreOnNewDevice.prepare(h, x, y, at, ownIdentity(fresh.identity)).setup.discard(); null }
        catch (e: Exception) { at.close(); RestoreOnNewDevice.describe(e) }
    }
    fresh.biometrics()
    RestoreOnNewDevice.prepare(head, kQr, kPic, fresh.vaults.locate(vault), ownIdentity(fresh.identity)).let { p ->
        check(p.setup.share.vaultPublicKey().contentEquals(KeyShare.fromBytes(renewed.share).vaultPublicKey()),
            "restore: the keys QR first open it too")
        p.setup.discard()
    }
    check(refused(head, Emergency.open(oldQr, pass), kPic) == "These keys weren't made together",
        "restore: an old key with a new one: \"These keys weren't made together\"")
    check(refused(head, Emergency.open(otherQr, pass), pictureKey(otherPng)) == "This backup isn't from this vault",
        "restore: another vault's keys: \"This backup isn't from this vault\"")
    check(refused(("Title,URL,Username,Password\r\n" + "x".repeat(80)).toByteArray(), kQr, kPic) == "This file is not a Vulti backup",
        "restore: a CSV: \"This file is not a Vulti backup\"")
    fresh.biometrics()
    val p = RestoreOnNewDevice.prepare(head, kPic, kQr, fresh.vaults.locate(vault), ownIdentity(fresh.identity))
    val ra = p.setup
    val hosts = ra.unlocked.reconcile(ra.vault, ra.log, nowSeconds().toULong()).entries.map { it.host }
    check(hosts.toSet() == setOf("solo.example", "later.example") && ra.share.isOneDevice() && ra.share.deviceId().toInt() == 1 && ra.roster.keys == setOf(1) &&
        ra.share.members().map { it.toInt() } == listOf(1, EMERGENCY_ID, SPARE_ID) &&
        ra.share.vaultPublicKey().contentEquals(KeyShare.fromBytes(renewed.share).vaultPublicKey()),
        "restore: the backup and the code and the key (picture first) open the vault: its logins, as id 1 with a new code and key")
    fresh.biometrics()
    check(fresh.stored(vault) == null, "restore: nothing saved before the new keys are checked")
    val restoredQr = ra.qr(pass, ra.vaultName)
    val restoredPng = hiddenPng(ra.picture)
    check(ra.keyId(Emergency.open(restoredQr, pass)) == EMERGENCY_ID && ra.keyId(pictureKey(restoredPng)) == SPARE_ID,
        "restore: the new keys pass their checks")
    fresh.biometrics()
    OneDevice.commit(fresh.vaults, ra).lock()
    ra.qrKey.destroy()
    recoverOn(fresh, restoredQr, pass, vault).let { r2 ->
        check(!r2.vault.isDecoy && r2.vault.entry(e.id)?.password == "pw-solo", "restore: saved; the new QR code opens it on the new device")
        r2.vault.lock()
    }
    recoverFromPicture(fresh, restoredPng, vault).let { r2 ->
        check(!r2.vault.isDecoy && r2.vault.entry(e.id)?.password == "pw-solo", "restore: so does the new picture key")
        r2.vault.lock()
    }
    check(throws<StaleKeyException> { recoverOn(fresh, qr, pass, vault) } && throws<StaleKeyException> { recoverFromPicture(fresh, png, vault) },
        "restore: the old keys no longer open it there")

    // Rename needs only this device (SPEC.md 6.27): the vault moves to the new
    // name's slot here, with no QR; in the decoy vault nothing is written.
    fun locateIsDecoy(name: String): Boolean { m.biometrics(); val l = m.vaults.locate(name); return l.isDecoy.also { l.close() } }
    fun renameAlone(from: String, to: String): String? =
        (m.async { m.biometrics(); it.renameAlone(m.vaults.locate(from), to) }.next() as? Outcome.Renamed)?.newName
    val slotsBefore = m.store.slotCount
    val renamed = "solo renamed"
    check(renameAlone("not the name", "decoy renamed") == "decoy renamed" && m.store.slotCount == slotsBefore &&
        locateIsDecoy("decoy renamed") && m.stored(vault) != null,
        "rename, decoy: Renamed, nothing written, and the new name opens the decoy")
    check(renameAlone(vault, renamed) == renamed && m.store.slotCount == slotsBefore,
        "rename: one device, no QR: Renamed, and the slot count is unchanged")
    check(!locateIsDecoy(renamed) && m.stored(renamed)?.let { KeyShare.fromBytes(it.share).isOneDevice() } == true &&
        locateIsDecoy(vault) && m.stored(vault) == null,
        "rename: the new name opens it (still one device); the old name opens only the decoy")
    recoverOn(m, qr, pass, renamed).let { r2 ->
        check(!r2.vault.isDecoy && r2.vault.entry(e.id)?.password == "pw-solo", "rename: the QR code opens it under the new name")
        r2.vault.lock()
    }
    check(renameAlone(renamed, vault) == vault && m.stored(vault) != null && m.store.slotCount == slotsBefore,
        "rename: and back")

    // Add device with the picture key (5), in one step (SPEC.md 6.27): the new
    // device takes 2, the members become 1, 2 and a new key 4, and both
    // devices show that key; both old keys stop working.
    val r = recoverFromPicture(m, png, vault)
    r.vault.lock()
    val n = Device("Pixel Solo Second", net)
    m.addQrs.clear()
    val outH = m.async { m.biometrics(); it.addDeviceWithKey(m.vaults.locate(vault), r.emergency) }
    val (step, code) = m.addQrs.next()
    val outN = n.scan(code)
    val (aH, aN) = outH.next() to outN.next()
    check(step == 2 && aH == Outcome.AddedDevice(2) && aN == Outcome.AddedHere(2),
        "one device: Add device with the picture key, one code, the new device takes id 2 ($step / $aH / $aN)")
    val hostKey = (aH as Outcome.AddedDevice).key
    val newKey = (aN as Outcome.AddedHere).key
    val after = m.stored(vault)!!
    val afterN = n.stored(vault)!!
    check(after.roster.keys == setOf(1, 2) && sameRoster(afterN.roster, after.roster) &&
        membersOf(after) == listOf(1, 2, EMERGENCY_ID) && membersOf(afterN) == listOf(1, 2, EMERGENCY_ID),
        "one device: now on two devices, members 1, 2 and 4 on both")
    check(hostKey != null && newKey != null && hostKey.toBytes().contentEquals(newKey.toBytes()) &&
        hostKey.deviceId().toInt() == EMERGENCY_ID && hostKey.epoch() == KeyShare.fromBytes(after.share).epoch() &&
        hostKey.epoch() > KeyShare.fromBytes(renewed.share).epoch(),
        "one device: both devices get the same new key (id 4, at the new epoch)")
    check(after.keyNotChecked() && afterN.keyNotChecked(), "one device: both are flagged: key not checked")
    val newQrKey = sealEmergencyKey(hostKey!!, pass, vault)
    val hostCheck = aH.check!!
    val newCheck = aN.check!!
    check(runCatching { hostCheck.check(Emergency.open(newQrKey, pass)); newCheck.check(Emergency.open(newQrKey, pass)) }.isSuccess &&
        throws<NotThisVaultKeyException> { hostCheck.check(Emergency.open(qr, pass)) },
        "one device: the new key, as a QR, passes the check against each device's share; an old key fails it")
    hostCheck.close(); newCheck.close()
    hostKey.destroy(); newKey!!.destroy()
    check(!m.stored(vault)!!.keyNotChecked() && !n.stored(vault)!!.keyNotChecked(), "one device: the passed check clears both flags")
    check(throws<StaleKeyException> { recoverOn(m, qr, pass, vault) } && throws<StaleKeyException> { recoverFromPicture(m, png, vault) },
        "one device: both old keys stopped working")
    recoverOn(m, newQrKey, pass, vault).let { r2 ->
        check(!r2.vault.isDecoy && r2.vault.entry(e.id)?.password == "pw-solo", "one device: the new key unlocks with the first device")
        r2.vault.lock()
    }
    recoverOn(n, newQrKey, pass, vault).let { r2 ->
        check(!r2.vault.isDecoy, "one device: and with the new one")
        r2.vault.lock()
    }
    check(unlockBoth(n, m, vault) && eventually { n.entry(e.id)?.password == "pw-solo" },
        "one device: the two devices unlock together, and the new one gets the login")
    n.lock(); m.lock()
}

/** Use history, Retired and the second factor (SPEC.md 6.28), across two phones. */
fun historyTest(net: LocalNet) {
    val hub = net.hub("History Mac")
    val a = Device("Pixel H1", net); val b = Device("Pixel H2", net)
    check(setupVault(hub, a, b, "main") && unlockBoth(a, b), "history: two phones unlocked and linked")
    val x = a.vault!!.add("hist.example", "x", "Tr0ub4dor&3-long-enough", "")
    val old = a.vault!!.add("gone.example", "y", "pw", "")
    check(eventually { b.entry(x.id) != null && b.entry(old.id) != null }, "history: two logins on both")

    // A use on A is counted, reaches B, and counts once however often it is written.
    // Both logins were added within this second, and Recent orders equal times by id (random), so
    // without a second between them `old` could be the top of Recent. Then the reopen below, if the
    // clock ticks over to the next second in between, would be a use of a login that is not the top
    // and be written again (a flaky "same use" check, seen on a slow runner). Using x a second
    // later makes it the vault's latest use, so the one-use-an-hour rule is all that is tested.
    Thread.sleep(1100)
    a.vault!!.noteUsed(x.id)
    check(a.vault!!.shareRecent(), "history: an open on A writes its records")
    check(eventually { b.vault!!.usage(x.id)?.total == 1u }, "history: B counts A's use (${b.vault!!.usage(x.id)})")
    a.vault!!.noteUsed(x.id)
    check(!a.vault!!.shareRecent() && a.vault!!.usage(x.id)?.total == 1u, "history: opening it again within the hour is the same use")
    b.vault!!.noteUsedAt(mapOf(x.id to System.currentTimeMillis() / 1000 + 5))
    check(b.vault!!.shareRecent(), "history: an open on B writes B's records")
    val u = eventually { a.vault!!.usage(x.id)?.total == 2u }
    val line = usageLine(a.vault!!.usage(x.id)!!, a.vault!!.contents.devices)
    check(u && a.vault!!.usage(x.id)!!.devices.size == 2 && a.vault!!.usage(x.id)!!.months.last() == 2u && line == "Used 2 times",
        "history: A sees both devices' uses, this month, with no device over half ($line)")
    check(a.entries().none { it.id.startsWith("vulti-uses-") }, "history: the records are not entries")
    val h = passwordHealth(a.entries(), System.currentTimeMillis().toULong() / 1000u, emptyMap(), a.vault!!.contents.usage)
    check(h.logins.firstOrNull { it.id == x.id }?.uses == 2u && h.unused == 0u,
        "history: health has each login's uses, and nothing unused before half a year of counting")

    // Retired: out of the list, Get and health; under Retired on both; Restore brings it back.
    a.vault!!.setRetired(a.entry(old.id)!!, true)
    check(eventually { (b.entry(old.id)?.retiredAt ?: 0u) > 0u }, "history: Retire syncs")
    val all = b.entries()
    check(visibleEntries(all, "", Sort.NAME).none { it.id == old.id } && visibleEntries(all, "", Sort.RETIRED).map { it.id } == listOf(old.id) &&
        Sort.RETIRED in shownSorts(all, Sort.NAME) && visibleEntries(all, "gone", Sort.NAME, Kind.PASSWORDS).isEmpty(),
        "history: a retired login shows only under Retired")
    check(passwordHealth(all, 0u, emptyMap()).logins.none { it.id == old.id }, "history: health leaves a retired login out")
    b.rebuildQuick()
    b.biometrics()
    val gone = b.quick.find("gone.example")
    b.biometrics()
    val kept = b.quick.find("hist.example")
    check(gone.isEmpty() && kept.isNotEmpty(), "history: Get does not find a retired login, and still finds the others (${gone.size}, ${kept.size})")
    b.vault!!.setRetired(b.entry(old.id)!!, false)
    check(eventually { a.entry(old.id)?.retiredAt == 0uL } && visibleEntries(a.entries(), "", Sort.NAME).any { it.id == old.id },
        "history: Restore brings it back to the list on both")

    // The second factor: kept through an edit, syncs, and counts as two-factor for health.
    val sf = SecondFactor("sms", "+64 21 555 0142")
    val withSf = a.vault!!.setSecondFactor(a.entry(x.id)!!, sf)
    val edited = a.vault!!.edit(withSf, withSf.host, withSf.username, "N3w-passw0rd-long-enough", "", true)
    check(edited.secondFactor == sf && eventually { b.entry(x.id)?.secondFactor == sf && b.entry(x.id)?.password == edited.password },
        "history: the second factor syncs and an edit keeps it")
    check(passwordHealth(b.entries(), 0u, emptyMap()).logins.none { it.id == x.id && it.noTotp }, "history: with a second factor it is not \"No one-time code\"")
    check(secondFactorMethods() == listOf("app", "sms", "email", "key", "other") && secondFactorLabel("sms") == "Text message",
        "history: the methods and their words")
    a.lock(); b.lock()
}

/**
 * Sharing from a vault on one device: its packages name one owner's device,
 * where a vault on two or three names them all. With a phone and a bot, by
 * code and then by automatic sync. A package that names no owner's device,
 * not the one that sent it, or one with half a key is still refused.
 */
fun oneDeviceShareTest(net: LocalNet) {
    val o = Device("Solo Owner", net)
    o.biometrics()
    val v = OneDevice.commit(o.vaults, OneDevice.prepare(o.vaults.locate("solo shares"), ownIdentity(o.identity)))
    o.vault = v
    val e = v.add("solo-shared.example", "ann", "first", "")
    v.setShared(e, true)

    val m = Device("Solo Member", net, windowMs = 14_000)
    val (hm, gm, _) = shareWith(o, m)
    check(hm is Outcome.SharedWith && gm is Outcome.SharedBy && m.vaults.membership()?.roster?.keys == setOf(1),
        "one device: it shares with a phone ($hm / $gm)")
    m.biometrics()
    check(m.quick.lookup(e.host).map { it.password } == listOf("first"), "one device: whose Get finds the login")

    val bot = Device("Solo Bot", net, windowMs = 14_000)
    o.qrs.clear(); o.asked.clear()
    val hb = o.hostShare()
    val code = readScan(o.qrs.next())
    val gb = bot.async { it.joinShare(code.qr, code.tailcat, agent = true) }
    o.asked.poll(10, TimeUnit.SECONDS)
    o.engine.answerShare(true)
    val (sb, jb) = hb.next() to gb.next()
    check(sb is Outcome.SharedWith && jb is Outcome.SharedBy && v.sharedState().members.any { it.agent }, "one device: and with a bot ($sb / $jb)")

    // The update comes sealed and waits for the member's next Get, which checks it again.
    val seq = m.vaults.membership()!!.seq
    o.auto.setUnlocked(v, null)
    o.auto.start(); m.auto.start()
    v.edit(e, e.host, e.username, "second", "", true)
    check(eventually(20_000) { m.biometrics(); m.quick.lookup(e.host).map { it.password } == listOf("second") } && m.vaults.membership()!!.seq > seq,
        "one device: a change reaches the member by automatic sync")
    m.biometrics()
    m.quick.saveLocked("from-member.example", "mm", "added")
    m.auto.stop(); m.auto.start()
    check(eventually(20_000) { o.vault!!.contents.entries.any { it.host == "from-member.example" } && m.store.inboxCount == 0 },
        "one device: and the member's save reaches the owner")
    o.auto.stop(); m.auto.stop()

    // ---- packages that must not be taken ----
    val stranger = net.hub("Solo Stranger")
    val mine = ownIdentity(stranger.identity)
    val another = ownIdentity(o.identity)
    val x = Device("Solo Stranger's Phone", net)
    x.biometrics()
    val otherVault = OneDevice.prepare(x.vaults.locate("a stranger's"), ownIdentity(x.identity)).let { p -> p.vault.toBytes().also { p.discard() } }
    /** What [to] answers when [stranger] sends a package for another vault with [roster]. */
    fun offered(to: Device, roster: Map<Int, ByteArray>): Outcome {
        val out = to.shareScan(stranger.shareOffer())
        val peer = stranger.opened.next()
        val hello = stranger.expect(peer, "share_hello")
        val pkg = SharePackage(otherVault, roster.mapKeys { it.key.toUByte() }, stranger.name,
            hello.str("member").ifEmpty { newEntryId() }, (nowSeconds() + 100).toULong(), emptyList(), 99u)
        peer.send(mapOf("t" to "share_package", "package" to B64.encode(sealSharePackage(hello.bytes("key"), pkg))))
        return out.next()
    }
    val n = Device("Solo New", net, windowMs = 14_000)
    for ((what, roster) in listOf(
        "names no device" to emptyMap(),
        "leaves out the device that sent it" to mapOf(1 to another),
        "names a fourth device" to mapOf(4 to mine),
        "has half a key" to mapOf(1 to mine.copyOf(Pins.EC_LEN)),
    )) check(offered(n, roster) is Outcome.Failed && !n.vaults.isMember(), "one device: a package that $what is refused")
    val held = m.vaults.membership()!!
    check(offered(m, mapOf(1 to mine)) == Outcome.Failed("unknown device") && m.vaults.membership()!!.let { it.mark == held.mark && it.seq == held.seq },
        "one device: a stranger's package that names only itself does not move a member")
    v.lock()
}
