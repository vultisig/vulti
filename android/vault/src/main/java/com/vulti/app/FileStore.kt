// App-private storage (noBackupFilesDir; allowBackup=false), as
// APP-PROTOCOL.md "Vaults on a device" lays it out:
//
//   slots/<tag>   one sealed blob per vault, and decoys that look the same
//   main.vault    the main vault's public Vault.toBytes() (absent: no main vault)
//   quick.bin     the main vault's quick store (opaque ciphertext)
//   inbox/<id>    locked saves for the main vault, until its next unlock
//   activity.bin  the main vault's activity box: locked events, sealed (fixed size)
//   uses.bin      logins copied from a locked Get, sealed to the quick key, until the next unlock
//   member.json   a member's membership (APP-PROTOCOL.md "Sharing"; absent: not a member)
//   member/       what was shared with it: the owner's vault, its quick store,
//                 the last package (sealed to this device); beside any vault of its own
//   main.roster   the main vault's roster (public keys) and the last device package's seq (automatic sync)
//   device.bin    a device package from automatic sync, sealed to this device, until the next Get
//   member/waiting.bin  a member's share package from automatic sync, sealed, until the next Get
//   blobs/<id>    encrypted files of every vault, by blob id (APP-PROTOCOL.md "Files")
//   tailcat.json  this phone's tailcat identity (secret keys) and last address (APP-PROTOCOL.md "Over tailcat")
//
// No file lists the vaults and no name or tag is written anywhere else. What
// the bytes mean is decided in engine/Store.kt (Vaults); this only moves them.
package com.vulti.app

import android.content.Context
import com.vulti.engine.B64
import com.vulti.engine.DeviceStore
import com.vulti.engine.Json
import com.vulti.engine.hex
import com.vulti.engine.obj
import java.io.File
import java.io.IOException
import uniffi.vulti_ffi.isFileBlobId
import java.security.SecureRandom

/**
 * One home's files (`homes/<n>` under the app's root, [HomeDirs]). Every
 * home's store of the device shares [lock] and knows its [siblings], so one
 * pass levels the files of every home.
 */
