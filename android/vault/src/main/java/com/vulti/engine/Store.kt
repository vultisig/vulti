// What a device keeps on disk (APP-PROTOCOL.md "Vaults on a device"). Plain
// Kotlin. Each vault is one sealed blob in a slot found only by the vault's
// name; nothing here lists the vaults or stores a name or a tag outside a blob.
// The vault's decoy vault ("The decoy vault") is in one more slot, which every
// other name opens; nothing on disk says which of the two a name opened.
package com.vulti.engine

import uniffi.vulti_ffi.*
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Pinned device identities (docs/PQ-HYBRID.md 4): the P-256 key (X9.63,
 * 65 bytes), then the ML-DSA-65 key (1952 bytes), 2017 in all. The P-256
 * half names the device.
 */
object Pins {
    const val EC_LEN = 65
    const val FULL_LEN = 65 + 1952

    /** An identity as pins carry it: 2017 bytes, an uncompressed P-256 point first. */
    fun valid(k: ByteArray): Boolean = k.size == FULL_LEN && k[0] == 4.toByte()

    /** The same device: the same P-256 key (the first 65 bytes), whatever else either carries. */
    fun same(a: ByteArray, b: ByteArray): Boolean {
        if (a.size < EC_LEN || b.size < EC_LEN) return false
        for (i in 0 until EC_LEN) if (a[i] != b[i]) return false
        return true
    }

    /**
     * The owner's devices in a share package (APP-PROTOCOL.md "The package"): one to three, as a vault may
     * be on one device alone (SPEC.md 6.27), each with a whole identity. How few there are proves nothing:
     * who the package is from is checked apart from this.
     */
    fun validOwners(roster: Map<Int, ByteArray>): Boolean =
        roster.isNotEmpty() && roster.keys.all { it in 1..3 } && roster.values.all { valid(it) }

    /** A key for "distinct devices" checks: hex of the P-256 key. */
    fun deviceOf(k: ByteArray): String = hex(k.copyOf(minOf(k.size, EC_LEN)))
}

/**
 * The key share a key change (Export emergency key, Add device) replaced on
 * this device, kept until every device in [pending] is known to hold the new
 * one: a device left on the old key still unlocks with this one (APP-PROTOCOL.md
 * "Unlock"). Only ever the one before the current share. In the slot:
 * `"prev": {"share": <base64, as the blob's "share">, "pending": [ids]}`.
 */
class PrevShare(
    /** SECRET: `KeyShare.toBytes()` of the share before the current one. */
    val share: ByteArray,
    /** Ids of the devices that have not yet shown they hold the current share. Never empty. */
    val pending: Set<Int>,
) {
    fun json(): Map<String, Any> = mapOf("share" to B64.encode(share), "pending" to pending.sorted())

    /** Without [id] in the pending set; null when it was the last one. */
    fun without(id: Int): PrevShare? = (pending - id).let { if (it.isEmpty()) null else PrevShare(share, it) }

    companion object {
        /** A stored "prev" (absent in most blobs); one that does not read, or waits for no device, is none. */
        fun parse(v: Any?): PrevShare? {
            val m = v as? Map<*, *> ?: return null
            val share = try { B64.decode(m["share"] as? String ?: return null) } catch (e: Exception) { return null }
            val pending = (m["pending"] as? List<*>).orEmpty()
                .mapNotNull { n -> (n as? Number)?.takeIf { it !is Double }?.toInt()?.takeIf { it in 1..3 } }.toSet()
            return if (share.isEmpty() || pending.isEmpty()) null else PrevShare(share, pending)
        }
    }
}

/** One vault's whole state on this device: the contents of its slot blob. */
class VaultState(
    /** SECRET: `KeyShare.toBytes()`. It lives in the blob and nowhere else. */
    val share: ByteArray,
    /** Identity keys by device id 1, 2, 3: 2017 bytes each ([Pins]). */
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
    /**
     * The share before the last key change, while a device may still be on it
     * ([PrevShare]); null: none. The decoy slot keeps a copy, as of the share.
     */
    val prev: PrevShare? = null,
    /** When each of [tcs] was first used by its device (Unix seconds, `tcs_at`); none: not said. */
    val tcsAt: Map<Int, Long> = emptyMap(),
    /** One-device vaults: where the automatic backup goes ([AutoBackup]); null: off. Kept in `"backup"`, beside the mark. */
    val autoBackup: AutoBackup? = null,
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
    fun idOf(key: ByteArray): Int? = roster.entries.firstOrNull { Pins.same(it.value, key) }?.key

    fun with(log: ByteArray = this.log, names: Map<Int, String> = this.names, addrs: Map<Int, List<String>> = this.addrs,
             keyUnchecked: UInt? = this.keyUnchecked, tcs: Map<Int, String> = this.tcs, backup: BackupMark? = this.backup,
             tcsAt: Map<Int, Long> = this.tcsAt, autoBackup: AutoBackup? = this.autoBackup) =
        VaultState(share, roster, vault, log, names, deviceId, addrs, keyUnchecked, recent, tcs, backup, prev, tcsAt.filterKeys { it in tcs.keys }, autoBackup)

    /** Refresh device key: the same state with [roster] (a device pinned again). */
    fun withRoster(roster: Map<Int, ByteArray>) = VaultState(share, roster, vault, log, names, deviceId, addrs, keyUnchecked, recent, tcs, backup, prev, tcsAt, autoBackup)

    fun withRecent(recent: Map<String, Long>) = VaultState(share, roster, vault, log, names, deviceId, addrs, keyUnchecked, recent, tcs, backup, prev, tcsAt, autoBackup)

    /**
     * This state with what goes with the key share of [newer], as the key change wrote it: its
     * share, roster and previous share, its "key not checked" flag, and its books of names and
     * addresses (a key change drops a replaced device's). What a copy read before a key change
     * saves, so that it never puts the share from before back, drops a flag the key change set
     * or writes a name or address from before it ([Slot.save]). The rest (the log, the backup
     * mark) is this copy's. The same set on every platform (APP-PROTOCOL.md "Vaults on a device").
     */
    fun withKeyOf(newer: VaultState) =
        VaultState(newer.share, newer.roster, vault, log, newer.names, newer.deviceId, newer.addrs, newer.keyUnchecked, recent, newer.tcs, backup, newer.prev, newer.tcsAt, autoBackup)

    /** The same state with [prev] as the previous share (null: none kept). */
    fun withPrev(prev: PrevShare?) = VaultState(share, roster, vault, log, names, deviceId, addrs, keyUnchecked, recent, tcs, backup, prev, tcsAt, autoBackup)

    /**
     * Add device: the new key share and roster. The name of a device whose
     * key changed (the lost phone) is dropped; the new phone gives its own at
     * its first unlock. [pending]: the devices that have yet to show they
     * hold their new share; while there are any, the share this one replaces
     * is kept ([prev]). With none, no previous share is kept: never more than
     * one, and never one older than the share replaced here.
     */
    fun reshared(share: ByteArray, roster: Map<Int, ByteArray>, keyUnchecked: UInt? = null, pending: Set<Int> = emptySet()): VaultState {
        val waiting = pending.filter { it != deviceId && it in 1..3 }.toSet()
        return VaultState(share, roster, vault, log, names.filterKeys { id -> sameAt(id, roster) }, deviceId,
            addrs.filterKeys { id -> sameAt(id, roster) }, keyUnchecked, recent,
            tcs.filterKeys { id -> sameAt(id, roster) }, backup,
            if (waiting.isEmpty()) null else PrevShare(this.share, waiting), tcsAt.filterKeys { id -> sameAt(id, roster) }, autoBackup)
    }

    private fun sameAt(id: Int, other: Map<Int, ByteArray>): Boolean {
        val a = roster[id] ?: return false
        val b = other[id] ?: return false
        return Pins.same(a, b)
    }

    /**
     * The blob as bytes. The key share, vault and log (megabytes of log) go
     * in as base64 bytes, copied whole: building them as one JSON string took
     * seconds on a phone, at every save. The rest is written as JSON.
     */
    fun toBlob(): ByteArray {
        val enc = java.util.Base64.getEncoder()
        val big = listOf("share" to enc.encode(share), "vault" to enc.encode(vault), "log" to enc.encode(log))
        val rest = Json.write(mapOf("v" to 1,
            "roster" to roster.toSortedMap().mapKeys { it.key.toString() }.mapValues { B64.encode(it.value) },
            "names" to names.toSortedMap().mapKeys { it.key.toString() },
            "addrs" to addrs.toSortedMap().mapKeys { it.key.toString() },
        ) + (keyUnchecked?.let { mapOf("key_unchecked" to it.toLong()) } ?: emptyMap())
            + Tailcat.fields(tcs, tcsAt)
            + (if (recent.isEmpty()) emptyMap() else mapOf("recent" to recent.toSortedMap()))
            + (if (backup == null && autoBackup == null) emptyMap()
               else mapOf("backup" to (backup?.json() ?: emptyMap()) + (autoBackup?.json() ?: emptyMap())))
            + (prev?.let { mapOf("prev" to it.json()) } ?: emptyMap())).toByteArray(Charsets.UTF_8)
        // {"share":"…","vault":"…","log":"…",  then the rest without its "{".
        val heads = big.map { (k, _) -> "\"$k\":\"".toByteArray(Charsets.UTF_8) }
        val out = ByteArray(1 + big.indices.sumOf { heads[it].size + big[it].second.size + 2 } + rest.size - 1)
        var at = 0
        out[at++] = '{'.code.toByte()
        for (i in big.indices) {
            heads[i].copyInto(out, at); at += heads[i].size
            big[i].second.copyInto(out, at); at += big[i].second.size
            out[at++] = '"'.code.toByte(); out[at++] = ','.code.toByte()
        }
        rest.copyInto(out, at, 1)
        return out
    }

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
                prev = PrevShare.parse(j["prev"]),
                tcsAt = Tailcat.parseAt(j["tcs_at"]),
                autoBackup = AutoBackup.parse(j["backup"]),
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
 * One-device vaults: automatic backup is on. After every change the app writes
 * the encrypted backup as [file] in [folder] (Android: the tree URI it was
 * given; desktop: the folder's path), replacing the last one. In the slot's
 * `"backup"`, with or without a mark: `{"folder": …, "file": …}`.
 */
data class AutoBackup(val folder: String, val file: String) {
    fun json(): Map<String, Any> = mapOf("folder" to folder, "file" to file)

    companion object {
        /** A new file name: never the vault's name, and not the same in two folders. */
        fun newFileName(): String {
            val r = ByteArray(3).also { java.security.SecureRandom().nextBytes(it) }
            return "Vulti backup " + r.joinToString("") { "%02x".format(it) } + ".vultibackup"
        }

        fun parse(v: Any?): AutoBackup? {
            val j = v as? Map<*, *> ?: return null
            val folder = (j["folder"] as? String)?.takeIf { it.isNotEmpty() } ?: return null
            val file = (j["file"] as? String)?.takeIf { it.isNotEmpty() } ?: return null
            return AutoBackup(folder, file)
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

        /** [entries] are what the backup at [mark] held: nothing for an automatic backup to write. */
        fun holds(mark: BackupMark?, entries: List<Entry>): Boolean =
            mark != null && of(entries, mark.at) == mark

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
    /** The owner's identity keys ([Pins]), by device id: pinned for later `share` sessions. */
    val roster: Map<Int, ByteArray>,
    /** [vaultMark] of the published vault. */
    val mark: String,
    /** The owner's uid: a Mac account only. */
    val owner: Long? = null,
    /** The `version` (the owner's vault log version) of the package it holds; 0 from an older owner app. */
    val version: Long = 0,
    /** The owner's devices' tailcat addresses, by device id, as they sent them: a member dials them from any network. */
    val tcs: Map<Int, String> = emptyMap(),
    /** When each of [tcs] was first used by its device (`tcs_at`). */
    val tcsAt: Map<Int, Long> = emptyMap(),
) {
    /** A package of [version] and [seq] holds newer content than this one: version first, then seq. */
    fun older(version: Long, seq: Long): Boolean = version > this.version || (version == this.version && seq > this.seq)

    /** The identity keys a later `share` session may reach, sorted by id. */
    fun pinned(): List<ByteArray> = roster.toSortedMap().values.toList()

    /** The owner device whose identity is [identity], or null. */
    fun idOf(identity: ByteArray): Int? = roster.entries.firstOrNull { Pins.same(it.value, identity) }?.key

    fun toBytes(): ByteArray = Json.write(LinkedHashMap<String, Any?>().apply {
        put("v", 1)
        put("member", member)
        put("from", from)
        put("seq", seq)
        put("key", B64.encode(key))
        put("roster", roster.toSortedMap().mapKeys { it.key.toString() }.mapValues { B64.encode(it.value) })
        if (owner != null) put("owner", owner)
        if (version > 0) put("version", version)
        putAll(Tailcat.fields(tcs, tcsAt))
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
                Tailcat.parseAll(j["tcs"]), Tailcat.parseAt(j["tcs_at"]),
            )
        }
    }
}

/**
 * Automatic sync: the main vault's roster (public identity keys only), kept
 * beside the main vault and written whenever the main vault is saved, so a
 * locked device knows whom to pin; and the `seq` of the last device package
 * a Get used. `{"v":1,"roster":{"1":"<b64>",...},"seq":<seq>}`. Also the
 * vault's phone members ([members], `"members"`), written while unlocked,
 * so a locked device takes a member's saves too ("A member, while locked").
 * None of it says what the vault holds.
 */
data class MainRoster(
    val roster: Map<Int, ByteArray>,
    val seq: Long = 0,
    /** A copy of the other devices' tailcat addresses, for automatic sync while locked: `"tcs"`. */
    val tcs: Map<Int, String> = emptyMap(),
    /** The vault's phone members (id, identity key, device key), as the unlocked vault last listed them. */
    val members: List<KeptMember> = emptyList(),
    /** When this device last saved the main vault, unix seconds; 0: not known (an older copy). */
    val seen: Long = 0,
    /**
     * This device's locked saves since [seen]: the entry id each will have
     * (`acceptedEntryId`) and its record id (a pending save's), newest last.
     */
    val mine: List<String> = emptyList(),
    /** Changes on the other devices since [seen], as an unlocked one last counted them; -1: none counted. */
    val news: Int = -1,
    /**
     * The shared logins with a code ([codeLoginHash] each, never a site in the
     * clear), written with [members]: a locked device takes a member's ask
     * for a code only for one of these (SPEC.md 6.30).
     */
    val codeLogins: List<String> = emptyList(),
    /**
     * What those changes are, and what was used on the other devices since
     * [seen] (SPEC.md 6.26): the notes an unlocked device sealed to this
     * one's quick key with its count (base64), changes first, each part
     * newest first. For this [seen] only: a save of the main vault writes
     * the roster without them.
     */
    val newsNotes: List<String> = emptyList(),
    /** When the unlocked device made [news] and [newsNotes], by its clock: one passed on by a locked device is taken only when newer. */
    val newsAt: Long = 0,
    /** When each of [tcs] was first used by its device (`tcs_at`). */
    val tcsAt: Map<Int, Long> = emptyMap(),
    /**
     * What the main vault held when this device last had it open
     * ([NewsTag.have]): a tag for each entry and pending save changed after
     * [from]. Said with [seen], so a change this device lacks is counted
     * for it even when it was made before [seen] and joined the vault
     * after. [from] 0: not known.
     */
    val have: List<String> = emptyList(),
    val from: Long = 0,
    /** The vault's co-signers, removed ones too (SPEC.md 6.35): beside the roster, never in it. */
    val cosigners: List<CosignerEntry> = emptyList(),
    /** This device's own 2FA pieces ([CosignPhone.pieceId]) to their entry ids, for asking a co-signer while locked. */
    val cosignCodes: Map<String, String> = emptyMap(),
    /** When each co-signer last helped here, unix seconds. */
    val cosignUsed: Map<Int, Long> = emptyMap(),
    /** The members the owner removed, and when, written with [members]; null: they came without times (26.9 and earlier). */
    val membersGone: Map<String, Long>? = null,
) {
    fun toBytes(): ByteArray = Json.write(mapOf(
        "v" to 1,
        "roster" to roster.toSortedMap().mapKeys { it.key.toString() }.mapValues { B64.encode(it.value) },
        "seq" to seq,
    ) + Tailcat.fields(tcs, tcsAt) +
        (if (members.isEmpty()) emptyMap() else mapOf("members" to members.map { it.toJson() })) +
        (if (membersGone == null) emptyMap() else mapOf("membersGone" to membersGone.toSortedMap())) +
        (if (seen > 0) mapOf("seen" to seen) else emptyMap()) +
        (if (mine.isEmpty()) emptyMap() else mapOf("mine" to mine)) +
        (if (news >= 0) mapOf("news" to news) else emptyMap()) +
        (if (newsNotes.isEmpty()) emptyMap() else mapOf("changes" to newsNotes)) +
        (if (newsAt > 0) mapOf("newsAt" to newsAt) else emptyMap()) +
        (if (from > 0) mapOf("have" to have, "from" to from) else emptyMap()) +
        (if (cosigners.isEmpty()) emptyMap() else mapOf("cosigners" to cosigners.map { it.toJson() })) +
        (if (cosignCodes.isEmpty()) emptyMap() else mapOf("cosign_codes" to cosignCodes)) +
        (if (cosignUsed.isEmpty()) emptyMap() else mapOf("cosign_used" to cosignUsed.mapKeys { it.key.toString() })) +
        (if (codeLogins.isEmpty()) emptyMap() else mapOf("codeLogins" to codeLogins))).toByteArray(Charsets.UTF_8)

    /** This device's id in the roster, or null. */
    fun idOf(key: ByteArray): Int? = roster.entries.firstOrNull { Pins.same(it.value, key) }?.key

    /** The kept member whose identity key is [identity], or null. */
    fun memberOf(identity: ByteArray): KeptMember? = members.firstOrNull { Pins.same(it.identity, identity) }

    companion object {
        fun fromBytes(bytes: ByteArray): MainRoster? = try {
            val j = Json.parseObject(String(bytes, Charsets.UTF_8))
            if ((j["v"] as? Number)?.toInt() != 1) null
            else MainRoster(j.obj("roster").map { (k, v) -> k.toInt() to B64.decode(v as String) }.toMap(),
                (j["seq"] as? Number)?.toLong() ?: 0L, Tailcat.parseAll(j["tcs"]),
                (j["members"] as? List<*>).orEmpty().take(MAX_KEPT_MEMBERS).mapNotNull { KeptMember.from(it) },
                (j["seen"] as? Number)?.toLong() ?: 0L,
                (j["mine"] as? List<*>).orEmpty().filterIsInstance<String>(),
                (j["news"] as? Number)?.toInt() ?: -1,
                (j["codeLogins"] as? List<*>).orEmpty().filterIsInstance<String>().filter { it.length == 64 }.take(MAX_CODE_LOGINS),
                (j["changes"] as? List<*>).orEmpty().filterIsInstance<String>().filter { it.length <= MAX_NEWS_NOTE }.take(NEWS_NOTES_KEPT),
                (j["newsAt"] as? Number)?.toLong() ?: 0L,
                Tailcat.parseAt(j["tcs_at"]),
                (j["have"] as? List<*>).orEmpty().filterIsInstance<String>().filter(NewsTag::isTag).take(NewsTag.KEPT),
                (j["from"] as? Number)?.toLong() ?: 0L,
                (j["cosigners"] as? List<*>).orEmpty().mapNotNull { CosignerEntry.from(it) },
                (j["cosign_codes"] as? Map<*, *>).orEmpty().entries.mapNotNull { (k, v) -> if (k is String && v is String) k to v else null }.toMap(),
                (j["cosign_used"] as? Map<*, *>).orEmpty().entries.mapNotNull { (k, v) ->
                    (k as? String)?.toIntOrNull()?.let { id -> (v as? Number)?.toLong()?.let { id to it } } }.toMap(),
                KeptMember.gone(j["membersGone"]))
        } catch (e: Exception) { null }

        /** Write [roster] beside the main vault if [vault] is the main vault and it changed. */
        internal fun keep(files: DeviceStore, vault: ByteArray, roster: Map<Int, ByteArray>, tcs: Map<Int, String> = emptyMap(),
                          tcsAt: Map<Int, Long> = emptyMap()) {
            synchronized(files) {
                if (files.loadMain()?.contentEquals(vault) != true) return
                val old = files.loadMainRoster()?.let { fromBytes(it) }
                fun same(id: Int): Boolean { val a = old?.roster?.get(id) ?: return false; val b = roster[id] ?: return false; return Pins.same(a, b) }
                // Addresses learned while locked stay, for devices whose key did not change, unless the slot's are newer.
                val oldTcs = old?.tcs.orEmpty().filterKeys { id -> same(id) }
                val oldAt = old?.tcsAt.orEmpty().filterKeys { it in oldTcs.keys }
                val (merged, mergedAt) = Tailcat.merge(oldTcs, oldAt, tcs, tcsAt) { true } ?: (oldTcs to oldAt)
                // The main vault was saved: this device has seen it all now (SPEC.md 6.26), so the
                // time moves on and its own saves and the count from another device are done with.
                // What it had stays until said again ([Vaults.noteHave], at each change): it still has all of it.
                files.saveMainRoster(MainRoster(roster, old?.seq ?: 0, merged, old?.members.orEmpty(), seen = nowSeconds(),
                    codeLogins = old?.codeLogins.orEmpty(), tcsAt = mergedAt, have = old?.have.orEmpty(), from = old?.from ?: 0,
                    cosigners = old?.cosigners.orEmpty(), cosignCodes = old?.cosignCodes.orEmpty(), cosignUsed = old?.cosignUsed.orEmpty(),
                    membersGone = old?.membersGone).toBytes())
            }
        }
    }
}

/** The most notes about the other devices' changes one message carries and one look opens ([MainRoster.newsNotes]). */
const val NEWS_NOTES_KEPT = 50

/** The longest such note, in base64 characters. */
const val MAX_NEWS_NOTE = 4096

/** How many ids of its own locked saves a device keeps ([MainRoster.mine]): two per save. */
const val MINE_KEPT = 512

/** The most ids an ask carries of the saves the device holds ([RelayAsk]): the newest. */
const val MINE_RELAYED = MINE_KEPT

/**
 * What a device has, said without saying what it is (SPEC.md 6.26): eight
 * hex characters for each entry as it stands (its id and when it last
 * changed) and each save waiting for review. A device says the tags of what
 * it had when it last saved its vault; a change with no tag there is new to
 * it, even one made before then that reached the vault later.
 */
object NewsTag {
    /** The most tags said: the newest changes. */
    const val KEPT = 512
    /** How far back they go when there are fewer. */
    const val REACH_S = 30L * 86_400

    fun isTag(s: String): Boolean = s.length == 8 && s.all { it in '0'..'9' || it in 'a'..'f' }

    private fun tag(s: String): String = hex(java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))).take(8)
    fun of(e: Entry): String = tag("${e.id}:${e.updatedAt}")
    fun of(p: PendingSave): String = tag("p:${p.record}")

    /**
     * The tags of what [c] holds that changed in the last [REACH_S], at most
     * [KEPT] (the newest), and the time they go back to: everything [c]
     * holds that changed after it has a tag.
     */
    fun have(c: VaultContents, now: Long): Pair<List<String>, Long> {
        val since = (now - REACH_S).coerceAtLeast(1)
        val all = (c.entries.filter { !it.deleted && it.retiredAt == 0uL && it.updatedAt.toLong() > since }.map { it.updatedAt.toLong() to of(it) } +
            c.pending.filter { it.savedAt.toLong() > since }.map { it.savedAt.toLong() to of(it) }).sortedByDescending { it.first }
        if (all.size <= KEPT) return all.map { it.second } to since
        // Too many: back to the oldest kept, and nothing at that very second is claimed.
        val from = all[KEPT - 1].first
        return all.filter { it.first > from }.map { it.second } to from
    }
}

/**
 * What a locked device of the vault last saw, as it or a device that met it
 * tells an unlocked one (APP-PROTOCOL "Changes by way of a locked device"):
 * its quick key, when it last saved the main vault, the ids of the saves it
 * holds since (SPEC.md 6.26), and what it had then ([have], from [from];
 * [from] 0: not said, and what is new is what changed after [seen]).
 */
class RelayAsk(val key: ByteArray, val seen: Long, mine: List<String>, have: List<String> = emptyList(), from: Long = 0) {
    val mine: List<String> = mine.filter { it.isNotEmpty() && it.length <= 128 }.takeLast(MINE_RELAYED)
    val from: Long = if (from in 1..seen) from else 0
    val have: Set<String> = if (this.from > 0) have.filter(NewsTag::isTag).take(NewsTag.KEPT).toCollection(LinkedHashSet()) else emptySet()
    val id: String get() = Vaults.keyId(key)

    /** `seen`, `mine` and, when said, `have` and `from`: beside a key in an ask, or in a hello. */
    fun said(): Map<String, Any?> = mapOf("seen" to seen, "mine" to mine) +
        (if (from > 0) mapOf("have" to have.toList(), "from" to from) else emptyMap())

    fun toJson(): Map<String, Any?> = mapOf("key" to B64.encode(key)) + said()

    /** Is this entry new to the device: changed after what it said it had, and not its own ([mine]: all of them). */
    fun isNew(e: Entry, mine: Set<String>): Boolean {
        if (e.deleted || e.retiredAt != 0uL || e.id in mine) return false
        return if (from > 0) e.updatedAt.toLong() > from && NewsTag.of(e) !in have else e.updatedAt.toLong() > seen
    }

    /** The same for a save waiting for review. */
    fun isNew(p: PendingSave, mine: Set<String>): Boolean {
        if (p.record in mine) return false
        return if (from > 0) p.savedAt.toLong() > from && NewsTag.of(p) !in have else p.savedAt.toLong() > seen
    }

    companion object {
        /** [said], read back with the key it came with. */
        fun said(j: Map<*, *>, key: ByteArray): RelayAsk? {
            val seen = (j["seen"] as? Number)?.takeIf { it !is Double }?.toLong()?.takeIf { it > 0 } ?: return null
            return RelayAsk(key, seen, (j["mine"] as? List<*>).orEmpty().filterIsInstance<String>(),
                (j["have"] as? List<*>).orEmpty().filterIsInstance<String>(),
                (j["from"] as? Number)?.takeIf { it !is Double }?.toLong() ?: 0L)
        }

        fun parse(v: Any?): List<RelayAsk> = (v as? List<*>).orEmpty().take(Vaults.MAX_PEERS).mapNotNull { a ->
            val j = a as? Map<*, *> ?: return@mapNotNull null
            val k = (j["key"] as? String)?.let { try { B64.decode(it) } catch (_: Exception) { null } }
                ?.takeIf { Vaults.isDeviceKey(it) } ?: return@mapNotNull null
            said(j, k)
        }
    }
}

/**
 * A login used on a locked device, told to one of the vault's other devices
 * (APP-PROTOCOL "Uses told by a locked device"): [note] is
 * `sealUnsyncedNote(its key, note)` in base64, [to] the key id of the device
 * it is for, [at] when. Passed between locked devices until it reaches the
 * one it is for, which lists it under "Used".
 */
data class RelayUse(val to: String, val at: Long, val note: String) {
    fun toJson(): Map<String, Any?> = mapOf("to" to to, "at" to at, "note" to note)

    companion object {
        /** The most held, the newest; and the most one device lists. */
        const val KEPT = 64
        const val LISTED = 20

        fun parse(v: Any?): List<RelayUse> = (v as? List<*>).orEmpty().take(KEPT).mapNotNull { a ->
            val j = a as? Map<*, *> ?: return@mapNotNull null
            val to = (j["to"] as? String)?.lowercase()?.takeIf { it.length == 16 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } } ?: return@mapNotNull null
            val at = (j["at"] as? Number)?.takeIf { it !is Double }?.toLong()?.takeIf { it > 0 } ?: return@mapNotNull null
            val note = (j["note"] as? String)?.takeIf { it.length <= MAX_NEWS_NOTE } ?: return@mapNotNull null
            try { B64.decode(note) } catch (_: Exception) { return@mapNotNull null }
            RelayUse(to, at, note)
        }
    }
}

