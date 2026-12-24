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
class WrongPassphraseException : ProtocolException(shown("Wrong passphrase"))

/** "This picture doesn't open a vault": the chosen image holds no key (or is not an image). */
class NoKeyInPictureException : ProtocolException(shown("This picture doesn't open a vault"))

/** "This picture can't hold the key. Try another, or pick one below" ([Emergency.hide]). */
class PictureCantHoldException : ProtocolException(Emergency.PICTURE_CANT_HOLD)

/** "This key no longer opens the vault": replaced by a later export or Add device, or another vault's. */
class StaleKeyException : ProtocolException(shown("This key no longer opens the vault"))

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

    /**
     * What the decoy vault sends where a real export sends a share sealed
     * under the picture key: random bytes of the same length.
     */
    internal fun decoySealed(): ByteArray = emergencyDecoySealed()

    /** The gallery of pictures to hide a key in (APP-UI.md): fixed, the same on every device. */
    val galleryCount: Int get() = emergencyGalleryCount().toInt()

    /** Gallery picture [index] as RGBA at [width] x [height]. */
    fun galleryPicture(index: Int, width: Int, height: Int): ByteArray =
        emergencyGalleryPicture(index.toUInt(), width.toUInt(), height.toUInt())

    /** Gallery picture [index]'s style, for its label. */
    fun galleryStyle(index: Int): String = emergencyGalleryStyle(index.toUInt())

    /** The picture can't hold the key through a print (too dark, or fine repeating lines). */
    val PICTURE_CANT_HOLD = shown("This picture can't hold the key. Try another, or pick one below")

    /**
     * [key] hidden in [rgba] ([width] x [height]), checked against prints and
     * screenshots: seconds, so never on the main thread.
     * [PictureCantHoldException] when no strength survives a print.
     */
    fun hide(key: HiddenPicture, rgba: ByteArray, width: Int, height: Int): MarkedPicture = try {
        key.hide(rgba, width.toUInt(), height.toUInt())
    } catch (e: VultiException.Other) {
        throw PictureCantHoldException()
    }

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
        return openWith(vaults, at, own, emergency)
    }

    /** [recover] with the key's share in hand: [own] (the slot's) and [emergency] open the vault here. */
    internal fun openWith(vaults: Vaults, at: Located, own: KeyShare, emergency: KeyShare): Outcome.Recovered {
        val slot = at.slot
        val state = slot.state ?: throw ProtocolException("no vault")
        val vault = Vault.fromBytes(state.vault)
        val challenge = vault.unlockChallenge()
        val unlocked = vault.unlock(own.publicShares(), listOf(own.partialUnlock(challenge), emergency.partialUnlock(challenge)))
        val log = VaultLog.fromBytes(state.log)
        if (!at.isDecoy) vaults.importInbox(slot, log)
        val session = VaultSession(vault, log, unlocked, slot, vaults.blobs, at.decoy, of = vaults)
        session.ensureReady()
        return Outcome.Recovered(session, emergency)
    }
}

/**
 * A one-device vault made but not saved yet (APP-PROTOCOL.md "Setup on one
 * device"): it is saved ([OneDevice.commit]) only once the code and the key are
 * checked, since nothing else could open it. In memory only; [discard] if
 * the key screens end before that.
 */