class FileStore internal constructor(
    private val dir: File,
    private val lock: Any,
    override val device: com.vulti.engine.TailcatStore,
    private val siblings: () -> List<FileStore>,
) : DeviceStore {
    init {
        dir.mkdirs()
        // Half-written files from a write that was cut short.
        dir.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }.forEach { it.deleteRecursively() }
        // Drops were tried in December 2026, after 0.1.12, and removed: the files they left go.
        File(dir, "drops").deleteRecursively()
        File(dir, "member/drops").deleteRecursively()
    }

    private inline fun <T> locked(body: () -> T): T = synchronized(lock, body)
    private val slots = File(dir, "slots")
    private val mainFile = File(dir, "main.vault")
    private val quickFile = File(dir, "quick.bin")
    private val quickMemoFile = File(dir, "quick-memo.bin")
    private val decoyQuickFile = File(dir, "quick-decoy.bin")
    private val passkeysFile = File(dir, "passkeys.json")
    private val inboxDir = File(dir, "inbox")
    private val memberFile = File(dir, "member.json")
    private val memberDir = File(dir, "member")
    private val sharedFile = File(memberDir, "main.vault")
    private val sharedQuickFile = File(memberDir, "quick.bin")
    private val packageFile = File(memberDir, "package.bin")
    private val activityFile = File(dir, "activity.bin")
    private val usesFile = File(dir, "uses.bin")
    private val lockedRecentFile = File(dir, "locked-recent.bin")
    private val appLinksFile = File(dir, "app-links.bin")
    private val blobsDir = File(dir, "blobs")
    private val mainRosterFile = File(dir, "main.roster")
    private val mainLogFile = File(dir, "main.log")
    private val inboxLogFile = File(dir, "inbox.log")
    private val peerActivityFile = File(dir, "activity-peers.json")
    private val lockedBotsFile = File(dir, "locked-bots.bin")
    private val lockedGrantsFile = File(dir, "locked-grants.json")
    private val devicePackageFile = File(dir, "device.bin")
    private val inboxDoneFile = File(dir, "inbox-done.txt")
    private val peersFile = File(dir, "peers.json")
    private val ownerKeysFile = File(dir, "owner-keys.json")
    private val waitingShareFile = File(memberDir, "waiting.bin")

    // The single vault of earlier versions; state.json was its commit marker.

    /** An inbox item's unsynced note: the item's name with this after it. */
    private val NOTE = ".note"
    private val META = ".meta"
    private val NOTES = ".notes"

    private fun randomName() = hex(ByteArray(16).also { SecureRandom().nextBytes(it) })

    /** Whole file or nothing: written beside [file], synced, then renamed over it. */
    private fun write(file: File, bytes: ByteArray) {
        val tmp = File(dir, randomName() + ".tmp")
        tmp.outputStream().use { it.write(bytes); it.fd.sync() }
        if (!tmp.renameTo(file)) { tmp.delete(); throw IOException("rename") }
    }

    /**
     * Makes every slot file look equally recent. Fillers are written once and a
     * vault's slot on every change, so times (and inode numbers, which count up)
     * would single out the real vault's slot and its decoy vault's, and say when
     * each was last used. So after any change, and at every unlock (real or
     * decoy), each file is written again in a random order and all get one
     * modification time, the quick store with them. What a second copy from
     * another time shows is unchanged (docs/SPEC.md issue 20).
     */
    private fun levelLocked() {
        // Every home in one pass, so file times do not say which home was used.
        val now = System.currentTimeMillis()
        (siblings().takeIf { it.isNotEmpty() } ?: listOf(this)).forEach { it.levelOwn(now) }
    }

    private fun levelOwn(now: Long) {
        val files = slots.listFiles().orEmpty().filter { it.isFile }
        for (f in files.shuffled(SecureRandom())) try { write(f, f.readBytes()) } catch (e: IOException) {}
        files.forEach { it.setLastModified(now) }
        slots.setLastModified(now)
        if (quickFile.isFile) {
            try { write(quickFile, quickFile.readBytes()) } catch (e: IOException) {}
            quickFile.setLastModified(now)
        }
        // A real unlock may write the box (the decoy's key and logins), a decoy unlock never: so it is levelled too.
        // A real unlock empties the uses (logins copied while locked), a decoy unlock never: levelled too.
        // A real unlock writes the log copy and empties the inbox log, a decoy unlock never: levelled too.
        // Only a real unlock writes the decoy's quick store: levelled too.
        for (f in listOf(decoyQuickFile, activityFile, usesFile, lockedRecentFile, appLinksFile, mainLogFile, inboxLogFile, peerActivityFile, lockedBotsFile, lockedGrantsFile)) if (f.isFile) {
            try { write(f, f.readBytes()) } catch (e: IOException) {}
            f.setLastModified(now)
        }
    }

    override fun level() = locked { levelLocked() }

    private fun put(file: File, bytes: ByteArray?) {
        if (bytes == null) file.delete() else write(file, bytes)
    }

    override fun hasSlots(): Boolean = locked { slots.isDirectory }
    override fun slotNames(): List<String> = locked { slots.listFiles().orEmpty().filter { it.isFile && !it.name.endsWith(".tmp") }.map { it.name } }

    private val noVault get() = File(dir, "no-vault")
    override fun noVaultMark(): Boolean = locked { noVault.exists() }
    override fun setNoVaultMark(on: Boolean) { locked { if (on) noVault.writeBytes(ByteArray(0)) else noVault.delete() } }
    private val unopenedFile get() = File(dir, "unopened")
    override fun unopened(): Boolean = locked { unopenedFile.exists() }
    override fun setUnopened(on: Boolean) { locked { if (on) { if (dir.isDirectory) unopenedFile.writeBytes(ByteArray(0)) } else unopenedFile.delete() } }
    override fun hasShared(): Boolean = locked { memberDir.list()?.isNotEmpty() == true }

    override fun createSlots(files: Map<String, ByteArray>) { locked {
        if (slots.isDirectory) return
        val tmp = File(dir, randomName() + ".tmp")
        tmp.mkdirs()
        files.forEach { (tag, blob) -> File(tmp, tag).outputStream().use { it.write(blob); it.fd.sync() } }
        if (!tmp.renameTo(slots)) { tmp.deleteRecursively(); throw IOException("rename") }
    } }

    override fun readSlot(tag: String): ByteArray? = locked { File(slots, tag).takeIf { it.isFile }?.readBytes() }

    override fun writeSlot(tag: String, blob: ByteArray) { locked {
        write(File(slots, tag), blob)
        levelLocked()
    } }

    override fun deleteSlot(tag: String) { locked { File(slots, tag).delete(); levelLocked() } }

    override fun deleteAllSlots() { locked {
        // Renamed away first, so a cut-short delete leaves no half-empty slots directory
        // (a leftover *.tmp is removed at the next start).
        if (!slots.isDirectory) return
        val tmp = File(dir, randomName() + ".tmp")
        if (slots.renameTo(tmp)) tmp.deleteRecursively() else slots.deleteRecursively()
    } }

    override fun loadMain(): ByteArray? = locked { mainFile.takeIf { it.isFile }?.readBytes() }

    override fun saveMain(vault: ByteArray?) = locked { put(mainFile, vault) }

    override fun loadQuick(): ByteArray? = locked { quickFile.takeIf { it.isFile }?.readBytes() }

    override fun saveQuick(bytes: ByteArray?) { locked {
        put(quickFile, bytes)
        levelLocked()
    } }

    override fun loadQuickMemo(): ByteArray? = locked { quickMemoFile.takeIf { it.isFile }?.readBytes() }

    override fun saveQuickMemo(bytes: ByteArray?) = locked { put(quickMemoFile, bytes) }

    override fun loadDecoyQuick(): ByteArray? = locked { decoyQuickFile.takeIf { it.isFile }?.readBytes() }

    override fun saveDecoyQuick(bytes: ByteArray?) = locked { put(decoyQuickFile, bytes) }

    // Passkeys the system lists: in the clear by design (the user sees them
    // in the browser's sign-in sheet), so not levelled with the slots.
    override fun loadPasskeys(): ByteArray? = locked { passkeysFile.takeIf { it.isFile }?.readBytes() }

    override fun savePasskeys(bytes: ByteArray?) = locked { put(passkeysFile, bytes) }

    override val keepsActivity: Boolean get() = true

    override fun loadActivity(): ByteArray? = locked { activityFile.takeIf { it.isFile }?.readBytes() }

    override fun saveActivity(bytes: ByteArray?) = locked { put(activityFile, bytes) }
    override fun loadUses(): ByteArray? = usesFile.takeIf { it.isFile }?.readBytes()
    override fun saveUses(bytes: ByteArray?) = put(usesFile, bytes)
    override fun loadLockedRecent(): ByteArray? = lockedRecentFile.takeIf { it.isFile }?.readBytes()
    override fun saveLockedRecent(bytes: ByteArray?) = put(lockedRecentFile, bytes)
    override fun loadAppLinks(): ByteArray? = appLinksFile.takeIf { it.isFile }?.readBytes()
    override fun saveAppLinks(bytes: ByteArray?) = put(appLinksFile, bytes)

    override fun loadMembership(): ByteArray? = locked { memberFile.takeIf { it.isFile }?.readBytes() }

    override fun saveMembership(bytes: ByteArray?) = locked { put(memberFile, bytes) }

    private fun putShared(file: File, bytes: ByteArray?) {
        if (bytes != null) memberDir.mkdirs()
        put(file, bytes)
    }

    override fun loadShared(): ByteArray? = locked { sharedFile.takeIf { it.isFile }?.readBytes() }

    override fun saveShared(vault: ByteArray?) = locked { putShared(sharedFile, vault) }

    override fun loadSharedQuick(): ByteArray? = locked { sharedQuickFile.takeIf { it.isFile }?.readBytes() }

    override fun saveSharedQuick(bytes: ByteArray?) = locked { putShared(sharedQuickFile, bytes) }

    override fun loadPackage(): ByteArray? = locked { packageFile.takeIf { it.isFile }?.readBytes() }

    override fun savePackage(bytes: ByteArray?) = locked { putShared(packageFile, bytes) }

    override fun loadMainRoster(): ByteArray? = locked { mainRosterFile.takeIf { it.isFile }?.readBytes() }

    override fun saveMainRoster(bytes: ByteArray?) = locked { put(mainRosterFile, bytes) }

    override fun loadMainLog(): ByteArray? = locked { mainLogFile.takeIf { it.isFile }?.readBytes() }

    override fun saveMainLog(bytes: ByteArray?) = locked { put(mainLogFile, bytes) }

    override fun loadInboxLog(): ByteArray? = locked { inboxLogFile.takeIf { it.isFile }?.readBytes() }

    override fun saveInboxLog(bytes: ByteArray?) = locked { put(inboxLogFile, bytes) }
    override fun loadPeerActivity(): ByteArray? = peerActivityFile.takeIf { it.isFile }?.readBytes()
    override fun savePeerActivity(bytes: ByteArray?) = put(peerActivityFile, bytes)
    override fun loadLockedBots(): ByteArray? = locked { lockedBotsFile.takeIf { it.isFile }?.readBytes() }
    override fun saveLockedBots(bytes: ByteArray?) = locked { put(lockedBotsFile, bytes) }
    override fun loadLockedGrants(): ByteArray? = locked { lockedGrantsFile.takeIf { it.isFile }?.readBytes() }
    override fun saveLockedGrants(bytes: ByteArray?) = locked { put(lockedGrantsFile, bytes) }

    // The network identity is the device's, kept once at the root.
    override fun loadTailcat(): ByteArray? = device.loadTailcat()

    override fun saveTailcat(bytes: ByteArray?) = device.saveTailcat(bytes)

    override fun loadDevicePackage(): ByteArray? = locked { devicePackageFile.takeIf { it.isFile }?.readBytes() }

    override fun saveDevicePackage(bytes: ByteArray?) = locked { put(devicePackageFile, bytes) }

    override fun loadWaitingShare(): ByteArray? = locked { waitingShareFile.takeIf { it.isFile }?.readBytes() }

    override fun saveWaitingShare(bytes: ByteArray?) = locked { putShared(waitingShareFile, bytes) }

    override fun inbox(): Map<String, ByteArray> = locked {
        inboxDir.listFiles().orEmpty().filter { it.isFile && !it.name.endsWith(NOTE) && !it.name.endsWith(META) && !it.name.endsWith(NOTES) && !it.name.endsWith(".tmp") }
            .associate { it.name to it.readBytes() }
    }

    override fun addInbox(item: ByteArray) = addInbox(item, null)

    /** The note is the item's name with ".note": written, listed and removed with it. */
    override fun addInbox(item: ByteArray, note: ByteArray?) = locked { addInbox(item, note, null) }

    /** The meta is the item's name with ".meta", written first (the item's listing must find it), removed with it. */
    override fun addInbox(item: ByteArray, note: ByteArray?, meta: ByteArray?) = locked { addInbox(item, note, meta, null) }

    /** The notes for other devices are the item's name with ".notes", written after it, removed with it. */
    override fun addInbox(item: ByteArray, note: ByteArray?, meta: ByteArray?, peerNotes: ByteArray?) { locked {
        inboxDir.mkdirs()
        val name = randomName()
        if (meta != null) write(File(inboxDir, name + META), meta)
        write(File(inboxDir, name), item)
        // The save stands without its notes.
        if (note != null) try { write(File(inboxDir, name + NOTE), note) } catch (_: Exception) {}
        if (peerNotes != null) try { write(File(inboxDir, name + NOTES), peerNotes) } catch (_: Exception) {}
    } }

    override fun inboxPeerNotes(): Map<String, ByteArray> = locked {
        inboxDir.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(NOTES) && File(inboxDir, it.name.removeSuffix(NOTES)).isFile }
            .associate { it.name.removeSuffix(NOTES) to it.readBytes() }
    }

    override fun loadPeers(): ByteArray? = locked { peersFile.takeIf { it.isFile }?.readBytes() }

    override fun savePeers(bytes: ByteArray?) = locked { put(peersFile, bytes) }

    override fun loadOwnerKeys(): ByteArray? = locked { ownerKeysFile.takeIf { it.isFile }?.readBytes() }

    override fun saveOwnerKeys(bytes: ByteArray?) = locked { put(ownerKeysFile, bytes) }

    override fun inboxMeta(): Map<String, ByteArray> = locked {
        inboxDir.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(META) && File(inboxDir, it.name.removeSuffix(META)).isFile }
            .associate { it.name.removeSuffix(META) to it.readBytes() }
    }

    override fun loadInboxDone(): ByteArray? = locked { inboxDoneFile.takeIf { it.isFile }?.readBytes() }

    override fun saveInboxDone(bytes: ByteArray?) = locked { put(inboxDoneFile, bytes) }

    override fun removeInbox(id: String) { locked {
        File(inboxDir, id).delete()
        File(inboxDir, id + NOTE).delete()
        File(inboxDir, id + META).delete()
        File(inboxDir, id + NOTES).delete()
    } }

    /** Notes whose item is still there; a lone note is ignored. */
    override fun inboxNotes(): Map<String, ByteArray> = locked {
        inboxDir.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(NOTE) && File(inboxDir, it.name.removeSuffix(NOTE)).isFile }
            .associate { it.name.removeSuffix(NOTE) to it.readBytes() }
    }

    override fun inboxTime(id: String): Long = File(inboxDir, id).lastModified()

    /** Blob ids come from other devices: one that is not 64 hex characters never becomes a path. */
    private fun blobFile(id: String): File {
        require(isFileBlobId(id)) { "not a blob id" }
        return File(blobsDir, id)
    }

    // Blobs are not under the store's lock: each is written whole (tmp, then
    // rename), and a 16 MiB write must not hold up the slots and the quick store.
    override fun hasBlob(id: String): Boolean = blobFile(id).isFile

    override fun readBlob(id: String): ByteArray? = blobFile(id).takeIf { it.isFile }?.readBytes()

    override fun writeBlob(id: String, blob: ByteArray) {
        val file = blobFile(id)
        blobsDir.mkdirs()
        write(file, blob)
    }

    override fun deleteBlob(id: String) { blobFile(id).delete() }

    override fun deleteAllBlobs() { blobsDir.listFiles().orEmpty().forEach { it.delete() } }

    // The files shared with this device ("Files for a member"): member/blobs/,
    // in the app's own container like the blob store, and never mixed with it.
    private val memberBlobsDir = File(memberDir, "blobs")

    override fun memberBlobs(): List<String> = memberBlobsDir.listFiles().orEmpty().filter { it.isFile }.map { it.name }

    override fun readMemberBlob(id: String): ByteArray? {
        require(isFileBlobId(id)) { "not a blob id" }
        return File(memberBlobsDir, id).takeIf { it.isFile }?.readBytes()
    }

    override fun writeMemberBlob(id: String, blob: ByteArray) {
        require(isFileBlobId(id)) { "not a blob id" }
        memberBlobsDir.mkdirs()
        write(File(memberBlobsDir, id), blob)
    }

    /** Only a name its own listing gave, or a blob id: never a path. */
    override fun deleteMemberBlob(name: String) {
        memberBlobsDir.listFiles().orEmpty().firstOrNull { it.isFile && it.name == name }?.delete()
    }

    /**
     * The daily reminder (APP-PROTOCOL.md "Daily reminder"): when each save
     * waiting for this home's vault was queued (ms), or empty with no vault
     * or with a membership. See [HomeDirs.unsyncedSaves].
     */
    companion object {
        internal fun unsyncedSaves(dir: File): List<Long> {
            if (File(dir, "member.json").isFile) return emptyList()
            val main = File(dir, "main.vault").takeIf { it.isFile }?.readBytes() ?: return emptyList()
            // The same test as the locked home's count (Vaults.unsyncedCount); a note is not an item.
            // A copy carried for another device ("carried" in its .meta) is not this device's save.
            return File(dir, "inbox").listFiles().orEmpty().filter { it.isFile && !it.name.endsWith(".note") && !it.name.endsWith(".meta") && !it.name.endsWith(".notes") && !it.name.endsWith(".tmp") }
                .filter { m -> File(m.path + ".meta").let { !it.isFile || com.vulti.engine.InboxMeta.from(it.readBytes())?.carried != true } }.mapNotNull { f ->
                // Not readNBytes: it is API 33, and this runs on Android 12.
                val head = try {
                    f.inputStream().use {
                        val b = ByteArray(8)
                        var n = 0
                        while (n < 8) { val r = it.read(b, n, 8 - n); if (r < 0) break; n += r }
                        b.copyOf(n)
                    }
                } catch (e: IOException) { null }
                if (head != null && com.vulti.engine.Vaults.isUnsynced(head, main)) f.lastModified() else null
            }
        }
    }
}

