// The link that stays open after an unlock (APP-PROTOCOL.md "The link stays
// open"): live sync with `summary` / `delta` / `changed`, `ping` every 20 s of
// silence, lost after 50 s with nothing received, `bye` on lock. Both roles
// run the same code. Plain Kotlin.
//
// Files ("Blobs over the link"): after every reconcile (a delta, or a change
// made on this device) the blobs it leaves missing and not yet asked for on
// this link go out in `blob_want`; the other side answers each id with the
// blob in pieces (`blob`) or with `blob_none`. One piece is sent per turn of
// the loop (a SendPiece event behind whatever has already arrived), so the
// link goes on reading and answering while a blob goes out. A received blob is
// kept only if it was asked for, came without a gap, fits maxBlobSize() and
// hashes to its id; anything else is dropped and the link stays up.
//
// One thread (vulti-link) owns all protocol logic; the reader thread and the
// rest of the app only put events on its queue, so there are no races between
// sends.
package com.vulti.engine

import uniffi.vulti_ffi.deltaChanges
import uniffi.vulti_ffi.fileBlobId
import uniffi.vulti_ffi.sketchFingerprint
import uniffi.vulti_ffi.isFileBlobId
import uniffi.vulti_ffi.maxBlobSize
import uniffi.vulti_ffi.VaultContents
import java.io.ByteArrayOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

interface LinkListener {
    /** Linked or not, the peer's name, and when the last delta was applied (ms, 0 = never). */
    fun onLinkState(linked: Boolean, peerName: String, syncedAtMs: Long) {}
    /**
     * Getting many records from [peerName] (a new device's first sync):
     * [fetch] is how many have come of how many; null once all have, or
     * when the link ends part way.
     */
    fun onFetch(peerName: String, fetch: Link.Fetch?) {}
    /**
     * Records or files started or stopped going over the link, either way
     * ([Link.moving]): the screen stays on and auto-lock waits meanwhile.
     */
    fun onMoving(peerName: String, moving: Boolean) {}
    /** How the link goes changed ([Link.route]): a link over tailcat or iroh starts through a relay and may go direct, or back. */
    fun onRoute(peerName: String) {}
}

/**
 * Where a sync's time goes, for the app's log: timings and counts only,
 * never a name, a site or anything from the vault. Nothing is kept.
 */
object SyncTrace {
    @Volatile var sink: ((String) -> Unit)? = null
    fun say(what: () -> String) { val s = sink ?: return; try { s(what()) } catch (_: Exception) {} }
}

