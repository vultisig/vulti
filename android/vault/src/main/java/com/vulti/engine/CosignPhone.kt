// The phone's side of its watch as a co-signer (docs/APP-PROTOCOL.md "A
// watch and its phone"): keeps one session with the watch app while both are
// in front, asks over it, and adds it. No screen and no radio of its own, so
// the tests run it too. The counterpart of apple/Shared/Core/CosignPhone.swift
// and the adding side of CosignOwner.swift.
package com.vulti.engine

import uniffi.vulti_ffi.*
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class CosignPhone(
    private val link: WatchLink,
    private val identity: () -> IdentityKeyProvider,
    private val vaults: Vaults,
    private val radio: NearRadio,
    private val name: () -> String,
    /** A session opened or ended, or the watch stopped being a co-signer. Off the main thread. */
    private val changed: () -> Unit = {},
) {
    /** A session offered to the watch over the link: it never listens on a network. */
    private class Offer(val initiator: SessionInitiator, val allowed: List<ByteArray>?) {
        val sid = hex(readOffer(initiator.qr()).sessionId)
        val answered = LinkedBlockingQueue<Pair<FrameConnection, SecureSession>>()
    }

    /** The session with the watch: one thread reads it, any thread asks over it. */
    private inner class Session(val id: Int, val ch: Channel, private val events: LinkedBlockingQueue<Any>) {
        private val asks = ConcurrentHashMap<String, LinkedBlockingQueue<Any>>()
        @Volatile var open = true
        /** The pieces last sent on it. */
        @Volatile var sentPieces: String? = null

        fun start() = thread(name = "vulti-watch", isDaemon = true) {
            var left = false
            try {
                while (true) when (val e = events.take()) {
                    is Channel.Frame -> {
                        val m = ch.unwrap(e.frame) ?: continue
                        when (m.type) {
                            "near_start" -> thread(name = "vulti-near", isDaemon = true) { NearCheck.answer(ch, m, radio) }
                            // It deleted its share by its own user's choice: no longer asked, here or on the vault's other devices.
                            "cosign_left" -> { left = true; break }
                            "bye" -> break
                            else -> (m["id"] as? String)?.let { asks[it] }?.put(m)
                        }
                    }
                    is Channel.Closed -> break
                }
            } catch (e: Exception) {}
            open = false
            asks.values.forEach { it.put(END) }
            ch.close()
            synchronized(lock) { if (session === this) session = null }
            if (left) vaults.changeCosigners { CosignerEntry.removing(id, it) }
            changed()
        }

        /** The answer to [m], or null after [ms] or when the session ends. */
        fun ask(m: JsonObject, ms: Long): JsonObject? {
            val ask = UUID.randomUUID().toString()
            val q = LinkedBlockingQueue<Any>()
            asks[ask] = q
            return try {
                if (!open) return null
                ch.send(m + ("id" to ask))
                @Suppress("UNCHECKED_CAST")
                q.poll(ms, TimeUnit.MILLISECONDS) as? JsonObject
            } catch (e: Exception) { null } finally { asks.remove(ask) }
        }
    }

    private val lock = Object()
    private val offers = CopyOnWriteArrayList<Offer>()
    @Volatile private var session: Session? = null
    private var opening = false
    @Volatile private var active = false
    /** A `cosign` offer, until the watch answers: sent again whenever the watch app comes to the front. */
    @Volatile private var pendingOffer: String? = null

    init {
        link.onStream = ::serve
        link.onHere = ::reached
    }

    /** The app is in front and the watch app can be reached (true), or not: then the session ends. */
    fun setActive(on: Boolean) {
        val was = synchronized(lock) { active.also { active = on } }
        if (on) { reached(); return }
        if (!was) return
        synchronized(lock) { session.also { session = null } }?.ch?.close()
        link.closeAll()
    }

    private fun reached() { pendingOffer?.let { link.offer(it, name()) } ?: connect() }

    /** The co-signer a session is open with. */
    val connected: Int? get() = session?.takeIf { it.open }?.id

    private fun live(): List<CosignerEntry> = vaults.mainRoster()?.cosigners.orEmpty().filter { !it.gone }

    // ------------------------------------------------------------ sessions

    private fun make(purpose: SessionPurpose, allowed: List<ByteArray>?): Offer =
        Offer(SessionInitiator(purpose, identity()), allowed).also { offers.add(it) }

    private fun serve(c: FrameConnection) {
        try {
            c.setReadTimeout(15_000)
            val hello = c.receive()
            val o = offers.firstOrNull { hello.type == "hello" && it.sid == hello["sid"] && offers.remove(it) }
            if (o == null) { c.send(mapOf("t" to "error", "reason" to "unknown session")); c.shutdownOutput(); return }
            val r = try { o.initiator.finish(hello.bytes("response"), o.allowed) } catch (e: VultiException) {
                c.send(mapOf("t" to "error", "reason" to UNKNOWN_DEVICE)); c.shutdownOutput(); return
            }
            c.sendFinish(hello, r.finishMessage)
            c.setReadTimeout(0)
            o.answered.put(c to r.session)
        } catch (e: Exception) { c.close() }
    }

    /** Offers the watch a session, unless one is open or there is no co-signer. Returns at once. */
    fun connect() {
        val entries = live()
        if (entries.isEmpty() || connected != null) return
        synchronized(lock) { if (!active || opening) return; opening = true }
        thread(name = "vulti-watch-open", isDaemon = true) {
            try {
                val o = make(SessionPurpose.SYNC, entries.map { it.pin })
                val got = try {
                    link.offer(o.initiator.qr(), name())
                    o.answered.poll(8, TimeUnit.SECONDS)
                } finally { offers.remove(o) } ?: return@thread
                val (conn, secure) = got
                val id = entries.firstOrNull { Pins.same(it.pin, secure.peerIdentity()) }?.id
                val events = LinkedBlockingQueue<Any>()
                val s = id?.let { Session(it, Channel(conn, secure, events), events) }
                val kept = synchronized(lock) { (s != null && active).also { if (it) session = s } }
                if (!kept) { conn.close(); return@thread }
                s!!.ch.startReader()
                s.start()
                changed()
            } catch (e: Exception) {} finally { synchronized(lock) { opening = false } }
        }
    }

    /** Co-signer [id] was removed here: nothing more goes over its session. */
    fun removed(id: Int) { synchronized(lock) { session?.takeIf { it.id == id }?.also { session = null } }?.ch?.close() }

    /** A vault was deleted here: with no co-signer left, the watch is not told "Ready" any more. */
    fun vaultDeleted() { if (live().isEmpty()) connected?.let(::removed) }

    // -------------------------------------------------------------- unlock

    class Helped(val partial: ByteArray, val cosigner: CosignerEntry, val near: String)

    /** The co-signers worth asking about [state]: on its key change. */
    fun candidates(state: VaultState): List<CosignerEntry> {
        val epoch = KeyShare.fromBytes(state.share).epoch().toLong()
        return live().filter { it.epoch == epoch }
    }

    /**
     * Unlock: the watch's partial, or null once [WAIT_MS] are over (then the
     * QR). [state] may be the decoy vault's: it is asked the same way. Blocks.
     */
    fun unlock(state: VaultState, cancelled: () -> Boolean = { false }): Helped? {
        val all = candidates(state)
        if (all.isEmpty()) return null
        val end = System.nanoTime() + WAIT_MS * 1_000_000
        fun left() = (end - System.nanoTime()) / 1_000_000
        connect()
        var s = session
        while (s?.open != true) {
            if (left() <= 0 || !active || cancelled()) return null
            Thread.sleep(50)
            s = session
        }
        val entry = all.firstOrNull { it.id == s.id } ?: return null
        val m = s.ask(mapOf("t" to "cosign_unlock", "challenge" to B64.encode(Vault.fromBytes(state.vault).unlockChallenge()),
            "epoch" to entry.epoch), maxOf(100, left()))
        if (m?.type != "cosign_partial" || cancelled()) return null
        return try { Helped(m.bytes("partial"), entry, m["near"] as? String ?: "") } catch (e: Exception) { null }
    }

    // ----------------------------------------------------------- 2FA codes

    /**
     * Unlocked: the watch gets its piece of every code when they changed.
     * This device's own pieces are noted beside the roster too, for [code]: a
     * locked Get gives a piece and not its entry's id. The real vault only.
     */
    fun sendPieces(v: VaultSession) {
        if (v.isDecoy || v.isLocked || live().isEmpty()) return
        val entries = v.contents.entries
        val ids = v.codePieces(entries).mapNotNull { e -> e.totp?.takeIf { it.piece.toInt() != 0 }?.let { pieceId(it) to e.id } }.toMap()
        vaults.keepCosignCodes(ids)
        val s = session?.takeIf { it.open } ?: return
        val pieces = v.cosignerPieces(s.id) ?: return
        val now = hex(MessageDigest.getInstance("SHA-256").digest(Json.write(mapOf("p" to pieces.sortedBy { it["entry"] as String })).toByteArray()))
        if (s.sentPieces == now) return
        s.sentPieces = now
        try { s.ch.send(mapOf("t" to "cosign_pieces", "pieces" to pieces)) } catch (e: Exception) { s.sentPieces = null }
    }

    /** The co-signer that can be asked for the rest of this piece's code now: its name. */
    fun canGive(mine: Totp): String? {
        val s = session?.takeIf { it.open } ?: return null
        val r = vaults.mainRoster() ?: return null
        if (mine.piece.toInt() == 0 || pieceId(mine) !in r.cosignCodes) return null
        return r.cosigners.firstOrNull { it.id == s.id && !it.gone }?.name
    }

    /** The whole code of [mine] with the watch's piece, or null in [WAIT_MS]. For showing now, in memory only. Blocks. */
    fun code(mine: Totp): Totp? {
        val s = session?.takeIf { it.open } ?: return null
        val entry = vaults.mainRoster()?.cosignCodes?.get(pieceId(mine)) ?: return null
        val m = s.ask(mapOf("t" to "cosign_code", "entry" to entry), WAIT_MS)?.takeIf { it.type == "cosign_piece" } ?: return null
        val theirs = codePieceFrom(m["totp"])?.takeIf { it.piece.toInt() == s.id } ?: return null
        return try { totpJoin(mine, theirs).also { vaults.usedCosigner(s.id) } } catch (e: VultiException) { null }
    }

    // -------------------------------------------------------------- adding

    /**
     * The second of the two members that make the new share: the vault's other
     * device, over the link an unlock left open ([linked]) or after its scan
     * (Engine.kt), or the emergency key held here ([inHand]).
     */
    interface Helper {
        val id: Int
        /** Its part for co-signer [new], sealed to the co-signer's [key]. Blocks. */
        fun part(new: Int, seed: ByteArray, key: ByteArray, pin: ByteArray, name: String): ByteArray
        fun done(e: CosignerEntry) {}
        fun failed() {}
        /** Throws when it left. */
        fun check() {}
    }

    /**
     * Adds the watch to the open vault [v]: the question goes to it over the
     * link ([asked] once it is sent), and both members' parts, sealed to its
     * key. No key changes: nothing locks. [helper] is made with the new id
     * and the seed. [check] throws to stop it. Blocks until it is saved.
     */
    fun add(v: VaultSession, helper: (id: Int, seed: ByteArray) -> Helper, asked: () -> Unit, check: () -> Unit): CosignerEntry {
        val state = v.slot.state ?: throw ProtocolException("no vault")
        val share = KeyShare.fromBytes(state.share)
        // The lowest id neither in this device's shares nor kept (removed ones too: never used again).
        val taken = vaults.mainRoster()?.cosigners.orEmpty().map { it.id }.toSet()
        var id = nextCosignerId(share).toInt()
        while (id in taken) id++
        if (!Cosign.validId(id)) throw ProtocolException("too many co-signers")
        val seed = newEnrollSeed()
        val other = helper(id, seed)
        var offer: Offer? = null
        var conn: FrameConnection? = null
        var ch: Channel? = null
        try {
            val o = make(SessionPurpose.COSIGN, null).also { offer = it }
            pendingOffer = o.initiator.qr()
            link.offer(o.initiator.qr(), name())
            asked()
            var got: Pair<FrameConnection, SecureSession>?
            do { check(); other.check(); got = o.answered.poll(200, TimeUnit.MILLISECONDS) } while (got == null)
            pendingOffer = null
            conn = got.first
            val events = LinkedBlockingQueue<Any>()
            ch = Channel(got.first, got.second, events)
            ch.startReader()
            val s = CosignSession(ch, events)
            val hello = s.expect("cosign_hello", 60_000)
            val key = hello.bytes("key")
            val pin = got.second.peerIdentity()
            if (key.size != 65) throw ProtocolException("key")
            val named = Cosign.name(hello["name"])
            val theirs = other.part(id, seed, key, pin, named)
            check()
            val both = byteArrayOf(minOf(state.deviceId, other.id).toByte(), maxOf(state.deviceId, other.id).toByte())
            val mine = sealEnrollPart(enrollPart(share, both, id.toUByte(), seed), key)
            // The real vault's challenge and its decoy's, in random order: it cannot tell them apart.
            val decoy = v.contents.decoy?.vault?.let { try { Vault.fromBytes(it).unlockChallenge() } catch (e: Exception) { null } }
            val challenges = listOfNotNull(Vault.fromBytes(state.vault).unlockChallenge(), decoy).shuffled(java.security.SecureRandom())
            ch.send(mapOf("t" to "cosign_enroll", "id" to id, "public" to B64.encode(share.publicShares()),
                "parts" to listOf(B64.encode(mine), B64.encode(theirs)), "challenges" to challenges.map { B64.encode(it) },
                "owners" to state.roster.entries.associate { it.key.toString() to B64.encode(it.value) },
                "names" to (state.names + (state.deviceId to name())).filterKeys { it in state.roster.keys }.mapKeys { it.key.toString() },
                "vault_key" to B64.encode(share.vaultPublicKey()),
                "pieces" to if (v.isDecoy) emptyList() else v.cosignerPieces(id).orEmpty()))
            s.expect("cosign_saved", 30_000)
            val entry = CosignerEntry(id, pin, key, named, nowSeconds(), false, share.epoch().toLong())
            vaults.keepCosigner(entry)
            other.done(entry)
            v.cosignersChanged()
            conn.shutdownOutput()
            return entry
        } catch (e: Throwable) {
            other.failed()
            try { ch?.send(mapOf("t" to "error", "reason" to (e.message ?: "failed"))) } catch (_: Exception) {}
            conn?.shutdownOutput()
            throw e
        } finally {
            pendingOffer = null
            offer?.let { offers.remove(it) }
        }
    }

    companion object {
        /** How long an ask waits for the co-signer: then the QR. */
        const val WAIT_MS = 3_000L
        private val END = Any()

        /** Names one of this device's own pieces: a hash of a random value, which says nothing about the code or its site. */
        fun pieceId(t: Totp): String = hex(MessageDigest.getInstance("SHA-256").digest(
            "vulti/cosign-piece/v1".toByteArray() + byteArrayOf(t.piece.toByte()) + t.secret.toByteArray()).copyOf(16))

        /** The emergency key held here is the second member; the caller still owns it. */
        fun inHand(key: KeyShare, me: Int): Helper = object : Helper {
            override val id = key.deviceId().toInt()
            override fun part(new: Int, seed: ByteArray, key_: ByteArray, pin: ByteArray, name: String): ByteArray =
                sealEnrollPart(enrollPart(key, byteArrayOf(minOf(me, id).toByte(), maxOf(me, id).toByte()), new.toUByte(), seed), key_)
        }

        /**
         * The first linked device that says it is ready, with nothing to do on
         * it. An older one says nothing for [READY_MS], and then the scan does it.
         */
        fun linked(links: List<Link>, v: VaultSession, newId: Int, seed: ByteArray): Helper? {
            val state = v.slot.state ?: return null
            if (v.isDecoy) return null
            for (l in links) {
                if (!l.linked || l.peerId == state.deviceId || l.peerId !in state.roster.keys) continue
                val run = UUID.randomUUID().toString()
                val replies = LinkedBlockingQueue<JsonObject>()
                fun next(type: String, ms: Long): JsonObject {
                    val m = replies.poll(ms, TimeUnit.MILLISECONDS) ?: throw ProtocolException("no answer")
                    if (m.type != type) throw DeniedException()
                    return m
                }
                val nonce = try {
                    l.onCosign(run) { replies.put(it) }
                    l.sendCosign(mapOf("t" to "cosign_request", "run" to run, "id" to newId, "seed" to B64.encode(seed)))
                    next("cosign_ready", READY_MS).bytes("nonce")
                } catch (e: Exception) { l.onCosign(run, null); continue }
                return object : Helper {
                    override val id = l.peerId
                    override fun part(new: Int, seed: ByteArray, key: ByteArray, pin: ByteArray, name: String): ByteArray {
                        val proof = v.cosignProof(CosignLinkHelp.request(nonce, new, state.deviceId, seed, key, pin))
                        l.sendCosign(mapOf("t" to "cosign_key", "run" to run, "key" to B64.encode(key), "pin" to B64.encode(pin),
                            "name" to name, "proof" to B64.encode(proof)))
                        return next("cosign_part", 15_000).bytes("part")
                    }
                    override fun done(e: CosignerEntry) {
                        l.sendCosign(mapOf("t" to "cosign_done", "run" to run, "cosigner" to e.toJson())); l.onCosign(run, null)
                    }
                    override fun failed() { l.sendCosign(mapOf("t" to "cosign_end", "run" to run)); l.onCosign(run, null) }
                    override fun check() { if (!l.linked) throw ProtocolException("connection closed") }
                }
            }
            return null
        }

        private const val READY_MS = 3_000L
    }
}
