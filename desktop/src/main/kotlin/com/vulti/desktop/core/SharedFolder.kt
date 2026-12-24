// Other accounts on this computer (docs/APP-PROTOCOL.md "Mac accounts: the
// shared folder"; apple/Shared/Core/SharedFolder.swift and Sharing.swift):
// everything goes through Platform.sharedDir, which any account can write.
// So who owns a file (Accounts.ownerOf) is the only thing trusted about it: a
// file is used only if it is a regular file (not a link), at most 1 MiB, and
// owned by the account it must come from. The one kind of file that may be
// larger is a shared file's blob: at most maxBlobSize(), with the same checks.
//
//   people/<uid>.json             card, owned by <uid>
//   shares/<uid>/<mark>.bin       package for account <uid>, owned by the owner
//   shares/<uid>/<mark>.removed   empty: <uid> was removed, owned by the owner
//   shares/<uid>/<mark>.seen      {"v":1,"seq","at"}: what <uid> took, owned by <uid>
//   shares/<uid>/<mark>.blobs/<blob id>   a shared file's blob for <uid>, owned by the owner
//   inbox/<mark>/<random>.bin     one save, owned by a member account
package com.vulti.desktop.core

import com.vulti.desktop.platform.Accounts
import com.vulti.engine.B64
import com.vulti.engine.Json
import com.vulti.engine.MAX_SHARE_SAVE
import com.vulti.engine.ProtocolException
import com.vulti.engine.QuickTier
import com.vulti.engine.VaultSession
import com.vulti.engine.Vaults
import com.vulti.engine.hex
import com.vulti.engine.vaultMark
import com.vulti.engine.bytes
import com.vulti.engine.nowSeconds
import uniffi.vulti_ffi.SharedMember
import uniffi.vulti_ffi.fileBlobId
import uniffi.vulti_ffi.isFileBlobId
import uniffi.vulti_ffi.maxBlobSize
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.logging.Logger
import com.vulti.engine.tr

class SharedFolder(val root: Path, private val accounts: Accounts) {
    /** This account's id. */
    val uid: Long get() = accounts.currentUid

    val people: Path get() = root.resolve("people")
    fun shares(uid: Long): Path = root.resolve("shares").resolve(uid.toString())
    fun inbox(mark: String): Path = root.resolve("inbox").resolve(mark)
    fun card(uid: Long): Path = people.resolve("$uid.json")
    fun packageFile(uid: Long, mark: String): Path = shares(uid).resolve("$mark.bin")
    fun removedFile(uid: Long, mark: String): Path = shares(uid).resolve("$mark.removed")
    fun seenFile(uid: Long, mark: String): Path = shares(uid).resolve("$mark.seen")
    /** The blobs of the files shared with account [uid] ("Files for a member"): one file per blob, named by its id. */
    fun blobsDir(uid: Long, mark: String): Path = shares(uid).resolve("$mark.blobs")

    // ------------------------------------------------------------ reading

