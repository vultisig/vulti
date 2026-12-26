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

class DesktopStore internal constructor(
    val dir: Path,
    private val lock: Any,
    override val device: com.vulti.engine.TailcatStore,
    private val siblings: () -> List<DesktopStore>,
) : DeviceStore {
    private inline fun <T> locked(body: () -> T): T = synchronized(lock, body)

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
    private val lockedBotsFile = dir.resolve("locked-bots.bin")
    private val lockedGrantsFile = dir.resolve("locked-grants.json")
    private val devicePackageFile = dir.resolve("device.bin")
    private val inboxDoneFile = dir.resolve("inbox-done.txt")
    private val peersFile = dir.resolve("peers.json")
    private val ownerKeysFile = dir.resolve("owner-keys.json")
    private val activityFile = dir.resolve("activity.bin")
    private val usesFile = dir.resolve("uses.bin")
    private val lockedRecentFile = dir.resolve("locked-recent.bin")
    private val noVaultFile = dir.resolve("no-vault")
    private val unopenedFile = dir.resolve("unopened")
    override fun unopened(): Boolean = locked { Files.exists(unopenedFile) }
    override fun setUnopened(on: Boolean) { locked { if (on) { if (dir.isDirectory() && !Files.exists(unopenedFile)) Fs.writeAtomic(unopenedFile, ByteArray(0)) } else Files.deleteIfExists(unopenedFile) } }
    override fun hasShared(): Boolean = locked { memberDir.isDirectory() && Files.list(memberDir).use { it.findAny().isPresent } }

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
        // Every home in one pass, so file times do not say which home was used.
        val now = FileTime.fromMillis(System.currentTimeMillis())
        (siblings().takeIf { it.isNotEmpty() } ?: listOf(this)).forEach { it.levelOwn(now) }
    }

    private fun levelOwn(now: FileTime) {
        val all = files(slots)
        for (f in all.shuffled(SecureRandom())) try { Fs.writeAtomic(f, Files.readAllBytes(f)) } catch (e: IOException) {}
        all.forEach { Fs.setTimes(it, now) }
        if (slots.isDirectory()) Fs.setTimes(slots, now)
        // A real unlock may write the activity box (the decoy's key and logins) and empties the uses, a decoy
        // unlock never: so they are levelled too.
        // The log copy and the inbox log too: a real unlock writes them, a decoy unlock never.
        for (f in listOf(quickFile, decoyQuickFile, activityFile, usesFile, lockedRecentFile, mainLogFile, inboxLogFile, peerActivityFile, lockedBotsFile, lockedGrantsFile)) if (f.isRegularFile()) {
            try { Fs.writeAtomic(f, Files.readAllBytes(f)) } catch (e: IOException) {}
            Fs.setTimes(f, now)
        }
    }

    override fun level() = locked { levelLocked() }

    private fun put(file: Path, bytes: ByteArray?) {
        if (bytes == null) Files.deleteIfExists(file) else Fs.writeAtomic(file, bytes)
    }

    override fun hasSlots(): Boolean = locked { slots.isDirectory() }
    override fun slotNames(): List<String> = locked { files(slots).map { it.name }.filter { !it.endsWith(".tmp") } }

    /** The home's vault was deleted here (APP-PROTOCOL.md "No vault"). */
    override fun noVaultMark(): Boolean = locked { Files.exists(noVaultFile) }
    override fun setNoVaultMark(on: Boolean) { locked { if (on) { if (!Files.exists(noVaultFile)) Fs.writeAtomic(noVaultFile, ByteArray(0)) } else Files.deleteIfExists(noVaultFile) } }

    /** Filled beside its final place and renamed in, so a half-made directory (too few fillers) is never used. */
    override fun createSlots(files: Map<String, ByteArray>) { locked {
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
    } }

    /** Tags come from the core (hex); anything else never becomes a path. */
    private fun slot(tag: String): Path {
        require(tag.isNotEmpty() && tag.all { it in '0'..'9' || it in 'a'..'f' }) { "not a slot tag" }
        return slots.resolve(tag)
    }

    override fun readSlot(tag: String): ByteArray? = locked { read(slot(tag)) }

    override fun writeSlot(tag: String, blob: ByteArray) { locked {
        Fs.writeAtomic(slot(tag), blob)
        levelLocked()
    } }

    override fun deleteSlot(tag: String) { locked {
        Files.deleteIfExists(slot(tag))
        levelLocked()
    } }

    /** Renamed away first, so a cut-short delete leaves no half-empty slots directory. */
    override fun deleteAllSlots() { locked {
        if (!slots.isDirectory()) return
        val tmp = dir.resolve(Fs.randomName() + ".tmp")
        try { Files.move(slots, tmp, StandardCopyOption.ATOMIC_MOVE) } catch (e: IOException) { Fs.deleteTree(slots); return }
        Fs.deleteTree(tmp)
    } }

    override fun loadMain(): ByteArray? = locked { read(mainFile) }
    override fun saveMain(vault: ByteArray?) = locked { put(mainFile, vault) }

    override fun loadQuick(): ByteArray? = locked { read(quickFile) }

    override fun saveQuick(bytes: ByteArray?) { locked {
        put(quickFile, bytes)
        levelLocked()
    } }

    override fun loadQuickMemo(): ByteArray? = locked { read(quickMemoFile) }
    override fun saveQuickMemo(bytes: ByteArray?) = locked { put(quickMemoFile, bytes) }
    override fun loadDecoyQuick(): ByteArray? = locked { read(decoyQuickFile) }
    override fun saveDecoyQuick(bytes: ByteArray?) = locked { put(decoyQuickFile, bytes) }

    override fun loadMembership(): ByteArray? = locked { read(memberFile) }
    override fun saveMembership(bytes: ByteArray?) = locked { put(memberFile, bytes) }

    private fun putShared(file: Path, bytes: ByteArray?) {
        if (bytes != null) Fs.ensureDir(memberDir)
        put(file, bytes)
    }
    override fun loadShared(): ByteArray? = locked { read(sharedFile) }
    override fun saveShared(vault: ByteArray?) = locked { putShared(sharedFile, vault) }
    override fun loadSharedQuick(): ByteArray? = locked { read(sharedQuickFile) }
    override fun saveSharedQuick(bytes: ByteArray?) = locked { putShared(sharedQuickFile, bytes) }
    override fun loadPackage(): ByteArray? = locked { read(packageFile) }
    override fun savePackage(bytes: ByteArray?) = locked { putShared(packageFile, bytes) }

    override fun loadWaitingShare(): ByteArray? = locked { read(waitingShareFile) }
    override fun saveWaitingShare(bytes: ByteArray?) = locked { putShared(waitingShareFile, bytes) }

    // Automatic sync, beside the main vault (Vaults clears both with it).
    override fun loadMainRoster(): ByteArray? = locked { read(mainRosterFile) }
    override fun saveMainRoster(bytes: ByteArray?) = locked { put(mainRosterFile, bytes) }
    override fun loadMainLog(): ByteArray? = locked { read(mainLogFile) }
    override fun saveMainLog(bytes: ByteArray?) = locked { put(mainLogFile, bytes) }
    override fun loadInboxLog(): ByteArray? = locked { read(inboxLogFile) }
    override fun saveInboxLog(bytes: ByteArray?) = locked { put(inboxLogFile, bytes) }
    override fun loadPeerActivity(): ByteArray? = locked { read(peerActivityFile) }
    override fun savePeerActivity(bytes: ByteArray?) = locked { put(peerActivityFile, bytes) }
    override fun loadLockedBots(): ByteArray? = locked { read(lockedBotsFile) }
    override fun saveLockedBots(bytes: ByteArray?) = locked { put(lockedBotsFile, bytes) }
    override fun loadLockedGrants(): ByteArray? = locked { read(lockedGrantsFile) }
    override fun saveLockedGrants(bytes: ByteArray?) = locked { put(lockedGrantsFile, bytes) }
    // The network identity is the computer's, kept once at the root.
    override fun loadTailcat(): ByteArray? = device.loadTailcat()
    override fun saveTailcat(bytes: ByteArray?) = device.saveTailcat(bytes)
    override fun loadDevicePackage(): ByteArray? = locked { read(devicePackageFile) }
    override fun saveDevicePackage(bytes: ByteArray?) = locked { put(devicePackageFile, bytes) }

    // The main vault's activity box (docs/SPEC.md 6.19): Gets, refused Gets and locked Adds while locked.
    override val keepsActivity: Boolean get() = true
    override fun loadActivity(): ByteArray? = locked { read(activityFile) }
    override fun saveActivity(bytes: ByteArray?) = locked { put(activityFile, bytes) }
    override fun loadUses(): ByteArray? = locked { read(usesFile) }
    override fun saveUses(bytes: ByteArray?) = locked { put(usesFile, bytes) }
    override fun loadLockedRecent(): ByteArray? = locked { read(lockedRecentFile) }
    override fun saveLockedRecent(bytes: ByteArray?) = locked { put(lockedRecentFile, bytes) }

    /** The daily reminder: [unsyncedSaves] of this store. */
    fun unsyncedSaves(): List<Long> = locked { unsyncedSaves(dir) }

    override fun inbox(): Map<String, ByteArray> = locked {         files(inboxDir).filter { !it.name.endsWith(NOTE) && !it.name.endsWith(META) && !it.name.endsWith(NOTES) }.associate { it.name to Files.readAllBytes(it) } }

    /** The inbox's item ids, without reading the items (a remote agent's list of what it has not delivered). */
    fun inboxIds(): Set<String> = locked {
        if (!inboxDir.isDirectory()) emptySet() else
        Files.newDirectoryStream(inboxDir).use { d -> d.map { it.fileName.toString() } }
            .filter { it.all(Char::isLetterOrDigit) }.toSet()
    }

    override fun addInbox(item: ByteArray) = addInbox(item, null)

    /** The unsynced note is the item's name with ".note": written, listed and removed with it. */
    override fun addInbox(item: ByteArray, note: ByteArray?) = locked { addInbox(item, note, null) }

    /** The meta is the item's name with ".meta", written before the item, removed with it. */
    override fun addInbox(item: ByteArray, note: ByteArray?, meta: ByteArray?) = locked { addInbox(item, note, meta, null) }

    /** The notes for other devices are the item's name with ".notes", written after it, removed with it. */
    override fun addInbox(item: ByteArray, note: ByteArray?, meta: ByteArray?, peerNotes: ByteArray?) { locked {
        Fs.ensureDir(inboxDir)
        val name = Fs.randomName()
        if (meta != null) Fs.writeAtomic(inboxDir.resolve(name + META), meta)
        Fs.writeAtomic(inboxDir.resolve(name), item)
        // The save stands without its notes.
        if (note != null) try { Fs.writeAtomic(inboxDir.resolve(name + NOTE), note) } catch (_: Exception) {}
        if (peerNotes != null) try { Fs.writeAtomic(inboxDir.resolve(name + NOTES), peerNotes) } catch (_: Exception) {}
    } }

    override fun inboxPeerNotes(): Map<String, ByteArray> = locked {
        files(inboxDir).filter { it.name.endsWith(NOTES) && inboxDir.resolve(it.name.removeSuffix(NOTES)).isRegularFile() }
            .associate { it.name.removeSuffix(NOTES) to Files.readAllBytes(it) }
    }

    override fun loadPeers(): ByteArray? = locked { read(peersFile) }
    override fun savePeers(bytes: ByteArray?) = locked { put(peersFile, bytes) }
    override fun loadOwnerKeys(): ByteArray? = locked { read(ownerKeysFile) }
    override fun saveOwnerKeys(bytes: ByteArray?) = locked { put(ownerKeysFile, bytes) }

    override fun removeInbox(id: String) { locked {
        require(id.all { it.isLetterOrDigit() }) { "not an inbox id" }
        Files.deleteIfExists(inboxDir.resolve(id))
        Files.deleteIfExists(inboxDir.resolve(id + NOTE))
        Files.deleteIfExists(inboxDir.resolve(id + META))
        Files.deleteIfExists(inboxDir.resolve(id + NOTES))
    } }

    override fun inboxMeta(): Map<String, ByteArray> = locked {
        files(inboxDir).filter { it.name.endsWith(META) && inboxDir.resolve(it.name.removeSuffix(META)).isRegularFile() }
            .associate { it.name.removeSuffix(META) to Files.readAllBytes(it) }
    }

    override fun loadInboxDone(): ByteArray? = locked { read(inboxDoneFile) }
    override fun saveInboxDone(bytes: ByteArray?) = locked { put(inboxDoneFile, bytes) }

    /** Notes whose item is still there; a lone note is ignored. */
    override fun inboxNotes(): Map<String, ByteArray> = locked {
        files(inboxDir).filter { it.name.endsWith(NOTE) && inboxDir.resolve(it.name.removeSuffix(NOTE)).isRegularFile() }
            .associate { it.name.removeSuffix(NOTE) to Files.readAllBytes(it) }
    }

    override fun inboxTime(id: String): Long = locked {         try { Files.getLastModifiedTime(inboxDir.resolve(id)).toMillis() } catch (e: IOException) { 0L } }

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

    override fun deleteAllBlobs() { files(blobsDir).forEach { Files.deleteIfExists(it) } }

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
        /**
         * A store on its own in [dir], with no homes: the remote agent's
         * (one membership, nothing else) and tests'. Its `tailcat.json` is
         * in [dir].
         */
        fun flat(dir: Path): DesktopStore = DesktopStore(dir, Any(), TailcatFile(dir)) { emptyList() }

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
    internal fun slotFiles(): List<Path> = synchronized(lock) { files(slots) }
    internal val quickPath: Path get() = quickFile
}

