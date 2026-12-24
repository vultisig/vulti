// Co-signers (docs/SPEC.md 6.35, docs/APP-PROTOCOL.md "Co-signers"): a device
// that holds a key share at an id from 6 to 15 and never the vault. The
// counterpart of apple/Shared/Core/Cosigner.swift: the number a new one is
// checked by, what an owner device keeps about one, and the co-signer's own
// side (what it keeps, joining, answering). An owner phone's part in adding
// one is Engine.kt's `takeCosign`. Plain Kotlin, no Android imports.
package com.vulti.engine

import uniffi.vulti_ffi.*
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.KeyAgreement

object Cosign {
    fun validId(id: Int) = id in cosignerFirstId().toInt()..cosignerLastId().toInt()

    /** The co-signer id in a message (6 to 15). */
    internal fun id(m: JsonObject): Int {
        val n = (m["id"] as? Number)?.toInt() ?: throw ProtocolException("no co-signer id")
        if (!validId(n)) throw ProtocolException("bad co-signer id $n")
        return n
    }

    internal fun names(v: Any?): Map<Int, String> = (v as? Map<*, *>).orEmpty().entries.mapNotNull { (k, n) ->
        val id = (k as? String)?.toIntOrNull(); if (id == null || n !is String) null else id to n
    }.toMap()

    internal fun pins(v: Any?): Map<Int, ByteArray> = (v as? Map<*, *>).orEmpty().entries.associate { (k, p) ->
        val pin = B64.decode(p as? String ?: throw ProtocolException("owners"))
        if (!Pins.valid(pin)) throw ProtocolException("owners")
        ((k as? String)?.toIntOrNull() ?: throw ProtocolException("owners")) to pin
    }

    internal fun name(v: Any?): String = (v as? String)?.trim()?.take(64)?.takeIf { it.isNotEmpty() } ?: "Other device"

    /** A vault mark as a message or a kept state has it: 16 lowercase hex characters, or null. */
    internal fun mark(v: Any?): String? = (v as? String)?.takeIf { m -> m.length == 16 && m.all { it in '0'..'9' || it in 'a'..'f' } }

    internal fun random(n: Int) = ByteArray(n).also { SecureRandom().nextBytes(it) }
}

/**
 * This device's side when a linked device adds a co-signer (APP-PROTOCOL.md
 * "Adding one"): both have the vault open, so nobody is asked anything. A
 * link may have opened on the other's word that it is unlocked: it shows that
 * with a proof only an open vault can make, over a number made here, before
 * this device's part goes to it. On the link's thread.
 */
class CosignLinkHelp(private val share: KeyShare, private val me: Int, private val host: Int,
                     private val unlocked: UnlockedVault, private val keep: (CosignerEntry) -> Unit) {
    private class Run(val run: String, val id: Int, val seed: ByteArray, val nonce: ByteArray) { var key: ByteArray? = null; var pin: ByteArray? = null }
    private var run: Run? = null

    /** The answer to one of [MESSAGES], if it has one. */
    fun answer(m: JsonObject): JsonObject? {
        val name = (m["run"] as? String)?.takeIf { it.length in 1..64 } ?: return null
        return try { step(m, name) } catch (e: Exception) { run = null; mapOf("t" to "cosign_none", "run" to name) }
    }

    private fun step(m: JsonObject, name: String): JsonObject? {
        if (m.type == "cosign_request") {
            val seed = m.bytes("seed")
            if (seed.size != 32) throw ProtocolException("seed")
            val r = Run(name, Cosign.id(m), seed, Cosign.random(32))
            run = r
            return mapOf("t" to "cosign_ready", "run" to name, "nonce" to B64.encode(r.nonce))
        }
        val r = run?.takeIf { it.run == name } ?: throw ProtocolException("cosign")
        when (m.type) {
            "cosign_key" -> {
                val key = m.bytes("key"); val pin = m.bytes("pin")
                // One part for one request.
                if (r.key != null || key.size != 65 || !Pins.valid(pin)) throw ProtocolException("cosign_key")
                if (!unlocked.cosignProofOk(request(r.nonce, r.id, host, r.seed, key, pin), m.bytes("proof"))) throw ProtocolException("co-signer proof")
                val both = byteArrayOf(minOf(host, me).toByte(), maxOf(host, me).toByte())
                val part = sealEnrollPart(enrollPart(share, both, r.id.toUByte(), r.seed), key)
                r.key = key; r.pin = pin
                return mapOf("t" to "cosign_part", "run" to name, "part" to B64.encode(part))
            }
            "cosign_done" -> {
                val e = CosignerEntry.from(m["cosigner"])
                if (e == null || r.key == null || e.id != r.id || !e.key.contentEquals(r.key) || !e.pin.contentEquals(r.pin)) throw ProtocolException("co-signer")
                run = null
                keep(e)
            }
            else -> run = null
        }
        return null
    }

    companion object {
        val MESSAGES = setOf("cosign_request", "cosign_key", "cosign_done", "cosign_end")
        /** What the proof is over. */
        fun request(nonce: ByteArray, id: Int, host: Int, seed: ByteArray, key: ByteArray, pin: ByteArray): ByteArray =
            nonce + byteArrayOf(id.toByte(), host.toByte()) + seed + key + pin
    }
}

