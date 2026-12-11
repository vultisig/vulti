// The engine's DeviceStore on Platform.dataDir, laid out as
// docs/APP-PROTOCOL.md "Vaults on a device" says (the same as Android's
// FileStore and the Mac's VaultStore):
//
//   slots/<tag>   one sealed blob per vault, and fillers that look the same
//   main.vault    the main vault's public Vault.toBytes() (absent: no main vault)
//   quick.bin     the main vault's quick store (opaque ciphertext)
//   inbox/<id>    locked saves for the main vault, until its next unlock
//   member.json   a member's membership (APP-PROTOCOL.md "Sharing"; absent: not a member)
//   member/       what was shared with this account: the owner's vault, its
//                 quick store, the last package (sealed to this device), and
//                 waiting.bin, a package from automatic sync until the next Get
//   main.roster   the main vault's roster (public keys) and the seq of the
//                 last device package a Get used (APP-PROTOCOL.md "Automatic sync")
//   device.bin    a device package from automatic sync, sealed to this
//                 device, until the next Get
//   blobs/<id>    encrypted files of every vault, by blob id
//   activity.bin  the main vault's activity box: what happened while locked,
//                 sealed to the vault (fixed size; docs/SPEC.md 6.19)
//   uses.bin      logins copied from a locked Get, sealed to the quick key, until the next unlock
//
// No file lists the vaults, and no name or tag is written anywhere else. What
// the bytes mean is decided in the engine (Store.kt, Vaults); this only moves
// them. Every write is whole or nothing (Fs.writeAtomic) and owner-only.
package com.vulti.desktop.core

import com.vulti.engine.DeviceStore
import uniffi.vulti_ffi.isFileBlobId
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.security.SecureRandom
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

class DesktopStore(val dir: Path) : DeviceStore {
    private val slots = dir.resolve("slots")
    private val mainFile = dir.resolve("main.vault")
    private val quickFile = dir.resolve("quick.bin")
    private val quickMemoFile = dir.resolve("quick-memo.bin")
    private val decoyQuickFile = dir.resolve("quick-decoy.bin")
    private val memberFile = dir.resolve("member.json")
    private val inboxDir = dir.resolve("inbox")
    private val blobsDir = dir.resolve("blobs")
    /** What was shared with this account, beside any vault of its own: the owner's vault, its quick store, the last package. */
    private val memberDir = dir.resolve("member")
    private val sharedFile = memberDir.resolve("main.vault")
    private val sharedQuickFile = memberDir.resolve("quick.bin")
    private val packageFile = memberDir.resolve("package.bin")
    private val waitingShareFile = memberDir.resolve("waiting.bin")
    private val mainRosterFile = dir.resolve("main.roster")
    private val mainLogFile = dir.resolve("main.log")
    private val inboxLogFile = dir.resolve("inbox.log")
    private val peerActivityFile = dir.resolve("activity-peers.json")
    private val devicePackageFile = dir.resolve("device.bin")
    private val inboxDoneFile = dir.resolve("inbox-done.txt")
    private val peersFile = dir.resolve("peers.json")
    private val ownerKeysFile = dir.resolve("owner-keys.json")
    private val activityFile = dir.resolve("activity.bin")
    private val usesFile = dir.resolve("uses.bin")
    private val lockedRecentFile = dir.resolve("locked-recent.bin")
    /** This computer's tailcat identity (secret keys) and last address (APP-PROTOCOL.md "Over tailcat"). */
    private val tailcatFile = dir.resolve("tailcat.json")

    init {
        Fs.ensureDir(dir)
        // Half-written files and folders from a write that was cut short.
        for (d in listOf(dir, slots, inboxDir, blobsDir, memberDir)) {
            if (d.isDirectory()) d.listDirectoryEntries().filter { it.name.endsWith(".tmp") }.forEach { Fs.deleteTree(it) }
        }
    }

    private fun files(d: Path): List<Path> = if (d.isDirectory()) d.listDirectoryEntries().filter { it.isRegularFile() } else emptyList()

