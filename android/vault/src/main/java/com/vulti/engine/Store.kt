// What a device keeps on disk (APP-PROTOCOL.md "Vaults on a device"). Plain
// Kotlin. Each vault is one sealed blob in a slot found only by the vault's
// name; nothing here lists the vaults or stores a name or a tag outside a blob.
// The vault's decoy vault ("The decoy vault") is in one more slot, which every
// other name opens; nothing on disk says which of the two a name opened.
package com.vulti.engine

import uniffi.vulti_ffi.*
import java.security.MessageDigest
import java.security.SecureRandom

/** One vault's whole state on this device: the contents of its slot blob. */
class VaultState(
    /** SECRET: `KeyShare.toBytes()`. It lives in the blob and nowhere else. */
    val share: ByteArray,
    /** Identity keys (X9.63) by device id 1, 2, 3. */
    val roster: Map<Int, ByteArray>,
    /** `Vault.toBytes()`. */
    val vault: ByteArray,
    /** `VaultLog.toBytes()`. */
    val log: ByteArray,
    /** Device names of the other devices, as they gave them in an unlock. */
    val names: Map<Int, String> = emptyMap(),
    val deviceId: Int = KeyShare.fromBytes(share).deviceId().toInt(),
    /** The other devices' Tailscale addresses, from unlocks (APP-PROTOCOL.md "Over Tailscale"). */
    val addrs: Map<Int, List<String>> = emptyMap(),
    /**
     * Two-device vaults (SPEC.md 6.21): the "key not checked" flag, as the
     * share's epoch when it was set; null: no flag. It holds only while the
     * share is still at that epoch ([keyNotChecked]). Never in a decoy slot.
     */
    val keyUnchecked: UInt? = null,
    /**
     * Recent (APP-UI.md "Long lists"): entry id to when its detail was opened
     * on this device (unix seconds), at most [RECENT_KEPT]. This device only:
     * never synced, never in a package. [Slot] keeps the current one in memory.
     */
    val recent: Map<String, Long> = emptyMap(),
    /**
     * The other devices' tailcat addresses (APP-PROTOCOL.md "Over tailcat"),
     * by id: learned in sessions, a newer one replacing the old.
     */
    val tcs: Map<Int, String> = emptyMap(),
    /** One-device vaults (SPEC.md 6.27, "Reminders"): the last backup; null: none yet. The decoy slot keeps its own. */
    val backup: BackupMark? = null,
) {
    /** The emergency key made at [keyUnchecked] has not been checked, and the share has not moved on since. */
    fun keyNotChecked(): Boolean = keyUnchecked != null && try {
        KeyShare.fromBytes(share).epoch() == keyUnchecked
    } catch (e: Exception) { false }

    /**
     * The vault's devices (APP-PROTOCOL.md "Exporting"): the roster's ids that
     * hold a share (`KeyShare.members()`), without the emergency key. Two in
     * a two-device vault, and after a recovery until the third is added.
     */
    fun devices(): List<Int> {
        val members = KeyShare.fromBytes(share).members().map { it.toInt() and 0xff }.toSet()
        return roster.keys.filter { it in members && it != EMERGENCY_ID }.sorted()
    }

    /** Pinned identity keys of the two other devices, sorted by id. */
    fun others(): List<ByteArray> = roster.filterKeys { it != deviceId }.toSortedMap().values.toList()

    /** Device id whose identity key is [key], or null. */
    fun idOf(key: ByteArray): Int? = roster.entries.firstOrNull { it.value.contentEquals(key) }?.key

    fun with(log: ByteArray = this.log, names: Map<Int, String> = this.names, addrs: Map<Int, List<String>> = this.addrs,
             keyUnchecked: UInt? = this.keyUnchecked, tcs: Map<Int, String> = this.tcs, backup: BackupMark? = this.backup) =
        VaultState(share, roster, vault, log, names, deviceId, addrs, keyUnchecked, recent, tcs, backup)

    fun withRecent(recent: Map<String, Long>) = VaultState(share, roster, vault, log, names, deviceId, addrs, keyUnchecked, recent, tcs, backup)

    /**
     * Add device: the new key share and roster. The name of a device whose
     * key changed (the lost phone) is dropped; the new phone gives its own at
     * its first unlock.
     */
    fun reshared(share: ByteArray, roster: Map<Int, ByteArray>, keyUnchecked: UInt? = null) =
        VaultState(share, roster, vault, log, names.filterKeys { id -> this.roster[id]?.contentEquals(roster[id]) == true }, deviceId,
            addrs.filterKeys { id -> this.roster[id]?.contentEquals(roster[id]) == true }, keyUnchecked, recent,
            tcs.filterKeys { id -> this.roster[id]?.contentEquals(roster[id]) == true }, backup)

    fun toBlob(): ByteArray = Json.write(mapOf(
        "v" to 1,
        "share" to B64.encode(share),
        "vault" to B64.encode(vault),
        "log" to B64.encode(log),
        "roster" to roster.toSortedMap().mapKeys { it.key.toString() }.mapValues { B64.encode(it.value) },
        "names" to names.toSortedMap().mapKeys { it.key.toString() },
        "addrs" to addrs.toSortedMap().mapKeys { it.key.toString() },
    ) + (keyUnchecked?.let { mapOf("key_unchecked" to it.toLong()) } ?: emptyMap())
        + (if (tcs.isEmpty()) emptyMap() else mapOf("tcs" to Tailcat.wire(tcs)))
        + (if (recent.isEmpty()) emptyMap() else mapOf("recent" to recent.toSortedMap()))
        + (backup?.let { mapOf("backup" to it.json()) } ?: emptyMap())).toByteArray(Charsets.UTF_8)

    companion object {
        fun fromBlob(plain: ByteArray): VaultState {
            val j = Json.parseObject(String(plain, Charsets.UTF_8))
            if ((j["v"] as? Number)?.toInt() != 1) throw ProtocolException("unknown vault format")
            val names = (j["names"] as? Map<*, *>).orEmpty()
                .mapNotNull { (k, v) -> (k as? String)?.toIntOrNull()?.let { id -> (v as? String)?.let { id to it } } }.toMap()
            return VaultState(
                j.bytes("share"),
                j.obj("roster").map { (k, v) -> k.toInt() to B64.decode(v as String) }.toMap(),
                j.bytes("vault"), j.bytes("log"), names,
                addrs = (j["addrs"] as? Map<*, *>).orEmpty().mapNotNull { (k, v) ->
                    (k as? String)?.toIntOrNull()?.takeIf { it in 1..3 }?.let { id -> Tailnet.parse(v).takeIf { it.isNotEmpty() }?.let { id to it } }
                }.toMap(),
                keyUnchecked = (j["key_unchecked"] as? Number)?.toLong()?.takeIf { it in 0..0xFFFF_FFFFL }?.toUInt(),
                recent = recentOf(j["recent"]),
                tcs = Tailcat.parseAll(j["tcs"]),
                backup = BackupMark.parse(j["backup"]),
            )
        }

        /** A stored "recent" (absent in vaults from before it): ids to non-negative whole seconds, the newest [RECENT_KEPT]. */
        internal fun recentOf(v: Any?): Map<String, Long> {
            val m = (v as? Map<*, *>).orEmpty().mapNotNull { (k, t) ->
                (k as? String)?.let { id -> (t as? Number)?.takeIf { it !is Double }?.toLong()?.takeIf { it >= 0 }?.let { id to it } }
            }.toMap()
            return mergeRecent(m, emptyMap())
        }
    }
}

/**
 * One-device vaults (SPEC.md 6.27, "Reminders"): when the last backup was
 * saved (unix seconds), and what the vault held then (its newest change and
 * its number of entries), to tell whether it changed since. In the slot:
 * `"backup": {"at": …, "newest": …, "count": …}`.
 */
data class BackupMark(val at: Long, val newest: Long, val count: Int) {
    fun json(): Map<String, Any> = mapOf("at" to at, "newest" to newest, "count" to count)

    companion object {
        const val REMIND_AFTER = 7L * 24 * 3600

        /** [entries] as a mark taken [at] records them. */
        fun of(entries: List<Entry>, at: Long) =
            BackupMark(at, entries.maxOfOrNull { it.updatedAt.toLong() } ?: 0L, entries.size)

        /**
         * The list asks for a backup: the vault changed since the last one and
         * that is 7 days old or more, or there is none and the vault holds something.
         */
        fun due(mark: BackupMark?, entries: List<Entry>, now: Long): Boolean {
            if (mark == null) return entries.isNotEmpty()
            val s = of(entries, mark.at)
            return (s.newest != mark.newest || s.count != mark.count) && now >= mark.at + REMIND_AFTER
        }

        fun parse(v: Any?): BackupMark? {
            val j = v as? Map<*, *> ?: return null
            val at = (j["at"] as? Number)?.toLong() ?: return null
            val newest = (j["newest"] as? Number)?.toLong() ?: return null
            val count = (j["count"] as? Number)?.toInt() ?: return null
            return BackupMark(at, newest, count)
        }
    }
}