/** `tailcat.json` in [dir]: what a computer keeps once, whatever homes it has. */
internal class TailcatFile(dir: Path) : com.vulti.engine.TailcatStore {
    private val file = dir.resolve("tailcat.json")
    @Synchronized override fun loadTailcat(): ByteArray? = if (file.isRegularFile()) Files.readAllBytes(file) else null
    @Synchronized override fun saveTailcat(bytes: ByteArray?) { if (bytes == null) Files.deleteIfExists(file) else { Fs.ensureDir(file.parent); Fs.writeAtomic(file, bytes) } }
}

/**
 * The app's root (`<data>/store`) and the homes under it (APP-PROTOCOL.md
 * "Homes"): `homes/0`, `homes/1`, `front`, and `tailcat.json`, which the
 * computer keeps once.
 */
class DesktopHomes(val root: Path) : com.vulti.engine.HomeFiles {
    private val lock = Any()
    private val homes = root.resolve(com.vulti.engine.HomeNames.HOMES)
    private val stores = HashMap<Int, DesktopStore>()
    val device: com.vulti.engine.TailcatStore = TailcatFile(root)
    private val frontFile = root.resolve(com.vulti.engine.HomeNames.FRONT)
    private val moved = homes.resolve(com.vulti.engine.HomeNames.MOVED)