/**
 * The app's root (`noBackupFilesDir/vulti`) and the homes under it
 * (APP-PROTOCOL.md "Homes"): `homes/0`, `homes/1`, `front`, and what the
 * device keeps once (`tailcat.json`). One per process ([of]).
 */
class HomeDirs internal constructor(private val root: File) : com.vulti.engine.HomeFiles, com.vulti.engine.TailcatStore {
    private val lock = Any()
    private val homes = File(root, com.vulti.engine.HomeNames.HOMES)
    private val stores = HashMap<Int, FileStore>()
    private val tailcatFile = File(root, "tailcat.json")
    private val frontFile = File(root, com.vulti.engine.HomeNames.FRONT)

    private fun dir(home: Int) = File(homes, home.toString())
    private fun check(home: Int) = require(home == 0 || home == 1) { "not a home" }

    private fun write(file: File, bytes: ByteArray) {
        val tmp = File(file.parentFile, hex(ByteArray(16).also { SecureRandom().nextBytes(it) }) + ".tmp")
        tmp.outputStream().use { it.write(bytes); it.fd.sync() }
        if (!tmp.renameTo(file)) { tmp.delete(); throw IOException("rename") }
    }

    override fun loadTailcat(): ByteArray? = synchronized(lock) { tailcatFile.takeIf { it.isFile }?.readBytes() }
    override fun saveTailcat(bytes: ByteArray?) = synchronized(lock) { if (bytes == null) { tailcatFile.delete(); Unit } else write(tailcatFile, bytes) }