/** An owner device's record of one co-signer, beside its main vault's roster and never in it ([MainRoster.cosigners]). */
class CosignerEntry(
    val id: Int, val pin: ByteArray, val key: ByteArray, val name: String,
    /** When this record last changed (unix seconds): the newer one wins. */
    val at: Long,
    /** Removed: kept so an older copy does not bring it back. */
    val gone: Boolean = false,
    /** The epoch of the share it holds. */
    val epoch: Long = 0,
) {
    fun toJson(): JsonObject = mapOf("id" to id, "pin" to B64.encode(pin), "key" to B64.encode(key), "name" to name, "at" to at, "epoch" to epoch) +
        (if (gone) mapOf("gone" to true) else emptyMap())

    companion object {
        fun from(v: Any?): CosignerEntry? = try {
            val o = v as Map<*, *>
            val id = (o["id"] as Number).toInt()
            val pin = B64.decode(o["pin"] as String)
            val key = B64.decode(o["key"] as String)
            if (!Cosign.validId(id) || !Pins.valid(pin) || key.size != 65) null
            else CosignerEntry(id, pin, key, Cosign.name(o["name"]), (o["at"] as Number).toLong(), o["gone"] == true, (o["epoch"] as? Number)?.toLong() ?: 0)
        } catch (e: Exception) { null }

        /** [kept] with what was [heard]: each id's newer record (by time, then epoch). Null when nothing changed. */
        fun merge(kept: List<CosignerEntry>, heard: List<CosignerEntry>): List<CosignerEntry>? {
            val by = kept.associateBy { it.id }.toMutableMap()
            var changed = false
            for (h in heard) {
                val k = by[h.id]
                if (k != null && (k.at > h.at || (k.at == h.at && k.epoch >= h.epoch))) continue
                by[h.id] = h
                changed = true
            }
            return if (changed) by.values.sortedBy { it.id } else null
        }

        /** [kept] with co-signer [id] removed: it left, or the vault's keys changed without it. The record stays, so an older copy does not bring it back. */
        fun removing(id: Int, kept: List<CosignerEntry>): List<CosignerEntry> = kept.map { k ->
            if (k.id != id || k.gone) k else CosignerEntry(k.id, k.pin, k.key, k.name, maxOf(nowSeconds(), k.at + 1), true, k.epoch)
        }

        /** What a [news] proof is over: 32 bytes, so never a [CosignLinkHelp.request]. */
        private fun newsRequest(list: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-256").digest("vulti/cosigners/v1".toByteArray() + list)

        /**
         * What two linked devices tell each other (APP-PROTOCOL.md "Gossip"), with a proof only
         * an open vault can make: a link may have opened on the other's word that it is unlocked.
         */
        internal fun news(kept: List<CosignerEntry>, unlocked: UnlockedVault): JsonObject? {
            if (kept.isEmpty()) return null
            val list = Json.write(mapOf("cosigners" to kept.map { it.toJson() })).toByteArray()
            return mapOf("t" to "cosigners", "list" to B64.encode(list), "proof" to B64.encode(unlocked.cosignProof(newsRequest(list))))
        }

        /** The records in [news]; none without its proof. */
        internal fun heard(m: JsonObject, unlocked: UnlockedVault): List<CosignerEntry> = try {
            val list = m.bytes("list")
            if (!unlocked.cosignProofOk(newsRequest(list), m.bytes("proof"))) emptyList()
            else (Json.parseObject(String(list))["cosigners"] as? List<*>).orEmpty().mapNotNull { from(it) }
        } catch (e: Exception) { emptyList() }

        /** [kept] with [new]. The same device under an earlier id (left out by a key change, then added again) counts no more. */
        fun adding(new: CosignerEntry, kept: List<CosignerEntry>): List<CosignerEntry> =
            (kept.filter { it.id != new.id }.map { k ->
                if (k.gone || !Pins.same(k.pin, new.pin)) k
                else CosignerEntry(k.id, k.pin, k.key, k.name, maxOf(new.at, k.at + 1), true, k.epoch)
            } + new).sortedBy { it.id }
    }
}

// ------------------------------------------------------- the co-signer's own side

/** The co-signer's P-256 key that parts are sealed to: in software, kept with the share. */
class PartKey private constructor(private val private: ECPrivateKey, val publicKey: ByteArray) : DeviceKeyProvider {
    /** SECRET: the scalar (32 bytes) and the public key (65). */
    fun toBytes(): ByteArray = fixed(private.s) + publicKey

    override fun ecdh(peerPublicKey: ByteArray): ByteArray = KeyAgreement.getInstance("ECDH").run {
        init(private); doPhase(publicOf(peerPublicKey), true); generateSecret()
    }

    companion object {
        private val curve: ECParameterSpec by lazy {
            AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)
        }
        private fun fixed(n: BigInteger): ByteArray = n.toByteArray().let { b -> if (b.size >= 32) b.copyOfRange(b.size - 32, b.size) else ByteArray(32 - b.size) + b }
        private fun publicOf(x963: ByteArray): java.security.PublicKey {
            if (x963.size != 65 || x963[0] != 4.toByte()) throw ProtocolException("bad key")
            // A point off the curve is refused by the agreement itself (`doPhase`).
            return KeyFactory.getInstance("EC").generatePublic(
                ECPublicKeySpec(ECPoint(BigInteger(1, x963.copyOfRange(1, 33)), BigInteger(1, x963.copyOfRange(33, 65))), curve))
        }
        fun make(): PartKey {
            val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            val w = (pair.public as ECPublicKey).w
            return PartKey(pair.private as ECPrivateKey, byteArrayOf(4) + fixed(w.affineX) + fixed(w.affineY))
        }
        fun from(bytes: ByteArray): PartKey {
            if (bytes.size != 97) throw ProtocolException("part key")
            val k = KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(BigInteger(1, bytes.copyOf(32)), curve))
            return PartKey(k as ECPrivateKey, bytes.copyOfRange(32, 97))
        }
    }
}