    fun dir(home: Int): Path { require(home == 0 || home == 1) { "not a home" }; return homes.resolve(home.toString()) }

    private val removing = homes.resolve(com.vulti.engine.HomeNames.REMOVING)

    override fun moveIn() = synchronized(lock) {
        Fs.ensureDir(root)
        for (d in listOf(root, homes)) if (d.isDirectory()) d.listDirectoryEntries().filter { it.name.endsWith(".tmp") }.forEach { Fs.deleteTree(it) }
        // A delete that was cut short.
        finishRemoval()
        // The move runs to its end once on a root. After it, what is still at the root is never moved
        // into a home, nor read as one.
        if (Files.exists(moved)) return@synchronized
        val waiting = com.vulti.engine.HomeNames.PER_HOME.map { root.resolve(it) }.filter { Files.exists(it) }
        var failed: Exception? = null
        if (waiting.isNotEmpty()) {
            // (Made only for something to move: a computer whose one vault is in homes/1 gets no empty homes/0.)
            Fs.ensureDir(homes)
            Fs.ensureDir(dir(0))
            // (A `slots` that is not a directory is not moved: storage is unread, see [stuck] and [setAside].)
            for (f in waiting) try { if (f.name != "slots" || f.isDirectory()) moveInto(f, dir(0).resolve(f.name)) } catch (e: Exception) { if (failed == null) failed = e }
        }
        // A move that failed is not marked: the next start, or Try again, runs it again. A name left
        // because the home has it is not a failure.
        failed?.let { throw it }
        Fs.ensureDir(homes)
        Fs.writeAtomic(moved, ByteArray(0))
    }