/**
 * What a member device keeps of the owner it shares with (APP-PROTOCOL.md
 * "The package", step 3), beside the main vault's files and never in a slot:
 * `{"v":1,"member":"<id>","from":"<from>","seq":<seq>,"key":"<b64>","roster":{"1":"<b64>",...},"owner":<uid, Mac only>,"mark":"<vault mark>"}`.
 */
class Membership(
    val member: String,
    /** "Shared by <from>". */
    val from: String,
    /** The `seq` of the package it holds: a package must be newer to count. */
    val seq: Long,
    /** This device's own public key (X9.63), the one the packages are sealed to. */
    val key: ByteArray,
    /** The owner's three identity keys, by device id: pinned for later `share` sessions. */
    val roster: Map<Int, ByteArray>,
    /** [vaultMark] of the published vault. */
    val mark: String,
    /** The owner's uid: a Mac account only. */
    val owner: Long? = null,
    /** The `version` (the owner's vault log version) of the package it holds; 0 from an older owner app. */
    val version: Long = 0,
) {
    /** A package of [version] and [seq] holds newer content than this one: version first, then seq. */
    fun older(version: Long, seq: Long): Boolean = version > this.version || (version == this.version && seq > this.seq)

    /** The identity keys a later `share` session may reach, sorted by id. */
    fun pinned(): List<ByteArray> = roster.toSortedMap().values.toList()

    fun toBytes(): ByteArray = Json.write(LinkedHashMap<String, Any?>().apply {
        put("v", 1)
        put("member", member)
        put("from", from)
        put("seq", seq)
        put("key", B64.encode(key))
        put("roster", roster.toSortedMap().mapKeys { it.key.toString() }.mapValues { B64.encode(it.value) })
        if (owner != null) put("owner", owner)
        if (version > 0) put("version", version)
        put("mark", mark)
    }).toByteArray(Charsets.UTF_8)

    companion object {
        fun fromBytes(bytes: ByteArray): Membership {
            val j = try { Json.parseObject(String(bytes, Charsets.UTF_8)) } catch (e: JsonException) { throw ProtocolException("bad membership") }
            if ((j["v"] as? Number)?.toInt() != 1) throw ProtocolException("unknown membership format")
            return Membership(
                j.str("member"), j.str("from"), (j["seq"] as? Number)?.toLong() ?: 0L, j.bytes("key"),
                j.obj("roster").map { (k, v) -> (k.toIntOrNull() ?: throw ProtocolException("bad roster")) to B64.decode(v as? String ?: "") }.toMap(),
                j.str("mark"), (j["owner"] as? Number)?.toLong(), (j["version"] as? Number)?.toLong() ?: 0L,
            )
        }
    }
}

/**
 * Automatic sync: the main vault's roster (public identity keys only), kept
 * beside the main vault and written whenever the main vault is saved, so a
 * locked device knows whom to pin; and the `seq` of the last device package
 * a Get used. `{"v":1,"roster":{"1":"<b64>",...},"seq":<seq>}`. Also, for
 * "2 changes from your other devices" (SPEC.md 6.26): `seen`, when this
 * device last saved the main vault (unix seconds); `mine`, the entry ids
 * its locked saves since then will have; `news`, the count an unlocked
 * device last sent. None of it says what the vault holds.
 */
data class MainRoster(
    val roster: Map<Int, ByteArray>,
    val seq: Long = 0,
    /** A copy of the other devices' tailcat addresses, for automatic sync while locked: `"tcs"`. */
    val tcs: Map<Int, String> = emptyMap(),
    /** When this device last saved the main vault, unix seconds; 0: not known (an older copy). */
    val seen: Long = 0,
    /** The entry ids this device's locked saves since [seen] will have (`acceptedEntryId`), newest last. */
    val mine: List<String> = emptyList(),
    /** Changes on the other devices since [seen], as an unlocked one last counted them; -1: none counted. */
    val news: Int = -1,
) {
    fun toBytes(): ByteArray = Json.write(mapOf(
        "v" to 1,
        "roster" to roster.toSortedMap().mapKeys { it.key.toString() }.mapValues { B64.encode(it.value) },
        "seq" to seq,
    ) + (if (tcs.isEmpty()) emptyMap() else mapOf("tcs" to Tailcat.wire(tcs))) +
        (if (seen > 0) mapOf("seen" to seen) else emptyMap()) +
        (if (mine.isEmpty()) emptyMap() else mapOf("mine" to mine)) +
        (if (news >= 0) mapOf("news" to news) else emptyMap())).toByteArray(Charsets.UTF_8)

    /** This device's id in the roster, or null. */
    fun idOf(key: ByteArray): Int? = roster.entries.firstOrNull { it.value.contentEquals(key) }?.key

    companion object {
        fun fromBytes(bytes: ByteArray): MainRoster? = try {
            val j = Json.parseObject(String(bytes, Charsets.UTF_8))
            if ((j["v"] as? Number)?.toInt() != 1) null
            else MainRoster(j.obj("roster").map { (k, v) -> k.toInt() to B64.decode(v as String) }.toMap(),
                (j["seq"] as? Number)?.toLong() ?: 0L, Tailcat.parseAll(j["tcs"]),
                (j["seen"] as? Number)?.toLong() ?: 0L,
                (j["mine"] as? List<*>).orEmpty().filterIsInstance<String>(),
                (j["news"] as? Number)?.toInt() ?: -1)
        } catch (e: Exception) { null }

        /** Write [roster] beside the main vault if [vault] is the main vault and it changed. */
        internal fun keep(files: DeviceStore, vault: ByteArray, roster: Map<Int, ByteArray>, tcs: Map<Int, String> = emptyMap()) {
            synchronized(files) {
                if (files.loadMain()?.contentEquals(vault) != true) return
                val old = files.loadMainRoster()?.let { fromBytes(it) }
                // Addresses learned while locked stay, for devices whose key did not change; the slot's are newer.
                val merged = old?.tcs.orEmpty().filterKeys { id -> old!!.roster[id]?.contentEquals(roster[id]) == true } + tcs
                // The main vault was saved: this device has seen it all now (SPEC.md 6.26), so the
                // time moves on and its own saves and the count from another device are done with.
                files.saveMainRoster(MainRoster(roster, old?.seq ?: 0, merged, seen = nowSeconds()).toBytes())
            }
        }
    }
}

/** The vault mark: the first 8 bytes of SHA-256(`Vault.toBytes()`) as 16 lowercase hex characters. */
fun vaultMark(vault: ByteArray): String = hex(Vaults.inboxMark(vault))

/** A single-vault install from before slots existed (migrated at the first approval). */
class LegacyVault(val share: ByteArray, val roster: Map<Int, ByteArray>, val vault: ByteArray, val log: ByteArray)

/** The files. Implementations only move bytes: what they mean is decided in [Vaults]. */
interface DeviceStore {
    fun hasSlots(): Boolean
    /** Its main vault was deleted here, so it holds none ([Vaults.hasNoVault]). Not a secret. */
    fun noVaultMark(): Boolean = false
    fun setNoVaultMark(on: Boolean) {}
    /** Create the slots directory holding exactly these files; all or nothing. */
    fun createSlots(files: Map<String, ByteArray>)
    fun readSlot(tag: String): ByteArray?
    fun writeSlot(tag: String, blob: ByteArray)
    fun deleteSlot(tag: String)
    /** Remove the slots directory and every file in it; [hasSlots] is false afterwards. */
    fun deleteAllSlots()
    /** Give every slot file and the quick store one age (see FileStore.level). Called at every unlock. */
    fun level() {}