/** One vault the co-signer helps: its share, the owner devices it answers, the challenges and its code pieces. Never the vault. */
class CosignerState(
    val share: KeyShare, val partKey: PartKey, val owners: Map<Int, ByteArray>, val names: Map<Int, String>,
    val challenges: List<ByteArray>, val pieces: Map<String, Totp>, val vaultKey: ByteArray,
    /**
     * The vault's mark, once an owner said it (`cosign_enroll`, or
     * `cosign_pieces` with the vault's key): a `cosign_code` is answered only
     * for the vault whose mark it carries. Null: enrolled by an older owner.
     */
    val mark: String? = null,
) {
    val id: Int get() = share.deviceId().toInt()
    val epoch: Long get() = share.epoch().toLong()
    val account: String get() = account(vaultKey)

    fun with(pieces: Map<String, Totp>, mark: String? = this.mark) = CosignerState(share, partKey, owners, names, challenges, pieces, vaultKey, mark)

    /** SECRET. */
    fun toBytes(): ByteArray = Json.write(mapOf("v" to 1, "share" to B64.encode(share.toBytes()), "part_key" to B64.encode(partKey.toBytes()),
        "owners" to owners.entries.associate { it.key.toString() to B64.encode(it.value) }, "names" to names.mapKeys { it.key.toString() },
        "challenges" to challenges.map { B64.encode(it) }, "pieces" to pieces.mapValues { codePieceJson(it.value) },
        "vault_key" to B64.encode(vaultKey)) + (mark?.let { mapOf("mark" to it) } ?: emptyMap())).toByteArray()

    companion object {
        /** The store's name for it: from the vault key's hash, so two vaults never meet. */
        fun account(vaultKey: ByteArray): String = "cosigner." + hex(MessageDigest.getInstance("SHA-256").digest(vaultKey).copyOf(12))

        fun from(bytes: ByteArray): CosignerState {
            val j = Json.parseObject(String(bytes))
            if ((j["v"] as? Number)?.toInt() != 1) throw ProtocolException("co-signer state")
            return CosignerState(KeyShare.fromBytes(j.bytes("share")), PartKey.from(j.bytes("part_key")), Cosign.pins(j["owners"]), Cosign.names(j["names"]),
                (j["challenges"] as? List<*>).orEmpty().map { B64.decode(it as String) },
                (j["pieces"] as? Map<*, *>).orEmpty().entries.mapNotNull { (k, v) -> codePieceFrom(v)?.let { k as String to it } }.toMap(), j.bytes("vault_key"),
                Cosign.mark(j["mark"]))
        }
    }
}

