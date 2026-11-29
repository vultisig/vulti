// The emergency key (APP-PROTOCOL.md "The emergency key"): the parts that
// need no network. Exporting, and Add device with the key, are runs of
// [Engine] ("exportEmergencyKey", "addDeviceWithKey").

package com.vulti.engine

import uniffi.vulti_ffi.*

/** The emergency share's id (`emergencyDeviceId()`). */
internal const val EMERGENCY_ID = 4

/** Who gets a share when the key is exported: the three devices and the key. */
internal val EXPORT_IDS = listOf(1, 2, 3, EMERGENCY_ID)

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