    /** The main vault's public `Vault.toBytes()`, or null when this device has no main vault. */
    fun loadMain(): ByteArray?
    fun saveMain(vault: ByteArray?)
    /** `QuickStore.toBytes()` (opaque ciphertext), or null if there is none yet. */
    fun loadQuick(): ByteArray?
    fun saveQuick(bytes: ByteArray?)
    /** `QuickKeyMemo.seal` of the last unlocked session (sealed to the main vault), or null. */
    fun loadQuickMemo(): ByteArray? = null
    fun saveQuickMemo(bytes: ByteArray?) {}
    /**
     * Logins copied from a locked Get ([Vaults.addUse]): sealed notes to the
     * quick key, read and emptied at the main vault's next unlock. Null: none.
     */
    fun loadUses(): ByteArray? = null
    fun saveUses(bytes: ByteArray?) {}
    /**
     * The logins used from a locked Get, for the next locked Get's Recent
     * marks (QuickTier.used): one note sealed to the quick key, kept across
     * restarts and replaced at each use. Null: none.
     */
    fun loadLockedRecent(): ByteArray? = null
    fun saveLockedRecent(bytes: ByteArray?) {}
    /**
     * The main vault's passkeys as the system lists them ([Vaults.passkeys]):
     * site, credential id and user name in the clear, never a key. Read by the
     * credential provider before any approval.
     */
    fun loadPasskeys(): ByteArray? = null
    fun savePasskeys(bytes: ByteArray?) {}
    /** Locked saves waiting for an unlock, by an opaque item id. */
    fun inbox(): Map<String, ByteArray>
    fun addInbox(item: ByteArray)
    /** Removes the item and, with it, its note. The one place inbox items go. */
    fun removeInbox(id: String)
    /**
     * A locked save with its unsynced note ([Vaults.addToInbox]): the note is
     * kept under the item's id and goes when the item does. A store that
     * keeps no notes lists its unsynced changes without their sites.
     */
    fun addInbox(item: ByteArray, note: ByteArray?) = addInbox(item)
    /** The notes kept beside inbox items, by item id. */
    fun inboxNotes(): Map<String, ByteArray> = emptyMap()
    /** When an inbox item was written (Unix ms); 0: not known. */
    fun inboxTime(id: String): Long = 0L
    /**
     * A save with its note and its [InboxMeta] (`InboxMeta.toBytes`): what is
     * kept in the clear beside the item, going with it. A store that keeps
     * no meta loses a file save's blob id (its blob is then not passed on
     * by a locked device) and lists a carried copy as its own.
     */
    fun addInbox(item: ByteArray, note: ByteArray?, meta: ByteArray?) = addInbox(item, note)
    /** The meta kept beside inbox items, by item id. */
    fun inboxMeta(): Map<String, ByteArray> = emptyMap()
    /**
     * A save with, beside its own note and meta, its notes for the vault's
     * other devices (APP-PROTOCOL "Two locked devices"): `{"<key id>":"<b64
     * sealed note>"}`, kept as the item's ".notes" and going with it. A store
     * that keeps none passes no details on: the other devices list the save
     * as "Saved on <name>".
     */
    fun addInbox(item: ByteArray, note: ByteArray?, meta: ByteArray?, peerNotes: ByteArray?) = addInbox(item, note, meta)
    /** The notes for other devices kept beside inbox items, by item id. */
    fun inboxPeerNotes(): Map<String, ByteArray> = emptyMap()
    /** The quick keys of the main vault's other devices, `peers.json` ([Vaults.peerKeys]); null: none. */
    fun loadPeers(): ByteArray? = null
    fun savePeers(bytes: ByteArray?) {}
    /** Which key built the quick store ([shared]: the shared logins' one): `Vaults.keyId` of its public half, or null (before this). */
    fun loadStoreKeyId(shared: Boolean): String? = null
    fun saveStoreKeyId(shared: Boolean, id: String?) {}
    /** The done list beside the main vault ([Vaults.inboxDone]): hashes of saves known to be in it. Null: none. */
    fun loadInboxDone(): ByteArray? = null
    fun saveInboxDone(bytes: ByteArray?) {}
    /** A member's membership ([Membership.toBytes]), beside the main vault's files; null when this device is not a member. */
    fun loadMembership(): ByteArray?
    fun saveMembership(bytes: ByteArray?)
    /**
     * What someone shared with this device, beside any vault of its own: the
     * owner's public `Vault.toBytes()`, its quick store, and the last package
     * as it came (still sealed to this device's key). Its locked saves are in
     * the one inbox, marked with the owner's vault.
     */
    fun loadShared(): ByteArray?
    fun saveShared(vault: ByteArray?)
    fun loadSharedQuick(): ByteArray?
    fun saveSharedQuick(bytes: ByteArray?)
    fun loadPackage(): ByteArray?
    fun savePackage(bytes: ByteArray?)
    /**
     * The main vault's activity box (`ActivityBox.toBytes()`, SPEC.md 6.19):
     * one file of a fixed size beside the main vault's files, written while
     * locked too. Null when there is none. A store without one records nothing.
     */
    fun loadActivity(): ByteArray? = null
    fun saveActivity(bytes: ByteArray?) {}
    /**
     * This store keeps an activity box. False (the default, the desktop
     * app): nothing is recorded and no box is ever made, which costs a key
     * operation per cell.
     */
    val keepsActivity: Boolean get() = false

    // Automatic sync (APP-PROTOCOL.md "Automatic sync"). Defaults keep a store
    // that does not hold them working: such a device takes no part as a
    // locked device, and a member stores nothing waiting.
    /** The main vault's roster as [MainRoster.toBytes], beside the main vault; null: none yet. */
    fun loadMainRoster(): ByteArray? = null
    fun saveMainRoster(bytes: ByteArray?) {}
    /** A device package as it came (sealed to this device's key), beside the main vault, waiting for the next Get. */
    fun loadDevicePackage(): ByteArray? = null
    fun saveDevicePackage(bytes: ByteArray?) {}
    /** A member's share package that came by automatic sync, still sealed, waiting for the next Get. */
    fun loadWaitingShare(): ByteArray? = null
    fun saveWaitingShare(bytes: ByteArray?) {}

    /**
     * This device's tailcat identity and last address (APP-PROTOCOL.md "Over
     * tailcat"): secret, the app's own files only, never in a vault, never
     * synced. A store that keeps none gets a new identity each run.
     */
    fun loadTailcat(): ByteArray? = null
    fun saveTailcat(bytes: ByteArray?) {}

    // Blobs (APP-PROTOCOL.md "Files"): one directory per device, outside the
    // slots, shared by every vault; a blob is named by its blob id. Callers go
    // through [BlobStore], which checks the id before it is used as a file name.
    fun hasBlob(id: String): Boolean
    fun readBlob(id: String): ByteArray?
    fun writeBlob(id: String, blob: ByteArray)
    fun deleteBlob(id: String)
    /** Remove every blob. */
    fun deleteAllBlobs()

    /** The old single vault's public `Vault.toBytes()`, or null when there is none. */
    fun legacyVault(): ByteArray? = null
    fun loadLegacy(): LegacyVault? = null
    fun deleteLegacy() {}
}

/**
 * Recent (APP-UI.md "Long lists") of every slot read or saved in this
 * process, by device store and slot tag: read with the slot, written with
 * every save of it, so that a save from an older copy of its state never puts
 * older ones back. Memory only; gone with the slot's file.
 */
internal object Recents {
    private val byStore = java.util.WeakHashMap<DeviceStore, HashMap<String, Map<String, Long>>>()

    @Synchronized fun get(files: DeviceStore, tag: String): Map<String, Long>? = byStore[files]?.get(tag)

    @Synchronized fun set(files: DeviceStore, tag: String, recent: Map<String, Long>) {
        byStore.getOrPut(files) { HashMap() }[tag] = recent
    }

    /** What a slot read from disk holds, with any opened since (another copy of the slot) kept. */
    @Synchronized fun load(files: DeviceStore, tag: String, stored: Map<String, Long>) {
        val now = get(files, tag)
        set(files, tag, if (now == null) stored else mergeRecent(now, stored))
    }

    @Synchronized fun drop(files: DeviceStore, tag: String) { byStore[files]?.remove(tag) }

    @Synchronized fun dropAll(files: DeviceStore) { byStore.remove(files) }
}

/**
 * The slot for one vault name, derived with one device-key operation. [state]
 * is null when there is no vault with that name on this device. Kept in memory
 * while its vault is being set up or is unlocked (the blob is written again
 * after every change to the log) and closed on lock.
 */