/**
 * Where a co-signer's states are. On Android each is sealed under a keystore
 * key made with `setUnlockedDeviceRequired(true)`: [get] is null while the
 * device is locked, and [set] throws.
 */
interface CosignerSecrets {
    fun accounts(): List<String>
    fun get(account: String): ByteArray?
    fun set(account: String, bytes: ByteArray)
    fun delete(account: String)
}

class CosignerStore(private val secrets: CosignerSecrets) {
    /** Every vault this device helps; none while it is locked. */
    fun all(): List<CosignerState> = secrets.accounts().mapNotNull(::read)
    fun find(vaultKey: ByteArray): CosignerState? = read(CosignerState.account(vaultKey))
    fun save(s: CosignerState) = secrets.set(s.account, s.toBytes())
    fun remove(vaultKey: ByteArray) = secrets.delete(CosignerState.account(vaultKey))
    private fun read(account: String) = try { secrets.get(account)?.let(CosignerState::from) } catch (e: Exception) { null }
}

/** The co-signer's new state from a `cosign_enroll`: both parts opened, the share made and checked against the vault key. */
private fun enrolled(m: JsonObject, key: PartKey, old: CosignerState?): CosignerState {
    val id = Cosign.id(m)
    val parts = (m["parts"] as? List<*>).orEmpty().map { B64.decode(it as? String ?: throw ProtocolException("parts")) }
    if (parts.size != 2) throw ProtocolException("parts")
    val vaultKey = m.bytes("vault_key")
    val share = enrollCosigner(id.toUByte(), m.bytes("public"), parts.map { openEnrollPart(key, key.publicKey, it) })
    if (!share.vaultPublicKey().contentEquals(vaultKey)) throw ProtocolException("vault key")
    if (old != null && (!old.vaultKey.contentEquals(vaultKey) || share.epoch().toLong() <= old.epoch)) throw ProtocolException("epoch")
    val owners = Cosign.pins(m["owners"])
    val challenges = (m["challenges"] as? List<*>).orEmpty().map { B64.decode(it as? String ?: throw ProtocolException("challenges")) }
    if (owners.isEmpty() || challenges.isEmpty()) throw ProtocolException("cosign_enroll")
    return CosignerState(share, key, owners, Cosign.names(m["names"]), challenges, old?.pieces.orEmpty() + piecesOf(m, id), vaultKey,
        Cosign.mark(m["mark"]) ?: old?.mark)
}

private fun piecesOf(m: JsonObject, id: Int): Map<String, Totp> = (m["pieces"] as? List<*>).orEmpty().take(4096).mapNotNull { v ->
    val o = v as? Map<*, *>
    val entry = (o?.get("entry") as? String)?.takeIf { it.isNotEmpty() }
    val t = codePieceFrom(o?.get("totp"))
    if (entry == null || t == null || t.piece.toInt() != id) null else entry to t
}.toMap()

/** An open session read by one thread, in order: a message the caller does not want now waits for the next [next]. */
class CosignSession(val ch: Channel, private val events: LinkedBlockingQueue<Any>) {
    private val waiting = ArrayDeque<JsonObject>()