    private fun attrs(p: Path): BasicFileAttributes? = try {
        Files.readAttributes(p, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (e: Exception) {
        null
    }

    /**
     * A file's owner and bytes, if it is a regular file (not a link) of at
     * most [max] bytes: 1 MiB for every file but a shared file's blob. The
     * JVM cannot fstat what it opened, so the file is looked
     * at before and after the read and must be the same one both times (its
     * file key, size and time, and its owner): a file swapped in between is
     * not used.
     */
    fun readAny(p: Path, max: Int = MAX_FILE): Pair<Long, ByteArray>? {
        val before = attrs(p) ?: return null
        if (!before.isRegularFile || before.size() > max) return null
        val owner = accounts.ownerOf(p) ?: return null
        val data = try {
            Files.newByteChannel(p, setOf(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)).use { ch ->
                // One byte more than it said it holds: a file that grew meanwhile is not used.
                val buf = ByteBuffer.allocate(before.size().toInt() + 1)
                while (buf.hasRemaining() && ch.read(buf) >= 0) {}
                if (buf.position() > max) return null
                buf.array().copyOf(buf.position())
            }
        } catch (e: Exception) {
            return null
        }
        val after = attrs(p) ?: return null
        val same = after.isRegularFile && after.fileKey() == before.fileKey() && after.size() == before.size() &&
            after.lastModifiedTime() == before.lastModifiedTime() && after.size() == data.size.toLong()
        if (!same || accounts.ownerOf(p) != owner) return null
        return owner to data
    }

    /** The bytes of [p] if it may be used as coming from account [from]. */
    fun read(p: Path, from: Long): ByteArray? = readAny(p)?.takeIf { it.first == from }?.second

    private fun names(dir: Path): List<String> = try {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) emptyList()
        else Files.newDirectoryStream(dir).use { s -> s.map { it.fileName.toString() } }
    } catch (e: Exception) {
        emptyList()
    }

    // ------------------------------------------------------------ writing

    /**
     * The folders down to [dir], each made for every account
     * (Accounts.makeSharedDir). Refuses anything on the way that is not a
     * real folder, a link to one included.
     */
    private fun makeDirs(dir: Path) {
        var at = root
        val parts = root.relativize(dir).map { it.toString() }.filter { it.isNotEmpty() }
        for (p in listOf<String?>(null) + parts) {
            if (p != null) at = at.resolve(p)
            val a = attrs(at)
            if (a == null) { accounts.makeSharedDir(at); continue }
            if (!a.isDirectory || a.isSymbolicLink) throw ProtocolException("not a folder")
        }
        val made = attrs(dir)
        if (made == null || !made.isDirectory || made.isSymbolicLink) throw ProtocolException("not a folder")
    }

    /** [data] as [p], readable by every account: written beside it, then renamed over it. */
    fun write(data: ByteArray, p: Path) {
        makeDirs(p.parent)
        accounts.makeSharedFile(p, data)
    }

    fun remove(p: Path) { try { Files.deleteIfExists(p) } catch (e: Exception) {} }

    // ------------------------------------------------------------ cards

    /** Another account's card: its name and device key (X9.63). */
    data class Card(val uid: Long, val name: String, val key: ByteArray) {
        override fun equals(other: Any?) = other is Card && other.uid == uid && other.name == name && other.key.contentEquals(key)
        override fun hashCode() = uid.hashCode()
    }

    /** This account's card, written while it has no vault of its own (rewritten only when it changed). */
    fun writeCard(name: String, key: ByteArray) {
        val have = read(card(uid), uid)?.let { parse(it) }
        if (have != null && have["name"] == name && have["key"] == B64.encode(key) && long(have["uid"]) == uid) return
        write(Json.write(linkedMapOf("v" to 1, "uid" to uid, "name" to name, "key" to B64.encode(key))).toByteArray(), card(uid))
    }

    /** Every other account's valid card, by name. */
    fun cards(): List<Card> = names(people).mapNotNull { file ->
        val id = file.removeSuffix(".json").toLongOrNull() ?: return@mapNotNull null
        if ("$id.json" != file || id == uid || id < 0) return@mapNotNull null
        val j = read(card(id), id)?.let { parse(it) } ?: return@mapNotNull null
        if (long(j["v"]) != 1L || long(j["uid"]) != id) return@mapNotNull null
        val name = cleanName(j["name"] as? String) ?: return@mapNotNull null
        val key = try { j.bytes("key") } catch (e: Exception) { return@mapNotNull null }
        if (!isDeviceKey(key)) return@mapNotNull null
        Card(id, name, key)
    }.sortedBy { it.name.lowercase() }

    // ------------------------------------------------------------ owner

    /** The package for account [member]; any `.removed` there goes. */
    fun writePackage(sealed: ByteArray, member: Long, mark: String) {
        write(sealed, packageFile(member, mark))
        clearRemoved(member, mark)
    }

    fun clearRemoved(member: Long, mark: String) {
        val r = removedFile(member, mark)
        if (read(r, uid) != null) remove(r)
    }

    /**
     * "Files for a member": account [member]'s `<mark>.blobs/` brought in
     * line with [ids] (`sharedBlobs` that this device holds). Each blob that
     * is not there yet is written (to a temporary name there, then renamed
     * to its id); every other file in the directory is deleted. [blob]
     * gives a blob's bytes; one it cannot give is left for a later time.
     */
    fun keepBlobs(member: Long, mark: String, ids: List<String>, blob: (String) -> ByteArray?) {
        val dir = blobsDir(member, mark)
        val want = ids.filter { isFileBlobId(it) }.toSet()
        val there = names(dir)
        if (want.isEmpty() && there.isEmpty()) return
        // This account's own regular file under its blob id is the blob: it was written whole and renamed.
        val have = there.filter { n -> n in want && attrs(dir.resolve(n))?.isRegularFile == true && accounts.ownerOf(dir.resolve(n)) == uid }.toSet()
        there.filter { it !in have }.forEach { remove(dir.resolve(it)) }
        for (id in want - have) {
            val bytes = blob(id)?.takeIf { it.size.toULong() <= maxBlobSize() } ?: continue
            write(bytes, dir.resolve(id))
        }
    }

    /** [member]'s `<mark>.blobs/` directory goes, with every file in it. */
    fun removeBlobs(member: Long, mark: String) {
        val dir = blobsDir(member, mark)
        val a = attrs(dir) ?: return
        if (!a.isDirectory || a.isSymbolicLink) return
        names(dir).forEach { remove(dir.resolve(it)) }
        remove(dir)
    }

    /** [member] was removed: its package and its blobs go and the `.removed` file says so. */
    fun removeMember(member: Long, mark: String) {
        val p = packageFile(member, mark)
        if (read(p, uid) != null) remove(p)
        removeBlobs(member, mark)
        try { write(ByteArray(0), removedFile(member, mark)) } catch (e: Exception) { log.warning("share: removed: ${e::class.java.simpleName}") }
    }

    /** True if this account's package for [member] is there. */
    fun hasPackage(member: Long, mark: String): Boolean = read(packageFile(member, mark), uid) != null

    /** Accounts this account has a package of [mark] for. */
    fun packaged(mark: String): List<Long> = names(root.resolve("shares")).mapNotNull { n ->
        n.toLongOrNull()?.takeIf { it.toString() == n && hasPackage(it, mark) }
    }

    /** What [member] says it took: its `.seen` (seq, at), if the file is its own. */
    fun seen(member: Long, mark: String): Pair<Long, Long>? {
        val j = read(seenFile(member, mark), member)?.let { parse(it) } ?: return null
        if (long(j["v"]) != 1L) return null
        val seq = long(j["seq"]) ?: return null
        val at = long(j["at"]) ?: return null
        return seq to at
    }

    /** A save in the inbox: its file, the save, and its notes for the owner's devices (from `<same>.notes`; maybe none). */
    data class InboxSave(val file: Path, val save: ByteArray, val notes: Map<String, String>, val owner: Long = -1) {
        /** The save's `.notes` beside it. */
        val notesFile: Path get() = notesFor(file)
    }

    /** The saves in `inbox/<mark>/` owned by one of [members], each with its file and its `.notes` (same owner, [Vaults.memberNotes]). */
    fun inbox(mark: String, members: Set<Long>): List<InboxSave> {
        if (!isMark(mark)) return emptyList()
        val dir = inbox(mark)
        return names(dir).filter { it.endsWith(".bin") && !it.startsWith(".") }.sorted().mapNotNull { n ->
            val p = dir.resolve(n)
            val (owner, data) = readAny(p) ?: return@mapNotNull null
            if (owner !in members || data.isEmpty() || data.size > MAX_SHARE_SAVE) return@mapNotNull null
            val notes = read(notesFor(p), owner)?.takeIf { it.size <= MAX_NOTES_FILE }?.let { b ->
                parse(b)?.let { Vaults.memberNotes(it) }
            }.orEmpty()
            InboxSave(p, data, notes, owner)
        }
    }

    /** A taken save goes, and its `.notes` with it. */
    fun removeSave(s: InboxSave) {
        remove(s.file)
        remove(s.notesFile)
    }

    // ------------------------------------------------------------ member account

    /** A package in `shares/<own uid>/` from another account; [ownerName] from the system, never the file. */
    data class Offer(val owner: Long, val ownerName: String, val mark: String) {
        val id: String get() = "$owner/$mark"
    }

    fun offers(): List<Offer> = names(shares(uid)).mapNotNull { n ->
        val mark = n.removeSuffix(".bin").takeIf { n.endsWith(".bin") && isMark(it) } ?: return@mapNotNull null
        val (owner, data) = readAny(packageFile(uid, mark)) ?: return@mapNotNull null
        if (owner == uid || data.isEmpty()) return@mapNotNull null
        Offer(owner, (try { accounts.name(owner) } catch (e: Exception) { null }) ?: tr("Another account"), mark)
    }

    /** The package from [owner], if there is one that counts. */
    fun packageFrom(mark: String, owner: Long): ByteArray? = read(packageFile(uid, mark), owner)

    /**
     * A shared file's blob, read in place: `shares/<own uid>/<mark>.blobs/<id>`
     * counts only if it is a regular file, not a link, owned by [owner], at
     * most `maxBlobSize()` bytes, and its hash is its name. The caller knows
     * [id] from the package it last accepted. Null: "Not on this device yet".
     */
    fun blobFrom(mark: String, owner: Long, id: String): ByteArray? {
        if (!isMark(mark) || !isFileBlobId(id)) return null
        val bytes = readAny(blobsDir(uid, mark).resolve(id), maxBlobSize().toInt())?.takeIf { it.first == owner }?.second ?: return null
        return bytes.takeIf { fileBlobId(it) == id }
    }

    /** That blob's file is there and may be the one (owner, kind and size; its hash is checked when it is read). */
    fun hasBlobFrom(mark: String, owner: Long, id: String): Boolean {
        if (!isMark(mark) || !isFileBlobId(id)) return false
        val p = blobsDir(uid, mark).resolve(id)
        val a = attrs(p) ?: return false
        return a.isRegularFile && a.size().toULong() <= maxBlobSize() && accounts.ownerOf(p) == owner
    }

    /** The owner removed this account. */
    fun isRemoved(mark: String, owner: Long): Boolean = read(removedFile(uid, mark), owner) != null

    /** After accepting a package: what this account now holds. */
    fun writeSeen(mark: String, seq: Long, at: Long) {
        write(Json.write(linkedMapOf("v" to 1, "seq" to seq, "at" to at)).toByteArray(), seenFile(uid, mark))
    }

    /**
     * One save for the owner, in `inbox/<mark>/<rand>.bin`; its [notes] for
     * the owner's devices, if any, first, as `<rand>.notes`
     * (`{"<key id>":"<b64>"}`).
     */
    fun deliver(save: ByteArray, mark: String, notes: Map<String, String> = emptyMap()) {
        if (!isMark(mark)) throw ProtocolException("bad vault mark")
        val bin = inbox(mark).resolve(hex(ByteArray(16).also { random.nextBytes(it) }) + ".bin")
        val clean = Vaults.memberNotes(notes)
        if (clean.isNotEmpty()) write(Json.write(clean).toByteArray(Charsets.UTF_8), notesFor(bin))
        write(save, bin)
    }

    companion object {
        const val MAX_FILE = 1 shl 20
        private val log = Logger.getLogger("vulti")
        private val random = SecureRandom()

        fun isMark(s: String) = s.length == 16 && s.all { it in '0'..'9' || it in 'a'..'f' }

        /** Largest `.notes` file read: [Vaults.MAX_MEMBER_NOTES] notes of at most [Vaults.MAX_MEMBER_NOTE] characters, with room. */
        const val MAX_NOTES_FILE = 16 * 1024

        /** A save's `.notes`: the same name as its `.bin`. */
        fun notesFor(bin: Path): Path = bin.resolveSibling(bin.fileName.toString().removeSuffix(".bin") + ".notes")

        /** A P-256 public key in X9.63 form, as a member's device key must be. */
        fun isDeviceKey(key: ByteArray) = key.size == 65 && key[0] == 4.toByte()

        /** A name from a file: trimmed, no control characters, at most 64 characters. */
        fun cleanName(s: String?): String? =
            s?.filter { !it.isISOControl() }?.trim()?.take(64)?.takeIf { it.isNotEmpty() }

        private fun parse(b: ByteArray) = try { Json.parseObject(String(b, Charsets.UTF_8)) } catch (e: Exception) { null }

        /** A whole number from JSON (never a fraction). */
        private fun long(v: Any?): Long? = (v as? Number)?.takeIf { it !is Double && it !is Float }?.toLong()
    }
}

/**
 * The owner's side of the folder, for one unlocked vault (real or decoy, each
 * on its own state): "Owner (Mac, unlocked)". [from] is "Shared by" on the
 * packages: this account's name. Called on one thread (the model's io thread).
 */
class FolderOwner(val folder: SharedFolder, private val from: String, private val now: () -> Long = ::nowSeconds,
                  /** This device's quick key, public half: the packages' note keys. */
                  private val ownKey: (() -> ByteArray)? = null,
                  /** A digest as this version of Vulti makes it; a test stands in for another version's. */
                  private val digested: (String) -> String = { it }) {
    private val log = Logger.getLogger("vulti")
    private var takenIn = false

    /**
     * At unlock and after every change to the contents or the state: each
     * "mac" member's package is written when it is missing or what is shared
     * changed since this device wrote it (its own `sent`), recording `sent`
     * and `sentSeq`; its `.seen` says what it holds. An account that is no longer a member (removed on
     * another device) gets its `.removed`. The first run also takes in the
     * shared inbox.
     */
    fun keep(session: VaultSession) {
        if (!session.ready || session.isLocked) return
        try {
            if (!takenIn) { takenIn = true; takeIn(session) }
            val mark = vaultMark(session.vaultBytes)
            val state = session.sharedState()
            val macs = state.members.filter { it.kind == "mac" }
            for (m in macs) {
                // Each member's own: what it gets may differ from the default (`memberShare`).
                val digest = digested(session.currentSharedDigest(m.id))
                // The shared files' blobs this device holds, before the package that names them.
                val blobs = session.heldSharedBlobs(m.id)
                try { folder.keepBlobs(m.uid.toLong(), mark, blobs) { session.blobFor(it) } } catch (e: Exception) { log.warning("share: blobs: ${e::class.java.simpleName}") }
                if (!folder.hasPackage(m.uid.toLong(), mark) || session.ownStatus(m.id)?.sent != digest) {
                    val sealed = session.sealShare(m, from, after = m.sentSeq.toLong(), ownKey = try { ownKey?.invoke() } catch (_: Exception) { null })
                    folder.writePackage(sealed.bytes, m.uid.toLong(), mark)
                    session.trackMember(m.id) { it.copy(sent = digested(sealed.digest), sentSeq = sealed.seq.toULong()) }
                } else {
                    folder.clearRemoved(m.uid.toLong(), mark)
                }
                readSeen(session, m.id, mark)
            }
            for (uid in folder.packaged(mark)) if (macs.none { it.uid.toLong() == uid }) folder.removeMember(uid, mark)
        } catch (e: Exception) {
            log.warning("share: ${e::class.java.simpleName}")
        }
    }

    /**
     * A member's `.seen`: `synced = sent` when it took the last package this
     * device wrote (noted once: another device may have noted its own since,
     * and the two must not take turns); `lastSeen` never later than now.
     */
    private fun readSeen(session: VaultSession, id: String, mark: String) {
        val m = session.sharedState().members.firstOrNull { it.id == id } ?: return
        val (seq, at) = folder.seen(m.uid.toLong(), mark) ?: return
        val seen = minOf(at, now()).coerceAtLeast(0).toULong()
        val own = session.ownStatus(id)
        val took = own != null && own.sent.isNotEmpty() && seq.toULong() == own.sentSeq
        session.trackMember(id) { cur ->
            cur.copy(
                synced = if (took && (own!!.synced != own.sent || seen > cur.lastSeen)) own.sent else cur.synced,
                lastSeen = maxOf(cur.lastSeen, seen),
            )
        }
    }

    /** When the app comes to the front while unlocked: the inbox, and what each member says it holds. */
    fun cameToFront(session: VaultSession) {
        if (!session.ready || session.isLocked) return
        try {
            takeIn(session)
            val mark = vaultMark(session.vaultBytes)
            session.sharedState().members.filter { it.kind == "mac" }.forEach { readSeen(session, it.id, mark) }
        } catch (e: Exception) {
            log.warning("share: ${e::class.java.simpleName}")
        }
    }

    /** Every save in `inbox/<mark>/` owned by a current "mac" member is taken in, then deleted. Returns how many. */
    fun takeIn(session: VaultSession): Int {
        val macs = session.sharedState().members.filter { it.kind == "mac" }
        val uids = macs.map { it.uid.toLong() }.toSet()
        if (uids.isEmpty()) return 0
        val files = folder.inbox(vaultMark(session.vaultBytes), uids)
        if (files.isEmpty()) return 0
        // Each account's saves as its own: shared with it (`shareMemberSaves`).
        for (m in macs) {
            val mine = files.filter { it.owner == m.uid.toLong() }.map { it.save }
            if (mine.isNotEmpty()) session.takeIn(mine, from = m.name, memberId = m.id)
        }
        files.forEach { folder.removeSave(it) }
        return files.size
    }

    /** Remove: the account's package goes and its `.removed` file says so. */
    fun removed(session: VaultSession, m: SharedMember) {
        if (m.kind == "mac") folder.removeMember(m.uid.toLong(), vaultMark(session.vaultBytes))
    }
}

/**
 * This account as a member through the folder (or one that may become one):
 * "Member account (Mac)". The package and the quick store are opened under
 * an approval the caller has just given ([QuickTier.approved]).
 */
class FolderMember(val folder: SharedFolder, private val vaults: Vaults, private val quick: QuickTier,
                   private val now: () -> Long = ::nowSeconds) {
    private val log = Logger.getLogger("vulti")
    /** SHA-256 of the package last opened, so the next Get opens it again only when it changed. */
    @Volatile private var opened: String? = null

    /** At launch and when the app comes to the front: the card, so an owner on this computer can share with the account (it may have a vault of its own too). */
    fun publishCard(name: String, key: ByteArray) {
        try {
            folder.writeCard(name, key)
        } catch (e: Exception) {
            log.warning("share: card: ${e::class.java.simpleName}")
        }
    }

    /** What may be offered: only while not a member. A vault of its own stays beside what is shared. */
    fun offers(): List<SharedFolder.Offer> = if (vaults.isMember()) emptyList() else folder.offers()

    /**
     * Use, inside the approval: open the package, accept it, pin the file's
     * owner. Returns the owner's name as the package says ("Shared by").
     */
    fun use(offer: SharedFolder.Offer, ownKey: ByteArray): String {
        if (vaults.isMember()) throw ProtocolException("already a member")
        val sealed = folder.packageFrom(offer.mark, offer.owner) ?: throw ProtocolException("removed")
        val pkg = quick.openShare(ownKey, sealed)
        if (vaultMark(pkg.vault) != offer.mark) throw ProtocolException("bad package")
        if (vaults.mainVault()?.contentEquals(pkg.vault) == true) throw ProtocolException("own vault")
        vaults.acceptShare(pkg, sealed, quick.buildShared(pkg.logins), ownKey, offer.owner)
        opened = sha(sealed)
        seen(offer.mark, pkg.seq.toLong())
        return pkg.from
    }

    private fun seen(mark: String, seq: Long) {
        try { folder.writeSeen(mark, seq, now()) } catch (e: Exception) { log.warning("share: seen: ${e::class.java.simpleName}") }
    }

    /** A `.removed` file from the owner: the account leaves. True if it did. */
    fun leaveIfRemoved(): Boolean {
        val m = vaults.membership() ?: return false
        val owner = m.owner ?: return false
        if (!folder.isRemoved(m.mark, owner)) return false
        leave()
        return true
    }

    fun leave() {
        vaults.leave()
        opened = null
    }

    /**
     * A shared file's blob, read in place in the owner's folder (this account
     * copies none): for [QuickTier.openSharedFile]. [id] is the `blob` of a
     * file the Get found in the package last accepted.
     */
    fun blob(id: String): ByteArray? {
        val m = vaults.membership() ?: return null
        return folder.blobFrom(m.mark, m.owner ?: return null, id)
    }

    /** The file is there: Open and Save… are offered. */
    fun hasBlob(id: String): Boolean {
        val m = vaults.membership() ?: return false
        return folder.hasBlobFrom(m.mark, m.owner ?: return false, id)
    }

    /**
     * For a Get, inside its approval and before the lookup: the owner's
     * package, if it changed since it was last opened, is opened and replaces
     * the quick store. A missing package changes nothing. True if it used the
     * approval (the caller approves the lookup again, within the same window).
     */
    fun refresh(): Boolean {
        val m = vaults.membership() ?: return false
        val owner = m.owner ?: return false
        val sealed = folder.packageFrom(m.mark, owner) ?: return false
        val hash = sha(sealed)
        if (hash == opened) return false
        val pkg = quick.openShare(m.key, sealed)
        // Another vault's, another member's, or not newer: keep what it has.
        if (vaultMark(pkg.vault) == m.mark && pkg.member == m.member && m.older(pkg.version.toLong(), pkg.seq.toLong())) {
            vaults.acceptShare(pkg, sealed, quick.buildShared(pkg.logins), m.key, owner)
            seen(m.mark, pkg.seq.toLong())
        }
        opened = hash
        return true
    }

    /** Every Add also goes to `inbox/<mark>/`; once there it leaves this account's own inbox. Returns how many. */
    fun deliver(): Int {
        val m = vaults.membership() ?: return 0
        if (m.owner == null) return 0
        var sent = 0
        while (true) {
            val items = vaults.sharedSaves(Int.MAX_VALUE)
            if (items.isEmpty()) return sent
            for ((id, save, notes) in items) {
                try {
                    folder.deliver(save, m.mark, notes)
                } catch (e: Exception) {
                    log.warning("share: deliver: ${e::class.java.simpleName}")
                    return sent
                }
                vaults.removeInbox(listOf(id))
                sent++
            }
        }
    }

    private fun sha(b: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(b))
}
