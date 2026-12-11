package com.vulti.engine

import uniffi.vulti_ffi.ChunkSealer
import uniffi.vulti_ffi.DeviceKeyProvider
import uniffi.vulti_ffi.DropTicket
import uniffi.vulti_ffi.FileRef
import uniffi.vulti_ffi.checkChunkList
import uniffi.vulti_ffi.checkFileChunk
import uniffi.vulti_ffi.fileChunkCount
import uniffi.vulti_ffi.fileChunkSize
import uniffi.vulti_ffi.isFileBlobId
import uniffi.vulti_ffi.maxChunkedFileSize
import uniffi.vulti_ffi.openDropTicket
import uniffi.vulti_ffi.openFileChunk
import uniffi.vulti_ffi.sealDropTicket
import uniffi.vulti_ffi.sealedChunkOffset
import uniffi.vulti_ffi.sealedChunkSize
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CopyOnWriteArrayList

// Drops (docs/APP-PROTOCOL.md "Drops"): a file handed to the vault's other
// devices, outside the vault. Sealed in chunks under a key only the tickets
// carry; the first device to hold every chunk keeps it, and the others
// delete it.
//
//   drops/<id>.json          {"v":1,"size","at","mine","tickets":{"<key id>":"<b64>"},"have","with"?}
//   drops/gone.json          {"v":1,"gone":[{"id","at","with"?},...]}   oldest first
//   drops/blobs/<id>         the sealed chunks, one after another
//   drops/blobs/<id>.list    the chunk list
//   drops/blobs/<id>.part    the chunks taken so far, each at its place
//   drops/blobs/<id>.held    one byte a chunk: 1 when it is in .part

data class DropFile(
    val id: String,
    val size: Long,
    /** Unix seconds when it was dropped, by the dropping device's clock. */
    val at: Long,
    /** This device dropped it. */
    val mine: Boolean,
    /** Key id to the base64 ticket sealed to that key. */
    val tickets: Map<String, String>,
    /** Every chunk is here. */
    val have: Boolean,
    /** "" between the vault's own devices; on an owner device, a member's id. */
    val with: String = "",
)

class DropStore(private val dir: File) {
    enum class Stored { REFUSED, KEPT, COMPLETE }

    private val blobs = File(dir, "blobs")
    private fun meta(id: String) = File(dir, "$id.json")
    private fun blob(id: String, ext: String = "") = File(blobs, if (ext.isEmpty()) id else "$id.$ext")
    private val goneFile = File(dir, "gone.json")

    // This store is the only writer of its folder, so what it read or wrote
    // last is what is there: a chunk costs no re-reading of the drop's files.
    private val metas = HashMap<String, DropFile>()
    private var lastList: Pair<String, ByteArray>? = null
    private val parts = HashMap<String, Part>()

    /** A drop being taken: its open file and which chunks are in it. */
    private class Part(val d: DropFile, val list: ByteArray, val held: BooleanArray, val file: RandomAccessFile) {
        var count = held.count { it }
        var unsaved = 0
        var savedAt = System.currentTimeMillis()
        fun close() { try { file.close() } catch (_: Exception) {} }
    }

