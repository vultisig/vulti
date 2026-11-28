// The unlocked vault on this device: entries, pending saves, and every change
// made while unlocked (APP-UI.md "Unlocked: the vault list"). Plain Kotlin.
//
// Thread-safe: every operation holds one lock, because the link thread applies
// deltas while the UI's worker saves edits.
package com.vulti.engine

import uniffi.vulti_ffi.*
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList

fun nowSeconds(): Long = System.currentTimeMillis() / 1000

fun newEntryId(): String = ByteArray(16).also { SecureRandom().nextBytes(it) }.let(::hex)

class LockedException : ProtocolException("locked")

class VaultSession(
    private val vault: Vault,
    private val log: VaultLog,
    private val unlocked: UnlockedVault,
    /** This vault's slot: where the log is saved, and its name while unlocked. */
    val slot: Slot,
    /** The device's blob store: where this vault's files are (APP-PROTOCOL.md "Files"). */
    private val blobs: BlobStore,
    private val clock: () -> Long = ::nowSeconds,
) {
    interface Listener {
        /** New list contents (after every reconcile). Called on the thread that made the change. */
        fun onContents(contents: VaultContents) {}
        /** This device's log changed (summary differs from before the operation): tell the link. */
        fun onLogChanged() {}
        /** A missing blob arrived: its file is on this device now. */
        fun onBlobStored(id: String) {}
    }

    private val lock = Any()
    val listeners = CopyOnWriteArrayList<Listener>()

    @Volatile var contents: VaultContents = VaultContents(emptyList(), emptyList(), 0u, 0u)
        private set
    @Volatile var isLocked = false
        private set
    /**
     * False until the first reconcile. The first reconcile waits for the peer's
     * initial delta, so that this device's own locked saves are judged against
     * the whole vault (otherwise a locked change to an existing login would be
     * accepted as a second entry instead of becoming a pending save).
     */
    @Volatile var ready = false
        private set

    private fun now(): ULong = clock().toULong()

    /** Run [body], reconcile, persist, notify. Returns true if the log's summary changed. */
    private fun mutate(body: () -> Unit): Boolean {
        val (changed, c) = synchronized(lock) {
            if (isLocked) throw LockedException()
            val before = log.summary()
            body()
            val c = unlocked.reconcile(vault, log, now())
            slot.saveLog(log.toBytes())
            // Files deleted on any device: their blobs go from this one.
            c.goneBlobs.forEach { blobs.delete(it) }
            contents = c
            ready = true
            !before.contentEquals(log.summary()) to c
        }
        listeners.forEach { it.onContents(c) }
        if (changed) listeners.forEach { it.onLogChanged() }
        return changed
    }

    /** Reconcile if that has not happened yet (no initial delta came, e.g. the link dropped). */
    fun ensureReady() {
        if (ready || isLocked) return
        try { mutate {} } catch (_: LockedException) {}
    }

    /** "+": new entry with quick = true by default and createdAt = now. */
    fun add(host: String, username: String, password: String, notes: String, quick: Boolean = true): Entry {
        val t = now()
        val e = Entry(newEntryId(), host, username, password, notes, quick, t, t, false)
        mutate { log.add(unlocked.sealEntry(vault, e)) }
        return e
    }

    /** Edit keeps id and createdAt. */
    fun edit(old: Entry, host: String, username: String, password: String, notes: String, quick: Boolean): Entry {
        val e = old.copy(host = host, username = username, password = password, notes = notes, quick = quick,
            updatedAt = maxOf(now(), old.updatedAt + 1u), deleted = false)
        mutate { log.add(unlocked.sealEntry(vault, e)) }
        return e
    }

    /** The deletion marker keeps `file`, so every device learns which blob to drop. */
    fun delete(old: Entry) {
        val e = old.copy(host = "", username = "", password = "", notes = "", quick = false,
            updatedAt = maxOf(now(), old.updatedAt + 1u), deleted = true)
        mutate { log.add(unlocked.sealEntry(vault, e)) }
    }

    // ------------------------------------------------------------- files

    /**
     * "+", File: the blob is in the blob store before the entry is in the log,
     * so a linked device that asks for it can have it. Throws [VultiException]
     * for a file over `maxFileSize()`.
     */
    fun addFile(label: String, name: String, mime: String, bytes: ByteArray, notes: String): Entry {
        if (isLocked) throw LockedException()
        val sealed = sealFile(bytes)
        if (!blobs.write(sealed.blobId, sealed.blob)) throw ProtocolException("blob not stored")
        val t = now()
        val file = FileRef(label.trim().ifEmpty { defaultLabel(name) }, name, mime, bytes.size.toULong(), sealed.blobId, sealed.key)
        val e = Entry(newEntryId(), "", "", "", notes, false, t, t, false, file)
        try {
            mutate { log.add(unlocked.sealEntry(vault, e)) }
        } catch (t: Throwable) {
            blobs.delete(sealed.blobId) // no entry names it: nothing would ever remove it
            throw t
        }
        return e
    }

    /** Edit of a file: the label and the notes only. The blob, name, size and key never change. */
    fun editFile(old: Entry, label: String, notes: String): Entry {
        val file = old.file ?: throw ProtocolException("not a file")
        val e = old.copy(notes = notes, file = file.copy(label = label.trim().ifEmpty { file.label }),
            updatedAt = maxOf(now(), old.updatedAt + 1u), deleted = false)
        mutate { log.add(unlocked.sealEntry(vault, e)) }
        return e
    }

    /** True when the entry's blob is on this device ("On this device"). */
    fun hasFile(e: Entry): Boolean = e.file?.let { blobs.has(it.blob) } == true

    /** The decrypted file, or null when its blob is not on this device yet. */
    fun readFile(e: Entry): ByteArray? {
        if (isLocked) throw LockedException()
        val file = e.file ?: return null
        return openFile(file, blobs.read(file.blob) ?: return null)
    }

    /** Blob ids of live entries whose blob is not on this device: what to ask a linked device for. */
    fun missingBlobs(): List<String> = contents.blobs.filter { !blobs.has(it) }

    /** Blob ids of live entries that are on this device (the detail's "On this device"). */
    fun heldBlobs(): Set<String> = contents.blobs.filter { blobs.has(it) }.toSet()

    /** The blob to send to a linked device that asked for [id], or null: not held. */
    fun blobFor(id: String): ByteArray? = blobs.read(id)

    /**
     * A blob received over the link. Kept only if a live entry still names it
     * and it is that blob (`fileBlobId`). Returns true when it was stored.
     */
    fun storeBlob(id: String, blob: ByteArray): Boolean {
        val stored = synchronized(lock) {
            !isLocked && id in contents.blobs && blobs.write(id, blob)
        }
        if (stored) listeners.forEach { it.onBlobStored(id) }
        return stored
    }

    fun resolve(pending: PendingSave, resolution: SaveResolution) {
        mutate { unlocked.resolve(vault, log, pending.record, resolution, now()) }
    }

    fun entry(id: String): Entry? = contents.entries.firstOrNull { it.id == id }

    // ------------------------------------------------------------- sync

    fun summary(): ByteArray = synchronized(lock) { log.summary() }

    fun deltaFor(theirSummary: ByteArray): ByteArray = synchronized(lock) { log.deltaFor(theirSummary) }

    /**
     * A peer's delta: apply, reconcile, save, refresh. Returns true when the
     * reconcile itself changed the log (so `changed` must be sent); records
     * that only arrived from the peer do not count.
     */
    fun applyDelta(delta: ByteArray): Boolean {
        val (changed, c) = synchronized(lock) {
            if (isLocked) throw LockedException()
            log.apply(vault, delta)
            val before = log.summary()
            val c = unlocked.reconcile(vault, log, now())
            slot.saveLog(log.toBytes())
            // Files deleted on any device: their blobs go from this one.
            c.goneBlobs.forEach { blobs.delete(it) }
            contents = c
            ready = true
            !before.contentEquals(log.summary()) to c
        }
        listeners.forEach { it.onContents(c) }
        return changed
    }

    /** `Vault.toBytes()`: which vault this is (compared with the main vault's). */
    val vaultBytes: ByteArray get() = slot.state!!.vault

    /** Forget the vault key and the slot. */
    fun lock() {
        synchronized(lock) {
            if (isLocked) return
            isLocked = true
            unlocked.destroy()
            slot.close()
            contents = VaultContents(emptyList(), emptyList(), 0u, 0u)
        }
    }
}