    private fun read(file: Path): ByteArray? = if (file.isRegularFile()) Files.readAllBytes(file) else null

    /**
     * Makes every slot file look equally recent. Fillers are written once and
     * a vault's slot on every change, so times (and file ids, which count up)
     * would single out the real vault's slot and its decoy vault's, and say
     * when each was last used. So after any change, and at every unlock (real
     * or decoy), each file is written again in a random order and all get one
     * creation (where the system keeps one) and modification time, the quick
     * store with them (docs/SPEC.md 6.9; Mac VaultStore.level, Android
     * FileStore.level).
     */
    private fun levelLocked() {
        val all = files(slots)
        for (f in all.shuffled(SecureRandom())) try { Fs.writeAtomic(f, Files.readAllBytes(f)) } catch (e: IOException) {}
        val now = FileTime.fromMillis(System.currentTimeMillis())
        all.forEach { Fs.setTimes(it, now) }
        if (slots.isDirectory()) Fs.setTimes(slots, now)
        // A real unlock may write the activity box (the decoy's key and logins) and empties the uses, a decoy
        // unlock never: so they are levelled too.
        // The log copy and the inbox log too: a real unlock writes them, a decoy unlock never.
        for (f in listOf(quickFile, decoyQuickFile, activityFile, usesFile, lockedRecentFile, mainLogFile, inboxLogFile, peerActivityFile)) if (f.isRegularFile()) {
            try { Fs.writeAtomic(f, Files.readAllBytes(f)) } catch (e: IOException) {}
            Fs.setTimes(f, now)
        }
    }

    @Synchronized override fun level() = levelLocked()

    private fun put(file: Path, bytes: ByteArray?) {
        if (bytes == null) Files.deleteIfExists(file) else Fs.writeAtomic(file, bytes)
    }

    @Synchronized override fun hasSlots(): Boolean = slots.isDirectory()