    /**
     * Under the note `homes/removing` ("<n> <hex id>"): that home's folder
     * goes, if it holds that id (`homes/<n>/removing`); a folder under that
     * number without it was made since, and is left alone. With home 0 go
     * the per-home names an earlier version left at the root and what was
     * set aside (they were that vault's), and the move is marked done:
     * nothing moves in after this. The note stays until all of it is gone,
     * so a start tries again. A note that is anything else (a number alone,
     * as an earlier build wrote) is dropped, with nothing removed.
     */
    private fun finishRemoval() {
        if (!Files.exists(removing)) return
        val note = try { Files.readString(removing).trim().split(" ") } catch (e: Exception) { emptyList() }
        val n = note.getOrNull(0)?.toIntOrNull()
        val id = note.getOrNull(1).orEmpty()
        if (note.size != 2 || n == null || (n != 0 && n != 1) || id.isEmpty() || !id.all { it in "0123456789abcdef" }) { Files.deleteIfExists(removing); return }
        val d = dir(n)
        val mark = d.resolve(com.vulti.engine.HomeNames.REMOVING)
        if (Files.exists(d, java.nio.file.LinkOption.NOFOLLOW_LINKS) && (try { Files.readString(mark).trim() } catch (e: Exception) { null }) != id) {
            // Not the folder that was being removed: a home made under that number since. Nothing of it is touched.
            Files.deleteIfExists(removing); return
        }
        if (clear(n)) Files.deleteIfExists(removing)
    }