/**
 * What an unlocked device answers an ask with, carried to the device that
 * asked: its count and its list (as `news` and `changes` of a device
 * package), for the [seen] asked, made at [at] by the unlocked device's
 * clock. [to] is the key id of the device it is for.
 */
data class RelayList(val to: String, val seen: Long, val at: Long, val news: Int, val changes: List<String>,
                     /**
                      * When each note's change or use happened, beside [changes], and how many of them
                      * (the first [n]) are changes: so the device it is for can drop, with no key, what
                      * it has seen since [seen]. Empty from a device from before this.
                      */
                     val ats: List<Long> = emptyList(), val n: Int = 0) {
    fun toJson(): Map<String, Any?> = mapOf("to" to to, "seen" to seen, "at" to at, "news" to news, "changes" to changes) +
        (if (ats.isEmpty()) emptyMap() else mapOf("ats" to ats, "n" to n))

    /**
     * The count and the notes for a device whose `seen` is now [s]: as they
     * are when the list was made for it; with [ats], one made for an earlier
     * `seen` less what that device has seen since. Null: not usable.
     */
    fun counted(s: Long): Pair<Int, List<String>>? {
        if (seen == s) return news to changes
        if (seen > s) return null
        // Nothing changed or was used since an earlier `seen`: nothing since [s] either.
        if (news == 0 && changes.isEmpty()) return 0 to emptyList()
        if (ats.isEmpty() || ats.size != changes.size) return null
        val keep = ats.indices.filter { ats[it] > s }
        return keep.count { it < n } to keep.map { changes[it] }
    }

    companion object {
        fun parse(v: Any?): List<RelayList> = (v as? List<*>).orEmpty().take(Vaults.MAX_PEERS).mapNotNull { a ->
            val j = a as? Map<*, *> ?: return@mapNotNull null
            val to = (j["to"] as? String)?.lowercase()?.takeIf { it.length == 16 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } } ?: return@mapNotNull null
            fun num(k: String) = (j[k] as? Number)?.takeIf { it !is Double }?.toLong()
            val seen = num("seen")?.takeIf { it > 0 } ?: return@mapNotNull null
            val at = num("at")?.takeIf { it >= 0 } ?: return@mapNotNull null
            val news = num("news") ?: return@mapNotNull null
            val raw = (j["changes"] as? List<*>).orEmpty().take(NEWS_NOTES_KEPT)
            val changes = raw.filterIsInstance<String>().filter { it.length <= MAX_NEWS_NOTE }
            // `ats` runs beside `changes`: only when every note was kept.
            val ats = (j["ats"] as? List<*>).orEmpty().mapNotNull { (it as? Number)?.takeIf { v -> v !is Double }?.toLong() }
            val aligned = ats.isNotEmpty() && ats.size == raw.size && changes.size == raw.size
            RelayList(to, seen, at, news.coerceIn(0, 1_000_000).toInt(), changes,
                if (aligned) ats else emptyList(), if (aligned) (num("n") ?: 0).coerceIn(0, changes.size.toLong()).toInt() else 0)
        }
    }
}

/** The record id `VaultLog.add` gives a sealed entry: a pending save's `record`. */
fun recordId(sealed: ByteArray): String = hex(java.security.MessageDigest.getInstance("SHA-256").digest(sealed))

/** How many shared logins with a code a locked device keeps beside its roster ([MainRoster.codeLogins]). */
const val MAX_CODE_LOGINS = 4096

/** A shared login with a code as a locked device keeps it: hex SHA-256 of `host + "\u0000" + username` (SPEC.md 6.30). */
fun codeLoginHash(host: String, username: String): String =
    hex(java.security.MessageDigest.getInstance("SHA-256").digest((host + "\u0000" + username).toByteArray(Charsets.UTF_8)))

/**
 * What a locked device keeps of [logins], the shared logins with a code
 * (host, username): each one's [codeLoginHash]; and for a login on a
 * subdomain with no other of that username on its site, one of `"*." + site`,
 * by which an ask that names only the site is known (what a member's Get says).
 */
fun codeLoginHashes(logins: List<Pair<String, String>>): List<String> = logins.map { codeLoginHash(it.first, it.second) } +
    logins.groupBy { siteKey(it.first) to it.second }
        .filter { (k, l) -> k.first != null && l.none { it.first == k.first } && l.distinct().size == 1 }.keys.map { codeLoginHash("*." + it.first, it.second) }

