// docs/APP-PROTOCOL.md v3 for a phone: setup as guest (device 2 or 3), and
// unlock in both roles (guest: scan another device's QR; host: show the QR).
// Also: Rename vault as guest of the Mac, and Add device in all three roles
// (host, the other device that still has the vault, or the new device).
// A successful unlock leaves BOTH devices unlocked and returns the open link.
// Every run works on what the name found on this device (Vaults.locate, right
// after the user's approval; the QR carries the name, a host's user typed it):
// the vault with that name, or for any other name its decoy vault, which runs
// through exactly the same code and messages.
// Plain Kotlin: no Android imports, so the same code runs in the app and in
// the desktop loopback test (android/engine-test).
//
// Threading: setup(), join() and host() block and must run on a worker
// thread. cancel() may be called from any thread (the UI).
package com.vulti.engine

import uniffi.vulti_ffi.*
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Where a phone is in setup after it scanned the Mac's QR. */
enum class Stage {
    /** Paired as the first phone; the Mac waits for the second phone to scan. */
    WAITING_FOR_OTHER_PHONE,
    /** All three devices are connected; keys are being generated. */
    CREATING_VAULT,
}

/** Progress callbacks, called on the engine's worker thread. */
interface EngineListener {
    fun onStage(stage: Stage) {}
    /** Guest: connecting to the device that showed the QR ("Finding <device>"). */
    fun onFinding(device: String) {}
    /** Guest: the host's challenge is this vault's ("Unlocking with <name>"). */
    fun onUnlocking(peerName: String) {}
    /**
     * Unlock, guest: the host is one of the vault's devices whose key
     * changed. Show "<name> will refresh its key" with Continue / Cancel,
     * then call [Engine.answerRefresh].
     */
    fun onRefreshAsk(name: String) {}
    /**
     * Guest: the scanned code was the Mac's Rename vault, not an unlock
     * ("Renaming vault", "New name: <name>"). The name is for the screen only:
     * never store or log it.
     */
    fun onRenaming(newName: String) {}
    /**
     * Guest: the scanned code was another device's Add device and this phone
     * has the vault ("Adding a device", "Now scan <host> with the new device").
     */
    fun onAdding(hostName: String) {}
    /** Guest: the scanned code was another device's Add co-signer ("Adding a co-signer", "Now answer on the co-signer"). */
    fun onAddingCosigner(hostName: String) {}
    /** Add the watch, host: a code for the vault's other device; not shown when a linked one helps. */
    fun onCosignerQr(qr: String) {}
    /** Add the watch, host: the question is on its way to the watch. */
    fun onWatchAsked() {}
    /** The new device in Add device: the host took it in ("Adding this phone"). */
    fun onAddingThisPhone() {}
    /**
     * Add device, host: show [qr]; [step] 1 is for the other device that has
     * the vault ("Scan with your other device"), 2 for the new device ("Now
     * scan with the new device").
     */
    fun onAddQr(step: Int, qr: String) {}
    /** Add device, host: both have scanned ("Adding the new device"). */
    fun onAddWorking() {}
    /**
     * Export emergency key, host: show [qr]; [step] 1 "Scan with your other
     * device", 2 "Now scan with your third device".
     */
    fun onEmergencyQr(step: Int, qr: String) {}
    /** Export emergency key, host: both have scanned ("Making the emergency key"). */
    fun onEmergencyWorking() {}
    /**
     * Rename vault, host: show [qr]; [step] 1 "Scan with your other device",
     * 2 "Now scan with your third device".
     */
    fun onRenameQr(step: Int, qr: String) {}
    /** Rename vault, host: every other device is ready ("Renaming vault"). */
    fun onRenameCommitting() {}
    /** Export emergency key, guest: the host's request checked out ("Making an emergency key"). */
    fun onMakingKey(hostName: String) {}
    /**
     * Setup, host: show [qr]; [step] 1 is the first guest ("Scan with your
     * other device", or with three "Scan with another device"), 2 the second
     * ("Now scan with the third device"). [devices]: 2 or 3.
     */
    fun onSetupQr(step: Int, devices: Int, qr: String) {}
    /** Setup, host: every guest has joined ("Creating vault"). */
    fun onSetupCreating() {}
    /** Host: show this QR (it carries the vault's name; a share QR carries none) until a guest connects. */
    fun onQr(qr: String) {}
    /** Host: a guest connected; waiting for its user. */
    fun onGuestConnected() {}
    /**
     * Share host: a phone that is not a member scanned the share QR. Show
     * "Share with <name>?" with Share and Don't, then call [Engine.answerShare].
     */
    fun onShareAsk(name: String) {}
    /**
     * Share guest: the package has arrived. Ask for biometrics / device
     * passcode ("Get shared logins?"); on success tell [QuickTier.approved],
     * then call [Engine.approveShare] (true; false = declined). Asked again
     * if the approval is no longer valid when the package is opened.
     */
    fun onShareApproval() {}
    /** Share guest: where it has got to (finding, the owner's answer, receiving), for the picture. */
    fun onShareProgress(progress: ShareProgress) {}
    /**
     * Share host: where the other phone has got to, for the same picture from
     * this side. [ShareProgress.owner] is the other phone's name; WAITING: it
     * confirms on that phone; RECEIVING: it locks each site, done of total.
     */
    fun onShareSending(progress: ShareProgress) {}
    /** Setup and Add device: who has joined so far, for the three-dot picture. */
    fun onJoin(progress: JoinProgress) {}
}

sealed class Outcome {
    /**
     * Setup, guest. [twoDevices]: a two-device vault. [emergency]: with two
     * devices, the key's share (id 4) the host sent with `done`, in memory for
     * the key screens until they end (destroy it then), with [check]; null
     * from a host that sends none (it alone has the key to save) and with three.
     * [vault]: with [emergency], the vault opened with it (lock it when not kept).
     */
    data class SetupDone(
        val deviceId: Int,
        val twoDevices: Boolean = false,
        val emergency: KeyShare? = null,
        val check: KeyCheck? = null,
        /** With [emergency]: the new vault, unlocked here by this device's share and the key's, with no link. */
        val vault: VaultSession? = null,
        /** With [emergency]: the picture key the host made, for the key screens; null from an older host. */
        val picture: HiddenPicture? = null,
        /** With [picture]: the connection to the host, kept open through the key screens ([PictureLink]); close it when they end. */
        val link: PictureLink? = null,
    ) : Outcome() {
        override fun toString() = "SetupDone($deviceId, twoDevices=$twoDevices, key=${emergency != null}, unlocked=${vault != null})"
    }
    /**
     * Setup, host ([Engine.hostSetup]): the new vault, unlocked here with no
     * link (this device made it). [emergency]: with two devices, the key's
     * share (id 4), in memory for the key screens until they end or the vault
     * locks (destroy it then); null with three. [check] goes with it.
     */
    /** Add vault with 1 device ([Engine.prepareAlone]): made, not saved until the code and the key are checked. */
    class AlonePrepared(val setup: AloneSetup) : Outcome() { override fun toString() = "AlonePrepared" }
    /** Make a new code and key (one-device vault): made, not saved until the new code and key are checked. */
    class NewKeysMade(val keys: NewKeys) : Outcome() { override fun toString() = "NewKeysMade" }
    /** Restore on a new device (one-device vault): made from the backup, not saved until the new code and key are checked. */
    class RestorePrepared(val restored: RestoreOnNewDevice.Prepared) : Outcome() { override fun toString() = "RestorePrepared" }
    class SetupHosted(
        val vault: VaultSession, val emergency: KeyShare?, val check: KeyCheck?,
        /** With [emergency]: the picture key (the devices keep the key's share sealed under it), in memory only. */
        val picture: HiddenPicture? = null,
        /** With [picture]: the connection to the guest, kept open through the key screens ([PictureLink]); close it when they end. */
        val link: PictureLink? = null,
    ) : Outcome() {
        override fun toString() = "SetupHosted(${if (emergency != null) 2 else 3} devices)"
    }
    /**
     * Both devices are unlocked. The link is not started: add listeners, then call link.start().
     * [behind]: null, or the other device's name when this unlock was made with this device's
     * previous key share (APP-PROTOCOL.md "Unlock"): that device (link.peerId) missed the last
     * key change and still holds the key from before it.
     */
    class Unlocked(val vault: VaultSession, val link: Link, val behind: String? = null) : Outcome() {
        override fun toString() = "Unlocked(linked to ${link.peerName}, ${vault.contents.entries.size} entries)"
    }
    /**
     * The open vault showed its unlock code again ([Engine.hostLink]): the
     * other device opened and this one, still unlocked, has a new link with
     * it. Not started: add listeners, then call link.start(). [behind]: as
     * [Unlocked.behind].
     */
    class Linked(val link: Link, val behind: String? = null) : Outcome() {
        override fun toString() = "Linked(to ${link.peerName})"
    }
    /**
     * The Mac renamed the vault and this phone followed ("Renamed", "Unlock
     * with <new name> from now on"). The phone stays locked. Not a data class:
     * its text, which is logged, must not hold the name.
     */
    class Renamed(val newName: String) : Outcome() {
        /** The vault under its new name, opened here at the run's end (APP-PROTOCOL.md "Ending unlocked"). Null: left locked. */
        var vault: VaultSession? = null
        override fun toString() = "Renamed(unlocked=${vault != null})"
    }
    /**
     * Add device, on the other device that has the vault: the new device took
     * the lost one's place ("Device added", "Your lost device can no longer
     * unlock the vault"). [vault]: opened here with the host's partial (no
     * link); null from an older host, which leaves it locked.
     */
    class Added : Outcome() {
        var vault: VaultSession? = null
        override fun toString() = "Added(unlocked=${vault != null})"
    }
    /** Add co-signer, on the vault's other device: [name] is a co-signer now. Nothing locked: no key changed. */
    class CosignerAdded(val name: String) : Outcome() { override fun toString() = "CosignerAdded" }
    /** Unlock, opened with the watch ([CosignPhone.unlock]): no link. */
    class UnlockedWithWatch(val vault: VaultSession) : Outcome() { override fun toString() = "UnlockedWithWatch" }
    /** Add the watch, on the phone that added it. */
    class WatchAdded(val entry: CosignerEntry) : Outcome() { override fun toString() = "WatchAdded" }
    /** Add device, on the host: the new device took id [deviceId]. [vault]: opened here at the end (null: left locked). */
    data class AddedDevice(val deviceId: Int) : Outcome() {
        var vault: VaultSession? = null
        /**
         * A one-device vault (SPEC.md 6.27): the new emergency key's share
         * (id 4), in memory for the key screens until they end, and the check
         * that ends them (it keeps the slots open until closed). Null otherwise.
         */
        var key: KeyShare? = null
        var check: KeyCheck? = null
    }
    /**
     * Add device, on the new device: it holds the vault now, as [deviceId]
     * ("Phone added", "Unlock with one of your devices to bring your passwords over").
     */
    data class AddedHere(val deviceId: Int) : Outcome() {
        /** Opened here with the host's partial, with the records it sent (no link); null: left locked. */
        var vault: VaultSession? = null
        /** A one-device vault: the new key from the host, shown here too, and its check; as [AddedDevice]'s. */
        var key: KeyShare? = null
        var check: KeyCheck? = null
    }
    /**
     * Export emergency key, host: the key to show as a QR. The host is left
     * locked (its key share changed). Not a data class: the text is secret.
     * [unconfirmed]: null, or on the host the name of a device that did not
     * say it saved its new key share (two: "<a> and <b>", [unconfirmedSeveral]).
     * The key is the vault's all the same: shown as usual, with
     * [unconfirmedLine] ([notConfirmed]) under it.
     */
    class EmergencyKeyMade(val qr: String, val check: KeyCheck? = null, val unconfirmed: String? = null,
                           val unconfirmedSeveral: Boolean = false) : Outcome() {
        /** The line the key screen adds for [unconfirmed]; null: every device confirmed. */
        val unconfirmedLine: String? get() = unconfirmed?.let { notConfirmed(it, picture = false, several = unconfirmedSeveral) }
        /** The vault, opened here at the run's end (APP-PROTOCOL.md "Ending unlocked"); Done goes to it. Null: left locked. */
        var vault: VaultSession? = null
        override fun toString() = "EmergencyKeyMade(unlocked=${vault != null})"
    }
    /**
     * Export emergency key as a picture: the hidden picture key, which the
     * user hides in a picture of their choosing next (`picture.hide`; Choose
     * another picture hides the same key again). On the host, and on every
     * guest of a host that hands it over (`done` with `picture_key`). The
     * host is left as for [EmergencyKeyMade]. [link]: the run's connections,
     * kept open through the key screens ("The picture on every device");
     * close it when they end. On a guest of a two-device vault [check] is
     * the check its run ends with if the picture is made there.
     * [unconfirmed], [unconfirmedSeveral]: as [EmergencyKeyMade.unconfirmed].
     */
    class EmergencyPictureMade(val picture: HiddenPicture, val check: KeyCheck? = null, val link: PictureLink? = null,
                               val unconfirmed: String? = null, val unconfirmedSeveral: Boolean = false) : Outcome() {
        /** As [EmergencyKeyMade.unconfirmedLine], for a picture key. */
        val unconfirmedLine: String? get() = unconfirmed?.let { notConfirmed(it, picture = true, several = unconfirmedSeveral) }
        /** As [EmergencyKeyMade.vault]. */
        var vault: VaultSession? = null
        override fun toString() = "EmergencyPictureMade(host=${link?.isHost ?: true}, unlocked=${vault != null})"
    }
    /*
     * In a two-device vault (SPEC.md 6.21) both carry [check]: the key screens
     * end with Check key, and the caller closes the check when they end. Null
     * with three devices.
     */
    /**
     * Export emergency key, guest, from a host that did not hand over the key
     * ("Emergency key made"); otherwise the guest gets [EmergencyKeyMade],
     * with no check, or [EmergencyPictureMade]. The phone stays locked.
     */
    object EmergencyMade : Outcome() { override fun toString() = "EmergencyMade" }
    /**
     * Opened with the emergency key on this device alone, no link
     * ([recover]). [emergency] is the emergency share, kept in memory
     * for Add device until the vault locks.
     */
    class Recovered(val vault: VaultSession, val emergency: KeyShare) : Outcome() { override fun toString() = "Recovered" }
    /** Share host: the package went to the phone ("Shared with <name>"). */
    class SharedWith(val name: String) : Outcome() { override fun toString() = "SharedWith" }
    /**
     * Share guest: this phone holds the owner's shared logins ("Shared by
     * <from>"); [updated]: it was a member already ("Updated").
     */
    class SharedBy(val from: String, val updated: Boolean) : Outcome() { override fun toString() = "SharedBy(updated=$updated)" }
    /** Share guest: the owner chose Don't ("Not shared"). */
    object NotShared : Outcome() { override fun toString() = "NotShared" }
    /** Share guest: the owner removed this phone, which has left ("No longer shared"). */
    object NoLongerShared : Outcome() { override fun toString() = "NoLongerShared" }
    object Denied : Outcome() { override fun toString() = "Denied" }
    object Cancelled : Outcome() { override fun toString() = "Cancelled" }
    /** [reason]: English, as the devices tell it each other; [reasonText] is the line to show. */
    data class Failed(val reason: String) : Outcome()
}

class EngineConfig(
    /** How long to wait for the host's reply to `hello`, and for a guest's `hello`. */
    val helloTimeoutMs: Int = 15_000,
    /** Member: this device's clock (Unix seconds) for the 2FA codes that came with a grant; a test sets it wrong. */
    val codesClock: () -> Long = ::nowSeconds,
    /** Guest: how long, at least, a host on the local network that could not be reached is tried again. */
    val reachAgainMs: Long = 5_000,
    val pingMs: Long = 20_000,
    val deadMs: Long = 50_000,
    /** Share host: how long to wait for `share_done` after the package (the guest asks for its approval meanwhile). */
    val shareDoneTimeoutMs: Long = 120_000,
    /**
     * A key change past its commit (Export emergency key, Add device), where Cancel no longer
     * ends the run: how long the host waits for the guests' `saved`, as long as any answer
     * that needs no user is given (the `hello`). A guest waits twice this for the host's
     * `done`. A connection that is open but silent then counts as one that closed.
     */
    val savedTimeoutMs: Long = 15_000,
    /** Share guest: how long to keep looking for the device showing the share code. */
    val shareFindMs: Long = 30_000,
    /** Host: interface to listen on; null = all (the app). Tests use loopback. */
    val bindAddress: InetAddress? = null,
    /**
     * Automatic sync, two unlocked devices of one vault: the one with the
     * higher id waits this long for the lower one to connect before it
     * connects itself.
     */
    val autoYieldMs: Long = 3_000,
    /**
     * Automatic sync: a guest whose host closed before sending its offer
     * (busy with a QR session) tries that host again after this long, for
     * as long as the host stays visible.
     */
    val autoRetryMs: Long = 5_000,
    /**
     * Use tailcat when the library is there (APP-PROTOCOL.md "Over tailcat"):
     * listen inside the tunnel while hosting, put this device's address in
     * pair and reshare codes and in messages, and dial other devices first.
     * Off: the local network only, as without the library.
     */
    val tailcat: Boolean = true,
    /** The local network goes first in automatic sync: a tailcat address is dialed this long after it starts browsing. Short: the device that just opened may be the one a code's piece waits for. */
    val tailcatHeadStartMs: Long = 1_000,
    /**
     * A guest that scanned a code dials tailcat and searches the local network at once; the `hello` over
     * tailcat waits until this long after the start (less if the local search ends), so that the local
     * network wins when both are there.
     */
    val tailcatHelloHoldMs: Long = 1_000,
    /**
     * The tailcat dial for a scanned code is given this long (other dials [Tailcat.DIAL_TIMEOUT_MS]): someone
     * is waiting on it, and on a slow network (a round trip of a second to the relay) a dial takes 5 to 10 s.
     */
    val tailcatQrDialMs: Long = 25_000,
    /** Automatic sync: how often a device with no link or session is dialed again over tailcat. */
    val autoDialMs: Long = 60_000,
    /** The same for a member while an ask of its own waits (SPEC.md 6.30, 6.33): the owner may have just unlocked. */
    val askDialMs: Long = 10_000,
    /**
     * While an ask of its own waits, a member checks that an owner device it has a session with is still there
     * after this long with nothing from it, not at [deadMs]: the app may have been closed without a word.
     */
    val askCheckMs: Long = 10_000,
    /** A session that has not answered that check for this long is given up, and the device dialed again. */
    val askAnswerMs: Long = 6_000,
)

/**
 * A scanned QR: the offer part, the vault it is for, and whether it starts a
 * setup or an unlock; [tailcat] the host's tailcat address from a `pair` or
 * `reshare` code (empty when it has none). Never logged or shown.
 */
class Scanned(val qr: String, val vaultName: String, val purpose: SessionPurpose, val tailcat: String = "")

/** The offer in [qr]; anything else is "not a Vulti code". */
private fun offerOf(qr: String) = try { readOffer(qr) } catch (e: VultiException) { throw ProtocolException("not a Vulti code") }

/**
 * Split a scanned code (`splitQr`) and read its purpose, before asking the
 * user anything. A share QR carries no vault name: when `splitQr` fails the
 * whole text is read as an offer, and only purpose `share` is taken that way
 * (its [Scanned.vaultName] is empty).
 */
fun readScan(text: String): Scanned {
    val parts = try { splitQr(text) } catch (e: VultiException) { null }
    if (parts == null) {
        val offer = offerOf(text.trim())
        if (offer.purpose != SessionPurpose.SHARE) throw ProtocolException("not a Vulti code")
        return Scanned(text.trim(), "", SessionPurpose.SHARE)
    }
    return try {
        val purpose = readOffer(parts.qr).purpose
        // A share code with the owner's tailcat address (the name in it is a fixed word, not a vault's).
        if (purpose == SessionPurpose.SHARE) return Scanned(parts.qr, "", SessionPurpose.SHARE, Tailcat.parse(parts.tailcat) ?: "")
        if (purpose == SessionPurpose.SYNC) throw ProtocolException("not a Vulti code") // automatic sync has no QR
        // Every code carries the host's address when it has one.
        val tc = Tailcat.parse(parts.tailcat) ?: ""
        Scanned(parts.qr, normalizeVaultName(parts.vaultName), purpose, tc)
    } catch (e: VultiException) {
        throw ProtocolException("not a Vulti code")
    }
}

/** Which run the engine's setup state follows: setup, or Add device as the new phone or as the phone that has the vault. */
private enum class Role { SETUP, NEW_PHONE, SURVIVOR }
/** Saves a member sends in one `share_hello`. */
const val MAX_SHARE_SAVES = 256
/** The largest save an owner takes in (bytes of `Vault.sealEntry`). */
const val MAX_SHARE_SAVE = 65_536
/** A setup host's failure line when a guest does not know two-device setup (any device can be that guest). */
/** [Outcome.Failed]'s reason for a device that is not one this device may reach. */
const val UNKNOWN_DEVICE = "unknown device"

val UPDATE_OTHER_DEVICE = shown("Update Vulti on the other device")

private class CancelledException : ProtocolException("cancelled")
internal class DeniedException : ProtocolException("denied")

/**
 * The two devices' shares are from different key changes (core EpochMismatch): one of them missed an
 * Export emergency key or Add device the other took part in. [peer]: the other device's name.
 */
class OutOfStepException(val peer: String) : ProtocolException(outOfStep(peer))

