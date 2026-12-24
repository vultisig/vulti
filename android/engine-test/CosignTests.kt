// Co-signers (docs/APP-PROTOCOL.md "Co-signers"): an engine phone as the
// vault's other device while the test Mac adds a co-signer, and the
// co-signer's own side in Kotlin, with made-up radios.
import com.vulti.engine.*
import uniffi.vulti_ffi.*
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

internal class MemorySecrets : CosignerSecrets {
    val kept = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
    @Volatile var locked = false
    override fun accounts() = kept.keys.toList()
    override fun get(account: String) = if (locked) null else kept[account]
    override fun set(account: String, bytes: ByteArray) { if (locked) error("locked"); kept[account] = bytes }
    override fun delete(account: String) { kept.remove(account) }
}

/** Radios that measure what the test says. */
internal class FakeRadio : NearRadio {
    @Volatile var metres: Double? = 1.0
    @Volatile var heard = false
    override fun ranging(): NearRanging? = metres?.let { d ->
        object : NearRanging {
            override val token = byteArrayOf(1)
            override fun comes(metres: Double, peer: ByteArray, ms: Long) = d <= metres
        }
    }
    override fun hears(token: ByteArray, ms: Long) = heard && token.size == 16
}

/** The Mac's "Adding one", from the document: over the [link] an unlock left open, else after the phone's scan. [locked]: it cannot prove its vault is open. */
private class AddRun(val hub: TestHub, val phone: Device, val store: CosignerStore, val watch: SoftwareIdentity, val id: Int,
                     val link: HubPeer? = null, val locked: Boolean = false) {
    var joined: Result<CosignerState>? = null
    var part: ByteArray? = null
    var phoneOut: Outcome? = null
    lateinit var watchKey: ByteArray

    fun run(): AddRun {
        val out = if (link == null) phone.scan(hub.offer(SessionPurpose.UNLOCK, hub.others())) else null
        val other = link ?: hub.opened.next()
        val run = if (link == null) emptyMap() else mapOf("run" to "r$id")
        val seed = newEnrollSeed()
        other.send(mapOf("t" to "cosign_request", "id" to id, "seed" to B64.encode(seed)) + run +
            (if (link == null) mapOf("challenge" to B64.encode(hub.vault.unlockChallenge())) else emptyMap()))
        val ready = hub.expect(other, "cosign_ready")
        val offer = splitQr(hub.offer(SessionPurpose.COSIGN, null)).qr
        val w = thread {
            joined = runCatching { CosignJoin.run(FrameConnection.connect(hub.address), offer, watch, "Al's watch", store) }
        }
        val co = hub.opened.next()
        val hello = hub.expect(co, "cosign_hello")
        val pin = co.session.peerIdentity()
        watchKey = hello.bytes("key")
        val key = watchKey
        val proof = if (link == null) emptyMap() else mapOf("proof" to B64.encode(
            if (locked) randomBytes(32) else hub.unlocked.cosignProof(CosignLinkHelp.request(ready.bytes("nonce"), id, 1, seed, key, pin))))
        other.send(mapOf("t" to "cosign_key", "key" to B64.encode(key), "pin" to B64.encode(pin), "name" to "Al's watch") + run + proof)
        if (locked) hub.expect(other, "cosign_none") else part = hub.expect(other, "cosign_part").bytes("part")
        val theirs = part
        if (theirs == null) co.send(mapOf("t" to "error", "reason" to "denied")) else {
            val mine = sealEnrollPart(enrollPart(hub.share, byteArrayOf(1, 2), id.toUByte(), seed), key)
            co.send(mapOf("t" to "cosign_enroll", "id" to id, "public" to B64.encode(hub.share.publicShares()), "parts" to listOf(B64.encode(mine), B64.encode(theirs)),
                "challenges" to listOf(B64.encode(hub.decoyVault.unlockChallenge()), B64.encode(hub.vault.unlockChallenge())),
                "owners" to hub.roster.entries.associate { it.key.toString() to B64.encode(it.value) }, "names" to mapOf("1" to "Test Mac", "2" to "Pixel A"),
                "vault_key" to B64.encode(hub.share.vaultPublicKey()),
                "pieces" to hub.unlocked.cosignerPieces(synchronized(hub.logLock) { hub.reconcile().entries }, id.toUByte()).map { mapOf("entry" to it.entryId, "totp" to pieceJson(it.piece)) }))
            hub.expect(co, "cosign_saved")
            other.send(mapOf("t" to "cosign_done", "cosigner" to CosignerEntry(id, pin, key, "Al's watch", nowSeconds(), false, hub.share.epoch().toLong()).toJson()) + run)
        }
        phoneOut = out?.next()
        w.join(10_000)
        return this
    }
}

