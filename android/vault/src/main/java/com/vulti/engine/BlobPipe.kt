package com.vulti.engine

import uniffi.vulti_ffi.fileBlobId
import uniffi.vulti_ffi.isFileBlobId
import uniffi.vulti_ffi.maxBlobSize
import java.io.ByteArrayOutputStream

/**
 * Blobs over an automatic session that is not a link (APP-PROTOCOL.md "A
 * locked device of the vault" step 2, "Two locked devices" step 4): the same
 * `blob_want` / `blob` / `blob_none` messages as on a link ("Blobs over the
 * link"), with [read] answering the other side and [keep] storing what came.
 * Touched by the session's own thread only.
 */
internal class BlobPipe(
    private val send: (JsonObject) -> Unit,
    private val read: (String) -> ByteArray?,
    private val keep: (String, ByteArray) -> Unit,
    /** Every id asked for has arrived, failed its check or been answered `blob_none` (a member's `share_done` waits for it). */
    private val settled: () -> Unit = {},
) {
    private val asked = HashSet<String>()
    private val awaiting = HashSet<String>()
    private var inId: String? = null
    private var inSeq = 0L
    private var inBytes = ByteArrayOutputStream()
    private val toAnswer = ArrayDeque<String>()
    private var outId: String? = null
    private var outBytes = ByteArray(0)
    private var outOffset = 0
    private var outSeq = 0L

    /** Ids asked for and not settled yet. */
    val waiting: Boolean get() = awaiting.isNotEmpty()
    /** Ids asked for on this session, and how many of them are settled (the bar under "Receiving files"). */
    val wanted: Int get() = asked.size
    val got: Int get() = asked.size - awaiting.size
    /** Ids the other side asked for, and how many were answered whole or with `blob_none` ("Sending files to <name>"). */
    var asks = 0; private set
    var answered = 0; private set

    /** A piece is waiting to go out: the session should call [pump] again soon. */
    val busy: Boolean get() = outId != null || toAnswer.isNotEmpty()

    /** Ask for [ids] not yet asked for in this session, at most [Link.MAX_WANT] a message. */
    fun want(ids: Collection<String>) {
        val fresh = ids.filter { isFileBlobId(it) && asked.add(it) }
        awaiting.addAll(fresh)
        fresh.chunked(Link.MAX_WANT).forEach { send(mapOf("t" to "blob_want", "ids" to it)) }
    }

    /** Handles a blob message; false for any other. */
    fun handle(m: JsonObject): Boolean {
        when (m.type) {
            "blob_want" -> (m["ids"] as? List<*>).orEmpty().filterIsInstance<String>().take(4096).forEach { toAnswer.addLast(it); asks++ }
            "blob" -> receive(m)
            "blob_none" -> (m["id"] as? String)?.let { drop(it) }
            else -> return false
        }
        return true
    }

    /** One piece of the blob going out (never two blobs mixed), or a `blob_none`. */
    fun pump() {
        if (outId == null) {
            val id = toAnswer.removeFirstOrNull() ?: return
            val blob = if (isFileBlobId(id)) try { read(id) } catch (_: Exception) { null } else null
            if (blob == null || blob.isEmpty()) { send(mapOf("t" to "blob_none", "id" to id)); answered++; return }
            outId = id; outBytes = blob; outOffset = 0; outSeq = 0
        }
        val end = minOf(outOffset + Link.PIECE, outBytes.size)
        val last = end == outBytes.size
        send(mapOf("t" to "blob", "id" to outId, "seq" to outSeq, "last" to last,
            "data" to outBytes.copyOfRange(outOffset, end)))
        outOffset = end
        outSeq++
        if (last) { outId = null; outBytes = ByteArray(0); answered++ }
    }

    private fun drop(id: String) {
        if (inId == id) { inId = null; inBytes = ByteArrayOutputStream() }
        if (awaiting.remove(id) && awaiting.isEmpty()) settled()
    }

    /** Kept only if asked for, in order without a gap, at most maxBlobSize(), and its hash is its id. */
    private fun receive(m: JsonObject) {
        val id = m["id"] as? String ?: return
        if (id !in awaiting) return
        val seq = (m["seq"] as? Number)?.takeIf { it !is Double }?.toLong()
        val data = m["data"] as? ByteArray ?: try { (m["data"] as? String)?.let { B64.decode(it) } } catch (_: ProtocolException) { null }
        if (seq == null || data == null) return drop(id)
        if (inId != id) {
            inId?.let { drop(it) }
            if (seq != 0L) return drop(id)
            inId = id; inSeq = 0; inBytes = ByteArrayOutputStream()
        }
        if (seq != inSeq || (inBytes.size() + data.size).toULong() > maxBlobSize()) return drop(id)
        inBytes.write(data)
        inSeq++
        if (m["last"] == true) {
            val blob = inBytes.toByteArray()
            inId = null; inBytes = ByteArrayOutputStream()
            if (fileBlobId(blob) == id) try { keep(id, blob) } catch (_: Exception) {}
            drop(id) // settled only once it is kept
        }
    }
}
