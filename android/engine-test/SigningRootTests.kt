// A key change with a device whose app is from before the signing root (0.1.6
// to 0.1.12): the shares it makes have no root, so SSH keys two devices sign
// with would stop working (SPEC.md 6.31). Every device that would lose the
// root asks first, while no device has saved, and Cancel on one leaves all of
// them as they were.
import com.vulti.engine.*
import uniffi.vulti_ffi.*

/** What an old app sends in a key change: a dealing with no `sign`, and parts with no `s`. */
object OldApp {
    private fun without(field: String, blob: ByteArray): ByteArray {
        val o = Json.parseObject(String(blob))
        if (field !in o) error("no $field to leave out")
        return Json.write(o - field).toByteArray()
    }
    fun dealing(s: ReshareSession) = without("sign", s.dealing())
    fun part(s: ReshareSession, to: Int) = without("s", s.shareFor(to.toUByte()))

    private fun wire(m: Map<Int, ByteArray>) = m.entries.associate { it.key.toString() to B64.encode(it.value) }
    private fun ids(o: Any?) = (o as Map<*, *>).entries.associate { (k, v) -> (k as String).toInt() to B64.decode(v as String) }.toSortedMap()

    /** Scans [text] as [d], written from the document: the survivor of Add device, or a guest of an export. True: saved. */
    fun scan(net: LocalNet, d: Device, text: String): Boolean {
        val scan = readScan(text)
        d.biometrics()
        val at = d.vaults.locate(scan.vaultName)
        val state = at.slot.state!!
        val me = state.deviceId
        val responder = SessionResponder(scan.qr, d.identity, state.others())
        val c = FrameConnection.connect(net.advertised.values.single())
        try {
            c.send(mapOf("t" to "hello", "sid" to hex(readOffer(scan.qr).sessionId), "response" to B64.encode(responder.response())))
            val session = responder.complete(c.receive().bytes("finish"))
            fun send(m: JsonObject) = c.send(mapOf("t" to "s", "c" to B64.encode(session.seal(Json.write(m).toByteArray()))))
            val early = ArrayDeque<JsonObject>()
            fun next(want: (JsonObject) -> Boolean): JsonObject {
                early.firstOrNull(want)?.let { early.remove(it); return it }
                while (true) {
                    val f = c.receive()
                    if (f.type != "s") continue
                    val m = Json.parseObject(String(session.open(f.bytes("c"))))
                    if (m.type == "error") throw ProtocolException("host: ${m["reason"]}")
                    if (want(m)) return m
                    early.addLast(m)
                }
            }
            fun next(t: String) = next { it.type == t }
            val h = state.idOf(session.peerIdentity())!!
            val current = KeyShare.fromBytes(state.share)
            var roster = state.roster
            val request = next { it.type == "add_request" || it.type == "emergency_request" }
            val share = if (request.type == "add_request") {
                val lost = 6 - h - me
                send(mapOf("t" to "add_ready"))
                roster = ids(next("roster")["devices"])
                fun relay(m: JsonObject) = send(mapOf("t" to "relay", "to" to lost, "m" to m))
                @Suppress("UNCHECKED_CAST")
                fun peer(t: String) = next { it.type == "relay" && (it["m"] as JsonObject).type == t }["m"] as JsonObject
                val link = if (me < lost) {
                    val i = SessionInitiator(SessionPurpose.PAIR, d.identity)
                    relay(mapOf("t" to "peer_offer", "qr" to i.qr()))
                    val r = i.finish(peer("peer_response").bytes("response"), listOf(roster.getValue(lost)))
                    relay(mapOf("t" to "peer_finish", "finish" to B64.encode(r.finishMessage)))
                    r.session
                } else {
                    val r = SessionResponder(peer("peer_offer")["qr"] as String, d.identity, listOf(roster.getValue(lost)))
                    relay(mapOf("t" to "peer_response", "response" to B64.encode(r.response())))
                    r.complete(peer("peer_finish").bytes("finish"))
                }
                val two = listOf(h, me).sorted().map { it.toByte() }.toByteArray()
                val s = ReshareSession(current, two)
                val mine = dealing(s)
                send(mapOf("t" to "dealing", "dealing" to B64.encode(mine)))
                val all = ids(next("dealings")["dealings"])
                send(mapOf("t" to "share", "from" to me, "share" to B64.encode(part(s, h))))
                val toNew = mapOf("t" to "share", "from" to me, "share" to B64.encode(part(s, lost)))
                relay(mapOf("t" to "peer", "c" to B64.encode(link.seal(Json.write(toNew).toByteArray()))))
                val theirs = next("share").bytes("share")
                reshareFinalize(me.toUByte(), current.publicShares(), two, all.values.toList(), mapOf(me.toUByte() to part(s, me), h.toUByte() to theirs))
            } else {
                send(mapOf("t" to "emergency_ready"))
                val who = (next("emergency_deal")["participants"] as List<*>).map { (it as Number).toByte() }.toByteArray()
                val s = ReshareSession(current, who)
                val to = emergencyMembers(who).map { it.toInt() } - me
                send(mapOf("t" to "dealing", "dealing" to B64.encode(dealing(s)), "shares" to wire(to.associateWith { part(s, it) })))
                val m = next("dealings")
                emergencyFinalize(me.toUByte(), current.publicShares(), who, ids(m["dealings"]).values.toList(),
                    (ids(m["shares"]) + (me to part(s, me))).mapKeys { it.key.toUByte() })
            }
            send(mapOf("t" to "ready", "vault_key" to B64.encode(share.vaultPublicKey())))
            next { it.type == "add_commit" || it.type == "emergency_commit" }
            if (!at.isDecoy) d.vaults.reshared(at, share.toBytes(), roster)
            send(mapOf("t" to "saved"))
            next("done")
            return true
        } catch (e: Exception) {
            return false
        } finally {
            c.close(); at.close()
        }
    }
}