    private fun write(f: File, bytes: ByteArray) {
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeBytes(bytes)
        Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun long(v: Any?): Long? = (v as? Number)?.takeIf { it !is Double }?.toLong()?.takeIf { it >= 0 }

    // ---- the drops kept ----

    fun get(id: String): DropFile? = synchronized(LOCK) {
        if (!isFileBlobId(id)) return null
        metas[id]?.let { return it }
        val j = try { Json.parseObject(meta(id).readText()) } catch (_: Exception) { return null }
        val size = long(j["size"]) ?: return null
        val tickets = (j["tickets"] as? Map<*, *>).orEmpty().mapNotNull { (k, v) -> if (k is String && v is String) k to v else null }.toMap()
        DropFile(id, size, long(j["at"]) ?: 0, j["mine"] == true, tickets, j["have"] == true, j["with"] as? String ?: "")
            .also { metas[id] = it }
    }

    /** Every drop kept, oldest first. */
    fun all(): List<DropFile> = dir.list().orEmpty().filter { it.endsWith(".json") }.map { it.dropLast(5) }
        .mapNotNull { get(it) }.sortedWith(compareBy({ it.at }, { it.id }))

    private fun put(d: DropFile) {
        val j = linkedMapOf<String, Any?>("v" to 1, "size" to d.size, "at" to d.at, "mine" to d.mine, "tickets" to d.tickets, "have" to d.have)
        if (d.with.isNotEmpty()) j["with"] = d.with
        write(meta(d.id), Json.write(j).toByteArray())
        metas[d.id] = d
    }

    /** Deletes everything of a drop. */
    fun remove(id: String) = synchronized(LOCK) {
        if (!isFileBlobId(id)) return@synchronized
        metas.remove(id)
        parts.remove(id)?.close()
        if (lastList?.first == id) lastList = null
        listOf(meta(id), blob(id), blob(id, "list"), blob(id, "part"), blob(id, "held")).forEach { it.delete() }
    }

    // ---- the gone list ----

    private class Gone(val id: String, val at: Long, val with: String)

    private fun goneEntries(): List<Gone> {
        val j = try { Json.parseObject(goneFile.readText()) } catch (_: Exception) { return emptyList() }
        return (j["gone"] as? List<*>).orEmpty().mapNotNull { e ->
            val o = e as? Map<*, *> ?: return@mapNotNull null
            val id = (o["id"] as? String)?.takeIf { isFileBlobId(it) } ?: return@mapNotNull null
            Gone(id, long(o["at"]) ?: 0, o["with"] as? String ?: "")
        }
    }

    /** The ids gone, of every drop (null) or of those between this device and [with]. */
    fun gone(with: String? = null): List<String> = synchronized(LOCK) {
        goneEntries().filter { with == null || it.with == with }.map { it.id }
    }

    /**
     * A drop is finished: it goes on the gone list, and everything of it is
     * deleted unless this device is the one that took it. [with]: who says
     * so; then only a drop between this device and them goes. True when
     * anything changed.
     */
    fun finished(ids: List<String>, with: String? = null, now: Long = nowSec()): Boolean = synchronized(LOCK) {
        var list = goneEntries().filter { it.at + GONE_KEPT > now }
        var changed = false
        for (id in ids) {
            if (!isFileBlobId(id)) continue
            val d = get(id)
            if (with != null && d != null && d.with != with) continue
            if (list.none { it.id == id }) { list = list + Gone(id, now, d?.with ?: with ?: ""); changed = true }
            if (d != null && (d.mine || !d.have)) { remove(id); changed = true }
        }
        if (!changed) return false
        if (list.size > GONE_LIMIT) list = list.takeLast(GONE_LIMIT)
        try {
            write(goneFile, Json.write(mapOf("v" to 1, "gone" to list.map { e ->
                if (e.with.isEmpty()) mapOf("id" to e.id, "at" to e.at) else mapOf("id" to e.id, "at" to e.at, "with" to e.with)
            })).toByteArray())
        } catch (_: Exception) {}
        true
    }

    /** Deletes every drop between this device and [with] (a member removed); all of them for null. */
    fun removeAll(with: String? = null) {
        all().filter { with == null || it.with == with }.forEach { remove(it.id) }
        if (with == null) goneFile.delete()
    }

    /** Deletes this device's own drops that nobody took in time. */
    fun expire(now: Long = nowSec()): Boolean {
        val old = all().filter { it.mine && it.at + UNTAKEN_KEPT <= now }.map { it.id }
        return old.isNotEmpty() && finished(old, now = now)
    }

    // ---- dropping ----

    /**
     * Seals what [read] gives (up to `fileChunkSize()` bytes a call, empty at
     * the end) into a drop with a ticket for each of [peers]. The file is
     * never whole in memory, and its key is not kept.
     */
    fun drop(name: String, mime: String, from: String, peers: List<ByteArray>, with: String = "",
             now: Long = nowSec(), read: () -> ByteArray): DropFile {
        if (peers.isEmpty()) throw ProtocolException("Open Vulti on your other device once first")
        blobs.mkdirs()
        val tmp = File(blobs, "drop-${System.nanoTime()}.tmp")
        try {
            val done = ChunkSealer().use { sealer ->
                tmp.outputStream().use { out ->
                    var chunk = read()
                    while (true) {
                        val next = if (chunk.size == fileChunkSize().toInt()) read() else ByteArray(0)
                        val last = next.isEmpty()
                        out.write(sealer.seal(chunk, last))
                        if (last) break
                        chunk = next
                    }
                }
                sealer.finish()
            }
            val file = FileRef(label = "", name = name, mime = mime, size = done.size, blob = done.blobId, key = done.key,
                folder = "", chunk = fileChunkSize())
            val tickets = LinkedHashMap<String, String>()
            for (k in peers.take(TICKET_LIMIT)) {
                tickets[Vaults.keyId(k)] = B64.encode(sealDropTicket(k, DropTicket(file, from, now.toULong())))
            }
            val d = DropFile(done.blobId, done.size.toLong(), now, true, tickets, true, with)
            synchronized(LOCK) {
                write(blob(d.id, "list"), done.list)
                Files.move(tmp.toPath(), blob(d.id).toPath(), StandardCopyOption.REPLACE_EXISTING)
                put(d)
            }
            return d
        } finally {
            tmp.delete()
        }
    }

    /** Drops what a stream gives. */
    fun drop(input: InputStream, name: String, mime: String, from: String, peers: List<ByteArray>, with: String = ""): DropFile =
        drop(name, mime, from, peers, with) {
            val buf = ByteArray(fileChunkSize().toInt())
            var n = 0
            while (n < buf.size) {
                val r = input.read(buf, n, buf.size - n)
                if (r < 0) break
                n += r
            }
            if (n == buf.size) buf else buf.copyOf(n)
        }

    /** Drops bytes in memory (text, a link, the clipboard). */
    fun drop(data: ByteArray, name: String, mime: String, from: String, peers: List<ByteArray>, with: String = ""): DropFile =
        drop(data.inputStream(), name, mime, from, peers, with)

    // ---- serving ----

    fun list(id: String): ByteArray? = synchronized(LOCK) {
        if (!isFileBlobId(id)) return null
        lastList?.let { if (it.first == id) return it.second }
        try { blob(id, "list").readBytes().also { lastList = id to it } } catch (_: Exception) { null }
    }

    /** Which chunks of a drop being taken are here. */
    fun held(id: String, size: Long): BooleanArray = synchronized(LOCK) {
        parts[id]?.let { return it.held.copyOf() }
        val n = fileChunkCount(size.toULong()).toInt()
        if (get(id)?.have == true) return BooleanArray(n) { true }
        val bytes = try { blob(id, "held").readBytes() } catch (_: Exception) { ByteArray(0) }
        BooleanArray(n) { it < bytes.size && bytes[it] == 1.toByte() }
    }

    /** Writes down which chunks of the drops being taken are here, and closes their files. */
    fun flush() = synchronized(LOCK) {
        parts.values.forEach { saveHeld(it); it.close() }
        parts.clear()
    }

    private fun saveHeld(p: Part) {
        if (p.unsaved == 0) return
        try { write(blob(p.d.id, "held"), ByteArray(p.held.size) { if (p.held[it]) 1 else 0 }) } catch (_: Exception) {}
        p.unsaved = 0
        p.savedAt = System.currentTimeMillis()
    }

    /** Sealed chunk [index], from the whole drop or from what was taken so far. */
    fun sealedChunk(id: String, index: Long): ByteArray? = synchronized(LOCK) {
        val d = get(id) ?: return null
        val len = sealedChunkSize(d.size.toULong(), index.toULong()).toInt()
        if (len <= 0) return null
        val f = if (d.have) blob(id) else {
            val h = held(id, d.size)
            if (index >= h.size || !h[index.toInt()]) return null
            blob(id, "part")
        }
        try {
            RandomAccessFile(f, "r").use { r ->
                r.seek(sealedChunkOffset(index.toULong()).toLong())
                val out = ByteArray(len)
                r.readFully(out)
                out
            }
        } catch (_: Exception) { null }
    }

    // ---- taking ----

    fun keepList(list: ByteArray, id: String): Boolean = synchronized(LOCK) {
        val d = get(id) ?: return false
        if (!checkChunkList(id, d.size.toULong(), list)) return false
        try { write(blob(id, "list"), list); true } catch (_: Exception) { false }
    }

    fun keepChunk(chunk: ByteArray, index: Long, id: String): Stored = synchronized(LOCK) {
        try {
            val p = parts[id] ?: run {
                val d = get(id) ?: return Stored.REFUSED
                val list = list(id) ?: return Stored.REFUSED
                if (d.have) return Stored.REFUSED
                blobs.mkdirs()
                Part(d, list, held(id, d.size), RandomAccessFile(blob(id, "part"), "rw")).also { parts[id] = it }
            }
            if (index < 0 || index >= p.held.size) return Stored.REFUSED
            if (!checkFileChunk(p.list, p.d.size.toULong(), index.toULong(), chunk)) return Stored.REFUSED
            p.file.seek(sealedChunkOffset(index.toULong()).toLong())
            p.file.write(chunk)
            if (!p.held[index.toInt()]) { p.held[index.toInt()] = true; p.count++; p.unsaved++ }
            if (p.count < p.held.size) {
                // Which chunks are here is written now and then: one not written down is only asked for again.
                if (p.unsaved >= HELD_EVERY || System.currentTimeMillis() - p.savedAt >= 1000) saveHeld(p)
                return Stored.KEPT
            }
            parts.remove(id)
            p.close()
            Files.move(blob(id, "part").toPath(), blob(id).toPath(), StandardCopyOption.REPLACE_EXISTING)
            blob(id, "held").delete()
            put(p.d.copy(have = true))
            Stored.COMPLETE
        } catch (_: Exception) {
            parts.remove(id)?.close()
            Stored.REFUSED
        }
    }

    /** The chunks of a drop being taken that are not here yet, from [from] on, then the ones before it. */
    fun lacking(id: String, from: Long = 0): List<Long> {
        val d = get(id)?.takeIf { !it.have } ?: return emptyList()
        val have = held(id, d.size)
        val all = have.indices.filter { !have[it] }.map { it.toLong() }
        return all.filter { it >= from } + all.filter { it < from }
    }

    /** The ticket of a drop, opened with this device's quick key: one key operation, so under a user check. */
    fun ticket(id: String, key: DeviceKeyProvider, ownKey: ByteArray): DropTicket {
        val sealed = get(id)?.tickets?.get(Vaults.keyId(ownKey)) ?: throw ProtocolException("The file is not on this device")
        return openDropTicket(key, ownKey, id, B64.decode(sealed))
    }

    /** Chunk [index] of a drop's file, decrypted; null when that chunk is not here. */
    fun plain(ticket: DropTicket, index: Long): ByteArray? {
        val sealed = sealedChunk(ticket.file.blob, index) ?: return null
        return openFileChunk(ticket.file, index.toULong(), sealed)
    }

    /** How much of a drop is here, 0 to 1. */
    fun progress(id: String): Double {
        val d = get(id) ?: return 0.0
        if (d.have) return 1.0
        val h = held(id, d.size)
        return if (h.isEmpty()) 0.0 else h.count { it }.toDouble() / h.size
    }

    // ---- what the devices tell each other ----

    /** The `drops` message: the whole drops here between this device and [with], and their gone list. */
    fun told(ownKey: ByteArray, with: String = ""): JsonObject {
        val have = all().filter { it.have && it.with == with }.takeLast(TOLD_LIMIT)
            .map { mapOf("id" to it.id, "size" to it.size, "at" to it.at, "tickets" to it.tickets) }
        return mapOf("t" to "drops", "key" to B64.encode(ownKey), "have" to have, "gone" to gone(with))
    }

    /**
     * Takes in another device's `drops`: its gone ids, and the drops it has
     * that carry a ticket for this device. Returns the ids it has that this
     * device keeps, and whether anything changed here.
     */
    fun take(m: JsonObject, ownKey: ByteArray, with: String = ""): Pair<Set<String>, Boolean> {
        var changed = finished((m["gone"] as? List<*>).orEmpty().filterIsInstance<String>(), with)
        val mine = Vaults.keyId(ownKey)
        val goneNow = gone().toSet()
        val theirs = HashSet<String>()
        for (e in (m["have"] as? List<*>).orEmpty().take(TOLD_LIMIT)) {
            val o = e as? Map<*, *> ?: continue
            val id = (o["id"] as? String)?.takeIf { isFileBlobId(it) && it !in goneNow } ?: continue
            val size = long(o["size"])?.takeIf { it.toULong() <= maxChunkedFileSize() } ?: continue
            val known = get(id)
            if (known != null) {
                // One between this device and someone else is not theirs to give.
                if (known.with == with) theirs.add(id)
                continue
            }
            val ticket = ((o["tickets"] as? Map<*, *>)?.get(mine) as? String)?.takeIf { it.length <= TICKET_MAX } ?: continue
            try { B64.decode(ticket) } catch (_: Exception) { continue }
            try {
                synchronized(LOCK) { put(DropFile(id, size, long(o["at"]) ?: 0, false, mapOf(mine to ticket), false, with)) }
            } catch (_: Exception) { continue }
            theirs.add(id)
            changed = true
        }
        return theirs to changed
    }

    companion object {
        /** At most this many drops are told in one `drops` message. */
        const val TOLD_LIMIT = 32
        const val TICKET_LIMIT = 16
        const val TICKET_MAX = 2048
        const val GONE_LIMIT = 1024
        const val GONE_KEPT = 30L * 86400
        /** A drop nobody took is deleted by its device after this long. */
        const val UNTAKEN_KEPT = 7L * 86400
        /** At most this many chunks in one `chunk_want`. */
        const val WANT_COUNT = 16
        /** Chunks kept between two writings of which are here. */
        const val HELD_EVERY = 64
        private val LOCK = Any()
        fun nowSec(): Long = System.currentTimeMillis() / 1000
    }
}

/**
 * The drops of one vault on this device, and the sessions they pass on.
 * [peerKeys]: the quick keys of the devices a drop made here is for.
 */
class DropHub(val store: DropStore, private val peerKeys: () -> List<ByteArray>) {
    private val lock = Any()
    private val pipes = CopyOnWriteArrayList<DropPipe>()
    /** Drops being taken: the chunk the reader wants first. */
    private val wanted = HashMap<String, Long>()
    /** The session each is being taken from. */
    private val claims = HashMap<String, DropPipe>()
    /** Told when a drop comes, goes or completes (any thread). */
    val listeners = CopyOnWriteArrayList<() -> Unit>()