    /** The next message that is [wanted]; null after [ms] (0: no end). Throws when the session ends. */
    fun next(ms: Long = 0, wanted: (JsonObject) -> Boolean): JsonObject? {
        waiting.indexOfFirst(wanted).takeIf { it >= 0 }?.let { return waiting.removeAt(it) }
        val end = System.nanoTime() + ms * 1_000_000
        while (true) {
            val e = if (ms == 0L) events.take() else events.poll(maxOf(0, end - System.nanoTime()), TimeUnit.NANOSECONDS) ?: return null
            when (e) {
                is Channel.Frame -> ch.unwrap(e.frame)?.let { m -> if (wanted(m)) return m else if (waiting.size < 64) waiting.addLast(m) }
                is Channel.Closed -> throw if (isEof(e.error)) ProtocolException("connection closed") else e.error
            }
        }
    }

    fun expect(type: String, ms: Long): JsonObject = next(ms) { it.type == type } ?: throw ProtocolException("no answer")

    companion object {
        /** The co-signer's end: answers [offer] on [conn] as a guest. [allowed]: null for a first meeting, else the owners' pins. */
        fun answer(conn: FrameConnection, offer: String, identity: IdentityKeyProvider, allowed: List<ByteArray>?): CosignSession = try {
            val responder = SessionResponder(offer, identity, allowed)
            conn.setReadTimeout(15_000)
            conn.send(mapOf("t" to "hello", "sid" to hex(readOffer(offer).sessionId), "response" to B64.encode(responder.response()), RawFrames.KEY to 1, RawFrames.PACK to 1))
            var reply: JsonObject
            do { reply = conn.receive() } while (reply.type != "finish" && reply.type != "error")
            if (reply.type == "error") throw RemoteError(reply["reason"] as? String ?: "")
            val session = responder.complete(reply.bytes("finish"))
            conn.noteFinish(reply)
            conn.setReadTimeout(0)
            val events = LinkedBlockingQueue<Any>()
            CosignSession(Channel(conn, session, events).also { it.startReader() }, events)
        } catch (e: Throwable) { conn.close(); throw e }
    }
}

object CosignJoin {
    /**
     * After its user's "Be a co-signer": answers the owner's `cosign` [offer]
     * on [conn], takes its share and saves it. Blocks until done.
     */
    fun run(conn: FrameConnection, offer: String, identity: IdentityKeyProvider, name: String, store: CosignerStore): CosignerState {
        val info = readOffer(offer)
        if (info.purpose != SessionPurpose.COSIGN) throw ProtocolException("not a co-signer code")
        val s = CosignSession.answer(conn, offer, identity, null)
        try {
            if (!Pins.same(s.ch.session.peerIdentity(), info.identity)) throw ProtocolException("host identity")
            val key = PartKey.make()
            s.ch.send(mapOf("t" to "cosign_hello", "key" to B64.encode(key.publicKey), "name" to name))
            val state = enrolled(s.expect("cosign_enroll", 60_000), key, null)
            if (state.owners.values.none { Pins.same(it, info.identity) }) throw ProtocolException("owners")
            store.save(state)
            s.ch.send(mapOf("t" to "cosign_saved", "epoch" to state.epoch))
            return state
        } catch (e: Throwable) {
            try { s.ch.send(mapOf("t" to "error", "reason" to (e.message ?: "failed"))) } catch (_: Exception) {}
            throw e
        } finally { s.ch.conn.shutdownOutput() }
    }
}

/** The co-signer's conditions (SPEC.md 6.35) other than holding the share. */
interface CosignConditions {
    /** Vulti is in the foreground. */
    val foreground: Boolean
    /** The nearby check with the device on [s]: "uwb", "ble", or null (not near). Blocks for at most [NearCheck.LIMIT_MS]. */
    fun near(s: CosignSession): String?
}

/** The co-signer's side of a pinned session with an owner device: answers until it closes. */
object CosignerServe {
    /** What the co-signer's screen says about an answer. */
    sealed class Event {
        object Unlocked : Event()
        object Code : Event()
        /** It did not answer: [reason] as in `cosign_none`. */
        class Refused(val reason: String) : Event()
    }

    private val asks = setOf("cosign_unlock", "cosign_code", "cosign_pieces", "cosign_enroll", "bye")

    fun run(s: CosignSession, vaultKey: ByteArray, store: CosignerStore, conditions: CosignConditions, event: (Event) -> Unit = {}) =
        run(s, store, { listOfNotNull(store.find(vaultKey)) }, conditions, event)

