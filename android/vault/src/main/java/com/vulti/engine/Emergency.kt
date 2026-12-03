// The emergency key (APP-PROTOCOL.md "The emergency key"): the parts that
// need no network. Exporting, and Add device with the key, are runs of
// [Engine] ("exportEmergencyKey", "addDeviceWithKey").

package com.vulti.engine

import uniffi.vulti_ffi.*

/** The emergency share's id (`emergencyDeviceId()`). */
internal const val EMERGENCY_ID = 4

/** A one-device vault's second key, the picture key (`spareKeyId()`, SPEC.md 6.27). */
internal const val SPARE_ID = 5

/** "Wrong passphrase": the key did not open with it (checked before any approval). */
class WrongPassphraseException : ProtocolException("Wrong passphrase")

/** "This picture doesn't open a vault": the chosen image holds no key (or is not an image). */
class NoKeyInPictureException : ProtocolException("This picture doesn't open a vault")

/** "This key no longer opens the vault": replaced by a later export or Add device, or another vault's. */
class StaleKeyException : ProtocolException("This key no longer opens the vault")

object Emergency {
    /** The QR text is an emergency key (`VULTIK1:`), not a device code. */
    fun isKey(text: String): Boolean = isEmergencyKey(text.trim())

    /** Shortest passphrase the key accepts. */
    val minPassphrase: Int get() = minPassphraseLength().toInt()

    /**
     * Opens the scanned key with [passphrase]; [WrongPassphraseException] if
     * that fails. Nothing on the device is touched.
     */
    fun open(text: String, passphrase: String): EmergencyKey = try {
        EmergencyKey.open(text.trim(), passphrase)
    } catch (e: VultiException.Other) {
        throw WrongPassphraseException()
    }

    /** The side of the picture as saved (`emergencyPictureSize()`). */
    val pictureSize: Int get() = emergencyPictureSize().toInt()

    /**
     * The key in a chosen picture, as opaque RGBA (the app decodes the
     * file); no passphrase. [NoKeyInPictureException] for any image that
     * holds none.
     */
    fun openPicture(rgba: ByteArray, width: Int, height: Int): EmergencyKey = try {
        EmergencyKey.fromPicture(rgba, width.toUInt(), height.toUInt())
    } catch (e: VultiException) {
        throw NoKeyInPictureException()
    }

    /**
     * "Recovering": this device's share and the key's, unlocked here alone.
     * [at] is what the vault name found (closed by the caller on failure, kept
     * open by the session otherwise). The vault has no link: changes stay
     * in this device's log until the next unlock with another device.
     */
    fun recover(vaults: Vaults, at: Located, key: EmergencyKey): Outcome.Recovered {
        val slot = at.slot
        val state = slot.state ?: throw ProtocolException("no vault")
        val own = KeyShare.fromBytes(state.share)
        val emergency = try { key.shareFor(own) } catch (e: VultiException.StaleShare) { throw StaleKeyException() }
        val vault = Vault.fromBytes(state.vault)
        val challenge = vault.unlockChallenge()
        val unlocked = vault.unlock(own.publicShares(), listOf(own.partialUnlock(challenge), emergency.partialUnlock(challenge)))
        val log = VaultLog.fromBytes(state.log)
        if (!at.isDecoy) vaults.importInbox(slot, log)
        val session = VaultSession(vault, log, unlocked, slot, vaults.blobs, at.decoy)
        session.ensureReady()
        return Outcome.Recovered(session, emergency)
    }
}

/**
 * A one-device vault made but not saved yet (APP-PROTOCOL.md "Setup on one
 * device"): it is saved ([OneDevice.commit]) only once both keys are
 * checked, since nothing else could open it. In memory only; [discard] if
 * the key screens end before that.
 */
class AloneSetup internal constructor(
    /** What the new name found here: empty. Closed by [discard], kept by the session after [OneDevice.commit]. */
    val at: Located,
    internal val share: KeyShare,
    /** The QR key's share (id 4). Secret; in memory only. */
    val qrKey: KeyShare,
    /** The picture key's share (id 5). Secret; in memory only. */
    val pictureKey: KeyShare,
    internal val vault: Vault,
    internal val decoy: Vault,
    internal val log: VaultLog,
    internal val unlocked: UnlockedVault,
    internal val roster: Map<Int, ByteArray>,
) {
    /** The vault's name (normalised), for the QR key's passphrase rule. */
    val vaultName: String get() = at.slot.name

    /**
     * The check of one key read back: 4 (the QR key) or 5 (the picture
     * key), or [NotThisVaultKeyException]. The caller destroys [key].
     */
    fun keyId(key: EmergencyKey): Int = try {
        val s = key.shareFor(share)
        val id = s.deviceId().toInt()
        s.destroy()
        id
    } catch (e: VultiException) { throw NotThisVaultKeyException() }

    /** Leaving before both keys are checked: nothing was saved, and nothing is. */
    fun discard() {
        qrKey.destroy(); pictureKey.destroy(); share.destroy()
        at.close()
    }
}