class Slot internal constructor(
    /** As `normalizeVaultName` returns it. In memory only. */
    val name: String,
    private val handle: VaultSlot,
    private val files: DeviceStore,
) {
    internal val tag: String = handle.tag()
    private var closed = false

    @Volatile var state: VaultState? = files.readSlot(tag)?.let { VaultState.fromBlob(handle.open(it)) }
        ?.also { Recents.load(files, tag, it.recent) }
        private set

    @Synchronized
    fun save(s: VaultState) {
        if (closed) throw LockedException()
        // Recent as it is now, not as [s] had it: a save from an older copy never puts back older ones.
        val out = (Recents.get(files, tag) ?: s.recent).let { r -> if (r == s.recent) s else s.withRecent(r) }
        files.writeSlot(tag, handle.seal(out.toBlob()))
        Recents.set(files, tag, out.recent)
        state = out
        files.setNoVaultMark(false)
        // Automatic sync: a locked device pins its main vault's roster, kept beside it (and the tailcat addresses).
        try { MainRoster.keep(files, s.vault, s.roster, s.tcs) } catch (e: Exception) {}
    }

    @Synchronized
    fun saveLog(log: ByteArray) = save((state ?: throw ProtocolException("no vault")).with(log = log))

    /** A backup holding [entries] was saved [at]: the reminder waits for the next change, and 7 days. */
    @Synchronized
    fun setBackedUp(entries: List<Entry>, at: Long) =
        save((state ?: throw ProtocolException("no vault")).with(backup = BackupMark.of(entries, at)))

    /** Remember what a peer device calls itself. */
    @Synchronized
    fun setName(deviceId: Int, deviceName: String) {
        val s = state ?: return
        val n = deviceName.take(64) // it comes from the other device
        if (s.names[deviceId] != n) save(s.with(names = s.names + (deviceId to n)))
    }

    /**
     * After an unlock: the name, Tailscale addresses and tailcat address a
     * peer sent. No addresses (or no [tc]) keeps the known ones.
     */
    @Synchronized
    fun remember(deviceId: Int, deviceName: String, addrs: List<String>, tc: String? = null) {
        val s = state ?: return
        val n = deviceName.take(64)
        val a = if (addrs.isEmpty()) s.addrs else s.addrs + (deviceId to addrs)
        val t = if (tc == null || deviceId == s.deviceId) s.tcs else s.tcs + (deviceId to tc)
        if (s.names[deviceId] != n || a != s.addrs || t != s.tcs) save(s.with(names = s.names + (deviceId to n), addrs = a, tcs = t))
    }

    /** A peer's tailcat address, learned in any session; none (null) keeps the known one. */
    @Synchronized
    fun setTc(deviceId: Int, tc: String?) = setTcs(if (tc == null) emptyMap() else mapOf(deviceId to tc))

    /** Several peers' tailcat addresses (a `tcs` field); this device's own is never kept. */
    @Synchronized
    fun setTcs(tcs: Map<Int, String>) {
        val s = state ?: return
        if (closed) return
        val t = s.tcs + tcs.filterKeys { it != s.deviceId && it in s.roster.keys }
        if (t != s.tcs) save(s.with(tcs = t))
    }

    /** Recent of this slot's vault (APP-UI.md "Long lists"): entry id to when it was opened here. */
    fun recent(): Map<String, Long> = Recents.get(files, tag) ?: state?.recent ?: emptyMap()

    /** Uses at their times (entry id to unix seconds), each kept only if later than what Recent has: in memory, as [noteUsed]. */
    @Synchronized
    fun mergeUsed(used: Map<String, Long>): Map<String, Long> {
        if (closed || state == null) return recent()
        val r = mergeRecent(recent(), used)
        Recents.set(files, tag, r)
        return r
    }

    /** [id]'s detail opened at [at] (unix seconds): in memory only, written with the next [save] or [saveRecent]. */
    @Synchronized
    fun noteUsed(id: String, at: Long): Map<String, Long> {
        if (closed || state == null) return recent()
        val r = noting(recent(), id, at)
        Recents.set(files, tag, r)
        return r
    }

    /**
     * At lock: Recent into the slot's blob as it is on disk, nothing else
     * changed (no write when it is already there).
     */
    @Synchronized
    fun saveRecent() {
        if (closed) return
        val r = Recents.get(files, tag) ?: return
        val blob = files.readSlot(tag) ?: return
        val j = Json.parseObject(String(handle.open(blob), Charsets.UTF_8)).toMutableMap()
        if (VaultState.recentOf(j["recent"]) == r) return
        if (r.isEmpty()) j.remove("recent") else j["recent"] = r.toSortedMap()
        files.writeSlot(tag, handle.seal(Json.write(j).toByteArray(Charsets.UTF_8)))
        state = state?.withRecent(r)
    }

    /** Forget the slot key. */
    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        handle.destroy()
    }
}

/**
 * What a name finds on this device (APP-PROTOCOL.md "The decoy vault"): the
 * vault in the name's slot, or failing that the decoy vault, which then goes
 * on exactly as if the name had found it. Which of the two it was is known
 * only here, in memory, from how the vault was found.
 */
class Located internal constructor(
    /**
     * The slot to unlock, or to set a new vault up in: the name's slot, or
     * the decoy slot (carrying the name as typed) when the name's is empty
     * and the decoy slot holds a vault.
     */
    val slot: Slot,
    /** The device's decoy slot while [slot] is the name's; null when [slot] is the decoy slot itself. */
    val decoy: Slot?,
) {
    /** The name opened the decoy vault. Never stored, logged or shown, and no screen differs by it. */
    val isDecoy: Boolean get() = decoy == null

    /** There is a vault to unlock for this name. False only on a device with no vault at all. */
    val hasVault: Boolean get() = slot.state != null

    /** Neither a vault nor a decoy vault on this device: what a setup needs. */
    val isEmpty: Boolean get() = slot.state == null && decoy != null && decoy.state == null

    fun close() {
        slot.close()
        decoy?.close()
    }
}

/**
 * The device's encrypted files, by blob id. A blob says nothing about which
 * vault it belongs to. Every id is checked with `isFileBlobId` before it
 * reaches the files: ids come from other devices.
 */
class BlobStore(private val files: DeviceStore) {
    fun has(id: String): Boolean = isFileBlobId(id) && files.hasBlob(id)

    fun read(id: String): ByteArray? = if (isFileBlobId(id)) files.readBlob(id) else null

    /** Keeps [blob] only if it is the blob [id] names. */
    fun write(id: String, blob: ByteArray): Boolean {
        if (!isFileBlobId(id) || blob.size.toULong() > maxBlobSize() || fileBlobId(blob) != id) return false
        files.writeBlob(id, blob)
        return true
    }

    fun delete(id: String) { if (isFileBlobId(id)) files.deleteBlob(id) }
}

class Vaults(private val files: DeviceStore, private val key: DeviceKeyProvider) {
    /** Every unlock, real or decoy, leaves the same trace in the files. */
    fun level() = files.level()

    /** The blobs of every vault on this device. */
    val blobs = BlobStore(files)

    /**
     * The slots directory starts with 5 to 11 decoys, so the number of files
     * never gives the number of vaults (also not "none"). Call at app start.
     */
    fun ensureSlots() {
        synchronized(files) {
            if (files.hasSlots()) return
            val n = 5 + SecureRandom().nextInt(7)
            files.createSlots((1..n).associate { decoyVaultSlot().let { d -> d.tag to d.blob } })
        }
    }

    /**
     * One device-key operation, so call it right after an approval. Throws
     * [VultiException] for a name that cannot be used or a key outside its window.
     */
    fun slot(name: String): Slot {
        ensureSlots()
        val normal = normalizeVaultName(name) // refuses a bad name before the key is asked
        return Slot(normal, VaultSlot.derive(key, normal), files)
    }

    /**
     * Finding a vault for a name: the name's slot, else the decoy slot. Two
     * device-key operations, so call it right after an approval (both are
     * always made, whichever slot holds the vault). Throws [VultiException]
     * for a name that cannot be used or a key outside its window.
     */
    fun locate(name: String): Located {
        val named = slot(name)
        val decoy = try {
            Slot(named.name, VaultSlot.decoy(key), files)
        } catch (e: Throwable) {
            named.close()
            throw e
        }
        if (named.state != null || decoy.state == null) return Located(named, decoy)
        named.close()
        return Located(decoy, null)
    }

    /**
     * Delete vault: this device only. One new filler keeps the number of slots
     * the same. [blobIds] is the vault's last `VaultContents.blobs` (known only
     * while it is unlocked): its files go with it. [decoy] is the device's
     * decoy slot: the vault's decoy vault goes too, with a filler of its own.
     */
    fun delete(slot: Slot, blobIds: List<String> = emptyList(), decoy: Slot? = null) {
        val vault = slot.state?.vault ?: return
        val hadDecoy = decoy?.state != null
        slot.close()
        decoy?.close()
        blobIds.forEach { blobs.delete(it) }
        Recents.drop(files, slot.tag)
        decoy?.let { Recents.drop(files, it.tag) }
        synchronized(files) {
            files.deleteSlot(slot.tag)
            decoyVaultSlot().let { files.writeSlot(it.tag, it.blob) }
            if (decoy != null && hadDecoy) {
                files.deleteSlot(decoy.tag)
                decoyVaultSlot().let { files.writeSlot(it.tag, it.blob) }
            }
            // The main vault gone: the device's one vault, so none is left.
            if (isMain(vault)) { clearMain(); files.setNoVaultMark(true) }
            // Its locked saves can never join it now.
            val mark = inboxMark(vault)
            files.inbox().forEach { (id, item) -> if (item.startsWith(mark)) files.removeInbox(id) }
        }
    }

    /**
     * Delete vault, asked for while the decoy vault is unlocked: the real
     * vault's slot cannot be found without its name, so everything goes. Every
     * slot (the directory starts again with fresh fillers), the main vault's
     * marker, quick store and inbox, and every blob. The device then has no
     * vault, exactly as after deleting the real one. [open] are the unlocked
     * session's slots, already closed or closed here.
     */
    fun wipe(vararg open: Slot?) {
        open.forEach { it?.close() }
        Recents.dropAll(files)
        synchronized(files) {
            files.deleteAllSlots()
            files.saveMain(null)
            files.saveQuick(null)
            files.saveMainRoster(null)
            files.saveDevicePackage(null)
            files.savePasskeys(null)
            files.saveActivity(null)
            files.saveUses(null)
            files.saveInboxDone(null)
            files.savePeers(null)
            files.inbox().keys.forEach { files.removeInbox(it) }
            files.deleteLegacy()
            // What someone shared is not a vault of this device's: it stays.
            files.inbox().forEach { (id, item) -> if (!isShared(item)) files.removeInbox(id) }
        }
        files.deleteAllBlobs()
        ensureSlots()
        files.setNoVaultMark(true)
    }