    /**
     * This device's side of drops on a session. [send] may be called from
     * the session's thread only, inside [DropPipe.handle] and
     * [DropPipe.pump]; [wake] (any thread) makes the session call `pump`.
     * [with]: on an owner device, the member the session is with.
     * [local]: the session goes over the local network, not tailcat.
     */
    fun open(send: (JsonObject) -> Unit, ownKey: ByteArray?, with: String = "", local: Boolean = true, wake: () -> Unit): DropPipe? {
        ownKey ?: return null
        store.expire()
        return DropPipe(this, store, send, ownKey, with, local, wake).also { pipes.add(it); it.poke() }
    }

    internal fun closed(pipe: DropPipe) {
        pipes.remove(pipe)
        store.flush()
        synchronized(lock) { claims.entries.removeAll { it.value === pipe } }
        pipes.forEach { it.poke() }
    }

    /** Something changed here: the Inbox, and every session, hear of it. */
    fun changed() {
        listeners.forEach { try { it() } catch (_: Exception) {} }
        pipes.forEach { it.retell() }
    }

    /** Drops a file to the vault's other devices. */
    fun drop(input: InputStream, name: String, mime: String, from: String, ownKey: ByteArray?): DropFile {
        val d = store.drop(input, name, mime, from, peerKeys().filter { ownKey == null || !it.contentEquals(ownKey) })
        changed()
        return d
    }