object OneDevice {
    /**
     * One-device setup: this device runs the sessions of 1, 4 and 5 itself
     * (no pairing, no network) and creates the vault, open here. [at] is
     * what the new name found: it must be empty. [myKey] is this device's
     * identity key, the roster's only one. Nothing is saved.
     */
    fun prepare(at: Located, myKey: ByteArray): AloneSetup {
        if (!at.isEmpty || at.decoy == null) throw ProtocolException("already set up")
        val setupId = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        val ids = listOf(1, EMERGENCY_ID, SPARE_ID)
        val sessions = ids.associateWith { SetupSession.oneDevice(it.toUByte(), setupId) }
        val dealings = ids.map { sessions.getValue(it).dealing() }
        val shares = ids.associateWith { me ->
            sessions.getValue(me).finalize(dealings, ids.associate { d -> d.toUByte() to sessions.getValue(d).shareFor(me.toUByte()) })
        }
        val share = shares.getValue(1)
        val key = share.vaultPublicKey()
        if (ids.any { !shares.getValue(it).vaultPublicKey().contentEquals(key) }) throw ProtocolException("vault key mismatch")
        val created = createVaultUnlocked(share)
        val decoy = created.unlocked.createDecoy(share)
        val log = VaultLog()
        val t = nowSeconds().toULong()
        log.add(created.unlocked.sealEntry(created.vault, decoyEntry(DecoyState(decoy.toBytes(), emptyList(), t, t))))
        return AloneSetup(at, share, shares.getValue(EMERGENCY_ID), shares.getValue(SPARE_ID), created.vault, decoy, log,
            created.unlocked, mapOf(1 to myKey))
    }

    /**
     * Both keys checked: the vault and its decoy are saved (no flags: both
     * keys are known to be kept), it becomes the main vault if there is
     * none, and its session opens here. [AloneSetup.qrKey] stays the
     * caller's, as the share the vault is open with (Add device needs it).
     */
    /**
     * Make new keys: this device's share and [key] (the share of the key the
     * vault was opened with, 4 or 5) each deal, and 1, 4 and 5 get new
     * shares of the same vault key, here with no network. Nothing is saved.
     * [at] is the vault found again under the approval; kept by the result.
     */
    fun newKeys(at: Located, key: KeyShare): NewKeys {
        val state = at.slot.state ?: throw ProtocolException("no vault")
        val current = KeyShare.fromBytes(state.share)
        try {
            if (!current.isOneDevice()) throw ProtocolException("not a one-device vault")
            if (at.isDecoy) return NewKeys(at, null, null, null, current.epoch() + 1u)
            val me = state.deviceId
            val k = key.deviceId().toInt()
            val ids = listOf(me, k).sorted()
            val participants = ByteArray(ids.size) { ids[it].toByte() }
            val sessions = mapOf(me to ReshareSession(current, participants), k to ReshareSession(key, participants))
            val dealings = ids.map { sessions.getValue(it).dealing() }
            val old = current.publicShares()
            fun finalize(id: Int) = newKeysFinalize(id.toUByte(), old, participants, dealings,
                ids.associate { d -> d.toUByte() to sessions.getValue(d).shareFor(id.toUByte()) })
            val made = listOf(finalize(me), finalize(EMERGENCY_ID), finalize(SPARE_ID))
            val vaultKey = current.vaultPublicKey()
            if (made.any { !it.vaultPublicKey().contentEquals(vaultKey) }) {
                made.forEach { it.destroy() }
                throw ProtocolException("vault key mismatch")
            }
            return NewKeys(at, made[0], made[1], made[2], null)
        } finally { current.destroy() }
    }

    /** Both new keys checked: this device's new share replaces the old one, and the old keys stop working. */
    fun commitNewKeys(vaults: Vaults, k: NewKeys) {
        try {
            val s = k.share
            if (s != null) vaults.reshared(k.at, s.toBytes(), k.at.slot.state?.roster ?: throw ProtocolException("no vault"))
        } finally { k.discard() }
    }

    fun commit(vaults: Vaults, a: AloneSetup): VaultSession {
        val vaultBytes = a.vault.toBytes()
        a.at.slot.save(VaultState(a.share.toBytes(), a.roster, vaultBytes, a.log.toBytes()))
        a.at.decoy!!.save(VaultState(a.share.toBytes(), a.roster, a.decoy.toBytes(), VaultLog().toBytes()))
        vaults.setMainIfNone(vaultBytes, a.roster)
        a.pictureKey.destroy(); a.share.destroy()
        val session = VaultSession(a.vault, a.log, a.unlocked, a.at.slot, vaults.blobs, a.at.decoy, activity = vaults)
        session.ensureReady()
        return session
    }
}