    /** Removes home [n]'s folder and, with home 0, what an earlier version left at the root. True: nothing of it is left. */
    private fun clear(n: Int): Boolean {
        val d = dir(n)
        var done = true
        if (n == 0) try { Fs.writeAtomic(moved, ByteArray(0)) } catch (e: Exception) { /* written at the next start */ }
        // (The folder's id goes last: what is left of it after a cut-short removal is still known as the doomed one.)
        if (d.isDirectory()) {
            for (c in d.listDirectoryEntries()) if (c.name != com.vulti.engine.HomeNames.REMOVING) try { Fs.deleteTree(c) } catch (e: IOException) { done = false }
            if (done) try { Fs.deleteTree(d) } catch (e: IOException) { done = false }
        }
        if (n == 0) {
            val gone = com.vulti.engine.HomeNames.PER_HOME.map { root.resolve(it) } +
                root.listDirectoryEntries().filter { it.name == com.vulti.engine.HomeNames.ASIDE || it.name.startsWith(com.vulti.engine.HomeNames.ASIDE + ".") }
            for (f in gone) try { Fs.deleteTree(f) } catch (e: IOException) { done = false }
        }
        return done
    }

    /** The removal note names [home], and its folder holds the note's id. */
    private fun doomed(home: Int): Boolean = try {
        val note = if (Files.exists(removing)) Files.readString(removing).trim().split(" ") else null
        val mark = dir(home).resolve(com.vulti.engine.HomeNames.REMOVING)
        note != null && note.size == 2 && note[0] == home.toString() && note[1].isNotEmpty() &&
            Files.isRegularFile(mark) && Files.readString(mark).trim() == note[1]
    } catch (e: Exception) { false }