    /**
     * Every vault this co-signer helps that the session's owner device is of
     * ([states], read again for each message): one device can be in two
     * vaults ("Homes"), and each message is answered for its own vault only.
     * An unlock's vault is the one whose challenge it is; pieces name their
     * vault by its key (and say its mark); a code is asked by mark. A message
     * that names a vault not kept here is refused, never answered by another.
     */
    fun run(s: CosignSession, store: CosignerStore, states: () -> List<CosignerState>, conditions: CosignConditions, event: (Event) -> Unit = {}) {
        while (true) {
            val m = try { s.next { it.type in asks }!! } catch (e: Throwable) { s.ch.close(); return }
            try {
                when (m.type) {
                    "bye" -> { s.ch.close(); return }
                    "cosign_enroll" -> s.ch.send(try {
                        mapOf("t" to "cosign_saved", "epoch" to again(m, s.ch.session.peerIdentity(), store).epoch)
                    } catch (e: Exception) {
                        // Refused, and the session stays: an `error` would close it.
                        mapOf("t" to "cosign_refused", "reason" to (e.message ?: "refused"))
                    })
                    // A locked device reads nothing: the pieces wait for the next session.
                    "cosign_pieces" -> piecesFor(m, states())?.let { st -> store.save(st.with(piecesOf(m, st.id), Cosign.mark(m["mark"]) ?: st.mark)) }
                    else -> {
                        val reply = answer(m, states(), s, conditions) { st, mark -> st.with(st.pieces, mark).also { store.save(it) } } ?: continue
                        s.ch.send(reply)
                        event(when (reply.type) {
                            "cosign_partial" -> Event.Unlocked
                            "cosign_piece" -> Event.Code
                            else -> Event.Refused(reply["reason"] as String)
                        })
                    }
                }
            } catch (e: Exception) { /* a closed session ends at the next read */ }
        }
    }

    /** The vault a `cosign_pieces` is of: by its key; from an owner that sends none (older), the only vault here, or the one with its mark. */
    private fun piecesFor(m: JsonObject, all: List<CosignerState>): CosignerState? {
        val key = try { (m["vault_key"] as? String)?.let { B64.decode(it) } } catch (e: Exception) { return null }
        if (key != null) return all.firstOrNull { it.vaultKey.contentEquals(key) }
        // (An empty mark is no mark.)
        val mark = m["mark"].takeIf { it != "" }
        if (mark != null) return Cosign.mark(mark)?.let { k -> all.firstOrNull { it.mark == k } }
        return all.singleOrNull()
    }

    /** [bind]: a vault enrolled before marks hears its mark for the first time: kept with it from then on. */
    private fun answer(m: JsonObject, all: List<CosignerState>, s: CosignSession, c: CosignConditions,
                       bind: (CosignerState, String) -> CosignerState = { st, _ -> st }): JsonObject? {
        val ask = m["id"] as? String ?: return null
        fun none(reason: String) = mapOf("t" to "cosign_none", "id" to ask, "reason" to reason)
        if (all.isEmpty()) return none("locked")
        val unlock = m.type == "cosign_unlock"
        val challenge = if (!unlock) null else try { m.bytes("challenge") } catch (e: Exception) { return none("challenge") }
        // An unlock is of the vault whose challenge it is (the vault's or its decoy's); a code, of the vault whose mark it carries.
        val st = if (challenge != null) all.firstOrNull { st -> st.challenges.any { it.contentEquals(challenge) } } ?: return none("challenge")
            else if (m["mark"] != null && m["mark"] != "") {
                val k = Cosign.mark(m["mark"]) ?: return none("none")
                all.firstOrNull { it.mark == k }
                    // A mark not heard before, and the one vault here was enrolled before marks: it is that vault's, from now on.
                    ?: all.singleOrNull()?.takeIf { it.mark == null }?.let { bind(it, k) }
                    ?: return none("none")
            }
            // No mark (an owner from before marks): the only vault here; with two, the one vault that keeps this entry, or none.
            else all.singleOrNull() ?: all.filter { it.pieces.containsKey(m["entry"] as? String) }.singleOrNull() ?: return none("none")
        if (challenge != null) {
            // Its mark is another vault's here: the ask is not what it says. (A mark that is no vault's here may be
            // the decoy's, which this device does not know; and no mark is bound by an unlock.)
            val named = (m["mark"] as? String)?.takeIf { it.isNotEmpty() }?.let { k -> all.firstOrNull { it.mark == k } }
            if (named != null && named !== st) return none("challenge")
            if ((m["epoch"] as? Number)?.toLong()?.let { it != st.epoch } == true) return none("epoch")
        }
        val piece = if (unlock) null else st.pieces[m["entry"] as? String] ?: return none("none")
        if (!c.foreground) return none("locked")
        val near = c.near(s) ?: return none("far")
        // The check took a while: still in front.
        if (!c.foreground) return none("locked")
        if (piece != null) return mapOf("t" to "cosign_piece", "id" to ask, "totp" to codePieceJson(piece), "near" to near)
        val partial = try { cosignUnlock(st.share, challenge!!, st.challenges) } catch (e: VultiException) { return none("locked") }
        return mapOf("t" to "cosign_partial", "id" to ask, "partial" to B64.encode(partial), "near" to near)
    }