/**
 * Make new keys (a one-device vault, SPEC.md 6.27): this device and the key
 * it was opened with made a new share and two new keys, in memory only.
 * The new share is saved ([OneDevice.commitNewKeys]) only once both new
 * keys are checked; until then the old keys still open the vault. In the
 * decoy vault the keys are of the same look and hold a share of nothing
 * (at [decoyEpoch]), and nothing is saved. [discard] when the key screens
 * end otherwise.
 */
class NewKeys internal constructor(
    /** The vault's slots, found again under the approval. Closed by [discard] (and after the commit). */
    val at: Located,
    internal val share: KeyShare?,
    private val qrKey: KeyShare?,
    private val pictureKey: KeyShare?,
    /** Decoy: the epoch its keys show; null for the real vault. */
    private val decoyEpoch: UInt?,
) {
    /** The vault's name, for the QR key's passphrase rule. */
    val vaultName: String get() = at.slot.name

    /** The new QR key (share 4) under [passphrase]. */
    fun qr(passphrase: String, name: String): String =
        qrKey?.let { sealEmergencyKey(it, passphrase, name) } ?: decoyEmergencyKey(decoyEpoch!!, passphrase, name)

    /** The new picture key (share 5). */
    fun picture(): EmergencyPicture = pictureKey?.let { EmergencyPicture.fromShare(it) } ?: EmergencyPicture.decoy(decoyEpoch!!)

    /** [NotThisVaultKeyException] unless [key] is one of the new keys. The caller destroys [key]. */
    fun check(key: EmergencyKey) {
        val s = share
        if (s == null) {
            if (key.epoch() != decoyEpoch) throw NotThisVaultKeyException()
            return
        }
        try { key.shareFor(s).destroy() } catch (e: VultiException) { throw NotThisVaultKeyException() }
    }

    /** The key screens ended before both keys were checked: nothing is saved. */
    fun discard() {
        qrKey?.destroy(); pictureKey?.destroy(); share?.destroy()
        at.close()
    }
}

/** The check: "That isn't this vault's key" (a key replaced since, or another vault's). */
class NotThisVaultKeyException : ProtocolException("That isn't this vault's key")

/**
 * The check that ends the key screens of a two-device vault (APP-PROTOCOL.md
 * "Setup with two devices", "The check"): the saved key read back must open
 * the vault with this device's share. A pass clears the "key not checked"
 * flag. In memory only, and only while the key screens last: [close] when
 * they end (it closes the slots an export kept open for it).
 *
 * In the decoy vault (an export from it) the key holds a share of nothing,
 * so the check passes for a key of the epoch shown, and nothing is written:
 * the same screens and answers.
 */
class KeyCheck internal constructor(
    private val slot: Slot,
    /** Decoy: the epoch of the key shown; null for the real vault. */
    private val decoyEpoch: UInt?,
    /** What to close with the check (an export's slots); null: they belong to the unlocked vault. */
    private val owned: Located?,
) {
    /** The vault's name (as `normalizeVaultName` returns it), for the key's passphrase rule. In memory only. */
    val vaultName: String get() = slot.name

    /** [NotThisVaultKeyException] when [key] does not open this vault. The caller destroys [key]. */
    fun check(key: EmergencyKey) {
        val expected = decoyEpoch
        if (expected != null) {
            if (key.epoch() != expected) throw NotThisVaultKeyException()
            return
        }
        val state = slot.state ?: throw NotThisVaultKeyException()
        val own = KeyShare.fromBytes(state.share)
        try {
            key.shareFor(own).destroy()
        } catch (e: VultiException) {
            throw NotThisVaultKeyException()
        } finally { own.destroy() }
        if (state.keyUnchecked != null) slot.save(state.with(keyUnchecked = null))
    }

    /**
     * "Saved on my other device" (setup with two devices): the key was saved
     * and checked on the other device, so this one clears its flag as a pass does.
     */
    fun savedElsewhere() {
        if (decoyEpoch != null) return
        val state = slot.state ?: return
        if (state.keyUnchecked != null) slot.save(state.with(keyUnchecked = null))
    }

    fun close() { owned?.close() }

    companion object {
        /**
         * Setup with two devices: [slot] is the new vault's, held by its
         * unlocked session on either device (the guest's opened with the
         * key's share), so [owned] is null. Always the real vault: a setup
         * has no decoy.
         */
        fun forSetup(slot: Slot, owned: Located? = null): KeyCheck = KeyCheck(slot, null, owned)
    }
}