    override fun made(home: Int) = synchronized(lock) {
        // What is left of the folder that was being removed goes first, if it can: the new home starts with nothing of it.
        if (doomed(home)) try { stores.remove(home); Fs.deleteTree(dir(home)) } catch (e: Exception) {}
        try {
            if (Files.exists(removing) && Files.readString(removing).trim().split(" ").firstOrNull() == home.toString()) Files.deleteIfExists(removing)
        } catch (e: Exception) { try { Files.deleteIfExists(removing) } catch (e2: Exception) {} }
        Unit
    }

    override fun canSetAside(): Boolean = synchronized(lock) { Files.exists(moved) && stuck() }

    override fun setAside(): Boolean = synchronized(lock) {
        if (!Files.exists(moved)) return@synchronized false
        val slots = root.resolve("slots")
        if (!Files.exists(slots, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return@synchronized true
        var to = root.resolve(com.vulti.engine.HomeNames.ASIDE)
        var n = 1
        while (Files.exists(to, java.nio.file.LinkOption.NOFOLLOW_LINKS)) { n++; to = root.resolve(com.vulti.engine.HomeNames.ASIDE + "." + n) }
        try { Files.move(slots, to, StandardCopyOption.ATOMIC_MOVE); true } catch (e: IOException) { false }
    }

    /**
     * [from] (at the root) into [to] (in homes/0). Nothing of [from] is ever
     * deleted or replaced: with no [to] it is moved there; two directories
     * are merged child by child, a child both have staying where it is, and
     * [from] goes only once it is empty; a plain file on either side with
     * [to] there stays.
     */
    private fun moveInto(from: Path, to: Path) {
        if (!Files.exists(to)) { Files.move(from, to, StandardCopyOption.ATOMIC_MOVE); return }
        if (!from.isDirectory() || !to.isDirectory()) return
        var failed: Exception? = null
        for (child in from.listDirectoryEntries()) try { moveInto(child, to.resolve(child.name)) } catch (e: Exception) { if (failed == null) failed = e }
        if (from.listDirectoryEntries().isEmpty()) Files.delete(from)
        failed?.let { throw it }
    }

    override fun stuck(): Boolean = synchronized(lock) {
        val slots = root.resolve("slots")
        if (!Files.exists(slots, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return@synchronized false
        // Not a directory, or one that cannot be listed: unread.
        if (!slots.isDirectory()) return@synchronized true
        try { Files.walk(slots).use { s -> s.anyMatch { !Files.isDirectory(it) } } } catch (e: Exception) { true }
    }

    override fun has(home: Int): Boolean = synchronized(lock) {
        val d = dir(home)
        // (A folder whose removal is noted and not finished is no home: what is left of it is on its way out.)
        d.isDirectory() && !doomed(home) && (Files.exists(d.resolve("slots")) || Files.exists(d.resolve(com.vulti.engine.HomeNames.NEW)))
    }

    override fun open(home: Int): DesktopStore = synchronized(lock) {
        val d = dir(home)
        stores.getOrPut(home) {
            Fs.ensureDir(root); Fs.ensureDir(homes)
            DesktopStore(d, lock, device) { synchronized(lock) { stores.values.toList() } }
        }
    }

    override fun remove(home: Int): Boolean = synchronized(lock) {
        dir(home)
        // (A store made for it keeps its path: no folder is renamed, so that path never names another home's files.)
        stores.remove(home)
        fun note() = try { note(home); finishRemoval(); true } catch (e: Exception) { false }
        // No room to write what is being done (a full disk): it is removed now all the same, as the
        // person just confirmed. That makes room, so what would not go is noted after it, for a start.
        if (!note() && !clear(home)) note()
        !Files.exists(dir(home), java.nio.file.LinkOption.NOFOLLOW_LINKS) && !(Files.exists(removing) && home == 0)
    }

    private fun note(home: Int) {
        Fs.ensureDir(root); Fs.ensureDir(homes)
        // What is being done, so a start finishes it: an id in the doomed folder, and the note that names both.
        val id = Fs.randomName()
        if (dir(home).isDirectory()) Fs.writeAtomic(dir(home).resolve(com.vulti.engine.HomeNames.REMOVING), id.toByteArray())
        Fs.writeAtomic(removing, "$home $id".toByteArray())
    }

    override fun drop(home: Int) = synchronized(lock) {
        val d = dir(home)
        stores.remove(home)
        Fs.deleteTree(d)
        Unit
    }

    override fun loadFront(): ByteArray? = synchronized(lock) { if (frontFile.isRegularFile()) Files.readAllBytes(frontFile) else null }
    override fun saveFront(bytes: ByteArray) = synchronized(lock) { Fs.ensureDir(root); Fs.writeAtomic(frontFile, bytes) }

    private fun info(home: Int) = dir(home).resolve(com.vulti.engine.HomeNames.INFO)
    override fun loadInfo(home: Int): ByteArray? = synchronized(lock) { info(home).let { if (it.isRegularFile()) Files.readAllBytes(it) else null } }
    override fun saveInfo(home: Int, bytes: ByteArray) = synchronized(lock) { Fs.ensureDir(homes); Fs.ensureDir(dir(home)); Fs.writeAtomic(info(home), bytes) }

    private fun newMark(home: Int) = dir(home).resolve(com.vulti.engine.HomeNames.NEW)
    override fun isNew(home: Int): Boolean = synchronized(lock) { Files.exists(newMark(home)) }
    override fun setNew(home: Int, on: Boolean) = synchronized(lock) {
        if (on) { Fs.ensureDir(homes); Fs.ensureDir(dir(home)); Fs.writeAtomic(newMark(home), ByteArray(0)) } else Files.deleteIfExists(newMark(home))
        Unit
    }
    override fun noteFillers(home: Int, names: List<String>) = synchronized(lock) { Fs.writeAtomic(newMark(home), names.joinToString("\n").toByteArray()) }
    override fun newFillers(home: Int): List<String>? = synchronized(lock) {
        try { newMark(home).takeIf { it.isRegularFile() }?.let { Files.readString(it) }?.lines()?.filter { it.isNotEmpty() }?.takeIf { it.isNotEmpty() } }
        catch (e: Exception) { null }
    }

    companion object {
        /**
         * The daily reminder, every home counted: [DesktopStore.unsyncedSaves]
         * of each home under [root]. A computer that has not moved in yet
         * (the app has not started since the update) is read at its root.
         * No key, no approval, no store made: another process may call it.
         */
        fun unsyncedSaves(root: Path): List<Long> {
            val homes = root.resolve(com.vulti.engine.HomeNames.HOMES)
            if (!homes.isDirectory()) return DesktopStore.unsyncedSaves(root)
            return listOf(0, 1).map { homes.resolve(it.toString()) }
                .filter { it.isDirectory() && Files.exists(it.resolve("slots")) && !Files.exists(it.resolve(com.vulti.engine.HomeNames.NEW)) }
                .flatMap { DesktopStore.unsyncedSaves(it) }
        }
    }
}