    /** Filled beside its final place and renamed in, so a half-made directory (too few fillers) is never used. */
    @Synchronized override fun createSlots(files: Map<String, ByteArray>) {
        if (slots.isDirectory()) return
        val tmp = dir.resolve(Fs.randomName() + ".tmp")
        Fs.ensureDir(tmp)
        try {
            files.forEach { (tag, blob) -> Fs.writeAtomic(tmp.resolve(tag), blob) }
            Files.move(tmp, slots, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: Exception) {
            Fs.deleteTree(tmp)
            throw e
        }
    }

    /** Tags come from the core (hex); anything else never becomes a path. */
    private fun slot(tag: String): Path {
        require(tag.isNotEmpty() && tag.all { it in '0'..'9' || it in 'a'..'f' }) { "not a slot tag" }
        return slots.resolve(tag)
    }

    @Synchronized override fun readSlot(tag: String): ByteArray? = read(slot(tag))

    @Synchronized override fun writeSlot(tag: String, blob: ByteArray) {
        Fs.writeAtomic(slot(tag), blob)
        levelLocked()
    }

    @Synchronized override fun deleteSlot(tag: String) {
        Files.deleteIfExists(slot(tag))
        levelLocked()
    }

    /** Renamed away first, so a cut-short delete leaves no half-empty slots directory. */
    @Synchronized override fun deleteAllSlots() {
        if (!slots.isDirectory()) return
        val tmp = dir.resolve(Fs.randomName() + ".tmp")
        try { Files.move(slots, tmp, StandardCopyOption.ATOMIC_MOVE) } catch (e: IOException) { Fs.deleteTree(slots); return }
        Fs.deleteTree(tmp)
    }

    @Synchronized override fun loadMain(): ByteArray? = read(mainFile)
    @Synchronized override fun saveMain(vault: ByteArray?) = put(mainFile, vault)

    @Synchronized override fun loadQuick(): ByteArray? = read(quickFile)

    @Synchronized override fun saveQuick(bytes: ByteArray?) {
        put(quickFile, bytes)
        levelLocked()
    }

    @Synchronized override fun loadQuickMemo(): ByteArray? = read(quickMemoFile)
    @Synchronized override fun saveQuickMemo(bytes: ByteArray?) = put(quickMemoFile, bytes)
    @Synchronized override fun loadDecoyQuick(): ByteArray? = read(decoyQuickFile)
    @Synchronized override fun saveDecoyQuick(bytes: ByteArray?) = put(decoyQuickFile, bytes)

    @Synchronized override fun loadMembership(): ByteArray? = read(memberFile)
    @Synchronized override fun saveMembership(bytes: ByteArray?) = put(memberFile, bytes)

    private fun putShared(file: Path, bytes: ByteArray?) {
        if (bytes != null) Fs.ensureDir(memberDir)
        put(file, bytes)
    }
    @Synchronized override fun loadShared(): ByteArray? = read(sharedFile)
    @Synchronized override fun saveShared(vault: ByteArray?) = putShared(sharedFile, vault)
    @Synchronized override fun loadSharedQuick(): ByteArray? = read(sharedQuickFile)
    @Synchronized override fun saveSharedQuick(bytes: ByteArray?) = putShared(sharedQuickFile, bytes)
    @Synchronized override fun loadPackage(): ByteArray? = read(packageFile)
    @Synchronized override fun savePackage(bytes: ByteArray?) = putShared(packageFile, bytes)

    @Synchronized override fun loadWaitingShare(): ByteArray? = read(waitingShareFile)
    @Synchronized override fun saveWaitingShare(bytes: ByteArray?) = putShared(waitingShareFile, bytes)

    // Automatic sync, beside the main vault (Vaults clears both with it).
    @Synchronized override fun loadMainRoster(): ByteArray? = read(mainRosterFile)
    @Synchronized override fun saveMainRoster(bytes: ByteArray?) = put(mainRosterFile, bytes)
    @Synchronized override fun loadMainLog(): ByteArray? = read(mainLogFile)
    @Synchronized override fun saveMainLog(bytes: ByteArray?) = put(mainLogFile, bytes)
    @Synchronized override fun loadInboxLog(): ByteArray? = read(inboxLogFile)
    @Synchronized override fun saveInboxLog(bytes: ByteArray?) = put(inboxLogFile, bytes)
    @Synchronized override fun loadPeerActivity(): ByteArray? = read(peerActivityFile)
    @Synchronized override fun savePeerActivity(bytes: ByteArray?) = put(peerActivityFile, bytes)
    @Synchronized override fun loadTailcat(): ByteArray? = read(tailcatFile)
    @Synchronized override fun saveTailcat(bytes: ByteArray?) = put(tailcatFile, bytes)
    @Synchronized override fun loadDevicePackage(): ByteArray? = read(devicePackageFile)
    @Synchronized override fun saveDevicePackage(bytes: ByteArray?) = put(devicePackageFile, bytes)

    // The main vault's activity box (docs/SPEC.md 6.19): Gets, refused Gets and locked Adds while locked.
    override val keepsActivity: Boolean get() = true
    @Synchronized override fun loadActivity(): ByteArray? = read(activityFile)
    @Synchronized override fun saveActivity(bytes: ByteArray?) = put(activityFile, bytes)
    @Synchronized override fun loadUses(): ByteArray? = read(usesFile)
    @Synchronized override fun saveUses(bytes: ByteArray?) = put(usesFile, bytes)
    @Synchronized override fun loadLockedRecent(): ByteArray? = read(lockedRecentFile)
    @Synchronized override fun saveLockedRecent(bytes: ByteArray?) = put(lockedRecentFile, bytes)

    /** The daily reminder: [unsyncedSaves] of this store. */
    @Synchronized fun unsyncedSaves(): List<Long> = unsyncedSaves(dir)

    @Synchronized override fun inbox(): Map<String, ByteArray> =
        files(inboxDir).filter { !it.name.endsWith(NOTE) && !it.name.endsWith(META) && !it.name.endsWith(NOTES) }.associate { it.name to Files.readAllBytes(it) }

    /** The inbox's item ids, without reading the items (a remote agent's list of what it has not delivered). */
    @Synchronized fun inboxIds(): Set<String> = if (!inboxDir.isDirectory()) emptySet() else
        Files.newDirectoryStream(inboxDir).use { d -> d.map { it.fileName.toString() } }
            .filter { it.all(Char::isLetterOrDigit) }.toSet()

    override fun addInbox(item: ByteArray) = addInbox(item, null)

    /** The unsynced note is the item's name with ".note": written, listed and removed with it. */
    @Synchronized override fun addInbox(item: ByteArray, note: ByteArray?) = addInbox(item, note, null)

    /** The meta is the item's name with ".meta", written before the item, removed with it. */
    @Synchronized override fun addInbox(item: ByteArray, note: ByteArray?, meta: ByteArray?) = addInbox(item, note, meta, null)

    /** The notes for other devices are the item's name with ".notes", written after it, removed with it. */
    @Synchronized override fun addInbox(item: ByteArray, note: ByteArray?, meta: ByteArray?, peerNotes: ByteArray?) {
        Fs.ensureDir(inboxDir)
        val name = Fs.randomName()
        if (meta != null) Fs.writeAtomic(inboxDir.resolve(name + META), meta)
        Fs.writeAtomic(inboxDir.resolve(name), item)
        // The save stands without its notes.
        if (note != null) try { Fs.writeAtomic(inboxDir.resolve(name + NOTE), note) } catch (_: Exception) {}
        if (peerNotes != null) try { Fs.writeAtomic(inboxDir.resolve(name + NOTES), peerNotes) } catch (_: Exception) {}
    }

    @Synchronized override fun inboxPeerNotes(): Map<String, ByteArray> =
        files(inboxDir).filter { it.name.endsWith(NOTES) && inboxDir.resolve(it.name.removeSuffix(NOTES)).isRegularFile() }
            .associate { it.name.removeSuffix(NOTES) to Files.readAllBytes(it) }

    @Synchronized override fun loadPeers(): ByteArray? = read(peersFile)
    @Synchronized override fun savePeers(bytes: ByteArray?) = put(peersFile, bytes)
    @Synchronized override fun loadOwnerKeys(): ByteArray? = read(ownerKeysFile)
    @Synchronized override fun saveOwnerKeys(bytes: ByteArray?) = put(ownerKeysFile, bytes)

    @Synchronized override fun removeInbox(id: String) {
        require(id.all { it.isLetterOrDigit() }) { "not an inbox id" }
        Files.deleteIfExists(inboxDir.resolve(id))
        Files.deleteIfExists(inboxDir.resolve(id + NOTE))
        Files.deleteIfExists(inboxDir.resolve(id + META))
        Files.deleteIfExists(inboxDir.resolve(id + NOTES))
    }

    @Synchronized override fun inboxMeta(): Map<String, ByteArray> =
        files(inboxDir).filter { it.name.endsWith(META) && inboxDir.resolve(it.name.removeSuffix(META)).isRegularFile() }
            .associate { it.name.removeSuffix(META) to Files.readAllBytes(it) }

    @Synchronized override fun loadInboxDone(): ByteArray? = read(inboxDoneFile)
    @Synchronized override fun saveInboxDone(bytes: ByteArray?) = put(inboxDoneFile, bytes)

    /** Notes whose item is still there; a lone note is ignored. */
    @Synchronized override fun inboxNotes(): Map<String, ByteArray> =
        files(inboxDir).filter { it.name.endsWith(NOTE) && inboxDir.resolve(it.name.removeSuffix(NOTE)).isRegularFile() }
            .associate { it.name.removeSuffix(NOTE) to Files.readAllBytes(it) }

    @Synchronized override fun inboxTime(id: String): Long =
        try { Files.getLastModifiedTime(inboxDir.resolve(id)).toMillis() } catch (e: IOException) { 0L }

    /** Blob ids come from other devices: one that is not 64 hex characters never becomes a path. */
    private fun blob(id: String): Path {
        require(isFileBlobId(id)) { "not a blob id" }
        return blobsDir.resolve(id)
    }

    // Blobs are not under the store's lock: each is written whole, and a
    // 16 MiB write must not hold up the slots and the quick store.
    override fun hasBlob(id: String): Boolean = blob(id).isRegularFile()
    override fun readBlob(id: String): ByteArray? = read(blob(id))

    override fun writeBlob(id: String, blob: ByteArray) {
        val file = blob(id)
        Fs.ensureDir(blobsDir)
        Fs.writeAtomic(file, blob)
    }

    override fun deleteBlob(id: String) { Files.deleteIfExists(blob(id)) }

    override fun deleteAllBlobs() {
        files(blobsDir).forEach { Files.deleteIfExists(it) }
        // The vault is gone from this device: its drops go with it.
        dir.resolve("drops").toFile().deleteRecursively()
    }

    override fun dropsDir(): java.io.File = dir.resolve("drops").toFile()
    override fun memberDropsDir(): java.io.File = memberDir.resolve("drops").toFile()

    // The files shared with this account by a phone's share code ("Files for
    // a member"): member/blobs/, never mixed with the blob store. An account
    // another account here shares with keeps none: it reads the shared folder.
    private val memberBlobsDir = memberDir.resolve("blobs")

    override fun memberBlobs(): List<String> = files(memberBlobsDir).map { it.fileName.toString() }

    override fun readMemberBlob(id: String): ByteArray? {
        require(isFileBlobId(id)) { "not a blob id" }
        return read(memberBlobsDir.resolve(id))
    }

    override fun writeMemberBlob(id: String, blob: ByteArray) {
        require(isFileBlobId(id)) { "not a blob id" }
        Fs.ensureDir(memberDir)
        Fs.ensureDir(memberBlobsDir)
        Fs.writeAtomic(memberBlobsDir.resolve(id), blob)
    }

    /** Only a name its own listing gave, or a blob id: never a path. */
    override fun deleteMemberBlob(name: String) {
        files(memberBlobsDir).firstOrNull { it.fileName.toString() == name }?.let { Files.deleteIfExists(it) }
    }

    companion object {
        /** An inbox item's unsynced note: the item's name with this after it. */
        private const val NOTE = ".note"
        private const val META = ".meta"
        private const val NOTES = ".notes"

        /**
         * The daily reminder (APP-PROTOCOL.md "Daily reminder: saves not
         * synced yet"): when each save waiting for the main vault was queued
         * (its file's time, ms); empty with no main vault or with a
         * membership. Reads main.vault, member.json and the first bytes of
         * each inbox file only: no key, no approval, and no store is made
         * (whose start tidies files), so another process may call it.
         */
        fun unsyncedSaves(dir: Path): List<Long> {
            if (Files.exists(dir.resolve("member.json"))) return emptyList()
            val main = dir.resolve("main.vault").takeIf { it.isRegularFile() }?.let { Files.readAllBytes(it) } ?: return emptyList()
            val inbox = dir.resolve("inbox")
            if (!inbox.isDirectory()) return emptyList()
            // The same test as the locked home's count (Vaults.unsyncedCount); a note is not an item.
            // A copy carried for another device ("carried" in its .meta) is not this device's save.
            return inbox.listDirectoryEntries().filter { it.isRegularFile() && !it.name.endsWith(".tmp") && !it.name.endsWith(NOTE) && !it.name.endsWith(META) && !it.name.endsWith(NOTES) }
                .filter { f -> f.resolveSibling(f.name + META).let { m -> !m.isRegularFile() || com.vulti.engine.InboxMeta.from(Files.readAllBytes(m))?.carried != true } }
                .mapNotNull { f ->
                try {
                    val head = Files.newInputStream(f).use { it.readNBytes(8) }
                    if (com.vulti.engine.Vaults.isUnsynced(head, main)) Files.getLastModifiedTime(f).toMillis() else null
                } catch (e: IOException) {
                    null
                }
            }
        }
    }

    /** Tests: the slot files (count, times). */
    internal fun slotFiles(): List<Path> = synchronized(this) { files(slots) }
    internal val quickPath: Path get() = quickFile
}