    /**
     * Rename, last step (`rename_done`): the vault now lives in the new name's
     * slot, so its old slot goes. No filler: the new slot took its place, so
     * the number of slot files is what it was before the rename. Only that
     * slot: the decoy slot, the main vault's files and the blobs are not named.
     */
    fun retire(old: Slot) {
        old.close()
        Recents.drop(files, old.tag)
        synchronized(files) { files.deleteSlot(old.tag) }
    }

    /**
     * Add device: the vault's new key share and roster, in its slot and in the
     * decoy slot (whose decoy vault keeps a copy of both). The old share is
     * overwritten, so it is gone from this device. Nothing happens when [at]
     * is the decoy vault.
     */
    fun reshared(at: Located, share: ByteArray, roster: Map<Int, ByteArray>, keyUnchecked: UInt? = null) {
        if (at.isDecoy) return
        val real = at.slot.state ?: throw ProtocolException("no vault")
        // The "key not checked" flag is the real vault's only; the decoy slot's copy never has it.
        at.slot.save(real.reshared(share, roster, keyUnchecked))
        at.decoy?.let { d -> d.state?.let { d.save(it.reshared(share, roster)) } }
        if (isMain(real.vault)) recordActivity("device_added")
    }

    // ------------------------------------------------------------ main vault

    /**
     * `Vault.toBytes()` of the vault that Get, Add, Fill and Save use while
     * locked, or null. A vault from before slots existed counts until it is migrated.
     */
    fun mainVault(): ByteArray? = files.loadMain() ?: files.legacyVault()

    fun hasMain(): Boolean = mainVault() != null

    /**
     * Known to hold no vault: it never had one (no slots yet, no old vault),
     * or its main vault was deleted here. The locked home then shows only Scan
     * and Add vault: there is nothing to unlock. Not a secret: a device with a
     * vault shows Get, and one with none says "No vault on this device" anyway.
     */
    fun hasNoVault(): Boolean = files.noVaultMark() || (!files.hasSlots() && files.legacyVault() == null)

    fun isMain(vault: ByteArray): Boolean = mainVault()?.contentEquals(vault) == true

    /** Make [vault] the main vault. Its quick store starts empty and is rebuilt by the caller. */
    fun setMain(vault: ByteArray) {
        synchronized(files) {
            if (isMain(vault)) return
            files.saveQuick(null)
            files.savePasskeys(null)
            files.saveMain(vault)
            files.saveMainRoster(null)
            files.saveDevicePackage(null)
            files.savePeers(null)
            // There from the start, so its being there says nothing.
            if (files.keepsActivity && files.loadActivity() == null) files.saveActivity(ActivityBox().toBytes())
        }
    }

    /** No main vault: the locked home shows only Unlock. */
    fun clearMain() = synchronized(files) {
        files.saveMain(null)
        files.saveQuick(null)
        files.saveMainRoster(null)
        files.saveDevicePackage(null)
        files.savePasskeys(null)
        files.saveActivity(null)
        files.saveUses(null)
        files.saveInboxDone(null)
        files.savePeers(null)
    }

    /** The first vault set up on a device becomes its main vault; [roster] is kept beside it for automatic sync. */
    internal fun setMainIfNone(vault: ByteArray, roster: Map<Int, ByteArray>? = null) = synchronized(files) {
        if (!hasMain()) setMain(vault)
        if (roster != null) MainRoster.keep(files, vault, roster)
    }

    fun loadQuick(): ByteArray? = files.loadQuick()
    fun saveQuick(bytes: ByteArray) = files.saveQuick(bytes)
    fun loadQuickMemo(): ByteArray? = files.loadQuickMemo()
    fun lockedRecent(): ByteArray? = synchronized(files) { files.loadLockedRecent() }
    fun saveLockedRecent(bytes: ByteArray?) = synchronized(files) { files.saveLockedRecent(bytes) }
    fun saveQuickMemo(bytes: ByteArray?) = files.saveQuickMemo(bytes)

    /**
     * Locked Get's uses (APP-UI.md "Locked home", Get): each a login copied
     * while locked, as `sealUnsyncedNote` of kind "used" (needs no key), the
     * newest [USES_KEPT]. Read with the key at the next unlock ([QuickTier]).
     */
    fun useNotes(): List<ByteArray> = synchronized(files) { splitNotes(files.loadUses()) }

    fun addUse(sealed: ByteArray) = synchronized(files) {
        files.saveUses(joinNotes((splitNotes(files.loadUses()) + listOf(sealed)).takeLast(USES_KEPT)))
    }

    /** After they were read into Recent: only [kept] (any added meanwhile) stay. */
    fun keepUses(kept: List<ByteArray>) = synchronized(files) {
        files.saveUses(if (kept.isEmpty()) null else joinNotes(kept))
    }

    private fun splitNotes(bytes: ByteArray?): List<ByteArray> {
        if (bytes == null) return emptyList()
        val out = mutableListOf<ByteArray>()
        var i = 0
        while (i + 4 <= bytes.size) {
            val n = java.nio.ByteBuffer.wrap(bytes, i, 4).int
            if (n < 0 || i + 4 + n > bytes.size) break
            out += bytes.copyOfRange(i + 4, i + 4 + n)
            i += 4 + n
        }
        return out
    }

    private fun joinNotes(notes: List<ByteArray>): ByteArray {
        val b = java.io.ByteArrayOutputStream()
        for (n in notes) { b.write(java.nio.ByteBuffer.allocate(4).putInt(n.size).array()); b.write(n) }
        return b.toByteArray()
    }

    /** The main vault's passkeys for the system's sign-in list; empty without a main vault. */
    fun passkeys(): List<PasskeyIdentity> {
        if (!hasMain()) return emptyList()
        val text = files.loadPasskeys()?.toString(Charsets.UTF_8) ?: return emptyList()
        return try {
            (Json.parse(text) as? List<*>).orEmpty().mapNotNull { o ->
                val m = o as? JsonObject ?: return@mapNotNull null
                PasskeyIdentity(m.str("rp"), m.bytes("id"), m.bytes("user"), m.str("name"))
            }
        } catch (e: Exception) { emptyList() }
    }

    fun savePasskeys(list: List<PasskeyIdentity>) = synchronized(files) {
        files.savePasskeys(if (list.isEmpty()) null else Json.write(list.map {
            mapOf("rp" to it.rpId, "id" to B64.encode(it.credentialId), "user" to B64.encode(it.userHandle), "name" to it.userName)
        }).toByteArray())
    }

    /** One passkey made while locked, listed at once (replacing one with its id). */
    fun addPasskey(p: PasskeyIdentity) = synchronized(files) {
        savePasskeys(passkeys().filterNot { it.credentialId.contentEquals(p.credentialId) } + p)
    }

    // -------------------------------------------------------------- activity

    /** The main vault's activity box, or null: none yet, or not readable. */
    private fun activityBox(): ActivityBox? = files.loadActivity()?.let { try { ActivityBox.fromBytes(it) } catch (e: VultiException) { null } }

    /**
     * The box changed by [change] (a new one if there is none), saved when
     * [change] returns true. Nothing happens on a store that keeps no box.
     */
    fun changeActivity(change: (ActivityBox) -> Boolean) {
        if (!files.keepsActivity) return
        synchronized(files) {
            (activityBox() ?: ActivityBox()).use { box -> if (change(box)) files.saveActivity(box.toBytes()) }
        }
    }

    /** What the box holds now, to tell whether it changed (null: none). */
    fun activityBytes(): ByteArray? = files.loadActivity()

    fun saveActivity(box: ActivityBox) = synchronized(files) { files.saveActivity(box.toBytes()) }

    /**
     * A locked event for the main vault (Get, a refused Get, locked Add,
     * autofill), sealed to its public key: no key needed, and only an
     * unlocked vault reads it. [found]: what the lookup returned, which
     * decides whether the decoy vault may see it. Does nothing without a main
     * vault, and never fails the action it records.
     */
    fun recordActivity(kind: String, site: String = "", name: String = "", found: List<FoundLogin> = emptyList(),
                       now: Long = nowSeconds()) {
        try {
            synchronized(files) {
                if (!files.keepsActivity) return
                val main = mainVault() ?: return
                if (isMember()) return // a published vault: its owner never reads this device's box
                val box = activityBox() ?: ActivityBox()
                box.record(Vault.fromBytes(main), kind, site, name, found, maxOf(0L, now).toULong())
                files.saveActivity(box.toBytes())
            }
        } catch (e: VultiException) {
        }
    }

    // ----------------------------------------------------------------- inbox

    /**
     * A locked save for the main vault: kept until that vault is next
     * unlocked. [note]: what was saved, sealed to this device's quick key
     * (`sealUnsyncedNote`), for the locked home's list of unsynced changes.
     */
    fun addToInbox(vault: ByteArray, sealedEntry: ByteArray, note: ByteArray? = null, blob: String = "", peerNotes: ByteArray? = null) {
        files.addInbox(inboxMark(vault) + sealedEntry, note, if (blob.isEmpty()) null else InboxMeta(blob, false).toBytes(), peerNotes)
        noteMine(vault, sealedEntry)
    }