class AloneSetup internal constructor(
    /** What the new name found here: empty. Closed by [discard], kept by the session after [OneDevice.commit]. */
    val at: Located,
    internal val share: KeyShare,
    /** The QR code's share (id 4). Secret; in memory only. */
    val qrKey: KeyShare,
    /** The picture key's share (id 5). Secret; in memory only. */
    val pictureKey: KeyShare,
    /** The picture key, which this device (and the code) keep share 5 sealed under. In memory only. */
    val picture: HiddenPicture,
    /** Share 5 sealed under [picture], for the code. */
    internal val sealedSpare: ByteArray,
    internal val vault: Vault,
    internal val decoy: Vault,
    internal val log: VaultLog,
    internal val unlocked: UnlockedVault,
    internal val roster: Map<Int, ByteArray>,
) {
    /** The vault's name (normalised), for the QR code's passphrase rule. */
    val vaultName: String get() = at.slot.name

    /** The QR code under [passphrase]: share 4, and share 5 sealed under the picture key. */
    fun qr(passphrase: String, name: String): String = sealEmergencyCode(qrKey, sealedSpare, passphrase, name)

    /**
     * The check of one key read back: 4 (the QR code) or 5 (the picture
     * key), or [NotThisVaultKeyException]. The caller destroys [key].
     */
    fun keyId(key: EmergencyKey): Int = try {
        val s = key.shareFor(share)
        val id = s.deviceId().toInt()
        s.destroy()
        id
    } catch (e: VultiException) { throw NotThisVaultKeyException() }

    /** Leaving before the code and the key are checked: nothing was saved, and nothing is. */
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
        val key = shares.getValue(1).vaultPublicKey()
        if (ids.any { !shares.getValue(it).vaultPublicKey().contentEquals(key) }) throw ProtocolException("vault key mismatch")
        // The picture key opens share 5, which this device and the code keep
        // sealed under it (SPEC.md 6.18).
        val hidden = hidePictureKey(shares.getValue(1), shares.getValue(SPARE_ID))
        val share = hidden.share
        val created = createVaultUnlocked(share)
        val decoy = created.unlocked.createDecoy(share)
        val log = VaultLog()
        val t = nowSeconds().toULong()
        log.add(created.unlocked.sealEntry(created.vault, decoyEntry(DecoyState(decoy.toBytes(), emptyList(), t, t))))
        return AloneSetup(at, share, shares.getValue(EMERGENCY_ID), shares.getValue(SPARE_ID), hidden.picture, hidden.sealed,
            created.vault, decoy, log, created.unlocked, mapOf(1 to myKey))
    }

    /** A new picture key, [spare] (share 5) sealed under it, and [share] keeping that. */
    internal class Hidden(val picture: HiddenPicture, val sealed: ByteArray, val share: KeyShare)

    internal fun hidePictureKey(share: KeyShare, spare: KeyShare): Hidden {
        val picture = HiddenPicture()
        val sealed = picture.seal(spare)
        return Hidden(picture, sealed, share.withSealedKey(sealed))
    }

    /**
     * Both keys checked: the vault and its decoy are saved (no flags: both
     * keys are known to be kept), it becomes the main vault if there is
     * none, and its session opens here. [AloneSetup.qrKey] stays the
     * caller's, as the share the vault is open with (Add device needs it).
     */
    /**
     * Make a new code and key: this device's share and [key] (the share of the key the
     * vault was opened with, 4 or 5) each deal, and 1, 4 and 5 get new
     * shares of the same vault key, here with no network. Nothing is saved.
     * [at] is the vault found again under the approval; kept by the result.
     */
    fun newKeys(at: Located, key: KeyShare): NewKeys {
        val state = at.slot.state ?: throw ProtocolException("no vault")
        val current = KeyShare.fromBytes(state.share)
        try {
            if (!current.isOneDevice()) throw ProtocolException("not a one-device vault")
            // The decoy vault: a picture key of the same kind, sealing nothing.
            // What reopens the vault after the commit: here the key it was opened with, which nothing changed.
            if (at.isDecoy) return NewKeys(at, null, null, null, HiddenPicture.decoy(), null, current.epoch() + 1u,
                KeyShare.fromBytes(key.toBytes()))
            val made = reshare(current, key)
            val hidden = hidePictureKey(made[0], made[2])
            // The new code's share reopens it: the vault stays open as it was, under the new keys.
            return NewKeys(at, hidden.share, made[1], made[2], hidden.picture, hidden.sealed, null, KeyShare.fromBytes(made[1].toBytes()))
        } finally { current.destroy() }
    }

    /**
     * Two shares of a one-device vault, both held here, deal to 1, 4 and 5:
     * this device's new share and a new code and key, all at a new epoch, with
     * the same vault key. In that order.
     */
    internal fun reshare(a: KeyShare, b: KeyShare): List<KeyShare> {
        val ids = listOf(a.deviceId().toInt(), b.deviceId().toInt()).sorted()
        val participants = ByteArray(ids.size) { ids[it].toByte() }
        val byId = mapOf(a.deviceId().toInt() to a, b.deviceId().toInt() to b)
        val sessions = ids.associateWith { ReshareSession(byId.getValue(it), participants) }
        val dealings = ids.map { sessions.getValue(it).dealing() }
        val old = a.publicShares()
        fun finalize(id: Int) = newKeysFinalize(id.toUByte(), old, participants, dealings,
            ids.associate { d -> d.toUByte() to sessions.getValue(d).shareFor(id.toUByte()) })
        val made = listOf(finalize(1), finalize(EMERGENCY_ID), finalize(SPARE_ID))
        val vaultKey = a.vaultPublicKey()
        if (made.any { !it.vaultPublicKey().contentEquals(vaultKey) }) {
            made.forEach { it.destroy() }
            throw ProtocolException("vault key mismatch")
        }
        return made
    }

    /** Both new keys checked: this device's new share replaces the old one, and the old code and key stop working. */
    /**
     * Both new keys checked: the new share saved, and the vault opened again
     * with the new code's share (APP-PROTOCOL.md "Ending unlocked"), as it was
     * before Make a new code and key locked it. Null when it does not open:
     * saved all the same, and left locked.
     */
    fun commitNewKeys(vaults: Vaults, k: NewKeys): Outcome.Recovered? {
        var opened: Outcome.Recovered? = null
        try {
            val s = k.share
            if (s != null) vaults.reshared(k.at, s.toBytes(), k.at.slot.state?.roster ?: throw ProtocolException("no vault"))
            val e = k.reopen
            if (e != null) opened = try {
                Emergency.openWith(vaults, k.at, KeyShare.fromBytes(k.at.slot.state!!.share), KeyShare.fromBytes(e.toBytes()))
            } catch (_: Exception) { null }
            return opened
        } finally { k.discard(keepSlots = opened != null) }
    }

    fun commit(vaults: Vaults, a: AloneSetup): VaultSession {
        val vaultBytes = a.vault.toBytes()
        // A restore from (+) of the vault this device has in its other home.
        if (vaults.inAnotherHome(vaultBytes)) throw ProtocolException(ALREADY_SET_UP)
        a.at.slot.save(VaultState(a.share.toBytes(), a.roster, vaultBytes, a.log.toBytes()))
        vaults.keepVault(vaultBytes, a.roster)
        a.at.decoy!!.save(VaultState(a.share.toBytes(), a.roster, a.decoy.toBytes(), VaultLog().toBytes()))
        a.pictureKey.destroy(); a.share.destroy()
        val session = VaultSession(a.vault, a.log, a.unlocked, a.at.slot, vaults.blobs, a.at.decoy, activity = vaults)
        session.ensureReady()
        return session
    }
}