/** Step 5 of an unlock: the vault unlocked from both partials; shares of two key changes say which device this is with. */
private fun combine(vault: Vault, share: KeyShare, mine: ByteArray, theirs: ByteArray, peer: String): UnlockedVault =
    try { vault.unlock(share.publicShares(), listOf(mine, theirs)) } catch (e: VultiException.StaleShare) { throw OutOfStepException(peer) }

/** A slot's previous key share ([PrevShare]), if it holds one that reads. */
private fun prevShare(state: VaultState): KeyShare? =
    state.prev?.let { p -> try { KeyShare.fromBytes(p.share) } catch (e: Exception) { null } }

/** An unlock's host side, combined: the vault, this device's partial to send, and whether it is the previous share's. */
private class HostOpened(val unlocked: UnlockedVault, val mine: ByteArray, val usedPrev: Boolean)

/**
 * The host of an unlock, with the guest's partial [theirs]: its current share
 * first; if the guest's is from another key change and this device still holds
 * its previous share, that one. Only when neither fits are the two out of step.
 * Verifies the guest's partial before this device's leaves it.
 */
private fun hostCombine(vault: Vault, state: VaultState, challenge: ByteArray, theirs: ByteArray, peer: String): HostOpened {
    val share = KeyShare.fromBytes(state.share)
    val mine = share.partialUnlock(challenge)
    try {
        return HostOpened(vault.unlock(share.publicShares(), listOf(mine, theirs)), mine, false)
    } catch (e: VultiException.StaleShare) {
        val prev = prevShare(state) ?: throw OutOfStepException(peer)
        val old = prev.partialUnlock(challenge)
        return HostOpened(combine(vault, prev, old, theirs, peer), old, true)
    }
}

/**
 * For the tests of what follows a new device's `saved` (Add device): called
 * with the home's files once `saved` was sent. It may throw, as a
 * connection lost there does; true: the host's `done` is taken as one with
 * no partial (an older host's), so nothing is opened here. Null outside
 * tests.
 */
internal object JoinSeam {
    @Volatile var saved: ((Vaults) -> Boolean)? = null
    /** Called just before `saved` is sent; it may throw, as a connection lost there does. */
    @Volatile var saving: ((Vaults) -> Unit)? = null
    /** Called just before the desktop's setup host tells the first device `done`; it may throw, as a connection lost there does. */
    @Volatile var telling: (() -> Unit)? = null
    /** Called just before a new device writes its slot. */
    @Volatile var writing: ((Vaults) -> Unit)? = null
}

