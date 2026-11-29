// The emergency key (APP-PROTOCOL.md "The emergency key"): the parts that
// need no network. Exporting, and Add device with the key, are runs of
// [Engine] ("exportEmergencyKey", "addDeviceWithKey").

package com.vulti.engine

import uniffi.vulti_ffi.*

/** The emergency share's id (`emergencyDeviceId()`). */
internal const val EMERGENCY_ID = 4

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
         * unlocked session on the host ([owned] null), or by the check itself
         * on the guest, whose vault stays locked ([owned] its slots, closed
         * with the check). Always the real vault: a setup has no decoy.
         */
        fun forSetup(slot: Slot, owned: Located? = null): KeyCheck = KeyCheck(slot, null, owned)
    }
}
