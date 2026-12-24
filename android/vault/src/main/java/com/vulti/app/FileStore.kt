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

class FileStore(context: Context) : DeviceStore {
    private val dir = File(context.noBackupFilesDir, "vulti").apply {
        mkdirs()
        // Half-written files from a write that was cut short.
        listFiles().orEmpty().filter { it.name.endsWith(".tmp") }.forEach { it.deleteRecursively() }
        // Drops were tried in December 2026, after 0.1.12, and removed: the files they left go.
        File(this, "drops").deleteRecursively()
        File(this, "member/drops").deleteRecursively()
        File(context.cacheDir, "incoming").deleteRecursively()
    }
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
    private val devicePackageFile = File(dir, "device.bin")
    private val inboxDoneFile = File(dir, "inbox-done.txt")
    private val peersFile = File(dir, "peers.json")
    private val ownerKeysFile = File(dir, "owner-keys.json")
    private val waitingShareFile = File(memberDir, "waiting.bin")
    private val tailcatFile = File(dir, "tailcat.json")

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
        val files = slots.listFiles().orEmpty().filter { it.isFile }
        for (f in files.shuffled(SecureRandom())) try { write(f, f.readBytes()) } catch (e: IOException) {}
        val now = System.currentTimeMillis()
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
        for (f in listOf(decoyQuickFile, activityFile, usesFile, lockedRecentFile, appLinksFile, mainLogFile, inboxLogFile, peerActivityFile)) if (f.isFile) {
            try { write(f, f.readBytes()) } catch (e: IOException) {}
            f.setLastModified(now)
        }
    }

    @Synchronized
    override fun level() = levelLocked()

    private fun put(file: File, bytes: ByteArray?) {
        if (bytes == null) file.delete() else write(file, bytes)
    }

    @Synchronized
    override fun hasSlots(): Boolean = slots.isDirectory

    private val noVault get() = File(dir, "no-vault")
    @Synchronized override fun noVaultMark(): Boolean = noVault.exists()
    @Synchronized override fun setNoVaultMark(on: Boolean) { if (on) noVault.writeBytes(ByteArray(0)) else noVault.delete() }

    @Synchronized
    override fun createSlots(files: Map<String, ByteArray>) {
        if (slots.isDirectory) return
        val tmp = File(dir, randomName() + ".tmp")
        tmp.mkdirs()
        files.forEach { (tag, blob) -> File(tmp, tag).outputStream().use { it.write(blob); it.fd.sync() } }
        if (!tmp.renameTo(slots)) { tmp.deleteRecursively(); throw IOException("rename") }
    }

    @Synchronized
    override fun readSlot(tag: String): ByteArray? = File(slots, tag).takeIf { it.isFile }?.readBytes()

    @Synchronized
    override fun writeSlot(tag: String, blob: ByteArray) {
        write(File(slots, tag), blob)
        levelLocked()
    }

    @Synchronized
    override fun deleteSlot(tag: String) { File(slots, tag).delete(); levelLocked() }

    @Synchronized
    override fun deleteAllSlots() {
        // Renamed away first, so a cut-short delete leaves no half-empty slots directory
        // (a leftover *.tmp is removed at the next start).
        if (!slots.isDirectory) return
        val tmp = File(dir, randomName() + ".tmp")
        if (slots.renameTo(tmp)) tmp.deleteRecursively() else slots.deleteRecursively()
    }

    @Synchronized
    override fun loadMain(): ByteArray? = mainFile.takeIf { it.isFile }?.readBytes()

    @Synchronized
    override fun saveMain(vault: ByteArray?) = put(mainFile, vault)

    @Synchronized
    override fun loadQuick(): ByteArray? = quickFile.takeIf { it.isFile }?.readBytes()

    @Synchronized
    override fun saveQuick(bytes: ByteArray?) {
        put(quickFile, bytes)
        levelLocked()
    }

    @Synchronized
    override fun loadQuickMemo(): ByteArray? = quickMemoFile.takeIf { it.isFile }?.readBytes()

    @Synchronized
    override fun saveQuickMemo(bytes: ByteArray?) = put(quickMemoFile, bytes)

    @Synchronized
    override fun loadDecoyQuick(): ByteArray? = decoyQuickFile.takeIf { it.isFile }?.readBytes()

    @Synchronized
    override fun saveDecoyQuick(bytes: ByteArray?) = put(decoyQuickFile, bytes)

    // Passkeys the system lists: in the clear by design (the user sees them
    // in the browser's sign-in sheet), so not levelled with the slots.
    @Synchronized
    override fun loadPasskeys(): ByteArray? = passkeysFile.takeIf { it.isFile }?.readBytes()

    @Synchronized
    override fun savePasskeys(bytes: ByteArray?) = put(passkeysFile, bytes)

    override val keepsActivity: Boolean get() = true

    @Synchronized
    override fun loadActivity(): ByteArray? = activityFile.takeIf { it.isFile }?.readBytes()

    @Synchronized
    override fun saveActivity(bytes: ByteArray?) = put(activityFile, bytes)
    override fun loadUses(): ByteArray? = usesFile.takeIf { it.isFile }?.readBytes()
    override fun saveUses(bytes: ByteArray?) = put(usesFile, bytes)
    override fun loadLockedRecent(): ByteArray? = lockedRecentFile.takeIf { it.isFile }?.readBytes()
    override fun saveLockedRecent(bytes: ByteArray?) = put(lockedRecentFile, bytes)
    override fun loadAppLinks(): ByteArray? = appLinksFile.takeIf { it.isFile }?.readBytes()
    override fun saveAppLinks(bytes: ByteArray?) = put(appLinksFile, bytes)

    @Synchronized
    override fun loadMembership(): ByteArray? = memberFile.takeIf { it.isFile }?.readBytes()

    @Synchronized
    override fun saveMembership(bytes: ByteArray?) = put(memberFile, bytes)

    private fun putShared(file: File, bytes: ByteArray?) {
        if (bytes != null) memberDir.mkdirs()
        put(file, bytes)
    }

    @Synchronized
    override fun loadShared(): ByteArray? = sharedFile.takeIf { it.isFile }?.readBytes()

    @Synchronized
    override fun saveShared(vault: ByteArray?) = putShared(sharedFile, vault)

    @Synchronized
    override fun loadSharedQuick(): ByteArray? = sharedQuickFile.takeIf { it.isFile }?.readBytes()

    @Synchronized
    override fun saveSharedQuick(bytes: ByteArray?) = putShared(sharedQuickFile, bytes)

    @Synchronized
    override fun loadPackage(): ByteArray? = packageFile.takeIf { it.isFile }?.readBytes()

    @Synchronized
    override fun savePackage(bytes: ByteArray?) = putShared(packageFile, bytes)

    @Synchronized
    override fun loadMainRoster(): ByteArray? = mainRosterFile.takeIf { it.isFile }?.readBytes()

    @Synchronized
    override fun saveMainRoster(bytes: ByteArray?) = put(mainRosterFile, bytes)

    @Synchronized
    override fun loadMainLog(): ByteArray? = mainLogFile.takeIf { it.isFile }?.readBytes()

    @Synchronized
    override fun saveMainLog(bytes: ByteArray?) = put(mainLogFile, bytes)

    @Synchronized
    override fun loadInboxLog(): ByteArray? = inboxLogFile.takeIf { it.isFile }?.readBytes()

    @Synchronized
    override fun saveInboxLog(bytes: ByteArray?) = put(inboxLogFile, bytes)
    override fun loadPeerActivity(): ByteArray? = peerActivityFile.takeIf { it.isFile }?.readBytes()
    override fun savePeerActivity(bytes: ByteArray?) = put(peerActivityFile, bytes)

    @Synchronized
    override fun loadTailcat(): ByteArray? = tailcatFile.takeIf { it.isFile }?.readBytes()

    @Synchronized
    override fun saveTailcat(bytes: ByteArray?) = put(tailcatFile, bytes)

    @Synchronized
    override fun loadDevicePackage(): ByteArray? = devicePackageFile.takeIf { it.isFile }?.readBytes()

    @Synchronized
    override fun saveDevicePackage(bytes: ByteArray?) = put(devicePackageFile, bytes)

    @Synchronized
    override fun loadWaitingShare(): ByteArray? = waitingShareFile.takeIf { it.isFile }?.readBytes()

    @Synchronized
    override fun saveWaitingShare(bytes: ByteArray?) = putShared(waitingShareFile, bytes)

    @Synchronized
    override fun inbox(): Map<String, ByteArray> =
        inboxDir.listFiles().orEmpty().filter { it.isFile && !it.name.endsWith(NOTE) && !it.name.endsWith(META) && !it.name.endsWith(NOTES) && !it.name.endsWith(".tmp") }
            .associate { it.name to it.readBytes() }

    override fun addInbox(item: ByteArray) = addInbox(item, null)

    /** The note is the item's name with ".note": written, listed and removed with it. */
    @Synchronized
    override fun addInbox(item: ByteArray, note: ByteArray?) = addInbox(item, note, null)

    /** The meta is the item's name with ".meta", written first (the item's listing must find it), removed with it. */
    @Synchronized
    override fun addInbox(item: ByteArray, note: ByteArray?, meta: ByteArray?) = addInbox(item, note, meta, null)

    /** The notes for other devices are the item's name with ".notes", written after it, removed with it. */
    @Synchronized
    override fun addInbox(item: ByteArray, note: ByteArray?, meta: ByteArray?, peerNotes: ByteArray?) {
        inboxDir.mkdirs()
        val name = randomName()
        if (meta != null) write(File(inboxDir, name + META), meta)
        write(File(inboxDir, name), item)
        // The save stands without its notes.
        if (note != null) try { write(File(inboxDir, name + NOTE), note) } catch (_: Exception) {}
        if (peerNotes != null) try { write(File(inboxDir, name + NOTES), peerNotes) } catch (_: Exception) {}
    }

    @Synchronized
    override fun inboxPeerNotes(): Map<String, ByteArray> =
        inboxDir.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(NOTES) && File(inboxDir, it.name.removeSuffix(NOTES)).isFile }
            .associate { it.name.removeSuffix(NOTES) to it.readBytes() }

    @Synchronized
    override fun loadPeers(): ByteArray? = peersFile.takeIf { it.isFile }?.readBytes()

    @Synchronized
    override fun savePeers(bytes: ByteArray?) = put(peersFile, bytes)

    @Synchronized
    override fun loadOwnerKeys(): ByteArray? = ownerKeysFile.takeIf { it.isFile }?.readBytes()

    @Synchronized
    override fun saveOwnerKeys(bytes: ByteArray?) = put(ownerKeysFile, bytes)

    @Synchronized
    override fun inboxMeta(): Map<String, ByteArray> =
        inboxDir.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(META) && File(inboxDir, it.name.removeSuffix(META)).isFile }
            .associate { it.name.removeSuffix(META) to it.readBytes() }

    @Synchronized
    override fun loadInboxDone(): ByteArray? = inboxDoneFile.takeIf { it.isFile }?.readBytes()

    @Synchronized
    override fun saveInboxDone(bytes: ByteArray?) = put(inboxDoneFile, bytes)

    @Synchronized
    override fun removeInbox(id: String) {
        File(inboxDir, id).delete()
        File(inboxDir, id + NOTE).delete()
        File(inboxDir, id + META).delete()
        File(inboxDir, id + NOTES).delete()
    }

    /** Notes whose item is still there; a lone note is ignored. */
    @Synchronized
    override fun inboxNotes(): Map<String, ByteArray> =
        inboxDir.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(NOTE) && File(inboxDir, it.name.removeSuffix(NOTE)).isFile }
            .associate { it.name.removeSuffix(NOTE) to it.readBytes() }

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

    companion object {
        /**
         * The daily reminder (APP-PROTOCOL.md "Daily reminder"): when each save
         * waiting for the main vault was queued (ms), or empty on a device with
         * no main vault or with a membership. Reads only main.vault, member.json
         * and the inbox, outside the slots; opens nothing, so it needs no
         * approval and no key, and makes no FileStore (whose start tidies files).
         */
        fun unsyncedSaves(context: Context): List<Long> {
            val dir = File(context.noBackupFilesDir, "vulti")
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