    /**
     * A locked save for the main vault: the id its entry will have, so an
     * unlocked device does not count it among the changes from the other
     * devices (SPEC.md 6.26). At most [MINE_KEPT], newest last.
     */
    private fun noteMine(vault: ByteArray, sealedEntry: ByteArray) = synchronized(files) {
        if (files.loadMain()?.contentEquals(vault) != true) return@synchronized
        val r = files.loadMainRoster()?.let { MainRoster.fromBytes(it) } ?: return@synchronized
        val id = try { acceptedEntryId(sealedEntry) } catch (e: Exception) { return@synchronized }
        files.saveMainRoster(r.copy(mine = (r.mine - id + id).takeLast(MINE_KEPT)).toBytes())
    }

    /** For `device_hello` (SPEC.md 6.26): when this device last saved the main vault, and its locked saves since. Null: not known. */
    fun seenAndMine(): Pair<Long, List<String>>? = mainRoster()?.takeIf { it.seen > 0 }?.let { it.seen to it.mine }

    /** An unlocked device's count of changes since [seenAndMine], for the locked home. */
    fun saveNews(count: Int) = synchronized(files) {
        val r = files.loadMainRoster()?.let { MainRoster.fromBytes(it) } ?: return@synchronized
        if (files.loadMain() == null || r.news == count) return@synchronized
        files.saveMainRoster(r.copy(news = count).toBytes())
    }

    /** "2 changes from your other devices"; 0: none or not known. */
    fun news(): Int = mainRoster()?.news?.coerceAtLeast(0) ?: 0

    // ------------------------------- notes for the other devices (APP-PROTOCOL "Two locked devices")

    /** The quick keys of the main vault's other devices this device has heard, oldest first. */
    fun peerKeys(): List<ByteArray> = synchronized(files) { readPeers() }

    /** Which key built the quick store (QuickTier: read with that key until the next rebuild). */
    fun storeKeyId(shared: Boolean): String? = synchronized(files) { files.loadStoreKeyId(shared) }
    fun saveStoreKeyId(shared: Boolean, id: String) = synchronized(files) { files.saveStoreKeyId(shared, id) }

    private fun readPeers(): List<ByteArray> = try {
        files.loadPeers()?.let { b ->
            (Json.parseObject(String(b, Charsets.UTF_8))["keys"] as? List<*>).orEmpty().mapNotNull { k ->
                (k as? String)?.let { try { B64.decode(it) } catch (_: ProtocolException) { null } }?.takeIf(::isDeviceKey)
            }
        }.orEmpty()
    } catch (_: Exception) { emptyList() }

    /**
     * Keys another device of the main vault sent (`keys` in `device_hello` /
     * `inbox`): kept, newest last, at most [MAX_PEERS], never [own]. Nothing
     * without a main vault: they go with it.
     */
    fun rememberPeerKeys(keys: List<ByteArray>, own: ByteArray?) = synchronized(files) {
        if (files.loadMain() == null) return@synchronized
        val add = keys.filter { isDeviceKey(it) && (own == null || !it.contentEquals(own)) }
        if (add.isEmpty()) return@synchronized
        val old = readPeers()
        val next = (old.filter { o -> add.none { it.contentEquals(o) } } + add.distinctBy { hex(it) }).takeLast(MAX_PEERS)
        if (next.size == old.size && next.zip(old).all { (a, b) -> a.contentEquals(b) }) return@synchronized
        files.savePeers(Json.write(mapOf("v" to 1, "keys" to next.map { B64.encode(it) })).toByteArray(Charsets.UTF_8))
    }

    /** A locked save's notes for every known peer: `{"<key id>":"<b64>"}`, or null when there are none. */
    fun sealPeerNotes(note: UnsyncedNote): ByteArray? {
        val out = LinkedHashMap<String, String>()
        for (k in peerKeys()) try { out[keyId(k)] = B64.encode(sealUnsyncedNote(k, note)) } catch (_: Exception) {}
        return if (out.isEmpty()) null else Json.write(out).toByteArray(Charsets.UTF_8)
    }

    // ------------------------------------- carrying saves (APP-PROTOCOL "Two locked devices")

    /** A main-vault save as it goes out: item id, the whole item, its blob id ("" for none). */
    class OutSave(val id: String, val item: ByteArray, val blob: String, val notes: Map<String, String> = emptyMap()) {
        val hash: String get() = itemHash(item)
    }

    /** The done list, oldest first. */
    fun inboxDone(): List<String> = synchronized(files) { readDone() }

    private fun readDone(): List<String> =
        files.loadInboxDone()?.let { String(it, Charsets.UTF_8).lines().filter { h -> isItemHash(h) } } ?: emptyList()

    /** Adds [hashes] to the done list (at most [MAX_DONE], the oldest dropped) and deletes the main vault's saves they name. */
    fun settleDone(hashes: Collection<String>) = synchronized(files) {
        val add = hashes.filter { isItemHash(it) }
        if (add.isEmpty()) return@synchronized
        val main = files.loadMain() ?: return@synchronized
        val mark = inboxMark(main)
        val set = add.toHashSet()
        files.inbox().forEach { (id, item) -> if (item.startsWith(mark) && itemHash(item) in set) files.removeInbox(id) }
        val old = readDone()
        val known = old.toHashSet()
        val next = (old + add.filter { known.add(it) }).takeLast(MAX_DONE)
        if (next != old) files.saveInboxDone(next.joinToString("\n").toByteArray(Charsets.UTF_8))
    }

    /** The main vault's saves for [ids], taken in by a host or at an unlock: on the done list, out of the inbox. */
    fun settleInbox(ids: Collection<String>) = synchronized(files) {
        val all = files.inbox()
        settleDone(ids.mapNotNull { all[it]?.let(::itemHash) })
        ids.forEach { files.removeInbox(it) }
    }

    /**
     * Copies another locked device of the vault carried here ([saves]: whole
     * items with their blob ids): kept unless the hash is here already or on
     * the done list, or the item is not for the main vault. [note] makes the
     * kept copy's unsynced note. Returns the blob ids of the kept copies.
     */
    fun keepCarried(saves: List<Pair<ByteArray, String>>, note: () -> ByteArray?): List<String> =
        keepCarried(saves.map { Triple(it.first, it.second, emptyMap<String, String>()) }, null, note)

    /**
     * The same, each save with the notes the device that made it sealed to
     * the vault's devices (`notes`, by key id). The one sealed to [ownKey]
     * becomes the copy's note, so it lists as on that device; [note] is the
     * copy's note without one. All of them are kept, to pass on.
     */
    fun keepCarried(saves: List<Triple<ByteArray, String, Map<String, String>>>, ownKey: ByteArray?,
                    note: () -> ByteArray?): List<String> = synchronized(files) {
        val main = files.loadMain() ?: return@synchronized emptyList()
        val mark = inboxMark(main)
        val have = files.inbox().values.mapTo(HashSet()) { itemHash(it) }
        have.addAll(readDone())
        val mine = ownKey?.let(::keyId)
        val wanted = ArrayList<String>()
        for ((item, blob, notes) in saves.take(MAX_SHARE_SAVES)) {
            if (!item.startsWith(mark) || item.size <= mark.size || item.size > MAX_SHARE_SAVE + mark.size) continue
            if (!have.add(itemHash(item))) continue
            val b = blob.takeIf { isFileBlobId(it) } ?: ""
            val kept = cleanNotes(notes)
            val forMe = mine?.let { kept[it] }?.let { try { B64.decode(it) } catch (_: ProtocolException) { null } }
                ?.takeIf { it.isNotEmpty() && it.size <= MAX_NOTE }
            files.addInbox(item, forMe ?: note(), InboxMeta(b, true).toBytes(),
                if (kept.isEmpty()) null else Json.write(kept).toByteArray(Charsets.UTF_8))
            if (b.isNotEmpty()) wanted += b
        }
        wanted
    }

    /**
     * The inbox items that have not joined their vault yet, oldest first:
     * this device's own (marked for the main vault) and the saves for the
     * owner of the shared logins. Needs no key: an item says which vault it
     * is for and nothing else. Each with whether it is a shared one.
     */
    private fun unsyncedItems(): List<Pair<String, Boolean>> = synchronized(files) {
        val own = files.loadMain()
        val shared = if (isMember()) files.loadShared() else null
        files.inbox().mapNotNull { (id, item) ->
            when {
                isUnsynced(item, own) -> id to false
                isUnsynced(item, shared) -> id to true
                else -> null
            }
        }.sortedWith(compareBy({ files.inboxTime(it.first) }, { it.first }))
    }

    /** How many saves made while locked have not joined their vault yet: the one count of "unsynced" on this device. */
    fun unsyncedCount(): Int = unsyncedItems().size