fun signingRootTest(net: LocalNet) {
    val typed = "main"; val other = "another name"
    val hub = net.hub("Root Mac")
    val a = Device("Root A", net); val b = Device("Root B", net); val c = Device("Root Old", net); val n = Device("Root New", net)
    val made = setupVault(hub, a, b, typed)

    // ---- a host with an old app: the device that still has the vault asks before its `ready` ----
    fun share(d: Device) = KeyShare.fromBytes(d.stored(typed)!!.share)
    fun held(vararg ds: Device) = ds.flatMap { listOf(B64.encode(it.stored(typed)!!.share), B64.encode(it.decoyStored()!!.share)) }
    fun reset() = listOf(a, b, c).forEach { it.rootAsks = 0; it.rootAnswer = true }
    check(made && share(a).hasSigningRoot() && share(b).hasSigningRoot(), "signing root: a vault whose devices have it")
    val before0 = held(a)
    a.rootAnswer = false
    val (h0, n0, _) = hubAddDevice(hub, a, Device("Root None", net), typed, decoy = false, old = true)
    check(a.rootAsks == 1 && h0 == Outcome.Cancelled && n0 is Outcome.Failed && held(a) == before0,
        "Add device hosted by an old app: the other device asks before it says ready; Cancel ends it, and nothing is saved ($h0 / $n0)")

    // ---- three phones, all current: nothing is asked ----
    reset()
    val (hR, sR, nR) = phoneAddDevice(a, b, c, typed)
    val all = listOf(a, b, c)
    check(hR is Outcome.AddedDevice && sR is Outcome.Added && nR is Outcome.AddedHere && all.all { share(it).hasSigningRoot() && it.rootAsks == 0 },
        "Add device with current apps keeps the root and asks nothing ($hR $sR $nR)")
    val key = share(a).sshNewKey()

    // ---- an export with an old app ----
    fun export(name: String, during: () -> Unit = {}): Triple<Outcome, Outcome, Boolean> {
        a.emergencyQrs.clear()
        val outH = a.async { a.biometrics(); it.exportEmergencyKey(a.vaults.locate(name), "correct horse battery") }
        val outB = b.scan(a.emergencyQrs.next().second)
        val old = java.util.concurrent.LinkedBlockingQueue<Boolean>()
        val code = a.emergencyQrs.next().second
        kotlin.concurrent.thread { old.put(OldApp.scan(net, c, code)) }
        during()
        val (h, g) = settle(listOf(outH.next(), outB.next()))
        return Triple(h, g, old.next())
    }
    val before = held(a, b, c)
    for ((who, d) in listOf("the scanning device" to b, "the host" to a)) {
        reset()
        d.rootAnswer = false
        val (h, g, old) = export(typed)
        check(d.rootAsks == 1 && (if (d === a) h else g) == Outcome.Cancelled && h !is Outcome.EmergencyKeyMade && g !is Outcome.EmergencyKeyMade && !old,
            "an export with an old app: $who asks before anyone saves; Cancel ends it on every device ($h / $g / $old)")
        check(held(a, b, c) == before, "and every device holds the share it had, with the root")
    }
    reset()
    check(unlockBoth(a, b, typed), "and they still unlock together")
    a.lock(); b.lock()
    // The unlock's host stops advertising after the lock: under the name the next one uses here.
    waitFor("the unlock's host has gone") { net.advertised.isEmpty() }
    val (dh, dg, _) = export(other)
    check(dh is Outcome.EmergencyKeyMade && dg is Outcome.EmergencyKeyMade && a.rootAsks == 1 && b.rootAsks == 1 && held(a, b, c) == before,
        "in the decoy vault both ask the same, and Continue saves nothing ($dh / $dg)")

    // A device that leaves while the host asks ends the run, with no answer.
    reset()
    a.rootWaits = true
    val (gone, left, _) = export(typed) { waitFor("the host asks") { a.rootAsks == 1 }; b.engine.cancel() }
    a.rootWaits = false
    check(gone is Outcome.Failed && left == Outcome.Cancelled && held(a, b, c) == before,
        "a device that leaves while the host asks ends the run, unanswered ($gone / $left)")

    // ---- Add device with an old survivor: the host asks ----
    fun add(name: String): Triple<Outcome, Outcome, Boolean> {
        a.addQrs.clear()
        val outH = a.addDevice(name)
        val old = java.util.concurrent.LinkedBlockingQueue<Boolean>()
        val code = a.addQrs.next().second
        kotlin.concurrent.thread { old.put(OldApp.scan(net, c, code)) }
        val outN = n.scan(a.addQrs.next().second)
        return Triple(outH.next(), outN.next(), old.next())
    }
    reset()
    a.rootAnswer = false
    for (name in listOf(typed, other)) {
        val (h, new, old) = add(name)
        check(h == Outcome.Cancelled && new is Outcome.Failed && !old && held(a, b, c) == before && !n.vaults.hasMain(),
            "Add device with an old app${if (name == other) ", from the decoy vault" else ""}: the host asks before the new device saves; Cancel ends it, nothing saved ($h / $new)")
    }
    check(a.rootAsks == 2, "asked once each time")

    // ---- Continue: saved with no root; the next change with current apps makes another, for new keys only ----
    reset()
    val (yh, yg, yo) = export(typed)
    check(yh is Outcome.EmergencyKeyMade && yh.unconfirmed == null && yg is Outcome.EmergencyKeyMade && yo && a.rootAsks == 1 && b.rootAsks == 1 &&
        all.none { share(it).hasSigningRoot() }, "Continue on both: every device saves the new share, which has no root ($yh / $yg)")
    val next = phoneExport(a, listOf(b, c), typed, "correct horse battery")
    check(next.all { it is Outcome.EmergencyKeyMade } && a.rootAsks == 1 && b.rootAsks == 1 && c.rootAsks == 0 && all.all { share(it).hasSigningRoot() } &&
        !share(a).sshPublicKey(key.keyId).contentEquals(key.publicKey),
        "with every app updated the next change makes a new root and asks nothing; keys from the old root do not come back ($next)")
}
