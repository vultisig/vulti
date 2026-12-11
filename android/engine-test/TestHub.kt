// The other devices, written from docs/APP-PROTOCOL.md rather than from the
// engine: the test Mac (device 1, host and link peer) and a member phone.
import com.vulti.engine.*
import uniffi.vulti_ffi.*
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

// --------------------------------------------------------------- test Mac

class HubPeer(val conn: FrameConnection, val session: SecureSession) {
    var id = 0
    fun send(m: JsonObject) = synchronized(this) {
        conn.send(mapOf("t" to "s", "c" to B64.encode(session.seal(Json.write(m).toByteArray()))))
    }
}

/** Device 1, written from the protocol document (v3). */
class TestHub(val name: String) {
    val identity = SoftwareIdentity()
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val address = InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort)
    @Volatile private var initiator: SessionInitiator? = null
    @Volatile private var allowed: List<ByteArray>? = null
    val opened = LinkedBlockingQueue<HubPeer>()
    val inbox = LinkedBlockingQueue<Pair<HubPeer, JsonObject>>()

    init {
        thread(isDaemon = true, name = "hub-accept") {
            while (true) {
                val socket = server.accept()
                thread(isDaemon = true, name = "hub-conn") { serve(FrameConnection(socket)) }
            }
        }
    }

    /** What the Mac shows: the offer plus the vault's name. */
    fun offer(purpose: SessionPurpose, allowedPeers: List<ByteArray>?, vaultName: String = "main"): String {
        val i = SessionInitiator(purpose, identity)
        allowed = allowedPeers
        initiator = i
        return qrWithVault(i.qr(), vaultName)
    }

    private fun serve(conn: FrameConnection) {
        val hello = try { conn.receive() } catch (e: Exception) { conn.close(); return }
        val i = initiator
        if (hello.type != "hello" || i == null || hello.str("sid") != hex(readOffer(i.qr()).sessionId)) {
            conn.send(mapOf("t" to "error", "reason" to "unknown session")); conn.close(); return
        }
        initiator = null
        val result = try {
            i.finish(hello.bytes("response"), allowed)
        } catch (e: VultiException) {
            conn.send(mapOf("t" to "error", "reason" to "handshake")); conn.close(); return
        }
        conn.send(mapOf("t" to "finish", "finish" to B64.encode(result.finishMessage)))
        val peer = HubPeer(conn, result.session)
        opened.put(peer)
        try {
            while (true) {
                val f = conn.receive()
                if (f.type == "s") inbox.put(peer to Json.parseObject(String(peer.session.open(f.bytes("c")))))
            }
        } catch (e: Exception) {
            inbox.put(peer to mapOf("t" to "_closed"))
        }
    }

    fun expect(peer: HubPeer, type: String): JsonObject {
        while (true) {
            val (p, m) = inbox.next()
            if (p !== peer) continue // earlier connections going away
            if (m.type == type) return m
            if (m.type == "error" || m.type == "_closed") error("phone sent ${m.type} ${m["reason"] ?: ""} while hub expected $type")
        }
    }

    lateinit var share: KeyShare
    lateinit var vault: Vault
    lateinit var unlocked: UnlockedVault
    lateinit var roster: Map<Int, ByteArray>
    /** The vault's decoy vault, made at setup (step 11). */
    lateinit var decoyVault: Vault
    /** False: a Mac from before the decoy vault, which makes none and sends none. */
    var sendDecoy = true
    val log = VaultLog()
    val logLock = Any()
    /** The Mac's blob store. */
    val blobs = ConcurrentHashMap<String, ByteArray>()
    /** How the Mac answers `blob_want`: ok, none, wronghash, gap, slow (piece 0, then wait for [HubLink.resume]). */
    @Volatile var blobMode = "ok"

    /** Reconcile and do what follows it for files: drop gone blobs. Call with logLock held. */
    fun reconcile(): VaultContents =
        unlocked.reconcile(vault, log, nowSeconds().toULong()).also { c -> c.goneBlobs.forEach { blobs.remove(it) } }

    fun pairOne(id: Int, setupId: ByteArray): HubPeer {
        val p = opened.next()
        expect(p, "confirmed")
        p.id = id
        p.send(mapOf("t" to "assigned", "device_id" to id, "setup_id" to B64.encode(setupId)))
        return p
    }

    fun runSetup(a: HubPeer, b: HubPeer, setupId: ByteArray) {
        val peers = mapOf(a.id to a, b.id to b)
        roster = mapOf(1 to ownIdentity(identity), 2 to peers[2]!!.session.peerIdentity(), 3 to peers[3]!!.session.peerIdentity())
        val rosterJson = roster.mapKeys { it.key.toString() }.mapValues { B64.encode(it.value) }
        peers.values.forEach { it.send(mapOf("t" to "roster", "devices" to rosterJson)) }

        val dkg = SetupSession(1u, setupId)
        val dealings = mutableMapOf(1 to dkg.dealing())
        val sharesForMe = mutableMapOf<UByte, ByteArray>(1u.toUByte() to dkg.shareFor(1u))
        val readyKeys = mutableMapOf<Int, ByteArray>()
        var relayed = 0
        var finalized: KeyShare? = null
        while (readyKeys.size < 2) {
            val (p, m) = inbox.next()
            when (m.type) {
                "relay" -> {
                    val to = (m["to"] as Number).toInt()
                    @Suppress("UNCHECKED_CAST")
                    peers.getValue(to).send(mapOf("t" to "relay", "from" to p.id, "m" to (m["m"] as JsonObject)))
                    relayed++
                }
                "dealing" -> {
                    dealings[p.id] = m.bytes("dealing")
                    if (dealings.size == 3) {
                        val all = dealings.mapKeys { it.key.toString() }.mapValues { B64.encode(it.value) }
                        peers.values.forEach { it.send(mapOf("t" to "dealings", "dealings" to all)) }
                        peers.values.forEach { it.send(mapOf("t" to "share", "from" to 1, "share" to B64.encode(dkg.shareFor(it.id.toUByte())))) }
                    }
                }
                "share" -> {
                    sharesForMe[p.id.toUByte()] = m.bytes("share")
                    if (sharesForMe.size == 3) finalized = dkg.finalize(listOf(1, 2, 3).map { dealings.getValue(it) }, sharesForMe)
                }
                "ready" -> readyKeys[p.id] = m.bytes("vault_key")
                "error", "_closed" -> error("phone ${p.id} sent ${m.type} ${m["reason"] ?: ""}")
            }
        }
        share = finalized ?: error("hub never got all shares")
        check(relayed == 5, "Mac relayed 5 peer-link messages (offer, response, finish, 2 shares): $relayed")
        check(readyKeys.values.all { it.contentEquals(share.vaultPublicKey()) }, "both phones' ready vault_key equals the Mac's")
        val created = createVaultUnlocked(share)
        vault = created.vault
        unlocked = created.unlocked
        val vaultB64 = B64.encode(vault.toBytes())
        if (sendDecoy) {
            // Step 11: the decoy from the unlocked new vault, and its record (no ids) in the real log.
            decoyVault = unlocked.createDecoy(share)
            val t = nowSeconds().toULong()
            synchronized(logLock) { log.add(unlocked.sealEntry(vault, decoyEntry(DecoyState(decoyVault.toBytes(), emptyList(), t, t)))) }
            val decoyB64 = B64.encode(decoyVault.toBytes())
            peers.values.forEach { it.send(mapOf("t" to "vault", "vault" to vaultB64, "decoy" to decoyB64)) }
        } else {
            peers.values.forEach { it.send(mapOf("t" to "vault", "vault" to vaultB64)) }
        }
        peers.values.forEach { it.send(mapOf("t" to "done")); it.conn.close() }
    }

    fun others() = listOf(roster.getValue(2), roster.getValue(3))

    // ---- sharing, written from the document ("Sharing") ----

    /** The share QR: exactly `SessionInitiator(.share).qr()`, no vault name; any device may open it. */
    fun shareOffer(): String {
        val i = SessionInitiator(SessionPurpose.SHARE, identity)
        allowed = null
        initiator = i
        return i.qr()
    }

    fun sharedState(): SharedState? = synchronized(logLock) { reconcile().shared }

    /** Saved like an edited entry: updatedAt = max(now, old + 1); created (createdAt = now) on the first change. Call with logLock held. */
    private fun saveShared(next: SharedState) {
        val old = reconcile().shared
        val t = nowSeconds().toULong()
        log.add(unlocked.sealEntry(vault, sharedEntry(next.copy(updatedAt = maxOf(t, (old?.updatedAt ?: 0u) + 1u)))))
        reconcile()
    }

    fun changeShared(change: (SharedState) -> SharedState) = synchronized(logLock) {
        val t = nowSeconds().toULong()
        saveShared(change(reconcile().shared ?: SharedState(false, emptyList(), emptyList(), t, t)))
    }

    /** The saves of the last `share_hello`, as sent. */
    @Volatile var lastSaves: List<ByteArray> = emptyList()

    /**
     * Steps 1-4 as the owner's device, for one guest [p]: who it is decides;
     * [share] is the owner's answer for a new phone; [seq] goes in the package.
     * Returns "shared", "denied" or "removed".
     */
    fun serveShare(p: HubPeer, share: Boolean = true, seq: Long = nowSeconds(), version: Long? = null): String {
        val hello = expect(p, "share_hello")
        val key = hello.bytes("key")
        val memberId = hello.str("member")
        // Checked first: a member of another vault is denied, and nothing is taken in.
        if (memberId.isNotEmpty() && (hello["mark"] as? String ?: "") != docMark(vault.toBytes())) {
            lastSaves = emptyList()
            p.send(mapOf("t" to "share_denied")); p.conn.close(); return "denied"
        }
        lastSaves = (hello["saves"] as List<*>).map { B64.decode(it as String) }
        val t = nowSeconds().toULong()
        val st = sharedState() ?: SharedState(false, emptyList(), emptyList(), t, t)
        val found = st.members.firstOrNull { it.id == memberId }
        val member = when {
            found != null && found.identity.contentEquals(p.session.peerIdentity()) && found.key.contentEquals(key) -> {
                synchronized(logLock) {
                    var ids = st.ids
                    for (save in lastSaves) {
                        if (save.size > 65_536) continue
                        log.add(save)
                        if (!st.all) ids = ids + acceptedEntryId(save)
                    }
                    saveShared(st.copy(ids = ids.distinct()))
                }
                found
            }
            memberId.isEmpty() -> {
                if (!share) { p.send(mapOf("t" to "share_denied")); p.conn.close(); return "denied" }
                val m = SharedMember(newEntryId(), hello.str("name"), "phone", key, p.session.peerIdentity(), 0u, t)
                synchronized(logLock) { saveShared(st.copy(members = st.members.filter { !it.identity.contentEquals(m.identity) } + m)) }
                m
            }
            else -> { p.send(mapOf("t" to "share_removed")); p.conn.close(); return "removed" }
        }
        val pkg = SharePackage(vault.toBytes(), roster.map { (k, v) -> k.toUByte() to v }.toMap(), name, member.id, seq.toULong(),
            sharedLogins(sharedState()!!, entries()), (version ?: synchronized(logLock) { log.version().toLong() }).toULong())
        p.send(mapOf("t" to "share_package", "package" to B64.encode(sealSharePackage(member.key, pkg))))
        expect(p, "share_done")
        p.conn.close()
        return "shared"
    }

    fun entries(): List<Entry> = synchronized(logLock) { reconcile().entries }

    /** The Mac's side of an open link, written from the document. */
    inner class HubLink(val p: HubPeer) {
        @Volatile var ended: String? = null
        @Volatile var deltas = 0
        /** Every id the phone asked for, in order (an id twice = asked twice). */
        val wanted = java.util.concurrent.CopyOnWriteArrayList<String>()
        /** Ids the Mac has finished answering. */
        val answered = java.util.concurrent.CopyOnWriteArrayList<String>()
        /** Pieces received from the phone, by blob id. */
        val piecesIn = ConcurrentHashMap<String, Int>()
        private val asked = HashSet<String>()
        private val incoming = HashMap<String, java.io.ByteArrayOutputStream>()
        /** The blob whose pieces are coming in; a piece of another one before its last piece = mixed. */
        private var inProgress: String? = null
        @Volatile var mixed = false
        /** On the first piece of a blob from the phone, send `changed`, and note whether its `summary` came before the last piece. */
        @Volatile var changedOnFirstPiece = false
        private var awaitingSummary = false
        @Volatile var summaryDuringBlob: Boolean? = null
        /** Slow mode: piece 0 has gone out; the rest waits for [resume]. */
        @Volatile var slowStarted = false
        val resume = java.util.concurrent.CountDownLatch(1)
        /** Blobs go out on their own thread, in the order asked, so the Mac keeps reading meanwhile. */
        private val sender = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "hub-blobs").apply { isDaemon = true } }

        /** A whole blob in pieces of at most 262144 bytes. */
        fun sendBlob(id: String, blob: ByteArray, seqs: (Int) -> Int = { it }) {
            val pieces = blob.toList().chunked(262_144).map { it.toByteArray() }
            pieces.forEachIndexed { i, piece ->
                p.send(mapOf("t" to "blob", "id" to id, "seq" to seqs(i), "last" to (i == pieces.size - 1), "data" to B64.encode(piece)))
            }
        }

        private fun answer(id: String) {
            val blob = blobs[id]
            try {
                when {
                    blob == null || blobMode == "none" -> p.send(mapOf("t" to "blob_none", "id" to id))
                    blobMode == "wronghash" -> sendBlob(id, blob.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() })
                    blobMode == "slow" -> {
                        p.send(mapOf("t" to "blob", "id" to id, "seq" to 0, "last" to false, "data" to B64.encode(blob.copyOfRange(0, 262_144))))
                        slowStarted = true
                        resume.await(30, TimeUnit.SECONDS)
                        sendBlob(id, blob.copyOfRange(262_144, blob.size)) { it + 1 }
                    }
                    blobMode == "gap" -> {
                        val half = blob.size / 2
                        p.send(mapOf("t" to "blob", "id" to id, "seq" to 0, "last" to false, "data" to B64.encode(blob.copyOfRange(0, half))))
                        p.send(mapOf("t" to "blob", "id" to id, "seq" to 2, "last" to true, "data" to B64.encode(blob.copyOfRange(half, blob.size))))
                    }
                    else -> sendBlob(id, blob)
                }
            } catch (_: Exception) {}
            answered.add(id)
        }

        private fun askForMissing(c: VaultContents) {
            val ids = c.blobs.filter { !blobs.containsKey(it) && asked.add(it) }
            ids.chunked(64).forEach { p.send(mapOf("t" to "blob_want", "ids" to it)) }
        }

        private fun receive(m: JsonObject) {
            val id = m.str("id")
            if (id !in asked) return
            val p0 = inProgress
            if (p0 != null && p0 != id) mixed = true
            inProgress = id
            val buf = incoming.getOrPut(id) { java.io.ByteArrayOutputStream() }
            val n = piecesIn.merge(id, 1, Int::plus)!!
            if ((m["seq"] as Number).toInt() != n - 1) { piecesIn[id] = -1000; return }
            if (n == 1 && m["last"] != true && changedOnFirstPiece) {
                changedOnFirstPiece = false
                awaitingSummary = true
                p.send(mapOf("t" to "changed"))
            }
            buf.write(m.bytes("data"))
            if (m["last"] == true) {
                inProgress = null
                val blob = incoming.remove(id)!!.toByteArray()
                if (fileBlobId(blob) == id) blobs[id] = blob
            }
        }

        init {
            // The Mac's side of "every 20 s of silence send ping" (300 ms in this test).
            thread(isDaemon = true, name = "hub-ping") {
                while (ended == null) { Thread.sleep(300); if (ended == null) try { ping() } catch (_: Exception) {} }
            }
            p.send(mapOf("t" to "summary", "summary" to B64.encode(synchronized(logLock) { log.summary() })))
            thread(isDaemon = true, name = "hub-link") {
                while (ended == null) {
                    val (from, m) = inbox.poll(100, TimeUnit.MILLISECONDS) ?: continue
                    if (from !== p) continue
                    // A reply can meet a phone that has just said bye; keep reading to see it.
                    try { when (m.type) {
                        "summary" -> {
                            if (awaitingSummary) { awaitingSummary = false; summaryDuringBlob = inProgress != null }
                            // In parts that each fit a frame, as the apps send them (a vault's records are big).
                            synchronized(logLock) { log.deltaPartsFor(m.bytes("summary"), (MAX_FRAME / 2).toULong()) }
                                .forEach { p.send(mapOf("t" to "delta", "delta" to B64.encode(it))) }
                        }
                        "delta" -> {
                            val (changed, c) = synchronized(logLock) {
                                log.apply(vault, m.bytes("delta"))
                                val before = log.summary()
                                val c = reconcile()
                                !before.contentEquals(log.summary()) to c
                            }
                            deltas++
                            if (changed) p.send(mapOf("t" to "changed"))
                            askForMissing(c)
                        }
                        "blob_want" -> (m["ids"] as List<*>).forEach { id -> wanted.add(id as String); sender.execute { answer(id) } }
                        "blob" -> receive(m)
                        "changed" -> p.send(mapOf("t" to "summary", "summary" to B64.encode(synchronized(logLock) { log.summary() })))
                        "bye" -> ended = "bye"
                        "_closed" -> ended = "closed"
                        "error" -> ended = "error ${m["reason"]}"
                    } } catch (_: java.io.IOException) {}
                }
            }
        }

        fun save(e: Entry) {
            val changed = synchronized(logLock) {
                val before = log.summary()
                log.add(unlocked.sealEntry(vault, e))
                reconcile()
                !before.contentEquals(log.summary())
            }
            if (changed) p.send(mapOf("t" to "changed"))
        }

        /** The Mac adds a file: the blob into its store first, then the entry. */
        fun addFile(label: String, bytes: ByteArray): Entry {
            val sealed = sealFile(bytes)
            blobs[sealed.blobId] = sealed.blob
            val t = nowSeconds().toULong()
            val e = Entry(newEntryId(), "", "", "", "", false, t, t, false,
                FileRef(label, "$label.pdf", "application/pdf", bytes.size.toULong(), sealed.blobId, sealed.key))
            save(e)
            return e
        }

        fun bye() { p.send(mapOf("t" to "bye")); ended = "bye sent"; p.conn.close() }
        fun ping() = p.send(mapOf("t" to "ping"))
    }
}