    /**
     * The unsynced changes, newest first: each item's note through [open]
     * (one device-key operation each, under one approval). An item without a
     * note, or whose note does not open, is listed without a site. At most
     * [limit] are listed; the rest are counted.
     */
    fun unsynced(limit: Int = MAX_UNSYNCED_LISTED, open: (ByteArray) -> UnsyncedNote?): UnsyncedList {
        val items = unsyncedItems().asReversed()
        val notes = synchronized(files) { files.inboxNotes() }
        val changes = items.take(limit).map { (id, shared) ->
            val n = notes[id]?.let { try { open(it) } catch (_: VultiException) { null } }
            if (n != null) UnsyncedChange(n.site, n.username, n.kind, n.at.toLong() * 1000, shared)
            else UnsyncedChange(null, "", "", files.inboxTime(id), shared)
        }
        return UnsyncedList(changes, items.size - changes.size)
    }

    /**
     * At unlock, before the first reconcile: move this vault's locked saves
     * into its log. Returns how many were added.
     */
    internal fun importInbox(slot: Slot, log: VaultLog): Int {
        val mark = inboxMark(slot.state!!.vault)
        val mine = files.inbox().filterValues { it.startsWith(mark) }
        if (mine.isEmpty()) return 0
        var added = 0
        for (item in mine.values) {
            // An item the log refuses can never join; it is dropped with the rest.
            try { log.add(item.copyOfRange(mark.size, item.size)); added++ } catch (_: VultiException) {}
        }
        slot.saveLog(log.toBytes()) // in the blob before it leaves the inbox
        // On the done list too, so a copy another locked device carries is not taken back.
        if (isMain(slot.state!!.vault)) settleInbox(mine.keys) else mine.keys.forEach { files.removeInbox(it) }
        return added
    }

    // -------------------------------------------------------------- sharing

    /** This device's membership, or null: it is not a member (APP-PROTOCOL.md "Sharing"). */
    fun membership(): Membership? = files.loadMembership()?.let { try { Membership.fromBytes(it) } catch (e: ProtocolException) { null } }

    /** A device is a member exactly when it has a membership. */
    fun isMember(): Boolean = files.loadMembership() != null

    /** The owner's vault of what is shared with this device, or null. */
    fun sharedVault(): ByteArray? = if (isMember()) files.loadShared() else null

    fun loadSharedQuick(): ByteArray? = files.loadSharedQuick()
    fun saveSharedQuick(bytes: ByteArray) = files.saveSharedQuick(bytes)

    /** The last package taken, sealed to this device's key: the unlocked vault lists its sites. */
    fun sharedPackage(): ByteArray? = if (isMember()) files.loadPackage() else null

    /** An inbox item for the shared vault (a save for its owner). */
    private fun isShared(item: ByteArray): Boolean {
        val v = files.loadShared() ?: return false
        return item.startsWith(inboxMark(v))
    }

    /**
     * An earlier version kept a member's files in place of the main vault's
     * (a member had no vault of its own). They move beside it. Call at start.
     */
    fun moveMembershipAside() = synchronized(files) {
        val m = membership() ?: return@synchronized
        if (files.loadShared() != null) return@synchronized
        val main = files.loadMain() ?: return@synchronized
        if (vaultMark(main) != m.mark) return@synchronized
        files.saveShared(main)
        files.loadQuick()?.let { files.saveSharedQuick(it) }
        files.saveQuick(null)
        files.savePasskeys(null)
        files.saveMain(null)
    }

    /**
     * An accepted package (step 2-3 of "The package"): [quick] is the shared
     * quick store already rebuilt from its logins. All of it sits beside any
     * vault of the device's own. The membership is written last and removed
     * first ([leave]).
     */
    fun acceptShare(pkg: SharePackage, sealed: ByteArray, quick: ByteArray, ownKey: ByteArray, owner: Long? = null) = synchronized(files) {
        if (mainVault()?.contentEquals(pkg.vault) == true) throw ProtocolException("own vault")
        files.saveShared(pkg.vault)
        files.saveSharedQuick(quick)
        files.savePackage(sealed)
        files.saveMembership(Membership(pkg.member, pkg.from, pkg.seq.toLong(), ownKey,
            // [owner]: a desktop account's owner, pinned at Use and kept from then on.
            pkg.roster.mapKeys { it.key.toInt() }, vaultMark(pkg.vault), owner ?: membership()?.owner, pkg.version.toLong()).toBytes())
    }

    /** Leaving: the membership, the shared vault, its quick store, package and saves go. */
    fun leave() = synchronized(files) {
        if (!isMember()) return@synchronized
        files.saveMembership(null)
        files.loadShared()?.let { v ->
            val mark = inboxMark(v)
            files.inbox().forEach { (id, item) -> if (item.startsWith(mark)) files.removeInbox(id) }
        }
        files.saveShared(null)
        files.saveSharedQuick(null)
        files.savePackage(null)
        files.saveWaitingShare(null)
    }

    /**
     * A member's inbox as it goes out in `share_hello`: (item id, save) for
     * the published vault, at most [MAX_SHARE_SAVES], whose base64 fits one
     * frame with room to spare. The rest wait for the next scan. A save over
     * [MAX_SHARE_SAVE] bytes can never be taken in, so it is dropped here.
     */
    fun sharedSaves(maxEncoded: Int = MAX_FRAME / 2): List<Pair<String, ByteArray>> = synchronized(files) {
        val shared = sharedVault() ?: return@synchronized emptyList()
        val mark = inboxMark(shared)
        val out = ArrayList<Pair<String, ByteArray>>()
        var size = 0
        for ((id, item) in files.inbox()) {
            if (!item.startsWith(mark)) continue
            val save = item.copyOfRange(mark.size, item.size)
            if (save.isEmpty() || save.size > MAX_SHARE_SAVE) { files.removeInbox(id); continue }
            val encoded = (save.size + 2) / 3 * 4 + 3
            if (out.size >= MAX_SHARE_SAVES || size + encoded > maxEncoded) continue
            size += encoded
            out += id to save
        }
        out
    }

    /** Remove inbox items by id (the saves a member delivered). */
    fun removeInbox(ids: List<String>) = synchronized(files) { ids.forEach { files.removeInbox(it) } }

    // ------------------------------------------------------- automatic sync

    /** The main vault's roster as kept beside it, or null (no main vault, or not written yet). */
    fun mainRoster(): MainRoster? = synchronized(files) {
        if (files.loadMain() == null) null else files.loadMainRoster()?.let { MainRoster.fromBytes(it) }
    }

    /**
     * A locked device learned a peer's tailcat address during automatic sync:
     * kept in the copy beside the main vault's roster ([MainRoster.tcs]).
     */
    fun rememberMainTc(deviceId: Int, tc: String) = synchronized(files) {
        val r = files.loadMainRoster()?.let { MainRoster.fromBytes(it) } ?: return@synchronized
        if (deviceId !in r.roster.keys || r.tcs[deviceId] == tc) return@synchronized
        files.saveMainRoster(r.copy(tcs = r.tcs + (deviceId to tc)).toBytes())
    }

    /** This device on tailcat, or null when the library is not there (APP-PROTOCOL.md "Over tailcat"). */
    fun tailcat(): TailcatNode? = TailcatNode.of(files)

    /** The `seq` of the last device package a Get used (0: none). */
    fun deviceSeq(): Long = mainRoster()?.seq ?: 0L

    /** A device package that came for the main vault: replaces any waiting one. */
    fun storeDevicePackage(sealed: ByteArray) = synchronized(files) { if (files.loadMain() != null) files.saveDevicePackage(sealed) }

    /** The device package waiting for the next Get, or null. */
    fun devicePackage(): ByteArray? = synchronized(files) { if (files.loadMain() == null) null else files.loadDevicePackage() }

    /** Remove the waiting device package if it is still [sealed] (a newer one may have come meanwhile); [usedSeq] > 0: a Get used it. */
    fun dropDevicePackage(sealed: ByteArray? = null, usedSeq: Long = 0) = synchronized(files) {
        val held = files.loadDevicePackage()
        if (held != null && (sealed == null || held.contentEquals(sealed))) files.saveDevicePackage(null)
        if (usedSeq > 0) mainRoster()?.let { if (usedSeq > it.seq) files.saveMainRoster(it.copy(seq = usedSeq).toBytes()) }
    }

    /** A member's share package from an automatic sync, kept sealed until the next Get. */
    /**
     * A package from automatic sync, kept sealed for the next Get, with the
     * `version` and `seq` its host sent beside it. Two owner devices may
     * both send one: it replaces the waiting one, and counts at all, only
     * if it is newer than both the waiting one and the one in use, so a
     * device that has not yet synced a change cannot undo another's. The
     * Get checks the package's own `version` and `seq` again. False: kept
     * what it has.
     */
    fun storeWaitingShare(sealed: ByteArray, version: Long = 0, seq: Long = 0): Boolean = synchronized(files) {
        val m = membership() ?: return@synchronized false
        val held = WaitingShare.from(files.loadWaitingShare())
        val newer = (held == null || held.older(version, seq)) && m.older(version, seq)
        if (newer) files.saveWaitingShare(WaitingShare(sealed, version, seq).toBytes())
        newer
    }

    fun waitingShare(): ByteArray? = synchronized(files) { if (isMember()) WaitingShare.from(files.loadWaitingShare())?.sealed else null }