private fun pieceJson(t: Totp) = mapOf("secret" to t.secret, "piece" to t.piece.toInt(), "issuer" to t.issuer, "account" to t.account,
    "digits" to t.digits.toInt(), "period" to t.period.toLong(), "algorithm" to t.algorithm.name)

fun cosignTest(net: LocalNet) {
    PartKey.from(PartKey.make().toBytes()).let { a -> val b = PartKey.make(); check(a.ecdh(b.publicKey).contentEquals(b.ecdh(a.publicKey)), "cosigner: a kept part key still agrees") }

    val hub = net.hub("Test Mac")
    val a = Device("Pixel A", net); val b = Device("Pixel B", net)
    check(setupVault(hub, a, b, "main"), "cosigner: a vault on three devices")
    val coded = login("bank.example", "al", "pw").copy(totp = Totp("JBSWY3DPEHPK3PXP", "", "", 6u, 30u, TotpAlgorithm.SHA1, 0u, false))
    synchronized(hub.logLock) { hub.log.add(hub.unlocked.sealEntry(hub.vault, coded)) }

    // ---- adding one ----
    val secrets = MemorySecrets(); val store = CosignerStore(secrets); val watch = SoftwareIdentity()
    val r = AddRun(hub, a, store, watch, 6).run()
    val st = r.joined?.getOrNull()
    check(st?.id == 6 && r.phoneOut is Outcome.CosignerAdded, "cosigner: added, with the phone as the other device (${r.joined} / ${r.phoneOut})")
    val kept = MainRoster.fromBytes(a.store.mainRoster!!)!!
    check(kept.cosigners.singleOrNull()?.let { it.id == 6 && it.name == "Al's watch" && it.key.contentEquals(r.watchKey) } == true && 6 !in kept.roster.keys,
        "cosigner: the phone keeps it beside the roster, not in it")
    check(KeyShare.fromBytes(a.stored("main")!!.share).epoch() == hub.share.epoch(), "cosigner: no key change")
    check(throws<Exception> { PartKey.make().let { openEnrollPart(it, it.publicKey, r.part!!) } }, "cosigner: the phone's part opens with no other key")
    check(CosignerStore(secrets).find(hub.share.vaultPublicKey())?.owners?.keys == setOf(1, 2, 3), "cosigner: what it keeps reads back")
    unlockWithHub(hub, a).bye()
    check(MainRoster.fromBytes(a.store.mainRoster!!)!!.cosigners.size == 1, "cosigner: a later save of the vault keeps it")

    // ---- over an open link: nothing to scan or press on the phone ----
    val store2 = CosignerStore(MemorySecrets())
    val l = unlockPeer(hub, a)
    val no = AddRun(hub, a, store2, SoftwareIdentity(), 7, link = l, locked = true).run()
    check(no.part == null && no.joined?.isFailure == true && store2.all().isEmpty(),
        "cosigner: over a link, a Mac that cannot prove its vault is open gets no part")
    val s = AddRun(hub, a, store2, SoftwareIdentity(), 7, link = l).run()
    check(s.joined?.getOrNull()?.id == 7, "cosigner: over the link an unlock left open, it is added with nothing done on the phone (${s.joined})")
    fun ids() = MainRoster.fromBytes(a.store.mainRoster!!)!!.cosigners.map { it.id }
    val end = System.currentTimeMillis() + 5000
    while (ids() != listOf(6, 7) && System.currentTimeMillis() < end) Thread.sleep(20)
    check(ids() == listOf(6, 7), "cosigner: and the phone keeps it (${ids()})")
    // ---- the list, over the link: only from a device that proves its vault is open ----
    fun live() = MainRoster.fromBytes(a.store.mainRoster!!)!!.cosigners.filter { !it.gone }.map { it.id }
    val seven = MainRoster.fromBytes(a.store.mainRoster!!)!!.cosigners.first { it.id == 7 }
    val without = Json.write(mapOf("cosigners" to CosignerEntry.removing(7, listOf(seven)).map { it.toJson() })).toByteArray()
    fun proof(list: ByteArray) = hub.unlocked.cosignProof(java.security.MessageDigest.getInstance("SHA-256").digest("vulti/cosigners/v1".toByteArray() + list))
    l.send(mapOf("t" to "cosigners", "list" to B64.encode(without), "proof" to B64.encode(randomBytes(32))))
    Thread.sleep(300)
    check(live() == listOf(6, 7), "cosigner: a removal with no proof is not taken (${live()})")
    l.send(mapOf("t" to "cosigners", "list" to B64.encode(without), "proof" to B64.encode(proof(without))))
    val end2 = System.currentTimeMillis() + 5000
    while (live() != listOf(6) && System.currentTimeMillis() < end2) Thread.sleep(20)
    check(live() == listOf(6) && ids() == listOf(6, 7), "cosigner: with the proof it is removed here too, its record kept (${live()})")
    l.send(mapOf("t" to "bye")); l.conn.close()

    // ---- helping ----
    val radio = FakeRadio()
    var front = true
    val events = LinkedBlockingQueue<CosignerServe.Event>()
    val offer = splitQr(hub.offer(SessionPurpose.SYNC, listOf(ownIdentity(watch)))).qr
    val session = CosignSession.answer(FrameConnection.connect(hub.address), offer, watch, st!!.owners.values.toList())
    val asker = hub.opened.next()
    thread(isDaemon = true) {
        CosignerServe.run(session, st.vaultKey, store, object : CosignConditions {
            override val foreground get() = front
            override fun near(s: CosignSession) = NearCheck.run(s, radio)
        }) { events.put(it) }
    }
    var asks = 0
    /** Asks, answering the nearby check as the owner device does; [uwb]: it has UWB too. */
    fun ask(m: JsonObject, uwb: Boolean = true): JsonObject {
        val id = "ask${asks++}"
        asker.send(m + ("id" to id))
        while (true) {
            val (from, x) = hub.inbox.next()
            if (from !== asker) continue
            if (x.type == "near_start") asker.send(mapOf("t" to "near_started", "id" to x["id"]) + (if (uwb && x["uwb"] != null) mapOf("uwb" to "AQ==") else emptyMap()))
            else if (x["id"] == id) return x
        }
    }
    fun unlock(c: ByteArray = hub.vault.unlockChallenge(), epoch: Long = hub.share.epoch().toLong()) = mapOf("t" to "cosign_unlock", "challenge" to B64.encode(c), "epoch" to epoch)
    fun opens(v: Vault, m: JsonObject) = m.type == "cosign_partial" && runCatching {
        v.unlock(shareWithCosigner(hub.share, 6u).publicShares(), listOf(hub.share.partialUnlock(v.unlockChallenge()), m.bytes("partial")))
    }.isSuccess
    val got = ask(unlock())
    check(opens(hub.vault, got) && got["near"] == "uwb" && events.next() == CosignerServe.Event.Unlocked, "cosigner: near by UWB, it opens the vault with the Mac")
    check(opens(hub.decoyVault, ask(unlock(hub.decoyVault.unlockChallenge()))), "cosigner: and the decoy vault, the same way")
    check(ask(unlock(randomBytes(got.bytes("partial").size)))["reason"] == "challenge", "cosigner: no other challenge")
    check(ask(unlock(epoch = 99))["reason"] == "epoch", "cosigner: not after a key change it missed")
    radio.metres = 3.2; radio.heard = true
    check(ask(unlock())["reason"] == "far", "cosigner: at 3.2 m it does not answer, whatever Bluetooth hears")
    check(ask(unlock(), uwb = false)["near"] == "ble", "cosigner: Bluetooth when the other has no UWB")
    radio.metres = null
    check(ask(unlock())["near"] == "ble", "cosigner: or it has none itself")
    radio.heard = false
    check(ask(unlock())["reason"] == "far", "cosigner: with no radio hearing anything it is far")
    radio.metres = 1.0; front = false
    check(ask(unlock())["reason"] == "locked", "cosigner: not in front, no answer")
    front = true; secrets.locked = true
    check(ask(unlock())["reason"] == "locked", "cosigner: locked, no answer")
    secrets.locked = false
    val piece = ask(mapOf("t" to "cosign_code", "entry" to coded.id))
    @Suppress("UNCHECKED_CAST")
    check(piece.type == "cosign_piece" && ((piece["totp"] as JsonObject)["piece"] as Number).toInt() == 6, "cosigner: its piece of a code")
    check(ask(mapOf("t" to "cosign_code", "entry" to "none"))["reason"] == "none", "cosigner: none for a login it has no piece of")
    store.remove(st.vaultKey)
    check(ask(unlock())["reason"] == "locked" && store.all().isEmpty(), "cosigner: once it stops, nothing")
    asker.conn.close()
}