    private val movedMark = File(homes, com.vulti.engine.HomeNames.MOVED)
    private val removing = File(homes, com.vulti.engine.HomeNames.REMOVING)

    override fun moveIn() = synchronized(lock) {
        root.mkdirs()
        root.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }.forEach { it.deleteRecursively() }
        homes.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }.forEach { it.deleteRecursively() }
        // A delete that was cut short.
        finishRemoval()
        // The move runs to its end once on a root. After it, what is still at the root is never moved
        // into a home, nor read as one.
        if (movedMark.exists()) return@synchronized
        val waiting = com.vulti.engine.HomeNames.PER_HOME.map { File(root, it) }.filter { it.exists() }
        var failed = false
        if (waiting.isNotEmpty()) {
            // (Made only for something to move: a device whose one vault is in homes/1 gets no empty homes/0.)
            val zero = dir(0)
            zero.mkdirs()
            if (!zero.isDirectory) failed = true
            // (A `slots` that is not a directory is not moved: storage is unread, see [stuck] and [setAside].)
            else for (f in waiting) if ((f.name != "slots" || f.isDirectory) && !moveInto(f, File(zero, f.name))) failed = true
        }
        // A move that failed (a locked device) is not marked: the next start, or Try again, runs it again.
        // A name left because the home has it is not a failure.
        if (failed) throw IOException("move")
        homes.mkdirs()
        write(movedMark, ByteArray(0))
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
        if (!removing.exists()) return
        val note = try { removing.readText().trim().split(" ") } catch (e: Exception) { emptyList() }
        val n = note.getOrNull(0)?.toIntOrNull()
        val id = note.getOrNull(1).orEmpty()
        if (note.size != 2 || n == null || (n != 0 && n != 1) || id.isEmpty() || !id.all { it in "0123456789abcdef" }) { removing.delete(); return }
        val d = dir(n)
        if (d.exists() && (try { File(d, com.vulti.engine.HomeNames.REMOVING).readText().trim() } catch (e: Exception) { null }) != id) {
            // Not the folder that was being removed: a home made under that number since. Nothing of it is touched.
            removing.delete(); return
        }
        if (clear(n)) removing.delete()
    }

    /** Removes home [n]'s folder and, with home 0, what an earlier version left at the root. True: nothing of it is left. */
    private fun clear(n: Int): Boolean {
        val d = dir(n)
        val gone = arrayListOf(d)
        if (n == 0) {
            gone += com.vulti.engine.HomeNames.PER_HOME.map { File(root, it) }
            gone += root.listFiles().orEmpty().filter { it.name == com.vulti.engine.HomeNames.ASIDE || it.name.startsWith(com.vulti.engine.HomeNames.ASIDE + ".") }
            try { write(movedMark, ByteArray(0)) } catch (e: Exception) { /* written at the next start */ }
        }
        var done = true
        // (The folder's id goes last: what is left of it after a cut-short removal is still known as the doomed one.)
        if (d.exists()) {
            d.listFiles().orEmpty().filter { it.name != com.vulti.engine.HomeNames.REMOVING }.forEach { it.deleteRecursively() }
            if (d.list().orEmpty().any { it != com.vulti.engine.HomeNames.REMOVING }) done = false else { d.deleteRecursively(); if (d.exists()) done = false }
        }
        for (f in gone.drop(1)) if (f.exists()) { f.deleteRecursively(); if (f.exists()) done = false }
        return done
    }

    /** The removal note names [home], and its folder holds the note's id. */
    private fun doomed(home: Int): Boolean = try {
        val note = removing.takeIf { it.exists() }?.readText()?.trim()?.split(" ")
        note != null && note.size == 2 && note[0] == home.toString() && note[1].isNotEmpty() &&
            File(dir(home), com.vulti.engine.HomeNames.REMOVING).takeIf { it.isFile }?.readText()?.trim() == note[1]
    } catch (e: Exception) { false }

    override fun made(home: Int) = synchronized(lock) {
        // What is left of the folder that was being removed goes first, if it can: the new home starts with nothing of it.
        if (doomed(home)) try { stores.remove(home); dir(home).deleteRecursively() } catch (e: Exception) {}
        try {
            if (removing.exists() && removing.readText().trim().split(" ").firstOrNull() == home.toString()) removing.delete()
        } catch (e: Exception) { try { removing.delete() } catch (e2: Exception) {} }
        Unit
    }

    override fun canSetAside(): Boolean = synchronized(lock) { movedMark.exists() && stuck() }

    override fun setAside(): Boolean = synchronized(lock) {
        if (!movedMark.exists()) return@synchronized false
        val slots = File(root, "slots")
        if (!slots.exists()) return@synchronized true
        var to = File(root, com.vulti.engine.HomeNames.ASIDE)
        var n = 1
        while (to.exists()) { n++; to = File(root, com.vulti.engine.HomeNames.ASIDE + "." + n) }
        slots.renameTo(to)
    }

    /**
     * [from] (at the root) into [to] (in homes/0). Nothing of [from] is ever
     * deleted or replaced: with no [to] it is renamed there; two directories
     * are merged child by child, a child both have staying where it is, and
     * [from] goes only once it is empty; a plain file on either side with
     * [to] there stays. False: a rename failed.
     */
    private fun moveInto(from: File, to: File): Boolean {
        if (!to.exists()) return from.renameTo(to)
        if (!from.isDirectory || !to.isDirectory) return true
        var ok = true
        for (child in from.listFiles().orEmpty()) if (!moveInto(child, File(to, child.name))) ok = false
        if (from.list().isNullOrEmpty()) from.delete()
        return ok
    }

    override fun stuck(): Boolean = synchronized(lock) {
        val slots = File(root, "slots")
        if (!slots.exists()) return@synchronized false
        // Not a directory, or one that cannot be listed: unread.
        if (!slots.isDirectory) return@synchronized true
        fun holds(d: File): Boolean {
            val all = d.listFiles() ?: return true
            return all.any { if (it.isDirectory) holds(it) else true }
        }
        holds(slots)
    }

    override fun has(home: Int): Boolean = synchronized(lock) {
        check(home)
        val d = dir(home)
        // (A folder whose removal is noted and not finished is no home: what is left of it is on its way out.)
        d.isDirectory && !doomed(home) && (File(d, "slots").exists() || File(d, com.vulti.engine.HomeNames.NEW).exists())
    }

    override fun open(home: Int): DeviceStore = synchronized(lock) {
        check(home)
        stores.getOrPut(home) { FileStore(dir(home), lock, this) { synchronized(lock) { stores.values.toList() } } }
    }

    override fun remove(home: Int): Boolean = synchronized(lock) {
        check(home)
        // (A store made for it keeps its path: no folder is renamed, so that path never names another home's files.)
        stores.remove(home)
        homes.mkdirs()
        fun note() = try { note(home); finishRemoval(); true } catch (e: Exception) { false }
        // No room to write what is being done (a full disk): it is removed now all the same, as the
        // person just confirmed. That makes room, so what would not go is noted after it, for a start.
        if (!note() && !clear(home)) note()
        !dir(home).exists() && !(removing.exists() && home == 0)
    }

    private fun note(home: Int) {
        // What is being done, so a start finishes it: an id in the doomed folder, and the note that names both.
        val id = hex(ByteArray(16).also { SecureRandom().nextBytes(it) })
        if (dir(home).isDirectory) write(File(dir(home), com.vulti.engine.HomeNames.REMOVING), id.toByteArray())
        write(removing, "$home $id".toByteArray())
    }

    override fun drop(home: Int) = synchronized(lock) {
        check(home)
        stores.remove(home)
        val d = dir(home)
        if (d.exists()) { d.deleteRecursively(); if (d.exists()) throw IOException("remove") }
        Unit
    }

    override fun loadFront(): ByteArray? = synchronized(lock) { frontFile.takeIf { it.isFile }?.readBytes() }
    override fun saveFront(bytes: ByteArray) = synchronized(lock) { write(frontFile, bytes) }

    override fun loadInfo(home: Int): ByteArray? = synchronized(lock) { check(home); File(dir(home), com.vulti.engine.HomeNames.INFO).takeIf { it.isFile }?.readBytes() }
    override fun saveInfo(home: Int, bytes: ByteArray) = synchronized(lock) { check(home); dir(home).mkdirs(); write(File(dir(home), com.vulti.engine.HomeNames.INFO), bytes) }

    override fun isNew(home: Int): Boolean = synchronized(lock) { check(home); File(dir(home), com.vulti.engine.HomeNames.NEW).exists() }
    override fun setNew(home: Int, on: Boolean) = synchronized(lock) {
        check(home)
        val f = File(dir(home), com.vulti.engine.HomeNames.NEW)
        if (on) { dir(home).mkdirs(); f.writeBytes(ByteArray(0)) } else f.delete()
        Unit
    }
    override fun noteFillers(home: Int, names: List<String>) = synchronized(lock) {
        check(home)
        write(File(dir(home), com.vulti.engine.HomeNames.NEW), names.joinToString("\n").toByteArray())
    }
    override fun newFillers(home: Int): List<String>? = synchronized(lock) {
        check(home)
        try { File(dir(home), com.vulti.engine.HomeNames.NEW).takeIf { it.isFile }?.readText()?.lines()?.filter { it.isNotEmpty() }?.takeIf { it.isNotEmpty() } }
        catch (e: Exception) { null }
    }

    companion object {
        private var one: HomeDirs? = null

        fun root(context: Context): File = File(context.noBackupFilesDir, "vulti")

        /** The process's one. */
        @Synchronized fun of(context: Context): HomeDirs = one ?: HomeDirs(root(context)).also {
            one = it
            File(context.cacheDir, "incoming").deleteRecursively()
        }

        /**
         * The daily reminder: when each save waiting for a vault of this
         * device was queued (ms), every home counted. Reads only
         * main.vault, member.json and the inbox of each home, outside the
         * slots; opens nothing, so it needs no approval and no key, and makes
         * no store (whose start tidies files). A device that has not moved
         * in yet (the app has not started since the update) is read at its
         * root.
         */
        fun unsyncedSaves(context: Context): List<Long> {
            val root = root(context)
            val homes = File(root, com.vulti.engine.HomeNames.HOMES)
            if (!homes.isDirectory) return FileStore.unsyncedSaves(root)
            return listOf(0, 1).map { File(homes, it.toString()) }
                .filter { it.isDirectory && File(it, "slots").exists() && !File(it, com.vulti.engine.HomeNames.NEW).exists() }
                .flatMap { FileStore.unsyncedSaves(it) }
        }
    }
}