    fun drop(data: ByteArray, name: String, mime: String, from: String, ownKey: ByteArray?): DropFile =
        drop(data.inputStream(), name, mime, from, ownKey)

    /** Drops a file to one member's phone ([memberKey]: the key its packages are sealed to). */
    fun dropTo(member: String, memberKey: ByteArray, input: InputStream, name: String, mime: String, from: String): DropFile {
        val d = store.drop(input, name, mime, from, listOf(memberKey), member)
        changed()
        return d
    }

    /** A member was removed: the drops with them go. */
    fun forget(member: String) {
        if (member.isEmpty()) return
        store.removeAll(member)
        changed()
    }

    /** Everything goes (a member left the vault). */
    fun clear() {
        store.removeAll()
        changed()
    }

    /** A drop made now would have a device to go to. */
    fun hasPeers(ownKey: ByteArray?): Boolean = peerKeys().any { ownKey == null || !it.contentEquals(ownKey) }

    /** Deletes a drop from this device; one dropped here goes from the other devices too. */
    fun delete(id: String) {
        stopTaking(id)
        if (store.get(id)?.mine == true) store.finished(listOf(id)) else store.remove(id)
        changed()
    }

    // ---- taking ----

    /** Starts taking a drop, or aims a taking at another chunk (a seek). */
    fun take(id: String, from: Long = 0) {
        val d = store.get(id) ?: return
        if (d.have) return
        synchronized(lock) { wanted[id] = from }
        pipes.forEach { it.poke() }
    }