/**
 * Of [logins] (host, username), the one an ask for the code of [username] on
 * [host] is for ([codeSite]): never another subdomain's.
 */
fun <T> codeLoginAsked(logins: List<T>, host: String, username: String, of: (T) -> Pair<String, String>): T? {
    fun plain(h: String) = try { siteToHost(h) } catch (_: Exception) { null } ?: h
    val l = logins.filter { of(it).second == username }
    return codeSite(l.map { plain(of(it).first) }, plain(host))?.let { l[it.toInt()] }
}

/** How many members a locked device keeps beside its main vault's roster. */
const val MAX_KEPT_MEMBERS = 64

/** A phone member of the main vault, public keys only: whom a locked device of the vault lets in ("A member, while locked"). */
class KeptMember(val id: String, val identity: ByteArray, val key: ByteArray,
                 /** A bot: a locked device takes its asks for logins, and no one else's (SPEC.md 6.33). */
                 val bot: Boolean = false,
                 /** When it was added, or its key last changed; 0: not said (26.9 and earlier). */
                 val at: Long = 0) {
    fun toJson(): Map<String, Any?> = mapOf("id" to id, "identity" to B64.encode(identity), "key" to B64.encode(key)) +
        (if (bot) mapOf("bot" to true) else emptyMap()) + (if (at > 0) mapOf("at" to at) else emptyMap())

    companion object {
        fun from(v: Any?): KeptMember? = try {
            val o = v as Map<*, *>
            val id = (o["id"] as String).takeIf { it.length in 1..128 }
            val identity = B64.decode(o["identity"] as String)
            val key = B64.decode(o["key"] as String)
            if (id == null || !Pins.valid(identity) || key.size != 65) null else KeptMember(id, identity, key, o["bot"] == true, (o["at"] as? Number)?.toLong()?.coerceAtLeast(0) ?: 0L)
        } catch (_: Exception) { null }

        /** How many removed members a list names: as many as the core keeps (`join_member_lists`). */
        private const val MAX_GONE = 256

        /** `"membersGone"`: `{"<member id>":<when>}`; null: the list came without times. */
        fun gone(v: Any?): Map<String, Long>? = (v as? Map<*, *>)?.entries?.take(MAX_GONE)?.mapNotNull { (id, at) ->
            if (id is String && id.length in 1..128 && at is Number && at.toLong() >= 0) id to at.toLong() else null }?.toMap()

        /** [members] and [gone] as the core joins them. */
        internal fun list(members: List<KeptMember>, gone: Map<String, Long>?) = uniffi.vulti_ffi.MemberList(
            members.map { uniffi.vulti_ffi.ListedMember(it.id, it.identity, it.key, it.bot, it.at.toULong()) },
            gone.orEmpty().map { (id, at) -> uniffi.vulti_ffi.GoneMember(id, at.toULong()) }, gone != null)

        internal fun of(l: uniffi.vulti_ffi.MemberList): Pair<List<KeptMember>, Map<String, Long>?> =
            l.members.map { KeptMember(it.id, it.identity, it.key, it.bot, it.at.toLong()) } to
                (if (l.dated) l.gone.associate { it.id to it.at.toLong() } else null)
    }
}

/**
 * The main vault's records as a locked device holds them (APP-PROTOCOL
 * "Records while locked"): the plain copy of its log, written at every
 * save of it, and the inbox log of records that came while locked. Both
 * are ciphertext only. Their joint summary is cached per store, dropped
 * whenever either is written.
 */
internal object HeldLog {
    private val cache = java.util.WeakHashMap<DeviceStore, ByteArray>()

    @Synchronized fun cached(files: DeviceStore): ByteArray? = cache[files]
    @Synchronized fun remember(files: DeviceStore, summary: ByteArray) { cache[files] = summary }
    @Synchronized fun forget(files: DeviceStore) { cache.remove(files) }

    /** At every save of [vault]'s slot: the copy beside it, if it is the main vault and its log changed. */
    fun keep(files: DeviceStore, vault: ByteArray, log: ByteArray) {
        synchronized(files) {
            if (files.loadMain()?.contentEquals(vault) != true) return
            if (files.loadMainLog()?.contentEquals(log) == true) return
            files.saveMainLog(log)
            forget(files)
        }
    }
}

/** The vault mark: the first 8 bytes of SHA-256(`Vault.toBytes()`) as 16 lowercase hex characters. */
fun vaultMark(vault: ByteArray): String = hex(Vaults.inboxMark(vault))

/**
 * What a device keeps once, whatever homes it has (APP-PROTOCOL.md "Homes"):
 * its tailcat and iroh identity and last address. Secret, the app's own
 * files only, never in a vault, never synced. A store that keeps none gets a
 * new identity each run.
 */
interface TailcatStore {
    fun loadTailcat(): ByteArray? = null
    fun saveTailcat(bytes: ByteArray?) {}
}

/**
 * The files of one home (APP-PROTOCOL.md "Homes": `homes/<n>`).
 * Implementations only move bytes: what they mean is decided in [Vaults].
 */
interface DeviceStore : TailcatStore {
    /**
     * Where the device keeps what it keeps once: the same object for every
     * home's store, so the device has one network identity ([TailcatNode.of]).
     */
    val device: TailcatStore get() = this
    fun hasSlots(): Boolean
    /** The names of the files in the slots directory (fillers and vaults alike). */
    fun slotNames(): List<String> = emptyList()
    /** It never had a vault, or its main vault was deleted here: it holds none ([Vaults.hasNoVault]). Not a secret. */
    fun noVaultMark(): Boolean = false
    fun setNoVaultMark(on: Boolean) {}
    /**
     * `unopened` (plain, empty) in the home's folder: a (+) join saved its
     * share here and the vault was never unlocked on this device since.
     * Only such a home offers "Remove this vault" on its locked home.
     */
    fun unopened(): Boolean = false
    fun setUnopened(on: Boolean) {}
    /** The home's `member/` holds anything: logins shared with this device are kept here (Delete vault says they go too). */
    fun hasShared(): Boolean = false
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
     * The decoy's quick store: built like [loadQuick] from only the logins that
     * show in the decoy vault, at each real unlock. Get held
     * searches it instead. Null: none yet.
     */
    fun loadDecoyQuick(): ByteArray? = null
    fun saveDecoyQuick(bytes: ByteArray?) {}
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
     * The apps Fill serves and the site of each (AppLinks.kt): one note
     * sealed to the quick key, so no file names an app or a site. Null: none.
     */
    fun loadAppLinks(): ByteArray? = null
    fun saveAppLinks(bytes: ByteArray?) {}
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
    /**
     * A member's note keys for the owner's devices (`SharePackage.noteKeys`,
     * [Vaults.ownerKeys]): `owner-keys.json`, `{"v":1,"keys":["<b64>",...]}`,
     * replaced by every package taken and gone when the member leaves. A
     * store that keeps none seals no notes for the owner.
     */
    fun loadOwnerKeys(): ByteArray? = null
    fun saveOwnerKeys(bytes: ByteArray?) {}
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
    /**
     * The main vault's log as a plain copy (`VaultLog.toBytes()`: ciphertext,
     * hashes and signatures only), written at every save of the main vault,
     * so a locked device can send the other devices what they lack of it
     * (APP-PROTOCOL "Records while locked"). Null: none yet.
     */
    fun loadMainLog(): ByteArray? = null
    fun saveMainLog(bytes: ByteArray?) {}
    /**
     * The inbox log: records of the main vault that came from the other
     * devices while this one was locked (`VaultLog.toBytes()`), merged into
     * the vault at the next unlock and then removed. Null: none.
     */
    fun loadInboxLog(): ByteArray? = null
    fun saveInboxLog(bytes: ByteArray?) {}
    /**
     * The activity boxes of the main vault's other devices that a locked
     * session passed here (APP-PROTOCOL "Activity while locked"), by device
     * id: `{"v":1,"boxes":{"<id>":"<b64 ActivityBox>"}}`, the latest of each.
     * Sealed to the vault like this device's own box. Null: none.
     */
    fun loadPeerActivity(): ByteArray? = null
    fun savePeerActivity(bytes: ByteArray?) {}
    /**
     * What this device needs to answer a bot's ask for logins while locked
     * (SPEC.md 6.33): `sealLockedBots`, sealed to its quick key. Null: none.
     */
    fun loadLockedBots(): ByteArray? = null
    fun saveLockedBots(bytes: ByteArray?) {}
    /**
     * The grants allowed here while locked that the vault's sharing record
     * does not have yet ([Vaults.lockedGrants]): ids and times, no passwords. Null: none.
     */
    fun loadLockedGrants(): ByteArray? = null
    fun saveLockedGrants(bytes: ByteArray?) {}
    /** A device package as it came (sealed to this device's key), beside the main vault, waiting for the next Get. */
    fun loadDevicePackage(): ByteArray? = null
    fun saveDevicePackage(bytes: ByteArray?) {}
    /** A member's share package that came by automatic sync, still sealed, waiting for the next Get. */
    fun loadWaitingShare(): ByteArray? = null
    fun saveWaitingShare(bytes: ByteArray?) {}

    // Blobs (APP-PROTOCOL.md "Files"): one directory per home, outside the
    // slots; a blob is named by its blob id. Callers go
    // through [BlobStore], which checks the id before it is used as a file name.
    fun hasBlob(id: String): Boolean
    fun readBlob(id: String): ByteArray?
    fun writeBlob(id: String, blob: ByteArray)
    fun deleteBlob(id: String)
    /** Remove every blob. */
    fun deleteAllBlobs()

    // A member's copies of the files shared with it (APP-PROTOCOL.md "Files
    // for a member"): `member/blobs/<blob id>`, beside the membership and
    // apart from the blobs above. Callers go through [MemberBlobs]. A store
    // that keeps none shows every shared file as "Not on this device yet".
    /** The names of the files in `member/blobs/`. */
    fun memberBlobs(): List<String> = emptyList()
    fun readMemberBlob(id: String): ByteArray? = null
    fun writeMemberBlob(id: String, blob: ByteArray) {}
    /** [name] is a name [memberBlobs] gave, or a blob id. */
    fun deleteMemberBlob(name: String) {}
}

/**
 * Recent (APP-UI.md "Long lists") of every slot read or saved in this
 * process, by device store and slot tag: read with the slot, written with
 * every save of it, so that a save from an older copy of its state never puts
 * older ones back. Memory only; gone with the slot's file.
 */
internal object Recents {
    /** The highest key share epoch read from or saved to each slot in this process ([Slot.save]). Not secret. */
    private val epochs = java.util.WeakHashMap<DeviceStore, HashMap<String, UInt>>()

    @Synchronized fun epoch(files: DeviceStore, tag: String): UInt? = epochs[files]?.get(tag)

    @Synchronized fun setEpoch(files: DeviceStore, tag: String, epoch: UInt) { epochs.getOrPut(files) { HashMap() }[tag] = epoch }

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

    /** The epoch of [state]'s share as last read or saved here, by the share it was read from. */
    private var epochMemo: Pair<ByteArray, UInt>? = null

    private fun epochOf(share: ByteArray): UInt? {
        epochMemo?.let { (of, e) -> if (of === share) return e }
        return try { KeyShare.fromBytes(share).epoch().also { epochMemo = share to it } } catch (e: Exception) { null }
    }

    init {
        // The newest key change any copy of this slot in the process knows of.
        state?.let { st -> epochOf(st.share)?.let { e -> if ((Recents.epoch(files, tag) ?: 0u) < e) Recents.setEpoch(files, tag, e) } }
    }

    /**
     * [s] as it may be written: a copy of this slot read before a key change (another copy of
     * the slot saved a share of a later epoch since) keeps what the slot holds of the key (its
     * share, roster and previous share, its "key not checked" flag, its names and addresses:
     * [VaultState.withKeyOf]) and writes only the rest. Never an older share over a
     * newer one of the same vault. Another vault in the slot, or none, is written as it is.
     */
    private fun current(s: VaultState): VaultState {
        val mine = epochOf(s.share) ?: return s
        val newest = Recents.epoch(files, tag)
        if (newest != null && mine < newest) {
            val disk = try { files.readSlot(tag)?.let { VaultState.fromBlob(handle.open(it)) } } catch (e: Exception) { null }
            val held = disk?.takeIf { it.vault.contentEquals(s.vault) }?.let { d -> epochOf(d.share)?.takeIf { it > mine }?.let { d } }
            if (held != null) return s.withKeyOf(held)
        }
        Recents.setEpoch(files, tag, mine)
        return s
    }

    @Synchronized
    fun save(s0: VaultState) {
        if (closed) throw LockedException()
        val s = current(s0)
        // Recent as it is now, not as [s] had it: a save from an older copy never puts back older ones.
        val out = (Recents.get(files, tag) ?: s.recent).let { r -> if (r == s.recent) s else s.withRecent(r) }
        files.writeSlot(tag, handle.seal(out.toBlob()))
        Recents.set(files, tag, out.recent)
        state = out
        files.setNoVaultMark(false)
        // Automatic sync: a locked device pins its main vault's roster, kept beside it (and the tailcat addresses).
        try { MainRoster.keep(files, s.vault, s.roster, s.tcs, s.tcsAt) } catch (e: Exception) {}
        // And sends the other devices what they lack of its log, from a plain copy ("Records while locked").
        try { HeldLog.keep(files, s.vault, s.log) } catch (e: Exception) {}
    }

    @Synchronized
    fun saveLog(log: ByteArray) = save((state ?: throw ProtocolException("no vault")).with(log = log))

    /** A backup holding [entries] was saved [at]: the reminder waits for the next change, and 7 days. */
    @Synchronized
    fun setBackedUp(entries: List<Entry>, at: Long) =
        save((state ?: throw ProtocolException("no vault")).with(backup = BackupMark.of(entries, at)))