    /** Remove the waiting share package if it is still [sealed]. */
    fun dropWaitingShare(sealed: ByteArray? = null) = synchronized(files) {
        val held = WaitingShare.from(files.loadWaitingShare())
        if (held != null && (sealed == null || held.sealed.contentEquals(sealed))) files.saveWaitingShare(null)
    }

    /**
     * A locked device's inbox as it goes out in `device_hello`: (item id,
     * whole inbox item, its vault mark included) for the main vault, at most
     * [MAX_SHARE_SAVES], fitting one frame with room to spare.
     */
    fun mainSaves(maxEncoded: Int = MAX_FRAME / 2): List<OutSave> = synchronized(files) {
        val main = files.loadMain() ?: return@synchronized emptyList()
        val mark = inboxMark(main)
        val meta = files.inboxMeta()
        val peerNotes = files.inboxPeerNotes()
        val out = ArrayList<OutSave>()
        var size = 0
        for ((id, item) in files.inbox().entries.sortedWith(compareBy({ files.inboxTime(it.key) }, { it.key }))) {
            if (!item.startsWith(mark) || item.size <= mark.size) continue
            if (item.size > MAX_SHARE_SAVE + mark.size) continue
            val notes = peerNotes[id]?.let(::parseNotes).orEmpty()
            val encoded = (item.size + 2) / 3 * 4 + 3 + 70 + notes.entries.sumOf { it.key.length + it.value.length + 6 }
            if (out.size >= MAX_SHARE_SAVES || size + encoded > maxEncoded) continue
            size += encoded
            out += OutSave(id, item, meta[id]?.let { InboxMeta.from(it) }?.blob ?: "", notes)
        }
        out
    }

    /** How many of the main vault's saves are this device's own, not carried for another (the daily reminder). */
    fun ownSaveIds(): Set<String> = synchronized(files) {
        val meta = files.inboxMeta()
        files.inbox().keys.filterTo(HashSet()) { meta[it]?.let { m -> InboxMeta.from(m) }?.carried != true }
    }

    // ---------------------------------------------------------------- legacy

    /**
     * A vault stored before slots existed moves into the slot for the default
     * name and becomes the main vault (its quick store stays as it is). One
     * device-key operation, so call it right after an approval.
     */
    fun migrateLegacy() {
        val old = files.loadLegacy() ?: return
        val slot = slot(defaultVaultName())
        try {
            synchronized(files) {
                // Never the case in practice: this runs before anything else can fill that slot.
                if (slot.state?.vault?.contentEquals(old.vault) == false) return
                if (slot.state == null) slot.save(VaultState(old.share, old.roster, old.vault, old.log))
                files.saveMain(old.vault)
                files.deleteLegacy()
            }
        } finally {
            slot.close()
        }
    }

    companion object {
        /** Most hashes on the done list. */
        const val MAX_DONE = 4096
        /** Most peer keys kept ([rememberPeerKeys]). */
        const val MAX_PEERS = 8
        /** Most notes kept beside one carried save, and the largest one (bytes; base64 at most 4096 characters). */
        const val MAX_SAVE_NOTES = 16
        const val MAX_NOTE = 3072

        /** A quick device key as sent: X9.63, uncompressed P-256. */
        fun isDeviceKey(k: ByteArray): Boolean = k.size == 65 && k[0] == 4.toByte()

        /** A quick key's id in a save's notes: hex of the first 8 bytes of its SHA-256. */
        fun keyId(key: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(key).copyOf(8))

        private fun isKeyId(s: String) = s.length == 16 && s.all { it in '0'..'9' || it in 'a'..'f' }

        /** A save's notes as received or kept: at most [MAX_SAVE_NOTES], by key id, none over 4096 base64 characters. */
        fun cleanNotes(notes: Map<*, *>): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for ((k, v) in notes) {
                if (out.size >= MAX_SAVE_NOTES) break
                if (k is String && isKeyId(k) && v is String && v.isNotEmpty() && v.length <= 4096) out[k] = v
            }
            return out
        }

        /** A kept ".notes" file, read back. */
        fun parseNotes(bytes: ByteArray): Map<String, String> =
            try { cleanNotes(Json.parseObject(String(bytes, Charsets.UTF_8))) } catch (_: Exception) { emptyMap() }

        /** An inbox item's name between devices: hex of the first 16 bytes of SHA-256 of the whole item. */
        fun itemHash(item: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(item).copyOf(16))

        fun isItemHash(s: String): Boolean = s.length == 32 && s.all { it in '0'..'9' || it in 'a'..'f' }

        /** What ties an inbox item to its vault: the first 8 bytes of SHA-256(`Vault.toBytes()`). */
        fun inboxMark(vault: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(vault).copyOf(8)

        /**
         * The one test of "unsynced": an inbox item ([head]: at least its
         * first 8 bytes) is a save that has not joined [vault] yet. The
         * locked home's label and list and the daily reminder all use it.
         */
        fun isUnsynced(head: ByteArray, vault: ByteArray?): Boolean {
            val mark = inboxMark(vault ?: return false)
            return head.size >= mark.size && head.copyOf(mark.size).contentEquals(mark)
        }
    }
}

private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
    size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

/** A device's own name as sent in `unlock_request` / `partial` and shown as "Linked to <name>". */
fun roleName(deviceId: Int?): String = "Other device"

/**
 * The waiting share package on disk: "VWS1", the `version` and `seq` its
 * host sent (8 bytes each, big-endian), then the sealed package. Anything
 * else is an earlier app's bare package, read as version 0, seq 0.
 */
class WaitingShare(val sealed: ByteArray, val version: Long, val seq: Long) {
    fun older(version: Long, seq: Long): Boolean = version > this.version || (version == this.version && seq > this.seq)

    fun toBytes(): ByteArray = java.nio.ByteBuffer.allocate(MAGIC.size + 16 + sealed.size)
        .put(MAGIC).putLong(version).putLong(seq).put(sealed).array()

    companion object {
        private val MAGIC = "VWS1".toByteArray(Charsets.US_ASCII)

        fun from(bytes: ByteArray?): WaitingShare? {
            bytes ?: return null
            if (bytes.size < MAGIC.size + 16 || !bytes.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) return WaitingShare(bytes, 0, 0)
            val b = java.nio.ByteBuffer.wrap(bytes, MAGIC.size, 16)
            return WaitingShare(bytes.copyOfRange(MAGIC.size + 16, bytes.size), b.long, b.long)
        }
    }
}

/** The most notes one look at the unsynced changes opens. */
const val MAX_UNSYNCED_LISTED = 50
/** Locked Get uses kept for the next unlock ([Vaults.addUse]); one key operation each when read. */
const val USES_KEPT = 20

/** How many of its own locked saves a device keeps the ids of (MainRoster.mine). */
const val MINE_KEPT = 256

/**
 * One save made while locked that has not joined its vault yet, as the
 * locked home lists it. Never a password. [site] null: saved without a note.
 * [kind]: "add", "edit", "passkey" or "file" (a file dropped while locked:
 * [site] its label, [username] its file name). [shared]: saved to the logins someone
 * shared with this device, so their owner gets it.
 */
data class UnsyncedChange(val site: String?, val username: String, val kind: String, val atMs: Long, val shared: Boolean) {
    val what: String get() = when (kind) {
        "add" -> "Added"
        "edit" -> "Edited"
        "passkey" -> "Passkey added"
        "file" -> "File added"
        "carried" -> "Not in the vault yet"
        else -> "Saved change"
    }

    /** The line's title: the site, or for a copy carried for another device ("carried": [site] is its name), "Saved on <name>". */
    val title: String? get() = if (kind == "carried" && site != null) "Saved on $site" else site
}

/** What the locked home's "unsynced changes" shows; [more]: further changes, not listed. */
data class UnsyncedList(val changes: List<UnsyncedChange>, val more: Int)

/** "1 unsynced change", "3 unsynced changes". */
fun unsyncedLabel(count: Int): String = if (count == 1) "1 unsynced change" else "$count unsynced changes"

/** "1 change from your other devices", "2 changes from your other devices" (SPEC.md 6.26). */
fun newsLabel(count: Int): String = if (count == 1) "1 change from your other devices" else "$count changes from your other devices"

/**
 * What is kept in the clear beside an inbox item (APP-PROTOCOL.md "Two
 * locked devices"): a file save's blob id, and whether the item is a copy
 * carried for another device. JSON `{"blob":"<id>","carried":true}`.
 */
data class InboxMeta(val blob: String, val carried: Boolean) {
    fun toBytes(): ByteArray = Json.write(mapOf("blob" to blob, "carried" to carried)).toByteArray(Charsets.UTF_8)

    companion object {
        fun from(bytes: ByteArray): InboxMeta? = try {
            val o = Json.parseObject(String(bytes, Charsets.UTF_8))
            InboxMeta((o["blob"] as? String)?.takeIf { isFileBlobId(it) } ?: "", o["carried"] == true)
        } catch (_: Exception) { null }
    }
}