    /** A `cosign_enroll` after a key change: taken with no question from an owner, for the same vault and id and a greater epoch. */
    private fun again(m: JsonObject, from: ByteArray, store: CosignerStore): CosignerState {
        val old = store.find(m.bytes("vault_key"))
        if (old == null || old.owners.values.none { it.contentEquals(from) } || Cosign.id(m) != old.id) throw ProtocolException(UNKNOWN_DEVICE)
        return enrolled(m, old.partKey, old).also { store.save(it) }
    }
}

// ------------------------------------------------------------- the nearby check

/** One device's radios. The link and the session prove who the other device is, never where: only these do. */
interface NearRadio {
    /** A new UWB ranging session; null when this device has no UWB, or may not use it. */
    fun ranging(): NearRanging?
    /** Bluetooth LE: [token] (16 bytes, a service UUID) heard from close by within [ms]. Blocks. */
    fun hears(token: ByteArray, ms: Long): Boolean
    /** Bluetooth LE: advertises [token] for [ms]. False: it cannot. Blocks. */
    fun advertise(token: ByteArray, ms: Long): Boolean = false
}

/** One UWB ranging session, good for one check. */
interface NearRanging {
    /** What the other device ranges with. */
    val token: ByteArray
    /** True at the first distance measured of [metres] or less; false when [ms] pass without one. Blocks. */
    fun comes(metres: Double, peer: ByteArray, ms: Long): Boolean
}

object NearCheck {
    const val METRES = 3.0
    /** How long one check may take: inside the asking device's 3 s. */
    const val LIMIT_MS = 2_200L

    /** The co-signer's side: "uwb", "ble", or null (not near). When both devices have UWB only UWB counts. */
    fun run(s: CosignSession, radio: NearRadio): String? = try {
        val end = System.nanoTime() + LIMIT_MS * 1_000_000
        fun left() = maxOf(0L, (end - System.nanoTime()) / 1_000_000)
        val id = UUID.randomUUID().toString()
        val ble = Cosign.random(16)
        val mine = radio.ranging()
        s.ch.send(mapOf("t" to "near_start", "id" to id, "ble" to B64.encode(ble)) + (if (mine != null) mapOf("uwb" to B64.encode(mine.token)) else emptyMap()))
        val reply = s.next(LIMIT_MS) { it.type == "near_started" && it["id"] == id }
        when {
            reply == null || left() == 0L -> null
            mine != null && reply["uwb"] is String -> if (mine.comes(METRES, reply.bytes("uwb"), left())) "uwb" else null
            else -> if (radio.hears(ble, left())) "ble" else null
        }
    } catch (e: Exception) { null }

    /**
     * The owner device's side of one `near_start` ([m]): ranges with the
     * co-signer, or advertises the token it sent, for the whole check. It
     * decides nothing. Blocks.
     */
    fun answer(ch: Channel, m: JsonObject, radio: NearRadio) {
        try {
            val id = m["id"] as? String ?: return
            val ble = m.bytes("ble").takeIf { it.size == 16 } ?: return
            val theirs = if (m["uwb"] is String) m.bytes("uwb") else null
            val mine = theirs?.let { radio.ranging() }
            ch.send(mapOf("t" to "near_started", "id" to id) + (if (mine != null) mapOf("uwb" to B64.encode(mine.token)) else emptyMap()))
            if (mine != null) mine.comes(-1.0, theirs, LIMIT_MS + 500) else radio.advertise(ble, LIMIT_MS + 500)
        } catch (e: Exception) {}
    }
}