// ------------------------------------------------------------------ sharing

/**
 * The other person's phone, written from the document ("Phones: the `share`
 * session", guest side), to test a phone hosting: it scans [qr] at [address].
 */
class DocMember(val name: String) {
    val identity = SoftwareIdentity()
    val key = WindowKey(windowMs = 5_000)
    var member = ""
    var seq = 0L
    var roster: List<ByteArray>? = null
    var vault: ByteArray? = null
    var logins: List<Entry> = emptyList()
    /** The last `share_package`'s `blobs`; null: it had none. */
    var blobs: List<String>? = null
    /** What came for each id of a `blob_want`: the blob's bytes, or null for `blob_none`. */
    val answers = LinkedHashMap<String, ByteArray?>()

    /**
     * One session. Returns the answer's type ("share_package", "share_denied", "share_removed").
     * [want]: ids it asks for with `blob_want` after the package, before `share_done` (step 4).
     */
    fun scan(address: InetSocketAddress, qr: String, saves: List<ByteArray> = emptyList(), want: List<String> = emptyList()): String {
        val responder = SessionResponder(qr, identity, roster)
        val c = FrameConnection.connect(address)
        try {
            c.send(mapOf("t" to "hello", "sid" to hex(readOffer(qr).sessionId), "response" to B64.encode(responder.response())))
            val session = responder.complete(c.receive().bytes("finish"))
            fun send(m: JsonObject) = c.send(mapOf("t" to "s", "c" to B64.encode(session.seal(Json.write(m).toByteArray()))))
            send(mapOf("t" to "share_hello", "name" to name, "key" to B64.encode(key.publicKey), "member" to member,
                "mark" to (vault?.let { docMark(it) } ?: ""), "seq" to seq,
                "saves" to saves.map { B64.encode(it) }))
            while (true) {
                val f = c.receive()
                if (f.type != "s") continue
                val m = Json.parseObject(String(session.open(f.bytes("c"))))
                when (m.type) {
                    "share_denied", "share_removed" -> return m.type!!
                    "share_package" -> {
                        key.authenticate()
                        val pkg = openSharePackage(key, key.publicKey, m.bytes("package"))
                        if (member.isEmpty() || (pkg.member == member && pkg.seq.toLong() > seq)) {
                            member = pkg.member; seq = pkg.seq.toLong(); vault = pkg.vault
                            roster = pkg.roster.toSortedMap().values.toList(); logins = pkg.logins
                        }
                        blobs = (m["blobs"] as? List<*>)?.map { it as String }
                        answers.clear()
                        if (want.isNotEmpty()) send(mapOf("t" to "blob_want", "ids" to want))
                        val parts = java.io.ByteArrayOutputStream()
                        while (answers.size < want.size) {
                            val g = c.receive()
                            if (g.type != "s") continue
                            val b = Json.parseObject(String(session.open(g.bytes("c"))))
                            when (b.type) {
                                "blob_none" -> answers[b["id"] as String] = null
                                "blob" -> {
                                    parts.write(B64.decode(b["data"] as String))
                                    if (b["last"] == true) { answers[b["id"] as String] = parts.toByteArray(); parts.reset() }
                                }
                            }
                        }
                        send(mapOf("t" to "share_done"))
                        return "share_package"
                    }
                    "error" -> return "error"
                }
            }
        } finally {
            c.close()
        }
    }
}

/** The vault mark, from the document: the first 8 bytes of SHA-256(`Vault.toBytes()`) as 16 lowercase hex characters. */
fun docMark(vault: ByteArray): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(vault).copyOf(8).joinToString("") { "%02x".format(it) }

/** A save as a member makes it: `Vault.sealEntry` with the published vault. */
fun memberSave(vault: ByteArray, host: String, user: String, pw: String) = Vault.fromBytes(vault).sealEntry(login(host, user, pw))