    fun stopTaking(id: String) = synchronized(lock) { wanted.remove(id); claims.remove(id); Unit }

    fun isTaking(id: String): Boolean = synchronized(lock) { id in wanted }

    /** A drop being taken has a session to come from right now. */
    fun isComing(id: String): Boolean = synchronized(lock) { id in claims }

    /** A drop being taken comes over tailcat, not the local network: slower. */
    fun isFar(id: String): Boolean = synchronized(lock) { claims[id]?.local == false }

    internal fun wantedNow(): List<Pair<String, Long>> = synchronized(lock) { wanted.map { it.key to it.value } }

    /**
     * One session at a time gives a drop: true when it is [pipe]. A session
     * over the local network takes a drop over from one that is not.
     */
    internal fun claim(id: String, pipe: DropPipe): Boolean = synchronized(lock) {
        val c = claims[id]
        if (c != null && (c === pipe || c.local || !pipe.local)) return c === pipe
        claims[id] = pipe
        true
    }

    internal fun release(id: String, pipe: DropPipe) {
        synchronized(lock) { if (claims[id] === pipe) claims.remove(id) }
        pipes.forEach { it.poke() }
    }

    /** Every chunk of a drop is here: the others delete it. */
    internal fun completed(id: String) {
        synchronized(lock) { wanted.remove(id); claims.remove(id) }
        val with = store.get(id)?.with ?: ""
        store.finished(listOf(id))
        pipes.filter { it.circle == with }.forEach { it.sayDone(id) }
        changed()
    }