/**
 * Make a new code and key (a one-device vault, SPEC.md 6.27): this device and the key
 * it was opened with made a new share and a new code and key, in memory only.
 * The new share is saved ([OneDevice.commitNewKeys]) only once both new
 * keys are checked; until then the old code and key still open the vault. In the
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
    /** The new picture key: share 5 sealed under it is kept with [share] and in the code. Decoy: one sealing nothing. */
    val picture: HiddenPicture,
    private val sealedSpare: ByteArray?,
    /** Decoy: the epoch its code and key show; null for the real vault. */
    private val decoyEpoch: UInt?,
    /** The key's share that opens the vault again after the commit. */
    internal val reopen: KeyShare? = null,
) {
    /** The vault's name, for the QR code's passphrase rule. */
    val vaultName: String get() = at.slot.name

    /** The new QR code (share 4, and share 5 sealed under [picture]) under [passphrase]. */
    fun qr(passphrase: String, name: String): String {
        val k = qrKey
        val sealed = sealedSpare
        return if (k != null && sealed != null) sealEmergencyCode(k, sealed, passphrase, name)
            else decoyEmergencyCode(decoyEpoch!!, passphrase, name)
    }

    /** [NotThisVaultKeyException] unless [key] is one of the new keys. The caller destroys [key]. */
    fun check(key: EmergencyKey) {
        val s = share
        if (s == null) {
            val shown = if (key.isHidden()) key.isKeyOf(picture) else key.epoch() == decoyEpoch
            if (!shown) throw NotThisVaultKeyException()
            return
        }
        try { key.shareFor(s).destroy() } catch (e: VultiException) { throw NotThisVaultKeyException() }
    }

    /** The key screens ended before the code and the key were checked: nothing is saved. */
    fun discard() = discard(keepSlots = false)

    /** [keepSlots]: the vault opened again after the commit, whose session holds them. */
    internal fun discard(keepSlots: Boolean) {
        qrKey?.destroy(); pictureKey?.destroy(); share?.destroy(); reopen?.destroy()
        if (!keepSlots) at.close()
    }
}

/**
 * Restore on a new device (SPEC.md 6.27, APP-PROTOCOL.md "A one-device
 * vault"): a one-device vault from a backup (format 2) and its code and key, on
 * a device with no vault. It is made as a one-device setup is ([AloneSetup],
 * saved by [OneDevice.commit]) with the backup's log, and a new share and
 * a new code and key; nothing is saved until those are checked, so until then the
 * old code and key and the backup can do it again anywhere.
 */