class Engine(
    private val identity: IdentityKeyProvider,
    private val vaults: Vaults,
    private val finder: HubFinder,
    private val advertiser: Advertiser,
    /** This device's user-visible name, sent as `name`. */
    private val myName: String,
    private val listener: EngineListener,
    private val config: EngineConfig = EngineConfig(),
    /** The quick tier: a share guest opens its package and builds its quick store under the scan's approval. */
    private val quick: QuickTier? = null,
    /** The public half (X9.63) of the device key [quick] uses: what a share package is sealed to. */
    private val deviceKey: (() -> ByteArray)? = null,
) {
    private object Cancel
    private class Accepted(val conn: FrameConnection, val session: SecureSession)
    private class HostFailed(val reason: String)
    /** Add device, host: an inner message from a guest, or its end. */
    private class GuestMsg(val guest: Any, val m: JsonObject)
    private class GuestFailed(val guest: Any, val error: Throwable)
    /** Add device, host: the code a guest may answer now. */
    private class Offered(val initiator: SessionInitiator, val sid: String, val allowed: List<ByteArray>?) {
        var taken = false
    }
    private class ShareAnswer(val share: Boolean)
    private class ShareApproved(val ok: Boolean)

    @Volatile private var run: Run? = null

    /** This device on tailcat, or null (off in [config], or no library). */
    private val tc: TailcatNode? get() = if (config.tailcat) vaults.tailcat() else null

    /** This device's tailcat address as a `tc` field, or nothing. */
    private fun tcField(): Map<String, Any?> = tc?.address()?.let { mapOf("tc" to it) } ?: emptyMap()

    /** `epoch` of an `unlock_request`: the epoch of this device's current key share. */
    private fun epochOf(state: VaultState): Long = KeyShare.fromBytes(state.share).epoch().toLong()

    /** Abort whatever is running; the other side gets an `error`. */
    fun cancel() { run?.cancel() }

    /**
     * Guest of the Mac: [qr] is the offer part of a scanned `pair` code, [at]
     * what its name found here, which must be nothing: the device may hold
     * neither a vault nor a decoy vault. The slots are derived before the
     * setup starts because the Mac may wait a long time for the second phone.
     */
    fun setup(qr: String, at: Located, tailcat: String = ""): Outcome = exec(at) { it.setup(qr, at, tailcat) }

    /** Guest: scanned another device's unlock QR; [at] is what the name in it found here. */
    fun join(qr: String, at: Located, tailcat: String = ""): Outcome = exec(at) { it.join(qr, at, tailcat) }

    /** Guest: answer a scanned code with what the vault name in it found here. */
    fun answer(scan: Scanned, at: Located): Outcome = when (scan.purpose) {
        SessionPurpose.PAIR -> setup(scan.qr, at, scan.tailcat)
        SessionPurpose.UNLOCK -> join(scan.qr, at, scan.tailcat)
        SessionPurpose.RESHARE -> addAsNewPhone(scan.qr, at, scan.tailcat)
        // A share code names no vault and goes to joinShare, never here.
        SessionPurpose.SHARE -> { at.close(); Outcome.Failed("wrong code type") }
        // Automatic sync never comes as a QR (readScan refuses it).
        SessionPurpose.SYNC -> { at.close(); Outcome.Failed("wrong code type") }
        // Becoming a co-signer by a scan (SPEC.md 6.35): not on Android yet.
        SessionPurpose.COSIGN -> { at.close(); Outcome.Failed("wrong code type") }
    }

    /**
     * The new device in Add device: [qr] is the offer part of the host's
     * second code (purpose reshare), [at] what its name found here: nothing,
     * as for setup, or this very vault (a device a key change left behind
     * takes a new share and keeps its data). Any other vault is refused.
     */
    private fun addAsNewPhone(qr: String, at: Located, tailcat: String = ""): Outcome = exec(at) { it.addAsNewPhone(qr, at, tailcat) }

    /**
     * Add device, host: [at] is the vault, found again under its name after
     * the user's approval (the caller has locked it). Shows two codes via
     * onAddQr; the new device takes the lost device's id.
     */
    fun addDevice(at: Located): Outcome = exec(at) { it.hostAddDevice(at, null) }

    /**
     * Add device with the emergency key ("Add device with the emergency
     * key"): [emergency] is the emergency share this vault was opened with;
     * no other device scans first. [at] as for [addDevice].
     */
    fun addDeviceWithKey(at: Located, emergency: KeyShare): Outcome = exec(at) { it.hostAddDevice(at, emergency) }

    /**
     * Export emergency key, host: [at] as for [addDevice]; both other devices
     * scan in turn. [passphrase] must pass the rules of `sealEmergencyKey`
     * (checked by the caller first).
     */
    fun exportEmergencyKey(at: Located, passphrase: String?): Outcome = exec(at) { it.hostEmergency(at, passphrase) }

    /**
     * Rename vault, host: [at] as for [addDevice]; every other device of the
     * vault scans in turn, then all of them move the vault to [newName]
     * (normalised). Outcome.Renamed; this device stays locked.
     */
    fun renameVault(at: Located, newName: String): Outcome = exec(at) { it.hostRename(at, newName) }

    /**
     * Rename vault, one-device vault (SPEC.md 6.27, "Rename needs only this
     * device"): no QR, no other device; the vault moves to [newName]'s slot
     * here. Nothing is written in the decoy vault. Outcome.Renamed.
     */
    fun renameAlone(at: Located, newName: String): Outcome = exec(at) { it.renameAlone(at, newName) }

    /** Host: show a QR (via onQr) and wait for a guest. */
    fun host(at: Located): Outcome = exec(at) { it.host(at) }

    /** Continue / Cancel on "<name> will refresh its key". */
    fun answerRefresh(refresh: Boolean) = answerShare(refresh)

    /**
     * Add vault, host ("Setup", "Setup with two devices"): this device is id
     * 1 and the others scan its codes (via onSetupQr), one guest for
     * [devices] 2, two for 3. [at] is what the new name found here, which
     * must be nothing, as for a setup guest. [Outcome.SetupHosted] on
     * success: the vault is saved and unlocked here.
     */
    fun hostSetup(at: Located, devices: Int): Outcome = exec(at) { it.hostSetup(at, devices) }

    /**
     * Add vault with 1 device (SPEC.md 6.27): made here, with no network;
     * nothing is saved until [commitAlone]. [at] as for [hostSetup].
     */
    fun prepareAlone(at: Located): AloneSetup = OneDevice.prepare(at, ownIdentity(identity))

    /** Restore on a new device ([RestoreOnNewDevice.prepare]), as this device (id 1). Nothing is saved. */
    fun prepareRestore(head: ByteArray, a: EmergencyKey, b: EmergencyKey, at: Located): RestoreOnNewDevice.Prepared =
        RestoreOnNewDevice.prepare(head, a, b, at, ownIdentity(identity))

    /**
     * Share host ("Phones: the `share` session"): [session] is the unlocked
     * vault (the real one or the decoy vault, each with its own state). Shows
     * the share QR via onQr; a new phone is asked about via onShareAsk.
     */
    fun hostShare(session: VaultSession): Outcome = exec(null) { it.hostShare(session) }

    /**
     * A tap on the link status: the open vault [session] shows its unlock
     * code again (onQr); another device of the vault scans it and opens, and
     * links with this one. Outcome.Linked, its link not started.
     */
    fun hostLink(session: VaultSession): Outcome = exec(null) { it.hostLink(session) }

    /**
     * Adds the watch as a co-signer of the open vault (SPEC.md 6.35). The
     * second member is [key] (the emergency key, held by the caller), else a
     * linked device, else the device that scans the code shown.
     */
    fun hostWatch(session: VaultSession, phone: CosignPhone, key: KeyShare?, links: List<Link>): Outcome =
        exec(null) { it.hostWatch(session, phone, key, links) }

    /** The owner's answer to "Share with <name>?". */
    fun answerShare(share: Boolean) { run?.events?.put(ShareAnswer(share)) }

    /** Share guest: the answer to [EngineListener.onShareApproval]. */
    fun approveShare(ok: Boolean) { run?.events?.put(ShareApproved(ok)) }

    /**
     * Share guest: [qr] is a scanned share QR (`Scanned.qr`). The one approval
     * ("Get shared logins?") is asked for when the package arrives, through
     * [EngineListener.onShareApproval]. [agent]: vulti-agent joining, which
     * says `"agent":true` so the owner makes it a bot on Ask first (SPEC.md 6.33).
     */
    fun joinShare(qr: String, tailcat: String = "", agent: Boolean = false): Outcome = exec(null) {
        // The scanned text as it is, or already split by [readScan].
        val scan = try { readScan(qr).takeIf { s -> s.purpose == SessionPurpose.SHARE } } catch (e: Exception) { null }
        it.joinShare(scan?.qr ?: qr, tailcat.ifEmpty { scan?.tailcat ?: "" }, agent)
    }

    /** The slots stay open only with the unlocked vault that uses them. */
    private fun exec(at: Located?, body: (Run) -> Outcome): Outcome {
        val r = Run()
        synchronized(this) {
            check(run == null) { "already running" }
            run = r
        }
        var keepOpen = false
        var keepSlots = false
        return try {
            // A setup host's new vault is unlocked here: its slots stay with it, its connections close.
            body(r).also { keepOpen = it is Outcome.Unlocked || it is Outcome.Linked; keepSlots = it is Outcome.SetupHosted }
        } catch (e: CancelledException) {
            r.fail("cancelled")
            Outcome.Cancelled
        } catch (e: DeniedException) {
            Outcome.Denied
        } catch (e: RemoteError) {
            Outcome.Failed(e.reason)
        } catch (e: OutOfStepException) {
            // The other side says the same, with this device's name.
            r.fail(OUT_OF_STEP_WIRE)
            Outcome.Failed(e.message ?: STALE_SHARE)
        } catch (e: Throwable) {
            val reason = describe(e)
            r.fail(reason)
            Outcome.Failed(reason)
        } finally {
            // A picture key's connections stay open with its [PictureLink].
            if (!keepOpen) { if (r.keepConns) r.stopHosting() else r.closeAll(); if (!keepSlots && !r.keepSlots) at?.close() }
            run = null
        }
    }

    private fun describe(e: Throwable): String = when (e) {
        is VultiException.UnknownDevice -> UNKNOWN_DEVICE
        is VultiException.HandshakeFailed -> "handshake failed"
        is VultiException.StaleShare -> STALE_SHARE
        is VultiException -> e.message ?: e::class.java.simpleName
        is ProtocolException -> e.message ?: "protocol error"
        is java.io.IOException -> "network: ${e.message ?: e::class.java.simpleName}"
        else -> e.message ?: e::class.java.simpleName
    }

    /** The run whose code [advertiser] advertises now, if any: an earlier one may still be ending. Under [advertiser]'s lock. */
    private var advertisedBy: Run? = null

    private inner class Run {
        val events = LinkedBlockingQueue<Any>()
        /** The outcome's [KeyCheck] owns the slots now (a two-device export): not closed with the run. */
        @Volatile var keepSlots = false
        /** The connections belong to the outcome's [PictureLink] now: not closed with the run. */
        @Volatile var keepConns = false
        @Volatile private var conn: FrameConnection? = null
        @Volatile private var channel: Channel? = null
        @Volatile private var server: ServerSocket? = null
        /** The tailcat listener on [Tailcat.QR_PORT] while hosting. */
        @Volatile private var tunnel: AutoCloseable? = null
        /** Guest: connections still opening (tailcat and local at once); cancel closes them. */
        private val opening = java.util.concurrent.CopyOnWriteArrayList<FrameConnection>()
        @Volatile private var dialing: TailcatNode.Dial? = null
        @Volatile private var cancelled = false
        private var hostName = ""
        /** Add device, host: the two guests' connections. */
        val guests = java.util.concurrent.CopyOnWriteArrayList<Guest>()

        fun cancel() {
            cancelled = true
            events.put(Cancel)
            // Before a session is open the worker may be blocked in network calls.
            if (channel == null) { conn?.close(); opening.forEach { it.close() }; dialing?.cancel() }
        }

        fun closeAll() {
            conn?.close()
            guests.forEach { it.conn.close() }
            stopHosting()
        }

        fun stopHosting() {
            try { server?.close() } catch (_: Exception) {}
            try { tunnel?.close() } catch (_: Exception) {}
            tunnel = null
            // Only its own: a link that ends late must not take down the code shown since.
            synchronized(advertiser) {
                if (advertisedBy !== this) return
                advertisedBy = null
                try { advertiser.stop() } catch (_: Exception) {}
            }
        }

        /** Best effort: tell the other side, then close. */
        fun fail(reason: String) {
            for (g in guests) {
                try { g.send(mapOf("t" to "error", "reason" to reason)) } catch (_: Exception) {}
                g.conn.close()
            }
            val c = conn ?: return
            try {
                val ch = channel
                if (ch != null) ch.send(mapOf("t" to "error", "reason" to reason))
                else c.send(mapOf("t" to "error", "reason" to reason))
            } catch (_: Exception) {}
            c.close()
        }

        private fun checkCancelled() { if (cancelled) throw CancelledException() }

        // --------------------------------------------------- guest: open a session

        /** A connection that got the host's `finish`, before it becomes the run's channel. */
        private inner class Opened(val conn: FrameConnection, val session: SecureSession, val name: String)
        private inner class Failed(val local: Boolean, val error: Exception, val way: String? = null)

        /**
         * Find the host that owns this QR's session id and open the session,
         * by every way at once: each host found on the local network gets the
         * `hello` as it is found ([also]: Tailscale addresses after Bonjour),
         * and with [tailcat] (the host's address) a dial to it starts at the
         * same time. The first connection to get `finish` is the session and
         * the others are closed. The local network is preferred when both are
         * there: the `hello` over tailcat waits until
         * [EngineConfig.tailcatHelloHoldMs] after the start, or until the
         * local search ends (APP-PROTOCOL.md "Over tailcat").
         */
        fun open(qr: String, purpose: SessionPurpose, allowedPeers: List<ByteArray>?,
                 also: List<HubCandidate> = emptyList(), tailcat: String? = null, label: String = ""): Channel {
            val offer = offerOf(qr)
            if (offer.purpose != purpose) throw ProtocolException("wrong code type")
            val sid = hex(offer.sessionId)
            val node = tc
            if (node == null || tailcat.isNullOrEmpty()) {
                System.err.println("[vulti] open: local network only (" + (if (node == null) "no tailcat library" else "no tailcat address for the host") + ")")
                return adopt(searchLocal(qr, sid, allowedPeers, also))
            }

            val t0 = System.currentTimeMillis()
            val results = LinkedBlockingQueue<Any>()
            val dial = node.Dial(tailcat, Tailcat.QR_PORT, config.tailcatQrDialMs)
            dialing = dial
            val localEnded = java.util.concurrent.CountDownLatch(1)
            val over = java.util.concurrent.atomic.AtomicBoolean(false)
            val viaLocal = java.util.concurrent.atomic.AtomicReference<Opened?>()
            thread(name = "vulti-local-find", isDaemon = true) {
                results.put(try {
                    searchLocal(qr, sid, allowedPeers, also).also { viaLocal.set(it); over.set(true) }
                } catch (e: Exception) { Failed(true, e) } finally { localEnded.countDown() })
            }
            thread(name = "vulti-tailcat-dial", isDaemon = true) {
                var way: String? = null
                results.put(try {
                    val c = dial.run() ?: throw ProtocolException("no hub found")
                    way = c.wayName
                    opening.add(c)
                    try {
                        localEnded.await(maxOf(0L, t0 + config.tailcatHelloHoldMs - System.currentTimeMillis()), TimeUnit.MILLISECONDS)
                        if (cancelled || over.get()) throw CancelledException()
                        Opened(c, handshake(c, qr, sid, allowedPeers), label)
                    } catch (e: Exception) { c.close(); throw e } finally { opening.remove(c) }
                } catch (e: Exception) { Failed(false, e, way) })
            }
            var received = 0
            var tcError: Exception? = null
            var localError: Exception? = null
            try {
                while (true) {
                    checkCancelled()
                    val r = results.poll(200, TimeUnit.MILLISECONDS) ?: continue
                    received++
                    when (r) {
                        is Opened -> {
                            System.err.println("[vulti] open: " + (if (r === viaLocal.get()) "local network" else r.conn.wayName) + ", ${System.currentTimeMillis() - t0} ms")
                            return adopt(r)
                        }
                        is Failed -> {
                            if (r.error !is CancelledException) {
                                System.err.println("[vulti] open: " + (if (r.local) "local network" else r.way ?: "remote") + " failed (${r.error::class.java.simpleName}: ${r.error.message})")
                            }
                            if (r.local) localError = r.error else tcError = r.error
                            // The host that owns this code refused this device: that is the answer.
                            if (r.error is VultiException) throw r.error
                            if (tcError != null && localError != null) throw best(localError, tcError)
                        }
                    }
                }
            } finally {
                over.set(true)
                dialing = null
                // The other attempt (or both, when cancelled), if it ever opens too, is closed.
                dial.cancel()
                val outstanding = 2 - received
                if (outstanding > 0) thread(name = "vulti-open-loser", isDaemon = true) {
                    repeat(outstanding) { (results.poll(60, TimeUnit.SECONDS) as? Opened)?.conn?.close() }
                }
            }
        }

        /** Both attempts failed: a refusal from the host that owns the code says more than "not found". */
        private fun best(local: Exception, viaTailcat: Exception): Exception = when {
            viaTailcat is RemoteError && viaTailcat.reason != "unknown session" -> viaTailcat
            local is RemoteError && local.reason != "unknown session" -> local
            local is ProtocolException && local.message == "no hub found" && viaTailcat is ProtocolException -> viaTailcat
            else -> local
        }

        /** The opened connection becomes the run's channel. */
        private fun adopt(o: Opened): Channel {
            conn = o.conn
            if (cancelled) { o.conn.close(); throw CancelledException() }
            hostName = o.name
            val ch = Channel(o.conn, o.session, events)
            channel = ch
            ch.startReader()
            return ch
        }

        /** The local network: Bonjour, and over Tailscale the scanned device's known addresses too. */
        /**
         * The local network: every host gets the `hello` on a thread of its
         * own as the finder hands it over, and the first to answer `finish`
         * is the session. [also] (the scanned device's known Tailscale
         * addresses) join after Bonjour has had a moment, or when it gives up.
         */
        private fun searchLocal(qr: String, sid: String, allowedPeers: List<ByteArray>?, also: List<HubCandidate>): Opened {
            val t0 = System.currentTimeMillis()
            val results = LinkedBlockingQueue<Any>()
            val findEnded = Any()
            var done = false // guarded by results
            val searching = java.util.concurrent.atomic.AtomicBoolean(true)
            val tried = java.util.concurrent.ConcurrentHashMap.newKeySet<java.net.InetSocketAddress>()
            val mine = java.util.concurrent.CopyOnWriteArrayList<FrameConnection>()
            val started = java.util.concurrent.atomic.AtomicInteger(0)
            fun attempt(candidate: HubCandidate): Boolean {
                synchronized(results) {
                    if (done) return false
                    if (!tried.add(candidate.address)) return true
                    started.incrementAndGet()
                }
                thread(name = "vulti-hub", isDaemon = true) {
                    var r: Any
                    while (true) {
                        r = try { tryHub(qr, sid, allowedPeers, candidate, mine) } catch (e: Exception) { e }
                        // It never got through, so the host has not seen the `hello`:
                        // tried again while the search lasts, and for a moment at least,
                        // since a finder may end with the first host it sees.
                        val more = searching.get() || System.currentTimeMillis() - t0 < config.reachAgainMs
                        if (r !is NotReached || !more || cancelled || synchronized(results) { done }) break
                        Thread.sleep(300)
                    }
                    if (r is NotReached) r = r.why
                    synchronized(results) { if (done) (r as? Opened)?.conn?.close() else results.put(r) }
                }
                return true
            }
            thread(name = "vulti-find", isDaemon = true) {
                try { finder.findEach(::attempt) } catch (_: Exception) {} finally { searching.set(false); results.put(findEnded) }
            }
            var alsoWaiting = also.isNotEmpty()
            var finding = true
            var received = 0
            var last: Exception = ProtocolException("no hub found")
            var winner: Opened? = null
            try {
                while (true) {
                    checkCancelled()
                    if (alsoWaiting && (!finding || System.currentTimeMillis() - t0 >= 2_500)) { alsoWaiting = false; also.forEach { attempt(it) } }
                    if (!finding && !alsoWaiting && received >= started.get()) throw last
                    val r = results.poll(100, TimeUnit.MILLISECONDS) ?: continue
                    when {
                        r === findEnded -> finding = false
                        r is Opened -> { winner = r; return r }
                        r is Exception -> {
                            received++
                            if (r is VultiException) throw r // the host owning this sid failed verification
                            checkCancelled()
                            last = r
                        }
                    }
                }
            } finally {
                synchronized(results) {
                    done = true
                    while (true) { val r = results.poll() ?: break; if (r is Opened && r !== winner) r.conn.close() }
                }
                for (c in mine) if (c !== winner?.conn) c.close()
            }
        }

        /** `hello`, then the host's `finish` (or `error`) on [c]: the open session. */
        private fun handshake(c: FrameConnection, qr: String, sid: String, allowedPeers: List<ByteArray>?): SecureSession {
            // A fresh responder per attempt: complete() can only run once.
            val responder = SessionResponder(qr, identity, allowedPeers)
            c.setReadTimeout(config.helloTimeoutMs)
            c.send(mapOf("t" to "hello", "sid" to sid, "response" to B64.encode(responder.response()), RawFrames.KEY to 1, RawFrames.PACK to 1, RawFrames.SKETCH to RawFrames.sketchFlag))
            while (true) {
                val reply = c.receive()
                when (reply.type) {
                    "finish" -> {
                        val session = responder.complete(reply.bytes("finish"))
                        c.noteFinish(reply)
                        c.setReadTimeout(0)
                        return session
                    }
                    "error" -> throw RemoteError(reply["reason"] as? String ?: "")
                    else -> {} // unknown t: ignore
                }
            }
        }

        /** No connection to a host came up ([why]): it has heard nothing from this device. */
        private inner class NotReached(val why: java.io.IOException) : Exception(why.message)

        /** One host on the local network: connect, `hello`, and its answer. */
        private fun tryHub(qr: String, sid: String, allowedPeers: List<ByteArray>?, candidate: HubCandidate,
                           mine: MutableList<FrameConnection>): Opened {
            val c = try { FrameConnection.connect(candidate.address) } catch (e: java.io.IOException) { throw NotReached(e) }
            opening.add(c)
            mine.add(c)
            try {
                if (cancelled) c.close()
                return Opened(c, handshake(c, qr, sid, allowedPeers), candidate.name)
            } catch (e: Exception) {
                c.close()
                throw if (e is SocketTimeoutException) ProtocolException("hub did not answer") else e
            } finally {
                opening.remove(c)
            }
        }

        /** Next inner message, in order. */
        fun next(): JsonObject = next(cancellable = true)

        /**
         * [cancellable] false: past the point where the user can still cancel (a rename after `rename_commit`).
         * [until]: a time (ms) after which a host that sent nothing has not answered; 0: wait without end.
         */
        fun next(cancellable: Boolean, until: Long = 0): JsonObject {
            while (true) {
                val e = if (until == 0L) events.take() else {
                    val left = until - System.currentTimeMillis()
                    (if (left > 0) events.poll(left, TimeUnit.MILLISECONDS) else null) ?: throw ProtocolException("hub did not answer")
                }
                when (e) {
                    is Channel.Frame -> channel!!.unwrap(e.frame)?.let { return it }
                    is Channel.Closed -> if (cancellable) closed(e.error) else throw if (isEof(e.error)) ProtocolException("connection closed") else e.error
                    Cancel -> if (cancellable) throw CancelledException()
                    else -> {}
                }
            }
        }

        private fun closed(e: Throwable): Nothing {
            checkCancelled()
            throw if (isEof(e)) ProtocolException("connection closed") else e
        }

        fun send(m: JsonObject) = channel!!.send(m)

        /** A guest: the run's one connection, kept open for the picture key's screens. */
        fun guestPictureLink(picture: HiddenPicture, setup: Boolean, hostName: String): PictureLink {
            val ch = channel!!
            keepConns = true
            return PictureLink(myName, picture, events, { e ->
                when (e) {
                    is Channel.Frame -> try { ch.unwrap(e.frame)?.let { PictureLink.Incoming(ch, it) } } catch (_: Throwable) { PictureLink.Incoming(ch, null) }
                    is Channel.Closed -> PictureLink.Incoming(ch, null)
                    else -> null
                }
            }, listOf(PictureLink.Peer(ch, { ch.send(it) }, { ch.close() })), isHost = false, setup = setup, hostName = hostName)
        }

        /** The host: the guests' connections, kept open for the picture key's screens. */
        fun hostPictureLink(gs: Collection<Guest>, picture: HiddenPicture, setup: Boolean): PictureLink {
            keepConns = true
            return PictureLink(myName, picture, events, { e ->
                when (e) {
                    is GuestMsg -> PictureLink.Incoming(e.guest, e.m)
                    is GuestFailed -> PictureLink.Incoming(e.guest, null)
                    else -> null
                }
            }, gs.map { g -> PictureLink.Peer(g, { g.send(it) }, { g.conn.close() }) }, isHost = true, setup = setup, hostName = myName)
        }

        // ------------------------------------------------------------------ setup

        fun setup(qr: String, at: Located, tailcat: String = ""): Outcome {
            // One vault per device: not when it has a vault under any name, or a decoy vault.
            val decoySlot = at.decoy
            if (!at.isEmpty || decoySlot == null) throw ProtocolException("already set up")
            val slot = at.slot
            val hub = open(qr, SessionPurpose.PAIR, null, tailcat = tailcat)
            val hubSession = hub.session
            // v2: nothing to confirm; a new vault is set up in private. The name is for the picture.
            send(confirmed())

            val s = SetupState()
            pump(s) { s.myId != 0 }
            val me = s.myId
            // Two devices (SPEC.md 6.21): the other member is the emergency key (4), whose
            // session the host runs; there is no second guest and no peer link.
            val two = s.devices == 2
            val peerId = if (two) EMERGENCY_ID else 5 - me
            var join = JoinProgress(devices = if (two) 2 else 3).with(1, null).merging(s.assignedNames).with(me, myName)
            listener.onJoin(join)
            pump(s) { s.roster != null }
            val roster = s.roster!!
            join = join.merging(s.rosterNames).with(me, myName)
            if (!two) join = join.with(peerId, null)
            listener.onJoin(join)
            if (!Pins.same(roster.getValue(me), identity.publicKey())) throw ProtocolException("roster has the wrong key for this device")
            if (!Pins.same(roster.getValue(1), hubSession.peerIdentity())) throw ProtocolException("roster has the wrong hub key")
            if (roster.values.map { Pins.deviceOf(it) }.toSet().size != roster.size) throw ProtocolException("roster keys are not distinct")

            // Peer link 2 <-> 3, relayed by the host (steps 5-7); none with two devices.
            val peer = if (two) null else peerLink(s, roster)

            // Key generation (steps 8-10).
            val dkg = if (two) SetupSession.twoDevices(me.toUByte(), s.setupId!!) else SetupSession(me.toUByte(), s.setupId!!)
            val myDealing = dkg.dealing()
            send(mapOf("t" to "dealing", "dealing" to B64.encode(myDealing)))
            pump(s) { s.dealings != null }
            val dealings = s.dealings!!
            if (!dealings.getValue(me).contentEquals(myDealing)) throw ProtocolException("hub changed this device's dealing")

            send(mapOf("t" to "share", "from" to me, "share" to B64.encode(dkg.shareFor(1u))))
            if (peer == null) {
                // The key's share goes to the host, which holds the key's session in memory.
                send(mapOf("t" to "share", "from" to me, "to" to EMERGENCY_ID, "share" to B64.encode(dkg.shareFor(EMERGENCY_ID.toUByte()))))
            } else {
                val toPeer = mapOf("t" to "share", "from" to me, "share" to B64.encode(dkg.shareFor(peerId.toUByte())))
                relay(peerId, mapOf("t" to "peer", "c" to B64.encode(peer.seal(Json.write(toPeer).toByteArray(Charsets.UTF_8)))))
            }
            pump(s) { s.hubShare != null && s.peerShare != null }

            val shares = mapOf<UByte, ByteArray>(
                1u.toUByte() to s.hubShare!!,
                peerId.toUByte() to s.peerShare!!,
                me.toUByte() to dkg.shareFor(me.toUByte()),
            )
            val keyShare = dkg.finalize(s.setupIds().sorted().map { dealings.getValue(it) }, shares)
            if (keyShare.deviceId().toInt() != me) throw ProtocolException("key share has the wrong id")
            sendVaultKey(keyShare)
            // Vault (steps 11-12).
            pump(s) { s.vault != null }
            val vaultBytes = s.vault!!
            Vault.fromBytes(vaultBytes).unlockChallenge() // parses and is usable
            val decoyBytes = s.decoy
            if (decoyBytes != null) Vault.fromBytes(decoyBytes).unlockChallenge()
            pump(s) { s.done }

            // Two devices: the key's share from the host, for this device's key screens (in memory only).
            val emergency = s.doneKey?.let { bytes ->
                val k = try { KeyShare.fromBytes(bytes) } catch (e: Exception) { throw ProtocolException("vault key mismatch") }
                if (k.deviceId().toInt() != EMERGENCY_ID || !k.vaultPublicKey().contentEquals(keyShare.vaultPublicKey())) {
                    k.destroy()
                    throw ProtocolException("vault key mismatch")
                }
                k
            }
            // The picture key, should the user pick a picture here: this
            // device keeps the key's share sealed under it too (SPEC.md 6.18).
            var picture: HiddenPicture? = null
            val kept = try {
                val p = s.donePictureKey?.takeIf { emergency != null }?.let { HiddenPicture.fromBytes(it) }
                picture = p
                if (p != null) keyShare.withSealedKey(p.seal(emergency!!)) else keyShare
            } catch (e: Throwable) { emergency?.destroy(); throw ProtocolException("malformed done") }
            try {
                // With the key, the "key not checked" flag at this share's epoch, as on the host.
                slot.save(VaultState(kept.toBytes(), roster, vaultBytes, VaultLog().toBytes(), join.heard(me),
                    keyUnchecked = if (emergency != null) keyShare.epoch() else null, tcs = s.heardTcs(me)))
            } catch (e: Throwable) { emergency?.destroy(); throw e }
            // At once after the share: a new home with these bytes is never taken for an empty one (Homes).
            vaults.keepVault(vaultBytes, roster)
            // Read back: a home that went meanwhile (its (+) run was ended) kept nothing, and no vault is shown open that is not on disk.
            if (!vaults.holds(slot)) { emergency?.destroy(); throw ProtocolException("not saved") }
            listener.onJoin(join.completed())
            // The decoy vault the Mac made: the same share and roster, its own empty log. A Mac
            // that sends none leaves it to the vault's first unlock (VaultSession).
            if (decoyBytes != null) decoySlot.save(VaultState(kept.toBytes(), roster, decoyBytes, VaultLog().toBytes()))
            // With a picture key the connection stays open through the key screens ("The picture on every device").
            if (picture == null) conn?.close()
            if (emergency == null) {
                // Three devices: the host's partial and this device's open the vault here, with no
                // link, so it goes to its list as the host does. None (an older host), or one that
                // doesn't open it: left locked, as before.
                val hostPartial = s.donePartial ?: return Outcome.SetupDone(me, twoDevices = two)
                val session = try {
                    val vault = Vault.fromBytes(vaultBytes)
                    val challenge = vault.unlockChallenge()
                    val unlocked = vault.unlock(keyShare.publicShares(), listOf(keyShare.partialUnlock(challenge), hostPartial))
                    VaultSession(vault, VaultLog.fromBytes(slot.state!!.log), unlocked, slot, vaults.blobs, decoySlot, activity = vaults)
                        .also { it.ensureReady() }
                } catch (e: Exception) { return Outcome.SetupDone(me, twoDevices = two) }
                keepSlots = true
                return Outcome.SetupDone(me, twoDevices = two, vault = session)
            }
            // Two devices: this device's share and the key's (in memory) open the vault here,
            // as the host's does, with no link; the session keeps the slots open.
            val session = try {
                val vault = Vault.fromBytes(vaultBytes)
                val challenge = vault.unlockChallenge()
                val unlocked = vault.unlock(keyShare.publicShares(),
                    listOf(keyShare.partialUnlock(challenge), emergency.partialUnlock(challenge)))
                VaultSession(vault, VaultLog.fromBytes(slot.state!!.log), unlocked, slot, vaults.blobs, decoySlot, activity = vaults)
                    .also { it.ensureReady() }
            } catch (e: Throwable) { emergency.destroy(); throw e }
            keepSlots = true
            return Outcome.SetupDone(me, twoDevices = true, emergency = emergency, check = KeyCheck.forSetup(slot), vault = session,
                picture = picture, link = picture?.let { guestPictureLink(it, setup = true, hostName = "") })
        }

        /**
         * The peer link between the two guests, relayed by the host (setup
         * steps 5-7; also Add device step 4). The lower id makes the offer
         * (device 2 in setup).
         */
        private fun peerLink(s: SetupState, roster: Map<Int, ByteArray>): SecureSession {
            val me = s.myId
            val peerId = s.peerId
            val peer: SecureSession
            if (me < peerId) {
                val initiator = SessionInitiator(SessionPurpose.PAIR, identity)
                relay(peerId, mapOf("t" to "peer_offer", "qr" to initiator.qr()))
                val response = takePeer(s, "peer_response").bytes("response")
                val result = initiator.finish(response, listOf(roster.getValue(peerId)))
                peer = result.session
                relay(peerId, mapOf("t" to "peer_finish", "finish" to B64.encode(result.finishMessage)))
            } else {
                val peerQr = takePeer(s, "peer_offer").str("qr")
                val info = readOffer(peerQr)
                if (info.purpose != SessionPurpose.PAIR || !Pins.same(info.identity, roster.getValue(peerId))) {
                    throw ProtocolException("peer offer is not from device $peerId")
                }
                val responder = SessionResponder(peerQr, identity, listOf(roster.getValue(peerId)))
                relay(peerId, mapOf("t" to "peer_response", "response" to B64.encode(responder.response())))
                peer = responder.complete(takePeer(s, "peer_finish").bytes("finish"))
            }
            if (!Pins.same(peer.peerIdentity(), roster.getValue(peerId))) throw ProtocolException("peer identity mismatch")
            s.peer = peer
            s.peerInbox.toList().also { s.peerInbox.clear() }.forEach { s.handlePeer(it) }
            return peer
        }

        /** This device's Tailscale addresses, as an `addrs` field, or nothing. */
        private fun addrsField(): Map<String, Any?> = Tailnet.addresses().let { if (it.isEmpty()) emptyMap() else mapOf("addrs" to it) }

        /** `confirmed`, with this device's name for the others' join picture, and its tailcat address. */
        private fun confirmed(): JsonObject =
            mapOf("t" to "confirmed") + (JoinProgress.clean(myName)?.let { mapOf("name" to it) } ?: emptyMap()) + tcField()

        /** The tailcat addresses a host knows, as a `tcs` field (its own included), or nothing. */
        private fun tcsField(known: Map<Int, String>, me: Int): Map<String, Any?> {
            val all = known + (tc?.address()?.let { mapOf(me to it) } ?: emptyMap())
            return if (all.isEmpty()) emptyMap() else mapOf("tcs" to Tailcat.wire(all))
        }

        /**
         * Address gossip on a `share_package`: this host's `tc` and the vault's
         * other devices' addresses it knows, so a member that just joined can
         * dial every owner device, not only the one whose share code it took.
         */
        private fun shareContactFields(session: VaultSession): Map<String, Any?> {
            val own = tc?.address()?.let { a ->
                mapOf("tc" to a) + (tc?.addressAt()?.takeIf { it > 0 }?.let { mapOf("tc_at" to it) } ?: emptyMap())
            } ?: emptyMap()
            val state = session.slot.state ?: return own
            val others = state.tcs.filterKeys { it != state.deviceId && it in state.roster.keys }
            return own + Tailcat.fields(others, state.tcsAt)
        }

        /** A member takes the owner devices' addresses from a `share_package` (or an older host that sent none). */
        private fun takeShareContacts(reply: JsonObject, peer: ByteArray) {
            Tailcat.parse(reply["tc"])?.let { tc ->
                val at = (reply["tc_at"] as? Number)?.takeIf { it !is Double }?.toLong()?.takeIf { it > 0 } ?: 0L
                try { vaults.rememberMemberTc(peer, tc, at) } catch (_: Exception) {}
            }
            Tailcat.parseAll(reply["tcs"]).takeIf { it.isNotEmpty() }?.let {
                try { vaults.learnMemberTcs(it, Tailcat.parseAt(reply["tcs_at"])) } catch (_: Exception) {}
            }
        }

        /** The QR for an offer: with this device's tailcat address when it has one, whatever the purpose. */
        private fun qrFor(offer: String, @Suppress("UNUSED_PARAMETER") purpose: SessionPurpose, vaultName: String): String {
            // The first time ever, the server is still learning its address: wait a moment for it.
            val address = tc?.address(waitMs = 5_000)
            if (address != null) try { return qrWithTailcat(offer, vaultName, address) } catch (_: VultiException) {}
            return qrWithVault(offer, vaultName)
        }

        /**
         * The share code: with this device's tailcat address when it has one,
         * so the other person's device can answer from any network (under a
         * fixed name, never the vault's); else the bare offer.
         */
        private fun shareQr(offer: String): String {
            val address = tc?.address(waitMs = 5_000)
            if (address != null) try { return qrWithTailcat(offer, Tailcat.SHARE_NAME, address) } catch (_: VultiException) {}
            return offer
        }

        private fun sendVaultKey(keyShare: KeyShare) =
            send(mapOf("t" to "ready", "vault_key" to B64.encode(keyShare.vaultPublicKey())))

        /**
         * This device's partial unlock of [at]'s saved vault, as a message
         * field: what lets the other devices open it at a run's end
         * (APP-PROTOCOL.md "Ending unlocked"). Read from the slot after the
         * save, so the decoy vault (where nothing is saved) sends the same.
         */
        private fun partialField(at: Located): Map<String, Any?> = try {
            val state = at.slot.state!!
            mapOf("partial" to B64.encode(KeyShare.fromBytes(state.share).partialUnlock(Vault.fromBytes(state.vault).unlockChallenge())))
        } catch (_: Exception) { emptyMap() }

        /** A guest's `partial` field, or null (an older device sends none). */
        private fun partialOf(m: JsonObject): ByteArray? = if (m["partial"] is String) try { m.bytes("partial") } catch (_: Exception) { null } else null

        /**
         * Add device, host: the vault's records to the new device as `log`
         * parts, each fitting a frame, before `vault`, so it opens with its
         * passwords. Read from the slot: nothing here needs the vault open.
         */
        private fun sendLog(g: Guest, state: VaultState) {
            val parts = try { VaultLog.fromBytes(state.log).deltaPartsFor(VaultLog().summary(), (MAX_FRAME / 2).toULong()) } catch (_: Exception) { return }
            // The bytes themselves: a raw frame carries them as they are, packed (a third of the base64 of the JSON).
            for (part in parts) g.send(mapOf("t" to "log", "delta" to part, "of" to parts.size))
        }

        /**
         * A run that paired this device with others ends with the vault open
         * here (APP-PROTOCOL.md "Ending unlocked"): [at]'s saved vault, opened
         * with the saved share and [theirs], another device's partial from its
         * saved share. With no link, as after a setup; the session keeps the
         * slots open. Null when there is no partial (an older device) or it
         * does not open the vault: the device is left locked, as before.
         */
        private fun openHere(at: Located, theirs: ByteArray?): VaultSession? =
            theirs?.let { vaults.openWithPartial(at, it) }?.also { keepSlots = true }

        /** Rename's end: [Vaults.openRenamed] for this run. */
        private fun openRenamed(at: Located, target: Slot, newName: String, theirs: ByteArray?): VaultSession? =
            theirs?.let { vaults.openRenamed(at.slot, at.decoy, target, newName, it) }?.also { keepSlots = true }

        private inner class SetupState(val role: Role = Role.SETUP) {
            var myId = 0
            /** The host's id: 1 (the Mac) in setup; in Add device whichever device showed the code. */
            var hostId = 1
            /** The new device: the host's identity key, which tells it the host's id in the roster. */
            var hostKey: ByteArray? = null
            var setupId: ByteArray? = null
            var roster: Map<Int, ByteArray>? = null
            /** The names in `assigned` and `roster`, for the join picture. */
            var assignedNames: Map<Int, String> = emptyMap()
            var rosterNames: Map<Int, String> = emptyMap()
            /** The tailcat addresses in `assigned` and `roster` (APP-PROTOCOL.md "Over tailcat"). */
            var assignedTcs: Map<Int, String> = emptyMap()
            var rosterTcs: Map<Int, String> = emptyMap()
            /** The other devices' addresses heard, the roster's over `assigned`'s; never [me]'s. */
            fun heardTcs(me: Int): Map<Int, String> = (assignedTcs + rosterTcs).filterKeys { it != me && roster?.containsKey(it) != false }
            /** Add device: `KeyShare.publicShares()` of the shares as they were. */
            var publicShares: ByteArray? = null
            /** Add device: `add_commit` came (the phone that has the vault). */
            var commit = false
            /** Add device with the emergency key: the other participant is id 4, dealt by the host. */
            var emergency = false
            /** With the key: its id, 4, or 5 for a one-device vault's picture key (roster `key_id`). */
            var keyId = EMERGENCY_ID
            /** Add device to a one-device vault (roster `one_device`): members become 1, 2 and a new key 4. */
            var oneDevice = false
            /** Setup: 3, or 2 for a two-device vault (`assigned` says `"devices":2`). */
            var devices = 3
            /** Setup: the members that deal, 1, 2, 3 or (two devices) 1, 2, 4. */
            fun setupIds(): Set<Int> = if (devices == 2) setOf(1, 2, EMERGENCY_ID) else setOf(1, 2, 3)
            var dealings: Map<Int, ByteArray>? = null
            var hubShare: ByteArray? = null
            var peerShare: ByteArray? = null
            var vault: ByteArray? = null
            var decoy: ByteArray? = null
            var done = false
            /** Setup with two devices: the emergency key's share (`KeyShare.toBytes`) in `done`; null from an older host. */
            var doneKey: ByteArray? = null
            /** With [doneKey]: the picture key the host made (`HiddenPicture.bytes`); null from an older host. */
            var donePictureKey: ByteArray? = null
            /** Three devices: the host's partial unlock for the new vault, sent with `done`. */
            var donePartial: ByteArray? = null
            /** Add device, the new device: the vault's records the host sent (`log` parts), to save with the vault. */
            val logParts = mutableListOf<ByteArray>()
            /** A `log` part arrived: how many so far, of how many (only from a host that says). */
            var onLogPart: (Int, Int) -> Unit = { _, _ -> }
            var peer: SecureSession? = null
            /** Relayed link-handshake messages (`m` objects) not yet consumed. */
            val peerInbox = ArrayDeque<JsonObject>()

            /** The other guest. */
            val peerId get() = 6 - hostId - myId
            /** The new device: who deals besides the host (the other guest, or the emergency key). */
            val otherDealer get() = if (emergency) keyId else peerId

            fun handle(m: JsonObject) {
                when (m.type) {
                    "assigned" -> {
                        if (myId != 0 || role == Role.SURVIVOR) throw ProtocolException("assigned twice")
                        val id = m.int("device_id")
                        assignedNames = JoinProgress.parse(m["names"])
                        assignedTcs = Tailcat.parseAll(m["tcs"])
                        if (role == Role.NEW_PHONE) {
                            if (id !in 1..3) throw ProtocolException("bad device id $id")
                            myId = id
                            listener.onAddingThisPhone()
                        } else {
                            devices = (m["devices"] as? Number)?.toInt() ?: 3
                            if (devices != 2 && devices != 3) throw ProtocolException("bad device count")
                            if (id != 2 && (devices == 2 || id != 3)) throw ProtocolException("bad device id $id")
                            val sid = m.bytes("setup_id")
                            if (sid.size != 16) throw ProtocolException("bad setup id")
                            myId = id; setupId = sid
                            // Two devices: no second guest to wait for ("Paired / Now scan with your third device");
                            // "Creating vault" comes with the roster.
                            if (devices == 3) listener.onStage(if (id == 2) Stage.WAITING_FOR_OTHER_PHONE else Stage.CREATING_VAULT)
                        }
                    }
                    "roster" -> {
                        if (myId == 0) throw ProtocolException("roster before assigned")
                        if (roster != null) throw ProtocolException("roster twice")
                        rosterNames = JoinProgress.parse(m["names"])
                        rosterTcs = Tailcat.parseAll(m["tcs"])
                        // Setup: ids 1-3, or 1 and 2 with members 1, 2, 4. Add device: a two-device
                        // vault has two ids (three once the new one is in), after a recovery too.
                        val devicesJson = m.obj("devices")
                        roster = when (role) {
                            Role.SETUP -> idMap(devicesJson, if (devices == 2) setOf(1, 2) else setOf(1, 2, 3))
                            else -> rosterMap(devicesJson)
                        }.onEach { (_, k) ->
                            if (!Pins.valid(k)) throw ProtocolException("bad identity key")
                        }
                        if (role == Role.SETUP && devices == 2) {
                            val members = (m["members"] as? List<*>)?.map { (it as? Number)?.toInt() }
                            if (members != listOf(1, 2, EMERGENCY_ID)) throw ProtocolException("roster members are not 1, 2, 4")
                        }
                        if (role == Role.SETUP) listener.onStage(Stage.CREATING_VAULT)
                        else publicShares = m.bytes("public_shares")
                        if (role == Role.NEW_PHONE) {
                            emergency = m["emergency"] == true
                            keyId = (m["key_id"] as? Number)?.toInt() ?: EMERGENCY_ID
                            if (keyId != EMERGENCY_ID && keyId != SPARE_ID) throw ProtocolException("bad key id")
                            oneDevice = m["one_device"] == true
                            val key = hostKey!!
                            hostId = roster!!.entries.firstOrNull { Pins.same(it.value, key) }?.key
                                ?: throw ProtocolException("roster has the wrong hub key")
                            if (hostId == myId) throw ProtocolException("roster has the wrong hub key")
                        }
                    }
                    "relay" -> {
                        if (roster == null) throw ProtocolException("relay before roster")
                        if (m.int("from") != peerId) throw ProtocolException("relay from unexpected device")
                        handlePeer(m.obj("m"))
                    }
                    "dealings" -> {
                        if (dealings != null) throw ProtocolException("dealings twice")
                        // Setup: all three deal. Add device: the host and the other device that has the vault.
                        dealings = idMap(m.obj("dealings"), if (role == Role.SETUP) setupIds() else setOf(hostId, if (role == Role.SURVIVOR) myId else otherDealer))
                    }
                    "share" -> {
                        // With the emergency key the host also sends the emergency key's share (from 4).
                        // So does a two-device setup's host (the key's session, in its memory).
                        if ((emergency && m.int("from") == keyId) || (role == Role.SETUP && devices == 2 && m.int("from") == EMERGENCY_ID)) {
                            if (peerShare != null) throw ProtocolException("emergency share twice")
                            peerShare = m.bytes("share")
                            return
                        }
                        if (m.int("from") != hostId) throw ProtocolException("hub share has wrong sender")
                        if (hubShare != null) throw ProtocolException("hub share twice")
                        hubShare = m.bytes("share")
                    }
                    "vault" -> {
                        if (role == Role.SURVIVOR) throw ProtocolException("vault sent to a phone that has it")
                        vault = m.bytes("vault")
                        decoy = if (m["decoy"] is String) m.bytes("decoy") else null
                    }
                    "log" -> {
                        // Add device: the vault's records, so the new device opens with its passwords.
                        if (role != Role.NEW_PHONE || vault != null) throw ProtocolException("unexpected log")
                        logParts += m.bytes("delta")
                        val of = (m["of"] as? Number)?.toInt() ?: 0
                        if (of > 1 && logParts.size <= of) onLogPart(logParts.size, of)
                    }
                    "add_commit" -> {
                        if (role != Role.SURVIVOR) throw ProtocolException("unexpected add_commit")
                        commit = true
                    }
                    "done" -> {
                        if (role == Role.SURVIVOR) { if (!commit) throw ProtocolException("done before add_commit") }
                        else if (vault == null) throw ProtocolException("done before vault")
                        // Setup with two devices: the host may send the emergency key's share (id 4).
                        if (role == Role.SETUP && m.containsKey("key")) {
                            if (devices != 2) throw ProtocolException("malformed done")
                            doneKey = try { m.bytes("key") } catch (e: Exception) { throw ProtocolException("malformed done") }
                            if (m.containsKey("picture_key")) {
                                donePictureKey = try { m.bytes("picture_key") } catch (e: Exception) { throw ProtocolException("malformed done") }
                            }
                        }
                        // Add device to a one-device vault: the new key (id 4), shown here too. Read after the save, never failing.
                        if (role == Role.NEW_PHONE && oneDevice && m.containsKey("key")) doneKey = try { m.bytes("key") } catch (e: Exception) { null }
                        // Setup with three devices: the host's partial unlock, so this device opens the vault too.
                        if (role == Role.SETUP && m.containsKey("partial")) {
                            if (devices == 2) throw ProtocolException("malformed done")
                            donePartial = try { m.bytes("partial") } catch (e: Exception) { throw ProtocolException("malformed done") }
                        }
                        // Add device: the host's partial unlock with its new share, so this device opens the vault
                        // too. Read after the save, never failing: without it the device stays locked.
                        if (role != Role.SETUP && m.containsKey("partial")) donePartial = try { m.bytes("partial") } catch (e: Exception) { null }
                        done = true
                    }
                    else -> {} // ignore unknown
                }
            }

            fun handlePeer(m: JsonObject) {
                val link = peer
                if (m.type == "peer" && link != null) {
                    val inner = Json.parseObject(String(link.open(m.bytes("c")), Charsets.UTF_8))
                    when (inner.type) {
                        "share" -> {
                            if (inner.int("from") != peerId) throw ProtocolException("peer share has wrong sender")
                            if (peerShare != null) throw ProtocolException("peer share twice")
                            peerShare = inner.bytes("share")
                        }
                        "error" -> throw RemoteError("peer: " + (inner["reason"] as? String ?: ""))
                        else -> {}
                    }
                } else if (m.type == "error") {
                    throw RemoteError("peer: " + (m["reason"] as? String ?: ""))
                } else {
                    peerInbox.addLast(m)
                }
            }
        }

        private fun pump(s: SetupState, cancellable: Boolean = true, by: Long = 0, until: () -> Boolean) {
            while (!until()) s.handle(next(cancellable, by))
        }

        /** The time by which a host that has this device's `saved` sends its `done` ([EngineConfig.savedTimeoutMs]). */
        private fun doneBy(): Long = System.currentTimeMillis() + 2 * config.savedTimeoutMs

        private fun takePeer(s: SetupState, type: String): JsonObject {
            while (true) {
                val i = s.peerInbox.indexOfFirst { it.type == type }
                if (i >= 0) return s.peerInbox.removeAt(i)
                s.handle(next())
            }
        }

        private fun relay(to: Int, m: JsonObject) = send(mapOf("t" to "relay", "to" to to, "m" to m))

        private fun idMap(o: JsonObject, ids: Set<Int> = setOf(1, 2, 3)): Map<Int, ByteArray> {
            if (o.keys != ids.map { it.toString() }.toSet()) throw ProtocolException("expected ids ${ids.sorted().joinToString()}")
            return o.keys.associate { it.toInt() to o.bytes(it) }
        }

        /** A roster of any vault: two or three of the ids 1, 2 and 3. */
        private fun rosterMap(o: JsonObject): Map<Int, ByteArray> {
            val ids = o.keys.map { it.toIntOrNull() ?: throw ProtocolException("bad roster") }.toSet()
            if (ids.size < 2 || !ids.all { it in 1..3 }) throw ProtocolException("bad roster")
            return idMap(o, ids)
        }

        // ----------------------------------------------------------- unlock: guest

        fun join(qr: String, at: Located, tailcat: String = ""): Outcome {
            val slot = at.slot
            val state = slot.state ?: throw ProtocolException("no vault")
            val offer = offerOf(qr)
            if (offer.purpose != SessionPurpose.UNLOCK) throw ProtocolException("not an unlock code")
            val peerId = state.idOf(offer.identity)
            if (peerId == null || peerId == state.deviceId) throw ProtocolException("unknown device")
            val peerLabel = state.names[peerId] ?: roleName(peerId)
            listener.onFinding(peerLabel)
            // Pinned below, after the handshake: the code carries only the host's P-256 key, and its ML-DSA key may be new.
            val ch = open(qr, SessionPurpose.UNLOCK, null, Tailnet.hubs(state.addrs[peerId].orEmpty(), peerLabel),
                // The address in the code is the host's current one; the kept one is for a code without.
                tailcat = tailcat.ifEmpty { null } ?: state.tcs[peerId], label = peerLabel)
            val hostPin = ch.session.peerIdentity()
            if (!Pins.same(hostPin, offer.identity)) throw ProtocolException("unknown device")
            // Its whole pin as kept, or (refreshing it) its P-256 key with another ML-DSA key.
            val hostChanged = Repin.changed(state.roster, peerId, hostPin)
            if (!hostChanged && state.roster[peerId]?.contentEquals(hostPin) != true) throw ProtocolException("unknown device")

            // The first message says what the Mac's code was for: an unlock, Rename vault or Add device.
            var request: JsonObject
            do { request = next() } while (request.type !in setOf("unlock_request", "rename_request", "add_request", "emergency_request", "cosign_request"))
            // A host whose key changed is refreshed at an unlock only.
            if (hostChanged && request.type != "unlock_request") throw ProtocolException("unknown device")
            val challenge = request.bytes("challenge")
            val vault = Vault.fromBytes(state.vault)
            if (!challenge.contentEquals(vault.unlockChallenge())) throw ProtocolException("challenge does not match this vault")
            if (request.type == "rename_request") {
                return rename(at, request, state, peerId, (request["host"] as? String)?.takeIf { it.isNotBlank() } ?: state.names[peerId] ?: roleName(peerId))
            }
            if (request.type == "emergency_request") {
                return emergencyGuest(at, state, peerId, (request["host"] as? String)?.takeIf { it.isNotBlank() } ?: state.names[peerId] ?: roleName(peerId))
            }
            if (request.type == "cosign_request") return takeCosign(at, request, state, peerId, state.names[peerId] ?: roleName(peerId))
            if (request.type == "add_request") {
                // The host's tailcat address, as in any message that names it.
                if (!at.isDecoy) at.slot.setTc(peerId, Tailcat.parse(request["tc"]))
                return survive(at, state, peerId, (request["host"] as? String)?.takeIf { it.isNotBlank() } ?: state.names[peerId] ?: roleName(peerId))
            }
            val peerName = (request["name"] as? String)?.takeIf { it.isNotBlank() } ?: roleName(peerId)

            // v3: the user approved this unlock right after the scan; no second question,
            // but for a host whose key changed: "<name> will refresh its key".
            if (hostChanged) {
                listener.onRefreshAsk(peerName)
                if (!waitForAnswer()) {
                    try { send(mapOf("t" to "denied")) } catch (e: Exception) {}
                    throw DeniedException()
                }
            }
            listener.onUnlocking(peerName)
            // A host still on the key before the last key change says so (`epoch`): this device
            // answers with its previous share while it holds it. Any other host: the current one.
            val hostEpoch = (request["epoch"] as? Number)?.takeIf { it !is Double }?.toLong()
            val prev = if (hostEpoch == null) null else prevShare(state)?.takeIf { it.epoch().toLong() == hostEpoch }
            val share = prev ?: KeyShare.fromBytes(state.share)
            val mine = share.partialUnlock(challenge)
            send(mapOf("t" to "partial", "partial" to B64.encode(mine), "name" to myName) + addrsField() + tcField())

            var reply: JsonObject
            // A host that found the shares out of step says so instead of its partial.
            try {
                do { reply = next() } while (reply.type != "partial" && reply.type != "denied")
            } catch (e: RemoteError) {
                if (e.reason == OUT_OF_STEP_WIRE) throw OutOfStepException(peerName) else throw e
            }
            if (reply.type == "denied") throw DeniedException()
            val unlocked = combine(vault, share, mine, reply.bytes("partial"), peerName)
            // The host's share opened the vault: its pin, and this device's own, as they are now.
            repinAfterUnlock(at, peerId, hostPin, peerName)
            return finishUnlock(at, peerId, vault, unlocked, ch, peerName, Tailnet.parse(request["addrs"]), Tailcat.parse(request["tc"]),
                usedPrev = prev != null) {}
        }

        // ------------------------------------------------------------ Add co-signer: guest

        /**
         * "Adding one" (APP-PROTOCOL.md "Co-signers") on the vault's other
         * device, after `cosign_request` from [h] with this vault's challenge;
         * the scan was the approval. This device's part goes sealed to the
         * co-signer's key, as the host gives it.
         */
        private fun takeCosign(at: Located, request: JsonObject, state: VaultState, h: Int, hostName: String): Outcome {
            val id = Cosign.id(request)
            val seed = request.bytes("seed")
            fun expect(type: String, ms: Long): JsonObject {
                val end = System.currentTimeMillis() + ms
                while (true) nextUntil(end, block = true)?.let { if (it.type == type) return it }
            }
            listener.onAddingCosigner(hostName)
            send(mapOf("t" to "cosign_ready"))
            val k = expect("cosign_key", 180_000)
            val key = k.bytes("key")
            val pin = k.bytes("pin")
            if (key.size != 65 || !Pins.valid(pin)) throw ProtocolException("cosign_key")
            val participants = byteArrayOf(minOf(h, state.deviceId).toByte(), maxOf(h, state.deviceId).toByte())
            send(mapOf("t" to "cosign_part", "part" to B64.encode(sealEnrollPart(enrollPart(KeyShare.fromBytes(state.share), participants, id.toUByte(), seed), key))))
            val entry = CosignerEntry.from(expect("cosign_done", 60_000)["cosigner"])
            if (entry == null || entry.id != id || !entry.key.contentEquals(key) || !entry.pin.contentEquals(pin)) throw ProtocolException("co-signer")
            if (!at.isDecoy) vaults.keepCosigner(entry)
            conn?.close()
            return Outcome.CosignerAdded(entry.name)
        }

        /** "Adding one" on the phone whose watch it is ([Engine.hostWatch]). */
        fun hostWatch(session: VaultSession, phone: CosignPhone, key: KeyShare?, links: List<Link>): Outcome {
            if (session.isLocked) throw ProtocolException("locked")
            val state = session.slot.state ?: throw ProtocolException("no vault")
            val me = state.deviceId
            val entry = phone.add(session, helper = { id, seed ->
                if (key != null) CosignPhone.inHand(key, me)
                else CosignPhone.linked(links, session, id, seed) ?: scannedHelper(session, state, id, seed)
            }, asked = { listener.onWatchAsked() }, check = {
                while (true) when (val e = events.poll() ?: break) {
                    Cancel -> throw CancelledException()
                    is GuestFailed -> throw guestError(e.error)
                    is GuestMsg -> held.addLast(e)
                    else -> {}
                }
            })
            Thread.sleep(200)
            return Outcome.WatchAdded(entry)
        }

        /** The vault's other device, after it scans this one's unlock code ([takeCosign] is its side). */
        private fun scannedHelper(session: VaultSession, state: VaultState, id: Int, seed: ByteArray): CosignPhone.Helper {
            listenForGuests()
            listener.onCosignerQr(offer(SessionPurpose.UNLOCK, state.others(), session.slot.name))
            val g = acceptGuest()
            stopHosting()
            val other = state.idOf(g.session.peerIdentity())
            if (other == null || other == state.deviceId) throw ProtocolException(UNKNOWN_DEVICE)
            g.id = other
            g.send(mapOf("t" to "cosign_request", "id" to id, "seed" to B64.encode(seed),
                "challenge" to B64.encode(Vault.fromBytes(state.vault).unlockChallenge()), "host" to myName))
            expect(g, "cosign_ready")
            return object : CosignPhone.Helper {
                override val id: Int = other
                override fun part(new: Int, seed: ByteArray, key: ByteArray, pin: ByteArray, name: String): ByteArray {
                    g.send(mapOf("t" to "cosign_key", "key" to B64.encode(key), "pin" to B64.encode(pin), "name" to name))
                    return expect(g, "cosign_part").bytes("part")
                }
                override fun done(e: CosignerEntry) = g.send(mapOf("t" to "cosign_done", "cosigner" to e.toJson()))
            }
        }

        // ------------------------------------------------------------ rename: guest

        /**
         * "Renaming the vault", steps 1-4 on a phone. The challenge has been
         * checked. Nothing is written before `rename_commit`; after it the
         * vault is in both slots until `rename_done`, and a failure in between
         * leaves both. In the decoy vault, and when the new name's slot is the
         * vault's own, the same messages run and nothing is written or removed.
         */
        fun rename(at: Located, request: JsonObject, state: VaultState, h: Int, hostName: String): Outcome {
            val slot = at.slot
            val newName = try { normalizeVaultName(request.str("name")) } catch (e: VultiException) { throw ProtocolException("not a vault name") }
            // One key operation, under the approval given after the scan (also in the decoy
            // vault, so that both take the same steps).
            val target = try { vaults.slot(newName) } catch (e: VultiException) { throw ProtocolException("not approved") }
            var held = false // the vault opened in [target] at the end, whose session then holds it
            try {
                val move = !at.isDecoy && target.tag != slot.tag
                // Never over another vault (a phone that still holds two from an earlier version).
                if (move && target.state != null) throw ProtocolException("name in use")
                listener.onRenaming(newName)
                // The steps: the host and this device have joined; the others while the host waits.
                val join = JoinProgress.pairing(state).with(h, hostName).with(state.deviceId, myName)
                listener.onJoin(join)
                send(mapOf("t" to "rename_ready"))
                // The Mac waits for the other phone. Cancel, an error or a lost connection leaves everything as it was.
                var m: JsonObject
                do { m = next() } while (m.type != "rename_commit")
                // The commit comes once every device is ready.
                listener.onJoin(join.allJoined())
                if (move) target.save(slot.state!!.withRecent(slot.recent()))
                // With its partial: the host opens the vault with it at the end.
                send(mapOf("t" to "renamed") + partialField(at))
                do { m = next(cancellable = false) } while (m.type != "rename_done")
                if (move) vaults.retire(slot)
                val opened = openRenamed(at, target, newName, partialOf(m))
                if (opened != null && !at.isDecoy) held = true
                return Outcome.Renamed(newName).also { it.vault = opened }
            } finally {
                if (!held) target.close()
            }
        }

        // ------------------------------------------------------------- rename: host

        /**
         * "Renaming the vault" as the host: every other device of the vault
         * (two, or one in a two-device vault) scans an unlock code in turn and
         * gets `rename_request`; when all are ready, each moves its vault to the
         * new name's slot, then this one. Nothing is written before
         * `rename_commit`. In the decoy vault, and when the new name's slot is
         * the vault's own, the same messages run and nothing is written or removed.
         */
        fun hostRename(at: Located, typed: String): Outcome {
            val newName = try { normalizeVaultName(typed) } catch (e: VultiException) { throw ProtocolException("not a vault name") }
            val slot = at.slot
            val state = slot.state ?: throw ProtocolException("no vault")
            val h = state.deviceId
            val challenge = Vault.fromBytes(state.vault).unlockChallenge()
            // One key operation, under the approval Rename asked for.
            val target = try { vaults.slot(newName) } catch (e: VultiException) { throw ProtocolException("not approved") }
            var held = false // as in [rename]
            try {
                val move = !at.isDecoy && target.tag != slot.tag
                // Never over another vault.
                if (move && target.state != null) throw ProtocolException("name in use")
                val others = try { state.devices() } catch (e: Exception) { state.roster.keys.toList() }.count { it != h }.coerceAtLeast(1)
                var join = JoinProgress.pairing(state).with(h, myName)
                listener.onJoin(join)
                listenForGuests()
                val guests = mutableListOf<Guest>()
                for (step in 1..others) {
                    listener.onRenameQr(step, offer(SessionPurpose.UNLOCK, state.others(), slot.name))
                    val g = acceptGuest()
                    val id = state.idOf(g.session.peerIdentity())
                    if (id == null || id == h) throw ProtocolException("unknown device")
                    if (guests.any { it.id == id }) throw ProtocolException(shown("Scan with your third device"))
                    g.id = id
                    g.send(mapOf("t" to "rename_request", "challenge" to B64.encode(challenge), "name" to newName, "host" to myName))
                    expect(g, "rename_ready")
                    guests += g
                    join = join.with(id, state.names[id])
                    listener.onJoin(join)
                }
                stopHosting()
                listener.onRenameCommitting()
                for (g in guests) g.send(mapOf("t" to "rename_commit"))
                // From here a cancel changes nothing: the others may have written already.
                val partials = guests.map { partialOf(expect(it, "renamed", cancellable = false)) }
                if (move) target.save(state.withRecent(slot.recent()))
                // With this device's partial, so each opens the vault under its new name.
                val done = mapOf("t" to "rename_done") + partialField(at)
                for (g in guests) { try { g.send(done) } catch (_: Exception) {} }
                Thread.sleep(150) // let `rename_done` leave before the connections close
                if (move) vaults.retire(slot)
                var opened: VaultSession? = null
                for (p in partials) { opened = openRenamed(at, target, newName, p); if (opened != null) break }
                if (opened != null && !at.isDecoy) held = true
                return Outcome.Renamed(newName).also { it.vault = opened }
            } finally {
                if (!held) target.close()
            }
        }

        /** [Engine.renameAlone]: the host's last two steps, with no other device. */
        fun renameAlone(at: Located, typed: String): Outcome {
            val newName = try { normalizeVaultName(typed) } catch (e: VultiException) { throw ProtocolException("not a vault name") }
            val slot = at.slot
            val state = slot.state ?: throw ProtocolException("no vault")
            // One key operation, under the approval Rename asked for (in the decoy vault too, so both take the same steps).
            val target = try { vaults.slot(newName) } catch (e: VultiException) { throw ProtocolException("not approved") }
            try {
                val move = !at.isDecoy && target.tag != slot.tag
                // Never over another vault.
                if (move && target.state != null) throw ProtocolException("name in use")
                if (move) {
                    target.save(state.withRecent(slot.recent()))
                    vaults.retire(slot)
                }
                return Outcome.Renamed(newName)
            } finally {
                target.close()
            }
        }

        // -------------------------------------------------------- add device: guest

        /**
         * "Adding a device" on the other device that still has the vault (the
         * survivor, id s), after `add_request` from [h] with this vault's
         * challenge. The host and this device reshare their key shares to 1, 2
         * and 3; the new device takes the lost device's id. Nothing is written
         * before `add_commit`, and in the decoy vault nothing is written at all.
         */
        fun survive(at: Located, state: VaultState, h: Int, hostName: String): Outcome {
            val me = state.deviceId
            if (h == me || h !in 1..3) throw ProtocolException("add_request from this device")
            val lost = 6 - h - me
            listener.onAdding(hostName)
            var join = JoinProgress(newcomer = lost).with(h, hostName).with(me, myName)
            listener.onJoin(join)
            send(mapOf("t" to "add_ready"))

            // 3. The roster: only the lost device's key may change.
            val s = SetupState(Role.SURVIVOR).also { it.myId = me; it.hostId = h }
            pump(s) { s.roster != null }
            val roster = s.roster!!
            // In a two-device vault the new device's id (3) was not in the roster before.
            if (roster.keys != state.roster.keys + lost ||
                !Pins.same(roster.getValue(h), state.roster.getValue(h)) || !Pins.same(roster.getValue(me), state.roster.getValue(me)) ||
                roster.values.map { Pins.deviceOf(it) }.toSet().size != 3) throw ProtocolException("roster mismatch")
            join = join.with(lost, s.rosterNames[lost])
            listener.onJoin(join)

            // 4. Peer link to the new device.
            val peer = peerLink(s, roster)

            // 5. Dealings.
            val participants = byteArrayOf(minOf(h, me).toByte(), maxOf(h, me).toByte())
            val current = KeyShare.fromBytes(state.share)
            val session = ReshareSession(current, participants)
            val myDealing = session.dealing()
            send(mapOf("t" to "dealing", "dealing" to B64.encode(myDealing)))
            pump(s) { s.dealings != null }
            val dealings = s.dealings!!
            if (!dealings.getValue(me).contentEquals(myDealing)) throw ProtocolException("hub changed this device's dealing")

            // 6. Private shares; the new phone's only inside the peer link.
            send(mapOf("t" to "share", "from" to me, "share" to B64.encode(session.shareFor(h.toUByte()))))
            val toPeer = mapOf("t" to "share", "from" to me, "share" to B64.encode(session.shareFor(lost.toUByte())))
            relay(lost, mapOf("t" to "peer", "c" to B64.encode(peer.seal(Json.write(toPeer).toByteArray(Charsets.UTF_8)))))
            pump(s) { s.hubShare != null }
            val mine = mapOf<UByte, ByteArray>(h.toUByte() to s.hubShare!!, me.toUByte() to session.shareFor(me.toUByte()))

            // 7. The new share.
            val share = reshareFinalize(me.toUByte(), current.publicShares(), participants,
                listOf(h, me).sorted().map { dealings.getValue(it) }, mine)
            if (share.deviceId().toInt() != me) throw ProtocolException("key share has the wrong id")
            sendVaultKey(share)

            // 9. Save when the host has. Never in the decoy vault (the host fails the run before this anyway).
            pump(s) { s.commit }
            if (!at.isDecoy) {
                vaults.reshared(at, share.toBytes(), roster)
                join.heard(me)[lost]?.let { at.slot.setName(lost, it) }
                at.slot.setTcs(s.rosterTcs)
            }
            listener.onJoin(join.completed())
            // With its partial: the host opens the vault with it at the end.
            send(mapOf("t" to "saved") + partialField(at))
            pump(s, cancellable = false, by = doneBy()) { s.done }
            conn?.close()
            return Outcome.Added().also { it.vault = openHere(at, s.donePartial) }
        }

        /**
         * "Adding a device" on the new device: answers the host's second code,
         * takes the lost device's id, gets a share from the host and from the
         * other device that has the vault, and saves the vault when the host
         * sends it.
         */
        fun addAsNewPhone(qr: String, at: Located, tailcat: String = ""): Outcome {
            // A phone with no vault, as for setup. Or one that holds a vault under this name
            // ([held]): if that is this very vault (the same vault key, known at step 7), the
            // device takes a new share in place of its own and keeps everything else (it was left
            // behind by a key change). Any other vault there, and the decoy vault, is refused at
            // that same step, so neither run tells which of the two the name found.
            val decoySlot = at.decoy
            val slot = at.slot
            val held = slot.state
            if (held == null && (!at.isEmpty || decoySlot == null)) throw ProtocolException(ALREADY_SET_UP)
            val offer = offerOf(qr)
            // A device that holds a vault takes a share only from a device of that vault: the
            // session is pinned to the identity keys of the roster it has stored, without its own
            // (the decoy slot holds a copy of the roster, so the pin is the same whichever of the
            // two the name found). Nothing a host sends says it holds the vault: whoever knows the
            // vault's public key can deal a share that passes reshareFinalize. A device that missed
            // a roster change is taken back only by a device it still knows. A code from any
            // other host is refused here, before any connection, in the words of every other
            // refusal of a device that holds a vault.
            val known = held?.roster?.values?.filter { !Pins.same(it, identity.publicKey()) }
            if (known != null && known.none { Pins.same(it, offer.identity) }) throw ProtocolException(ALREADY_SET_UP)
            val hub = open(qr, SessionPurpose.RESHARE, known, tailcat = tailcat)
            val hubSession = hub.session
            if (!Pins.same(hubSession.peerIdentity(), offer.identity)) throw ProtocolException("unknown device")
            send(confirmed())

            // 2. The lost device's id.
            val s = SetupState(Role.NEW_PHONE).also { it.hostKey = hubSession.peerIdentity() }
            pump(s) { s.myId != 0 }
            val me = s.myId
            var join = JoinProgress(newcomer = me).with(me, myName)
            listener.onJoin(join)

            // 3. Roster and the key shares as they are now; the roster says which id the host is.
            pump(s) { s.roster != null }
            val roster = s.roster!!
            val h = s.hostId
            val other = s.otherDealer
            // A device that holds a vault refuses only at step 7, whatever is wrong (below).
            if (held == null && !Pins.same(roster.getValue(me), identity.publicKey())) throw ProtocolException("roster has the wrong key for this device")
            // Two keys after a recovery in a two-device vault (the third id has no device).
            if (roster.values.map { Pins.deviceOf(it) }.toSet().size != roster.size) throw ProtocolException("roster keys are not distinct")
            val oldPublic = s.publicShares!!
            join = join.merging(s.rosterNames - me).with(h, null)
            // With the key the run has two steps, the host and this device: the key stands in for the other device, which never joins.
            join = if (s.emergency) join.copy(devices = 2, members = listOf(h, me).sorted()) else join.with(other, null)
            listener.onJoin(join)
            // The vault's records, counted as they arrive, for the steps.
            s.onLogPart = { got, of -> join = join.copy(received = got to of); listener.onJoin(join) }

            // A one-device vault becomes a two-device vault (1, 2 and a new key), in this one step.
            val one = s.oneDevice
            if (held == null && one && !(s.emergency && h == 1 && me == 2 && roster.size == 2)) throw ProtocolException("roster mismatch")

            // 4. Peer link to the other device that has the vault; none with the emergency key,
            // whose share comes from the host.
            if (!s.emergency) peerLink(s, roster)

            // 5-6. Dealings (this device deals nothing), and one share from each.
            pump(s) { s.dealings != null && s.hubShare != null && s.peerShare != null }
            val dealings = s.dealings!!
            val mine = mapOf<UByte, ByteArray>(h.toUByte() to s.hubShare!!, other.toUByte() to s.peerShare!!)

            // 7. This device's share; reshareFinalize checks that it adds up to the vault key in oldPublic.
            val pair = listOf(h, other).sorted()
            val share = (if (one) ::addDeviceFinalize else ::reshareFinalize)(me.toUByte(), oldPublic, byteArrayOf(pair[0].toByte(), pair[1].toByte()),
                pair.map { dealings.getValue(it) }, mine)
            if (share.deviceId().toInt() != me) throw ProtocolException("key share has the wrong id")
            // A device that holds a vault: only this vault, only under its own id with its own
            // identity key there, only from a host that is still at the id it has stored for it,
            // and only a share from a later key change than the one it holds (never an old or a
            // repeated one in place of its own). Every such refusal is made here and nowhere
            // earlier, in the same words, whichever it is: the decoy vault, another vault, a roster
            // that moves this device or the host, a one-device host, an epoch that is not greater. That the new share has the same
            // vault key proves nothing about the host: reshareFinalize checks the dealings against
            // public shares the host itself sent. What says the host holds this vault is the pin
            // above. Never with the key (that host refuses a device it knows).
            if (held != null) {
                val same = !at.isDecoy && decoySlot != null && !s.emergency && !one && held.deviceId == me &&
                    held.roster[me]?.let { Pins.same(it, identity.publicKey()) } == true &&
                    roster[me]?.let { Pins.same(it, identity.publicKey()) } == true &&
                    held.roster[h]?.let { Pins.same(it, hubSession.peerIdentity()) } == true &&
                    try {
                        val mineNow = KeyShare.fromBytes(held.share)
                        mineNow.vaultPublicKey().contentEquals(share.vaultPublicKey()) && share.epoch() > mineNow.epoch()
                    } catch (e: Exception) { false }
                if (!same) throw ProtocolException(ALREADY_SET_UP)
            }
            sendVaultKey(share)

            // 8. The vault: save it, then say so.
            pump(s) { s.vault != null }
            val vaultBytes = s.vault!!
            Vault.fromBytes(vaultBytes).unlockChallenge() // parses and is usable
            val decoyBytes = s.decoy
            if (decoyBytes != null) Vault.fromBytes(decoyBytes).unlockChallenge()
            // A new device that fails from here before it said `saved` removes what it wrote: the other
            // devices never counted it in, and a share of a reshare nobody has opens nothing.
            val wrote = ArrayList<Slot>()
            val noVaultBefore = vaults.noVaultMarked
            try {
            if (held != null) {
                // Rejoin: the slot stays as it is (records, log, Recent, backup mark); only the share and
                // the roster change, in the decoy slot's copy too, and no previous share is kept. The
                // host's `log` parts are not needed: this device has its own log, and the next link
                // brings what it is missing.
                if (!vaultBytes.contentEquals(held.vault)) throw ProtocolException(ALREADY_SET_UP)
                s.logParts.clear()
                vaults.reshared(at, share.toBytes(), roster)
                join.heard(me).forEach { (id, n) -> slot.setName(id, n) }
                slot.setTcs(s.heardTcs(me))
                // A decoy vault this device never had: as on a new device.
                if (decoyBytes != null && decoySlot!!.state == null) decoySlot.save(VaultState(share.toBytes(), roster, decoyBytes, VaultLog().toBytes()))
            } else {
                // (+) on a device that has this vault in its other home: one device is in a vault once.
                if (vaults.inAnotherHome(vaultBytes)) throw ProtocolException(ALREADY_SET_UP)
                // The vault's records from the host, so the vault opens here with its passwords. Parts that do not
                // apply are left out: the next link brings what is missing.
                val log = VaultLog().also { l ->
                    val v = Vault.fromBytes(vaultBytes)
                    for (part in s.logParts) try { l.apply(v, part) } catch (_: Exception) {}
                }.toBytes()
                s.logParts.clear()
                JoinSeam.writing?.invoke(vaults)
                wrote.add(slot)
                slot.save(VaultState(share.toBytes(), roster, vaultBytes, log, join.heard(me), tcs = s.heardTcs(me),
                    keyUnchecked = if (one) share.epoch() else null))
                // A (+) join: this home's vault was never opened here ("Remove this vault" is offered until it is).
                vaults.joined()
                vaults.keepVault(vaultBytes, roster)
                if (decoyBytes != null) { wrote.add(decoySlot!!); decoySlot.save(VaultState(share.toBytes(), roster, decoyBytes, VaultLog().toBytes())) }
            }
            listener.onJoin(join.completed())
            vaults.keepVault(vaultBytes, roster)
            // Said only of what is on disk, read back: a home that went meanwhile (its (+) run was ended) kept nothing.
            if (!vaults.holds(slot)) throw ProtocolException("not saved")
            JoinSeam.saving?.invoke(vaults)
            send(mapOf("t" to "saved") + partialField(at))
            } catch (e: Throwable) {
                if (wrote.isNotEmpty()) try { vaults.unsave(wrote, vaultBytes, noVaultBefore) } catch (_: Throwable) {}
                throw e
            }
            val bare = JoinSeam.saved?.invoke(vaults) == true

            // 10.
            pump(s, cancellable = false, by = doneBy()) { s.done }
            conn?.close()
            val added = Outcome.AddedHere(me)
            added.vault = openHere(at, s.donePartial.takeIf { !bare })
            // 10. A one-device vault: the new key, to show here too. Saved already: a key that
            // does not read is not shown, and the vault says its key is not saved.
            if (one) {
                val key = try { s.doneKey?.let { KeyShare.fromBytes(it) } } catch (e: Exception) { null }
                if (key != null && key.deviceId().toInt() == EMERGENCY_ID && key.vaultPublicKey().contentEquals(share.vaultPublicKey()) &&
                    key.epoch() == share.epoch()) {
                    added.key = key
                    // Opened here, the session holds the slots; locked, the check closes them.
                    added.check = KeyCheck.forSetup(slot, if (added.vault != null) null else at)
                    keepSlots = true
                } else key?.destroy()
            }
            return added
        }

        // --------------------------------------------------------- add device: host

        /**
         * One guest of the Add device host. Its own reader feeds [inbox]; a
         * pump thread opens each frame and either relays it to the other guest
         * (peer link, once [relayTo] is set) or hands it to the main flow.
         */
        inner class Guest(val conn: FrameConnection, val session: SecureSession) {
            private val inbox = LinkedBlockingQueue<Any>()
            private val channel = Channel(conn, session, inbox)
            @Volatile var id = 0
            @Volatile var relayTo: Guest? = null

            fun send(m: JsonObject) = channel.send(m)

            fun start() {
                channel.startReader()
                thread(name = "vulti-guest", isDaemon = true) {
                    while (true) {
                        val e = inbox.take()
                        if (e is Channel.Closed) { events.put(GuestFailed(this, e.error)); return@thread }
                        if (e !is Channel.Frame) continue
                        try {
                            val m = channel.unwrap(e.frame) ?: continue
                            val to = relayTo
                            if (m.type == "relay" && to != null) {
                                if (m.int("to") != to.id) throw ProtocolException("relay to unexpected device")
                                to.send(mapOf("t" to "relay", "from" to id, "m" to m.obj("m")))
                            } else events.put(GuestMsg(this, m))
                        } catch (t: Throwable) {
                            events.put(GuestFailed(this, t)); return@thread
                        }
                    }
                }
            }
        }

        @Volatile private var offered: Offered? = null
        /** Messages that came while the main flow waited for another. */
        private val held = ArrayDeque<GuestMsg>()

        /**
         * Listen on the local port and advertise, and inside the tunnel on
         * [Tailcat.QR_PORT]; each connection is handled by [onConnection] on
         * a thread of its own, whichever way it came.
         */
        private fun acceptOn(onConnection: (FrameConnection) -> Unit) {
            val srv = Tailnet.serverSocket(config.bindAddress)
            server = srv
            // Set only once it started. Starting replaces what an earlier run still advertised.
            synchronized(advertiser) { advertiser.start(myName, srv.localPort); advertisedBy = this }
            thread(name = "vulti-accept", isDaemon = true) {
                while (!srv.isClosed) {
                    val socket = try { srv.accept() } catch (_: Exception) { break }
                    // A peer that has already gone makes this throw; the next one is still served.
                    try { socket.tcpNoDelay = true } catch (_: Exception) { runCatching { socket.close() }; continue }
                    thread(name = "vulti-hello", isDaemon = true) { onConnection(FrameConnection(socket)) }
                }
            }
            tunnel = tc?.serve(Tailcat.QR_PORT, onConnection)
        }

        /** Listen and advertise; each `hello` is checked against the code shown now ([offered]). */
        private fun listenForGuests() = acceptOn { c ->
            try {
                c.setReadTimeout(config.helloTimeoutMs)
                val hello = c.receive()
                val o = offered
                val mine = o != null && hello.type == "hello" && hello["sid"] == o.sid &&
                    synchronized(o) { if (o.taken) false else { o.taken = true; true } }
                if (!mine) {
                    c.send(mapOf("t" to "error", "reason" to "unknown session")); c.close()
                    return@acceptOn
                }
                val result = try {
                    o.initiator.finish(hello.bytes("response"), o.allowed)
                } catch (e: VultiException) {
                    c.send(mapOf("t" to "error", "reason" to "unknown device")); c.close()
                    events.put(HostFailed(if (e is VultiException.UnknownDevice) "unknown device" else describe(e)))
                    return@acceptOn
                }
                c.sendFinish(hello, result.finishMessage)
                c.setReadTimeout(0)
                events.put(Accepted(c, result.session))
            } catch (_: Exception) {
                c.close()
            }
        }

        /**
         * A new code for [purpose]; returns the QR (it carries the vault's
         * name). A code a device that does not know this one may scan
         * (`pair`, `reshare`) also carries this device's tailcat address.
         */
        private fun offer(purpose: SessionPurpose, allowed: List<ByteArray>?, vaultName: String): String {
            val initiator = SessionInitiator(purpose, identity)
            offered = Offered(initiator, hex(readOffer(initiator.qr()).sessionId), allowed)
            return qrFor(initiator.qr(), purpose, vaultName)
        }

        private fun guestError(e: Throwable): Throwable =
            if (e is RemoteError || e is ProtocolException) e else if (isEof(e)) ProtocolException("connection closed") else e

        /** Waits for a guest to answer the code shown. */
        private fun acceptGuest(): Guest {
            while (true) {
                when (val e = events.take()) {
                    is Accepted -> {
                        offered = null
                        return Guest(e.conn, e.session).also { guests.add(it); it.start() }
                    }
                    is HostFailed -> throw ProtocolException(e.reason)
                    is GuestFailed -> throw guestError(e.error)
                    is GuestMsg -> held.addLast(e)
                    Cancel -> throw CancelledException()
                    else -> {}
                }
            }
        }

        /** The next message of [type] from [g]. Either guest failing, or Cancel, ends the run. */
        private fun expect(g: Guest, type: String, cancellable: Boolean = true): JsonObject {
            val i = held.indexOfFirst { it.guest === g && it.m.type == type }
            if (i >= 0) return held.removeAt(i).m
            while (true) {
                when (val e = events.take()) {
                    is GuestMsg -> if (e.guest === g && e.m.type == type) return e.m else held.addLast(e)
                    is GuestFailed -> throw guestError(e.error)
                    is HostFailed -> {} // a stray scan of a code no longer shown
                    Cancel -> if (cancellable) throw CancelledException()
                    else -> {}
                }
            }
        }

        /**
         * A key change after its commit (Export emergency key, Add device): `saved` from every
         * guest in [sent], in any order, [onSaved] for each as it comes (its id and its message,
         * which carries its partial). A guest that fails is
         * not waited for, and does not end the wait for the others (nor does a guest not in
         * [byId]). Cancel is ignored: this device has saved. The wait ends after
         * [EngineConfig.savedTimeoutMs] in any case: a guest whose connection is open but
         * silent has not confirmed. Returns the guests that did not confirm, in id order.
         */
        private fun awaitSaved(byId: Map<Int, Guest>, sent: Set<Int>, onSaved: (Int, JsonObject) -> Unit): List<Int> {
            val waiting = sent.toMutableSet()
            val saved = mutableSetOf<Int>()
            fun idOf(g: Any) = byId.entries.firstOrNull { it.value === g }?.key
            fun got(id: Int, m: JsonObject) { waiting -= id; saved += id; onSaved(id, m) }
            for (id in sent) {
                val i = held.indexOfFirst { it.guest === byId[id] && it.m.type == "saved" }
                if (i >= 0) got(id, held.removeAt(i).m)
            }
            val end = System.currentTimeMillis() + config.savedTimeoutMs
            while (waiting.isNotEmpty()) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) break
                when (val e = events.poll(left, TimeUnit.MILLISECONDS)) {
                    is GuestMsg -> {
                        val id = idOf(e.guest)
                        if (id != null && id in waiting && e.m.type == "saved") got(id, e.m) else held.addLast(e)
                    }
                    is GuestFailed -> idOf(e.guest)?.let { waiting -= it }
                    else -> {}
                }
            }
            // Only a guest whose `saved` came is confirmed.
            return byId.keys.filter { it !in saved }
        }

        private fun idJson(m: Map<Int, ByteArray>) = m.entries.associate { it.key.toString() to B64.encode(it.value) }

        /**
         * "Adding a device", host (id h): the other device that has the vault
         * scans an unlock code (id s), then the new device scans a reshare
         * code and takes the third id. The host and s reshare their key shares
         * to 1, 2 and 3. In the decoy vault steps 1-7 run the same, then the
         * run fails and nothing is saved anywhere.
         */
        fun hostAddDevice(at: Located, emergency: KeyShare?): Outcome {
            val state = at.slot.state ?: throw ProtocolException("no vault")
            val h = state.deviceId
            var join = JoinProgress().with(h, myName)
            listener.onJoin(join)
            if (emergency != null) return hostAddWithKey(at, state, emergency)
            listenForGuests()

            // 1. The other device that still has the vault: an unlock session.
            listener.onAddQr(1, offer(SessionPurpose.UNLOCK, state.others(), at.slot.name))
            val gS = acceptGuest()
            val s = state.idOf(gS.session.peerIdentity())
            if (s == null || s == h) throw ProtocolException("unknown device")
            gS.id = s
            val lost = 6 - h - s
            join = join.with(s, state.names[s]).copy(newcomer = lost)
            listener.onJoin(join)
            val vault = Vault.fromBytes(state.vault)
            gS.send(mapOf("t" to "add_request", "challenge" to B64.encode(vault.unlockChallenge()), "host" to myName) + tcField())
            expect(gS, "add_ready")

            // 2. The new device: unpinned, like setup.
            listener.onAddQr(2, offer(SessionPurpose.RESHARE, null, at.slot.name))
            val gN = acceptGuest()
            stopHosting()
            val confirmed = expect(gN, "confirmed")
            val newKey = gN.session.peerIdentity()
            if (Pins.same(newKey, identity.publicKey()) || Pins.same(newKey, state.roster.getValue(s))) {
                throw ProtocolException(shown("Scan with the new device"))
            }
            gN.id = lost
            gN.send(mapOf("t" to "assigned", "device_id" to lost))
            listener.onAddWorking()
            join = join.with(lost, confirmed["name"] as? String)
            val newTc = Tailcat.parse(confirmed["tc"])
            listener.onJoin(join)

            // 3. The new roster and the key shares as they are now. From here
            // the guests' relayed messages go straight to each other (step 4).
            val roster = state.roster + (lost to newKey)
            val current = KeyShare.fromBytes(state.share)
            val oldPublic = current.publicShares()
            gS.relayTo = gN
            gN.relayTo = gS
            // The addresses as for names: never the lost device's.
            val knownTcs = state.tcs.filterKeys { it != lost && it in roster.keys } + (newTc?.let { mapOf(lost to it) } ?: emptyMap())
            val rosterMsg = mapOf("t" to "roster", "devices" to idJson(roster), "public_shares" to B64.encode(oldPublic),
                "names" to JoinProgress.wire(join.joined)) + tcsField(knownTcs, h)
            gS.send(rosterMsg); gN.send(rosterMsg)

            // 5. Dealings: the host's and the other device's.
            val pair = listOf(h, s).sorted()
            val participants = byteArrayOf(pair[0].toByte(), pair[1].toByte())
            val me = ReshareSession(current, participants)
            val dealings = mapOf(h to me.dealing(), s to expect(gS, "dealing").bytes("dealing"))
            val dealingsMsg = mapOf("t" to "dealings", "dealings" to idJson(dealings))
            gS.send(dealingsMsg); gN.send(dealingsMsg)

            // 6. Private shares; the other device's for the new one only over the peer link.
            gS.send(mapOf("t" to "share", "from" to h, "share" to B64.encode(me.shareFor(s.toUByte()))))
            gN.send(mapOf("t" to "share", "from" to h, "share" to B64.encode(me.shareFor(lost.toUByte()))))
            val fromS = expect(gS, "share")
            if (fromS.int("from") != s) throw ProtocolException("share from the wrong device")
            val mine = mapOf<UByte, ByteArray>(h.toUByte() to me.shareFor(h.toUByte()), s.toUByte() to fromS.bytes("share"))

            // 7. New shares; all three must have the same vault key.
            val share = reshareFinalize(h.toUByte(), oldPublic, participants, pair.map { dealings.getValue(it) }, mine)
            val key = share.vaultPublicKey()
            if (!key.contentEquals(current.vaultPublicKey())) throw ProtocolException("vault key mismatch")
            for (g in listOf(gS, gN)) {
                if (!expect(g, "ready").bytes("vault_key").contentEquals(key)) throw ProtocolException("vault key mismatch")
            }
            gS.relayTo = null; gN.relayTo = null

            // The decoy vault ends here: nothing is saved anywhere.
            if (at.isDecoy) throw ProtocolException(shown("Could not add the device"))

            // 8. The new device saves first: until the host saves, nothing that works changed.
            sendLog(gN, state)
            val vaultMsg = mutableMapOf<String, Any?>("t" to "vault", "vault" to B64.encode(state.vault))
            at.decoy?.state?.vault?.let { vaultMsg["decoy"] = B64.encode(it) }
            gN.send(vaultMsg)
            val newSaved = expect(gN, "saved")

            // 9. The host, then the other device. From here the host and the new device unlock together.
            // The share replaced here is kept as the previous one until the other device says it
            // saved: one the commit never reached still unlocks with this device.
            vaults.reshared(at, share.toBytes(), roster, pending = setOf(s))
            join.heard(h)[lost]?.let { at.slot.setName(lost, it) }
            at.slot.setTc(lost, newTc)
            listener.onJoin(join.completed())
            // Not cancellable, and not without end: a survivor that does not answer (its connection
            // lost, or open and silent) has not confirmed. This device and the new one have saved
            // and unlock together, so the new device still gets its `done` (with this device's
            // partial, from the share just saved: it opens the vault there); this device keeps its
            // previous share, with which the survivor still unlocks, and says who to bring back.
            val sent = try { gS.send(mapOf("t" to "add_commit")); true } catch (_: Exception) { false }
            var survivorSaved: JsonObject? = null
            if (awaitSaved(mapOf(s to gS), if (sent) setOf(s) else emptySet()) { id, m -> survivorSaved = m; vaults.confirmed(at, id) }.isNotEmpty()) {
                try { gN.send(mapOf("t" to "done") + partialField(at)) } catch (_: Exception) {}
                throw ProtocolException(survivorNotConfirmed(state.names[s] ?: roleName(s)))
            }

            // 10. With this device's partial: both open the vault, and so does this one with either of theirs.
            val done = mapOf("t" to "done") + partialField(at)
            for (g in listOf(gS, gN)) { try { g.send(done) } catch (_: Exception) {} }
            Thread.sleep(200) // let `done` leave before the connections close
            return Outcome.AddedDevice(lost).also { a ->
                a.vault = openHere(at, survivorSaved?.let { partialOf(it) }) ?: openHere(at, partialOf(newSaved))
            }
        }

        // ------------------------------------------------------ emergency key

        /**
         * "Add device with the emergency key", host: the emergency share is
         * the second participant (id 4). Only the new device scans; it takes
         * the lower of the two ids that are not this device's.
         */
        private fun hostAddWithKey(at: Located, state: VaultState, emergency: KeyShare): Outcome {
            val h = state.deviceId
            // 4, or 5: a one-device vault opened with its picture key.
            val k = emergency.deviceId().toInt()
            if (k != EMERGENCY_ID && k != SPARE_ID) throw ProtocolException("not the emergency key")
            val lost = (1..3).first { it != h }
            // The steps: this device and the new one; the key stands in for the other device.
            var join = JoinProgress(devices = 2, members = listOf(h, lost).sorted(), newcomer = lost).with(h, myName)
            listener.onJoin(join)
            listenForGuests()
            listener.onAddQr(2, offer(SessionPurpose.RESHARE, null, at.slot.name))
            val gN = acceptGuest()
            stopHosting()
            val confirmed = expect(gN, "confirmed")
            val newTc = Tailcat.parse(confirmed["tc"])
            val newKey = gN.session.peerIdentity()
            if (Pins.same(newKey, identity.publicKey()) || state.roster.values.any { Pins.same(it, newKey) }) {
                throw ProtocolException(shown("Scan with the new device"))
            }
            gN.id = lost
            gN.send(mapOf("t" to "assigned", "device_id" to lost))
            join = join.with(lost, confirmed["name"] as? String)
            listener.onJoin(join)
            listener.onAddWorking()

            val roster = state.roster + (lost to newKey)
            val current = KeyShare.fromBytes(state.share)
            val oldPublic = current.publicShares()
            // A one-device vault: the new set is a two-device vault's, 1, 2 and a new key 4 (SPEC.md 6.27).
            val one = current.isOneDevice()
            gN.send(mapOf("t" to "roster", "devices" to idJson(roster), "public_shares" to B64.encode(oldPublic), "emergency" to true) +
                (if (k != EMERGENCY_ID) mapOf("key_id" to k) else emptyMap()) + (if (one) mapOf("one_device" to true) else emptyMap()) +
                tcsField(state.tcs.filterKeys { it != lost && it in roster.keys }, h))

            // 5-6. Both dealers are here: this device and the emergency key.
            val participants = byteArrayOf(h.toByte(), k.toByte())
            val me = ReshareSession(current, participants)
            val em = ReshareSession(emergency, participants)
            val dealings = mapOf(h to me.dealing(), k to em.dealing())
            gN.send(mapOf("t" to "dealings", "dealings" to idJson(dealings)))
            gN.send(mapOf("t" to "share", "from" to h, "share" to B64.encode(me.shareFor(lost.toUByte()))))
            gN.send(mapOf("t" to "share", "from" to k, "share" to B64.encode(em.shareFor(lost.toUByte()))))
            // 7. This device's share, and with one device the new key's (4), in memory only.
            fun finalize(id: Int): KeyShare {
                val shares = mapOf<UByte, ByteArray>(h.toUByte() to me.shareFor(id.toUByte()), k.toUByte() to em.shareFor(id.toUByte()))
                val ds = listOf(h, k).sorted().map { dealings.getValue(it) }
                return if (one) addDeviceFinalize(id.toUByte(), oldPublic, participants, ds, shares)
                       else reshareFinalize(id.toUByte(), oldPublic, participants, ds, shares)
            }
            val share = finalize(h)
            val made = if (one) finalize(EMERGENCY_ID) else null
            val key = share.vaultPublicKey()
            if (!key.contentEquals(current.vaultPublicKey()) || made?.vaultPublicKey()?.contentEquals(key) == false) {
                made?.destroy()
                throw ProtocolException("vault key mismatch")
            }
            if (!expect(gN, "ready").bytes("vault_key").contentEquals(key)) throw ProtocolException("vault key mismatch")

            if (at.isDecoy) throw ProtocolException(shown("Could not add the device"))

            // 8-10. No survivor to commit.
            val vaultMsg = mutableMapOf<String, Any?>("t" to "vault", "vault" to B64.encode(state.vault))
            at.decoy?.state?.vault?.let { vaultMsg["decoy"] = B64.encode(it) }
            sendLog(gN, state)
            gN.send(vaultMsg)
            val newSaved = expect(gN, "saved")
            // A one-device vault: the new key goes to the new device too, which shows
            // it as well; neither has checked it yet.
            vaults.reshared(at, share.toBytes(), roster, if (one) share.epoch() else null)
            at.slot.setTc(lost, newTc)
            try { gN.send(mapOf("t" to "done") + (made?.let { mapOf("key" to B64.encode(it.toBytes())) } ?: emptyMap()) +
                partialField(at)) } catch (_: Exception) {}
            listener.onJoin(join.completed())
            Thread.sleep(200)
            val added = Outcome.AddedDevice(lost)
            added.vault = openHere(at, partialOf(newSaved))
            if (made != null) {
                added.key = made
                added.check = KeyCheck(at.slot, null, if (added.vault != null) null else at)
                keepSlots = true
            }
            return added
        }

        /**
         * "Exporting (all your devices)", host. The devices of the vault deal
         * (`participants`: the roster's ids that hold a share): three, or two
         * in a two-device vault, which then ends with the check and saves the
         * "key not checked" flag at the new epoch. In the decoy vault the same
         * messages run, nothing is saved and the key is a share of nothing.
         */
        fun hostEmergency(at: Located, passphrase: String?): Outcome {
            val state = at.slot.state ?: throw ProtocolException("no vault")
            val h = state.deviceId
            val name = at.slot.name
            val vault = Vault.fromBytes(state.vault)
            val challenge = vault.unlockChallenge()
            val participants = state.devices()
            if (h !in participants || participants.size < 2) throw ProtocolException("unknown device")
            val two = participants.size == 2
            var join = JoinProgress.pairing(state).with(h, myName)
            listener.onJoin(join)
            listenForGuests()
            val byId = sortedMapOf<Int, Guest>()
            for (step in 1 until participants.size) {
                listener.onEmergencyQr(step, offer(SessionPurpose.UNLOCK, state.others(), name))
                val g = acceptGuest()
                val id = state.idOf(g.session.peerIdentity())
                if (id == null || id == h || id !in participants) throw ProtocolException("unknown device")
                if (id in byId) throw ProtocolException(shown("Scan with your third device"))
                g.id = id
                g.send(mapOf("t" to "emergency_request", "challenge" to B64.encode(challenge), "host" to myName))
                expect(g, "emergency_ready")
                byId[id] = g
                join = join.with(id, state.names[id])
                listener.onJoin(join)
            }
            stopHosting()
            listener.onEmergencyWorking()

            // 2. Every device deals; this one to 1, 2, 3 and 4.
            val current = KeyShare.fromBytes(state.share)
            val oldPublic = current.publicShares()
            for (g in byId.values) g.send(mapOf("t" to "emergency_deal", "public_shares" to B64.encode(oldPublic), "participants" to participants))
            val all = ByteArray(participants.size) { participants[it].toByte() }
            val members = emergencyMembers(all).map { it.toInt() and 0xff }
            val me = ReshareSession(current, all)
            val dealings = sortedMapOf(h to me.dealing())
            val sharesFrom = mutableMapOf(h to members.associateWith { me.shareFor(it.toUByte()) })
            for ((id, g) in byId) {
                val m = expect(g, "dealing")
                dealings[id] = m.bytes("dealing")
                sharesFrom[id] = idMap(m.obj("shares"), members.toSet() - id)
            }

            // 3. Each guest gets the dealings and the shares for it from the other dealers.
            for ((id, g) in byId) {
                val forIt = (participants.toSet() - id).associateWith { d -> sharesFrom.getValue(d).getValue(id) }
                g.send(mapOf("t" to "dealings", "dealings" to idJson(dealings), "shares" to idJson(forIt)))
            }
            val key = current.vaultPublicKey()
            for (g in byId.values) {
                if (!expect(g, "ready").bytes("vault_key").contentEquals(key)) throw ProtocolException("vault key mismatch")
            }
            fun finalize(id: Int) = emergencyFinalize(id.toUByte(), oldPublic, all, dealings.values.toList(),
                sharesFrom.mapKeys { it.key.toUByte() }.mapValues { it.value.getValue(id) })
            // The key, before anything is saved anywhere: a QR under the
            // passphrase, or with none ([passphrase] null) a picture.
            // A picture key: the key's share sealed under it, which every
            // device keeps with its own (SPEC.md 6.18); the decoy vault sends
            // random bytes of the same length.
            var newShare: KeyShare? = null
            var emergency: KeyShare? = null
            if (!at.isDecoy) {
                val s = finalize(h)
                if (!s.vaultPublicKey().contentEquals(key)) throw ProtocolException("vault key mismatch")
                newShare = s
                emergency = finalize(EMERGENCY_ID)
            }
            val commit = mutableMapOf<String, Any>("t" to "emergency_commit")
            var decoyPicture: HiddenPicture? = null
            val made: Outcome
            if (passphrase != null) {
                made = Outcome.EmergencyKeyMade(emergency?.let { sealEmergencyKey(it, passphrase, name) }
                    ?: decoyEmergencyKey(current.epoch() + 1u, passphrase, name))
            } else {
                // The decoy vault: a picture key of the same kind, sealing nothing.
                val picture = if (emergency == null) HiddenPicture.decoy() else HiddenPicture()
                val sealed = emergency?.let { picture.seal(it) } ?: Emergency.decoySealed()
                commit["sealed_key"] = B64.encode(sealed)
                newShare = newShare?.withSealedKey(sealed)
                if (emergency == null) decoyPicture = picture
                made = Outcome.EmergencyPictureMade(picture)
            }

            // 4-5. The guests save on the commit, and this device saves at once (with two devices with the
            // flag at the new epoch), before waiting for their answers: a cancel can no longer leave the
            // guests on the new key and this device on the old one. A guest the commit reached may save:
            // this device too, if any.
            val sent = byId.filter { (_, g) -> try { g.send(commit); true } catch (_: Exception) { false } }
            if (sent.isEmpty()) throw ProtocolException("cancelled")
            // The share replaced here is kept as the previous one until every guest says it saved:
            // a guest the commit never reached still unlocks with this device.
            newShare?.let { vaults.reshared(at, it.toBytes(), state.roster, if (two) it.epoch() else null, pending = byId.keys.toSet()) }
            // Only a share that was made has a previous one to stop keeping: the decoy vault saved
            // nothing, and its slot's copy of the real vault's previous share stays as it is.
            // Each `saved` carries that guest's partial: this device opens the vault with one at the end.
            val partials = mutableListOf<ByteArray?>()
            val unconfirmed = awaitSaved(byId, sent.keys) { id, m -> partials += partialOf(m); if (newShare != null) vaults.confirmed(at, id) }
            // A guest that did not confirm does not end the run: this device and every guest that
            // saved hold the new key, so the key that was made is the vault's and is shown all the
            // same, with who did not confirm ([notConfirmed]). Those that saved are told that not
            // every device did (`"all": false`): they keep their previous share, as this device does.
            // `done` goes only to the guests that said `saved`; the others' connections end with "not confirmed".
            val silent = unconfirmed.takeIf { it.isNotEmpty() }?.let { ids -> namedTogether(ids.map { id -> state.names[id] ?: roleName(id) }) }
            val several = unconfirmed.size > 1
            val confirmed = byId.filterKeys { it !in unconfirmed }.values
            for (id in unconfirmed) byId.getValue(id).let { g ->
                try { g.send(mapOf("t" to "error", "reason" to NOT_CONFIRMED_WIRE)) } catch (_: Exception) {}
                g.conn.close()
            }
            // Every device that took part shows the key too: the QR code, or
            // the picture key, whose connections then stay open ("The picture
            // on every device"); in the decoy vault, its decoy picture key.
            // With this device's partial (from the share saved above, never the previous one), so
            // each guest that saved opens the vault at the end; a guest that did not stays locked.
            val done = mutableMapOf<String, Any?>("t" to "done").apply { putAll(partialField(at)) }
            if (silent != null) done["all"] = false
            if (made is Outcome.EmergencyKeyMade) done["key"] = mapOf("qr" to made.qr)
            if (made is Outcome.EmergencyPictureMade) done["picture_key"] = B64.encode(made.picture.bytes())
            for (g in confirmed) { try { g.send(done) } catch (_: Exception) {} }
            Thread.sleep(200)
            val link = if (made is Outcome.EmergencyPictureMade) hostPictureLink(confirmed, made.picture, setup = false) else null
            // The vault, opened here with the partial of a guest that saved; its session then holds the slots.
            var opened: VaultSession? = null
            for (p in partials) { opened = openHere(at, p); if (opened != null) break }
            // Two devices: the key screens end with the check, which keeps the slots open until it is closed.
            val check = if (two) KeyCheck(at.slot, if (at.isDecoy) current.epoch() + 1u else null, if (opened != null) null else at, decoyPicture)
                .also { keepSlots = true } else null
            return when (made) {
                is Outcome.EmergencyKeyMade -> Outcome.EmergencyKeyMade(made.qr, check, silent, several)
                is Outcome.EmergencyPictureMade -> Outcome.EmergencyPictureMade(made.picture, check, link, silent, several)
                else -> made
            }.also { if (it is Outcome.EmergencyKeyMade) it.vault = opened else if (it is Outcome.EmergencyPictureMade) it.vault = opened }
        }

        /** "Exporting", on another device of the vault, after `emergency_request` from [h]. */
        fun emergencyGuest(at: Located, state: VaultState, h: Int, hostName: String): Outcome {
            val me = state.deviceId
            listener.onMakingKey(hostName)
            // The steps: the host and this device have joined; the others while the host waits.
            val join = JoinProgress.pairing(state).with(h, hostName).with(me, myName)
            listener.onJoin(join)
            send(mapOf("t" to "emergency_ready"))
            var m: JsonObject
            do { m = next() } while (m.type != "emergency_deal")
            // The deal comes once every device has scanned.
            listener.onJoin(join.allJoined())
            val current = KeyShare.fromBytes(state.share)
            val pub = current.publicShares()
            if (!m.bytes("public_shares").contentEquals(pub)) throw ProtocolException("key shares differ")
            // Who deals: every device of the vault (absent: an older host, all three).
            val participants = (m["participants"] as? List<*>)?.map { (it as? Number)?.toInt() ?: throw ProtocolException("bad participants") }?.sorted()
                ?: listOf(1, 2, 3)
            val held = current.members().map { it.toInt() and 0xff }.toSet()
            if (participants.size < 2 || participants.toSet().size != participants.size || !participants.all { it in 1..3 && it in held } ||
                me !in participants || h !in participants) throw ProtocolException("bad participants")
            val all = ByteArray(participants.size) { participants[it].toByte() }
            val members = emergencyMembers(all).map { it.toInt() and 0xff }
            val session = ReshareSession(current, all)
            val myDealing = session.dealing()
            send(mapOf("t" to "dealing", "dealing" to B64.encode(myDealing),
                "shares" to idJson((members.toSet() - me).associateWith { session.shareFor(it.toUByte()) })))
            do { m = next() } while (m.type != "dealings")
            val dealings = idMap(m.obj("dealings"), participants.toSet())
            if (!dealings.getValue(me).contentEquals(myDealing)) throw ProtocolException("hub changed this device's dealing")
            val mine = idMap(m.obj("shares"), participants.toSet() - me) + (me to session.shareFor(me.toUByte()))
            val share = emergencyFinalize(me.toUByte(), pub, all, participants.map { dealings.getValue(it) },
                mine.mapKeys { it.key.toUByte() })
            if (share.deviceId().toInt() != me) throw ProtocolException("key share has the wrong id")
            sendVaultKey(share)
            do { m = next() } while (m.type != "emergency_commit")
            // A picture key: the key's share sealed under it, kept with this one.
            val kept = if (m["sealed_key"] != null) share.withSealedKey(m.bytes("sealed_key")) else share
            // The share replaced here is kept as the previous one until the host's `done` says
            // every device saved: until then any other device may still be on the old key.
            if (!at.isDecoy) vaults.reshared(at, kept.toBytes(), state.roster, pending = state.devices().toSet() - me)
            // With its partial (from the share just saved): the host opens the vault with it at the end.
            send(mapOf("t" to "saved") + partialField(at))
            val by = doneBy()
            do { m = next(cancellable = false, until = by) } while (m.type != "done")
            // `"all": false`: a device did not confirm. The previous share and its pending set stay
            // as they are (who it was is not said); the key in `done` is shown all the same.
            if (m["all"] != false) vaults.dropPrev(at)
            // The host's partial: the vault opens here too (none from an older host: left locked).
            val opened = openHere(at, partialOf(m))
            // The picture key the host made: the same picture choice here, the
            // connection kept open ("The picture on every device"). In a
            // two-device vault the run ends with the check if the picture is
            // made here (the decoy's passes for this picture key).
            val picture = if (m["picture_key"] == null) null else try { HiddenPicture.fromBytes(m.bytes("picture_key")) } catch (e: Exception) { null }
            if (picture != null) {
                val check = if (participants.size == 2) {
                    keepSlots = true
                    KeyCheck(at.slot, if (at.isDecoy) current.epoch() + 1u else null, if (opened != null) null else at, if (at.isDecoy) picture else null)
                } else null
                return Outcome.EmergencyPictureMade(picture, check, guestPictureLink(picture, setup = false, hostName = hostName))
                    .also { it.vault = opened }
            }
            conn?.close()
            // The QR code the host made, to show here too (with no check: the
            // host runs that). None from an older host, or one that does not
            // read: saved already, so the tick.
            val shown = handedKey(m["key"])
            if (shown is Outcome.EmergencyKeyMade) { shown.vault = opened; return shown }
            opened?.lock()
            return Outcome.EmergencyMade
        }

        private fun handedKey(key: Any?): Outcome? = try {
            @Suppress("UNCHECKED_CAST") val k = key as? JsonObject
            val qr = k?.get("qr") as? String
            when {
                k == null -> null
                qr != null && isEmergencyKey(qr) -> Outcome.EmergencyKeyMade(qr)
                // A picture key is shown on the host only.
                else -> null
            }
        } catch (e: Exception) { null }

        // ------------------------------------------------------------- setup: host

        /** "Setup" as the host (id 1), with one guest (two devices: members 1, 2, 4) or two. */
        fun hostSetup(at: Located, devices: Int): Outcome {
            val decoySlot = at.decoy
            if (!at.isEmpty || decoySlot == null) throw ProtocolException("already set up")
            if (devices != 2 && devices != 3) throw ProtocolException("bad device count")
            val two = devices == 2
            val slot = at.slot
            val setupId = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
            val me = if (two) SetupSession.twoDevices(1u, setupId) else SetupSession(1u, setupId)
            // Two devices: the emergency key's session (id 4), in memory only.
            val key = if (two) SetupSession.twoDevices(EMERGENCY_ID.toUByte(), setupId) else null
            // This device's identity as the others pin it (P-256 and ML-DSA).
            val myKey = ownIdentity(identity)
            var join = JoinProgress(devices = if (two) 2 else 3).with(1, myName)
            listener.onJoin(join)
            listenForGuests()

            // 1-3. The guests, in turn: ids 2 (and 3).
            val joined = mutableListOf<Guest>()
            val tcs = mutableMapOf<Int, String>()
            for (id in 2..devices) {
                listener.onSetupQr(id - 1, devices, offer(SessionPurpose.PAIR, null, slot.name))
                val g = acceptGuest()
                val confirmed = expect(g, "confirmed")
                val peer = g.session.peerIdentity()
                if (Pins.same(peer, myKey) || joined.any { Pins.same(it.session.peerIdentity(), peer) }) {
                    throw ProtocolException("device already paired")
                }
                g.id = id
                join = join.with(id, confirmed["name"] as? String)
                Tailcat.parse(confirmed["tc"])?.let { tcs[id] = it }
                g.send(mapOf("t" to "assigned", "device_id" to id, "setup_id" to B64.encode(setupId),
                    "names" to JoinProgress.wire(join.joined)) + (if (two) mapOf("devices" to 2) else emptyMap()) + tcsField(tcs, 1))
                listener.onJoin(join)
                joined += g
            }
            // Advertised only while a code is shown.
            stopHosting()
            listener.onSetupCreating()

            // 4. Roster; with three devices the guests' relayed peer link goes straight through (5-7, 9).
            val roster = mapOf(1 to myKey) + joined.associate { it.id to it.session.peerIdentity() }
            if (!two) { joined[0].relayTo = joined[1]; joined[1].relayTo = joined[0] }
            val rosterMsg = mapOf("t" to "roster", "devices" to idJson(roster), "names" to JoinProgress.wire(join.joined)) +
                (if (two) mapOf("members" to listOf(1, 2, EMERGENCY_ID)) else emptyMap()) + tcsField(tcs, 1)
            joined.forEach { it.send(rosterMsg) }

            // 8. Dealings. A device too old for two devices answers as for three and fails at the roster.
            val dealings = sortedMapOf(1 to me.dealing())
            if (key != null) dealings[EMERGENCY_ID] = key.dealing()
            for (g in joined) {
                dealings[g.id] = try {
                    expect(g, "dealing").bytes("dealing")
                } catch (e: RemoteError) {
                    if (two) throw ProtocolException(UPDATE_OTHER_DEVICE) else throw e
                }
            }
            val dealingsMsg = mapOf("t" to "dealings", "dealings" to idJson(dealings))
            joined.forEach { it.send(dealingsMsg) }

            // 9. Private shares, host <-> each guest; with two devices the key's too.
            for (g in joined) {
                g.send(mapOf("t" to "share", "from" to 1, "share" to B64.encode(me.shareFor(g.id.toUByte()))))
                if (key != null) g.send(mapOf("t" to "share", "from" to EMERGENCY_ID, "share" to B64.encode(key.shareFor(g.id.toUByte()))))
            }
            val mine = mutableMapOf<UByte, ByteArray>(1u.toUByte() to me.shareFor(1u))
            val keys = mutableMapOf<UByte, ByteArray>()
            if (key != null) {
                mine[EMERGENCY_ID.toUByte()] = key.shareFor(1u)
                keys[EMERGENCY_ID.toUByte()] = key.shareFor(EMERGENCY_ID.toUByte())
                keys[1u.toUByte()] = me.shareFor(EMERGENCY_ID.toUByte())
            }
            for (g in joined) {
                repeat(if (two) 2 else 1) {
                    val m = expect(g, "share")
                    if (m.int("from") != g.id) throw ProtocolException("share from the wrong device")
                    // A `share` with no `to` is for the receiver.
                    val to = (m["to"] as? Number)?.toInt() ?: 1
                    val into = when {
                        to == 1 && !mine.containsKey(g.id.toUByte()) -> mine
                        two && to == EMERGENCY_ID && !keys.containsKey(g.id.toUByte()) -> keys
                        else -> throw ProtocolException("unexpected share")
                    }
                    into[g.id.toUByte()] = m.bytes("share")
                }
            }

            // 10. Every device must have the same vault key.
            val dealt = me.finalize(dealings.values.toList(), mine)
            val keyShare = key?.finalize(dealings.values.toList(), keys)
            val vaultKey = dealt.vaultPublicKey()
            if (keyShare != null && !keyShare.vaultPublicKey().contentEquals(vaultKey)) throw ProtocolException("vault key mismatch")
            // Two devices: a picture key, should the user pick a picture; each
            // device keeps the key's share sealed under it (SPEC.md 6.18).
            val picture = keyShare?.let { HiddenPicture() }
            val share = if (picture != null) dealt.withSealedKey(picture.seal(keyShare)) else dealt
            for (g in joined) {
                if (!expect(g, "ready").bytes("vault_key").contentEquals(vaultKey)) throw ProtocolException("vault key mismatch")
            }
            joined.forEach { it.relayTo = null }

            // 11. The vault, its decoy vault, and the decoy's record (no ids) in the new log.
            try {
                val created = createVaultUnlocked(share)
                val vault = created.vault
                val decoy = created.unlocked.createDecoy(share)
                val log = VaultLog()
                val t = nowSeconds().toULong()
                log.add(created.unlocked.sealEntry(vault, decoyEntry(DecoyState(decoy.toBytes(), emptyList(), t, t))))
                val vaultBytes = vault.toBytes()
                val vaultMsg = mapOf("t" to "vault", "vault" to B64.encode(vaultBytes), "decoy" to B64.encode(decoy.toBytes()))
                joined.forEach { it.send(vaultMsg) }

                // 12. `done` (with two devices carrying the key's share, so the guest can show the key too),
                // then save: the vault (with two devices the "key not checked" flag), and the decoy vault.
                // With three, the host's partial unlock instead, so each guest opens the vault too.
                val done = if (keyShare != null) mapOf("t" to "done", "key" to B64.encode(keyShare.toBytes()),
                        "picture_key" to B64.encode(picture!!.bytes()))
                    else mapOf("t" to "done", "partial" to B64.encode(share.partialUnlock(vault.unlockChallenge())))
                joined.forEach { it.send(done) }
                slot.save(VaultState(share.toBytes(), roster, vaultBytes, log.toBytes(), join.heard(1),
                    keyUnchecked = if (two) share.epoch() else null, tcs = tcs.toMap()))
                vaults.keepVault(vaultBytes, roster)
                decoySlot.save(VaultState(share.toBytes(), roster, decoy.toBytes(), VaultLog().toBytes()))
                listener.onJoin(join.completed())
                Thread.sleep(150) // let `done` leave before the connections close
                val session = VaultSession(vault, log, created.unlocked, slot, vaults.blobs, decoySlot, activity = vaults)
                // No link to wait for: ready at once, as after a recovery.
                session.ensureReady()
                // Two devices: the connection stays open through the key screens ("The picture on every device").
                return Outcome.SetupHosted(session, keyShare, if (two) KeyCheck.forSetup(slot) else null, picture,
                    picture?.let { hostPictureLink(joined, it, setup = true) })
            } catch (e: Throwable) {
                keyShare?.destroy()
                throw e
            }
        }

        // ------------------------------------------------------------ unlock: host

        fun host(at: Located): Outcome {
            val slot = at.slot
            val state = slot.state ?: throw ProtocolException("no vault")
            val initiator = SessionInitiator(SessionPurpose.UNLOCK, identity)
            // Unpinned handshake, checked before `finish` leaves: a device of the vault as pinned, or
            // one whose ML-DSA key changed (refreshed at this unlock). Anyone else gets `error`.
            val admits = { peer: ByteArray ->
                val id = state.idOf(peer)
                id != null && id != state.deviceId &&
                    (state.roster[id]?.contentEquals(peer) == true || Repin.changed(state.roster, id, peer))
            }
            val ch = listen(initiator, null, qrFor(initiator.qr(), SessionPurpose.UNLOCK, slot.name), admits)
            val peer = ch.session.peerIdentity()
            val peerId = state.idOf(peer)
            if (peerId == null || !admits(peer)) throw ProtocolException("unknown device")
            listener.onGuestConnected()

            val vault = Vault.fromBytes(state.vault)
            val challenge = vault.unlockChallenge()
            send(mapOf("t" to "unlock_request", "challenge" to B64.encode(challenge), "name" to myName, "epoch" to epochOf(state)) + addrsField() + tcField())
            var answer: JsonObject
            do { answer = next() } while (answer.type != "partial" && answer.type != "denied")
            if (answer.type == "denied") throw DeniedException()
            val peerName = (answer["name"] as? String)?.takeIf { it.isNotBlank() } ?: roleName(peerId)
            // Verifies the guest's partial before ours leaves this device; with the previous share for a guest left behind.
            val opened = hostCombine(vault, state, challenge, answer.bytes("partial"), peerName)
            send(mapOf("t" to "partial", "partial" to B64.encode(opened.mine)))
            // The guest's share opened the vault: its pin, and this device's own, as they are now.
            repinAfterUnlock(at, peerId, peer, peerName)
            return finishUnlock(at, peerId, vault, opened.unlocked, ch, peerName, Tailnet.parse(answer["addrs"]), Tailcat.parse(answer["tc"]),
                usedPrev = opened.usedPrev) { stopHosting() }
        }

        /**
         * The open vault shows its unlock code again (APP-UI.md "Link
         * status", a tap on it): another device of the vault scans it and
         * opens as at any unlock (the same `unlock` session), and links with
         * this one, which stays unlocked in [session].
         */
        fun hostLink(session: VaultSession): Outcome {
            if (session.isLocked) throw ProtocolException("locked")
            val slot = session.slot
            val state = slot.state ?: throw ProtocolException("no vault")
            val initiator = SessionInitiator(SessionPurpose.UNLOCK, identity)
            val ch = listen(initiator, state.others(), qrFor(initiator.qr(), SessionPurpose.UNLOCK, slot.name))
            val peerId = state.idOf(ch.session.peerIdentity())
            if (peerId == null || peerId == state.deviceId) throw ProtocolException("unknown device")
            listener.onGuestConnected()

            val vault = Vault.fromBytes(state.vault)
            val challenge = vault.unlockChallenge()
            send(mapOf("t" to "unlock_request", "challenge" to B64.encode(challenge), "name" to myName, "epoch" to epochOf(state)) + addrsField() + tcField())
            var answer: JsonObject
            do { answer = next() } while (answer.type != "partial" && answer.type != "denied")
            if (answer.type == "denied") throw DeniedException()
            val peerName = (answer["name"] as? String)?.takeIf { it.isNotBlank() } ?: roleName(peerId)
            // Verifies the guest's partial before ours leaves this device; with the previous share for a guest left behind.
            val opened = hostCombine(vault, state, challenge, answer.bytes("partial"), peerName)
            send(mapOf("t" to "partial", "partial" to B64.encode(opened.mine)))
            slot.remember(peerId, peerName, Tailnet.parse(answer["addrs"]), Tailcat.parse(answer["tc"]))
            // The guest holds the current key: it is no longer waited for (here and in the decoy slot's copy).
            if (!opened.usedPrev) { slot.confirmed(peerId); session.decoySlot?.confirmed(peerId) }
            session.note("unlock", peerName)
            return Outcome.Linked(Link(ch, events, peerName, session, config.pingMs, config.deadMs, { stopHosting() }, peerId = peerId),
                behind = if (opened.usedPrev) peerName else null)
        }

        /**
         * Host: listen, advertise, show [qrText] and take the first guest that
         * owns this session id and passes [allowedPeers] (null: any device)
         * and [admits] (checked before `finish` is sent).
         * Returns its open channel.
         */
        private fun listen(initiator: SessionInitiator, allowedPeers: List<ByteArray>?, qrText: String,
                           admits: (ByteArray) -> Boolean = { true }): Channel {
            val sid = hex(readOffer(initiator.qr()).sessionId)
            var taken = false
            val takenLock = Any()
            acceptOn { c ->
                try {
                    c.setReadTimeout(config.helloTimeoutMs)
                    val hello = c.receive()
                    val mine = hello.type == "hello" && hello["sid"] == sid &&
                        synchronized(takenLock) { if (taken) false else { taken = true; true } }
                    if (!mine) {
                        c.send(mapOf("t" to "error", "reason" to "unknown session")); c.close()
                        return@acceptOn
                    }
                    val result = try {
                        initiator.finish(hello.bytes("response"), allowedPeers)
                    } catch (e: VultiException) {
                        c.send(mapOf("t" to "error", "reason" to "unknown device")); c.close()
                        events.put(HostFailed(if (e is VultiException.UnknownDevice) "unknown device" else describe(e)))
                        return@acceptOn
                    }
                    if (!admits(result.session.peerIdentity())) {
                        c.send(mapOf("t" to "error", "reason" to "unknown device")); c.close()
                        events.put(HostFailed("unknown device"))
                        return@acceptOn
                    }
                    c.sendFinish(hello, result.finishMessage)
                    c.setReadTimeout(0)
                    events.put(Accepted(c, result.session))
                } catch (_: Exception) {
                    c.close()
                }
            }
            listener.onQr(qrText)

            val accepted: Accepted
            while (true) {
                when (val e = events.take()) {
                    is Accepted -> { accepted = e; break }
                    is HostFailed -> throw ProtocolException(e.reason)
                    Cancel -> throw CancelledException()
                    else -> {}
                }
            }
            conn = accepted.conn
            val ch = Channel(accepted.conn, accepted.session, events)
            channel = ch
            ch.startReader()
            return ch
        }

        // ------------------------------------------------------------ share: host

        /**
         * "Phones: the `share` session" as the owner's unlocked device. The QR
         * is exactly `SessionInitiator(.share).qr()` and any device may open
         * the session (`allowedPeers = null`): who it is decides step 2.
         */
        fun hostShare(session: VaultSession): Outcome {
            if (session.isLocked) throw ProtocolException("locked")
            session.ensureReady()
            val initiator = SessionInitiator(SessionPurpose.SHARE, identity)
            val ch = listen(initiator, null, shareQr(initiator.qr()))
            val peer = ch.session.peerIdentity()

            // 1. share_hello
            var hello: JsonObject
            do { hello = next() } while (hello.type != "share_hello")
            // One of this vault's own devices that still holds it (`holds`, its
            // main vault's mark; missing from a version before this). One that
            // deleted the vault is asked about like a new phone.
            if (session.slot.state?.roster?.values?.any { Pins.same(it, peer) } == true &&
                ((hello["holds"] as? String)?.let { it == vaultMark(session.vaultBytes) } != false ||
                    (hello["holds_also"] as? List<*>).orEmpty().take(4).any { it == vaultMark(session.vaultBytes) })) {
                send(mapOf("t" to "share_denied"))
                conn?.closeSent()
                return Outcome.Failed("own vault")
            }
            val name = (hello["name"] as? String)?.trim()?.take(64)?.takeIf { it.isNotEmpty() } ?: roleName(null)
            val key = hello.bytes("key")
            if (key.size != 65 || key[0] != 4.toByte()) throw ProtocolException("bad key")
            val memberId = hello["member"] as? String ?: ""
            val mark = hello["mark"] as? String ?: ""

            // 2. A member of another vault (or of the real vault while this is the
            // decoy, or the other way round) is asked about like a new phone: on
            // Share it moves here. Nothing of it is taken in, and no member of
            // either vault is removed by this host.
            val elsewhere = memberId.isNotEmpty() && mark != vaultMark(session.vaultBytes)
            // Who it is.
            val known = if (memberId.isEmpty() || elsewhere) null
                else (session.membersNow() ?: throw ProtocolException("locked")).firstOrNull { it.id == memberId }
            val member = when {
                memberId.isEmpty() || elsewhere -> {
                    listener.onShareAsk(name)
                    if (!waitForAnswer()) {
                        send(mapOf("t" to "share_denied"))
                        conn?.closeSent()
                        return Outcome.Denied
                    }
                    // Any saves are ignored: they were made for no one's vault.
                    // vulti-agent says `"agent":true`: a bot, which starts on Ask first (SPEC.md 6.33).
                    val bot = hello["agent"] == true
                    SharedMember(newEntryId(), name, "phone", key, peer, 0u, nowSeconds().toULong(), agent = bot, ask = bot)
                        .also { session.addMember(it) }
                }
                known != null && Pins.same(known.identity, peer) -> {
                    session.takeIn(savesOf(hello), from = known.name, memberId = known.id)
                    // The same device with a new quick key (moved out of StrongBox): sealed to the new one.
                    if (known.key.contentEquals(key)) known else known.copy(key = key).also { session.updateMemberKey(known.id, key) }
                }
                // Never a member as far as this device knows: it may not have synced since the member was added.
                known == null && !session.wasRemoved(memberId) -> {
                    send(mapOf("t" to "share_denied"))
                    conn?.closeSent()
                    return Outcome.Failed("not a member")
                }
                else -> {
                    send(mapOf("t" to "share_removed"))
                    conn?.closeSent()
                    return Outcome.Failed("not a member")
                }
            }

            // 3. The package; 4. share_done, with share_progress before it from a guest that sends it.
            listener.onShareSending(ShareProgress(ShareProgress.Step.WAITING, owner = member.name))
            val sealed = session.sealShare(member, myName, after = if (known == null) 0L else heldSeq(hello),
                ownKey = try { deviceKey?.invoke() } catch (_: Exception) { null })
            send(mapOf("t" to "share_package", "package" to B64.encode(sealed.bytes), "blobs" to sealed.blobs) + shareContactFields(session))
            // "Files for a member": a blob only if it is shared now and the vault is unlocked; `blob_none` otherwise.
            val pipe = BlobPipe({ send(it) }, { session.memberBlob(it, member.id) }, { _, _ -> })
            // Each step of progress, each `blob_want` and each piece sent gives a big share the whole wait again.
            var end = System.currentTimeMillis() + config.shareDoneTimeoutMs
            while (true) {
                // One piece per turn, so the guest is read while a blob goes out.
                val done = nextUntil(end, block = !pipe.busy)
                if (done?.type == "share_done") break
                if (done?.type == "share_progress") {
                    end = System.currentTimeMillis() + config.shareDoneTimeoutMs
                    val total = (done["total"] as? Number)?.toInt()?.coerceIn(0, 1_000_000) ?: continue
                    val n = (done["done"] as? Number)?.toInt()?.coerceIn(0, total) ?: continue
                    listener.onShareSending(ShareProgress(ShareProgress.Step.RECEIVING, n, total, member.name))
                } else if (done?.type == "blob_want") {
                    pipe.handle(done)
                    end = System.currentTimeMillis() + config.shareDoneTimeoutMs
                }
                if (pipe.busy) {
                    pipe.pump()
                    end = System.currentTimeMillis() + config.shareDoneTimeoutMs
                    listener.onShareSending(ShareProgress(ShareProgress.Step.RECEIVING, pipe.answered, pipe.asks, member.name, files = true))
                }
            }
            conn?.close()
            // Only after share_done: the member holds what this package was built from.
            val now = nowSeconds().toULong()
            try { session.trackMember(member.id) { it.copy(lastSeen = now, synced = sealed.digest, syncedVersion = sealed.version.toULong()) } } catch (e: LockedException) {}
            return Outcome.SharedWith(member.name)
        }

        /** The owner's Share (true) or Don't (false); the guest may go away meanwhile, or the user cancel. */
        private fun waitForAnswer(): Boolean {
            while (true) {
                when (val e = events.take()) {
                    is ShareAnswer -> return e.share
                    is Channel.Frame -> channel!!.unwrap(e.frame) // an error from the guest throws; anything else waits
                    is Channel.Closed -> closed(e.error)
                    Cancel -> throw CancelledException()
                    else -> {}
                }
            }
        }

        /** Like [next], but "no answer" at [end] (ms); without [block], null at once when nothing waits. */
        private fun nextUntil(end: Long, block: Boolean): JsonObject? {
            while (true) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) throw ProtocolException("hub did not answer")
                when (val e = if (block) events.poll(left, TimeUnit.MILLISECONDS) else events.poll()) {
                    null -> if (!block) return null
                    is Channel.Frame -> channel!!.unwrap(e.frame)?.let { return it }
                    is Channel.Closed -> closed(e.error)
                    Cancel -> throw CancelledException()
                    else -> {}
                }
            }
        }

        /** Like [next], but "no answer" after [ms]. */
        private fun nextWithin(ms: Long): JsonObject {
            val end = System.currentTimeMillis() + ms
            while (true) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) throw ProtocolException("hub did not answer")
                when (val e = events.poll(left, TimeUnit.MILLISECONDS)) {
                    is Channel.Frame -> channel!!.unwrap(e.frame)?.let { return it }
                    is Channel.Closed -> closed(e.error)
                    Cancel -> throw CancelledException()
                    else -> {}
                }
            }
        }

        /**
         * Share guest: ask for the approval and wait for it. The host may close
         * meanwhile: the package is already here. False: the user declined.
         */
        private fun waitForApproval(): Boolean {
            listener.onShareApproval()
            while (true) {
                when (val e = events.take()) {
                    is ShareApproved -> return e.ok
                    Cancel -> throw CancelledException()
                    else -> {} // frames and the host closing do not matter now
                }
            }
        }

        /** Runs [body] under an approval that is still valid: asks, and asks again while it has lapsed. */
        private fun <T> approved(body: () -> T): T {
            repeat(3) {
                if (!waitForApproval()) throw CancelledException()
                try { return body() } catch (e: NotApprovedException) {} catch (e: VultiException.DeviceKey) {}
            }
            throw ProtocolException("not approved")
        }

        /** The saves in a `share_hello`: the first [MAX_SHARE_SAVES], each at most [MAX_SHARE_SAVE] bytes; others are not taken. */
        /** The `seq` a member says it holds, no further ahead than an hour. */
        private fun heldSeq(hello: JsonObject): Long =
            ((hello["seq"] as? Number)?.takeIf { it !is Double }?.toLong() ?: 0L).coerceIn(0L, nowSeconds() + 3600)

        private fun savesOf(hello: JsonObject): List<ByteArray> =
            (hello["saves"] as? List<*>).orEmpty().take(MAX_SHARE_SAVES).mapNotNull { s ->
                (s as? String)?.let { try { B64.decode(it) } catch (e: ProtocolException) { null } }?.takeIf { it.isNotEmpty() && it.size <= MAX_SHARE_SAVE }
            }

        // ----------------------------------------------------------- share: guest

        /**
         * The device showing the share code. The owner's code stays on screen,
         * so keep looking for up to [config.shareFindMs]: one look can miss it
         * (Wi-Fi asleep, a slow answer, other Vulti devices answering first).
         */
        private fun openShareHost(qr: String, pinned: List<ByteArray>?, tailcat: String): Channel {
            val deadline = System.currentTimeMillis() + config.shareFindMs
            while (true) {
                try {
                    return open(qr, SessionPurpose.SHARE, pinned, tailcat = tailcat.ifEmpty { null })
                } catch (e: VultiException) {
                    throw e // the host owning this code failed verification
                } catch (e: CancelledException) {
                    throw e
                } catch (e: Exception) {
                    checkCancelled()
                    // A device that answered for this code and refused: that is its answer.
                    if (e is RemoteError && e.reason != "unknown session") throw e
                    if (System.currentTimeMillis() >= deadline) throw e
                    Thread.sleep(500)
                    checkCancelled()
                }
            }
        }

        /**
         * The member's quick store, under the approval the package was opened
         * with. Each site needs the device key once, and the key works only
         * for a short window after each approval: a big share can outlast it.
         * What the key answered is kept ([QuickKeyMemo]), so each new approval
         * carries on where the last stopped, and is asked for while it gets
         * further; twice in a row with no progress ends it.
         */
        private fun buildShared(q: QuickTier, logins: List<Entry>): ByteArray {
            val memo = QuickKeyMemo()
            val total = q.keyOperations(logins)
            // The owner's device draws the same bar: at most ~8 updates a second, and always the first and last.
            var sentAt = 0L
            var sent = -1
            fun progress() {
                val n = minOf(memo.count().toInt(), total)
                listener.onShareProgress(ShareProgress(ShareProgress.Step.RECEIVING, done = n, total = total, owner = hostName))
                val now = System.currentTimeMillis()
                if (n != sent && (n == 0 || n == total || now - sentAt >= 120)) {
                    sent = n; sentAt = now
                    try { send(mapOf("t" to "share_progress", "done" to n, "total" to total)) } catch (_: Exception) {}
                }
            }
            try {
                progress()
                var stuck = 0
                while (true) {
                    val before = memo.count()
                    try {
                        // Each key answer reaches the memo just after its callback: the last one is counted here.
                        return q.buildShared(logins, memo) { progress() }.also { progress() }
                    } catch (e: NotApprovedException) {
                        stuck = if (memo.count() > before) 0 else stuck + 1
                        if (stuck >= 2) throw ProtocolException("not approved")
                    }
                    progress()
                    if (!waitForApproval()) throw CancelledException()
                }
            } finally {
                memo.clear()
            }
        }


        /**
         * "Phones: the `share` session" as the other person's phone. The user
         * approves when the package arrives (not after the scan: the owner may
         * take a while to answer); opening the package and building the quick
         * store run under that approval ([quick]), asked again if it lapsed.
         */
        fun joinShare(qr: String, tailcat: String = "", agent: Boolean = false): Outcome {
            val q = quick ?: throw ProtocolException("no quick tier")
            val own = (deviceKey ?: throw ProtocolException("no device key"))()
            val offer = offerOf(qr)
            if (offer.purpose != SessionPurpose.SHARE) throw ProtocolException("wrong code type")
            val m = vaults.membership()
            // Nothing names a host before it answers; a member knows its owner's name.
            listener.onFinding(m?.from?.takeIf { it.isNotBlank() } ?: "device")
            listener.onShareProgress(ShareProgress(ShareProgress.Step.FINDING))
            // Pinning: a member trusts its owner's devices it knows. The code carries only the host's
            // P-256 key, so the session opens as a guest's would (this code was chosen here) and the
            // host counts as known only if its whole identity, ML-DSA key too, is in the roster. One
            // not known (added, or a key replaced since its last package) still has to be named by
            // the package; its saves wait for a known one.
            val ch = openShareHost(qr, null, tailcat)
            val known = m != null && m.roster.values.any { it.contentEquals(ch.session.peerIdentity()) }
            listener.onShareProgress(ShareProgress(ShareProgress.Step.WAITING, owner = hostName))

            // 1. share_hello, with the inbox when a member.
            val sending = if (known) vaults.sharedSaves() else emptyList()
            send(mapOf(
                "t" to "share_hello", "name" to myName, "key" to B64.encode(own),
                "member" to (m?.member ?: ""), "mark" to (m?.mark ?: ""), "seq" to (m?.seq ?: 0L),
                "holds" to (vaults.homeVault()?.let(::vaultMark) ?: ""),
                "saves" to sending.map { B64.encode(it.second) },
                // Beside `saves`: each save's notes for the owner's devices ({} for none).
                "notes" to sending.map { it.notes },
                // The vaults in this device's other home that the host is a device of ("Homes"): the
                // owner never makes one of its vault's own devices a member of it, whichever home holds it.
            ) + (vaults.heldAlso(ch.session.peerIdentity()).takeIf { it.isNotEmpty() }?.let { mapOf("holds_also" to it) } ?: emptyMap()) + (if (agent) mapOf("agent" to true) else emptyMap()))
            var reply: JsonObject
            do { reply = next() } while (reply.type != "share_package" && reply.type != "share_denied" && reply.type != "share_removed")
            when (reply.type) {
                "share_denied" -> { conn?.close(); return Outcome.NotShared }
                // Only a device it knows may end its membership.
                "share_removed" -> { conn?.close(); if (m != null && !known) return Outcome.Failed(UNKNOWN_DEVICE); vaults.leave(); return Outcome.NoLongerShared }
            }

            val sealed = reply.bytes("package")
            val pkg = try {
                approved { q.openShare(own, sealed) }
            } catch (e: VultiException) {
                throw ProtocolException("bad package")
            }
            val roster = pkg.roster.mapKeys { it.key.toInt() }
            // The roster must name the device that sent it.
            if (!Pins.validOwners(roster) || roster.values.none { Pins.same(it, ch.session.peerIdentity()) }) throw ProtocolException("bad package")
            Vault.fromBytes(pkg.vault).unlockChallenge() // parses and is usable
            // This device's own vault is not shared with it: not the vault of this home, and not the other home's.
            if (vaults.homeVault()?.contentEquals(pkg.vault) == true || vaults.inAnotherHome(pkg.vault)) {
                try { send(mapOf("t" to "share_done")) } catch (_: Exception) {}
                conn?.closeSent()
                return Outcome.Failed("own vault")
            }
            // A package for another vault: the owner chose Share with that vault
            // open, and this device moves to it (its saves for the old one go, as at Leave).
            val moving = m != null && vaultMark(pkg.vault) != m.mark
            // Only a device it knows may move it.
            if (moving && !known) { conn?.close(); return Outcome.Failed(UNKNOWN_DEVICE) }
            // 3. The owner took the saves in before it sent the package (not when moving: it ignored them).
            if (!moving) vaults.removeInbox(sending.map { it.first })
            // 4. Accept: its own member id, and newer than what it has; otherwise keep what it has.
            val accept = m == null || moving || (pkg.member == m.member && m.older(pkg.version.toLong(), pkg.seq.toLong()))
            if (accept) {
                val store = buildShared(q, pkg.logins)
                if (moving) vaults.leave()
                vaults.acceptShare(pkg, sealed, store, own)
            }
            // The share code's tailcat address: automatic sync dials it from any network (vulti-agent on a server).
            Tailcat.parse(tailcat)?.let { try { vaults.rememberMemberTc(ch.session.peerIdentity(), it) } catch (_: Exception) {} }
            // And every owner device's address the host sent with the package, so a member reaches each from any network.
            takeShareContacts(reply, ch.session.peerIdentity())
            // The shared files' blobs it does not hold yet, before `share_done`. A host from before this sent no `blobs`.
            try { fetchShared(reply["blobs"]) } catch (e: CancelledException) { throw e } catch (_: Exception) {}
            // The host may have given up waiting: what was accepted stays.
            try { send(mapOf("t" to "share_done")) } catch (_: Exception) {}
            conn?.closeSent()
            return Outcome.SharedBy(if (accept) pkg.from else m.from, updated = m != null && !moving)
        }

        /**
         * Step 4 of the `share` session, "Files for a member": `blob_want`
         * for the ids of [blobs] not in `member/blobs/`, then the answers
         * until each has arrived whole, failed its check or was `blob_none`.
         * The host gone or silent: what came stays, the rest at a later session.
         */
        private fun fetchShared(blobs: Any?) {
            val want = (blobs as? List<*>).orEmpty().filterIsInstance<String>().take(4096).distinct().filter { !vaults.memberBlobs.has(it) }
            val pipe = BlobPipe({ send(it) }, { null }, { id, b -> vaults.memberBlobs.write(id, b) })
            pipe.want(want)
            while (pipe.waiting) {
                listener.onShareProgress(ShareProgress(ShareProgress.Step.RECEIVING, pipe.got, pipe.wanted, hostName, files = true))
                pipe.handle(nextWithin(config.shareDoneTimeoutMs))
            }
            if (pipe.wanted > 0) listener.onShareProgress(ShareProgress(ShareProgress.Step.RECEIVING, pipe.got, pipe.wanted, hostName, files = true))
        }

        /** [Repin.afterUnlock], saved (the real vault only), with the activity line for a device refreshed. */
        private fun repinAfterUnlock(at: Located, peerId: Int, peerPin: ByteArray, peerName: String) {
            if (at.isDecoy) return
            val state = at.slot.state ?: return
            val own = try { ownIdentity(identity) } catch (e: Exception) { null }
            val roster = Repin.afterUnlock(state.roster, state.deviceId, peerId, peerPin, own) ?: return
            val peerChanged = Repin.changed(state.roster, peerId, peerPin)
            vaults.repinned(at, roster, if (peerChanged) peerName else null)
            System.err.println("[vulti] refresh: pinned again: " + IdentityCheck.fingerprint(peerPin))
        }

        private fun finishUnlock(
            at: Located, peerId: Int, vault: Vault, unlocked: UnlockedVault, ch: Channel, peerName: String,
            peerAddrs: List<String>, peerTc: String?, usedPrev: Boolean = false, onEnd: () -> Unit,
        ): Outcome {
            val slot = at.slot
            slot.remember(peerId, peerName, peerAddrs, peerTc)
            // An unlock at the current key: the peer holds it, so it is no longer waited for, and
            // with nobody left the previous share goes. One made with the previous share says nothing.
            if (!usedPrev) vaults.confirmed(at, peerId)
            val log = VaultLog.fromBytes(slot.state!!.log)
            // Locked saves join the log before the first reconcile, which waits for the peer's delta.
            // They belong to the main vault, which the decoy vault never is.
            if (!at.isDecoy) {
                vaults.importInbox(slot, log)
                // The unlock rebuilds the quick store from the whole vault: a device package
                // from an automatic sync is older than that.
                if (vaults.isHomeVault(vault.toBytes())) vaults.dropDevicePackage()
            }
            // With its decoy slot the session is the real vault's and keeps the decoy up to date;
            // without one it is the decoy vault's, which manages nothing.
            val session = VaultSession(vault, log, unlocked, slot, vaults.blobs, at.decoy, activity = vaults)
            // The activity list: who this unlock was with; written at the first reconcile, with what the box holds.
            session.note("unlock", peerName)
            val link = Link(ch, events, peerName, session, config.pingMs, config.deadMs, onEnd, peerId = peerId)
            return Outcome.Unlocked(session, link, behind = if (usedPrev) peerName else null)
        }
    }
}