    /**
     * Chunk [index] of a drop's file, decrypted; taken from another device
     * first when it is not here. Blocks; throws when no device that has it
     * answers within [waitMs].
     */
    fun read(ticket: DropTicket, index: Long, waitMs: Long = 30_000): ByteArray {
        val id = ticket.file.blob
        store.plain(ticket, index)?.let { return it }
        take(id, index)
        val until = System.currentTimeMillis() + waitMs
        while (System.currentTimeMillis() < until) {
            Thread.sleep(30)
            store.plain(ticket, index)?.let { return it }
            if (store.get(id) == null) break
        }
        throw ProtocolException("The file is not on this device")
    }
}

/** One session's side of drops. [handle] and [pump] are for the session's thread. */
class DropPipe internal constructor(
    private val hub: DropHub,
    private val store: DropStore,
    private val send: (JsonObject) -> Unit,
    private val ownKey: ByteArray,
    /** Whom the session is with: only the drops between this device and them pass on it. */
    val circle: String,
    /** The session goes over the local network. */
    internal val local: Boolean,
    private val wake: () -> Unit,
) {
    private companion object {
        val MOVES = setOf("chunk", "chunk_want", "chunk_list", "chunk_list_want")
    }

    private sealed class Job {
        class ListOf(val id: String) : Job()
        class Chunk(val id: String, val index: Long, val first: Boolean) : Job()
    }

    private val lock = Any()
    private var ended = false
    /** The drops the other side holds whole that this device keeps. */
    private val theirs = HashSet<String>()
    private val listAsked = HashSet<String>()
    /** Chunks asked for on this session and not yet answered. */
    private val asked = HashMap<String, MutableSet<Long>>()
    private val jobs = ArrayDeque<Job>()
    /** What the last `drops` sent said, so the same is not sent twice. */
    private var told: String? = null
    private var tellDue = true
    private val doneDue = ArrayList<String>()
    /** The other side's quick key, as its `drops` said it. */
    @Volatile var peerKey: ByteArray? = null
        private set

    /** When a list or a chunk last passed on this session, either way (at first: when it began). */
    @Volatile private var movedAtMs = System.currentTimeMillis()

    /** Milliseconds since then: a session kept open only for drops ends once this is long. */
    val idleMs: Long get() = System.currentTimeMillis() - movedAtMs

    /** A chunk or a message is waiting to go out. */
    val busy: Boolean get() = synchronized(lock) { !ended && (jobs.isNotEmpty() || tellDue || doneDue.isNotEmpty()) }

    /** The session ended. */
    fun closed() {
        synchronized(lock) { ended = true; jobs.clear(); asked.clear() }
        hub.closed(this)
    }

    internal fun retell() { synchronized(lock) { tellDue = true }; wake() }
    internal fun sayDone(id: String) { synchronized(lock) { doneDue.add(id) }; wake() }
    internal fun poke() = wake()

    private fun say(m: JsonObject) { if (!synchronized(lock) { ended }) send(m) }

    private fun gives(id: String): Boolean = store.get(id)?.let { it.have && it.with == circle } == true

    /** A drop message: handled here (true), else false. */
    fun handle(m: JsonObject): Boolean {
        if (m.type in MOVES) movedAtMs = System.currentTimeMillis()
        when (m.type) {
            "drops" -> {
                if (circle.isEmpty()) (m["key"] as? String)?.let { k -> try { peerKey = B64.decode(k) } catch (_: Exception) {} }
                val (ids, changed) = store.take(m, ownKey, circle)
                synchronized(lock) { theirs.clear(); theirs.addAll(ids) }
                if (changed) hub.changed()
            }
            "drop_done" -> (m["id"] as? String)?.let { if (store.finished(listOf(it), circle)) hub.changed() }
            "chunk_list_want" -> (m["id"] as? String)?.let { synchronized(lock) { jobs.addLast(Job.ListOf(it)) } }
            "chunk_want" -> {
                val id = m["id"] as? String
                val from = (m["from"] as? Number)?.takeIf { it !is Double }?.toLong()
                val count = (m["count"] as? Number)?.takeIf { it !is Double }?.toInt()
                if (id != null && from != null && from >= 0 && count != null && count in 1..DropStore.WANT_COUNT) {
                    synchronized(lock) { for (i in 0 until count) jobs.addLast(Job.Chunk(id, from + i, i == 0)) }
                }
            }
            "chunk_list" -> {
                val id = m["id"] as? String ?: return true
                if (!synchronized(lock) { id in listAsked }) return true
                val list = try { m.bytes("list") } catch (_: Exception) { return true }
                if (!store.keepList(list, id)) lost(id)
            }
            "chunk" -> {
                val id = m["id"] as? String ?: return true
                val index = (m["index"] as? Number)?.takeIf { it !is Double }?.toLong() ?: return true
                if (!synchronized(lock) { asked[id]?.remove(index) == true }) return true
                val data = try { m.bytes("data") } catch (_: Exception) { return true }
                if (store.keepChunk(data, index, id) == DropStore.Stored.COMPLETE) hub.completed(id)
            }
            "blob_none" -> {
                // Only for a drop asked for on this session; a blob's is the session's own.
                val id = m["id"] as? String ?: return false
                if (!synchronized(lock) { id in listAsked || asked[id] != null }) return false
                lost(id)
            }
            else -> return false
        }
        pump()
        return true
    }

    /** The other side no longer gives this drop: another session may. */
    private fun lost(id: String) {
        synchronized(lock) { listAsked.remove(id); asked.remove(id); theirs.remove(id) }
        hub.release(id, this)
    }

    /** What is due goes out: what is held here, what was finished, what is wanted, and one answer. */
    fun pump() {
        if (synchronized(lock) { ended }) return
        if (synchronized(lock) { tellDue.also { tellDue = false } }) {
            val m = store.told(ownKey, circle)
            val ids = (m["have"] as List<*>).joinToString(",") { (it as Map<*, *>)["id"] as String }
            val now = ids + "|" + (m["gone"] as List<*>).joinToString(",")
            if (synchronized(lock) { (told != now).also { told = now } }) say(m)
        }
        synchronized(lock) { doneDue.toList().also { doneDue.clear() } }.forEach { say(mapOf("t" to "drop_done", "id" to it)) }
        ask()
        val job = synchronized(lock) { jobs.removeFirstOrNull() }
        when (job) {
            is Job.ListOf -> {
                val list = if (gives(job.id)) store.list(job.id) else null
                say(if (list != null) mapOf("t" to "chunk_list", "id" to job.id, "list" to list) else mapOf("t" to "blob_none", "id" to job.id))
            }
            is Job.Chunk -> {
                val chunk = if (gives(job.id)) store.sealedChunk(job.id, job.index) else null
                if (chunk != null) say(mapOf("t" to "chunk", "id" to job.id, "index" to job.index, "data" to chunk))
                else {
                    // The rest of that `chunk_want` is not answered either.
                    synchronized(lock) { while ((jobs.firstOrNull() as? Job.Chunk)?.let { it.id == job.id && !it.first } == true) jobs.removeFirst() }
                    say(mapOf("t" to "blob_none", "id" to job.id))
                }
            }
            null -> {}
        }
        if (synchronized(lock) { jobs.isNotEmpty() }) wake()
    }

    /** Asks for what the drops being taken still lack, a few chunks ahead. */
    private fun ask() {
        for ((id, from) in hub.wantedNow()) {
            if (!synchronized(lock) { id in theirs }) continue
            val d = store.get(id) ?: continue
            if (d.have || !hub.claim(id, this)) continue
            if (store.list(id) == null) {
                if (synchronized(lock) { listAsked.add(id) }) say(mapOf("t" to "chunk_list_want", "id" to id))
                continue
            }
            val lacking = store.lacking(id, from)
            val want: Pair<Long, Int>? = synchronized(lock) {
                val out = asked.getOrPut(id) { HashSet() }
                if (out.size > DropStore.WANT_COUNT) return@synchronized null
                val free = lacking.filter { it !in out }
                val first = free.firstOrNull() ?: return@synchronized null
                var n = 1
                while (n < DropStore.WANT_COUNT && n < free.size && free[n] == first + n) n++
                for (i in 0 until n) out.add(first + i)
                first to n
            }
            if (want != null) say(mapOf("t" to "chunk_want", "id" to id, "from" to want.first, "count" to want.second))
        }
    }
}