    /** Automatic backup goes to [to] from now on; null: it is off. The mark stays. */
    @Synchronized
    fun setAutoBackup(to: AutoBackup?) =
        save((state ?: throw ProtocolException("no vault")).with(autoBackup = to))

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
        val t = if (tc == null || deviceId == s.deviceId || deviceId !in s.roster.keys) null else Tailcat.direct(s.tcs, s.tcsAt, deviceId, tc, 0)
        if (s.names[deviceId] != n || a != s.addrs || t != null)
            save(s.with(names = s.names + (deviceId to n), addrs = a, tcs = t?.first ?: s.tcs, tcsAt = t?.second ?: s.tcsAt))
    }

    /**
     * Device [deviceId] holds the current key share (it unlocked with this
     * one at the current epoch, or said it saved): it is no longer waited
     * for, and with nobody left the previous share is dropped.
     */
    @Synchronized
    fun confirmed(deviceId: Int) {
        if (closed) return
        val s = state ?: return
        val p = s.prev ?: return
        if (deviceId in p.pending) save(s.withPrev(p.without(deviceId)))
    }

    /** Every device holds the current key share: the previous one goes. */
    @Synchronized
    fun dropPrev() {
        if (closed) return
        val s = state ?: return
        if (s.prev != null) save(s.withPrev(null))
    }

    /**
     * A peer's own tailcat address, learned in any session ([at]: its
     * `tc_at`, 0 if it sent none); none (null) keeps the known one.
     */
    @Synchronized
    fun setTc(deviceId: Int, tc: String?, at: Long = 0) {
        val s = state ?: return
        if (closed || tc == null || deviceId == s.deviceId || deviceId !in s.roster.keys) return
        Tailcat.direct(s.tcs, s.tcsAt, deviceId, tc, at)?.let { (t, a) -> save(s.with(tcs = t, tcsAt = a)) }
    }

    /**
     * The other devices' addresses as a peer knows them (its `tcs` and
     * `tcs_at` in automatic sync): each replaces the known one only when
     * newer ([Tailcat.merge]). This device's own is never kept.
     */
    @Synchronized
    fun hearTcs(tcs: Map<Int, String>, at: Map<Int, Long>) {
        val s = state ?: return
        if (closed) return
        Tailcat.merge(s.tcs, s.tcsAt, tcs, at) { it != s.deviceId && it in s.roster.keys }?.let { (t, a) -> save(s.with(tcs = t, tcsAt = a)) }
    }

    /** Several peers' tailcat addresses (a `tcs` field); this device's own is never kept. */
    @Synchronized
    fun setTcs(tcs: Map<Int, String>) {
        val s = state ?: return
        if (closed) return
        val add = tcs.filterKeys { it != s.deviceId && it in s.roster.keys }
        val t = s.tcs + add
        // A changed one comes unstamped (setup, Add device): it is current, and a stamped newer one still wins later.
        if (t != s.tcs) save(s.with(tcs = t, tcsAt = s.tcsAt.filterKeys { id -> add[id] == null || add[id] == s.tcs[id] }))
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

    /**
     * The same slot under [newName]: a decoy vault renamed, which stays in the
     * decoy slot and opens under the new name, as the real vault does in its
     * new slot. This one is closed; its key moves to the copy.
     */
    @Synchronized
    internal fun renamed(newName: String): Slot {
        if (closed) throw LockedException()
        closed = true
        return Slot(newName, handle, files)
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

/**
 * The blobs of the files someone shared with this device ("Files for a
 * member"): never in the device's own [BlobStore], and the device's own
 * vault never reads or deletes here.
 */
class MemberBlobs(private val files: DeviceStore) {
    fun has(id: String): Boolean = isFileBlobId(id) && id in files.memberBlobs()

    fun read(id: String): ByteArray? = if (isFileBlobId(id)) files.readMemberBlob(id) else null

    /** Keeps [blob] only if it is the blob [id] names. */
    fun write(id: String, blob: ByteArray): Boolean {
        if (!isFileBlobId(id) || blob.size.toULong() > maxBlobSize() || fileBlobId(blob) != id) return false
        files.writeMemberBlob(id, blob)
        return true
    }

    /** An accepted package: every file it does not name goes. */
    fun keepOnly(ids: Collection<String>) {
        val keep = ids.toSet()
        files.memberBlobs().forEach { if (it !in keep) files.deleteMemberBlob(it) }
    }

    /** Leaving, or removed by the owner. */
    fun clear() = keepOnly(emptyList())
}

class Vaults(private val files: DeviceStore, private val key: DeviceKeyProvider,
             /** The home these files are (APP-PROTOCOL.md "Homes"): 0 or 1. What automatic sync and the app's sheets name. */
             val home: Int = 0) {
    /** Every unlock, real or decoy, leaves the same trace in the files: the never-opened mark goes with either ([opened]). */
    fun level() { opened(); files.level() }

    /** The blobs of every vault on this device. */
    val blobs = BlobStore(files)

    /** The blobs of the files shared with this device, apart from [blobs]. */
    val memberBlobs = MemberBlobs(files)

    /**
     * The slots directory starts with 5 to 11 decoys, so the number of files
     * never gives the number of vaults (also not "none"). Call at app start.
     * A home whose slots are made here never held a vault: it is marked so
     * ([hasNoVault]), as after this its slots no longer say it.
     */
    fun ensureSlots() {
        synchronized(files) {
            if (blocked || files.hasSlots()) return
            val n = 5 + SecureRandom().nextInt(7)
            files.createSlots((1..n).associate { decoyVaultSlot().let { d -> d.tag to d.blob } })
            files.setNoVaultMark(true)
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
        if (blocked) throw ProtocolException(STORAGE_PROBLEM)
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
            // The home's vault gone: none is left in it.
            if (isHomeVault(vault)) { clearVaultFiles(); files.setNoVaultMark(true) }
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
            files.saveDecoyQuick(null)
            files.saveMainRoster(null)
            files.saveMainLog(null)
            files.saveInboxLog(null)
            HeldLog.forget(files)
            files.saveDevicePackage(null)
            files.savePasskeys(null)
            files.saveAppLinks(null)
            files.saveActivity(null)
            files.savePeerActivity(null)
            files.saveLockedBots(null)
            files.saveLockedGrants(null)
            files.saveUses(null)
            files.saveInboxDone(null)
            files.savePeers(null)
            files.inbox().keys.forEach { files.removeInbox(it) }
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
    /**
     * A run that paired this device with others ends with the vault open here
     * (APP-PROTOCOL.md "Ending unlocked"): [at]'s saved vault, opened with the
     * saved share and [theirs], another device's partial from its saved share.
     * With no link, as after a setup; the session holds [at]'s slots. Null when
     * it does not open: the caller still holds them. [cosigner]: [theirs] is
     * that co-signer's (SPEC.md 6.35).
     */
    fun openWithPartial(at: Located, theirs: ByteArray, cosigner: Int? = null): VaultSession? = try {
        val state = at.slot.state!!
        val own = KeyShare.fromBytes(state.share)
        val share = if (cosigner == null) own else shareWithCosigner(own, cosigner.toUByte())
        val vault = Vault.fromBytes(state.vault)
        val unlocked = vault.unlock(share.publicShares(), listOf(share.partialUnlock(vault.unlockChallenge()), theirs))
        val log = VaultLog.fromBytes(state.log)
        if (!at.isDecoy) {
            importInbox(at.slot, log)
            if (isHomeVault(vault.toBytes())) dropDevicePackage()
        }
        VaultSession(vault, log, unlocked, at.slot, blobs, at.decoy, activity = this).also { it.ensureReady() }
    } catch (e: Exception) { null }

    /**
     * Rename's end: the vault opened under [newName], as [openWithPartial]. [old]
     * is the vault's slot as it was found, [decoy] the device's decoy slot (null:
     * [old] is the decoy slot, the decoy vault), [target] the new name's slot.
     * The real vault opens from [target] (its copy, or its own slot when the name
     * keeps it), the decoy vault from the decoy slot under the new name. On
     * success the session holds the slots it opened with and [old] is closed; on
     * failure nothing is closed but a renamed decoy slot, and [old] with it.
     */
    fun openRenamed(old: Slot, decoy: Slot?, target: Slot, newName: String, theirs: ByteArray): VaultSession? {
        if (decoy == null) {
            val renamed = try { old.renamed(newName) } catch (_: Exception) { return null }
            return openWithPartial(Located(renamed, null), theirs) ?: run { renamed.close(); null }
        }
        val opened = openWithPartial(Located(target, decoy), theirs) ?: return null
        if (old !== target) old.close()
        return opened
    }

    fun retire(old: Slot) {
        old.close()
        Recents.drop(files, old.tag)
        synchronized(files) { files.deleteSlot(old.tag) }
    }

    /**
     * Add device: the vault's new key share and roster, in its slot and in the
     * decoy slot (whose decoy vault keeps a copy of both). Also every other
     * key change (Export emergency key, new keys). [pending]: the devices
     * that have yet to confirm their own new share. While there are any, the
     * share replaced here stays in both slots as the previous share
     * ([PrevShare]), so a device the key change did not reach still unlocks
     * with this one; it goes at [confirmed] or [dropPrev]. With none, the old
     * share is overwritten and gone from this device at once. A previous share
     * from an earlier key change never survives this one. Nothing happens
     * when [at] is the decoy vault.
     */
    fun reshared(at: Located, share: ByteArray, roster: Map<Int, ByteArray>, keyUnchecked: UInt? = null, pending: Set<Int> = emptySet()) {
        if (at.isDecoy) return
        val real = at.slot.state ?: throw ProtocolException("no vault")
        // The "key not checked" flag is the real vault's only; the decoy slot's copy never has it.
        at.slot.save(real.reshared(share, roster, keyUnchecked, pending))
        at.decoy?.let { d -> d.state?.let { d.save(it.reshared(share, roster, pending = pending)) } }
        if (isHomeVault(real.vault)) recordActivity("device_added")
    }

    /**
     * Refreshing a device's key (Repin.kt): the same share, [roster] with a
     * pin written again (another device's: [name], for the activity list),
     * in the slot and its decoy slot's copy. Nothing happens when [at] is
     * the decoy vault.
     */
    fun repinned(at: Located, roster: Map<Int, ByteArray>, name: String?) {
        if (at.isDecoy) return
        val real = at.slot.state ?: throw ProtocolException("no vault")
        at.slot.save(real.withRoster(roster))
        at.decoy?.let { d -> d.state?.let { d.save(it.withRoster(roster)) } }
        if (name != null && isHomeVault(real.vault)) recordActivity("device_refreshed", name = name)
    }

    /**
     * Device [deviceId] holds the vault's current key share: see [Slot.confirmed].
     * In the slot the name found and, for the real vault, in the decoy slot's copy.
     */
    fun confirmed(at: Located, deviceId: Int) {
        at.slot.confirmed(deviceId)
        at.decoy?.confirmed(deviceId)
    }

    /** Every device confirmed the key change: the previous share goes from the vault's slot and the decoy slot's copy. */
    fun dropPrev(at: Located) {
        if (at.isDecoy) return
        at.slot.dropPrev()
        at.decoy?.dropPrev()
    }

    // ------------------------------------------------------------ the home's vault

    /**
     * `Vault.toBytes()` of this home's vault (APP-PROTOCOL.md "Homes", "No
     * main vault"): the vault in its real slot, which Get, Add, Fill and Save
     * use while locked. Written when the vault is saved here (setup, Add
     * device, restore: [keepVault]) and gone with the home. Null: none.
     */
    fun homeVault(): ByteArray? = files.loadMain()

    fun hasVault(): Boolean = homeVault() != null

    /** Read back from the files: this home's public bytes and [slot]'s file are both there. A run says "saved" only then. */
    fun holds(slot: Slot): Boolean = synchronized(files) { hasVault() && files.readSlot(slot.tag) != null }

    /** The home (+) made in this process: called when its slots were filled again, to note the fillers' names ([Homes]). Null for any other home. */
    @Volatile internal var refilled: (() -> Unit)? = null

    /** A (+) join saved its share here: never opened yet ([DeviceStore.unopened]). */
    internal fun joined() { if (refilled != null) files.setUnopened(true) }
    val unopened: Boolean get() = try { files.unopened() } catch (_: Exception) { false }
    /** The vault was unlocked here. */
    fun opened() { try { if (files.unopened()) files.setUnopened(false) } catch (_: Exception) {} }
    val hasShared: Boolean get() = try { files.hasShared() } catch (_: Exception) { false }

    /**
     * A new device's join failed before the other devices were told
     * `saved`: what it wrote here goes ([slots]: the ones it wrote; a
     * filler in the place of each), so the home holds no vault again, as
     * before the run ([noVault]: its "no vault" mark then).
     */
    internal fun unsave(slots: List<Slot>, vault: ByteArray, noVault: Boolean) {
        synchronized(files) {
            for (s in slots) if (files.readSlot(s.tag) != null) {
                Recents.drop(files, s.tag)
                files.deleteSlot(s.tag)
                decoyVaultSlot().let { files.writeSlot(it.tag, it.blob) }
            }
            if (isHomeVault(vault)) clearVaultFiles()
            files.setNoVaultMark(noVault)
            files.setUnopened(false)
            // Under the same lock as the files ([Homes] reads both under it): never a filler that its list does not name.
            refilled?.invoke()
        }
    }
    internal val noVaultMarked: Boolean get() = files.noVaultMark()

    /**
     * Known to hold no vault: it never had one (no slots yet, or
     * [ensureSlots] made them), or its vault was deleted here. The locked home then shows only Scan
     * and Add vault: there is nothing to unlock. Not a secret: a device with a
     * vault shows Get, and one with none says "No vault on this device" anyway.
     */
    fun hasNoVault(): Boolean = !blocked && (files.noVaultMark() || !files.hasSlots())

    /** Set by [Homes] when the move into homes was left unfinished ([HomeFiles.stuck]): no fillers are written and no slot is opened. */
    @Volatile internal var blocked = false

    /** The vaults of the device's other homes (their public bytes), set by [Homes]: none with one home. */
    @Volatile internal var others: () -> List<ByteArray> = { emptyList() }

    /**
     * [vault] is the vault of another home of this device: a second home
     * never takes it ("Already set up", APP-PROTOCOL.md "Adding the second home").
     */
    fun inAnotherHome(vault: ByteArray): Boolean = try { others().any { it.contentEquals(vault) } } catch (_: Exception) { false }

    /** Set by [Homes]: the marks of the vaults in the device's OTHER homes whose roster copy has the device [peer]. */
    @Volatile var holder: (ByteArray) -> List<String> = { emptyList() }

    /** This home's vault's mark, if [peer] is one of its devices. */
    internal fun ownIfWith(peer: ByteArray): String? = try {
        val v = homeVault()
        if (v != null && mainRoster()?.idOf(peer) != null) vaultMark(v) else null
    } catch (_: Exception) { null }

    /** The vaults this device holds in its other homes that [peer] is a device of, by mark (`holds_also`). */
    fun heldAlso(peer: ByteArray): List<String> = try { holder(peer) } catch (_: Exception) { emptyList() }

    /** [vault] is this home's vault: never true of its decoy. */
    fun isHomeVault(vault: ByteArray): Boolean = homeVault()?.contentEquals(vault) == true

    /** [vault] becomes this home's vault: what was kept for another goes, and its quick store starts empty. */
    private fun takeVault(vault: ByteArray) {
        synchronized(files) {
            if (isHomeVault(vault)) return
            files.saveQuick(null)
            files.saveDecoyQuick(null)
            files.savePasskeys(null)
            files.saveAppLinks(null)
            files.saveMain(vault)
            files.saveMainRoster(null)
            files.saveMainLog(null)
            files.saveInboxLog(null)
            HeldLog.forget(files)
            files.saveDevicePackage(null)
            files.saveLockedBots(null)
            files.saveLockedGrants(null)
            files.savePeers(null)
            // There from the start, so its being there says nothing.
            if (files.keepsActivity && files.loadActivity() == null) files.saveActivity(ActivityBox().toBytes())
        }
    }

    /** The home's vault is gone: everything kept beside it for the locked device goes. */
    private fun clearVaultFiles() = synchronized(files) {
        files.saveMain(null)
        files.saveLockedBots(null)
        files.saveLockedGrants(null)
        files.saveQuick(null)
        files.saveDecoyQuick(null)
        files.saveMainRoster(null)
        files.saveMainLog(null)
        files.saveInboxLog(null)
        HeldLog.forget(files)
        files.saveDevicePackage(null)
        files.savePasskeys(null)
        files.saveAppLinks(null)
        files.saveActivity(null)
        files.savePeerActivity(null)
        files.saveUses(null)
        files.saveInboxDone(null)
        files.savePeers(null)
    }

    /**
     * A vault was saved in this home's real slot (setup, Add device, restore):
     * its public bytes are kept beside the slots, with [roster] for automatic
     * sync. An unlock never calls this for another vault.
     */
    fun keepVault(vault: ByteArray, roster: Map<Int, ByteArray>? = null) = synchronized(files) {
        files.setNoVaultMark(false)
        takeVault(vault)
        if (roster != null) MainRoster.keep(files, vault, roster)
        // A vault just set up holds nothing yet: its copy says so, and the other devices send it what it lacks.
        if (files.loadMainLog() == null) { files.saveMainLog(VaultLog().toBytes()); HeldLog.forget(files) }
    }

    /**
     * A real unlock in this home: the vault opened from its slot is the
     * home's vault. Public bytes that were never written (a device from
     * before homes that was never marked), or that are not that vault's
     * (stale), are written now. Never with a vault the device's other
     * home has: one device is in a vault once.
     */
    fun keepVaultIfNone(vault: ByteArray, roster: Map<Int, ByteArray>? = null) = synchronized(files) {
        if (!hasVault() || (!isHomeVault(vault) && !inAnotherHome(vault))) keepVault(vault, roster)
        else if (roster != null && isHomeVault(vault)) MainRoster.keep(files, vault, roster)
    }

    /** Tests only: the home has no vault's public bytes (as after its vault was deleted). */
    internal fun forgetVaultForTest() = clearVaultFiles()

    fun loadQuick(): ByteArray? = files.loadQuick()
    fun saveQuick(bytes: ByteArray) = files.saveQuick(bytes)
    fun loadQuickMemo(): ByteArray? = files.loadQuickMemo()
    fun lockedRecent(): ByteArray? = synchronized(files) { files.loadLockedRecent() }
    fun saveLockedRecent(bytes: ByteArray?) = synchronized(files) { files.saveLockedRecent(bytes) }
    fun appLinks(): ByteArray? = synchronized(files) { files.loadAppLinks() }
    fun saveAppLinks(bytes: ByteArray?) = synchronized(files) { files.saveAppLinks(bytes) }
    fun saveQuickMemo(bytes: ByteArray?) = files.saveQuickMemo(bytes)
    fun loadDecoyQuick(): ByteArray? = files.loadDecoyQuick()
    fun saveDecoyQuick(bytes: ByteArray?) = files.saveDecoyQuick(bytes)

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
        if (!hasVault()) return emptyList()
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

    // ------------------------------------- activity while locked (APP-PROTOCOL "Activity while locked")

    /** A device's activity box as kept here: its bytes and its owner's sequence number (newer: higher). */
    class HeldBox(val seq: Long, val box: ByteArray)

    private fun readPeerFile(): Pair<Map<Int, HeldBox>, Pair<Long, String>?> {
        val o = try { Json.parseObject(String(files.loadPeerActivity() ?: return emptyMap<Int, HeldBox>() to null, Charsets.UTF_8)) }
            catch (_: Exception) { return emptyMap<Int, HeldBox>() to null }
        val size = activityBoxSize().toInt()
        val boxes = (o["boxes"] as? Map<*, *>).orEmpty().mapNotNull { (k, v) ->
            val id = (k as? String)?.toIntOrNull()?.takeIf { it in 1..255 } ?: return@mapNotNull null
            val e = v as? Map<*, *> ?: return@mapNotNull null
            val seq = (e["seq"] as? Number)?.toLong() ?: return@mapNotNull null
            val b = (e["box"] as? String)?.let { try { B64.decode(it) } catch (_: ProtocolException) { null } } ?: return@mapNotNull null
            if (b.size == size) id to HeldBox(seq, b) else null
        }.toMap()
        val own = (o["own"] as? Map<*, *>)?.let { e ->
            val seq = (e["seq"] as? Number)?.toLong() ?: return@let null
            val hash = e["hash"] as? String ?: return@let null
            seq to hash
        }
        return boxes to own
    }

    private fun writePeerFile(boxes: Map<Int, HeldBox>, own: Pair<Long, String>?) {
        files.savePeerActivity(Json.write(mapOf("v" to 1,
            "boxes" to boxes.toSortedMap().mapKeys { it.key.toString() }.mapValues { mapOf("seq" to it.value.seq, "box" to B64.encode(it.value.box)) },
            "own" to own?.let { mapOf("seq" to it.first, "hash" to it.second) })).toByteArray(Charsets.UTF_8))
    }

    /** The other devices' boxes kept here, by device id; none without a main vault. */
    fun peerBoxes(): Map<Int, HeldBox> = synchronized(files) {
        if (files.loadMain() == null) emptyMap() else readPeerFile().first
    }

    /**
     * Every box this device can pass on, by device id: the others' it keeps,
     * and its own ([myId]) with a sequence number that goes up each time
     * the box changed. Empty on a store that keeps no activity.
     */
    fun heldBoxes(myId: Int): Map<Int, HeldBox> = synchronized(files) {
        if (!files.keepsActivity || files.loadMain() == null) return@synchronized emptyMap()
        val (boxes, ownMark) = readPeerFile()
        val out = boxes.filterKeys { it != myId }.toMutableMap()
        val mine = files.loadActivity()?.takeIf { it.size == activityBoxSize().toInt() } ?: return@synchronized out
        val hash = hex(java.security.MessageDigest.getInstance("SHA-256").digest(mine))
        val seq = if (ownMark != null && ownMark.second == hash) ownMark.first
            else maxOf(nowSeconds(), (ownMark?.first ?: 0L) + 1).also { writePeerFile(boxes, it to hash) }
        out[myId] = HeldBox(seq, mine)
        out
    }

    /**
     * Another device's box ([device] in the main vault's roster, not
     * [myId]), as a session passed it: kept when newer than the one held
     * for it. Nothing on a store that keeps no activity. True if kept.
     */
    fun keepPeerBox(device: Int, seq: Long, box: ByteArray, myId: Int): Boolean = synchronized(files) {
        if (!files.keepsActivity || device == myId || box.size != activityBoxSize().toInt()) return@synchronized false
        val roster = mainRoster()?.roster ?: return@synchronized false
        if (device !in roster.keys) return@synchronized false
        val (boxes, own) = readPeerFile()
        if ((boxes[device]?.seq ?: Long.MIN_VALUE) >= seq) return@synchronized false
        writePeerFile(boxes + (device to HeldBox(seq, box)), own)
        true
    }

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
                val main = homeVault() ?: return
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
    fun addToInbox(vault: ByteArray, sealedEntry: ByteArray, note: ByteArray? = null, blob: String = "", peerNotes: ByteArray? = null,
                   entry: Entry? = null) {
        // A login's future id comes from its site and username (`acceptedSaveId`): kept beside it and sent
        // with its copies ("ids"), since a device carrying a copy cannot open it.
        val id = entry?.let { e -> try { acceptedSaveId(e, sealedEntry) } catch (_: Exception) { null } }?.takeIf { it != acceptedEntryId(sealedEntry) } ?: ""
        files.addInbox(inboxMark(vault) + sealedEntry, note,
            if (blob.isEmpty() && id.isEmpty()) null else InboxMeta(blob, false, id = id).toBytes(), peerNotes)
        noteMine(vault, listOf(sealedEntry), listOf(id).filter { it.isNotEmpty() })
    }

    /**
     * A locked save for the main vault: the id its entry will have and its
     * record id, so an unlocked device does not count it, as an entry or as
     * a pending save, among the changes from the other devices (SPEC.md
     * 6.26). At most [MINE_KEPT], newest last.
     */

    /**
     * The same for several, and for the copies held of other devices' and
     * members' saves: held here, a save shows as unsynced, never also among
     * the changes from the other devices once one of them has taken it in.
     */
    private fun noteMine(vault: ByteArray, sealed: List<ByteArray>, more: List<String> = emptyList()) = synchronized(files) {
        if (sealed.isEmpty() || files.loadMain()?.contentEquals(vault) != true) return@synchronized
        val r = files.loadMainRoster()?.let { MainRoster.fromBytes(it) } ?: return@synchronized
        if (r.seen <= 0) return@synchronized
        val ids = sealed.flatMap { listOfNotNull(try { acceptedEntryId(it) } catch (e: Exception) { null }, recordId(it)) } + more
        files.saveMainRoster(r.copy(mine = (r.mine - ids.toSet() + ids).takeLast(MINE_KEPT)).toBytes())
    }

    /**
     * What the open main vault holds now, as tags ([NewsTag.have]): said
     * with `seen`, so a change this device lacks is counted for it even when
     * it was made before `seen` and joined the vault after.
     */
    fun noteHave(vault: ByteArray, tags: List<String>, from: Long) = synchronized(files) {
        if (from <= 0 || files.loadMain()?.contentEquals(vault) != true) return@synchronized
        val r = files.loadMainRoster()?.let { MainRoster.fromBytes(it) } ?: return@synchronized
        if (r.seen <= 0 || (r.have == tags && r.from == from)) return@synchronized
        files.saveMainRoster(r.copy(have = tags, from = from).toBytes())
    }

    /** This device's ask: [seenAndMine] and what it had. Null: not known. */
    fun ownAsk(key: ByteArray): RelayAsk? = mainRoster()?.takeIf { it.seen > 0 }?.let { RelayAsk(key, it.seen, it.mine, it.have, it.from) }

    /** For `device_hello` (SPEC.md 6.26): when this device last saved the main vault, and its locked saves since. Null: not known. */
    fun seenAndMine(): Pair<Long, List<String>>? = mainRoster()?.takeIf { it.seen > 0 }?.let { it.seen to it.mine }

    /** An unlocked device's count of changes since [seenAndMine], for the locked home. */
    fun saveNews(count: Int) = synchronized(files) {
        val r = files.loadMainRoster()?.let { MainRoster.fromBytes(it) } ?: return@synchronized
        if (files.loadMain() == null || r.news == count) return@synchronized
        files.saveMainRoster(r.copy(news = count).toBytes())
    }

    /**
     * What those changes are, as the unlocked device sealed them to this
     * one: replaces the notes kept. They are for the [seen] this device
     * said in its hello, and kept only while that is still its `seen`.
     */
    fun saveNewsNotes(notes: List<String>, seen: Long) = synchronized(files) {
        val r = files.loadMainRoster()?.let { MainRoster.fromBytes(it) } ?: return@synchronized
        val kept = notes.filter { it.length <= MAX_NEWS_NOTE }.take(NEWS_NOTES_KEPT)
        if (files.loadMain() == null || r.seen != seen || r.seen <= 0 || r.newsNotes == kept) return@synchronized
        files.saveMainRoster(r.copy(newsNotes = kept).toBytes())
    }

    /**
     * A count and its list, made at [at] by an unlocked device's clock for
     * this device's [seen]. [direct]: that device said it itself, and is
     * taken at its word; one passed on by a locked device is taken only
     * when newer than what is kept. False: not for this `seen`, or older.
     */
    fun takeNews(count: Int, notes: List<String>?, seen: Long, at: Long, direct: Boolean): Boolean = synchronized(files) {
        val r = files.loadMainRoster()?.let { MainRoster.fromBytes(it) } ?: return@synchronized false
        if (files.loadMain() == null || r.seen <= 0 || r.seen != seen) return@synchronized false
        if (!direct && at <= r.newsAt) return@synchronized false
        val kept = notes?.filter { it.length <= MAX_NEWS_NOTE }?.take(NEWS_NOTES_KEPT) ?: r.newsNotes
        val n = count.coerceIn(0, 1_000_000)
        val newest = maxOf(at, r.newsAt)
        if (n != r.news || newest != r.newsAt || kept != r.newsNotes) {
            files.saveMainRoster(r.copy(news = n, newsAt = newest, newsNotes = kept).toBytes())
        }
        true
    }

    /**
     * The locked home's line: how many changes the other devices made; -1
     * when none but there are notes (logins used there); 0: no line. A
     * line is only shown with a list to open behind it: records that came
     * while locked with no list (the vault's own bookkeeping, or no
     * unlocked device has listed them yet) show nothing.
     */
    fun newsShown(): Int {
        val r = mainRoster() ?: return 0
        return when {
            r.news > 0 -> r.news
            r.seen > 0 && (r.newsNotes.isNotEmpty() || newsUses().isNotEmpty()) -> -1
            else -> 0
        }
    }

    /** The notes kept about the other devices' changes, sealed to this device's quick key; needs no key to count. */
    fun newsNotes(): List<ByteArray> = mainRoster()?.takeIf { it.seen > 0 }?.newsNotes.orEmpty()
        .mapNotNull { try { B64.decode(it) } catch (_: Exception) { null } }

    // ------------------------------------- records while locked (APP-PROTOCOL "Records while locked")

    /**
     * The main vault's records this device holds while locked: the copy of
     * its log with the inbox log merged in. Null without a main vault.
     */
    private fun heldLog(): Pair<Vault, VaultLog>? {
        val main = files.loadMain() ?: return null
        val vault = Vault.fromBytes(main)
        val log = files.loadMainLog()?.let { try { VaultLog.fromBytes(it) } catch (_: VultiException) { null } } ?: VaultLog()
        val inbox = files.loadInboxLog()?.let { try { VaultLog.fromBytes(it) } catch (_: VultiException) { null } }
        if (inbox != null) try { log.apply(vault, inbox.deltaFor(log.summary())) } catch (_: VultiException) {}
        return vault to log
    }

    /** The summary of what this device holds of the main vault ([heldLog]), for `log_summary`; null without a main vault. */
    fun heldSummary(): ByteArray? = synchronized(files) {
        // Before the first save that writes the copy (an older install), nothing: else the other devices would send it all.
        if (files.loadMainLog() == null) return@synchronized null
        HeldLog.cached(files)?.let { return@synchronized it }
        val (_, log) = heldLog() ?: return@synchronized null
        log.summary().also { HeldLog.remember(files, it) }
    }

    /** What the device with [theirSummary] lacks of the main vault's records held here, as delta parts that each fit a frame. */
    fun heldParts(theirSummary: ByteArray): List<ByteArray> = synchronized(files) {
        val (_, log) = heldLog() ?: return@synchronized emptyList()
        log.deltaPartsFor(theirSummary, (MAX_FRAME / 2).toULong())
    }

    /**
     * A delta of the main vault from another device, while locked: what it
     * has that is not here yet goes into the inbox log, for the next unlock
     * (retirements only with a valid signature, as on a link). Returns how
     * many records were new here; 0 also when it was not for the main vault.
     */
    fun takeRecords(delta: ByteArray): Int = synchronized(files) {
        val (vault, held) = heldLog() ?: return@synchronized 0
        val came = VaultLog()
        try { came.apply(vault, delta) } catch (_: VultiException) { return@synchronized 0 }
        val fresh = came.deltaFor(held.summary())
        val inbox = files.loadInboxLog()?.let { try { VaultLog.fromBytes(it) } catch (_: VultiException) { null } } ?: VaultLog()
        val before = inbox.version()
        val added = try { inbox.apply(vault, fresh) } catch (_: VultiException) { return@synchronized 0 }
        if (inbox.version() == before) return@synchronized 0
        files.saveInboxLog(inbox.toBytes())
        HeldLog.forget(files)
        added.recordsAdded.toInt()
    }

    /**
     * At an unlock of the main vault, before its first reconcile: the inbox
     * log's records join [log] and the inbox log goes. [slot]'s vault must
     * be the main vault; nothing happens otherwise. When its records did
     * not join the log it stays for the next unlock (the devices that sent
     * them send them again meanwhile); one that cannot be read at all holds
     * nothing to keep and goes. One that changed since it was merged
     * (records came from a session still open during the unlock) stays
     * too: the next unlock merges it again, skipping what the vault has.
     */
    internal fun importInboxLog(slot: Slot, log: VaultLog) {
        val state = slot.state ?: return
        val merged = synchronized(files) {
            if (!isHomeVault(state.vault)) return
            val bytes = files.loadInboxLog() ?: return
            val inbox = try { VaultLog.fromBytes(bytes) } catch (_: Exception) {
                files.saveInboxLog(null); HeldLog.forget(files)
                return
            }
            try { log.apply(Vault.fromBytes(state.vault), inbox.deltaFor(log.summary())) } catch (_: Exception) { return }
            bytes
        }
        slot.saveLog(log.toBytes()) // in the blob before the inbox log goes
        synchronized(files) {
            if (files.loadInboxLog()?.contentEquals(merged) == false) return
            files.saveInboxLog(null); HeldLog.forget(files)
        }
    }

    /** The inbox log holds something (no key needed). */
    fun hasInboxLog(): Boolean = try { synchronized(files) { files.loadInboxLog() } != null } catch (_: Exception) { false }

    /**
     * While the main vault is unlocked here (records came in the locked
     * role meanwhile, from a session still open during the unlock): what
     * the inbox log holds that [summary], the open vault's, lacks, and the
     * inbox log as read, for [dropInboxLog] once the vault has it. Null:
     * no inbox log, or [vaultBytes] is not the main vault.
     */
    fun inboxLogFor(vaultBytes: ByteArray, summary: ByteArray): Pair<ByteArray, ByteArray>? = synchronized(files) {
        if (!isHomeVault(vaultBytes)) return@synchronized null
        val bytes = files.loadInboxLog() ?: return@synchronized null
        val inbox = try { VaultLog.fromBytes(bytes) } catch (_: Exception) {
            files.saveInboxLog(null); HeldLog.forget(files)
            return@synchronized null
        }
        try { inbox.deltaFor(summary) to bytes } catch (_: Exception) { null }
    }

    /** The inbox log is in the open vault: it goes, unless it changed since [merged] was read. True when none is left. */
    fun dropInboxLog(merged: ByteArray): Boolean = synchronized(files) {
        val now = files.loadInboxLog() ?: return@synchronized true
        if (!now.contentEquals(merged)) return@synchronized false
        files.saveInboxLog(null); HeldLog.forget(files)
        true
    }

    /**
     * "2 changes from your other devices" (SPEC.md 6.26): what an unlocked
     * device last counted for this one, new and edited entries and pending
     * saves since it last saved the vault. 0: none or not known.
     */
    fun news(): Int = mainRoster()?.news?.coerceAtLeast(0) ?: 0

    // ------------------------------------- members while locked (APP-PROTOCOL "A member, while locked")

    /**
     * The unlocked main vault's phone members, kept beside its roster so a
     * locked device of the vault lets them in. Only for the main vault, and
     * only when they changed. [heard]: an unlocked device's list, told to this
     * one while locked. That device may not know yet of a member added or
     * removed on another, so the later of the two counts, member by member
     * (`join_member_lists`).
     */
    fun keepMembers(vault: ByteArray, members: List<KeptMember>, gone: Map<String, Long>?, codeLogins: List<String>? = null,
                    heard: Boolean = false) = synchronized(files) {
        if (!isHomeVault(vault)) return@synchronized
        val r = files.loadMainRoster()?.let { MainRoster.fromBytes(it) } ?: return@synchronized
        val (list, left) = if (!heard) members to gone
            else KeptMember.of(uniffi.vulti_ffi.joinMemberLists(KeptMember.list(r.members, r.membersGone), KeptMember.list(members, gone)))
        val next = r.copy(members = list.take(MAX_KEPT_MEMBERS), membersGone = left,
            codeLogins = codeLogins?.take(MAX_CODE_LOGINS) ?: r.codeLogins)
        if (!next.toBytes().contentEquals(r.toBytes())) files.saveMainRoster(next.toBytes())
    }

    // ------------------------------------- a bot's ask for logins while locked (SPEC.md 6.33)

    /** `sealLockedBots` as the unlocked vault [vault], or an unlocked device of it, last gave it; null: no bot has any. */
    fun keepLockedBots(vault: ByteArray, sealed: ByteArray?) = synchronized(files) { if (isHomeVault(vault)) files.saveLockedBots(sealed) }

    fun lockedBots(): ByteArray? = synchronized(files) { if (files.loadMain() == null) null else files.loadLockedBots() }

    /** The grants allowed here while locked and not in the vault yet, each with its member's id. */
    fun lockedGrants(): List<Pair<String, uniffi.vulti_ffi.MemberGrant>> = synchronized(files) {
        val list = try { files.loadLockedGrants()?.let { Json.parseObject(String(it, Charsets.UTF_8))["grants"] as? List<*> } } catch (_: Exception) { null }.orEmpty()
        list.mapNotNull { v ->
            val o = v as? Map<*, *> ?: return@mapNotNull null
            val id = o["id"] as? String ?: return@mapNotNull null
            val member = o["member"] as? String ?: return@mapNotNull null
            fun num(k: String) = ((o[k] as? Number)?.toLong() ?: 0L).coerceAtLeast(0)
            member to uniffi.vulti_ffi.MemberGrant(id, (o["ids"] as? List<*>).orEmpty().filterIsInstance<String>(), num("keys").toUInt(),
                if (o["purpose"] == "change") "change" else "use", num("at").toULong(), num("until").toULong())
        }
    }

    fun keepLockedGrant(member: String, g: uniffi.vulti_ffi.MemberGrant) = synchronized(files) {
        saveLockedGrants(lockedGrants().filter { it.second.id != g.id } + (member to g))
    }

    /** [ids] are in the vault now, or over. */
    fun dropLockedGrants(ids: Set<String>) = synchronized(files) { saveLockedGrants(lockedGrants().filter { it.second.id !in ids }) }

    private fun saveLockedGrants(l: List<Pair<String, uniffi.vulti_ffi.MemberGrant>>) = files.saveLockedGrants(if (l.isEmpty()) null else
        Json.write(mapOf("v" to 1, "grants" to l.map { (m, g) ->
            mapOf("id" to g.id, "member" to m, "ids" to g.ids, "keys" to g.keys.toLong(), "purpose" to g.purpose, "at" to g.at.toLong(), "until" to g.until.toLong())
        })).toByteArray())

    /** A locked device: whether [host] / [username] is a shared login with a code, as the unlocked vault last listed them. */
    fun codeLoginKnown(host: String, username: String): Boolean {
        val known = mainRoster()?.codeLogins ?: return false
        val h = siteToHost(host) ?: host
        val site = siteKey(h) ?: h
        // As [codeSite] has it: that host's login; for a bare site its only one; for a subdomain the whole site's.
        return listOf(host, h, if (h == site) "*.$site" else site).any { codeLoginHash(it, username) in known }
    }

    /**
     * A member's saves that a locked device of the vault took ([member]: its
     * id, [note]: the copy's unsynced note): kept as carried items marked
     * with the member, unless here already or done. They join the vault only
     * through an unlocked device's member checks ([memberSaves]).
     */
    fun keepMemberSaves(saves: List<ByteArray>, member: String, note: () -> ByteArray?): Int =
        keepMemberSaves(saves.map { it to emptyMap() }, member, null, note)

    /**
     * The same, each save with the notes the member sealed to the owner's
     * devices (`notes` beside `saves`, [memberNotes]): the one for [ownKey]
     * becomes the copy's note, so it lists the save's site and user name;
     * all of them are kept, to pass on to the vault's other devices.
     */
    fun keepMemberSaves(saves: List<Pair<ByteArray, Map<String, String>>>, member: String, ownKey: ByteArray?,
                        note: () -> ByteArray?): Int = synchronized(files) {
        val main = files.loadMain() ?: return@synchronized 0
        val mark = inboxMark(main)
        val have = files.inbox().values.mapTo(HashSet()) { itemHash(it) }
        have.addAll(readDone())
        // At most [MAX_SHARE_SAVES] kept for one member, however often it comes: it cannot fill the device.
        val held = files.inboxMeta().values.count { InboxMeta.from(it)?.member == member }
        var kept = 0
        val keptSaves = ArrayList<ByteArray>()
        val mine = ownKey?.let(::keyId)
        for ((save, notes) in saves.take(MAX_SHARE_SAVES)) {
            if (held + kept >= MAX_SHARE_SAVES) break
            if (save.isEmpty() || save.size > MAX_SHARE_SAVE) continue
            val item = mark + save
            if (!have.add(itemHash(item))) continue
            val clean = memberNotes(notes)
            val forMe = mine?.let { clean[it] }?.let { try { B64.decode(it) } catch (_: ProtocolException) { null } }
                ?.takeIf { it.isNotEmpty() && it.size <= MAX_NOTE }
            files.addInbox(item, forMe ?: note(), InboxMeta("", true, member).toBytes(),
                if (clean.isEmpty()) null else Json.write(clean).toByteArray(Charsets.UTF_8))
            keptSaves += save
            kept++
        }
        noteMine(main, keptSaves)
        kept
    }

    /** The main vault's carried member saves: (item id, the save without its mark, the member's id). */
    fun memberSaves(): List<Triple<String, ByteArray, String>> = synchronized(files) {
        val main = files.loadMain() ?: return@synchronized emptyList()
        val mark = inboxMark(main)
        val meta = files.inboxMeta()
        files.inbox().mapNotNull { (id, item) ->
            val m = meta[id]?.let { InboxMeta.from(it) }?.member?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            if (!item.startsWith(mark) || item.size <= mark.size) null else Triple(id, item.copyOfRange(mark.size, item.size), m)
        }
    }

    /** The member each of the main vault's inbox items was saved by, by item id ("" for the vault's own devices). */
    fun inboxMembers(): Map<String, String> = synchronized(files) {
        files.inboxMeta().mapValues { (_, m) -> InboxMeta.from(m)?.member ?: "" }
    }

    // ------------------------------- notes for the other devices (APP-PROTOCOL "Two locked devices")

    /** The quick keys of the main vault's other devices this device has heard, oldest first. */
    fun peerKeys(): List<ByteArray> = synchronized(files) { readPeers() }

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
        val (asks, lists) = readRelay()
        writePeers(next, asks, lists)
    }

    // ---------------- what a locked device passes on (APP-PROTOCOL "Changes by way of a locked device")

    /** The asks and lists kept with the peer keys: `"asks"` and `"lists"` of `peers.json`. */
    private fun readRelay(): Pair<List<RelayAsk>, List<RelayList>> = try {
        files.loadPeers()?.let { b ->
            val j = Json.parseObject(String(b, Charsets.UTF_8))
            RelayAsk.parse(j["asks"]) to RelayList.parse(j["lists"])
        } ?: (emptyList<RelayAsk>() to emptyList<RelayList>())
    } catch (_: Exception) { emptyList<RelayAsk>() to emptyList<RelayList>() }

    /** [uses], [mine] null: as they are. */
    private fun writePeers(keys: List<ByteArray>, asks: List<RelayAsk>, lists: List<RelayList>,
                           uses: List<RelayUse>? = null, mine: List<Pair<Long, String>>? = null) {
        val u = uses ?: readUses().first
        val m = mine ?: readUses().second
        files.savePeers(Json.write(mapOf("v" to 1, "keys" to keys.map { B64.encode(it) }) +
            (if (asks.isEmpty()) emptyMap() else mapOf("asks" to asks.map { it.toJson() })) +
            (if (lists.isEmpty()) emptyMap() else mapOf("lists" to lists.map { it.toJson() })) +
            (if (u.isEmpty()) emptyMap() else mapOf("uses" to u.map { it.toJson() })) +
            (if (m.isEmpty()) emptyMap() else mapOf("newsUses" to m.map { mapOf("at" to it.first, "note" to it.second) }))
        ).toByteArray(Charsets.UTF_8))
    }

    // ---------------------------------------- uses told by a locked device (APP-PROTOCOL, same name)

    /**
     * `"uses"` of `peers.json`: the uses held for the vault's other devices
     * (made here while locked, or carried), oldest first; and `"newsUses"`:
     * the ones the other devices told this one, sealed to its quick key.
     */
    private fun readUses(): Pair<List<RelayUse>, List<Pair<Long, String>>> = try {
        files.loadPeers()?.let { b ->
            val j = Json.parseObject(String(b, Charsets.UTF_8))
            RelayUse.parse(j["uses"]) to (j["newsUses"] as? List<*>).orEmpty().take(RelayUse.LISTED).mapNotNull { a ->
                val u = a as? Map<*, *> ?: return@mapNotNull null
                val at = (u["at"] as? Number)?.takeIf { it !is Double }?.toLong() ?: return@mapNotNull null
                val note = u["note"] as? String ?: return@mapNotNull null
                at to note
            }
        } ?: (emptyList<RelayUse>() to emptyList<Pair<Long, String>>())
    } catch (_: Exception) { emptyList<RelayUse>() to emptyList<Pair<Long, String>>() }

    /** The uses held for the vault's other devices, oldest first. */
    fun relayUses(): List<RelayUse> = synchronized(files) { readUses().first }

    /**
     * Logins used on the vault's other devices while they were locked, since
     * this device last had the vault: notes sealed to its quick key, newest
     * first. Needs no key to count.
     */
    fun newsUses(): List<ByteArray> = synchronized(files) {
        val seen = mainRoster()?.seen?.takeIf { it > 0 } ?: return@synchronized emptyList()
        readUses().second.filter { it.first > seen }.sortedByDescending { it.first }
            .mapNotNull { try { B64.decode(it.second) } catch (_: Exception) { null } }
    }

    /**
     * Takes uses made here or brought by a session. One for this device (true
     * is returned) is kept for its locked home when it is after its `seen`;
     * the others are held for the device they are for. None dated more than
     * an hour ahead, or older than the lists reach.
     */
    fun takeUses(new: List<RelayUse>, own: ByteArray?): Boolean = synchronized(files) {
        if (new.isEmpty() || files.loadMain() == null) return@synchronized false
        val me = own?.let { keyId(it) }
        val now = nowSeconds()
        val seen = mainRoster()?.seen?.takeIf { it > 0 }
        val (hadHeld, hadMine) = readUses()
        var mine = hadMine.filter { seen != null && it.first > seen }
        var held = hadHeld.filter { it.at + LISTS_REACH_S > now && it.to != me }
        var took = false
        for (u in new) {
            if (u.at > now + 3600 || u.at + LISTS_REACH_S <= now) continue
            if (u.to == me) {
                if (seen == null || u.at <= seen || mine.any { it.second == u.note }) continue
                mine = mine + (u.at to u.note)
                took = true
            } else if (u !in held) held = held + u
        }
        mine = mine.sortedBy { it.first }.takeLast(RelayUse.LISTED)
        held = held.sortedBy { it.at }.takeLast(RelayUse.KEPT)
        if (mine != hadMine || held != hadHeld) {
            val (asks, lists) = readRelay()
            writePeers(readPeers(), asks, lists, held, mine)
        }
        took
    }

    /** A login this device used while locked, told to every other device known: sealed to each one's quick key. */
    fun tellUse(note: UnsyncedNote, own: ByteArray?) {
        val uses = peerKeys().filter { own == null || !it.contentEquals(own) }.mapNotNull { k ->
            try { RelayUse(keyId(k), note.at.toLong(), B64.encode(sealUnsyncedNote(k, note))) } catch (_: Exception) { null }
        }
        takeUses(uses, own)
    }

    /** The other locked devices' asks held, oldest first; never [own]'s. */
    fun relayAsks(own: ByteArray?): List<RelayAsk> = synchronized(files) {
        readRelay().first.filter { own == null || !it.key.contentEquals(own) }
    }

    /** The lists carried for other devices; never one for [own]. */
    fun relayLists(own: ByteArray?): List<RelayList> = synchronized(files) {
        val me = own?.let { keyId(it) }
        readRelay().second.filter { it.to != me }
    }

    /**
     * Remembers other devices' asks. [direct]: said by the device itself, so
     * it replaces what was held; else only a later `seen`, or the same with
     * more of its own saves, does. A list for another `seen` of that device
     * goes. Nothing without a main vault.
     */
    fun rememberAsks(new: List<RelayAsk>, direct: Boolean, own: ByteArray?) = synchronized(files) {
        val add = new.filter { own == null || !it.key.contentEquals(own) }
        if (add.isEmpty() || files.loadMain() == null) return@synchronized
        var asks = relayAsks(own)
        for (a in add) {
            val had = asks.firstOrNull { it.key.contentEquals(a.key) }
            // The same `seen` and more ids, or what it had where the one kept does not say.
            if (had != null && !(direct || a.seen > had.seen ||
                    (a.seen == had.seen && (a.mine.size > had.mine.size || (a.from > 0 && had.from == 0L))))) continue
            asks = asks.filter { it !== had } + a
        }
        asks = asks.takeLast(MAX_PEERS)
        val seen = asks.associate { it.id to it.seen }
        writePeers(readPeers(), asks, relayLists(own).filter { l -> seen[l.to]?.let { l.seen <= it } ?: true })
    }

    /**
     * Takes the lists a session brought. One for this device becomes its own
     * (true is returned) when it is for its `seen` and newer than what it
     * has; the others are carried, the newest of each device, when no ask
     * held says another `seen`.
     */
    fun takeLists(new: List<RelayList>, own: ByteArray?): Boolean = synchronized(files) {
        if (new.isEmpty() || files.loadMain() == null) return@synchronized false
        val me = own?.let { keyId(it) }
        val limit = nowSeconds() + 3600
        val asks = relayAsks(own)
        val seen = asks.associate { it.id to it.seen }
        var lists = relayLists(own)
        var took = false
        for (l in new) {
            if (l.at > limit) continue
            if (l.to == me) {
                val mine = files.loadMainRoster()?.let { MainRoster.fromBytes(it) }?.seen?.takeIf { it > 0 } ?: continue
                val (count, notes) = l.counted(mine) ?: continue
                if (takeNews(count, notes, mine, l.at, direct = false)) took = true
                continue
            }
            // One made for a later `seen` than that device says it has: not for it.
            val s = seen[l.to]
            if (s != null && l.seen > s) continue
            val had = lists.firstOrNull { it.to == l.to }
            if (had != null && l.at < had.at) continue
            lists = lists.filter { it !== had } + l
        }
        writePeers(readPeers(), asks, lists.takeLast(MAX_PEERS))
        took
    }

    /**
     * `asks`, `relay` and `uses` as `device_hello`, `device_more` and `inbox`
     * send them, with what tells one sending from the next (asks, then lists
     * with the uses).
     */
    fun relayFields(own: ByteArray?): Triple<Map<String, Any?>, String, String> = synchronized(files) {
        val asks = relayAsks(own)
        val lists = relayLists(own)
        val uses = readUses().first
        Triple((if (asks.isEmpty()) emptyMap() else mapOf("asks" to asks.map { it.toJson() })) +
            (if (lists.isEmpty()) emptyMap() else mapOf("relay" to lists.map { it.toJson() })) +
            (if (uses.isEmpty()) emptyMap() else mapOf("uses" to uses.map { it.toJson() })),
            asks.joinToString(",") { "${it.id}:${it.seen}:${it.mine.size}" },
            lists.joinToString(",") { "${it.to}:${it.seen}:${it.at}" } + "|${uses.size}:${uses.lastOrNull()?.at ?: 0}:${uses.lastOrNull()?.note?.takeLast(8) ?: ""}")
    }

    /** A locked save's notes for every known peer: `{"<key id>":"<b64>"}`, or null when there are none. */
    fun sealPeerNotes(note: UnsyncedNote): ByteArray? = sealNotes(peerKeys(), note)

    private fun sealNotes(keys: List<ByteArray>, note: UnsyncedNote): ByteArray? {
        val out = LinkedHashMap<String, String>()
        for (k in keys) try { out[keyId(k)] = B64.encode(sealUnsyncedNote(k, note)) } catch (_: Exception) {}
        return if (out.isEmpty()) null else Json.write(out).toByteArray(Charsets.UTF_8)
    }

    // ------------------------------------- carrying saves (APP-PROTOCOL "Two locked devices")

    /** A main-vault save as it goes out: item id, the whole item, its blob id ("" for none). */
    class OutSave(val id: String, val item: ByteArray, val blob: String, val notes: Map<String, String> = emptyMap(), val member: String = "",
                  val accepted: String = "") {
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
                    note: () -> ByteArray?): List<String> = keepCarried(saves, ownKey, emptyList(), note)

    /**
     * The same, [members] running beside [saves]: the member a carried save
     * came from ("" for the vault's own devices), kept with the copy so the
     * save still joins the vault only through the member checks.
     */
    fun keepCarried(saves: List<Triple<ByteArray, String, Map<String, String>>>, ownKey: ByteArray?, members: List<String>,
                    note: () -> ByteArray?): List<String> = keepCarried(saves, ownKey, members, emptyList(), note)

    /**
     * The same, [ids] running beside [saves] too: the id a login save will
     * have in the vault, as the device that made it said (`acceptedSaveId`;
     * "" when not said), kept with the copy and among this device's own.
     */
    fun keepCarried(saves: List<Triple<ByteArray, String, Map<String, String>>>, ownKey: ByteArray?, members: List<String>,
                    ids: List<String>, note: () -> ByteArray?): List<String> = synchronized(files) {
        val main = files.loadMain() ?: return@synchronized emptyList()
        val mark = inboxMark(main)
        val have = files.inbox().values.mapTo(HashSet()) { itemHash(it) }
        have.addAll(readDone())
        val mine = ownKey?.let(::keyId)
        val wanted = ArrayList<String>()
        val keptSaves = ArrayList<ByteArray>()
        val keptIds = ArrayList<String>()
        for ((i, save) in saves.take(MAX_SHARE_SAVES).withIndex()) {
            val (item, blob, notes) = save
            if (!item.startsWith(mark) || item.size <= mark.size || item.size > MAX_SHARE_SAVE + mark.size) continue
            if (!have.add(itemHash(item))) continue
            val member = members.getOrNull(i)?.takeIf { isMemberId(it) } ?: ""
            val b = if (member.isNotEmpty()) "" else blob.takeIf { isFileBlobId(it) } ?: ""
            val kept = cleanNotes(notes)
            val forMe = mine?.let { kept[it] }?.let { try { B64.decode(it) } catch (_: ProtocolException) { null } }
                ?.takeIf { it.isNotEmpty() && it.size <= MAX_NOTE }
            val id = ids.getOrNull(i)?.takeIf { isAcceptedId(it) } ?: ""
            files.addInbox(item, forMe ?: note(), InboxMeta(b, true, member, id).toBytes(),
                if (kept.isEmpty()) null else Json.write(kept).toByteArray(Charsets.UTF_8))
            keptSaves += item.copyOfRange(mark.size, item.size)
            if (id.isNotEmpty()) keptIds += id
            if (b.isNotEmpty()) wanted += b
        }
        noteMine(main, keptSaves, keptIds)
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
     * The waiting saves by id, with no key: what an open Inbox checks its rows
     * against. [decoy]: the decoy vault is open, which says nothing of what
     * waits for the real one; the saves for shared logins count in either.
     */
    fun unsyncedRefs(decoy: Boolean = false): Set<String> =
        unsyncedItems().filter { (_, shared) -> shared || !decoy }.map { it.first }.toSet()

    /**
     * The unsynced changes, newest first: each item's note through [open]
     * (one device-key operation each, under one approval). An item without a
     * note, or whose note does not open, is listed without a site. At most
     * [limit] are listed; the rest are counted.
     */
    fun unsynced(limit: Int = MAX_UNSYNCED_LISTED, open: (ByteArray) -> UnsyncedNote?): UnsyncedList {
        val items = unsyncedItems().asReversed()
        val (notes, meta) = synchronized(files) { files.inboxNotes() to files.inboxMeta() }
        val changes = items.take(limit).map { (id, shared) ->
            val carried = meta[id]?.let { InboxMeta.from(it)?.carried } == true
            val n = notes[id]?.let { try { open(it) } catch (_: VultiException) { null } }
            if (n != null) UnsyncedChange(n.site, n.username, n.kind, n.at.toLong() * 1000, shared, carried, id)
            else UnsyncedChange(null, "", "", files.inboxTime(id), shared, carried, id)
        }
        return UnsyncedList(changes, items.size - changes.size)
    }

    /**
     * At unlock, before the first reconcile: move this vault's locked saves
     * into its log. Returns how many were added.
     */
    internal fun importInbox(slot: Slot, log: VaultLog): Int {
        // What the other devices sent while this one was locked, first ("Records while locked").
        importInboxLog(slot, log)
        val mark = inboxMark(slot.state!!.vault)
        // A member's saves wait for the unlocked session's member checks ([memberSaves]).
        val members = inboxMembers()
        val mine = files.inbox().filter { (id, item) -> item.startsWith(mark) && members[id].isNullOrEmpty() }
        if (mine.isEmpty()) return 0
        var added = 0
        for (item in mine.values) {
            // An item the log refuses can never join; it is dropped with the rest.
            try { log.add(item.copyOfRange(mark.size, item.size)); added++ } catch (_: VultiException) {}
        }
        slot.saveLog(log.toBytes()) // in the blob before it leaves the inbox
        // On the done list too, so a copy another locked device carries is not taken back.
        if (isHomeVault(slot.state!!.vault)) settleInbox(mine.keys) else mine.keys.forEach { files.removeInbox(it) }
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
        files.saveDecoyQuick(null)
        files.savePasskeys(null)
        files.saveAppLinks(null)
        files.saveMain(null)
    }

    /**
     * An accepted package (step 2-3 of "The package"): [quick] is the shared
     * quick store already rebuilt from its logins. All of it sits beside any
     * vault of the device's own. The membership is written last and removed
     * first ([leave]).
     */
    fun acceptShare(pkg: SharePackage, sealed: ByteArray, quick: ByteArray, ownKey: ByteArray, owner: Long? = null) = synchronized(files) {
        if (homeVault()?.contentEquals(pkg.vault) == true || inAnotherHome(pkg.vault)) throw ProtocolException("own vault")
        files.saveShared(pkg.vault)
        files.saveSharedQuick(quick)
        files.savePackage(sealed)
        // The shared files this package no longer names go ("Files for a member").
        memberBlobs.keepOnly(pkg.logins.mapNotNull { it.file?.blob })
        saveOwnerKeys(pkg.noteKeys)
        // The addresses already learned stay, for owner devices whose key did not change.
        val old = membership()
        val keptTcs = old?.let { o -> o.tcs.filterKeys { id -> o.roster[id]?.let { a -> pkg.roster[id.toUByte()]?.let { Pins.same(a, it) } } == true } }.orEmpty()
        files.saveMembership(Membership(pkg.member, pkg.from, pkg.seq.toLong(), ownKey,
            // [owner]: a desktop account's owner, pinned at Use and kept from then on.
            pkg.roster.mapKeys { it.key.toInt() },
            vaultMark(pkg.vault), owner ?: old?.owner, pkg.version.toLong(),
            keptTcs, old?.tcsAt.orEmpty().filterKeys { it in keptTcs.keys }).toBytes())
    }

    /** An owner device's tailcat address, as it sent it to this member (automatic sync, or the share code). */
    fun rememberMemberTc(identity: ByteArray, tc: String, at: Long = 0) = synchronized(files) {
        val m = membership() ?: return@synchronized
        val id = m.idOf(identity) ?: return@synchronized
        val (t, a) = Tailcat.direct(m.tcs, m.tcsAt, id, tc, at) ?: return@synchronized
        files.saveMembership(Membership(m.member, m.from, m.seq, m.key, m.roster, m.mark, m.owner, m.version, t, a).toBytes())
    }

    /**
     * Owner devices' tailcat addresses as another owner device sent them
     * (its `tcs` and `tcs_at`), so this member dials each from any network:
     * one replaces a known address only when newer ([Tailcat.merge]).
     */
    fun learnMemberTcs(tcs: Map<Int, String>, at: Map<Int, Long> = emptyMap()) = synchronized(files) {
        val m = membership() ?: return@synchronized
        val (t, a) = Tailcat.merge(m.tcs, m.tcsAt, tcs, at) { it in m.roster.keys } ?: return@synchronized
        files.saveMembership(Membership(m.member, m.from, m.seq, m.key, m.roster, m.mark, m.owner, m.version, t, a).toBytes())
    }

    /** Leaving: the membership, the shared vault, its quick store, package, the shared files' blobs and saves go. */
    fun leave() { leave(null) }

    /**
     * [leave], only while this device is still the member [member] (null: whichever it is). A session that
     * began before it was removed and added again may bring its "removed" late: that ends the old membership,
     * not the one it has now. True if it left.
     */
    fun leave(member: String?): Boolean = synchronized(files) {
        if (!isMember() || member != null && membership()?.member != member) return@synchronized false
        files.saveMembership(null)
        files.loadShared()?.let { v ->
            val mark = inboxMark(v)
            files.inbox().forEach { (id, item) -> if (item.startsWith(mark)) files.removeInbox(id) }
        }
        files.saveShared(null)
        files.saveSharedQuick(null)
        files.savePackage(null)
        memberBlobs.clear()
        files.saveOwnerKeys(null)
        files.saveWaitingShare(null)
        true
    }

    /** The owner's note keys a package brought, replacing the last ones: at most [MAX_PEERS], each a device key. */
    private fun saveOwnerKeys(keys: List<ByteArray>) {
        val clean = keys.filter(::isDeviceKey).distinctBy { hex(it) }.take(MAX_PEERS)
        files.saveOwnerKeys(if (clean.isEmpty()) null else Json.write(mapOf("v" to 1, "keys" to clean.map { B64.encode(it) })).toByteArray(Charsets.UTF_8))
    }

    /** The quick keys of the owner's devices, from the last package taken: a member's locked save is noted to each. */
    fun ownerKeys(): List<ByteArray> = synchronized(files) {
        if (!isMember()) return@synchronized emptyList()
        try {
            files.loadOwnerKeys()?.let { b ->
                (Json.parseObject(String(b, Charsets.UTF_8))["keys"] as? List<*>).orEmpty().mapNotNull { k ->
                    (k as? String)?.let { try { B64.decode(it) } catch (_: ProtocolException) { null } }?.takeIf(::isDeviceKey)
                }.take(MAX_PEERS)
            }.orEmpty()
        } catch (_: Exception) { emptyList() }
    }

    /** A member's locked save's notes for the owner's devices: `{"<key id>":"<b64>"}`, or null when there are none. */
    fun sealOwnerNotes(note: UnsyncedNote): ByteArray? = sealNotes(ownerKeys(), note)

    /**
     * A member's inbox as it goes out in `share_hello`: (item id, save) for
     * the published vault, at most [MAX_SHARE_SAVES], whose base64 fits one
     * frame with room to spare. The rest wait for the next scan. A save over
     * [MAX_SHARE_SAVE] bytes can never be taken in, so it is dropped here.
     */
    fun sharedSaves(maxEncoded: Int = MAX_FRAME / 2): List<SharedSave> = synchronized(files) {
        val shared = sharedVault() ?: return@synchronized emptyList()
        val mark = inboxMark(shared)
        val peerNotes = files.inboxPeerNotes()
        val out = ArrayList<SharedSave>()
        var size = 0
        for ((id, item) in files.inbox()) {
            if (!item.startsWith(mark)) continue
            val save = item.copyOfRange(mark.size, item.size)
            if (save.isEmpty() || save.size > MAX_SHARE_SAVE) { files.removeInbox(id); continue }
            val notes = peerNotes[id]?.let { memberNotes(parseNotes(it)) }.orEmpty()
            val encoded = (save.size + 2) / 3 * 4 + 3 + 3 + notes.entries.sumOf { it.key.length + it.value.length + 6 }
            if (out.size >= MAX_SHARE_SAVES || size + encoded > maxEncoded) continue
            size += encoded
            out += SharedSave(id, save, notes)
        }
        out
    }

    /**
     * A member's save as it goes to the owner: inbox item id, the save, and
     * its notes for the owner's devices (`{"<key id>":"<b64>"}`, maybe none),
     * sent as `notes` beside `saves`.
     */
    data class SharedSave(val first: String, val second: ByteArray, val notes: Map<String, String> = emptyMap())

    /** Remove inbox items by id (the saves a member delivered). */
    fun removeInbox(ids: List<String>) = synchronized(files) { ids.forEach { files.removeInbox(it) } }

    // ------------------------------------------------------- automatic sync

    /** The main vault's roster as kept beside it, or null (no main vault, or not written yet). */
    fun mainRoster(): MainRoster? = synchronized(files) {
        if (files.loadMain() == null) null else files.loadMainRoster()?.let { MainRoster.fromBytes(it) }
    }

    /** A co-signer this device helped to add to the main vault. */
    fun keepCosigner(entry: CosignerEntry) = synchronized(files) {
        val r = files.loadMainRoster()?.let { MainRoster.fromBytes(it) } ?: return@synchronized
        files.saveMainRoster(r.copy(cosigners = CosignerEntry.adding(entry, r.cosigners)).toBytes())
    }

    private fun changeRoster(change: (MainRoster) -> MainRoster) = synchronized(files) {
        val r = files.loadMainRoster()?.let { MainRoster.fromBytes(it) } ?: return@synchronized
        val now = change(r)
        if (now != r) files.saveMainRoster(now.toBytes())
    }

    /** This device's own pieces of the main vault's codes ([MainRoster.cosignCodes]). */
    fun keepCosignCodes(codes: Map<String, String>) = changeRoster { it.copy(cosignCodes = codes) }

    /** Co-signer [id] helped now. */
    fun usedCosigner(id: Int) = changeRoster { it.copy(cosignUsed = it.cosignUsed + (id to nowSeconds())) }

    /** The main vault's co-signers with [change] made; true when that changed them. */
    fun changeCosigners(change: (List<CosignerEntry>) -> List<CosignerEntry>?): Boolean = synchronized(files) {
        val r = files.loadMainRoster()?.let { MainRoster.fromBytes(it) } ?: return@synchronized false
        val now = change(r.cosigners) ?: return@synchronized false
        files.saveMainRoster(r.copy(cosigners = now).toBytes())
        true
    }

    /**
     * A locked device learned a peer's tailcat address during automatic sync:
     * kept in the copy beside the main vault's roster ([MainRoster.tcs]).
     */
    fun rememberMainTc(deviceId: Int, tc: String, at: Long = 0) = synchronized(files) {
        val r = files.loadMainRoster()?.let { MainRoster.fromBytes(it) } ?: return@synchronized
        if (deviceId !in r.roster.keys) return@synchronized
        val (t, a) = Tailcat.direct(r.tcs, r.tcsAt, deviceId, tc, at) ?: return@synchronized
        files.saveMainRoster(r.copy(tcs = t, tcsAt = a).toBytes())
    }

    /** The other devices' addresses as a peer knows them, while locked: each replaces the kept one only when newer ([Tailcat.merge]); never this device's ([me]). */
    fun hearMainTcs(tcs: Map<Int, String>, at: Map<Int, Long>, me: Int) = synchronized(files) {
        val r = files.loadMainRoster()?.let { MainRoster.fromBytes(it) } ?: return@synchronized
        val (t, a) = Tailcat.merge(r.tcs, r.tcsAt, tcs, at) { it in r.roster.keys && it != me } ?: return@synchronized
        files.saveMainRoster(r.copy(tcs = t, tcsAt = a).toBytes())
    }

    /** This device on tailcat, or null when the library is not there (APP-PROTOCOL.md "Over tailcat"). */
    fun tailcat(): TailcatNode? = TailcatNode.of(files.device)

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
    fun mainSaves(maxEncoded: Int = MAX_FRAME / 2, skip: Set<String> = emptySet()): List<OutSave> = synchronized(files) {
        val main = files.loadMain() ?: return@synchronized emptyList()
        val mark = inboxMark(main)
        val meta = files.inboxMeta()
        val peerNotes = files.inboxPeerNotes()
        val out = ArrayList<OutSave>()
        var size = 0
        for ((id, item) in files.inbox().entries.sortedWith(compareBy({ files.inboxTime(it.key) }, { it.key }))) {
            if (!item.startsWith(mark) || item.size <= mark.size) continue
            if (item.size > MAX_SHARE_SAVE + mark.size) continue
            // Already with the other side ([skip], item hashes): left out before the limits, so the ones after them get their turn.
            if (skip.isNotEmpty() && itemHash(item) in skip) continue
            val notes = peerNotes[id]?.let(::parseNotes).orEmpty()
            val encoded = (item.size + 2) / 3 * 4 + 3 + 70 + notes.entries.sumOf { it.key.length + it.value.length + 6 }
            if (out.size >= MAX_SHARE_SAVES || size + encoded > maxEncoded) continue
            size += encoded
            val m = meta[id]?.let { InboxMeta.from(it) }
            out += OutSave(id, item, m?.blob ?: "", notes, m?.member ?: "", m?.id ?: "")
        }
        out
    }

    /** How many of the main vault's saves are this device's own, not carried for another (the daily reminder). */
    fun ownSaveIds(): Set<String> = synchronized(files) {
        val meta = files.inboxMeta()
        files.inbox().keys.filterTo(HashSet()) { meta[it]?.let { m -> InboxMeta.from(m) }?.carried != true }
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

        /** Most notes beside one member's save, and the longest (base64 characters). */
        const val MAX_MEMBER_NOTES = 8
        const val MAX_MEMBER_NOTE = 1024

        /**
         * A member's save's notes for the owner's devices, as sent or kept:
         * at most [MAX_MEMBER_NOTES], by key id, none over [MAX_MEMBER_NOTE]
         * base64 characters; anything else is dropped. Not a map: none.
         */
        fun memberNotes(notes: Any?): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for ((k, v) in (notes as? Map<*, *>).orEmpty()) {
                if (out.size >= MAX_MEMBER_NOTES) break
                if (k is String && isKeyId(k) && v is String && v.isNotEmpty() && v.length <= MAX_MEMBER_NOTE) out[k] = v
            }
            return out
        }

        /** A member's `saves` with the `notes` running beside them: a bad save is dropped, bad notes are none. */
        fun memberSavesWithNotes(saves: Any?, notes: Any?): List<Pair<ByteArray, Map<String, String>>> {
            val n = (notes as? List<*>).orEmpty()
            return (saves as? List<*>).orEmpty().take(MAX_SHARE_SAVES).mapIndexedNotNull { i, s ->
                val save = (s as? String)?.let { try { B64.decode(it) } catch (_: ProtocolException) { null } }
                    ?.takeIf { it.isNotEmpty() && it.size <= MAX_SHARE_SAVE } ?: return@mapIndexedNotNull null
                save to memberNotes(n.getOrNull(i))
            }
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
fun roleName(deviceId: Int?): String = shown("Other device")

/** A device's name for the screen: the stand-ins for one that sent none ([roleName]) in the device's language, a real name as it is. */
fun shownDevice(name: String): String = when (name) {
    "Other device" -> tr("Other device")
    "another device" -> tr("another device")
    else -> name
}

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


/**
 * One save made while locked that has not joined its vault yet, as the
 * locked home lists it. Never a password. [site] null: saved without a note.
 * [kind]: "add", "edit", "retire" (a member agent's), "passkey" or "file" (a file dropped while locked:
 * [site] its label, [username] its file name). [shared]: saved to the logins someone
 * shared with this device, so their owner gets it.
 */
data class UnsyncedChange(val site: String?, val username: String, val kind: String, val atMs: Long, val shared: Boolean,
                          /** A copy this device holds for another device or a member, not its own save. */
                          val carried: Boolean = false,
                          /** The waiting save it is the note of ([Vaults.unsyncedRefs]): an open list drops the row when the save has gone to the vault. Empty for a row that is not a waiting save. */
                          val ref: String = "",
                          /** The device it happened on, by name; empty when not known. */
                          val by: String = "") {
    val what: String get() = when (kind) {
        "add" -> tr("Added")
        "edit" -> tr("Edited")
        "retire" -> tr("Retire asked")
        "passkey" -> tr("Passkey added")
        "file" -> tr("File added")
        "carried" -> tr("Not in the vault yet")
        // On another device, told by an unlocked one (SPEC.md 6.26).
        "review" -> tr("Waiting for review")
        "used" -> if (by.isEmpty()) tr("Used") else tr("Used on {0}", shownDevice(by))
        else -> tr("Saved change")
    }

    /** The line's title: the site, or for a copy carried for another device ("carried": [site] is its name), "Saved on <name>". */
    val title: String? get() = if (kind == "carried" && site != null) tr("Saved on {0}", shownDevice(site)) else site
}

/** What the locked home's "unsynced changes" shows; [more]: further changes, not listed. */
data class UnsyncedList(val changes: List<UnsyncedChange>, val more: Int)

/** "1 unsynced change", "3 unsynced changes". */
fun unsyncedLabel(count: Int): String = trn(count, "{0} unsynced changes")

/**
 * What the locked home's "changes from your other devices" shows (SPEC.md
 * 6.26): what was added, edited or waits for review there, then what was
 * used there and not changed, each newest first; [more]: further changes,
 * counted and not listed.
 */
data class NewsList(val changes: List<UnsyncedChange>, val used: List<UnsyncedChange>, val more: Int)

/** With nothing changed, only logins used there: the same line, for the same list. */
val USED_LABEL: String get() = tr("Used on your other devices")

/**
 * A failed run's reason when two devices' shares are from different key
 * changes (core EpochMismatch): one missed an Export emergency key or Add
 * device the others took part in.
 */
/** An unlock with [peer], whose share is from another key change than this device's: who, and what to do. */
fun outOfStep(peer: String) = Words.put(OUT_OF_STEP, arrayOf(peer))
private val OUT_OF_STEP = shown("{0} and this device are out of step: one missed the last key change. Unlock with another of your devices, then bring the one left out back with Add device")

/**
 * Add device on a device that holds a vault under the code's name, when that is not the vault
 * of the code (another vault, or the decoy vault): the reason, the same on every platform.
 */
val ALREADY_SET_UP = shown("Already set up")

/** Storage from before homes could not be moved in whole ([HomeFiles.stuck]): shown plainly, nothing is written. */
val STORAGE_PROBLEM = shown("Vulti could not read its storage. Unlock this device and open Vulti again.")

/** The reason a host fails an out-of-step unlock with, so the guest says the same with the host's name. */
const val OUT_OF_STEP_WIRE = "keys out of step"

/**
 * Export emergency key, host: this device saved its new key share, but [device] did not say it
 * did; it may hold the share from before. The one line on the key screens, under the key that
 * was made all the same: a picture ([picture]) is a key, a QR a code.
 */
fun notConfirmed(device: String, picture: Boolean, several: Boolean = false) =
    if (picture) {
        if (several) tr("{0} did not confirm the new key. Bring them back with Add device", shownDevice(device))
        else tr("{0} did not confirm the new key. Bring it back with Add device", shownDevice(device))
    } else {
        if (several) tr("{0} did not confirm the new code. Bring them back with Add device", shownDevice(device))
        else tr("{0} did not confirm the new code. Bring it back with Add device", shownDevice(device))
    }

/** [names] as one subject: "<a>", or "<a> and <b>" when neither guest confirmed. */
fun namedTogether(names: List<String>) = names.map(::shownDevice).reduce { a, b -> tr("{0} and {1}", a, b) }

/** Add device, host: the same of the other device that has the vault; the reason the run ends with. */
fun survivorNotConfirmed(device: String) = Words.put(SURVIVOR_NOT_CONFIRMED, arrayOf(device))
private val SURVIVOR_NOT_CONFIRMED = shown("{0} did not confirm the key change. Bring it back with Add device")

/** The reason an export's host ends the connection of a guest that did not say `saved` with. */
const val NOT_CONFIRMED_WIRE = "not confirmed"

val STALE_SHARE = shown("Keys out of step: a device missed the last key change. Unlock with your other devices.")

/**
 * A failed run's reason ([Outcome.Failed], or what the other device said) as a line for the
 * screen. Reasons are English: they are sent, and compared. One the apps do not know is an
 * internal error, shown as it is.
 */
fun reasonText(reason: String): String {
    for (line in listOf(OUT_OF_STEP, SURVIVOR_NOT_CONFIRMED)) {
        val rest = line.removePrefix("{0}")
        if (reason.endsWith(rest)) return Words.put(say(line), arrayOf(shownDevice(reason.removeSuffix(rest)))).replaceFirstChar { it.uppercase() }
    }
    return when (reason) {
        OUT_OF_STEP_WIRE -> tr("Keys out of step")
        NOT_CONFIRMED_WIRE -> tr("Not confirmed")
        "failed" -> tr("Failed")
        "handshake failed" -> tr("Handshake failed")
        "no answer" -> tr("No answer")
        "device already paired" -> tr("Device already paired")
        "too many co-signers" -> tr("Too many co-signers")
        else -> say(reason).replaceFirstChar { it.uppercase() }.let(::say)
    }
}

/** The most changes, and the most uses, an unlocked device lists for a locked one. */
const val MAX_NEWS_CHANGES = 30
const val MAX_NEWS_USED = 20

/** What an entry's note says: a file's label and name, an item's title, else the site and username. Never a password. */
private fun newsNote(e: Entry, kind: String, at: ULong): UnsyncedNote {
    e.file?.let { return UnsyncedNote(it.label, it.name, kind, at) }
    e.item?.let { return UnsyncedNote(itemTitle(it), "", kind, at) }
    val site = e.passkey?.rpId ?: e.host
    return UnsyncedNote(siteKey(site) ?: site, e.passkey?.userName ?: e.username, kind, at)
}

/**
 * What [changedSince] and the pending saves count, as notes for the locked
 * device's home, and the logins used on the other devices since [seen]
 * (SPEC.md 6.26). Changes first, each part newest first. The device's own
 * saves ([mine]) are in neither.
 */
fun newsNotesFor(c: VaultContents, seen: Long, mine: Set<String>): List<UnsyncedNote> =
    newsNotesFor(c, RelayAsk(ByteArray(0), seen, emptyList()), mine)

/** The same for a device that said what it had ([RelayAsk.have]): what it lacks, whenever it was made. [mine]: all of its own saves. */
fun newsNotesFor(c: VaultContents, ask: RelayAsk, mine: Set<String> = ask.mine.toSet()): List<UnsyncedNote> {
    val at = ask.seen.coerceAtLeast(0).toULong()
    fun live(e: Entry) = !e.deleted && e.retiredAt == 0uL
    val changed = c.entries.filter { ask.isNew(it, mine) }
    val changes = (changed.map { e ->
        // Made before `seen` and changed since: an edit, whatever it is.
        val kind = if (e.createdAt <= at) "edit" else if (e.file != null) "file" else if (e.passkey != null) "passkey" else "add"
        newsNote(e, kind, e.updatedAt)
    } + c.pending.filter { ask.isNew(it, mine) }.map {
        // A save waiting for review there: a member's edit, a locked device's change to a login.
        UnsyncedNote(siteKey(it.host) ?: it.host, it.username, "review", it.savedAt)
    }).sortedByDescending { it.at }
    // Used, not changed: a change is listed once, as the change.
    val skip = changed.map { it.id }.toSet() + mine
    return changes.take(MAX_NEWS_CHANGES) + newsUsed(c, at.toLong(), skip).take(MAX_NEWS_USED)
}

/**
 * The live logins used since [since], newest first, each with the device that used it last
 * ([UnsyncedNote.by], its name; empty when no device's history has it). [skip]: entry ids left
 * out. [notBy]: a device whose own uses are left out.
 */
fun newsUsed(c: VaultContents, since: Long, skip: Set<String>, notBy: UByte? = null): List<UnsyncedNote> {
    val at = since.coerceAtLeast(0).toULong()
    val byId = c.entries.filter { !it.deleted && it.retiredAt == 0uL }.associateBy { it.id }
    val who = lastUsers(c)
    val names = c.devices.associate { it.id to it.name }
    return c.lastUsed.filter { it.usedAt > at && it.id !in skip }.sortedByDescending { it.usedAt }.mapNotNull { u ->
        val e = byId[u.id] ?: return@mapNotNull null
        val device = who[u.id]
        if (notBy != null && device == notBy) return@mapNotNull null
        newsNote(e, "used", u.usedAt).copy(by = device?.let { names[it] } ?: "")
    }
}

/**
 * Which device used each entry last, from every device's use history (SPEC.md 6.28:
 * `{"u":{"<entry id>":[<last use>,...]}}`). A device counts one use an hour per entry, so two
 * devices using the same login within the hour can name the earlier one.
 */
fun lastUsers(c: VaultContents): Map<String, UByte> {
    val last = HashMap<String, Pair<UByte, Long>>()
    for (r in c.usage) {
        val u = try { Json.parseObject(r.notes)["u"] as? Map<*, *> } catch (e: Exception) { null } ?: continue
        for ((id, a) in u) {
            val t = ((a as? List<*>)?.firstOrNull() as? Number)?.toLong() ?: continue
            if (id is String && t > (last[id]?.second ?: 0)) last[id] = r.device to t
        }
    }
    return last.mapValues { it.value.first }
}

/**
 * "1 change from your other devices", "2 changes from your other devices"
 * (SPEC.md 6.26); below 0 ([Vaults.newsShown]): nothing changed there,
 * only logins used.
 */
fun newsLabel(count: Int): String = when {
    count < 0 -> USED_LABEL
    else -> trn(count, "{0} changes from your other devices")
}

/**
 * What is kept in the clear beside an inbox item (APP-PROTOCOL.md "Two
 * locked devices"): a file save's blob id, and whether the item is a copy
 * carried for another device. JSON `{"blob":"<id>","carried":true}`.
 */
data class InboxMeta(val blob: String, val carried: Boolean, val member: String = "", val id: String = "") {
    fun toBytes(): ByteArray = Json.write(mapOf("blob" to blob, "carried" to carried) +
        (if (member.isEmpty()) emptyMap() else mapOf("member" to member)) +
        (if (id.isEmpty()) emptyMap() else mapOf("id" to id))).toByteArray(Charsets.UTF_8)

    companion object {
        fun from(bytes: ByteArray): InboxMeta? = try {
            val o = Json.parseObject(String(bytes, Charsets.UTF_8))
            InboxMeta((o["blob"] as? String)?.takeIf { isFileBlobId(it) } ?: "", o["carried"] == true,
                (o["member"] as? String)?.takeIf { isMemberId(it) } ?: "", (o["id"] as? String)?.takeIf { isAcceptedId(it) } ?: "")
        } catch (_: Exception) { null }
    }
}

/** An entry id a locked save will have (`acceptedSaveId`): 32 lowercase hex characters. */
fun isAcceptedId(s: String): Boolean = s.length == 32 && s.all { it in '0'..'9' || it in 'a'..'f' }

/** A member id as it may be kept beside an inbox item: 1 to 128 characters, nothing that could make a path. */
fun isMemberId(s: String): Boolean = s.length in 1..128 && s.all { it.isLetterOrDigit() || it == '-' || it == '_' }