class Link internal constructor(
    private val channel: Channel,
    /** The queue the channel's reader thread already feeds. */
    private val events: LinkedBlockingQueue<Any>,
    val peerName: String,
    private val vault: VaultSession,
    private val pingMs: Long = 20_000,
    private val deadMs: Long = 50_000,
    /** Runs once when the link ends (host: stop listening and advertising). */
    private val onEnd: () -> Unit = {},
    /** The other device's id in the vault's roster (0: not known). */
    val peerId: Int = 0,
    /** Inner messages already read off [channel] before the link took it over (automatic sync), handled first. */
    private val pending: List<JsonObject> = emptyList(),
) {
    /** This device's side when the other adds a co-signer; null in the decoy vault, and for a vault that is not the main one. */
    private val cosignHelp by lazy { vault.cosignHelp(peerId) }
    private object LocalChanged
    private object Bye
    /** The co-signers changed: tell the other side. */
    private object TellCosigners
    private object Tick
    /** There is a blob piece (or a `blob_none`) to send. */
    private object SendPiece
    /** A reconcile happened (on any thread): ask for the blobs it left missing. */
    private object AskMissing

    // ---- blobs; all of it is touched by the link thread only ----
    /** Ids asked for on this link, ever: each at most once. */
    private val asked = HashSet<String>()
    /** Asked for and not answered yet (no last piece, no `blob_none`, not dropped). */
    private val awaiting = HashSet<String>()
    /** The blob being received. */
    private var inId: String? = null
    private var inSeq = 0L
    private var inBytes = ByteArrayOutputStream()
    /** Ids the other side asked for, in the order asked. */
    private val toAnswer = ArrayDeque<String>()
    /** The blob being sent. */
    private var outId: String? = null
    private var outBytes = ByteArray(0)
    private var outOffset = 0
    private var outSeq = 0L
    private var pieceQueued = false

    val listeners = java.util.concurrent.CopyOnWriteArrayList<LinkListener>()

    @Volatile var linked = true
        private set
    @Volatile var syncedAtMs = 0L
        private set
    /** Getting many records from the other side: how many have come of how many; null when caught up. */
    @Volatile var fetch: Fetch? = null
        private set

    /** When a delta, a blob piece or a `blob_want` last went or came (ms). */
    @Volatile private var movedAtMs = 0L
    /** [moving] as listeners were last told; link thread only. */
    private var toldMoving = false

    /**
     * Data is going over the link in either direction: a first sync still
     * counting, a blob part way out or in, more blobs to answer, or a delta
     * or piece within the last [QUIET_MS]. An open link that only pings is not.
     */
    val moving: Boolean
        get() = linked && (fetch != null || outId != null || inId != null || toAnswer.isNotEmpty() ||
            System.currentTimeMillis() - movedAtMs < QUIET_MS)

    private fun noteMoving() {
        val now = moving
        if (now != toldMoving) { toldMoving = now; listeners.forEach { it.onMoving(peerName, now) } }
    }
    /** Why the link ended, for logs and tests. */
    @Volatile var endReason: String? = null
        private set

    private val vaultListener = object : VaultSession.Listener {
        override fun onLogChanged() { if (linked) events.put(LocalChanged) }
        override fun onContents(contents: VaultContents) { if (linked) events.put(AskMissing) }
        override fun onCosigners() { if (linked) events.put(TellCosigners) }
    }

    private var lastReceived = System.currentTimeMillis()

    private val startedAt = System.currentTimeMillis()

    fun start() {
        SyncTrace.say { "link up: device $peerId by $way" }
        vault.listeners.add(vaultListener)
        thread(name = "vulti-link", isDaemon = true) { loop() }
        thread(name = "vulti-link-tick", isDaemon = true) {
            while (linked) {
                try { Thread.sleep(minOf(1000L, pingMs / 4).coerceAtLeast(10)) } catch (_: InterruptedException) { break }
                events.put(Tick)
            }
        }
    }

    /** Lock / app closed: send `bye` and close. The other side stays unlocked. */
    fun bye() { if (linked) events.put(Bye) }

    /**
     * Another device's piece of a one-time code, after its Get (SPEC.md 6.23),
     * with a reply on this link (its `code_piece_ack`); set by automatic sync.
     */
    @Volatile var onCodePiece: ((JsonObject, (JsonObject) -> Unit) -> Unit)? = null
    /** `code_piece_code`: the code (or Deny) for a piece this device sent with `back`. */
    @Volatile var onCodeBack: ((JsonObject) -> Unit)? = null
    /** `code_piece_ack`: the other device got a piece this one sent. */
    @Volatile var onCodeAck: ((JsonObject) -> Unit)? = null
    /** `code_ask_done`: the other device answered a member's ask for a code (SPEC.md 6.30). */
    @Volatile var onAskDone: ((JsonObject) -> Unit)? = null
    /** `code_ask_fwd`: a member's ask the other device took, passed on so this one shows it too. */
    @Volatile var onAskFwd: ((JsonObject) -> Unit)? = null
    /** `scan_ask` / `scan_ask_end`: the other device shows a code for this one to scan, or no longer. */
    @Volatile var onScan: ((JsonObject) -> Unit)? = null
    /** `login_ask_done` / `login_end`: Ask first, between the vault's own devices (SPEC.md 6.33). */
    @Volatile var onLogin: ((JsonObject) -> Unit)? = null

    private class CodePieceOut(val m: Map<String, Any?>)

    /** Adding a co-signer from here ([CosignPhone.linked]): who takes the other device's answers, by run. */
    private val cosignRuns = java.util.concurrent.ConcurrentHashMap<String, (JsonObject) -> Unit>()
    internal fun onCosign(run: String, take: ((JsonObject) -> Unit)?) { if (take == null) cosignRuns.remove(run) else cosignRuns[run] = take }
    internal fun sendCosign(m: Map<String, Any?>) { if (linked) events.put(CodePieceOut(m)) }

    /** This device's piece of a code, to the linked device (SPEC.md 6.23). */
    fun sendCodePiece(m: Map<String, Any?>) { if (linked) events.put(CodePieceOut(m)) }

    /** Which transport carries the link, for the log: "Wi-Fi", "tailcat" or "iroh". */
    val way: String get() = channel.conn.wayName
    /** How the link goes, for the status line: "local", "direct" or "relay". */
    val route: String get() = channel.conn.routeName
    private var toldRoute: String? = null
    private var toldDirect: Boolean? = null

    /** Getting the vault from the other side: [have] of [total] changes to its log (records, and the retirements that come before them). */
    data class Fetch(val have: Int, val total: Int)

    // ---- the first sync's progress; link thread only ----
    /** What the other side's summary listed (records and retirements) that this log lacked. */
    private var expected: Set<String> = emptySet()
    private var expectedTotal = 0

    /**
     * The other side's summary: when it holds many records this log lacks, the
     * progress starts at 0. What it counts is every change to come, retirements
     * too: they come first, each with its signed batch, so a vault long in use
     * sends many parts of them before its first record.
     */
    private fun noteIncoming(summary: ByteArray) {
        val records = recordIds(summary)
        if (vault.lacking(records) < FETCH_SHOWN) return
        val ids = records + retiredIds(summary)
        val total = vault.lacking(ids)
        expected = ids; expectedTotal = total
        fetch = Fetch(0, total)
        listeners.forEach { it.onFetch(peerName, fetch) }
    }

    /** The log changed: how many of the expected changes are here now; null (and nothing more to count) once all are. */
    private fun fetchProgress() {
        if (expectedTotal == 0) return
        val lacking = vault.lacking(expected)
        val f = if (lacking == 0) null else Fetch(maxOf(0, expectedTotal - lacking), expectedTotal)
        if (lacking == 0) { expected = emptySet(); expectedTotal = 0 }
        if (f == fetch) return
        fetch = f
        listeners.forEach { it.onFetch(peerName, f) }
    }

    private fun notifyState() = listeners.forEach { it.onLinkState(linked, peerName, syncedAtMs) }

    // ---- sketches (APP-PROTOCOL.md "Sketches"); link thread only ----
    /** The other side reads sketches: it is sent one in place of a summary. */
    private val sketches: Boolean get() = channel.conn.peerSketches
    /** This side's fingerprint as last told (in a sketch or an `fp`). */
    private var toldFp: ByteArray? = null
    /** The other side's, as it last told it. */
    private var theirFp: ByteArray? = null
    /** The two fingerprints a fresh sketch was last sent for: one sketch for each pair, so two devices never ping-pong. */
    private var resketchedFor: String? = null
    /** An answer to a sketch said how many changes it brings: counted as its parts come. */
    private var countTotal = 0
    private var countHave = 0

    private fun sendSketch() {
        val s = vault.sketch()
        toldFp = try { sketchFingerprint(s) } catch (_: Exception) { null }
        send(mapOf("t" to "sketch", "sketch" to s))
    }

    /** What this side has, as the other side reads it: a sketch, or a summary to a device from before. */
    private fun sendHoldings() {
        if (sketches) sendSketch() else send(mapOf("t" to "summary", "summary" to vault.summary()))
    }

    /**
     * Quiet, and all taken in: tell the other side this side's fingerprint
     * when it changed; when the two still differ, a sketch under a new salt
     * finds what the last one hid (once for each pair of fingerprints).
     */
    private fun checkFingerprints() {
        if (!sketches) return
        val mine = try { vault.fingerprint() } catch (_: Exception) { return }
        if (toldFp?.contentEquals(mine) != true) {
            toldFp = mine
            send(mapOf("t" to "fp", "fp" to mine))
        }
        val theirs = theirFp ?: return
        if (theirs.contentEquals(mine) || System.currentTimeMillis() - movedAtMs < 1_000) return
        val pair = B64.encode(mine) + B64.encode(theirs)
        if (pair == resketchedFor) return
        resketchedFor = pair
        SyncTrace.say { "link: fingerprints differ when quiet: a fresh sketch" }
        sendSketch()
    }

    /** A part of an answer to this side's sketch came: the progress, when the answer said how much is coming. */
    private fun countPart(m: JsonObject, delta: ByteArray) {
        // The answer's first part says how many are coming: none yet, then this part's.
        (m["n"] as? Number)?.toInt()?.let { n ->
            if (n >= FETCH_SHOWN) {
                countTotal = n; countHave = 0
                fetch = Fetch(0, n)
                listeners.forEach { it.onFetch(peerName, fetch) }
            }
        }
        if (countTotal == 0) return
        countHave += deltaChanges(delta).toInt()
        val f = if (countHave >= countTotal) null else Fetch(countHave, countTotal)
        if (f == null) { countTotal = 0; countHave = 0 }
        if (f == fetch) return
        fetch = f
        listeners.forEach { it.onFetch(peerName, f) }
    }

    /** Deltas taken and not yet reconciled: set on the link thread, cleared there or in [end]. */
    @Volatile private var unsettled = false

    /** The parts that came are in the log: reconcile and save once for the lot. */
    private fun settle() {
        if (!unsettled) return
        unsettled = false
        val t0 = System.currentTimeMillis()
        val reconcileChanged = vault.settle()
        SyncTrace.say { "link: settled in ${System.currentTimeMillis() - t0} ms" }
        notifyState()
        if (reconcileChanged) pushChanges()
        askForMissing()
    }

    private fun send(m: JsonObject) {
        if (m.type in DATA) movedAtMs = System.currentTimeMillis()
        channel.send(m)
    }

    private fun loop() {
        try {
            // Step 6: initial sync, both directions at once.
            sendHoldings()
            vault.cosignNews()?.let { send(it) }
            lastReceived = System.currentTimeMillis()
            if (linked) {
                Connections.learn(channel.session.peerIdentity(), peerName, vault.home)
                Connections.set(this, peerName, route, vault.home)
            }
            pending.forEach { handle(it) }
            settle()
            while (linked) {
                val ev = events.poll(1, TimeUnit.SECONDS)
                when (ev) {
                    is Channel.Frame -> {
                        lastReceived = System.currentTimeMillis()
                        channel.unwrap(ev.frame)?.let { handle(it) }
                    }
                    is Channel.Closed -> { end(if (isEof(ev.error)) "closed" else "error: ${ev.error.message}"); return }
                    // Records that came another way (a locked device's `records`) count too.
                    LocalChanged -> { fetchProgress(); pushChanges() }
                    SendPiece -> { pieceQueued = false; sendPiece() }
                    AskMissing -> askForMissing()
                    is CodePieceOut -> send(ev.m)
                    TellCosigners -> vault.cosignNews()?.let { send(it) }
                    Bye -> {
                        try { send(mapOf("t" to "bye")) } catch (_: Exception) {}
                        end("bye sent"); return
                    }
                    else -> {} // Tick or timeout: fall through to the timers
                }
                if (!linked) return
                // Nothing else waiting: the deltas taken so far are reconciled now.
                if (unsettled && events.isEmpty()) settle()
                if (!unsettled && events.isEmpty()) checkFingerprints()
                noteMoving()
                Connections.set(this, peerName, route, vault.home) // the Inbox's row follows; nothing is told unless it changed
                route.let { r -> if (r != toldRoute) { val first = toldRoute == null; toldRoute = r; if (!first) listeners.forEach { it.onRoute(peerName) } } }
                val now = System.currentTimeMillis()
                // By arrival, not handling: frames queued behind a long reconcile are not silence.
                if (now - maxOf(lastReceived, channel.lastReceived) >= deadMs) { end("timeout"); return }
                // The side that knows how the link goes says so at once when it changes: a `ping` carries it.
                val d = if (channel.conn.tellsRoute) channel.conn.direct else null
                val turned = d != null && d != toldDirect
                if (turned) toldDirect = d
                if (turned || now - channel.lastSent >= pingMs) send(mapOf("t" to "ping"))
            }
        } catch (e: RemoteError) {
            end("peer error: ${e.reason}")
        } catch (e: Throwable) {
            if (e !is LockedException) {
                try { send(mapOf("t" to "error", "reason" to (e.message ?: "error"))) } catch (_: Exception) {}
            }
            end("error: ${e.message ?: e::class.java.simpleName}")
        }
    }

    /**
     * This device's log changed: what the other side lacks goes to it as a
     * delta at once. Before the other side has said what it holds there is
     * nothing to send: it says so first thing on every link, and the answer
     * has this change too. (Asked for again with `changed`, it would say it
     * twice and get everything twice.)
     */
    private fun pushChanges() {
        val parts = vault.pushParts(this) ?: return
        parts.forEach { send(mapOf("t" to "delta", "delta" to it)) }
        SyncTrace.say { "link: sent ${parts.size} delta(s), ${parts.sumOf { it.size }} bytes" }
    }

    private fun handle(m: JsonObject) {
        if (m.type in DATA) movedAtMs = System.currentTimeMillis()
        when (m.type) {
            // A big vault's delta does not fit one frame: in parts, each a delta of its own.
            "summary" -> {
                val theirs = m.bytes("summary")
                val t0 = System.currentTimeMillis()
                noteIncoming(theirs)
                val out = vault.answerSummary(theirs, this)
                out.forEach { send(mapOf("t" to "delta", "delta" to it)) }
                SyncTrace.say { "link: summary in (${theirs.size} bytes), answered with ${out.size} delta(s), ${out.sumOf { it.size }} bytes, in ${System.currentTimeMillis() - t0} ms" }
            }
            "sketch" -> {
                val theirs = m.bytes("sketch")
                val t0 = System.currentTimeMillis()
                theirFp = try { sketchFingerprint(theirs) } catch (e: Exception) { throw ProtocolException("bad sketch") }
                val out = vault.answerSketch(theirs, this)
                val n = out.sumOf { deltaChanges(it).toInt() }
                out.forEachIndexed { i, part ->
                    send(if (i == 0) mapOf("t" to "delta", "delta" to part, "n" to n) else mapOf("t" to "delta", "delta" to part))
                }
                val mine = vault.fingerprint()
                toldFp = mine
                send(mapOf("t" to "fp", "fp" to mine))
                SyncTrace.say { "link: sketch in (${theirs.size} bytes), answered with ${out.size} delta(s), $n changes, ${out.sumOf { it.size }} bytes, in ${System.currentTimeMillis() - t0} ms" }
            }
            "fp" -> theirFp = m.bytes("fp")
            "delta" -> {
                // Into the log at once (kept if the link drops); reconciled when the run of parts stops.
                val bytes = m.bytes("delta")
                val t0 = System.currentTimeMillis()
                vault.takeDelta(bytes, this)
                countPart(m, bytes)
                unsettled = true
                SyncTrace.say { "link: delta in (${bytes.size} bytes), taken in ${System.currentTimeMillis() - t0} ms, ${events.size} waiting" }
                syncedAtMs = System.currentTimeMillis()
                fetchProgress()
            }
            "blob_want" -> {
                (m["ids"] as? List<*>).orEmpty().filterIsInstance<String>().forEach { toAnswer.addLast(it) }
                queuePiece()
            }
            "blob" -> receivePiece(m)
            "blob_none" -> (m["id"] as? String)?.let { dropIncoming(it) }
            "changed" -> sendHoldings()
            "bye" -> end("bye received")
            "cosigners" -> vault.hearCosigners(m)
            "cosign_ready", "cosign_part", "cosign_none" -> (m["run"] as? String)?.let { cosignRuns[it] }?.invoke(m)
            in CosignLinkHelp.MESSAGES -> cosignHelp?.answer(m)?.let { send(it) }
            "code_piece" -> onCodePiece?.invoke(m) { send(it) }
            "code_piece_ack" -> onCodeAck?.invoke(m)
            "code_piece_code" -> onCodeBack?.invoke(m)
            "code_ask_done" -> onAskDone?.invoke(m)
            "code_ask_fwd" -> onAskFwd?.invoke(m)
            "scan_ask", "scan_ask_end" -> onScan?.invoke(m)
            "login_ask_done", "login_end" -> onLogin?.invoke(m)
            else -> {} // ping and unknown t: nothing to do
        }
    }

    // ------------------------------------------------------------- blobs

    /** `blob_want` for the missing blobs not yet asked for on this link, at most 64 ids a message. */
    private fun askForMissing() {
        val ids = vault.missingBlobs().filter { asked.add(it) }
        awaiting.addAll(ids)
        ids.chunked(MAX_WANT).forEach { send(mapOf("t" to "blob_want", "ids" to it)) }
    }

    private fun queuePiece() {
        if (!pieceQueued && (outId != null || toAnswer.isNotEmpty())) { pieceQueued = true; events.put(SendPiece) }
    }

    /** One piece of the blob going out, or the start of the next answer. Never two blobs mixed. */
    private fun sendPiece() {
        if (outId == null) {
            val id = toAnswer.removeFirstOrNull() ?: return
            val blob = if (isFileBlobId(id)) vault.blobFor(id) else null
            if (blob == null || blob.isEmpty()) {
                send(mapOf("t" to "blob_none", "id" to id))
                queuePiece()
                return
            }
            outId = id; outBytes = blob; outOffset = 0; outSeq = 0
        }
        val end = minOf(outOffset + PIECE, outBytes.size)
        val last = end == outBytes.size
        send(mapOf("t" to "blob", "id" to outId, "seq" to outSeq, "last" to last,
            "data" to outBytes.copyOfRange(outOffset, end)))
        outOffset = end
        outSeq++
        if (last) { outId = null; outBytes = ByteArray(0) }
        queuePiece()
    }

    /** Stop expecting [id]: what was received of it is thrown away and later pieces are ignored. */
    private fun dropIncoming(id: String) {
        awaiting.remove(id)
        if (inId == id) { inId = null; inBytes = ByteArrayOutputStream() }
    }

    /**
     * A blob is kept only if it was asked for on this link, its pieces came
     * with seq 0, 1, 2, ... without a gap, the total is at most `maxBlobSize()`
     * and its hash is its id. Anything else is dropped; the link stays up.
     */
    private fun receivePiece(m: JsonObject) {
        val id = m["id"] as? String ?: return
        if (id !in awaiting) return // not asked for, already answered, or dropped
        val seq = (m["seq"] as? Number)?.takeIf { it !is Double }?.toLong()
        val data = m["data"] as? ByteArray ?: try { (m["data"] as? String)?.let { B64.decode(it) } } catch (_: ProtocolException) { null }
        if (seq == null || data == null) return dropIncoming(id)
        if (inId != id) {
            // Another blob started before this one's last piece: the unfinished one is lost.
            inId?.let { dropIncoming(it) }
            if (seq != 0L) return dropIncoming(id)
            inId = id; inSeq = 0; inBytes = ByteArrayOutputStream()
        }
        if (seq != inSeq || (inBytes.size() + data.size).toULong() > maxBlobSize()) return dropIncoming(id)
        inBytes.write(data)
        inSeq++
        if (m["last"] == true) {
            val blob = inBytes.toByteArray()
            dropIncoming(id)
            // storeBlob checks the hash again; listeners (the list) are told when it is kept.
            if (fileBlobId(blob) == id) vault.storeBlob(id, blob)
        }
    }

    companion object {
        /** Largest piece of a blob in one `blob` message, in bytes. */
        const val PIECE = 262_144
        /** Messages that carry the vault's data: what [moving] counts. */
        private val DATA = setOf("delta", "blob", "blob_want", "blob_none")
        /** Nothing has gone or come for this long: the sync has gone quiet. */
        const val QUIET_MS = 5_000L
        /** Most ids in one `blob_want`. */
        const val MAX_WANT = 64
        /** Fewer records than this to come: no progress is shown (an ordinary sync is over before it would be read). */
        const val FETCH_SHOWN = 50

        /** The record ids a summary lists (its `records`). */
        fun recordIds(summary: ByteArray): Set<String> =
            ((Json.parse(String(summary, Charsets.UTF_8)) as? Map<*, *>)?.get("records") as? List<*>).orEmpty()
                .filterIsInstance<String>().toHashSet()

        /** The ids a summary lists as retired (its `retired`). */
        fun retiredIds(summary: ByteArray): Set<String> =
            ((Json.parse(String(summary, Charsets.UTF_8)) as? Map<*, *>)?.get("retired") as? List<*>).orEmpty()
                .filterIsInstance<String>().toHashSet()
    }

    @Synchronized
    private fun end(reason: String) {
        if (!linked) return
        linked = false
        Connections.remove(this)
        endReason = reason
        SyncTrace.say { "link down: device $peerId after ${(System.currentTimeMillis() - startedAt) / 1000} s: ${reason.take(60)}" }
        vault.listeners.remove(vaultListener)
        vault.endPush(this)
        // Partly received blobs are thrown away; they are asked for again on the next link.
        inId = null; inBytes = ByteArrayOutputStream(); outId = null; outBytes = ByteArray(0)
        channel.close()
        // What came before the link dropped is reconciled and saved.
        if (unsettled) { unsettled = false; try { vault.settle() } catch (_: Exception) {} }
        try { vault.ensureReady() } catch (_: Exception) {}
        try { onEnd() } catch (_: Exception) {}
        // Cut off part way: what came stays; the rest comes at the next link.
        if (expectedTotal > 0 || countTotal > 0) {
            expected = emptySet(); expectedTotal = 0; countTotal = 0; countHave = 0
            fetch = null; listeners.forEach { it.onFetch(peerName, null) }
        }
        if (toldMoving) { toldMoving = false; listeners.forEach { it.onMoving(peerName, false) } }
        notifyState()
    }
}

/** Getting the vault's records from [from], a linked device: [have] of [total] ("340 of 1,234 records"). */
data class Fetching(val have: Int, val total: Int, val from: String) {
    val line: String get() = trn(total, "{1} of {0} changes", "%,d".format(have))
}