object RestoreOnNewDevice {
    /** The backup's preamble and head, as `openBackup` and [prepare] take them; the files follow in [input]. */
    fun head(input: java.io.InputStream): ByteArray {
        val pre = input.readExactly(backupPreambleLength().toInt()) ?: throw BackupException(BackupText.NOT_BACKUP)
        val length = backupHeaderLength(pre)
        val head = input.readExactly(length.toInt()) ?: throw BackupException(BackupText.NOT_BACKUP)
        return pre + head
    }

    /** Made, not saved: the vault as a one-device setup, and how many files the backup holds. */
    class Prepared(val setup: AloneSetup, val files: Int)

    /**
     * [head] from [head]; [a] and [b] the code and the key, in either order (the
     * caller destroys them). [at] is what the name found: it must be empty.
     * [myKey]: this device's identity key, the roster's only one (id 1).
     */
    fun prepare(head: ByteArray, a: EmergencyKey, b: EmergencyKey, at: Located, myKey: ByteArray): Prepared {
        if (!at.isEmpty || at.decoy == null) throw ProtocolException("already set up")
        val r = restoreUnlock(head, a, b)
        try {
            val opened = r.unlocked.openBackup(r.vault, head)
            val log = VaultLog()
            try { log.apply(r.vault, opened.log.deltaFor(log.summary())) } finally { opened.log.destroy() }
            val dealt = OneDevice.reshare(r.key, r.spare)
            val hidden = OneDevice.hidePictureKey(dealt[0], dealt[2])
            val made = listOf(hidden.share, dealt[1], dealt[2])
            // The decoy vault: the one the backup names, which starts empty here
            // (its log was the lost device's); a new one if it names none.
            val now = nowSeconds().toULong()
            val named = try { r.unlocked.reconcile(r.vault, log, now).decoy } catch (e: Exception) { null }
            val decoy = named?.let { d -> try { Vault.fromBytes(d.vault) } catch (e: Exception) { null } } ?: run {
                val v = r.unlocked.createDecoy(made[0])
                log.add(r.unlocked.sealEntry(r.vault, decoyEntry(DecoyState(v.toBytes(), emptyList(), now, now))))
                v
            }
            return Prepared(AloneSetup(at, made[0], made[1], made[2], hidden.picture, hidden.sealed, r.vault, decoy, log,
                r.unlocked, mapOf(1 to myKey)),
                opened.blobs.size)
        } finally { r.key.destroy(); r.spare.destroy() }
    }

    /** One line for a refused restore (APP-UI.md "Restore on a new device"). */
    fun describe(e: Throwable): String = when {
        e is VultiException.Other && e.reason.startsWith("this backup is from another vault") -> tr("This backup isn't from this vault")
        e is VultiException.Other -> say(e.reason).replaceFirstChar { it.uppercase() }
        e is VultiException.Malformed -> tr("This file is not a Vulti backup")
        e is BackupException -> tr("This file is not a Vulti backup")
        else -> tr("Could not restore")
    }
}

/** The check: "That isn't this vault's key" (a key replaced since, or another vault's). */
class NotThisVaultKeyException : ProtocolException(shown("That isn't this vault's key"))

/**
 * The check that ends the key screens of a two-device vault (APP-PROTOCOL.md
 * "Setup with two devices", "The check"): the saved key read back must open
 * the vault with this device's share. A pass clears the "key not checked"
 * flag. In memory only, and only while the key screens last: [close] when
 * they end (it closes the slots an export kept open for it).
 *
 * In the decoy vault (an export from it) the key holds a share of nothing,
 * so the check passes for a code of the epoch shown, or the picture key
 * shown, and nothing is written:
 * the same screens and answers.
 */
class KeyCheck internal constructor(
    private val slot: Slot,
    /** Decoy: the epoch of the key shown; null for the real vault. */
    private val decoyEpoch: UInt?,
    /** What to close with the check (an export's slots); null: they belong to the unlocked vault. */
    private val owned: Located?,
    /** Decoy: the picture key shown, which seals nothing. */
    private val decoyPicture: HiddenPicture? = null,
) {
    /** The vault's name (as `normalizeVaultName` returns it), for the key's passphrase rule. In memory only. */
    val vaultName: String get() = slot.name

    /** [NotThisVaultKeyException] when [key] does not open this vault. The caller destroys [key]. */
    fun check(key: EmergencyKey) {
        val expected = decoyEpoch
        if (expected != null) {
            val shown = if (key.isHidden()) decoyPicture?.let { key.isKeyOf(it) } == true else key.epoch() == expected
            if (!shown) throw NotThisVaultKeyException()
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
