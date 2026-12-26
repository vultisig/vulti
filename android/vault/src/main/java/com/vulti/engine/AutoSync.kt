// Automatic sync on the local network, with no QR (APP-PROTOCOL.md
// "Automatic sync"). Plain Kotlin: no Android imports, so the desktop app and
// the loopback test compile it unchanged.
//
// Host: while a vault is unlocked and the app is in the foreground, listen on
// a port of its own and advertise it (SyncAdvertiser: `_vulti._tcp`, TXT
// auto=1, a new random instance name each time). Per connection the host
// speaks first with a plain `offer` carrying a new SessionInitiator(sync);
// both sides pin. After `sync_hello` the session becomes a link (the guest is
// an unlocked device of the same vault), a device session (a locked device of
// the vault: its locked saves come in, a device package goes out, and again
// whenever the entries change) or a member session (share_hello /
// share_package / share_done with no question, and again whenever what is
// shared changes). A guest of another vault, or any guest while this is the
// decoy vault, gets `sync_none`.
//
// Guest: while the app is in the foreground and the device has a main vault
// or a membership, every auto=1 instance it sees (SyncBrowser) is connected to
// once per appearance. Nothing is ever shown and nothing is ever asked: a
// locked device stores the device package beside its main vault and a member
// the sealed share package; the next Get opens either (QuickTier.useWaiting).
//
// Over tailcat (APP-PROTOCOL.md "Over tailcat"): the host also listens inside
// the tunnel on Tailcat.SYNC_PORT, and the guest also dials that port at each
// tailcat address it keeps for the vault's other devices: when the app comes
// to the foreground, after an unlock, and every EngineConfig.autoDialMs for a
// device it has no link or session with. Either way the connection is handled
// by the same code; one link (or locked-device session) per pair of devices.
//
// A QR session comes first: while [AutoSync.paused] is set the host refuses
// new connections and the guest waits before connecting.
//
// Threading: every call may come from any thread. Each connection runs on its
// own daemon thread; listener calls come from those threads.
package com.vulti.engine

import uniffi.vulti_ffi.*
import java.net.ServerSocket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** What automatic sync tells the app. Never a prompt, a sound or a notification. */
interface AutoSyncListener {
    /**
     * A link with another unlocked device of this vault, made by automatic
     * sync (either side). Add listeners here, on the calling thread: the link
     * starts as soon as this returns.
     */
    fun onLink(link: Link) {}
    /**
     * A locked device of the vault got a device package or was told nothing
     * changed, or what it holds while locked changed (copies swapped with
     * another locked device, records or a list of changes that came): the
     * unsynced label, the line about the other devices and the reminder are
     * read again. Not a time to show: copies swapped between two locked
     * devices are in no vault yet.
     */
    fun onDeviceSynced(atMs: Long) {}
    /** [home]: the home whose vault it was (never the one in front, unless it is that one). */
    fun onDeviceSynced(home: Int, atMs: Long) = onDeviceSynced(atMs)
    /** A member got a share package: "Updated <time>", whether or not anything changed. */
    fun onMemberUpdated(atMs: Long) {}
    fun onMemberUpdated(home: Int, atMs: Long) = onMemberUpdated(atMs)
    /** A member was told `share_removed` and has left (Vaults.leave). */
    fun onNoLongerShared() {}
    fun onNoLongerShared(home: Int) = onNoLongerShared()
    /**
     * Another device of the vault did a Get of [host] / [username] and sent
     * its piece of the login's one-time code ("Codes need two devices"):
     * with this device's own piece, after its own approval, it is the code.
     * Keep it in memory only, for a short while. [backId]: a code field
     * waits on that device (`"back":true`), so this one offers Send code
     * ([AutoSync.giveCodeBack]) and Deny ([AutoSync.denyCodeBack]) for it;
     * null: Show code.
     */
    fun onCodePiece(host: String, username: String, piece: Totp, backId: String?) {}
    /** [onCodePiece], with the [home] whose vault the login is in (APP-PROTOCOL.md "Homes"). */
    fun onCodePiece(home: Int, host: String, username: String, piece: Totp, backId: String?) = onCodePiece(host, username, piece, backId)
    /** The piece [id] shown for [host]/[username] in [home] was another vault's (it came first with no `mark`): no longer shown there. */
    fun onCodePieceGone(home: Int, host: String, username: String, id: String) {}
    /** The code, or Deny, came for a piece this device sent with [AutoSync.askCodeBack] ([AutoSync.codeBack] has it). */
    fun onCodeBack(id: String) {}
    /**
     * A member asks this device for a shared login's one-time code (SPEC.md
     * 6.30): show it first, with Send code ([AutoSync.giveCode], or while
     * locked [AutoSync.sendAskPiece]) and Decline ([AutoSync.declineAsk]).
     */
    fun onCodeAsk(ask: MemberAsk) {}
    /**
     * Another device of the vault approved [ask] while locked and sent its
     * piece: this device's Send code joins it with its own and gives the code.
     */
    fun onCodeAskPiece(ask: MemberAsk, piece: Totp) {}
    /** The ask [id] was answered on another device, by the member, or ran out: its prompt goes. */
    fun onCodeAskDone(id: String) {}
    /** [onCodeAskDone], with the home that held the ask: an app that keeps asks of two homes keys them by both. */
    fun onCodeAskDone(home: Int, id: String) = onCodeAskDone(id)
    /** A member: the answer to its ask came ([MyAsk]). */
    fun onCodeAnswer(ask: MyAsk) {}
    /**
     * Another device of the vault ([by]) shows a code for this one to scan
     * ([purpose]: "unlock", "rename", "add" or "export"; APP-PROTOCOL.md
     * "Opening the camera on the other devices"): open the camera, if the
     * app is at rest. Each [id] comes once.
     */
    fun onScanAsk(id: String, purpose: String, by: String) {}
    /** [onScanAsk], with the seconds [left] the code may still be shown (it went up `ASK_MS / 1000 - left` s ago). */
    fun onScanAsk(id: String, purpose: String, by: String, left: Int) = onScanAsk(id, purpose, by)
    /** [onScanAsk], with the [home] whose vault's device asks: that home comes to the front before the camera opens. */
    fun onScanAsk(home: Int, id: String, purpose: String, by: String, left: Int) = onScanAsk(id, purpose, by, left)
    /** That device's code is gone: a camera opened for [id], with nothing scanned, closes. */
    fun onScanAskEnd(id: String) {}
    /**
     * Ask first (SPEC.md 6.33): a bot asks this unlocked device for logins.
     * Show it as a code ask is shown, until answered: Allow
     * ([AutoSync.allowLogins], after one user check) or Decline
     * ([AutoSync.declineLoginAsk]). A newer ask from the same bot replaces it
     * ([onLoginAskDone] for the old one first).
     */
    fun onLoginAsk(ask: LoginAsk) {}
    /** The ask for logins [id] was answered (here or on another device), replaced, ended by the bot, or ran out: its prompt goes. */
    fun onLoginAskDone(id: String) {}
    /** What [AutoSync.loginGrants] gives changed: an Allow here or on another device, End access, or one ran out. */
    fun onLoginGrants() {}
    /** A bot's ask for logins came, or went, on this locked device ([AutoSync.lockedLoginAsks]; SPEC.md 6.33). */
    fun onLockedLoginAsks() {}
    /** A member (vulti-agent): the answer to its ask for logins came, or it ended ([MyLoginAsk.state]). */
    fun onLoginAnswer(ask: MyLoginAsk) {}
}

/** How long a member's ask for a code stays open (SPEC.md 6.30). */
const val ASK_MS = 120_000L

/**
 * What Send code gives a member: the current [code], the end of its period
 * ([untilSec]), the [period], and always the [next] period's code, so the
 * member (or its agent) picks the one still good when it is typed in.
 * [left]: the seconds the current code had left when sent.
 */
data class GivenCode(val code: String, val next: String, val untilSec: Long, val period: Long, val left: Long)

/** [GivenCode] for [t] at [nowSec]; null: no code (a bad secret). */
fun codeToSend(t: Totp, nowSec: Long): GivenCode? = try {
    val c = totpCode(t, nowSec.toULong())
    val left = c.secondsRemaining.toLong()
    GivenCode(c.code, totpCode(t, (nowSec + left).toULong()).code, nowSec + left, c.period.toLong(), left)
} catch (_: Exception) { null }

/** A session that lasted this long held: the next try after it ends comes at the shortest wait. */
internal const val SESSION_HELD_MS = 30_000L

/** The longest wait before a local host still advertising is tried again. */
internal const val MAX_AGAIN_MS = 60_000L

/** How far back a list goes for a device that never said what it last saw ("Lists kept for the other devices"). */
internal const val LISTS_REACH_S = 30L * 86_400
/** How many asks a member may make of one owner device in an hour; more are dropped. */
internal const val ASKS_PER_HOUR = 10

/** A member's ask for a login's code, as an owner device shows it (SPEC.md 6.30). */
data class MemberAsk(
    val id: String, val host: String, val username: String,
    /** The member's name, as the owner's vault knows it (or its hello says, while locked). */
    val member: String,
    /** The agent's name, for an ask from vulti-agent; "" from a person. */
    val agent: String,
    val atMs: Long,
    /** The home whose vault the login is in: the sheet wears its colour, and only that home answers ([Homes.askFrom]). */
    val home: Int = 0,
    /** That vault's mark: another vault made in that home since is not taken for it. */
    val mark: String? = null,
)

/** A member's own ask and its answer (SPEC.md 6.30). */
data class MyAsk(
    val id: String, val host: String, val username: String, val atMs: Long,
    val state: State = State.ASKING,
    /** The code, once given; with [next], the following period's. */
    val code: String = "", val untilSec: Long = 0, val next: String = "", val period: Long = 30,
) {
    enum class State { ASKING, GIVEN, DECLINED, ENDED }

    /** The code good now and its whole seconds left, or null (none, or run out). */
    fun current(nowSec: Long = System.currentTimeMillis() / 1000): Pair<String, Long>? {
        if (state != State.GIVEN) return null
        if (nowSec < untilSec) return code to (untilSec - nowSec)
        if (next.isEmpty()) return null
        val end = untilSec + period
        return if (nowSec < end) next to (end - nowSec) else null
    }

    /** While [current] is the first code: the next period's, sent with it (null once it is the one current, or none came). */
    fun following(nowSec: Long = System.currentTimeMillis() / 1000): String? =
        next.takeIf { state == State.GIVEN && it.isNotEmpty() && nowSec < untilSec }
}

/** A code shown on another device, for the Get here: [left] seconds (null: a CVV, which does not run out) of its [period]. */
data class ShownThere(val code: String, val left: Long?, val period: Long)

/** The six-to-eight-digit code of a `code_give`, else null. */
internal fun askCode(v: Any?): String? = (v as? String)?.takeIf { it.length in 6..8 && it.all(Char::isDigit) }

/** How long a code piece is sent again until acknowledged, and how long its id is remembered where it came (SPEC.md 6.23). */
internal const val CODE_KEEP_MS = 600_000L
/** How long the device with the waiting code field waits for Send code. */
const val BACK_WAIT_MS = 120_000L
/** The longest CVV sent back. */
private const val MAX_CVV = 16
/** How long a code sent back goes again on sessions that open: it and its next are spent after two periods. */
internal const val BACK_FOR_MS = 60_000L
/** The most a `device_bots` seals: with its base64 it fits a frame. */
internal const val MAX_LOCKED_BOTS = MAX_FRAME / 2

/** The `totp` of a `code_piece` message: a piece only, never a whole code. */
internal fun codePieceJson(t: Totp): Map<String, Any?> = mapOf(
    "secret" to t.secret, "piece" to t.piece.toInt(), "issuer" to t.issuer, "account" to t.account,
    "digits" to t.digits.toInt(), "period" to t.period.toLong(), "algorithm" to t.algorithm.name,
    // A card's CVV (SPEC.md 6.24): the value itself, not a time-based code.
) + (if (t.fixed) mapOf("fixed" to true) else emptyMap())

internal fun codePieceFrom(v: Any?): Totp? = try {
    val o = v as Map<*, *>
    val piece = (o["piece"] as Number).toInt()
    val digits = (o["digits"] as Number).toInt()
    if (piece !in 1..255 || digits !in 6..8) null
    else Totp(o["secret"] as String, o["issuer"] as? String ?: "", o["account"] as? String ?: "", digits.toUByte(),
        (o["period"] as Number).toLong().coerceIn(1, 3600).toUInt(), TotpAlgorithm.valueOf(o["algorithm"] as String), piece.toUByte(), false,
        fixed = o["fixed"] == true)
        .takeIf { it.secret.length in 1..256 }
} catch (e: Exception) { null }

/**
 * Automatic sync for one home (APP-PROTOCOL.md "Homes", "Sessions and asks,
 * by vault"): its sessions, diallers and asks are this home's vault's, so a
 * device id here is `(home, id)`. The device's one listener, advertisement
 * and browser are [SyncPort]'s; [AutoSync] holds one of these per home.
 */
/** [under], told nothing once [over]. */
private class WhileNotEnded(private val under: AutoSyncListener, private val over: () -> Boolean) : AutoSyncListener {
    override fun onLink(link: Link) { if (!over()) under.onLink(link) }
    override fun onDeviceSynced(atMs: Long) { if (!over()) under.onDeviceSynced(atMs) }
    override fun onDeviceSynced(home: Int, atMs: Long) { if (!over()) under.onDeviceSynced(home, atMs) }
    override fun onMemberUpdated(atMs: Long) { if (!over()) under.onMemberUpdated(atMs) }
    override fun onMemberUpdated(home: Int, atMs: Long) { if (!over()) under.onMemberUpdated(home, atMs) }
    override fun onNoLongerShared() { if (!over()) under.onNoLongerShared() }
    override fun onNoLongerShared(home: Int) { if (!over()) under.onNoLongerShared(home) }
    override fun onCodePiece(host: String, username: String, piece: Totp, backId: String?) { if (!over()) under.onCodePiece(host, username, piece, backId) }
    override fun onCodePiece(home: Int, host: String, username: String, piece: Totp, backId: String?) { if (!over()) under.onCodePiece(home, host, username, piece, backId) }
    override fun onCodePieceGone(home: Int, host: String, username: String, id: String) { if (!over()) under.onCodePieceGone(home, host, username, id) }
    override fun onCodeBack(id: String) { if (!over()) under.onCodeBack(id) }
    override fun onCodeAsk(ask: MemberAsk) { if (!over()) under.onCodeAsk(ask) }
    override fun onCodeAskPiece(ask: MemberAsk, piece: Totp) { if (!over()) under.onCodeAskPiece(ask, piece) }
    override fun onCodeAskDone(id: String) { if (!over()) under.onCodeAskDone(id) }
    override fun onCodeAskDone(home: Int, id: String) { if (!over()) under.onCodeAskDone(home, id) }
    override fun onCodeAnswer(ask: MyAsk) { if (!over()) under.onCodeAnswer(ask) }
    override fun onScanAsk(id: String, purpose: String, by: String) { if (!over()) under.onScanAsk(id, purpose, by) }
    override fun onScanAsk(id: String, purpose: String, by: String, left: Int) { if (!over()) under.onScanAsk(id, purpose, by, left) }
    override fun onScanAsk(home: Int, id: String, purpose: String, by: String, left: Int) { if (!over()) under.onScanAsk(home, id, purpose, by, left) }
    override fun onScanAskEnd(id: String) { if (!over()) under.onScanAskEnd(id) }
    override fun onLoginAsk(ask: LoginAsk) { if (!over()) under.onLoginAsk(ask) }
    override fun onLoginAskDone(id: String) { if (!over()) under.onLoginAskDone(id) }
    override fun onLoginGrants() { if (!over()) under.onLoginGrants() }
    override fun onLockedLoginAsks() { if (!over()) under.onLockedLoginAsks() }
    override fun onLoginAnswer(ask: MyLoginAsk) { if (!over()) under.onLoginAnswer(ask) }
}

class HomeSync internal constructor(
    private val identity: IdentityKeyProvider,
    private val vaults: Vaults,
    private val port: SyncPort,
    /** This device's user-visible name: `from` of the share packages it makes, and `name` in `share_hello`. */
    private val myName: String,
    told: AutoSyncListener,
    private val config: EngineConfig = EngineConfig(),
    /** The public half (X9.63) of the quick device key: what a device package for this device is sealed to. */
    private val deviceKey: (() -> ByteArray)? = null,
) {
    /**
     * The app, told only while this home's sync is not ended: a session of
     * a home that was removed may still be running a moment
     * after ([AutoSync.end] waits, but not for ever), and what it would
     * tell carries a home number that is another vault's by then.
     */
    private val listener: AutoSyncListener = WhileNotEnded(told) { ended }
    private val lock = Any()
    @Volatile private var running = false
    @Volatile private var session: VaultSession? = null
    /** The vault open in this home now, or null. */
    internal val unlocked: VaultSession? get() = session
    @Volatile private var hosting: Hosting? = null
    /** The home this is of. */
    val home: Int get() = vaults.home
    internal val of: Vaults get() = vaults
    private var browsing = false
    /** Instances seen in their current appearance. */
    private val seen = HashSet<String>()
    /** Bumped at every change of state: guest connections of an older one end. */
    @Volatile private var generation = 0
    /** Ways to end the guest connections now open. */
    private val guestEnds = CopyOnWriteArrayList<() -> Unit>()
    /** Links with another unlocked device, by its id: at most one each (the QR link included). */
    private val linked = ConcurrentHashMap<Int, Any>()
    /** Every link this made, to say `bye` at lock or in the background. */
    private val links = CopyOnWriteArrayList<Link>()
    /** Locked-device sessions this device has open as a guest, by the host's id: at most one each, whichever path. */
    private val sessions = ConcurrentHashMap<Int, Any>()
    /** Tailcat dials under way, by the device's id. */
    private val dialingIds = ConcurrentHashMap.newKeySet<Int>()
    /** Bumped whenever a new round of tailcat dialing starts: an older loop ends. */
    @Volatile private var dialRound = 0
    /** This device on tailcat, or null (off in [config], or no library). */
    private val tc: TailcatNode? get() = if (config.tailcat) vaults.tailcat() else null
    /** Host: per device key (hex), the `seq` and entries of the device package last sent to it. */
    private val sent = ConcurrentHashMap<String, Pair<Long, Pair<List<Entry>, List<String>>>>()

    /**
     * A QR session (pair, unlock, reshare, share) is on screen or running:
     * new automatic connections are refused (host) or wait (guest). Sessions
     * already open go on.
     */
    val paused: Boolean get() = port.paused

    /** Where to say what happened (no names, keys or vault data): the app's log, or a test. */
    @Volatile var log: ((String) -> Unit)? = null
    private fun note(what: String) { try { log?.invoke(what) } catch (_: Exception) {} }

    /** The instance name advertised now, or null. */
    val instance: String? get() = port.instance

    /** The app came to the foreground. */
    fun start() { if (ended) return; running = true; refresh(restart = false) }

    /** The app went to the background (or closes): every automatic session ends with `bye`. */
    fun stop() { running = false; refresh(restart = true) }

    /**
     * The unlocked vault changed: [unlocked] is it (null: locked), [link] the
     * link the QR unlock made, if any. Automatic sessions start over in the
     * new role: hosting starts or stops, and every instance is seen again.
     */
    fun setUnlocked(unlocked: VaultSession?, link: Link? = null) {
        synchronized(lock) {
            session?.listeners?.remove(upkeep)
            session = unlocked
            synchronized(listsLock) { listsSig = "" }
            // Passwords are in it: gone with the lock.
            synchronized(botsLock) { lastBots = null }
            unlocked?.listeners?.add(upkeep)
            if (unlocked == null) { linked.clear(); sent.clear() }
            links.forEach { it.bye() }
            links.clear()
            if (link != null && link.peerId != 0 && link.linked) {
                linked[link.peerId] = link
                claimedAt[link.peerId] = System.nanoTime()
                link.listeners.add(object : LinkListener {
                    override fun onLinkState(linked: Boolean, peerName: String, syncedAtMs: Long) {
                        if (!linked) unclaim(link.peerId, link)
                    }
                })
            }
        }
        refresh(restart = true)
        // Already ready (its first contents came before this): its upkeep now, not at its next change.
        if (unlocked?.ready == true) thread(name = "vulti-upkeep", isDaemon = true) { keepUp(); adoptGrants(unlocked) }
        // One this device took while locked is the open vault's to answer now: the bot says it again on its next session.
        if (unlocked != null) dropLockedAsks { true }
        // An ask taken before a lock and still open: said again, now that its vault can answer it.
        sweepLogins()
        loginAsks().forEach { try { listener.onLoginAsk(it) } catch (_: Exception) {} }
    }

    /**
     * While the main vault is unlocked (APP-PROTOCOL "A member, while
     * locked"): its phone members are kept beside its roster, so a locked
     * device of the vault lets them in, and the member saves a locked device
     * carried here join the vault through the member checks.
     */
    private val upkeep = object : VaultSession.Listener {
        override fun onContents(contents: VaultContents) { keepUp(); keepLists(contents); session?.let(::adoptGrants) }
        override fun onLocking(contents: VaultContents) { keepLists(contents) }
    }

    /** What the lists last kept were made from. */
    private var listsSig = ""
    private val listsLock = Any()

    private fun noteSig(l: List<UnsyncedNote>) = l.joinToString("\u0001") { "${it.kind}\u0000${it.site}\u0000${it.username}\u0000${it.at}\u0000${it.by}" }

    /** The list for the device that asked: its count, its notes sealed to its key, and when each happened. */
    private fun relayList(a: RelayAsk, news: Long, notes: List<UnsyncedNote>, at: Long): RelayList {
        val sealed = notes.mapNotNull { n -> try { B64.encode(sealUnsyncedNote(a.key, n)) to n } catch (_: Exception) { null } }
        return RelayList(a.id, a.seen, at, news.coerceIn(0, 1_000_000).toInt(), sealed.map { it.first },
            sealed.map { it.second.at.toLong() }, sealed.count { it.second.kind != "used" })
    }

    /**
     * While the main vault is unlocked (APP-PROTOCOL "Lists kept for the
     * other devices"): what each of the vault's other devices has not seen,
     * as a list sealed to that device, kept beside the main vault. This
     * device hands them over after it locks too, so a locked device hears
     * what changed with no device unlocked. One for each ask held, and one
     * for each key known with no ask, going back [LISTS_REACH_S]. Made
     * again only when one would say something else.
     */
    private fun keepLists(c: VaultContents) {
        try {
            val s = session ?: return
            if (!s.ready || s.isLocked || !vaults.isHomeVault(s.vaultBytes)) return
            val own = ownKey() ?: return
            synchronized(listsLock) {
                val asks = vaults.relayAsks(own)
                val since = ((nowSeconds() - LISTS_REACH_S).coerceAtLeast(1) / 86_400 * 86_400).coerceAtLeast(1)
                val others = vaults.peerKeys().filter { k -> !k.contentEquals(own) && asks.none { it.key.contentEquals(k) } }
                    .map { RelayAsk(it, since, emptyList()) }
                val made = (asks + others).takeLast(Vaults.MAX_PEERS).map { a ->
                    Triple(a, newsFor(c, a), newsNotesFor(c, a))
                }
                val sig = made.joinToString("\u0003") { (a, n, l) -> "${a.id}\u0002${a.seen}\u0002$n\u0002${noteSig(l)}" }
                if (sig == listsSig) return
                val at = nowSeconds()
                vaults.takeLists(made.map { (a, n, l) -> relayList(a, n, l, at) }, own)
                listsSig = sig
            }
        } catch (_: Exception) {}
    }

    /** A locked device's ask, as a session told this unlocked device: kept, and its list made now. */
    private fun keepAsks(s: VaultSession, asks: List<RelayAsk>, direct: Boolean) {
        if (asks.isEmpty()) return
        try {
            if (!vaults.isHomeVault(s.vaultBytes)) return
            vaults.rememberAsks(asks, direct, ownKey())
            keepLists(s.contents)
        } catch (_: Exception) {}
    }
    private val keepingUp = java.util.concurrent.atomic.AtomicBoolean(false)

    /** The unlocked vault's phone members as a locked device keeps them, and the removed ones with when. */
    private fun keptMembers(s: VaultSession): Pair<List<KeptMember>, Map<String, Long>?> = try {
        KeptMember.of(memberList(s.sharedState())).let { (l, gone) ->
            l.filter { Pins.valid(it.identity) && it.key.size == 65 && isMemberId(it.id) }.take(MAX_KEPT_MEMBERS) to gone
        }
    } catch (_: Exception) { emptyList<KeptMember>() to null }

    /** The shared logins with a code, hashed ([codeLoginHash]); null if they cannot be listed now. */
    private fun codeLoginHashes(s: VaultSession): List<String>? =
        try { codeLoginHashes(s.sharedCodeLogins()).take(MAX_CODE_LOGINS) } catch (_: Exception) { null }

    /** A vault of this home is open. */
    internal val isOpen: Boolean get() = session?.isLocked == false

    private val botsLock = Any()
    /** What [keepBots] last kept, to write only a change; null while locked. */
    private var lastBots: List<LockedBot>? = null

    /** The bots of the unlocked vault with the quick access logins each may ask for, sealed to this device, so it can answer while locked (SPEC.md 6.33). */
    private fun keepBots(s: VaultSession) {
        val own = ownKey() ?: return
        try {
            val bots = lockedBots(s.sharedState(), s.contents.entries)
            synchronized(botsLock) {
                if (s.isLocked || session !== s || sameBots(lastBots, bots)) return
                vaults.keepLockedBots(s.vaultBytes, if (bots.isEmpty()) null else sealLockedBots(own, vaultMark(s.vaultBytes), bots))
                lastBots = bots
            }
        } catch (_: Exception) { note("bots: not kept") }
    }

    /** (A record's own equals compares the key's address, not its bytes.) */
    private fun sameBots(a: List<LockedBot>?, b: List<LockedBot>): Boolean = a != null && a.size == b.size &&
        a.zip(b).all { (x, y) -> x.id == y.id && x.name == y.name && x.logins == y.logins && x.key.contentEquals(y.key) }

    private fun keepUp() {
        val s = session ?: return
        // Records that came in the locked role around the unlock: into the open vault.
        drainInboxLog()
        if (s.isLocked || s.isDecoy || !s.ready || !keepingUp.compareAndSet(false, true)) return
        try {
            if (!vaults.isHomeVault(s.vaultBytes)) return
            // With the shared logins that have a code, so a locked device takes a member's ask for one (SPEC.md 6.30).
            val (members, gone) = keptMembers(s)
            val codes = codeLoginHashes(s)
            val c = s.contents
            // Locked meanwhile: these were read from a vault already emptied, and what was kept before stays.
            if (s.isLocked) return
            vaults.keepMembers(s.vaultBytes, members, gone, codes)
            keepBots(s)
            // What this device has now: said when it is locked, so what it lacks is counted for it (SPEC.md 6.26).
            NewsTag.have(c, nowSeconds()).let { (tags, from) -> vaults.noteHave(s.vaultBytes, tags, from) }
            // The others' activity boxes, passed here while locked: into the vault (each read once while it is the same).
            vaults.peerBoxes().forEach { (id, b) -> s.takeActivityBox(b.box, id) }
            val carried = vaults.memberSaves()
            if (carried.isNotEmpty()) {
                try { s.takeInCarried(carried.map { it.third to it.second }) } catch (_: Exception) { return }
                vaults.settleInbox(carried.map { it.first })
                listener.onDeviceSynced(vaults.home, System.currentTimeMillis())
            }
        } catch (e: Exception) {
            note("upkeep: ${e::class.java.simpleName}")
        } finally {
            keepingUp.set(false)
        }
    }

    /** Re-read what the device has (a membership or main vault appeared or went) and browse or not accordingly. */
    fun refresh() = refresh(restart = false)

    private fun refresh(restart: Boolean) {
        synchronized(lock) {
            if (restart) generation++
            val s = session?.takeIf { !it.isLocked }
            // Locked, an owner device hosts too: other locked devices of the vault carry its saves ("Two locked devices").
            val wantHost = running && (s != null || lockedOwner())
            if (!wantHost || hosting?.session !== s) {
                hosting?.stop(); hosting = null
            }
            if (wantHost && hosting == null) hosting = try { Hosting(s).also { it.start() } } catch (_: Exception) { null }
            val wantBrowse = running && (s != null || hasOwnOrMembership())
            if (restart || !wantBrowse) {
                guestEnds.forEach { try { it() } catch (_: Exception) {} }
                guestEnds.clear()
            }
            if (browsing && (restart || !wantBrowse)) {
                try { port.unbrowse(this) } catch (_: Exception) {}
                browsing = false
                seen.clear(); instances.clear()
                again.clear(); dropped.clear()
            }
            if (wantBrowse && !browsing) {
                browsing = true
                // The local network first: the kept tailcat addresses tailcatHeadStartMs later (foreground, an unlock), then every autoDialMs.
                startDialing()
                try { port.browse(this, ::found, ::lost) } catch (_: Exception) { browsing = false }
            }
            // Hosting or browsing did not start (the network was not there yet): again shortly, while wanted.
            if ((wantHost && hosting == null) || (wantBrowse && !browsing)) {
                if (startAgain.compareAndSet(false, true)) thread(name = "vulti-auto-start", isDaemon = true) {
                    try { Thread.sleep(maxOf(config.autoRetryMs, 1_000) * 2) } catch (_: InterruptedException) {}
                    startAgain.set(false)
                    if (running) refresh(restart = false)
                }
            }
            if (!wantBrowse) dialRound++
            if (!running) { links.forEach { it.bye() }; links.clear() }
        }
    }

    /** A retry of a start that failed is under way. */
    private val startAgain = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun hasOwnOrMembership(): Boolean = try { vaults.hasVault() || vaults.isMember() } catch (_: Exception) { false }

    /** A locked owner device that can take part: a main vault, no membership, and itself in the roster kept beside it. */
    private fun lockedOwner(): Boolean = try {
        deviceKey != null && vaults.hasVault() && !vaults.isMember() && vaults.mainRoster()?.idOf(identity.publicKey()) != null
    } catch (_: Exception) { false }

    private fun found(inst: SyncInstance) {
        val gen: Int
        synchronized(lock) {
            if (!running || !browsing || inst.name == instance || !seen.add(inst.name)) return
            gen = generation
            instances[inst.name] = inst
            connecting.add(inst.name)
        }
        SyncTrace.say { "auto: trying ${inst.name.take(4)}" }
        // An ask of this device's still open: this device gets it now, on a connection of its own.
        scanOpenNow().forEach { dialScan(inst, it) }
        thread(name = "vulti-auto-guest", isDaemon = true) {
            val run = GuestRun()
            val began = System.nanoTime()
            try {
                guest(gen, retry = { delay -> run.retried = true; retryLater(inst, gen, delay) }, run = run) {
                    try { FrameConnection.connect(inst.address) } catch (_: Exception) { null }
                }
            } catch (t: Throwable) { note("guest: ${t::class.java.simpleName}") }
            finally {
                connecting.remove(inst.name)
                SyncTrace.say { "auto: ${inst.name.take(4)} ended after ${(System.nanoTime() - began) / 1_000_000} ms (connected=${run.connected}, ours=${run.ours}, retry set=${run.retried})" }
                // The connection failed, or a session with one of ours ended (a network blip, a sleep, an
                // error): the host still advertises the same name, so nothing would find it again. Try
                // again while it is there, sooner after a session that held, never faster than the retry
                // time and at most once a minute. Linked already is no failure: when that link ends, all are
                // tried again ([unclaim]).
                if (run.linked) retryLater(inst, gen, maxOf(config.autoRetryMs, MAX_AGAIN_MS))
                else if (!run.retried && (run.ours || (run.tried && !run.connected))) {
                    val held = (System.nanoTime() - began) / 1_000_000 >= SESSION_HELD_MS
                    val n = if (held) 0 else (again[inst.name] ?: 0)
                    again[inst.name] = (n + 1).coerceAtMost(8)
                    retryLater(inst, gen, waitAfter(n))
                }
            }
        }
    }

    /** How long to wait before the next try after [n] in a row that did not hold. */
    private fun waitAfter(n: Int): Long = (config.autoRetryMs shl n.coerceAtMost(4)).coerceAtMost(maxOf(config.autoRetryMs, MAX_AGAIN_MS))

    /** What one guest connection came to, for [found]'s retry. */
    private class GuestRun {
        /** A connection was tried (this device has someone to sync with). */
        @Volatile var tried = false
        /** The connection opened. */
        @Volatile var connected = false
        /** The host is one of this device's own (pinned). */
        @Volatile var ours = false
        /** A retry is already set. */
        @Volatile var retried = false
        /** The host would not open a session. */
        @Volatile var refused = false
        /** The session opened. */
        @Volatile var opened = false
        /** This device has a link with that one already, or is opening one. */
        @Volatile var linked = false
    }

    /** How many times in a row each instance was tried again without a session that held. */
    private val again = ConcurrentHashMap<String, Int>()

    /** The local instances seen, by name, for [seeAgain]. */
    private val instances = ConcurrentHashMap<String, SyncInstance>()
    /** Instances with a guest connection under way or open now. */
    private val connecting = ConcurrentHashMap.newKeySet<String>()

    /** Every instance seen with no connection now is connected again at once (a member's ask for a code), not at its next retry. */
    private fun seeAgain() {
        val again = synchronized(lock) {
            instances.values.filter { it.name !in connecting && it.name in seen }.onEach { seen.remove(it.name) }
        }
        again.forEach { found(it) }
    }

    private fun lost(name: String) { SyncTrace.say { "auto: lost ${name.take(4)}" }; synchronized(lock) { seen.remove(name); instances.remove(name); again.remove(name) } }

    /**
     * The tailcat addresses to dial, by session key: the vault's other
     * devices (unlocked: the slot's; locked: the copy beside the roster), and
     * a member's owner devices ([memberKey]), so a member reaches its owner
     * from any network (vulti-agent on a server).
     */
    /** The main vault's roster and this device's id in it (unlocked: the slot's; locked: the copy); null without one. */
    private fun rosterAndMe(): Pair<Map<Int, ByteArray>, Int>? {
        val unlocked = session?.takeIf { !it.isLocked }
        val roster = unlocked?.slot?.state?.roster ?: vaults.mainRoster()?.roster ?: return null
        val me = identity.publicKey()
        val myId = roster.entries.firstOrNull { Pins.same(it.value, me) }?.key ?: return null
        return roster to myId
    }

    private fun keptAddresses(): Map<Int, String> {
        val out = HashMap<Int, String>()
        vaults.membership()?.let { m -> m.tcs.filterKeys { it in m.roster.keys }.forEach { (id, tc) -> out[memberKey(id)] = tc } }
        val unlocked = session?.takeIf { !it.isLocked }
        val (roster, tcs) = if (unlocked != null) unlocked.slot.state?.let { it.roster to it.tcs } ?: return out
            else vaults.mainRoster()?.let { it.roster to it.tcs } ?: return out
        val me = identity.publicKey()
        val myId = roster.entries.firstOrNull { Pins.same(it.value, me) }?.key ?: return out
        out.putAll(tcs.filterKeys { it != myId && it in roster.keys })
        return out
    }

    /** The key in [sessions] and [dialingIds] of a member's session with its owner's device [ownerId], apart from the vault's own device ids. */
    private fun memberKey(ownerId: Int) = MEMBER_KEYS + ownerId

    /** One round of tailcat dialing per call, until the state changes; each kept device with no link or session is dialed. */
    private fun startDialing(atOnce: Boolean = false) {
        val node = tc ?: return
        val round = ++dialRound
        val gen = generation
        thread(name = "vulti-auto-dial", isDaemon = true) {
            // A device on the local network is linked there first.
            val first = System.currentTimeMillis() + (if (atOnce) 0 else config.tailcatHeadStartMs)
            while (System.currentTimeMillis() < first && running && round == dialRound && gen == generation) Thread.sleep(50)
            while (running && round == dialRound && gen == generation) {
                // What becomes of each try is told to [Connections], for the Inbox.
                val addresses = try { keptAddresses() } catch (_: Exception) { emptyMap() }
                val known = try { rosterAndMe() } catch (_: Exception) { null }
                val state = session?.takeIf { !it.isLocked }?.slot?.state
                fun nameOf(id: Int): String? = state?.names?.get(id)?.takeIf { it.isNotBlank() }
                val keys = HashSet<Int>(addresses.keys)
                known?.let { (roster, me) ->
                    for ((id, who) in roster) {
                        if (id == me) continue
                        keys.add(id)
                        if (linked.containsKey(id) || sessions.containsKey(id)) Connections.settled(vaults.home, id)
                        else if (id !in addresses) Connections.attempt(vaults.home, id, who, nameOf(id), Connections.Attempt.NO_ADDRESS)
                    }
                }
                Connections.keepAttempts(vaults.home, keys)
                for ((id, address) in addresses) {
                    if (linked.containsKey(id) || sessions.containsKey(id)) { Connections.settled(vaults.home, id); continue }
                    if (!dialingIds.add(id)) continue
                    val who = known?.first?.get(id)
                    val name = nameOf(id)
                    Connections.attempt(vaults.home, id, who, name, Connections.Attempt.TRYING)
                    val run = GuestRun()
                    thread(name = "vulti-auto-tailcat", isDaemon = true) {
                        try {
                            guest(gen, retry = null, run = run) {
                                val t0 = System.currentTimeMillis()
                                node.dial(address, Tailcat.SYNC_PORT).also { SyncTrace.say { "auto: tailcat dial of device $id ${if (it == null) "failed" else "connected over " + it.wayName} in ${System.currentTimeMillis() - t0} ms" } }
                            }
                        } catch (t: Throwable) { note("tailcat guest: ${t::class.java.simpleName}") }
                        finally {
                            dialingIds.remove(id)
                            if (linked.containsKey(id) || sessions.containsKey(id) || !run.tried) Connections.settled(vaults.home, id)
                            else Connections.attempt(vaults.home, id, who, name, when {
                                !run.connected -> Connections.Attempt.NO_ANSWER
                                run.refused || !run.ours -> Connections.Attempt.REFUSED
                                run.opened -> Connections.Attempt.ENDED
                                else -> Connections.Attempt.FAILED
                            })
                        }
                    }
                }
                val dialed = System.currentTimeMillis()
                while (System.currentTimeMillis() < dialed + (if (askWaits()) minOf(config.askDialMs, config.autoDialMs) else config.autoDialMs) && running && round == dialRound && gen == generation) Thread.sleep(200)
            }
            // Nothing is tried any more: nothing to say of tries.
            if (!running) Connections.keepAttempts(vaults.home, emptySet())
        }
    }

    /** Sees [inst] again after [delayMs], unless it went away or the role changed meanwhile. */
    private fun retryLater(inst: SyncInstance, gen: Int, delayMs: Long = config.autoRetryMs) {
        SyncTrace.say { "auto: ${inst.name.take(4)} again in $delayMs ms" }
        thread(name = "vulti-auto-retry", isDaemon = true) {
            Thread.sleep(delayMs)
            synchronized(lock) {
                // Connected or connecting again meanwhile ([seeAgain]): that connection sets its own retry.
                if (!running || gen != generation || inst.name in connecting || !seen.remove(inst.name)) return@thread
            }
            found(inst)
        }
    }

    private fun claim(id: Int, token: Any): Boolean = (linked.putIfAbsent(id, token) == null).also { if (it) claimedAt[id] = System.nanoTime() }

    /** When the link in [linked] with each device was claimed. */
    private val claimedAt = ConcurrentHashMap<Int, Long>()
    /** How many links in a row with each device did not hold. */
    private val dropped = ConcurrentHashMap<Int, Int>()

    /**
     * The link [token] with device [id] ended, or never opened. A connection that came while it was still
     * closing was turned away, so the devices seen are tried again shortly, not at their next retry.
     */
    private fun unclaim(id: Int, token: Any) {
        if (!linked.remove(id, token)) return
        val held = claimedAt.remove(id)?.let { (System.nanoTime() - it) / 1_000_000 >= SESSION_HELD_MS } ?: false
        val n = if (held) 0 else dropped[id] ?: 0
        dropped[id] = (n + 1).coerceAtMost(8)
        val gen = generation
        if (!running) return
        thread(name = "vulti-auto-retry", isDaemon = true) {
            Thread.sleep(waitAfter(n))
            if (running && gen == generation) seeAgain()
        }
    }

    private fun peerName(state: VaultState?, id: Int): String = state?.names?.get(id)?.takeIf { it.isNotBlank() } ?: roleName(id)

    // ----------------------------------------------------------------- host

    /** P for the host: the other two devices of the vault, and every phone member's identity. */
    private fun hostPinned(s: VaultSession): List<ByteArray> {
        val state = s.slot.state ?: return emptyList()
        val members = try { s.sharedState().members } catch (_: Exception) { emptyList() }
        return state.others() + members.filter { it.kind == "phone" && Pins.valid(it.identity) }.map { it.identity }
    }

    /**
     * This home's part of the device's hosting ([SyncPort]): the sessions it
     * serves end when its role changes. [session] null: a locked owner
     * device ("Two locked devices").
     */
    private inner class Hosting(val session: VaultSession?) {
        val conns = CopyOnWriteArrayList<Conn>()
        @Volatile var stopped = false
        /** The session hosted for each peer ([key]: a device of the vault by its id, a member by its identity). */
        private val hostedFor = ConcurrentHashMap<String, Conn>()

        /**
         * [conn] hosted for the peer [key], until it ends. One session per
         * peer: a newer one from the same peer ends the older (that peer
         * began anew, so the older is stale; two would each carry and take
         * the same things).
         */
        private fun serve(key: String, conn: Conn) {
            hostedFor.put(key, conn)?.let { note("host: an older session of the same peer ended"); it.end() }
            conns.add(conn)
            try { if (stopped) conn.end(); conn.run() } finally { conns.remove(conn); hostedFor.remove(key, conn) }
        }

        fun start() { port.host(this@HomeSync) }

        fun stop() {
            stopped = true
            port.unhost(this@HomeSync)
            conns.forEach { it.end() }
        }

        /** After the handshake and the first inner message [sh], from [peer]: the unlocked vault's part. */
        fun acceptedUnlocked(session: VaultSession, c: FrameConnection, ch: Channel, q: LinkedBlockingQueue<Any>, peer: ByteArray, sh: JsonObject?) {
            val state = session.slot.state
            // A scan ask, or a code piece from an AutoFill sheet, on a connection of its own,
            // from one of the vault's devices: taken, then closed.
            if (sh != null && (isScan(sh) || sh.type == "code_piece") && state != null) {
                val gid = state.idOf(peer)
                if (gid != null && gid != state.deviceId) {
                    if (sh.type == "code_piece") {
                        takeCodePiece(sh) {}
                        // An AutoFill sheet waiting for the code: it goes back over this connection.
                        if (wantsBack(sh)) { keepForBack(ch, q, sh) { stopped }; return }
                    } else scanMessage(sh)
                }
                ch.close(); return
            }
            if (sh == null || sh.type != "sync_hello" || stopped || session.isLocked || state == null) { c.close(); return }
            // The decoy vault, or another vault: nothing, exactly as after a sync with nothing new.
            if (sh["mark"] != vaultMark(session.vaultBytes)) { note("host: sync_none"); lastWord(ch, q, mapOf("t" to "sync_none")); return }
            val gid = state.idOf(peer)
            if (gid != null && gid != state.deviceId) {
                // An owner device: keep its tailcat address, and send ours with the first message after its sync_hello.
                try { session.slot.setTc(gid, Tailcat.parse(sh["tc"]), tcAt(sh)) } catch (_: Exception) {}
                // And the other devices' as it knows them, newer ones kept; ours go back the same way.
                try { session.slot.hearTcs(Tailcat.parseAll(sh["tcs"]), Tailcat.parseAt(sh["tcs_at"])) } catch (_: Exception) {}
                ch.addToNext(gossip(state.tcs, state.tcsAt, state.roster.keys, state.deviceId, gid))
                if (sh["unlocked"] == true) {
                    val token = Any()
                    if (!claim(gid, token)) { c.close(); return }
                    lateinit var l: Link
                    l = Link(ch, q, peerName(state, gid), session, config.pingMs, config.deadMs,
                        onEnd = { links.remove(l); unclaim(gid, token) }, peerId = gid)
                    l.onCodePiece = { m, reply -> takeCodePiece(m, { l.sendCodePiece(it) }, reply) }
                    l.onCodeAck = { codeAcked(it) }
                    l.onCodeBack = { codeCameBack(it) }
                    l.onAskDone = { askDone(it) }
                    l.onAskFwd = { askForwarded(it) }
                    l.onScan = { scanMessage(it) }
                    l.onLogin = { loginOwnMessage(it) }
                    links.add(l)
                    try { listener.onLink(l) } catch (_: Exception) {}
                    l.start()
                    resendsWaiting().forEach { l.sendCodePiece(it) }
                    if (stopped) l.bye()
                } else {
                    // Recorded so this device does not also dial it (a locked host would answer sync_none).
                    val token = Any()
                    val mine = sessions.putIfAbsent(gid, token) == null
                    try {
                        serve("d$gid", DeviceHost(ch, q, session, gid, state))
                    } finally {
                        if (mine) sessions.remove(gid, token)
                    }
                }
            } else {
                // A member keeps it too, to dial from any network, and the other devices' it does not know yet.
                ch.addToNext(gossip(state.tcs, state.tcsAt, state.roster.keys, state.deviceId))
                serve("m" + hex(peer), MemberHost(ch, q, session, peer))
            }
        }

        /** The same on a locked owner device: another locked owner device of the vault, and a phone member it kept. */
        fun acceptedLocked(c: FrameConnection, ch: Channel, q: LinkedBlockingQueue<Any>, peer: ByteArray, sh: JsonObject?) {
            val kept = vaults.mainRoster()
            val main = vaults.homeVault()
            val me = identity.publicKey()
            val myId = kept?.idOf(me)
            if (stopped || kept == null || main == null || myId == null) { ch.close(); return }
            // A scan ask on a connection of its own, from one of the vault's devices (not a member): taken, then closed.
            if (sh != null && (isScan(sh) || sh.type == "code_piece")) {
                if (kept.idOf(peer) != null) {
                    if (sh.type == "code_piece") {
                        takeCodePiece(sh) {}
                        if (wantsBack(sh)) { keepForBack(ch, q, sh) { stopped }; return }
                    } else scanMessage(sh)
                }
                ch.close(); return
            }
            if (sh == null || sh.type != "sync_hello" || stopped) { c.close(); return }
            val member = kept.memberOf(peer)
            if (kept.idOf(peer) == null && member != null) {
                if (sh["mark"] != vaultMark(main) || sh["member"] != member.id) { lastWord(ch, q, mapOf("t" to "sync_none")); return }
                ch.addToNext(gossip(kept.tcs, kept.tcsAt, kept.roster.keys, myId))
                serve("m" + hex(peer), LockedMemberHost(ch, q, member))
                return
            }
            val gid = kept.idOf(peer)
            // Another vault, an unlocked device (it hosts and serves this one) or not an owner device: nothing.
            if (sh["mark"] != vaultMark(main) || gid == null || gid == myId || sh["unlocked"] != false) {
                lastWord(ch, q, mapOf("t" to "sync_none")); return
            }
            Tailcat.parse(sh["tc"])?.let { try { vaults.rememberMainTc(gid, it, tcAt(sh)) } catch (_: Exception) {} }
            try { vaults.hearMainTcs(Tailcat.parseAll(sh["tcs"]), Tailcat.parseAt(sh["tcs_at"]), myId) } catch (_: Exception) {}
            ch.addToNext(gossip(kept.tcs, kept.tcsAt, kept.roster.keys, myId, gid))
            val token = Any()
            val mine = sessions.putIfAbsent(gid, token) == null
            try {
                serve("d$gid", LockedHost(ch, q))
            } finally {
                if (mine) sessions.remove(gid, token)
            }
        }
    }

    // What the device's one listener asks of each home ([SyncPort.serve]).

    /** A piece or an ask of this home waits to go out: the offer says so. */
    internal fun hostPriority(): Boolean = try { priorityWaiting() } catch (_: Exception) { false }

    /**
     * Whom this home lets in now: the vault's other devices and its phone
     * members (unlocked: once the vault has its first contents; locked: the
     * roster copy and the kept members). Null: it does not host now.
     */
    internal fun hostPins(): List<ByteArray>? {
        val h = hosting ?: return null
        if (h.stopped) return null
        val s = h.session
        if (s != null) {
            if (s.isLocked) return null
            // The members are known once the vault has its first contents (right after an unlock, the peer's first delta).
            val until = System.currentTimeMillis() + config.helloTimeoutMs / 2
            while (!s.ready && !h.stopped && !s.isLocked && System.currentTimeMillis() < until) Thread.sleep(50)
            return hostPinned(s)
        }
        val kept = vaults.mainRoster() ?: return null
        val myId = kept.idOf(identity.publicKey()) ?: return null
        if (vaults.homeVault() == null) return null
        return kept.roster.filterKeys { it != myId }.toSortedMap().values.toList() + kept.members.map { it.identity }
    }

    /** [peer] is a device of this home's vault (in its roster), not only a member it shares with. */
    internal fun rosterHas(peer: ByteArray): Boolean = vaults.ownIfWith(peer) != null

    /** The marks a first message may name this home by: its vault's, and the open vault's (its decoy answers `sync_none` itself). */
    internal fun hostMarks(): Set<String> {
        val out = HashSet<String>()
        try { vaults.homeVault()?.let { out.add(vaultMark(it)) } } catch (_: Exception) {}
        try { hosting?.session?.takeIf { !it.isLocked }?.let { out.add(vaultMark(it.vaultBytes)) } } catch (_: Exception) {}
        return out
    }

    /** A `sync_hello` for a vault that is no home's here: `sync_none`, as after a sync with nothing new. */
    internal fun refuse(ch: Channel, q: LinkedBlockingQueue<Any>) = lastWord(ch, q, mapOf("t" to "sync_none"))

    /** The connection is this home's: served on the calling thread until it ends. */
    internal fun accepted(c: FrameConnection, ch: Channel, q: LinkedBlockingQueue<Any>, peer: ByteArray, sh: JsonObject?) {
        val h = hosting
        if (h == null || h.stopped || ended) { ch.close(); return }
        val s = h.session
        serving.incrementAndGet()
        try {
            if (s != null) h.acceptedUnlocked(s, c, ch, q, peer, sh) else h.acceptedLocked(c, ch, q, peer, sh)
        } finally { serving.decrementAndGet() }
    }

    /** Connections this home is serving as the host now. */
    private val serving = java.util.concurrent.atomic.AtomicInteger(0)
    /** Its home is going ([AutoSync.end]): nothing starts again. */
    @Volatile private var ended = false

    /**
     * This home's vault is being deleted: every
     * session, link, dialer and hosted connection of it ends, and nothing of
     * it starts again. Returns at once; [quiet] says when they are gone.
     */
    internal fun end() {
        ended = true
        try { setUnlocked(null) } catch (_: Exception) {}
        try { stop() } catch (_: Exception) {}
        codeSessions.snapshot().forEach { try { it.end() } catch (_: Exception) {} }
        Connections.forget(vaults.home)
    }

    /** Tests: this device's guest also connects to a host it has a session with (as a peer with an orphan session does). */
    @Volatile internal var twiceForTest = false
    /** Tests: how many members this vault does not know came, and were sent away without a word of removal. */
    @Volatile internal var strangersForTest = 0
    /** Tests: device [id] counts as linked, as while an old link is still closing, until what this returns is called. */
    internal fun holdLinkForTest(id: Int): () -> Unit {
        val t = Any()
        // The link before may have said it ended and still be letting go of its claim.
        val end = System.currentTimeMillis() + 10_000
        while (!claim(id, t)) { check(System.currentTimeMillis() < end) { "device $id is still linked" }; Thread.sleep(10) }
        return { unclaim(id, t) }
    }
    internal fun dialAgainForTest() {
        val gen = generation
        instances.values.filter { it.name != instance }.forEach { inst ->
            thread(name = "vulti-auto-guest", isDaemon = true) { guest(gen, null) { try { FrameConnection.connect(inst.address) } catch (_: Exception) { null } } }
        }
    }
    /** Tests: the sessions hosted here now. */
    internal fun hostedNow(): Int = hosting?.conns?.size ?: 0

    /** No session, link, dial or hosted connection of this home is running. */
    internal fun quiet(): Boolean = serving.get() == 0 && connecting.isEmpty() && sessions.isEmpty() && links.isEmpty() &&
        dialingIds.isEmpty() && codeSessions.isEmpty() && memberConns.isEmpty()

    /**
     * `"mark"` of a message that names no vault and can be the first on a
     * connection (APP-PROTOCOL.md "`mark` on first messages"): this home's
     * vault's, so a device with two homes takes the right one. Nothing when
     * the home has no vault of its own (a member's device).
     */
    private fun markField(): Map<String, Any?> = if (!marks) emptyMap() else try {
        (vaults.homeVault() ?: session?.takeIf { !it.isLocked }?.vaultBytes)?.let { mapOf("mark" to vaultMark(it)) } ?: emptyMap()
    } catch (_: Exception) { emptyMap() }

    /**
     * `"mark"` of what goes to a member in answer to its ask: the mark of
     * the member session the ask came on ([on]; a decoy's member knows the
     * decoy's mark and no other), and none when there is no such session.
     * Never the home's own.
     */
    private fun sessionMarkField(on: Conn?): Map<String, Any?> = if (!marks) emptyMap() else try {
        (markAs ?: on?.ofMark)?.let { mapOf("mark" to it) } ?: emptyMap()
    } catch (_: Exception) { emptyMap() }
    /** Tests: the mark [sessionMarkField] sends in place of the session's. */
    @Volatile internal var markAs: String? = null

    /** The mark a held ask keeps: this home's vault's. */
    private fun askMark(): String? = try { vaults.homeVault()?.let { vaultMark(it) } } catch (_: Exception) { null }

    /** Tests: false sends no `mark`, as a device from before homes does. */
    @Volatile internal var marks = true

    /** The same for what a member sends its owner: the shared vault's mark. */
    private fun memberMarkField(): Map<String, Any?> = try {
        vaults.membership()?.mark?.let { mapOf("mark" to it) } ?: emptyMap()
    } catch (_: Exception) { emptyMap() }

    /** The first inner message, or null: closed, an error, or nothing within the hello timeout. */
    internal fun firstInner(ch: Channel, q: LinkedBlockingQueue<Any>): JsonObject? {
        val end = System.currentTimeMillis() + config.helloTimeoutMs
        while (true) {
            val left = end - System.currentTimeMillis()
            if (left <= 0) return null
            when (val e = q.poll(left, TimeUnit.MILLISECONDS)) {
                is Channel.Frame -> try { ch.unwrap(e.frame)?.let { return it } } catch (_: Exception) { return null }
                is Channel.Closed -> return null
                else -> {}
            }
        }
    }

    /** Send [m] as the last message and close once the other side has (or after a moment): it arrives even if more was on its way. */
    private fun lastWord(ch: Channel, q: LinkedBlockingQueue<Any>, m: JsonObject) {
        try { ch.send(m) } catch (_: Exception) {}
        ch.conn.shutdownOutput()
        val end = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < end) {
            if (q.poll(end - System.currentTimeMillis(), TimeUnit.MILLISECONDS) is Channel.Closed) break
        }
        ch.close()
    }

    /**
     * One automatic session that is not a link: in-order handling on the
     * calling thread, pings every [EngineConfig.pingMs] of silence, lost after
     * [EngineConfig.deadMs] with nothing received, `bye` when it is ended here.
     */
    private abstract inner class Conn(val ch: Channel, val q: LinkedBlockingQueue<Any>) {
        @Volatile protected var open = true
        private val byeEvent = Any()
        private val changedEvent = Any()
        private val tickEvent = Any()
        /** Set when the last message must still reach the other side ([lastWord]). */
        private var closing: JsonObject? = null

        fun end() { q.put(byeEvent) }
        /**
         * The mark of the vault this session is of, where it is of one
         * vault (an open vault's, its decoy's, a membership's): a message
         * that names another vault is dropped, whatever this home holds.
         */
        open val ofMark: String? get() = null
        private fun ofAnother(m: JsonObject?): Boolean {
            val named = (m?.get("mark") as? String)?.takeIf { it.isNotEmpty() } ?: return false
            val mine = try { ofMark } catch (_: Exception) { null } ?: return false
            if (named == mine) return false
            note("a message of another vault than the session's: dropped")
            return true
        }
        /** The session has sent its first messages: a piece may go from any thread. */
        @Volatile private var begun = false
        /**
         * A piece, an answer to an ask or an ask to scan: sent from the
         * calling thread, so it waits only for the frame going out now
         * ([Channel.send]) and not behind what this session still has to
         * read and send. Before the session's first messages it is queued.
         */
        fun sendCode(m: CodePiece) {
            if (!open) return
            if (!begun) { q.put(m); return }
            try { ch.send(m.message) } catch (_: Exception) { q.put(m) }
        }
        /** A host: what a person waits on goes before the session's own first messages. */
        protected open val codesFirst = false
        fun changed() { if (open) q.put(changedEvent) }
        protected fun send(m: JsonObject) = ch.send(m)
        /** End the session after [m]. */
        protected fun finish(m: JsonObject? = null) { closing = m; open = false }

        protected open fun begin() {}
        protected abstract fun handle(m: JsonObject)
        /** A session between two of the owner's own devices: it carries code pieces ("Codes need two devices"). */
        protected open val ownDevices = false
        protected open fun onChanged() {}
        protected open fun onEnd() {}
        /** About once a second while open. */
        protected open fun onTick() {}
        /** Blobs in and out ([BlobPipe]), for a session that carries them. */
        protected open val pipe: BlobPipe? = null
        /** Whom the session is with, once known: the Inbox's "Connection" lines show it while it is open. */
        @Volatile private var shownName: String? = null
        private var toldDirect: Boolean? = null
        protected fun shown(name: String) {
            if (!open) return
            shownName = name
            Connections.learn(ch.session.peerIdentity(), name, vaults.home)
            Connections.set(this, name, ch.conn.routeName, vaults.home)
            if (!open) Connections.remove(this)
        }

        fun run() {
            var lastReceived = System.currentTimeMillis()
            var lost = false
            thread(name = "vulti-auto-tick", isDaemon = true) {
                while (open) {
                    try { Thread.sleep(minOf(1000L, config.pingMs / 4).coerceAtLeast(10)) } catch (_: InterruptedException) { break }
                    q.put(tickEvent)
                }
            }
            if (ownDevices) codeSessions.add(this)
            try {
                if (ownDevices && codesFirst) resendsWaiting().forEach { send(it) }
                begin()
                // The pieces not yet acknowledged: after a guest's first messages, which say what the session is.
                if (ownDevices && !codesFirst) resendsWaiting().forEach { send(it) }
                begun = true
                while (open) {
                    // One blob piece per turn, so messages keep being read while a blob goes out.
                    val busy = pipe?.busy == true
                    when (val e = if (busy) q.poll() else q.poll(1, TimeUnit.SECONDS)) {
                        is Channel.Frame -> {
                            lastReceived = System.currentTimeMillis()
                            val m = ch.unwrap(e.frame)
                            if (m?.type == "bye") { open = false; break }
                            if (ofAnother(m)) continue
                            if (m?.type == "code_piece") { if (ownDevices) takeCodePiece(m, { sendCode(CodePiece(it)) }) { send(it) } }
                            else if (m?.type == "code_piece_ack") { if (ownDevices) codeAcked(m) }
                            else if (m?.type == "code_piece_code") { if (ownDevices) codeCameBack(m) }
                            else if (m?.type == "code_ask_done") { if (ownDevices) askDone(m) }
                            else if (m?.type == "code_ask_fwd") { if (ownDevices) askForwarded(m) }
                            else if (m?.type == "scan_ask" || m?.type == "scan_ask_end") { if (ownDevices) scanMessage(m) }
                            // Ask first between the vault's own devices; a member session's `login_end` is the member's (handle).
                            else if (ownDevices && (m?.type == "login_ask_done" || m?.type == "login_end")) loginOwnMessage(m)
                            else if (m != null && pipe?.handle(m) != true) handle(m)
                        }
                        is Channel.Closed -> { lost = true; open = false; break }
                        changedEvent -> onChanged()
                        tickEvent -> { sweepAsks(); sweepLogins(); onTick() }
                        byeEvent -> { try { send(mapOf("t" to "bye")) } catch (_: Exception) {}; open = false; break }
                        is CodePiece -> send(e.message)
                        else -> {}
                    }
                    if (open && busy) pipe?.pump()
                    if (!open) break
                    val now = System.currentTimeMillis()
                    if (now - maxOf(lastReceived, ch.lastReceived) >= config.deadMs) { lost = true; open = false; break }
                    // How the session goes may have changed: the Inbox's row follows, and the side that knows says so.
                    shownName?.let { Connections.set(this, it, ch.conn.routeName, vaults.home) }
                    val d = if (ch.conn.tellsRoute) ch.conn.direct else null
                    val turned = d != null && d != toldDirect
                    if (turned) toldDirect = d
                    if (turned || now - ch.lastSent >= config.pingMs) send(mapOf("t" to "ping"))
                }
            } catch (e: Exception) {
                lost = true
                note("session: ${e::class.java.simpleName}")
            } finally {
                open = false
                Connections.remove(this)
                codeSessions.remove(this)
                // Answers and pieces queued before the session ended here (a decline just as a member's hold ends) still go.
                val rest = ArrayList<Any>()
                q.drainTo(rest)
                val gone = lost || rest.any { it is Channel.Closed }
                rest.forEach { e -> if (e !is CodePiece) q.put(e) else if (!gone) try { send(e.message) } catch (_: Exception) {} }
                val last = closing
                if (last != null) lastWord(ch, q, last) else ch.close()
                try { onEnd() } catch (_: Exception) {}
            }
        }
    }

    /** The `seq` the other side says it holds, no further ahead than an hour. */
    /** A whole number from a message, else 0. */
    private fun number(v: Any?): Long = (v as? Number)?.takeIf { it !is Double }?.toLong()?.coerceAtLeast(0L) ?: 0L

    private fun heldSeq(m: JsonObject): Long =
        ((m["seq"] as? Number)?.takeIf { it !is Double }?.toLong() ?: 0L).coerceIn(0L, nowSeconds() + 3600)

    private fun decodeAll(v: Any?): List<ByteArray> = (v as? List<*>).orEmpty().take(MAX_SHARE_SAVES).mapNotNull { s ->
        (s as? String)?.let { try { B64.decode(it) } catch (_: ProtocolException) { null } }?.takeIf { it.isNotEmpty() && it.size <= MAX_SHARE_SAVE + 8 }
    }

    private fun validKey(k: ByteArray) = k.size == 65 && k[0] == 4.toByte()

    /** The strings of a JSON list (at most 4096), else none. */
    private fun strings(v: Any?): List<String> = (v as? List<*>).orEmpty().take(4096).map { it as? String ?: "" }

    /**
     * "Two locked devices": what each side sends and keeps. [known] are the
     * hashes the other side has (sent by it or to it), [doneSent] the done
     * hashes it has been told.
     */
    private inner class Carrier(val pipe: BlobPipe,
                                /** Told the other side's name, once its message says it. */
                                val named: (String) -> Unit = {}) {
        private val known = HashSet<String>()
        private val doneSent = HashSet<String>()
        /** The asks and lists last sent ([Vaults.relayFields]), and this device's own ask. */
        private var sentAsks = ""
        private var sentLists = ""
        private var sentOwn = ""

        /**
         * The other side's `device_hello` or `inbox`; the app is told (the unsynced label) when it changed anything here.
         * False: a copy it sent could not be written here. It counts that copy as sent for as long as
         * this session lasts, so the caller ends the session and the next one is offered it again.
         */
        fun take(m: JsonObject): Boolean {
            val before = try { vaults.unsyncedCount() } catch (_: Exception) { -1 }
            val done = strings(m["done"]).filter { Vaults.isItemHash(it) }
            doneSent.addAll(done)
            try { vaults.settleDone(done) } catch (_: Exception) {}
            val saves = decodeAll(m["saves"])
            val blobs = strings(m["blobs"])
            saves.forEach { known.add(Vaults.itemHash(it)) }
            val from = (m["name"] as? String)?.trim()?.take(64)?.ifEmpty { null } ?: "another device"
            named(from)
            val own = ownKey()
            // The keys first: this device's next saves are noted for them too.
            val keys = (m["keys"] as? List<*>).orEmpty().take(Vaults.MAX_PEERS + 1).mapNotNull { k ->
                (k as? String)?.let { try { B64.decode(it) } catch (_: ProtocolException) { null } }
            }
            try { vaults.rememberPeerKeys(keys, own) } catch (_: Exception) {}
            // What the other side last saw (its hello's `key`, or the first of an inbox's `keys`), the
            // asks it carries, and the lists: one for this device shows on its locked home.
            val theirs = (m["key"] as? String)?.let { try { B64.decode(it) } catch (_: ProtocolException) { null } } ?: keys.firstOrNull()
            val newsCame = try {
                if (theirs != null && Vaults.isDeviceKey(theirs)) {
                    RelayAsk.said(m, theirs)?.let { vaults.rememberAsks(listOf(it), direct = true, own = own) }
                }
                vaults.rememberAsks(RelayAsk.parse(m["asks"]).filter { theirs == null || !it.key.contentEquals(theirs) }, direct = false, own = own)
                val lists = vaults.takeLists(RelayList.parse(m["relay"]), own)
                // Logins used on other locked devices: one for this device shows on its locked home too.
                val uses = vaults.takeUses(RelayUse.parse(m["uses"]), own)
                lists || uses
            } catch (_: Exception) { false }
            // `notes` runs beside `saves` (raw: decodeAll drops bad items, so index the raw list).
            val notes = (m["notes"] as? List<*>).orEmpty()
            val raw = (m["saves"] as? List<*>).orEmpty().take(MAX_SHARE_SAVES)
            val withNotes = raw.mapIndexedNotNull { i, s ->
                val item = (s as? String)?.let { try { B64.decode(it) } catch (_: ProtocolException) { null } }
                    ?.takeIf { it.isNotEmpty() && it.size <= MAX_SHARE_SAVE + 8 } ?: return@mapIndexedNotNull null
                Triple(item, blobs.getOrNull(i) ?: "", (notes.getOrNull(i) as? Map<*, *>)?.let(Vaults::cleanNotes).orEmpty())
            }
            // `members` runs beside `saves` too: a member's save, carried for it ("A member, while locked").
            val members = strings(m["members"])
            val withMembers = raw.indices.filter { i ->
                (raw[i] as? String)?.let { try { B64.decode(it) } catch (_: ProtocolException) { null } }
                    ?.let { it.isNotEmpty() && it.size <= MAX_SHARE_SAVE + 8 } == true
            }.map { members.getOrNull(it) ?: "" }
            var kept = true
            val wanted = try {
                // `ids` too: a login save's id in the vault, as its device said (`acceptedSaveId`).
                val ids = strings(m["ids"])
                val withIds = raw.indices.filter { i ->
                    (raw[i] as? String)?.let { try { B64.decode(it) } catch (_: ProtocolException) { null } }
                        ?.let { it.isNotEmpty() && it.size <= MAX_SHARE_SAVE + 8 } == true
                }.map { ids.getOrNull(it) ?: "" }
                vaults.keepCarried(withNotes, own, withMembers, withIds) { carriedNote(from) }
            } catch (_: Exception) { kept = false; emptyList() }
            pipe.want(wanted.filter { !vaults.blobs.has(it) })
            if (newsCame || try { vaults.unsyncedCount() } catch (_: Exception) { -1 } != before) listener.onDeviceSynced(vaults.home, System.currentTimeMillis())
            return kept
        }

        /** The other locked devices' asks and the lists carried for them, as they are now. */
        private fun relay(): Triple<Map<String, Any?>, String, String> =
            try { vaults.relayFields(ownKey()) } catch (_: Exception) { Triple(emptyMap(), "", "") }

        /** This device's own ask as `inbox` says it (`seen`, `mine`; its key is the first of `keys`). */
        private fun ownAsk(): Pair<Map<String, Any?>, String> {
            val a = (try { ownKey()?.let { vaults.ownAsk(it) } } catch (_: Exception) { null }) ?: return emptyMap<String, Any?>() to ""
            return a.said() to "${a.seen}:${a.mine.size}:${a.from}:${a.have.size}:${a.have.firstOrNull() ?: ""}"
        }

        /** The first message's fields (`device_hello`), sent whatever they hold, with the ids of the saves in it. */
        fun first(): Pair<List<String>, JsonObject> {
            val saves = vaults.mainSaves()
            val (r, asks, lists) = relay()
            sentAsks = asks
            sentLists = lists
            return saves.map { it.id } to fields(saves, vaults.inboxDone()) + r
        }

        /** Saves made since the first message, for an unlocked host (`device_more`), with their ids; null when none are new. */
        fun more(): Pair<List<String>, JsonObject>? {
            val saves = vaults.mainSaves(skip = known)
            // An ask that came since (another locked device met this one) goes too, with no saves.
            val (r, asks, _) = relay()
            val newAsks = asks != sentAsks
            if (saves.isEmpty() && !newAsks) return null
            sentAsks = asks
            return saves.map { it.id } to fields(saves, emptyList()) + (if (newAsks) r - "relay" - "uses" else emptyMap())
        }

        /** This side's `inbox`: everything new to the other side, or null when nothing is ([always]: send anyway). */
        fun next(always: Boolean): JsonObject? {
            val saves = vaults.mainSaves(skip = known)
            val done = vaults.inboxDone().filter { it !in doneSent }
            val (r, asks, lists) = relay()
            val (own, ownSig) = ownAsk()
            val newRelay = asks != sentAsks || lists != sentLists
            val newOwn = ownSig != sentOwn
            if (!always && saves.isEmpty() && done.isEmpty() && !newRelay && !newOwn) return null
            // What this device last saw, the other locked devices' asks, and the lists carried for them.
            if (newRelay) { sentAsks = asks; sentLists = lists }
            if (newOwn) sentOwn = ownSig
            return fields(saves, done) + (if (newOwn) own else emptyMap()) + (if (newRelay) r else emptyMap())
        }

        private fun fields(saves: List<Vaults.OutSave>, done: List<String>): JsonObject {
            saves.forEach { known.add(it.hash) }
            doneSent.addAll(done)
            // This device's quick key and those it knows, so the other side notes its saves for all of them.
            val keys = listOfNotNull(ownKey()) + (try { vaults.peerKeys() } catch (_: Exception) { emptyList() })
            return mapOf("t" to "inbox", "saves" to saves.map { B64.encode(it.item) }, "blobs" to saves.map { it.blob },
                "notes" to saves.map { it.notes }, "members" to saves.map { it.member }, "ids" to saves.map { it.accepted },
                "keys" to keys.map { B64.encode(it) },
                "done" to done, "name" to myName)
        }
    }

    /** This device's quick key, public half; null without one. */
    private fun ownKey(): ByteArray? = try { deviceKey?.invoke() } catch (_: Exception) { null }

    /** The unsynced note of a copy carried for [from], sealed to this device's own quick key; null without one. */
    private fun carriedNote(from: String): ByteArray? = try {
        deviceKey?.let { sealUnsyncedNote(it(), UnsyncedNote(from, "", "carried", nowSeconds().toULong())) }
    } catch (_: Exception) { null }

    /**
     * "Records while locked" (APP-PROTOCOL): on every session between two
     * devices of the vault that is not a link, each side says what it holds
     * of the main vault's log (`log_summary`) at the start and whenever that
     * changes, and the other answers with what it lacks (`records`, one delta
     * part each). [mine]: this side's summary (null: nothing to say yet);
     * [partsFor]: what a summary lacks; [take]: a part that came.
     */
    private class Records(
        val send: (JsonObject) -> Unit,
        val mine: () -> ByteArray?,
        val partsFor: (ByteArray) -> List<ByteArray>,
        val take: (ByteArray) -> Unit,
    ) {
        private var announced: ByteArray? = null
        /** The ids of [announced], read once. */
        private var announcedIds: SummaryIds? = null
        /** The other side reads `log_more` (its `log_summary` said so). */
        private var peerReadsMore = false
        /** What the other side holds, as it has said so far. */
        private var theirs: SummaryIds? = null
        private val state = Any()

        /**
         * `log_summary`, when this side's summary changed since it last said
         * it; to a side that reads it, `log_more` with only the ids that are
         * new since (a summary lists every id the log ever held, 230 KB for a
         * vault of 1,300 records, and after an unlock it changes many times).
         */
        fun announce() {
            val now = try { mine() } catch (_: Exception) { null } ?: return
            val message: JsonObject? = synchronized(state) {
                if (announced?.contentEquals(now) == true) return@synchronized null
                val ids = SummaryIds.of(now)
                val old = announcedIds
                announced = now
                announcedIds = ids
                val added = if (peerReadsMore && ids != null && old != null) ids.addedTo(old) else null
                when {
                    added == null -> mapOf("t" to "log_summary", "summary" to now, "more" to 1)
                    added.isEmpty -> null
                    else -> mapOf("t" to "log_more", "summary" to added.summary())
                }
            }
            if (message != null) send(message)
        }

        /** True when [m] was one of these messages. */
        fun handle(m: JsonObject): Boolean = when (m.type) {
            "log_summary" -> {
                val summary = try { m.bytes("summary") } catch (_: Exception) { null }
                if (summary != null) {
                    synchronized(state) {
                        theirs = SummaryIds.of(summary)
                        peerReadsMore = (m["more"] as? Number)?.toInt() == 1
                    }
                    (try { partsFor(summary) } catch (_: Exception) { emptyList() })
                        .forEach { send(mapOf("t" to "records", "delta" to it)) }
                }
                true
            }
            "log_more" -> {
                // Added to what it said before; with no summary from it yet there is nothing to add to.
                val all = synchronized(state) {
                    val known = theirs
                    val more = try { SummaryIds.of(m.bytes("summary")) } catch (_: Exception) { null }
                    if (known == null || more == null) null
                    else SummaryIds(known.records + more.records, known.retired + more.retired).also { theirs = it }.summary()
                }
                if (all != null) (try { partsFor(all) } catch (_: Exception) { emptyList() })
                    .filter { !SummaryIds.emptyDelta(it) }
                    .forEach { send(mapOf("t" to "records", "delta" to it)) }
                true
            }
            "records" -> {
                val delta = try { m.bytes("delta") } catch (_: Exception) { null }
                if (delta != null) try { take(delta) } catch (_: Exception) {}
                true
            }
            else -> false
        }
    }

    /** A summary as two sets of ids. */
    internal class SummaryIds(val records: Set<String>, val retired: Set<String>) {
        val isEmpty: Boolean get() = records.isEmpty() && retired.isEmpty()

        fun summary(): ByteArray =
            Json.write(mapOf("records" to records.sorted(), "retired" to retired.sorted())).toByteArray()

        /** What this lists that [old] does not; null when [old] lists an id this has neither as a record nor as retired (another log). */
        fun addedTo(old: SummaryIds): SummaryIds? {
            val all = records + retired
            if (!all.containsAll(old.records) || !all.containsAll(old.retired)) return null
            return SummaryIds(records - old.records, retired - old.retired)
        }

        companion object {
            fun of(summary: ByteArray): SummaryIds? = try {
                val j = Json.parseObject(String(summary))
                fun ids(key: String) = ((j[key] as? List<*>) ?: emptyList<Any?>()).filterIsInstance<String>().toSet()
                SummaryIds(ids("records"), ids("retired"))
            } catch (_: Exception) { null }

            /** `{"records":[],"retired":...}` with nothing in it. */
            fun emptyDelta(delta: ByteArray): Boolean {
                if (delta.size > 256) return false
                val j = try { Json.parseObject(String(delta)) } catch (_: Exception) { return false }
                fun none(v: Any?) = v == null || (v as? List<*>)?.isEmpty() == true || (v as? Map<*, *>)?.isEmpty() == true
                return none(j["records"]) && none(j["retired"])
            }
        }
    }


    /**
     * "Activity while locked" (APP-PROTOCOL): on the same sessions, each side
     * says which devices' activity boxes it holds and how new
     * (`activity_have`, by device id: the owner's sequence number), at the
     * start and whenever that changes; the other answers with each box it
     * holds newer (`activity`, one box each). A locked device keeps the
     * others' boxes and passes them on; an unlocked one reads them into the
     * vault, so a locked Get or use on one device shows on another before
     * that device unlocks. [held]: what this side can pass on; [take]: a box
     * that came.
     */
    private class Boxes(
        val send: (JsonObject) -> Unit,
        val held: () -> Map<Int, Vaults.HeldBox>,
        val take: (Int, Long, ByteArray) -> Unit,
    ) {
        private var announced: Map<Int, Long>? = null
        /** What this session already sent, by device id: not sent twice. */
        private val sent = HashMap<Int, Long>()

        fun announce() {
            val now = try { held().mapValues { it.value.seq } } catch (_: Exception) { return }
            if (now == announced) return
            announced = now
            send(mapOf("t" to "activity_have", "boxes" to now.mapKeys { it.key.toString() }))
        }

        fun handle(m: JsonObject): Boolean = when (m.type) {
            "activity_have" -> {
                val theirs = (m["boxes"] as? Map<*, *>).orEmpty().entries.mapNotNull { (k, v) ->
                    val id = (k as? String)?.toIntOrNull() ?: return@mapNotNull null
                    val seq = (v as? Number)?.toLong() ?: return@mapNotNull null
                    id to seq
                }.toMap()
                val mine = try { held() } catch (_: Exception) { emptyMap() }
                for ((id, b) in mine.toSortedMap()) {
                    if (b.box.isEmpty() || b.seq <= (theirs[id] ?: Long.MIN_VALUE) || b.seq <= (sent[id] ?: Long.MIN_VALUE)) continue
                    sent[id] = b.seq
                    send(mapOf("t" to "activity", "device" to id, "seq" to b.seq, "box" to B64.encode(b.box)))
                }
                true
            }
            "activity" -> {
                val id = (m["device"] as? Number)?.toInt()?.takeIf { it in 1..255 }
                val seq = (m["seq"] as? Number)?.toLong()
                val box = try { m.bytes("box") } catch (_: Exception) { null }
                if (id != null && seq != null && box != null && box.size == activityBoxSize().toInt()) try { take(id, seq, box) } catch (_: Exception) {}
                true
            }
            else -> false
        }
    }

    /** [Boxes] for this device while locked ([myId]: its id in the roster): it keeps what comes, to pass on. */
    private fun lockedBoxes(send: (JsonObject) -> Unit, myId: () -> Int?) = Boxes(send, { myId()?.let { vaults.heldBoxes(it) } ?: emptyMap() }) { id, seq, box ->
        val me = myId() ?: return@Boxes
        vaults.keepPeerBox(id, seq, box, me)
    }

    /**
     * "2 changes from your other devices" for a locked device that last saved
     * the vault at [seen] (SPEC.md 6.26): new and edited entries since, and
     * the pending saves made since (a member's edit, another locked device's
     * save), less [mine], its own.
     */
    private fun newsFor(c: VaultContents, ask: RelayAsk, mine: Set<String> = ask.mine.toSet()): Long =
        // It said what it had: what it lacks, whenever it was made.
        if (ask.from > 0) (c.entries.count { ask.isNew(it, mine) } + c.pending.count { ask.isNew(it, mine) }).toLong()
        else newsFor(c, ask.seen, mine)

    private fun newsFor(c: VaultContents, seen: Long, mine: Set<String>): Long {
        val entries = changedSince(c.entries, seen.coerceAtLeast(0).toULong(), mine.toList()).toLong()
        val pending = c.pending.count { it.savedAt.toLong() > seen && it.record !in mine }
        return entries + pending
    }

    /** [Records] for this device while locked: the main vault's records it holds, and the inbox log for what comes. */
    private fun lockedRecords(send: (JsonObject) -> Unit) = Records(send, { vaults.heldSummary() }, { vaults.heldParts(it) }) { delta ->
        if (vaults.takeRecords(delta) > 0) {
            // The vault was unlocked here meanwhile (this session began before): it has them now, not at the next unlock.
            drainInboxLog()
            listener.onDeviceSynced(vaults.home, System.currentTimeMillis())
        }
    }

    private val draining = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * The main vault is open here and its inbox log holds records (they came
     * in the locked role, on a session still open during the unlock or just
     * after it): into the open vault now, and the inbox log goes. Without
     * this they would wait for the next unlock, and the vault would show
     * what the other devices already settled.
     */
    private fun drainInboxLog() {
        val s = session ?: return
        if (s.isLocked || s.isDecoy || !s.ready || !vaults.hasInboxLog()) return
        if (!draining.compareAndSet(false, true)) return
        try {
            // Again when more came while these were applied.
            repeat(3) {
                val (delta, merged) = vaults.inboxLogFor(s.vaultBytes, s.summary()) ?: return
                s.applyRecords(delta)
                if (vaults.dropInboxLog(merged)) return
            }
        } catch (e: Exception) {
            note("inbox log: ${e::class.java.simpleName}")
        } finally {
            draining.set(false)
        }
    }

    // ------------------------------------------- codes need two devices

    private class CodePiece(val message: JsonObject)

    /** Open sessions with the owner's other devices, for [sendCodePiece]. */
    private val codeSessions = CopyOnWriteArrayList<Conn>()

    /**
     * After a Get or a fill on this device: its piece of a login's one-time
     * code goes to every other device of the vault (SPEC.md 6.23), now to
     * those it has a session with, and again on each session that starts
     * until each of them has shown it ([codeAcked]) or [CODE_KEEP_MS] has
     * passed. A whole code is never sent. True if at least one device was
     * there to send to now. [both]: a Get in the app, which shows the code
     * here too once it is shown there ([shownThere]).
     */
    fun sendCodePiece(host: String, username: String, piece: Totp, both: Boolean = false): Boolean =
        sendCodePiece(host, username, piece, null, both = both)

    /**
     * The same where a code field waits on this device (the browser
     * extension's fill): the piece goes with the ask to send the code back
     * (`"back":true`), and [codeBack] with the id returned tells where it
     * stands. Null: not a piece of a one-time code (nothing was sent).
     */
    fun askCodeBack(host: String, username: String, piece: Totp): String? {
        if (piece.piece.toInt() == 0 || piece.fixed) return null
        val id = java.util.UUID.randomUUID().toString()
        synchronized(backLock) { dropOldBack(); backWanted[id] = System.currentTimeMillis() }
        sendCodePiece(host, username, piece, null, id, back = true)
        return id
    }

    /**
     * [ask]: `{"id","member","agent"}`, a piece sent to approve a member's ask (SPEC.md 6.30).
     * [both]: shown there, it shows here too ([shownThere]).
     */
    private fun sendCodePiece(host: String, username: String, piece: Totp, ask: Map<String, Any?>?,
                              id: String = java.util.UUID.randomUUID().toString(), back: Boolean = false, both: Boolean = false): Boolean {
        if (piece.piece.toInt() == 0) return false
        if (both) synchronized(backLock) { dropOldBack(); bothWanted[id] = BothWanted(piece, System.currentTimeMillis()) }
        val m = CodePiece(mapOf("t" to "code_piece", "id" to id, "host" to host, "username" to username, "totp" to codePieceJson(piece)) + markField() +
            (if (ask != null) mapOf("ask" to ask) else emptyMap()) + (if (back && !piece.fixed) mapOf("back" to true) else emptyMap()) +
            (if (both) mapOf("both" to true) else emptyMap()))
        val others = rosterAndMe()?.let { (r, me) -> r.keys - me }.orEmpty()
        synchronized(codesSent) { dropOldSent(); codesSent[id] = CodeSent(m.message, System.currentTimeMillis(), others) }
        val to = codeSessions.snapshot()
        to.forEach { it.sendCode(m) }
        // And an unlocked device linked by automatic sync.
        val ls = links.snapshot()
        ls.forEach { it.sendCodePiece(m.message) }
        // The devices not connected now are tried at once, not at the next round.
        dialNow()
        return to.isNotEmpty() || ls.isNotEmpty()
    }

    /** A piece not yet shown everywhere, or an ask to scan still open, waits to go out. */
    private fun priorityWaiting(): Boolean =
        synchronized(codesSent) { dropOldSent(); codesSent.isNotEmpty() } ||
            synchronized(backLock) { dropOldBack(); backOut.isNotEmpty() } ||
            synchronized(scanAsksSent) {
                val now = System.currentTimeMillis()
                scanAsksSent.values.removeIf { now - it.first >= ASK_MS }
                scanAsksSent.isNotEmpty()
            }

    /** Every device of the vault with no session is tried now: seen again on the local network, and dialed with no head start. */
    private fun dialNow() {
        if (!running) return
        try { seeAgain() } catch (_: Exception) {}
        if (synchronized(lock) { browsing }) startDialing(atOnce = true)
    }

    /** A piece sent: its message, when, the devices still to show it ([others]; empty: any acknowledgement ends it). */
    private class CodeSent(val message: JsonObject, val atMs: Long, others: Set<Int>) {
        val waiting = others.toMutableSet()
        val anyAck = others.isEmpty()
    }

    /**
     * Pieces sent that some device has not yet shown, by id: sent again on
     * each session with another device of the vault that starts within
     * [CODE_KEEP_MS] of the Get, so a device that was locked or had Vulti
     * closed gets the code when Vulti opens there. In memory only.
     */
    private val codesSent = LinkedHashMap<String, CodeSent>()
    /** Pieces that came here ([CODE_KEEP_MS]), by id: true once shown or set aside here ([codeShown]). */
    private val codesSeen = HashMap<String, Pair<Long, Boolean>>()
    /** Ids of the pieces that came here, by site and username, for [codeShown]. */
    private val codesHere = HashMap<Pair<String, String>, MutableSet<String>>()
    /** Under codesSeen's lock: the pieces taken here with no `mark`, by the fallback. */
    private val codesGuessed = HashSet<String>()
    /** Set by [AutoSync]: a piece that named this home's vault came; the other homes give up their guess. */
    @Volatile internal var marked: ((HomeSync, String) -> Unit)? = null

    /** Piece [id] came here (within [CODE_KEEP_MS]): its code, its Deny and its "shown" are this home's to send. */
    internal fun tookPiece(id: String): Boolean = synchronized(codesSeen) { codesSeen.containsKey(id) }

    /** Piece [id] was taken here with no mark and is another home's: forgotten here, and the app drops what it showed. */
    internal fun giveUpPiece(id: String) {
        val of = synchronized(codesSeen) {
            if (!codesGuessed.remove(id)) return
            codesSeen.remove(id)
            val k = codesHere.entries.firstOrNull { id in it.value }?.key
            if (k != null) { codesHere[k]?.remove(id); if (codesHere[k]?.isEmpty() == true) codesHere.remove(k) }
            k
        }
        synchronized(backLock) { backKept.remove(id); backOut.remove(id) }
        if (of != null) try { listener.onCodePieceGone(vaults.home, of.first, of.second, id) } catch (_: Exception) {}
    }

    /**
     * A message that names another vault than this home's: not this home's
     * to take. On a session the session's vault wins (APP-PROTOCOL.md "Homes"),
     * and a first message is given to the home it names ([SyncPort]).
     */
    private fun notOurs(m: JsonObject): Boolean {
        // (An empty mark is no mark.)
        val mark = (m["mark"] as? String)?.takeIf { it.isNotEmpty() } ?: return false
        if (mark in hostMarks()) return false
        try { session?.takeIf { !it.isLocked }?.let { if (vaultMark(it.vaultBytes) == mark) return false } } catch (_: Exception) {}
        try { if (vaults.membership()?.mark == mark) return false } catch (_: Exception) {}
        note("a message of another vault: dropped")
        return true
    }

    /** How many sent pieces wait for an acknowledgement (tests). */
    internal val codesUnacked: Int get() = codesWaiting().size

    /** Tests: the devices whose acknowledgement a piece sent from here still waits for. */
    internal fun codesWaitingOn(): Set<Int> = synchronized(codesSent) { dropOldSent(); codesSent.values.flatMap { it.waiting }.toSet() }

    /** The pieces still waiting for an acknowledgement, oldest first. */
    private fun codesWaiting(): List<JsonObject> = synchronized(codesSent) { dropOldSent(); codesSent.values.map { it.message } }

    /**
     * `code_ask_done` sent from here, by ask id: sent again on each session
     * with another device of the vault that starts within [ASK_MS], so a
     * device that was in the background or away closes the ask when Vulti
     * opens there. In memory only.
     */
    private val askDoneSent = LinkedHashMap<String, Pair<Long, JsonObject>>()

    /**
     * Members' asks taken here and passed on (`code_ask_fwd`), by id: when,
     * and the message with the seconds it had left then. Sent again on each
     * new session with another device of the vault until answered
     * ([askDoneToOwnDevices]) or run out, so whichever device the owner
     * picks up next shows the ask. In memory only.
     */
    private val askFwdSent = LinkedHashMap<String, Pair<Long, JsonObject>>()

    /** [m] with the seconds its ask has left now, [atMs] being when it was passed on with the `left` it had then. */
    private fun withLeft(m: JsonObject, atMs: Long): JsonObject {
        val left = number(m["left"]) * 1000 - (System.currentTimeMillis() - atMs)
        return m + ("left" to (left / 1000).coerceAtLeast(0))
    }

    /** What goes again on a new session with another device of the vault: pieces, then answered asks, then asks passed on. */
    private fun resendsWaiting(): List<JsonObject> = codesWaiting() + synchronized(backLock) {
        dropOldBack()
        backOut.values.map { it.second }
    } + synchronized(askDoneSent) {
        val now = System.currentTimeMillis()
        askDoneSent.values.removeIf { now - it.first >= ASK_MS }
        askDoneSent.values.map { it.second }
    } + synchronized(askFwdSent) {
        val now = System.currentTimeMillis()
        askFwdSent.values.removeIf { now - it.first >= number(it.second["left"]) * 1000 }
        askFwdSent.values.map { withLeft(it.second, it.first) }
    } + synchronized(scanAsksSent) {
        val now = System.currentTimeMillis()
        scanAsksSent.values.removeIf { now - it.first >= ASK_MS }
        scanAsksSent.values.map { withLeft(it.second, it.first) }
    } + loginOwnWaiting()

    // Opening the camera on the other devices (APP-PROTOCOL.md): asks sent
    // from here, sent again on each new session while open; ids taken here.
    private val scanAsksSent = LinkedHashMap<String, Pair<Long, JsonObject>>()
    private val scanAsksSeen = LinkedHashMap<String, Long>()

    /**
     * This device shows a code for another of the vault's devices to scan
     * ([purpose]: "unlock", "rename", "add" or "export"; [by]: this device's
     * name): `scan_ask` to the vault's other devices now, and again on each
     * new session for two minutes or until [scanAskEnd]. Returns its id.
     */
    fun scanAsk(purpose: String, by: String): String {
        val id = java.util.UUID.randomUUID().toString()
        val m: JsonObject = mapOf("t" to "scan_ask", "id" to id, "for" to purpose, "by" to by, "left" to ASK_MS / 1000) + markField()
        synchronized(scanAsksSent) { scanAsksSent[id] = System.currentTimeMillis() to m }
        toOwnDevices(m)
        // Every device seen gets it now on a connection of its own, whatever sessions are open;
        // and each of the vault's devices by tailcat or iroh, for networks that keep devices apart.
        dialScanAll(m)
        relayScan(id)
        return id
    }

    /** The code of [scanAsk] [id] is gone (scanned through, done, cancelled): `scan_ask_end`, and no more sending it. */
    fun scanAskEnd(id: String) {
        val was = synchronized(scanAsksSent) { scanAsksSent.remove(id) } ?: return
        val end = mapOf("t" to "scan_ask_end", "id" to was.second["id"]) + markField()
        toOwnDevices(end)
        dialScanAll(end)
        relayScanOnce(end)
    }

    /** The vault's own devices' tailcat (and iroh) addresses, by device id; members' owners left out. */
    private fun relayAddresses(): Map<Int, String> =
        try { keptAddresses().filterKeys { it < MEMBER_KEYS } } catch (_: Exception) { emptyMap() }

    /**
     * Ask [id] over tailcat and iroh (APP-PROTOCOL.md "Opening the camera on
     * the other devices"): each of the vault's devices with an address is
     * dialed, scan-only, every [SCAN_RELAY_EVERY_MS] until it took the ask,
     * while the ask is open.
     */
    private fun relayScan(id: String) {
        val node = tc ?: return
        thread(name = "vulti-scan-relay", isDaemon = true) {
            val got = ConcurrentHashMap.newKeySet<Int>()
            val trying = ConcurrentHashMap.newKeySet<Int>()
            while (running) {
                val m = synchronized(scanAsksSent) { scanAsksSent[id]?.let { withLeft(it.second, it.first) } } ?: break
                if (number(m["left"]) <= 1) break
                for ((dev, address) in relayAddresses()) {
                    if (dev in got || !trying.add(dev)) continue
                    thread(name = "vulti-scan-relay-dial", isDaemon = true) {
                        try { if (dialScanVia({ node.dial(address, Tailcat.SYNC_PORT) }, m)) got.add(dev) } finally { trying.remove(dev) }
                    }
                }
                val until = System.currentTimeMillis() + SCAN_RELAY_EVERY_MS
                while (System.currentTimeMillis() < until && running && synchronized(scanAsksSent) { id in scanAsksSent }) Thread.sleep(200)
            }
        }
    }

    /** [m] once to each of the vault's devices over tailcat and iroh. */
    private fun relayScanOnce(m: JsonObject) {
        val node = tc ?: return
        if (!running) return
        for ((_, address) in relayAddresses()) thread(name = "vulti-scan-relay-dial", isDaemon = true) {
            dialScanVia({ node.dial(address, Tailcat.SYNC_PORT) }, m)
        }
    }

    private fun isScan(m: JsonObject) = m.type == "scan_ask" || m.type == "scan_ask_end"

    /** This device's open asks, with the seconds each has left now. */
    private fun scanOpenNow(): List<JsonObject> = synchronized(scanAsksSent) {
        val now = System.currentTimeMillis()
        scanAsksSent.values.removeIf { now - it.first >= ASK_MS }
        scanAsksSent.values.map { withLeft(it.second, it.first) }
    }

    /** [m] to every instance seen now ([dialScan]). */
    private fun dialScanAll(m: JsonObject) {
        if (!running) return
        val all = synchronized(lock) { instances.values.filter { it.name != instance } }
        all.forEach { dialScan(it, m) }
    }

    /**
     * A scan-only connection (APP-PROTOCOL.md "Opening the camera on the
     * other devices"): to [inst] as an automatic guest, pinned to the vault's
     * own devices, whatever the QR pause or the sessions open; [m] as the
     * first message, then closed. A host that is not one of ours, or does
     * not know it, just closes. Nothing is retried.
     */
    private fun dialScan(inst: SyncInstance, m: JsonObject) {
        thread(name = "vulti-scan-ask", isDaemon = true) { dialScanVia({ FrameConnection.connect(inst.address) }, m) }
    }

    /** [dialScan] over the connection [connect] makes (local or tailcat/iroh), on the caller's thread; true if [m] went. */
    private fun dialScanVia(connect: () -> FrameConnection?, m: JsonObject, waitMs: Long = 0, answer: ((JsonObject) -> Unit)? = null): Boolean {
            var c: FrameConnection? = null
            try {
                val unlocked = session?.takeIf { !it.isLocked }
                val roster = unlocked?.slot?.state?.roster ?: vaults.mainRoster()?.roster ?: return false
                val me = identity.publicKey()
                val myId = roster.entries.firstOrNull { Pins.same(it.value, me) }?.key ?: return false
                val own = roster.filterKeys { it != myId }.toSortedMap().values.toList()
                if (own.isEmpty()) return false
                c = connect() ?: return false
                c.setReadTimeout(config.helloTimeoutMs)
                var offer: JsonObject
                do { offer = c.receive() } while (offer.type != "offer" && offer.type != "error")
                val qr = offer["qr"] as? String ?: return false
                val info = readOffer(qr)
                if (info.purpose != SessionPurpose.SYNC || own.none { Pins.same(it, info.identity) }) return false
                val responder = SessionResponder(qr, identity, own)
                c.send(mapOf("t" to "hello", "sid" to hex(info.sessionId), "response" to B64.encode(responder.response()), RawFrames.KEY to 1, RawFrames.PACK to 1, RawFrames.SKETCH to RawFrames.sketchFlag))
                var reply: JsonObject
                do { reply = c.receive() } while (reply.type != "finish" && reply.type != "error")
                if (reply.type != "finish") return false
                val secure = responder.complete(reply.bytes("finish"))
                c.noteFinish(reply)
                if (!Pins.same(secure.peerIdentity(), info.identity)) return false
                c.setReadTimeout(0)
                val q = LinkedBlockingQueue<Any>()
                val ch = Channel(c, secure, q)
                ch.startReader()
                note("scan ask: sent on a connection of its own")
                if (answer == null) { lastWord(ch, q, m); return true }
                // Kept open for the `code_piece_code` of this piece ([keepForBack] at the far end).
                ch.send(m)
                val end = System.currentTimeMillis() + waitMs
                while (true) {
                    val left = end - System.currentTimeMillis()
                    if (left <= 0) break
                    when (val e = q.poll(left, TimeUnit.MILLISECONDS)) {
                        is Channel.Frame -> {
                            val r = try { ch.unwrap(e.frame) } catch (_: Exception) { null }
                            if (r?.type == "code_piece_code" && r["id"] == m["id"]) { answer(r); break }
                        }
                        is Channel.Closed -> break
                        else -> {}
                    }
                }
                ch.close()
                return true
            } catch (_: Exception) {
                return false
            } finally { try { c?.close() } catch (_: Exception) {} }
    }

    /** `scan_ask` or `scan_ask_end` from another device of the vault. */
    private fun scanMessage(m: JsonObject) {
        if (notOurs(m)) return
        val id = (m["id"] as? String)?.takeIf { it.length in 1..64 } ?: return
        if (m.type == "scan_ask_end") {
            // Its ask may still be on its way by a slower path: once ended, it is not taken.
            synchronized(scanAsksSeen) { scanAsksSeen[id] = System.currentTimeMillis() }
            try { listener.onScanAskEnd(id) } catch (_: Exception) {}
            return
        }
        val purpose = (m["for"] as? String)?.takeIf { it in setOf("unlock", "rename", "add", "export") } ?: return
        val by = (m["by"] as? String)?.trim()?.take(64) ?: ""
        if (number(m["left"]) <= 1) return
        val now = System.currentTimeMillis()
        val fresh = synchronized(scanAsksSent) { id !in scanAsksSent } && synchronized(scanAsksSeen) {
            scanAsksSeen.values.removeIf { now - it >= ASK_MS }
            scanAsksSeen.put(id, now) == null
        }
        if (fresh) try { listener.onScanAsk(vaults.home, id, purpose, by, number(m["left"]).toInt().coerceAtMost((ASK_MS / 1000).toInt())) } catch (_: Exception) {}
    }

    /** `code_ask_done` for ask [id]: to the vault's other devices now, and again on each new session ([askDoneSent]). */
    private fun askDoneToOwnDevices(id: String, m: JsonObject) {
        synchronized(askDoneSent) { askDoneSent[id] = System.currentTimeMillis() to m }
        synchronized(askFwdSent) { askFwdSent.remove(id) }
        toOwnDevices(m)
    }

    /** A member's ask taken here: to the vault's other devices now, and again on each new session ([askFwdSent]). */
    private fun askToOwnDevices(a: MemberAsk) {
        val m: JsonObject = markField() + mapOf("t" to "code_ask_fwd", "id" to a.id, "host" to a.host, "username" to a.username,
            "member" to a.member, "left" to ASK_MS / 1000) + (if (a.agent.isEmpty()) emptyMap() else mapOf("agent" to a.agent))
        synchronized(askDoneSent) { if (a.id in askDoneSent) return }
        synchronized(askFwdSent) { askFwdSent[a.id] = System.currentTimeMillis() to m }
        toOwnDevices(m)
        // The devices not connected now are seen again, so each gets it at once rather than at its next session.
        if (running) seeAgain()
    }

    /**
     * `code_ask_fwd` from another device of the vault: the member's ask waits
     * here too, for the time it has left, if this device knows the login is
     * shared with a code. Send code here answers it through that device
     * (`code_ask_done`, or this device's piece while locked).
     */
    private fun askForwarded(m: JsonObject) {
        if (notOurs(m)) return
        val id = (m["id"] as? String)?.takeIf { it.length in 1..64 } ?: return
        val host = (m["host"] as? String)?.takeIf { it.length in 1..253 } ?: return
        val username = (m["username"] as? String)?.takeIf { it.length <= 1024 } ?: return
        val name = (m["member"] as? String)?.trim()?.take(64)?.takeIf { it.isNotEmpty() } ?: return
        val agent = (m["agent"] as? String)?.trim()?.take(64) ?: ""
        val leftMs = (number(m["left"]) * 1000).coerceIn(0, ASK_MS)
        if (leftMs <= 1000) return
        val login = askedLogin(host, username, null, session?.takeIf { !it.isLocked }) ?: return
        val now = System.currentTimeMillis()
        val new = synchronized(asksHeld) {
            asksDone.values.removeIf { now - it >= ASK_MS }
            if (id in asksDone || id in asksHeld) return
            HeldAsk(MemberAsk(id, login, username, name, agent, now - (ASK_MS - leftMs), vaults.home, askMark()), "", null).also { asksHeld[id] = it }
        }
        note("code ask passed on")
        try { listener.onCodeAsk(new.ask) } catch (_: Exception) {}
    }

    /** Under codesSent's lock. */
    private fun dropOldSent() { val now = System.currentTimeMillis(); codesSent.values.removeIf { now - it.atMs >= CODE_KEEP_MS } }

    /**
     * `{"t":"code_piece_ack","id":I,"device":D}`: device D showed piece I (or
     * set it aside); once every other device has, it is not sent again.
     * Without `device` (an older app): it is not sent again at all.
     */
    private fun codeAcked(m: JsonObject) {
        if (notOurs(m)) return
        val id = m["id"] as? String ?: return
        val device = (m["device"] as? Number)?.toInt()
        synchronized(codesSent) {
            val s = codesSent[id] ?: return
            if (device == null || s.anyAck) { codesSent.remove(id); return }
            s.waiting.remove(device)
            if (s.waiting.isEmpty()) codesSent.remove(id)
        }
    }

    private fun ackFor(id: String): JsonObject? {
        val me = rosterAndMe()?.second ?: return mapOf("t" to "code_piece_ack", "id" to id) + markField()
        return mapOf("t" to "code_piece_ack", "id" to id, "device" to me) + markField()
    }

    /**
     * An incoming `code_piece`; anything malformed is dropped. It shows here
     * ([AutoSyncListener.onCodePiece]) once; it is acknowledged only when
     * shown or set aside here ([codeShown]), so the device that sent it keeps
     * sending it until then. [reply]: on the session it came over, now;
     * [later]: the same from any thread, while that session is open.
     */
    private fun takeCodePiece(m: JsonObject, later: (JsonObject) -> Unit = {}, reply: (JsonObject) -> Unit) {
        if (notOurs(m)) return
        val host = (m["host"] as? String)?.takeIf { it.length in 1..253 } ?: return
        val username = (m["username"] as? String)?.takeIf { it.length <= 1024 } ?: return
        val piece = codePieceFrom(m["totp"]) ?: return
        val id = (m["id"] as? String)?.takeIf { it.length in 1..64 }
        // A piece that names its vault: a home that took the same piece with no mark (the
        // fallback's guess) gives it up, so it is this home's only.
        if (id != null && (m["mark"] as? String)?.isNotEmpty() == true) try { marked?.invoke(this, id) } catch (_: Exception) {}
        if (id != null) {
            val before = synchronized(codesSeen) {
                val now = System.currentTimeMillis()
                codesSeen.values.removeIf { now - it.first >= CODE_KEEP_MS }
                codesHere.values.forEach { ids -> ids.retainAll(codesSeen.keys) }
                codesHere.values.removeIf { it.isEmpty() }
                codesGuessed.retainAll(codesSeen.keys)
                val b = codesSeen[id]
                if (b == null) {
                    codesSeen[id] = now to false; codesHere.getOrPut(host to username) { mutableSetOf() }.add(id)
                    if ((m["mark"] as? String).isNullOrEmpty()) codesGuessed.add(id)
                }
                b
            }
            if (m["ask"] == null && m["both"] == true) {
                // Come again (its session was cut): answered over this one from now on.
                val answer = synchronized(backLock) {
                    dropOldBack()
                    if (before == null) bothHere[id] = BothHere(piece, System.currentTimeMillis(), later) else bothHere[id]?.reply = later
                    bothHere[id]?.answer
                }
                if (answer != null) try { reply(answer) } catch (_: Exception) {}
            }
            if (before?.second == true) { ackFor(id)?.let { try { reply(it) } catch (_: Exception) {} }; return }
            if (before != null) return
        }
        val ask = m["ask"] as? Map<*, *>
        if (ask != null) { takeAskPiece(ask, host, username, piece); return }
        val backId = id?.takeIf { !piece.fixed && m["back"] == true }
        try { listener.onCodePiece(vaults.home, host, username, piece, backId) } catch (_: Exception) {}
    }

    // ------------------------------------------- the code sent back (SPEC.md 6.23, "Send code")

    private val backLock = Any()
    /** Ids of the pieces sent from here with `back`, and when: a code is taken for these only. */
    private val backWanted = HashMap<String, Long>()
    /** What came back, by piece id. */
    private val backIn = HashMap<String, MyAsk>()
    /** Answers given here for another device's waiting code field, by piece id, and when: sent again for [BACK_FOR_MS]. */
    private val backOut = LinkedHashMap<String, Pair<Long, JsonObject>>()
    /** Scan-only connections kept open for the code, by piece id ([keepForBack]). */
    private val backKept = HashMap<String, MutableList<(JsonObject) -> Unit>>()

    /** Under [backLock]. */
    private fun dropOldBack() {
        val now = System.currentTimeMillis()
        backWanted.values.removeIf { now - it >= CODE_KEEP_MS }
        backIn.keys.retainAll(backWanted.keys)
        backOut.values.removeIf { now - it.first >= BACK_FOR_MS }
        bothWanted.values.removeIf { now - it.atMs >= CODE_KEEP_MS }
        bothHere.values.removeIf { now - it.atMs >= CODE_KEEP_MS }
    }

    // Shown on both devices (SPEC.md 6.23)

    private class BothWanted(val piece: Totp, val atMs: Long, var value: MyAsk? = null)
    private class BothHere(val piece: Totp, val atMs: Long, var reply: (JsonObject) -> Unit, var answer: JsonObject? = null)
    /** Pieces a Get here sent with `"both":true`, by id, and what came back. In memory only. */
    private val bothWanted = LinkedHashMap<String, BothWanted>()
    /** Pieces that came here with `"both":true`, by id: how to answer the device that sent each, and the answer once given. */
    private val bothHere = HashMap<String, BothHere>()

    /**
     * The code of [piece] and its whole seconds left, once it was shown on
     * another device for the last Get of it here; a CVV's never run out.
     * Null: not yet, or run out. An earlier Get's does not count.
     */
    fun shownThere(piece: Totp): ShownThere? = synchronized(backLock) {
        dropOldBack()
        val v = bothWanted.values.lastOrNull { it.piece == piece }?.value ?: return null
        v.current()?.let { (code, left) -> ShownThere(code, if (piece.fixed) null else left, v.period) }
    }

    /**
     * Show code or Show CVV here: the code of [t] goes to the device that
     * sent piece [theirs], and to no other: over the session the piece last
     * came by, and again if it comes once more. Never the secret. Call before
     * [codeShown], whose acknowledgement stops the piece. False: no piece of
     * it asked.
     */
    fun showThere(t: Totp, theirs: Totp, nowSec: Long = System.currentTimeMillis() / 1000): Boolean {
        if (t.piece.toInt() != 0) return false
        val body: Map<String, Any?> = if (t.fixed) {
            val value = try { totpCode(t, 0u).code } catch (_: Exception) { return false }
            if (value.length !in 1..MAX_CVV) return false
            mapOf("code" to value)
        } else {
            val c = codeToSend(t, nowSec) ?: return false
            mapOf("code" to c.code, "until" to c.untilSec, "period" to c.period, "next" to c.next)
        }
        val to = synchronized(backLock) {
            dropOldBack()
            bothHere.filterValues { it.piece == theirs }.map { (id, h) ->
                // (It says which vault it is of, as every code that goes back does.)
                val m: JsonObject = mapOf("t" to "code_piece_code", "id" to id) + body + markField()
                h.answer = m
                m to h.reply
            }
        }
        to.forEach { (m, reply) -> reply(m) }
        return to.isNotEmpty()
    }

    /** A `code_piece_code` for a piece this device sent with `both` (the first stands; anything malformed is dropped). False: not one. */
    private fun shownBack(m: JsonObject): Boolean = synchronized(backLock) {
        dropOldBack()
        val id = m["id"] as? String ?: return false
        val w = bothWanted[id] ?: return false
        if (w.value != null) return true
        if (w.piece.fixed) {
            val v = (m["code"] as? String)?.takeIf { it.length in 1..MAX_CVV && it.none(Char::isISOControl) } ?: return true
            w.value = MyAsk(id, "", "", w.atMs, MyAsk.State.GIVEN, v, Long.MAX_VALUE)
        } else {
            val code = askCode(m["code"]) ?: return true
            val until = (m["until"] as? Number)?.toLong() ?: return true
            w.value = MyAsk(id, "", "", w.atMs, MyAsk.State.GIVEN, code, until, askCode(m["next"]) ?: "",
                (m["period"] as? Number)?.toLong()?.coerceIn(1, 3600) ?: 30)
        }
        true
    }

    /**
     * Where the piece [id] sent with [askCodeBack] stands: asking (for
     * [BACK_WAIT_MS]), given (the code and the next period's), declined, or
     * ended. Null: not one of this device's.
     */
    fun codeBack(id: String): MyAsk? = synchronized(backLock) {
        dropOldBack()
        val at = backWanted[id] ?: return null
        backIn[id]?.let { b ->
            return if (b.state == MyAsk.State.GIVEN && b.current() == null) b.copy(state = MyAsk.State.ENDED) else b
        }
        MyAsk(id, "", "", at, if (System.currentTimeMillis() - at < BACK_WAIT_MS) MyAsk.State.ASKING else MyAsk.State.ENDED)
    }

    /** An incoming `code_piece_code`: only for a piece this device sent with `back`; anything malformed is dropped. */
    private fun codeCameBack(m: JsonObject) {
        if (notOurs(m)) return
        if (shownBack(m)) return
        val id = (m["id"] as? String)?.takeIf { it.length in 1..64 } ?: return
        val took = synchronized(backLock) {
            dropOldBack()
            val at = backWanted[id] ?: return
            val back = if (m["declined"] == true) MyAsk(id, "", "", at, MyAsk.State.DECLINED)
            else {
                val code = askCode(m["code"]) ?: return
                val until = (m["until"] as? Number)?.toLong() ?: return
                MyAsk(id, "", "", at, MyAsk.State.GIVEN, code, until, askCode(m["next"]) ?: "",
                    (m["period"] as? Number)?.toLong()?.coerceIn(1, 3600) ?: 30)
            }
            // The first answer stands: a code is not undone by a later Deny elsewhere.
            if (backIn[id]?.state == MyAsk.State.GIVEN) false else { backIn[id] = back; true }
        }
        if (took) try { listener.onCodeBack(id) } catch (_: Exception) {}
    }

    /**
     * Send code: the code made here from the whole code [t] (the unlocked
     * vault's, or two pieces joined) goes back to the device that sent
     * piece [id] with `back`: on every session and link open with the
     * vault's own devices, over the connection an AutoFill sheet kept for
     * it, and again on each session that opens within [BACK_FOR_MS]. Never
     * the secret. False: no code.
     */
    fun giveCodeBack(id: String, t: Totp, nowSec: Long = System.currentTimeMillis() / 1000): Boolean {
        if (!tookPiece(id)) return false
        if (t.fixed || t.piece.toInt() != 0) return false
        val c = codeToSend(t, nowSec) ?: return false
        answerBack(id, mapOf("t" to "code_piece_code", "id" to id, "code" to c.code, "until" to c.untilSec, "period" to c.period, "next" to c.next) + markField())
        return true
    }

    /** Deny: the device waiting for the code of piece [id] hears there is none. */
    fun denyCodeBack(id: String) {
        if (!tookPiece(id)) return
        answerBack(id, mapOf("t" to "code_piece_code", "id" to id, "declined" to true) + markField())
    }

    private fun answerBack(id: String, m: JsonObject) {
        val kept = synchronized(backLock) {
            dropOldBack()
            backOut[id] = System.currentTimeMillis() to m
            backKept[id]?.toList().orEmpty()
        }
        toOwnDevices(m)
        kept.forEach { it(m) }
        dialNow()
    }

    /**
     * The asking side of [keepForBack], as an iPhone's AutoFill sheet does
     * it: the piece [m] (with `"back":true`) to every host seen, each on a
     * connection of its own that stays open, and the first `code_piece_code`
     * that comes over one within [waitMs]. The apps here have sessions and
     * use [askCodeBack]; this is for the tests.
     */
    internal fun askOnScanOnly(m: JsonObject, waitMs: Long): JsonObject? {
        val all = synchronized(lock) { instances.values.filter { it.name != instance } }
        val got = LinkedBlockingQueue<JsonObject>()
        all.forEach { inst ->
            thread(name = "vulti-code-ask", isDaemon = true) { dialScanVia({ FrameConnection.connect(inst.address) }, m, waitMs) { got.put(it) } }
        }
        return got.poll(waitMs, TimeUnit.MILLISECONDS)
    }

    /** Answers given here are forgotten (tests: one is sent again, and counts as waiting to go, for [BACK_FOR_MS]). */
    internal fun forgetBack() { synchronized(backLock) { backOut.clear() } }

    /** A scan-only connection's first message asks for the code back. */
    private fun wantsBack(m: JsonObject): Boolean =
        m.type == "code_piece" && m["back"] == true && (m["id"] as? String)?.length in 1..64

    /**
     * The scan-only connection [ch] brought a piece that asks for the code
     * back (an iPhone's AutoFill sheet: its app is asleep and has no session
     * a code could go back over). It stays open until the sheet closes it or
     * [BACK_WAIT_MS] passes, and Send code or Deny here answers over it; an
     * answer already given goes at once. Nothing more is read from it.
     */
    private fun keepForBack(ch: Channel, q: LinkedBlockingQueue<Any>, m: JsonObject, stopped: () -> Boolean) {
        val id = m["id"] as String
        val send: (JsonObject) -> Unit = { try { ch.send(it) } catch (_: Exception) {} }
        val had = synchronized(backLock) {
            backKept.getOrPut(id) { mutableListOf() }.add(send)
            dropOldBack()
            backOut[id]?.second
        }
        try {
            had?.let(send)
            val end = System.currentTimeMillis() + BACK_WAIT_MS
            while (!stopped()) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) break
                if (q.poll(minOf(left, 1_000), TimeUnit.MILLISECONDS) is Channel.Closed) break
            }
        } finally {
            synchronized(backLock) { backKept[id]?.let { l -> l.remove(send); if (l.isEmpty()) backKept.remove(id) } }
            ch.close()
        }
    }

    /**
     * A piece another device of the vault sent to approve a member's ask: this
     * device shows "Send <member> the 2FA code?" (or, holding the same ask
     * from the member, its Send code now joins the pieces).
     */
    private fun takeAskPiece(o: Map<*, *>, host: String, username: String, piece: Totp) {
        val id = (o["id"] as? String)?.takeIf { it.length in 1..64 } ?: return
        val member = (o["member"] as? String)?.trim()?.take(64)?.ifEmpty { null } ?: "a member"
        val agent = (o["agent"] as? String)?.trim()?.take(64) ?: ""
        val ask = synchronized(asksHeld) {
            if (id in asksDone) null
            else {
                val h = asksHeld.getOrPut(id) { HeldAsk(MemberAsk(id, host, username, member, agent, System.currentTimeMillis(), vaults.home, askMark()), "", null) }
                h.piece = piece
                h.ask
            }
        }
        // Not acknowledged: it comes again on each session until the ask is answered (code_ask_done).
        if (ask != null) try { listener.onCodeAskPiece(ask, piece) } catch (_: Exception) {}
    }

    /**
     * "<site> 2FA" for [host] and [username] was shown here, or set aside
     * (Done): each device that sent a piece of it hears so now, on every
     * session open, and again if it sends the piece once more.
     */
    fun codeShown(host: String, username: String) {
        val ids = synchronized(codesSeen) {
            val ids = codesHere.remove(host to username).orEmpty()
            ids.forEach { id -> codesSeen[id]?.let { codesSeen[id] = it.first to true } }
            ids
        }
        for (id in ids) {
            val ack = ackFor(id) ?: continue
            codeSessions.snapshot().forEach { it.sendCode(CodePiece(ack)) }
            links.snapshot().forEach { it.sendCodePiece(ack) }
        }
    }

    // ------------------------------------- a member asking for a code (SPEC.md 6.30)

    /**
     * An ask taken here: [conn] is the member's session that brought it. Null, with an empty [memberId]:
     * it came from another device of the vault, and the member itself has not brought it here yet.
     */
    private class HeldAsk(val ask: MemberAsk, @Volatile var memberId: String, @Volatile var conn: Conn?) {
        @Volatile var piece: Totp? = null
    }

    /** Owner: open asks, by id. Under its own lock. */
    private val asksHeld = LinkedHashMap<String, HeldAsk>()
    /** Owner: ids answered, declined or ended here, with when ([ASK_MS]): never shown again. */
    private val asksDone = HashMap<String, Long>()
    /**
     * Owner: the answer given for each ask answered, by id, sent again when
     * its member asks again for the same login: its session may have ended
     * before the answer went ([ASK_MS] kept, a code only while it is good).
     */
    private val asksAnswered = HashMap<String, Answer>()

    /**
     * [memberId]: empty when the answer came before the member's own ask: whoever brings the id, for that
     * login, then is that member. [ask]: null when the ask itself never came here.
     */
    private class Answer(val memberId: String, val ask: MemberAsk?, val msg: JsonObject)

    /** Whether [ask] is for [username] on [host]: another device may have passed it on by its site only, or by its login's own host. */
    private fun sameLogin(ask: MemberAsk, host: String, username: String): Boolean = ask.username == username &&
        (codeLoginAsked(listOf(ask.host), host, username) { it to username } != null || codeLoginAsked(listOf(host), ask.host, username) { it to username } != null)

    /**
     * The host of the login with a code that an ask for [username] on [host] is for: with the vault open
     * ([unlocked]) the shared login's own (shared with [memberId]; null: with anyone); locked, [host] if
     * such a login is known. Null: none, and the ask is dropped.
     */
    private fun askedLogin(host: String, username: String, memberId: String?, unlocked: VaultSession?): String? = try {
        if (unlocked != null) codeLoginAsked(unlocked.sharedCodeLogins(memberId), host, username) { it }?.first
        else host.takeIf { vaults.codeLoginKnown(host, username) }
    } catch (_: Exception) { null }

    /** Owner: when each member asked, for [ASKS_PER_HOUR]. */
    private val asksRate = HashMap<String, ArrayDeque<Long>>()

    /** The asks open here now, oldest first. */
    fun memberAsks(): List<MemberAsk> = synchronized(asksHeld) { asksHeld.values.map { it.ask } }

    /** The piece another device of the vault sent for [id] (its approval while locked), or null. */
    fun askPiece(id: String): Totp? = synchronized(asksHeld) { asksHeld[id]?.piece }

    private fun askHeldHere(id: String, conn: Conn): Boolean = synchronized(asksHeld) { asksHeld[id]?.conn === conn }

    /** A member's session ended: its asks stay (answered through another device), without a way back here. */
    private fun dropConn(conn: Conn) = synchronized(asksHeld) { asksHeld.values.forEach { if (it.conn === conn) it.conn = null } }

    /**
     * An ask from the member [memberId] ([name]) on [conn]; [unlocked]: the
     * unlocked vault, else this device is locked. Taken, and answered again,
     * only for a login with a code shared with that member (locked: with any
     * member, all it can tell), one open per member and login,
     * [ASKS_PER_HOUR]; anything else is dropped unanswered. Returns its id when this session
     * now holds it (new, or the same ask again).
     */
    private fun takeAsk(o: Any?, memberId: String, name: String, conn: Conn, unlocked: VaultSession?): String? {
        val m = o as? Map<*, *> ?: return null
        val id = (m["id"] as? String)?.takeIf { it.length in 1..64 } ?: return null
        val asked = (m["host"] as? String)?.takeIf { it.length in 1..253 } ?: return null
        val username = (m["username"] as? String)?.takeIf { it.length <= 1024 } ?: return null
        val agent = (m["agent"] as? String)?.trim()?.take(64) ?: ""
        val now = System.currentTimeMillis()
        val host = askedLogin(asked, username, memberId, unlocked) ?: return null
        val new = synchronized(asksHeld) {
            asksDone.values.removeIf { now - it >= ASK_MS }
            asksAnswered.keys.retainAll(asksDone.keys)
            if (id in asksDone) {
                // Answered while the member was away: the answer again, on this session.
                asksAnswered[id]?.takeIf { (it.memberId == memberId || it.memberId.isEmpty()) &&
                    (it.ask == null || sameLogin(it.ask, host, username)) && stillGood(it.msg, now) }?.let {
                    asksAnswered[id] = Answer(memberId, it.ask, it.msg)
                    conn.sendCode(CodePiece(it.msg))
                }
                return null
            }
            val held = asksHeld[id]
            if (held != null) {
                if (held.memberId != memberId && held.memberId.isNotEmpty() || !sameLogin(held.ask, host, username)) return null
                held.memberId = memberId
                held.conn = conn
                return id
            }
            if (asksHeld.values.any { it.memberId == memberId && it.ask.host == host && it.ask.username == username }) return null
            val times = asksRate.getOrPut(memberId) { ArrayDeque() }
            while (times.isNotEmpty() && now - times.first() >= 3_600_000L) times.removeFirst()
            if (times.size >= ASKS_PER_HOUR) return null
            times.addLast(now)
            HeldAsk(MemberAsk(id, host, username, name, agent, now, vaults.home, askMark()), memberId, conn).also { asksHeld[id] = it }
        }
        note("code ask taken")
        // A change grant running for this member and login (SPEC.md 6.33): Send code at once, no prompt.
        if (unlocked != null && answerByGrant(new.ask, memberId, unlocked)) return id
        // Every other device of the owner's shows it too, now or when it next connects.
        askToOwnDevices(new.ask)
        try { listener.onCodeAsk(new.ask) } catch (_: Exception) {}
        return id
    }

    /** A code answer still in its period (a decline always is). */
    private fun stillGood(msg: JsonObject, nowMs: Long): Boolean = msg["t"] != "code_give" || number(msg["until"]) * 1000 > nowMs

    /** Under asksHeld's lock: ask [id]'s answer [msg], to send when the member asks again, or asks here for the first time. */
    private fun keepAnswer(id: String, held: HeldAsk?, msg: JsonObject) {
        // Which login a code is for is not known here without the ask: only a decline is kept then.
        if (held == null && msg["t"] == "code_give") return
        asksAnswered[id] = Answer(held?.memberId ?: "", held?.ask, msg)
    }

    /** `code_ask_end` from the member: answered by another device, or it gave up. */
    private fun askEnded(id: String?, memberId: String) {
        id ?: return
        val gone = synchronized(asksHeld) {
            val h = asksHeld[id]?.takeIf { it.memberId == memberId } ?: return
            asksHeld.remove(id); asksDone[id] = System.currentTimeMillis(); h
        }
        // Answered on another device, or given up: it leaves the vault's other devices too.
        askDoneToOwnDevices(id, mapOf("t" to "code_ask_done", "id" to id) + markField())
        try { listener.onCodeAskDone(vaults.home, gone.ask.id) } catch (_: Exception) {}
    }

    /** About once a second: asks older than [ASK_MS] end. */
    private fun sweepAsks() {
        val now = System.currentTimeMillis()
        val gone = synchronized(asksHeld) {
            if (asksHeld.isEmpty()) return
            val old = asksHeld.values.filter { now - it.ask.atMs >= ASK_MS }
            old.forEach { asksHeld.remove(it.ask.id); asksDone[it.ask.id] = now }
            old
        }
        gone.forEach { try { listener.onCodeAskDone(vaults.home, it.ask.id) } catch (_: Exception) {} }
    }

    /** To the vault's other devices, on every session and link open now. */
    private fun toOwnDevices(m: JsonObject) {
        codeSessions.snapshot().forEach { it.sendCode(CodePiece(m)) }
        links.snapshot().forEach { it.sendCodePiece(m) }
    }

    private fun giveMessage(id: String, code: String, untilSec: Long, period: Long, next: String?): JsonObject =
        mapOf("t" to "code_give", "id" to id, "code" to code, "until" to untilSec, "period" to period) +
            (if (next.isNullOrEmpty()) emptyMap() else mapOf("next" to next))

    /**
     * Send code, while locked, on a device without the vault's code: its
     * [piece] of the login's code goes to the vault's other devices with the
     * ask, as a Get's would; one of them gives the code after its own
     * approval. True if a device was there to send to now. The member waits:
     * every device of the vault on the network is seen again, so each gets
     * the piece on a new session now rather than at its next one.
     */
    fun sendAskPiece(id: String, piece: Totp): Boolean {
        val held = synchronized(asksHeld) { asksHeld[id] } ?: return false
        val sent = sendCodePiece(held.ask.host, held.ask.username, piece,
            mapOf("id" to id, "member" to held.ask.member, "agent" to held.ask.agent))
        if (running) seeAgain()
        return sent
    }

    /**
     * Send code, with the code made here ([code], good until [untilSec], and
     * [next] for the period after when it is about to run out): to the
     * member, and to the vault's other devices, which pass it on if they
     * hold the member's session and drop the ask. Recorded in the activity
     * log. False if the ask is no longer open.
     */
    fun giveCode(id: String, code: String, untilSec: Long, period: Long, next: String? = null): Boolean {
        val msg = giveMessage(id, code, untilSec, period, next)
        val held = synchronized(asksHeld) {
            asksHeld.remove(id)?.also { asksDone[id] = System.currentTimeMillis(); keepAnswer(id, it, msg) }
        } ?: return false
        held.conn?.sendCode(CodePiece(msg))
        dropAskPieces(id)
        askDoneToOwnDevices(id, markField() + mapOf("t" to "code_ask_done", "id" to id, "code" to code, "until" to untilSec, "period" to period) +
            (if (next.isNullOrEmpty()) emptyMap() else mapOf("next" to next)))
        recordGiven(held.ask)
        return true
    }

    /**
     * Send code from a whole code [t] (the unlocked vault's, one kept on one
     * device, or two pieces joined): [codeToSend]. Returns what was sent,
     * or null if nothing went.
     */
    fun giveCodeOf(id: String, t: Totp, nowSec: Long = System.currentTimeMillis() / 1000): GivenCode? {
        val g = codeToSend(t, nowSec) ?: return null
        return g.takeIf { giveCode(id, g.code, g.untilSec, g.period, g.next) }
    }

    /** Decline: the member hears so, and the vault's other devices drop the ask. */
    fun declineAsk(id: String): Boolean {
        val msg = mapOf("t" to "code_declined", "id" to id)
        val held = synchronized(asksHeld) {
            asksHeld.remove(id)?.also { asksDone[id] = System.currentTimeMillis(); keepAnswer(id, it, msg) }
        } ?: return false
        held.conn?.sendCode(CodePiece(msg))
        dropAskPieces(id)
        askDoneToOwnDevices(id, mapOf("t" to "code_ask_done", "id" to id, "declined" to true) + markField())
        return true
    }

    /** The ask's pieces sent from here are not sent again. */
    private fun dropAskPieces(id: String) = synchronized(codesSent) {
        codesSent.values.removeIf { ((it.message["ask"] as? Map<*, *>)?.get("id")) == id }
    }

    /** `code_ask_done` from another device of the vault: pass the answer on to the member if its session is here, and drop the ask. */
    private fun askDone(m: JsonObject) {
        if (notOurs(m)) return
        val id = (m["id"] as? String)?.takeIf { it.length in 1..64 } ?: return
        dropAskPieces(id)
        val code = askCode(m["code"])
        val msg = if (m["declined"] == true) mapOf("t" to "code_declined", "id" to id)
            else if (code != null) giveMessage(id, code, number(m["until"]), number(m["period"]).coerceIn(1, 3600), askCode(m["next"]))
            else null
        val held = synchronized(asksHeld) {
            if (id in asksDone) return
            asksDone[id] = System.currentTimeMillis()
            // Kept without the ask too: the member may still bring it here, and not reach the device that answered.
            asksHeld.remove(id).also { if (msg != null) keepAnswer(id, it, msg) }
        } ?: return
        if (msg != null) held.conn?.sendCode(CodePiece(msg))
        try { listener.onCodeAskDone(vaults.home, id) } catch (_: Exception) {}
    }

    /** "2FA code for <site> sent to <member>" in the activity log: the unlocked vault's, or the locked box. */
    private fun recordGiven(ask: MemberAsk) {
        try {
            val s = session?.takeIf { !it.isLocked }
            if (s != null) s.noteNow("code_given", ask.member, site = ask.host)
            else vaults.recordActivity("code_given", ask.host, ask.member)
        } catch (_: Exception) {}
    }

    // member side

    /** The member's sessions with its owner's devices, open now. */
    private val memberConns = CopyOnWriteArrayList<MemberGuest>()
    /** A member's own asks, by id ([ASK_MS] after asking, then dropped). */
    private val myAsks = LinkedHashMap<String, MyAsk>()

    /** The asks still waiting, as `share_hello`'s `asks` and `code_ask` carry them. */
    private fun openAsks(): List<JsonObject> = synchronized(myAsks) {
        endOldAsks()
        myAsks.values.filter { it.state == MyAsk.State.ASKING }.map { askJson(it) }
    }

    private val askAgents = HashMap<String, String>()

    private fun askJson(a: MyAsk): JsonObject = mapOf("id" to a.id, "host" to a.host, "username" to a.username) +
        (askAgents[a.id]?.takeIf { it.isNotEmpty() }?.let { mapOf("agent" to it) } ?: emptyMap())

    private fun myAskOpen(id: String): Boolean = synchronized(myAsks) { endOldAsks(); myAsks[id]?.state == MyAsk.State.ASKING }

    /** Under myAsks' lock: asks with no answer after [ASK_MS] end; any older than [CODE_KEEP_MS] go. */
    private fun endOldAsks() {
        val now = System.currentTimeMillis()
        myAsks.values.removeIf { now - it.atMs >= CODE_KEEP_MS }
        askAgents.keys.retainAll(myAsks.keys)
        myAsks.replaceAll { _, a -> if (a.state == MyAsk.State.ASKING && now - a.atMs >= ASK_MS) a.copy(state = MyAsk.State.ENDED) else a }
    }

    /**
     * A member asks its owner's devices for [host] / [username]'s code (a
     * shared login the owner keeps a code for; SPEC.md 6.30), [agent]: the
     * agent's name for vulti-agent. Sent on every session with an owner
     * device open now and in the hello of every one that starts while it
     * waits; the owner devices are dialed now. The same login asked again
     * while waiting gives the same ask. Null without a membership.
     */
    fun askCode(host: String, username: String, agent: String = ""): String? = askCode(host, username, agent, java.util.UUID.randomUUID().toString())

    /** [askCode] under the id [id] (tests: one another ask has). */
    internal fun askCode(host: String, username: String, agent: String, id: String): String? {
        if (vaults.membership() == null) return null
        val a = synchronized(myAsks) {
            endOldAsks()
            myAsks.values.firstOrNull { it.host == host && it.username == username && it.state == MyAsk.State.ASKING }?.let {
                if (running) { seeAgain(); startDialing() }
                return it.id
            }
            val a = MyAsk(id, host, username, System.currentTimeMillis())
            myAsks[a.id] = a
            askAgents[a.id] = agent.trim().take(64)
            a
        }
        val m = mapOf("t" to "code_ask") + askJson(a)
        memberConns.snapshot().forEach { it.postAsk(m, a.id) }
        if (running) { seeAgain(); startDialing() }
        return a.id
    }

    /** The member's ask [id] and its answer now, or null (unknown, or long gone). */
    fun myAsk(id: String): MyAsk? = synchronized(myAsks) { endOldAsks(); myAsks[id] }

    /** The first `code_give` or `code_declined` for an open ask is its answer; the other owner devices hear it ended. */
    private fun takeAnswer(m: JsonObject, from: MemberGuest) {
        val id = m["id"] as? String ?: return
        val answered = synchronized(myAsks) {
            endOldAsks()
            val a = myAsks[id]?.takeIf { it.state == MyAsk.State.ASKING } ?: return
            val b = if (m.type == "code_declined") a.copy(state = MyAsk.State.DECLINED)
                else {
                    val code = askCode(m["code"]) ?: return
                    a.copy(state = MyAsk.State.GIVEN, code = code, untilSec = number(m["until"]),
                        next = askCode(m["next"]) ?: "", period = number(m["period"]).coerceIn(1, 3600))
                }
            myAsks[id] = b
            b
        }
        memberConns.snapshot().filter { it !== from }.forEach { it.post(mapOf("t" to "code_ask_end", "id" to id)) }
        try { listener.onCodeAnswer(answered) } catch (_: Exception) {}
    }

    // ------------------------------------- Ask first: a bot asks for logins (SPEC.md 6.33)
    // APP-PROTOCOL.md "A member asking for logins". An unlocked owner device
    // takes an ask (MemberHost), and a locked one that has what it needs to
    // answer (LockedMemberHost, lockedAsks); an ask is never passed on between the owner's devices. Asks are in
    // memory only; a grant and its end are in the vault's sharing record too
    // (adoptGrants), and a bot keeps its grants sealed to its own key
    // (GrantStore), so both outlast a restart.

    /**
     * An ask for logins taken here; [conn]: the member's session that brought it (null once it ended).
     * [decoy]: taken by the home's decoy (in memory only, as [VaultSession.isDecoy]): it and the real vault never list the other's.
     */
    private class HeldLoginAsk(val ask: LoginAsk, val decoy: Boolean, @Volatile var conn: Conn?)

    private val loginLock = Any()
    /** Owner: open asks for logins, by id (at most one per member). */
    private val loginAsks = LinkedHashMap<String, HeldLoginAsk>()
    /** Owner: ids answered, replaced, ended or run out here, with when: never shown again. */
    private val loginAsksDone = HashMap<String, Long>()
    /** Owner: when each member asked, for [LOGIN_ASKS_PER_HOUR]. */
    private val loginAskRate = HashMap<String, ArrayDeque<Long>>()
    /**
     * Owner: the answer for the member by ask id (member id, `login_grant` or
     * `login_declined`, until when in ms): sent on each session that member
     * opens until then, as its session may have ended before it went.
     */
    private val loginAnswers = HashMap<String, Triple<String, JsonObject, Long>>()
    /** Owner: the Allows running, from here or another device of the vault (`login_ask_done`), by ask id. */
    private val grantsRunning = LinkedHashMap<String, RunningGrant>()
    /** Owner: End access, by ask id (member id, the grant's end): `login_end` on each session with that member until then. */
    private val loginEnds = HashMap<String, Pair<String, Long>>()
    /** Owner: `login_ask_done` and `login_end` for the vault's own devices, sent again on each new session (key, until ms, message). */
    private val loginOwnSent = LinkedHashMap<String, Pair<Long, JsonObject>>()
    /** Owner: when each member's use of each login was last recorded (once per login and hour). */
    private val loginUsedAt = HashMap<String, Long>()
    /** Owner: the sessions with members open now. */
    private val memberHosts = CopyOnWriteArrayList<MemberHost>()

    /** How long an ask for logins stays open ([LOGIN_ASK_MS]; shorter in tests). */
    @Volatile internal var loginAskMs = LOGIN_ASK_MS

    /**
     * Owner: the asks for logins open here now, oldest first: those the open vault took itself.
     * None while it is locked (another home's may be open), and none of the real vault's in its decoy.
     */
    fun loginAsks(): List<LoginAsk> {
        val s = session?.takeIf { !it.isLocked } ?: return emptyList()
        return synchronized(loginLock) { loginAsks.values.filter { it.decoy == s.isDecoy }.map { it.ask } }
    }

    /** Owner: the Allows running now (member, logins, until), from this device or another of the vault. No passwords. */
    fun loginGrants(): List<RunningGrant> {
        sweepLogins()
        val members = try { session?.takeIf { !it.isLocked }?.sharedState()?.members?.map { it.id }?.toSet() } catch (_: Exception) { null }
        return synchronized(loginLock) {
            // A member removed meanwhile has nothing running (it drops its grants as it leaves).
            if (members != null) grantsRunning.values.removeIf { it.memberId !in members }
            grantsRunning.values.toList()
        }
    }

    /** About once a second (and when read): asks after [loginAskMs] end, grants and ends past their time go. */
    private fun sweepLogins() {
        val now = System.currentTimeMillis()
        val nowSec = now / 1000
        val gone: List<String>
        val grantsGone: Boolean
        synchronized(loginLock) {
            val old = loginAsks.values.filter { now - it.ask.atMs >= loginAskMs }
            old.forEach { loginAsks.remove(it.ask.id); loginAsksDone[it.ask.id] = now }
            gone = old.map { it.ask.id }
            loginAsksDone.values.removeIf { now - it >= loginAskMs + 60_000 }
            loginAnswers.values.removeIf { now >= it.third }
            grantsGone = grantsRunning.values.removeIf { it.untilSec <= nowSec }
            loginEnds.values.removeIf { it.second <= nowSec }
            loginUsedAt.values.removeIf { now - it >= 3_600_000L }
        }
        gone.forEach { try { listener.onLoginAskDone(it) } catch (_: Exception) {} }
        dropLockedAsks { now - it.atMs >= loginAskMs }
        if (grantsGone) try { listener.onLoginGrants() } catch (_: Exception) {}
    }

    /** A member's session ended: its asks stay (it may ask again on another), without a way back here. */
    private fun dropLoginConn(conn: Conn) = synchronized(loginLock) {
        loginAsks.values.forEach { if (it.conn === conn) it.conn = null }
        lockedAsks.values.forEach { if (it.conn === conn) it.conn = null }
    }

    // ---- while locked

    private class HeldLockedAsk(val ask: LockedLoginAsk, @Volatile var conn: Conn?)

    /** Owner, locked: a bot's open asks for logins, by id (at most one per member). Under [loginLock]. */
    private val lockedAsks = LinkedHashMap<String, HeldLockedAsk>()

    /**
     * Owner: the asks for logins waiting while this vault is locked, oldest
     * first. The bot hears nothing of it until an answer: its owner is told
     * the same words whether a device holds the ask or none does.
     */
    fun lockedLoginAsks(): List<LockedLoginAsk> {
        if (session?.isLocked == false) return emptyList()
        // One of a member removed meanwhile is over.
        val members = try { vaults.mainRoster()?.members?.map { it.id }?.toSet() } catch (_: Exception) { null } ?: return emptyList()
        return synchronized(loginLock) { lockedAsks.values.map { it.ask }.filter { it.memberId in members } }
    }

    private fun dropLockedAsks(which: (LockedLoginAsk) -> Boolean) {
        val any = synchronized(loginLock) { lockedAsks.values.removeIf { which(it.ask) } }
        if (any) try { listener.onLockedLoginAsks() } catch (_: Exception) {}
    }

    private fun holdsLockedAsk(conn: Conn): Boolean = synchronized(loginLock) { lockedAsks.values.any { it.conn === conn } }

    /** `login_ask` on a locked owner device, from the member [mem] it kept: taken, with the limits of [takeLoginAsk], when it has logins of a bot's to give. */
    private fun takeLockedLoginAsk(o: Any?, mem: KeptMember, conn: Conn) {
        val m = (o as? Map<*, *>)?.takeIf { mem.bot } ?: return
        val id = (m["id"] as? String)?.takeIf { it.length in 1..64 } ?: return
        val mark = (m["mark"] as? String).orEmpty()
        if (mark.isNotEmpty() && mark != askMark()) return
        val raw = m["logins"] as? List<*> ?: return
        if (raw.size !in 1..LOGIN_ASK_MAX) return
        val ids = raw.mapNotNull { (it as? String)?.takeIf { s -> s.length in 1..128 } }.distinct()
        val purpose = (m["purpose"] as? String)?.takeIf { it == "use" || it == "change" } ?: return
        if (ids.isEmpty() || session?.isLocked == false || vaults.lockedBots() == null) return
        val reason = ((m["reason"] as? String) ?: "").replace(Regex("\\s+"), " ").trim().take(LOGIN_ASK_REASON_MAX)
        val now = System.currentTimeMillis()
        synchronized(loginLock) {
            // Answered already: [loginsOwed] says so on each session.
            if (id in loginAsksDone) return
            lockedAsks[id]?.let { if (it.ask.memberId == mem.id) it.conn = conn; return }
            // One taken before the lock keeps its time and counts once toward the hour.
            val before = loginAsks[id]?.takeIf { it.ask.memberId == mem.id }?.ask?.atMs
            if (before == null) {
                val times = loginAskRate.getOrPut(mem.id) { ArrayDeque() }
                while (times.isNotEmpty() && now - times.first() >= 3_600_000L) times.removeFirst()
                if (times.size >= LOGIN_ASKS_PER_HOUR) return
                times.addLast(now)
            }
            lockedAsks.values.filter { it.ask.memberId == mem.id }.map { it.ask.id }.forEach { lockedAsks.remove(it); loginAsksDone[it] = now }
            lockedAsks[id] = HeldLockedAsk(LockedLoginAsk(id, mem.id, ids, purpose, reason, before ?: now, vaults.home), conn)
        }
        note("login ask taken, locked")
        try { listener.onLockedLoginAsks() } catch (_: Exception) {}
    }

    /**
     * Allow, while locked, after one user check opened [bots]
     * ([QuickTier.lockedBots]): [ids] of the ask's logins for [minutes], as
     * [allowLogins] does, but from what the vault left here for its bots and
     * with no 2FA codes. The vault's sharing record gets the grant at this
     * device's next unlock ([adoptGrants]). Null: the ask is no longer open,
     * the bot is no longer a member, or none of [ids] is there.
     */
    fun allowLockedLogins(askId: String, bots: List<LockedBot>, ids: List<String>, minutes: Int): RunningGrant? {
        val mins = minutes.coerceIn(1, LOGIN_GRANT_MINUTES.max())
        if (session?.isLocked == false) return null
        val held = synchronized(loginLock) { lockedAsks[askId] } ?: return null
        val ask = held.ask
        val bot = bots.firstOrNull { it.id == ask.memberId } ?: return null
        // Still a member, with the key its logins were kept for.
        if (vaults.mainRoster()?.members?.any { it.id == bot.id && it.key.contentEquals(bot.key) } != true) return null
        val byId = bot.logins.associateBy { it.id }
        val logins = ids.distinct().filter { it in ask.ids }.mapNotNull { byId[it] }
        if (logins.isEmpty()) return null
        val now = System.currentTimeMillis()
        val until = now / 1000 + mins * 60L
        val sealed = try { B64.encode(sealLoginGrant(bot.key, LoginGrant(askId, bot.id, until.toULong(), ask.purpose, logins))) } catch (_: Exception) { return null }
        val msg: JsonObject = mapOf("t" to "login_grant", "id" to askId, "grant" to sealed) + markField()
        val grant = RunningGrant(askId, bot.id, bot.name, logins.map { it.id }, until, ask.purpose, 0, now / 1000)
        synchronized(loginLock) {
            if (lockedAsks.remove(askId) == null) return null
            loginAsks.remove(askId)
            loginAsksDone[askId] = now
            loginAnswers[askId] = Triple(bot.id, msg, ask.atMs + loginAskMs)
            grantsRunning[askId] = grant
        }
        // Kept before it goes, so End access is there whatever happens next.
        try {
            vaults.keepLockedGrant(bot.id, uniffi.vulti_ffi.MemberGrant(askId, grant.ids, 0u, ask.purpose, grant.atSec.toULong(), until.toULong()))
        } catch (_: Exception) { note("grant: not kept") }
        held.conn?.sendCode(CodePiece(msg))
        loginToOwnDevices("done:$askId", mapOf("t" to "login_ask_done", "id" to askId, "member" to bot.id, "at" to grant.atSec, "until" to until,
            "logins" to grant.ids, "keys" to 0, "purpose" to ask.purpose, "grant" to sealed), maxOf(until * 1000, ask.atMs + loginAskMs))
        note("login ask allowed, locked")
        try { listener.onLockedLoginAsks() } catch (_: Exception) {}
        try { listener.onLoginGrants() } catch (_: Exception) {}
        return grant
    }

    /** Decline, while locked: as [declineLoginAsk]. False if it is no longer open. */
    fun declineLockedAsk(askId: String): Boolean {
        val msg: JsonObject = mapOf("t" to "login_declined", "id" to askId) + markField()
        val held = synchronized(loginLock) {
            lockedAsks.remove(askId)?.also {
                loginAsks.remove(askId)
                loginAsksDone[askId] = System.currentTimeMillis()
                loginAnswers[askId] = Triple(it.ask.memberId, msg, it.ask.atMs + loginAskMs)
            }
        } ?: return false
        held.conn?.sendCode(CodePiece(msg))
        loginToOwnDevices("done:$askId", mapOf("t" to "login_ask_done", "id" to askId, "member" to held.ask.memberId, "declined" to true),
            held.ask.atMs + loginAskMs)
        try { listener.onLockedLoginAsks() } catch (_: Exception) {}
        return true
    }

    /** The locked grants already being put in the open vault. Under [loginLock]. */
    private val lockedGrantsKept = HashSet<String>()

    /** The grants allowed here while locked go into the open vault's sharing record, and its activity log. */
    private fun keepLockedGrants(s: VaultSession) {
        val waiting = try { if (vaults.isHomeVault(s.vaultBytes)) vaults.lockedGrants() else return } catch (_: Exception) { return }
        if (waiting.isEmpty()) return
        val done = HashSet<String>()
        for ((member, g) in waiting) {
            // Once each: saving one calls back here through the vault's own listeners.
            if (!synchronized(loginLock) { lockedGrantsKept.add(g.id) }) continue
            try {
                if (g.until.toLong() > nowSeconds()) s.saveGrant(member, g)
                val name = s.sharedState().members.firstOrNull { it.id == member }?.name
                if (name != null) s.noteNow("login_allowed", name, g.ids.size, site = ((g.until - g.at) / 60uL).toString(), at = g.at)
                done += g.id
            } catch (_: Exception) {
                synchronized(loginLock) { lockedGrantsKept.remove(g.id) }
                note("grant: not kept")
            }
        }
        try { vaults.dropLockedGrants(done) } catch (_: Exception) {}
    }

    /**
     * Owner: the grants the unlocked vault's sharing record has: one allowed
     * before a restart or on another device runs here, one ended there ends
     * here (and the member hears it), and one ended here while the vault was
     * locked is ended there.
     */
    private fun adoptGrants(s: VaultSession) {
        if (s.isLocked || !s.ready || s.isDecoy) return
        keepLockedGrants(s)
        val nowSec = nowSeconds()
        val all = try { s.sharedState().members.filter { it.agent }.flatMap { m -> m.grants.map { m to it } } } catch (_: Exception) { return }
        val ends = ArrayList<Pair<String, uniffi.vulti_ffi.MemberGrant>>()
        val late = ArrayList<String>()
        var changed = false
        synchronized(loginLock) {
            for ((m, g) in all) {
                if (g.until.toLong() <= nowSec) continue
                if (g.ended) {
                    if (grantsRunning.remove(g.id) != null) changed = true
                    if (g.id !in loginEnds) ends += m.id to g
                } else if (g.id in loginEnds) late += g.id
                else if (g.id !in grantsRunning) {
                    grantsRunning[g.id] = RunningGrant(g.id, m.id, m.name, g.ids, g.until.toLong(), g.purpose, g.keys.toInt(), g.at.toLong())
                    changed = true
                }
            }
        }
        ends.forEach { (member, g) -> endHere(g.id, member, g.until.toLong()) }
        late.forEach { try { s.endGrant(it) } catch (_: Exception) {} }
        if (changed) try { listener.onLoginGrants() } catch (_: Exception) {}
    }

    /** What this device owes member [memberId] on a new session: answers to its asks, and End access for its grants. */
    private fun loginsOwed(memberId: String): List<JsonObject> = synchronized(loginLock) {
        val now = System.currentTimeMillis()
        loginAnswers.values.filter { it.first == memberId && now < it.third }.map { CodesAhead.sentAt(it.second, now / 1000) } +
            loginEnds.entries.filter { it.value.first == memberId && it.value.second * 1000 > now }.map { mapOf("t" to "login_end", "id" to it.key) }
    }

    /** [m] to the vault's own devices now, and again on each new session until [untilMs] ([loginOwnWaiting]). */
    private fun loginToOwnDevices(key: String, plain: JsonObject, untilMs: Long) {
        // `login_ask_done` and `login_end` say which vault they are of, as the other first messages do.
        val m: JsonObject = plain + markField()
        synchronized(loginOwnSent) { loginOwnSent[key] = untilMs to m }
        toOwnDevices(m)
    }

    private fun loginOwnWaiting(): List<JsonObject> = synchronized(loginOwnSent) {
        val now = System.currentTimeMillis()
        loginOwnSent.values.removeIf { now >= it.first }
        loginOwnSent.values.map { it.second }
    }

    /**
     * `login_ask` (or one of `share_hello`'s `login_asks`) from [mem] on
     * [conn]: taken only while [s] is unlocked, from a current member that is
     * a bot on Ask first, keeping only ids it has as ask first; one open per
     * member (a new one replaces it), [LOGIN_ASKS_PER_HOUR]. The same ask
     * again only finds its session; an answered one is answered again.
     */
    private fun takeLoginAsk(o: Any?, mem: SharedMember, conn: Conn, s: VaultSession) {
        val m = o as? Map<*, *> ?: return
        val id = (m["id"] as? String)?.takeIf { it.length in 1..64 } ?: return
        synchronized(loginLock) {
            if (id in loginAsksDone) {
                loginAnswers[id]?.takeIf { it.first == mem.id && System.currentTimeMillis() < it.third }?.let { conn.sendCode(CodePiece(CodesAhead.sentAt(it.second, nowSeconds()))) }
                return
            }
            loginAsks[id]?.let { if (it.ask.memberId == mem.id) it.conn = conn; return }
        }
        if (s.isLocked) return
        val raw = m["logins"] as? List<*> ?: return
        if (raw.size !in 1..LOGIN_ASK_MAX) return
        val purpose = (m["purpose"] as? String)?.takeIf { it == "use" || it == "change" } ?: return
        val current = try { s.sharedState().members.firstOrNull { it.id == mem.id } } catch (_: Exception) { null }
            ?.takeIf { it.agent } ?: return
        // A bot on Always available still asks for its secret keys: its ask-first list decides.
        val askFirst = try { s.memberLoginsNow(mem.id).askFirst } catch (_: Exception) { return }.associateBy { it.id }
        val logins = raw.mapNotNull { it as? String }.distinct().mapNotNull { askFirst[it] }
        if (logins.isEmpty()) return
        val reason = ((m["reason"] as? String) ?: "").replace(Regex("\\s+"), " ").trim().take(LOGIN_ASK_REASON_MAX)
        val agent = (m["agent"] as? String)?.trim()?.take(64) ?: ""
        val now = System.currentTimeMillis()
        val ask = LoginAsk(id, mem.id, current.name, agent, purpose, reason, logins, now, vaults.home)
        val replaced = synchronized(loginLock) {
            if (id in loginAsksDone || id in loginAsks) return
            val times = loginAskRate.getOrPut(mem.id) { ArrayDeque() }
            while (times.isNotEmpty() && now - times.first() >= 3_600_000L) times.removeFirst()
            if (times.size >= LOGIN_ASKS_PER_HOUR) return
            times.addLast(now)
            val old = loginAsks.values.filter { it.ask.memberId == mem.id }.map { it.ask.id }
            old.forEach { loginAsks.remove(it); loginAsksDone[it] = now }
            loginAsks[id] = HeldLoginAsk(ask, s.isDecoy, conn)
            old
        }
        note("login ask taken")
        replaced.forEach { try { listener.onLoginAskDone(it) } catch (_: Exception) {} }
        try { s.noteNow("login_ask", current.name, logins.size) } catch (_: Exception) {}
        try { listener.onLoginAsk(ask) } catch (_: Exception) {}
    }

    /** `login_ask_end` from the member: answered on another device, or it gave up. */
    private fun loginAskEnded(id: String?, memberId: String) {
        id ?: return
        dropLockedAsks { it.id == id && it.memberId == memberId }
        synchronized(loginLock) {
            loginAsks[id]?.takeIf { it.ask.memberId == memberId } ?: return
            loginAsks.remove(id); loginAsksDone[id] = System.currentTimeMillis()
        }
        try { listener.onLoginAskDone(id) } catch (_: Exception) {}
    }

    /**
     * Allow, after one user check: [ids] (of the ask's logins, those ticked)
     * for [minutes] (one of [LOGIN_GRANT_MINUTES]). Their passwords and notes
     * are read from the unlocked vault, sealed to the member's key and sent
     * on its session (or its next one within the ask's 10 minutes), with the
     * 2FA codes of the next [CODES_AHEAD_SEC] for those that have one; the
     * vault's other devices drop the ask and show the grant, which the
     * sharing record keeps until its end. Null: the ask is
     * no longer open, the vault is locked, or none of [ids] is still ask
     * first for that member.
     */
    fun allowLogins(askId: String, ids: List<String>, minutes: Int): RunningGrant? {
        val m = minutes.coerceIn(1, LOGIN_GRANT_MINUTES.max())
        return allowLoginsUntil(askId, ids, nowSeconds() + m * 60L, m)
    }

    /** [allowLogins] with its end [untilSec] given (tests: a grant that runs out in seconds). */
    internal fun allowLoginsUntil(askId: String, ids: List<String>, untilSec: Long, minutes: Int): RunningGrant? {
        val s = session?.takeIf { !it.isLocked && it.ready } ?: return null
        val held = synchronized(loginLock) { loginAsks[askId] } ?: return null
        val ask = held.ask
        val member = s.sharedState().members.firstOrNull { it.id == ask.memberId && it.agent } ?: return null
        val askFirst = try { s.memberLoginsNow(member.id).askFirst } catch (_: Exception) { return null }
        val still = askFirst.map { it.id }.toSet()
        val chosen = ids.distinct().filter { id -> id in still && ask.logins.any { it.id == id } }
        val byId = s.contents.entries.associateBy { it.id }
        val logins = chosen.mapNotNull { id ->
            byId[id]?.let { grantItem(it) }
        }
        if (logins.isEmpty()) return null
        val sealed = try { B64.encode(sealLoginGrant(member.key, LoginGrant(askId, member.id, untilSec.toULong(), ask.purpose, logins))) }
            catch (_: Exception) { return null }
        val now = System.currentTimeMillis()
        // Only the codes the prompt named: a login that got its code since then is asked for as usual.
        val named = ask.logins.filter { it.ownerCode }.map { it.id }.toSet()
        val coded = askFirst.filter { it.ownerCode && it.id in named }.map { it.id }.toSet()
        val ahead = logins.map { it.id }.filter { it in coded }.mapNotNull { id -> byId[id]?.totp?.takeIf { it.piece.toInt() == 0 && !it.fixed }?.let { CodesAhead.of(it, now / 1000) }?.let { id to it } }
        val msg: JsonObject = mapOf("t" to "login_grant", "id" to askId, "grant" to sealed) + sessionMarkField(held.conn) +
            (if (ahead.isEmpty()) emptyMap() else mapOf("codes" to ahead.map { (id, c) -> c.json(id) }))
        val grant = RunningGrant(askId, member.id, member.name, logins.map { it.id }, untilSec, ask.purpose, logins.count { it.kind == SECRET_KIND }, now / 1000)
        synchronized(loginLock) {
            if (loginAsks.remove(askId) == null) return null
            loginAsksDone[askId] = now
            loginAnswers[askId] = Triple(member.id, msg, ask.atMs + loginAskMs)
            grantsRunning[askId] = grant
        }
        // Kept before it goes, so End access is there whatever happens next.
        try {
            s.saveGrant(member.id, uniffi.vulti_ffi.MemberGrant(askId, grant.ids, grant.keys.toUInt(), ask.purpose, grant.atSec.toULong(), untilSec.toULong()))
        } catch (_: Exception) { note("grant: not kept") }
        held.conn?.sendCode(CodePiece(CodesAhead.sentAt(msg, nowSeconds())))
        // The sealed grant goes too: a device holding the member's session for the ask passes it on (it reads nothing).
        loginToOwnDevices("done:$askId", mapOf("t" to "login_ask_done", "id" to askId, "member" to member.id, "at" to grant.atSec, "until" to untilSec,
            "logins" to grant.ids, "keys" to grant.keys, "purpose" to ask.purpose, "grant" to sealed), maxOf(untilSec * 1000, ask.atMs + loginAskMs))
        try {
            ahead.forEach { (id, _) -> s.note("code_given", member.name, site = byId.getValue(id).host) }
            s.noteNow("login_allowed", member.name, logins.size, site = minutes.toString())
        } catch (_: Exception) {}
        note("login ask allowed")
        try { listener.onLoginAskDone(askId) } catch (_: Exception) {}
        try { listener.onLoginGrants() } catch (_: Exception) {}
        return grant
    }

    /** Decline: the member hears so, and the vault's other devices drop the ask. False if it is no longer open. */
    fun declineLoginAsk(askId: String): Boolean {
        val held = synchronized(loginLock) {
            loginAsks.remove(askId)?.also {
                val msg: JsonObject = mapOf("t" to "login_declined", "id" to askId) + sessionMarkField(it.conn)
                loginAsksDone[askId] = System.currentTimeMillis()
                loginAnswers[askId] = Triple(it.ask.memberId, msg, it.ask.atMs + loginAskMs)
            }
        } ?: return false
        synchronized(loginLock) { loginAnswers[askId]?.second }?.let { held.conn?.sendCode(CodePiece(it)) }
        loginToOwnDevices("done:$askId", mapOf("t" to "login_ask_done", "id" to askId, "member" to held.ask.memberId, "declined" to true),
            held.ask.atMs + loginAskMs)
        try { session?.takeIf { !it.isLocked }?.noteNow("login_declined", held.ask.member) } catch (_: Exception) {}
        try { listener.onLoginAskDone(askId) } catch (_: Exception) {}
        return true
    }

    /**
     * End access, on any owner device: the member drops the grant [askId]
     * (`login_end` now and on each session it opens before the grant's end),
     * and so do the vault's other devices, which pass it on too. False if no
     * such grant is running here.
     */
    fun endLoginAccess(askId: String): Boolean {
        val g = synchronized(loginLock) { grantsRunning.remove(askId) } ?: return false
        endHere(askId, g.memberId, g.untilSec)
        try { session?.takeIf { !it.isLocked }?.endGrant(askId) } catch (_: Exception) { note("grant end: not kept") }
        try { session?.takeIf { !it.isLocked }?.noteNow("login_ended", g.member) } catch (_: Exception) {}
        try { listener.onLoginGrants() } catch (_: Exception) {}
        return true
    }

    private fun endHere(askId: String, memberId: String, untilSec: Long) {
        synchronized(loginLock) { loginEnds[askId] = memberId to untilSec; loginAnswers.remove(askId) }
        val msg: JsonObject = mapOf("t" to "login_end", "id" to askId)
        memberHosts.snapshot().filter { it.member?.id == memberId }.forEach { it.sendCode(CodePiece(msg)) }
        loginToOwnDevices("end:$askId", mapOf("t" to "login_end", "id" to askId, "member" to memberId, "until" to untilSec), untilSec * 1000)
    }

    /** `login_ask_done` or `login_end` from another device of the vault. */
    private fun loginOwnMessage(m: JsonObject) {
        if (notOurs(m)) return
        val id = (m["id"] as? String)?.takeIf { it.length in 1..64 } ?: return
        val memberId = (m["member"] as? String)?.takeIf { it.length in 1..64 }
        val now = System.currentTimeMillis()
        if (m.type == "login_end") {
            val (fresh, had) = synchronized(loginLock) { (id !in loginEnds) to grantsRunning.remove(id) }
            val who = memberId ?: had?.memberId ?: return
            val until = number(m["until"]).takeIf { it > 0 } ?: had?.untilSec ?: (now / 1000 + LOGIN_GRANT_MINUTES.max() * 60L)
            if (fresh) endHere(id, who, until)
            session?.let(::adoptGrants)
            if (had != null) try { listener.onLoginGrants() } catch (_: Exception) {}
            return
        }
        if (m.type != "login_ask_done" || memberId == null) return
        val until = number(m["until"])
        val declined = m["declined"] == true
        val name = try { session?.takeIf { !it.isLocked }?.sharedState()?.members?.firstOrNull { it.id == memberId }?.name } catch (_: Exception) { null }
        val grantMsg = (m["grant"] as? String)?.takeIf { it.length in 1..200_000 }?.let { mapOf("t" to "login_grant", "id" to id, "grant" to it) }
        val answer: JsonObject? = if (declined) mapOf("t" to "login_declined", "id" to id) else grantMsg
        var added = false
        var lockedConn: Conn? = null
        var wasLocked = false
        val held = synchronized(loginLock) {
            val h = loginAsks.remove(id)
            lockedAsks.remove(id)?.let { wasLocked = true; if (it.ask.memberId == memberId) lockedConn = it.conn }
            loginAsksDone[id] = now
            if (answer != null && id !in loginEnds) loginAnswers[id] = Triple(memberId, answer, now + loginAskMs)
            if (!declined && until > now / 1000 && id !in loginEnds && id !in grantsRunning) {
                val purpose = (m["purpose"] as? String)?.takeIf { it == "use" || it == "change" } ?: "use"
                grantsRunning[id] = RunningGrant(id, memberId, name ?: h?.ask?.member ?: "a bot", strings(m["logins"]).take(LOGIN_ASK_MAX), until, purpose,
                    number(m["keys"]).toInt().coerceIn(0, LOGIN_ASK_MAX), number(m["at"]).takeIf { it in 1..(now / 1000) } ?: (now / 1000))
                added = true
            }
            h
        }
        if (held != null && answer != null && held.ask.memberId == memberId) held.conn?.sendCode(CodePiece(answer))
        if (answer != null) lockedConn?.sendCode(CodePiece(answer))
        if (held != null) try { listener.onLoginAskDone(id) } catch (_: Exception) {}
        if (wasLocked) try { listener.onLockedLoginAsks() } catch (_: Exception) {}
        if (added) try { listener.onLoginGrants() } catch (_: Exception) {}
    }

    /** `login_used` (or `share_hello`'s): the member's Gets of granted logins, in the activity log once per login and hour. */
    private fun takeLoginUsed(v: Any?, mem: SharedMember, s: VaultSession) {
        val list = (v as? List<*>).orEmpty().takeLast(LOGIN_USES_MAX)
        if (list.isEmpty() || s.isLocked) return
        // A login by its site; a secret key (never in sharedLogins) by its title.
        val shared = try {
            sharedLogins(s.sharedState(mem.id), s.contents.entries).associate { it.id to it.host } +
                s.memberLoginsNow(mem.id).askFirst.filter { it.kind == SECRET_KIND }.associate { it.id to keyName(it.title) }
        } catch (_: Exception) { return }
        val now = System.currentTimeMillis()
        val sites = list.mapNotNull { u -> ((u as? Map<*, *>)?.get("id") as? String)?.takeIf { it in shared } }.distinct().filter { id ->
            synchronized(loginLock) {
                val key = mem.id + "\u0000" + id
                val last = loginUsedAt[key]
                if (last != null && now - last < 3_600_000L) false else { loginUsedAt[key] = now; true }
            }
        }.map { shared.getValue(it) }
        if (sites.isEmpty()) return
        try {
            sites.dropLast(1).forEach { s.note("login_used", mem.name, site = it) }
            s.noteNow("login_used", mem.name, site = sites.last())
        } catch (_: Exception) {}
    }

    /**
     * A code ask from [memberId] while a change grant of its for that login
     * runs here (SPEC.md 6.33), in the first [CHANGE_CODES_SEC] after its
     * Allow: Send code at once with the unlocked vault's code, no prompt.
     * True if it went.
     */
    private fun answerByGrant(ask: MemberAsk, memberId: String, s: VaultSession): Boolean {
        if (s.isLocked || s.isDecoy || memberId.isEmpty()) return false
        val nowSec = nowSeconds()
        val ids = synchronized(loginLock) {
            grantsRunning.values.filter { it.memberId == memberId && it.purpose == "change" && it.untilSec > nowSec && nowSec < it.atSec + CHANGE_CODES_SEC }.flatMap { it.ids }.toSet()
        }
        if (ids.isEmpty()) return false
        val t = try {
            codeLoginAsked(s.contents.entries.filter { !it.deleted && it.id in ids && it.totp != null }, ask.host, ask.username) { it.host to it.username }?.totp
        } catch (_: Exception) { null } ?: return false
        note("code ask answered by a change grant")
        // Not held any more: the vault's other device, which the grant lets answer too, was first. Nothing is left to ask here.
        return giveCodeOf(ask.id, t) != null || synchronized(asksHeld) { ask.id !in asksHeld }
    }

    // member side (vulti-agent)

    private val myLoginLock = Any()
    /** Member: its own asks for logins, by id. */
    private val myLoginAsks = LinkedHashMap<String, MyLoginAsk>()
    /** Member: the grants it holds, by ask id, until each one's end; [grantStore] keeps them over a restart. */
    private val myGrants = LinkedHashMap<String, LoginGrant>()
    /** Member: the 2FA codes that came with a grant, by ask id and login id, while the grant is held. In memory only. */
    private val myCodes = HashMap<String, Map<String, CodesAhead>>()
    /** Member: when it asked, for [LOGIN_ASKS_PER_HOUR]. */
    private val myLoginRate = ArrayDeque<Long>()
    /**
     * Member: what the bot itself saved for a granted login (a new password,
     * username or notes), by login id: in memory only, while a grant holds the
     * login; its save went to the owner sealed. Never written to a file here.
     */
    private val myPending = HashMap<String, Credential>()
    /** Member: Gets of granted logins not reported yet (login id, Unix seconds), the newest [LOGIN_USES_MAX]. */
    private val loginUses = ArrayList<Pair<String, Long>>()

    /**
     * Member: opens a `login_grant` sealed to this device's key
     * (`openLoginGrant(key, ownKey, sealed)`, under whatever approval the key
     * needs). Unset: grants are not taken.
     */
    @Volatile var openGrant: ((ByteArray) -> LoginGrant)? = null

    /** Member: where its grants outlast a restart, each sealed to this device's key. Unset: in memory only. */
    @Volatile var grantStore: GrantStore? = null

    /** Member: the grants [grantStore] kept, that are for this membership and not over. Once, after [openGrant] is set. */
    fun restoreGrants() {
        val opener = openGrant ?: return
        val kept = try { grantStore?.load().orEmpty() } catch (_: Exception) { return }
        if (kept.isEmpty()) return
        val me = vaults.membership()?.member
        synchronized(myLoginLock) {
            kept.forEach { b ->
                val g = try { opener(b) } catch (_: Exception) { note("grant: not opened"); null } ?: return@forEach
                if (g.member == me && g.until.toLong() > nowSeconds()) myGrants[g.id] = g
            }
            if (myGrants.size != kept.size) keepMyGrants()
        }
    }

    /** Under myLoginLock, whenever [myGrants] changed. */
    private fun keepMyGrants() {
        val store = grantStore ?: return
        try {
            val own = deviceKey?.invoke() ?: return
            store.save(myGrants.values.map { sealLoginGrant(own, it) })
        } catch (_: Exception) { note("grant: not kept") }
    }

    private fun loginAskJson(a: MyLoginAsk): JsonObject = mapOf("id" to a.id, "logins" to a.logins, "purpose" to a.purpose, "reason" to a.reason) +
        (if (a.agent.isEmpty()) emptyMap() else mapOf("agent" to a.agent))

    /** Under myLoginLock: asks with no answer after [loginAskMs] end; grants past their end go. */
    private fun endOldLoginAsks() {
        val now = System.currentTimeMillis()
        myLoginAsks.replaceAll { _, a -> if (a.state == MyLoginAsk.State.ASKING && now - a.atMs >= loginAskMs) a.copy(state = MyLoginAsk.State.NO_ANSWER) else a }
        if (myGrants.values.removeIf { it.until.toLong() <= now / 1000 }) keepMyGrants()
        dropPendingUngranted()
        myCodes.entries.removeIf { (id, codes) -> id !in myGrants || codes.values.none { it.at(config.codesClock()) != null } }
        // Kept a day for myLoginAsk, then forgotten.
        myLoginAsks.values.removeIf { now - it.atMs >= 86_400_000L }
    }

    /** Under myLoginLock: what the bot saved goes with the last grant holding its login. */
    private fun dropPendingUngranted() {
        if (myPending.isEmpty()) return
        val held = myGrants.values.flatMap { g -> g.logins.map { it.id } }.toSet()
        myPending.keys.retainAll(held)
    }

    /**
     * Member: the bot saved [cred] for granted login [loginId] (its save went
     * to the owner, sealed): kept in memory while a grant holds the login, so
     * a Get gives what it set. False (nothing kept) if no grant holds it now.
     */
    fun notePendingChange(loginId: String, cred: Credential): Boolean = synchronized(myLoginLock) {
        endOldLoginAsks()
        if (myGrants.values.none { g -> g.logins.any { it.id == loginId } }) return false
        myPending[loginId] = cred
        true
    }

    /** Member: what the bot saved for granted login [loginId] while its grant lasts, or null. */
    fun pendingChange(loginId: String): Credential? = synchronized(myLoginLock) { endOldLoginAsks(); myPending[loginId] }

    /** The open asks for logins, as `share_hello`'s `login_asks` carries them. */
    private fun openLoginAsks(): List<JsonObject> = synchronized(myLoginLock) {
        endOldLoginAsks()
        myLoginAsks.values.filter { it.state == MyLoginAsk.State.ASKING }.map { loginAskJson(it) }
    }

    /**
     * Member (vulti-agent): ask the owner to allow ask-first logins [ids]
     * (1 to [LOGIN_ASK_MAX], from its package's `askFirst`), to [purpose]
     * ("use" or "change"), with [reason] in its own words. It replaces an
     * open one. Sent on every session with an owner device open now and in
     * the hello of each that starts while it is open; the owner devices are
     * dialed now. Null without a membership; ProtocolException for a bad ask
     * or more than [LOGIN_ASKS_PER_HOUR] in an hour.
     */
    fun askLogins(ids: List<String>, purpose: String, reason: String, agent: String = ""): String? {
        if (vaults.membership() == null) return null
        val clean = ids.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (clean.isEmpty() || clean.size > LOGIN_ASK_MAX) throw ProtocolException("1 to $LOGIN_ASK_MAX logins in one ask")
        if (purpose != "use" && purpose != "change") throw ProtocolException("purpose is use or change")
        val now = System.currentTimeMillis()
        val cleaned = reason.replace(Regex("\\s+"), " ").trim().take(LOGIN_ASK_REASON_MAX)
        val reused = synchronized(myLoginLock) {
            endOldLoginAsks()
            myLoginAsks.values.firstOrNull {
                it.state == MyLoginAsk.State.ASKING && it.logins == clean && it.purpose == purpose && it.reason == cleaned
            }
        }
        if (reused != null) {
            val m = mapOf("t" to "login_ask") + memberMarkField() + loginAskJson(reused)
            memberConns.snapshot().forEach { it.post(m); it.check() }
            if (running) { seeAgain(); startDialing() }
            return reused.id
        }
        val (a, old) = synchronized(myLoginLock) {
            endOldLoginAsks()
            while (myLoginRate.isNotEmpty() && now - myLoginRate.first() >= 3_600_000L) myLoginRate.removeFirst()
            if (myLoginRate.size >= LOGIN_ASKS_PER_HOUR) throw ProtocolException("at most $LOGIN_ASKS_PER_HOUR asks an hour")
            myLoginRate.addLast(now)
            val old = myLoginAsks.values.filter { it.state == MyLoginAsk.State.ASKING }.map { it.id }
            old.forEach { id -> myLoginAsks[id]?.let { myLoginAsks[id] = it.copy(state = MyLoginAsk.State.ENDED) } }
            val a = MyLoginAsk(java.util.UUID.randomUUID().toString(), clean, purpose, cleaned, agent.trim().take(64), now)
            myLoginAsks[a.id] = a
            a to old
        }
        val conns = memberConns.snapshot()
        old.forEach { id -> conns.forEach { it.post(mapOf("t" to "login_ask_end", "id" to id)) } }
        val m = mapOf("t" to "login_ask") + memberMarkField() + loginAskJson(a)
        conns.forEach { it.post(m); it.check() }
        if (running) { seeAgain(); startDialing() }
        return a.id
    }

    /** Member: an ask of its own, for logins or for a code, still waits on the owner. */
    private fun askWaits(): Boolean {
        val now = System.currentTimeMillis()
        return synchronized(myLoginLock) { myLoginAsks.values.any { it.state == MyLoginAsk.State.ASKING && now - it.atMs < loginAskMs } } ||
            synchronized(myAsks) { myAsks.values.any { it.state == MyAsk.State.ASKING && now - it.atMs < ASK_MS } }
    }

    /**
     * Member: a session is open now with an owner device whose vault (the
     * one shared with this member) is unlocked: only there does an ask for
     * logins show. False says no more than that: no device answered, or one
     * did and that vault is locked on it.
     */
    fun ownerUnlockedNow(): Boolean = memberConns.any { it.ownerUnlocked }

    /** Member: the ask for logins still waiting, or null. */
    fun pendingLoginAsk(): MyLoginAsk? = synchronized(myLoginLock) {
        endOldLoginAsks()
        myLoginAsks.values.firstOrNull { it.state == MyLoginAsk.State.ASKING }
    }

    /** Member: the ask for a code still waiting, or null. */
    fun pendingCodeAsk(): MyAsk? = synchronized(myAsks) {
        endOldAsks()
        myAsks.values.firstOrNull { it.state == MyAsk.State.ASKING }
    }

    /** Member: its ask for logins [id] and its answer now, or null. */
    fun myLoginAsk(id: String): MyLoginAsk? = synchronized(myLoginLock) { endOldLoginAsks(); myLoginAsks[id] }

    /** Member: the grants it holds now (with passwords: never logged, stored only sealed). */
    fun myGrants(): List<LoginGrant> = synchronized(myLoginLock) { endOldLoginAsks(); myGrants.values.toList() }

    /** Member: login [loginId] as a grant running now gives it, or null (not granted, or ended). */
    fun grantedLogin(loginId: String): GrantLogin? = synchronized(myLoginLock) {
        endOldLoginAsks()
        myGrants.values.firstNotNullOfOrNull { g -> g.logins.firstOrNull { it.id == loginId } }
    }

    /**
     * Member: login [loginId]'s 2FA code of now, from those that came with a
     * grant it still holds. Null: none, or too few left to type one in: the
     * owner's devices are asked ([askCode]).
     */
    fun grantedCode(loginId: String): GivenCode? = synchronized(myLoginLock) {
        endOldLoginAsks()
        myGrants.values.filter { g -> g.logins.any { it.id == loginId } }
            .firstNotNullOfOrNull { g -> myCodes[g.id]?.get(loginId)?.at(config.codesClock())?.takeIf { it.next.isNotEmpty() || it.left > 10 } }
    }

    /** Member: when the grant holding [loginId] ends (Unix seconds), or null. */
    fun grantedUntil(loginId: String): Long? = synchronized(myLoginLock) {
        endOldLoginAsks()
        myGrants.values.filter { g -> g.logins.any { it.id == loginId } }.maxOfOrNull { it.until.toLong() }
    }

    /**
     * Member: a new package was opened; [askFirst] are the ids it has as ask
     * first. A login no longer shared, or now Always available, leaves every
     * grant at once.
     */
    fun keepGrantsFor(askFirst: Set<String>) {
        val changed = synchronized(myLoginLock) {
            var changed = false
            val it = myGrants.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                val kept = e.value.logins.filter { l -> l.id in askFirst }
                if (kept.size == e.value.logins.size) continue
                changed = true
                if (kept.isEmpty()) it.remove() else e.setValue(e.value.copy(logins = kept))
            }
            dropPendingUngranted()
            if (changed) keepMyGrants()
            changed
        }
        if (changed) note("grants: a package took logins out")
    }

    /** Member: a Get of granted login [loginId]: reported to the owner (`login_used`) at the next contact, or now. */
    fun noteLoginUsed(loginId: String) {
        if (grantedLogin(loginId) == null) return
        synchronized(myLoginLock) {
            loginUses.add(loginId to nowSeconds())
            while (loginUses.size > LOGIN_USES_MAX) loginUses.removeAt(0)
        }
        sendLoginUses()
    }

    private fun loginUsesNow(): List<Pair<String, Long>> = synchronized(myLoginLock) { loginUses.toList() }

    private fun usesJson(u: List<Pair<String, Long>>): List<JsonObject> = u.map { (id, at) -> mapOf("id" to id, "at" to at) }

    /** The uses a hello reported reached an unlocked owner device: not sent again. */
    private fun usesDelivered(u: List<Pair<String, Long>>) = synchronized(myLoginLock) { u.forEach { loginUses.remove(it) } }

    /** The uses not reported yet, on a session with an unlocked owner device open now (one is enough). */
    private fun sendLoginUses() {
        val conn = memberConns.firstOrNull { it.ownerUnlocked } ?: return
        val u = synchronized(myLoginLock) { loginUses.toList().also { loginUses.clear() } }
        if (u.isNotEmpty()) conn.post(mapOf("t" to "login_used", "used" to usesJson(u)))
    }

    /**
     * `login_grant` again for a grant held here: the vault's values of now
     * (a password the owner changed). Only the logins it still holds, and
     * never a later end. What the bot itself saved for a login goes once
     * the owner's value changed: that is the newer one.
     */
    private fun refreshGrant(held: LoginGrant, sealed: ByteArray) {
        val new = try { (openGrant ?: return)(sealed) } catch (_: Exception) { note("grant: not opened"); return }
        if (new.id != held.id || new.member != held.member || new.until != held.until) return
        val byId = new.logins.associateBy { it.id }
        synchronized(myLoginLock) {
            val now = myGrants[held.id] ?: return
            val logins = now.logins.map { byId[it.id] ?: it }
            if (logins == now.logins) return
            logins.zip(now.logins).forEach { (a, b) -> if (a != b) myPending.remove(a.id) }
            myGrants[held.id] = now.copy(logins = logins)
            keepMyGrants()
        }
        note("grant: new values")
    }

    /**
     * The first `login_grant` for an ask of its own, open or just run out
     * unanswered: opened, checked, kept until its end; the other owner
     * sessions hear the ask ended.
     */
    private fun takeLoginGrant(m: JsonObject, from: MemberGuest) {
        val id = m["id"] as? String ?: return
        val sealed = (m["grant"] as? String)?.let { try { B64.decode(it) } catch (_: ProtocolException) { null } } ?: return
        val had = synchronized(myLoginLock) { endOldLoginAsks(); myGrants[id] }
        // The grant's values can come just before its answer, which has the codes: they are taken then.
        fun keepCodes(g: LoginGrant) = CodesAhead.read(m, g.logins.map { it.id }.toSet(), config.codesClock()).let { if (it.isNotEmpty()) myCodes[id] = it }
        if (had != null) {
            synchronized(myLoginLock) { myGrants[id]?.let { keepCodes(it) } }
            refreshGrant(had, sealed)
            return
        }
        fun waiting(a: MyLoginAsk) = a.state == MyLoginAsk.State.ASKING || a.state == MyLoginAsk.State.NO_ANSWER
        val ask = synchronized(myLoginLock) { myLoginAsks[id]?.takeIf(::waiting) } ?: return
        val opener = openGrant ?: return
        val grant = try { opener(sealed) } catch (_: Exception) { note("grant: not opened"); return }
        val me = vaults.membership()?.member ?: return
        val nowSec = nowSeconds()
        val until = grant.until.toLong()
        if (grant.id != id || grant.member != me || grant.logins.isEmpty() || grant.logins.any { it.id !in ask.logins } ||
            until <= nowSec || until > nowSec + LOGIN_GRANT_MINUTES.max() * 60L + 3600) { note("grant: refused"); return }
        val answered = synchronized(myLoginLock) {
            val a = myLoginAsks[id]?.takeIf(::waiting) ?: return
            myGrants[id] = grant
            keepCodes(grant)
            keepMyGrants()
            a.copy(state = MyLoginAsk.State.ALLOWED, untilSec = until, allowed = grant.logins.map { it.id }).also { myLoginAsks[id] = it }
        }
        memberConns.snapshot().filter { it !== from }.forEach { it.post(mapOf("t" to "login_ask_end", "id" to id)) }
        try { listener.onLoginAnswer(answered) } catch (_: Exception) {}
    }

    private fun takeLoginDeclined(m: JsonObject, from: MemberGuest) {
        val id = m["id"] as? String ?: return
        val answered = synchronized(myLoginLock) {
            endOldLoginAsks()
            val a = myLoginAsks[id]?.takeIf { it.state == MyLoginAsk.State.ASKING } ?: return
            a.copy(state = MyLoginAsk.State.DECLINED).also { myLoginAsks[id] = it }
        }
        memberConns.snapshot().filter { it !== from }.forEach { it.post(mapOf("t" to "login_ask_end", "id" to id)) }
        try { listener.onLoginAnswer(answered) } catch (_: Exception) {}
    }

    /** `login_end`: End access on an owner device; the grant goes. */
    private fun takeLoginEnd(m: JsonObject) {
        val id = m["id"] as? String ?: return
        val ended = synchronized(myLoginLock) {
            myGrants.remove(id) ?: return
            myCodes.remove(id)
            keepMyGrants()
            dropPendingUngranted()
            myLoginAsks[id]?.copy(state = MyLoginAsk.State.ENDED)?.also { myLoginAsks[id] = it }
        }
        if (ended != null) try { listener.onLoginAnswer(ended) } catch (_: Exception) {}
    }

    /** Leaving: every ask, grant and use goes. */
    private fun dropMyLogins() = synchronized(myLoginLock) { myLoginAsks.clear(); myGrants.clear(); myCodes.clear(); myPending.clear(); loginUses.clear(); keepMyGrants() }

    /** Host while locked, for another locked device of the vault: each carries the other's saves, and each sends the other the records it lacks. */
    private inner class LockedHost(ch: Channel, q: LinkedBlockingQueue<Any>) : Conn(ch, q) {
        override val ownDevices = true
        override val codesFirst = true
        override val pipe = BlobPipe(::send, { vaults.blobs.read(it) }, { id, b -> vaults.blobs.write(id, b) })
        private val carrier = Carrier(pipe) { shown(it) }
        private val records = lockedRecords(::send)
        private val boxes = lockedBoxes(::send) { rosterAndMe()?.second }
        private var greeted = false
        private var ticks = 0

        override fun handle(m: JsonObject) {
            if (greeted && (records.handle(m) || boxes.handle(m))) return
            when (m.type) {
                "device_hello" -> {
                    if (greeted) return
                    greeted = true
                    val kept = carrier.take(m)
                    carrier.next(always = true)?.let { send(it) }
                    // A copy from its hello was not kept: it is offered again at the next session.
                    if (!kept) { finish(); return }
                    records.announce()
                    boxes.announce()
                    listener.onDeviceSynced(vaults.home, System.currentTimeMillis()) // the unsynced label is read again
                }
                "inbox" -> if (greeted && !carrier.take(m)) finish()
                else -> {}
            }
        }

        override fun onTick() {
            if (!greeted || ++ticks % INBOX_CHECK_TICKS != 0) return
            carrier.next(always = false)?.let { send(it) }
            records.announce()
            boxes.announce()
        }
    }

    /**
     * Host while locked, for a member the unlocked vault listed: its saves
     * are kept as carried copies, marked as the member's, and passed to the
     * vault's other devices like this device's own; an unlocked one takes
     * them in through the member checks. The member keeps its own until
     * then (`share_held`).
     */
    private inner class LockedMemberHost(ch: Channel, q: LinkedBlockingQueue<Any>, val member: KeptMember) : Conn(ch, q) {
        /** A locked owner device never gives a member a blob: each id of a `blob_want` gets `blob_none`. */
        override val pipe = BlobPipe(::send, { null }, { _, _ -> })
        /** The member's asks for a code this session holds: it stays open until they are answered (SPEC.md 6.30). */
        private var holding: List<String> = emptyList()
        private var name = "a member"

        /**
         * It holds an ask for logins (SPEC.md 6.33): `share_held` waits for the answer, as the
         * member closes the session on it. Nothing tells the member that the ask is held here.
         */
        private var holdingLogins = false

        override fun onTick() {
            if (holdingLogins) {
                if (holdsLockedAsk(this) || holding.any { askHeldHere(it, this) }) return
                finish(mapOf("t" to "share_held"))
            } else if (holding.isNotEmpty() && holding.none { askHeldHere(it, this) }) finish()
        }

        override fun onEnd() { dropConn(this); dropLoginConn(this) }

        override fun handle(m: JsonObject) {
            if (m.type == "code_ask") { if (holding.isNotEmpty() || holdingLogins) takeAsk(m, member.id, name, this, null)?.let { holding = holding + it }; return }
            if (m.type == "code_ask_end") { askEnded(m["id"] as? String, member.id); return }
            if (m.type == "login_ask") { if (holding.isNotEmpty() || holdingLogins) takeLockedLoginAsk(m, member, this); return }
            if (m.type == "login_ask_end") { loginAskEnded(m["id"] as? String, member.id); return }
            if (m.type != "share_hello") return
            val key = try { m.bytes("key") } catch (_: Exception) { ByteArray(0) }
            if (m["member"] != member.id || !key.contentEquals(member.key)) { finish(mapOf("t" to "sync_none")); return }
            name = (m["name"] as? String)?.trim()?.take(64)?.ifEmpty { null } ?: "a member"
            shown(name)
            val kept = try {
                // `notes` beside `saves`: the member's notes for the owner's devices; the one for this device lists the save here.
                vaults.keepMemberSaves(Vaults.memberSavesWithNotes(m["saves"], m["notes"]), member.id, ownKey()) { carriedNote(name) }
            } catch (_: Exception) { 0 }
            if (kept > 0) listener.onDeviceSynced(vaults.home, System.currentTimeMillis())
            holding = (m["asks"] as? List<*>).orEmpty().take(8).mapNotNull { takeAsk(it, member.id, name, this, null) }
            // Answers it missed, and access ended meanwhile; then its open ask for logins (SPEC.md 6.33).
            loginsOwed(member.id).forEach { sendCode(CodePiece(it)) }
            (m["login_asks"] as? List<*>).orEmpty().take(4).forEach { takeLockedLoginAsk(it, member, this) }
            if (holding.isEmpty() && holdsLockedAsk(this)) { holdingLogins = true; return }
            if (holding.isEmpty()) finish(mapOf("t" to "share_held"))
            // Open until this device's user answers (or they run out).
            else send(mapOf("t" to "share_held", "asks" to holding))
        }
    }

    /** Host: "A locked device of the vault". */
    private inner class DeviceHost(ch: Channel, q: LinkedBlockingQueue<Any>, val session: VaultSession, val gid: Int, val state: VaultState) : Conn(ch, q) {
        override val ownDevices = true
        override val codesFirst = true
        override val pipe = BlobPipe(::send, { session.blobFor(it) }, { id, b -> session.storeBlob(id, b) })
        private var key: ByteArray? = null
        /** The guest's `device_hello`, until the vault has its first contents. */
        private var hello: JsonObject? = null
        private var answered = false
        /** The guest's `seen` and `mine` (SPEC.md 6.26); null: it sent none (a device from before this). */
        private var seen: Pair<Long, Set<String>>? = null
        /** The guest's ask as its hello said it, with what it had. */
        private var guestAsk: RelayAsk? = null
        private var lastNews: Map<String, Any?>? = null
        /**
         * The guest's batch last taken in (`batch` of its hello or `device_more`), said back as
         * `took` with every answer: it lets go of a batch only once an answer names it. 0: it numbers none.
         */
        private var tookBatch = 0
        /** The asks the guest carries for the other locked devices (its hello's, then each `device_more`'s). */
        private var asks: List<RelayAsk> = emptyList()
        /** Records the guest sent before the vault had its first contents: applied once it has. */
        private val early = ArrayList<ByteArray>()
        private val records = Records(::send, { if (session.isLocked) null else session.summary() }, { session.deltaPartsFor(it) }) { delta ->
            // The first reconcile waits for the whole vault (a link's first delta): until then they wait here.
            if (session.ready) session.applyRecords(delta) else if (early.size < MAX_EARLY_PARTS) early += delta
        }
        /**
         * The others' boxes: kept, and read into the vault (at once when it is
         * ready, else at [keepUp]). Its own is never wanted: it says it has the newest.
         */
        private val boxes = Boxes(::send, { vaults.peerBoxes() + (state.deviceId to Vaults.HeldBox(Long.MAX_VALUE, ByteArray(0))) }) { id, seq, box ->
            if (id == state.deviceId) return@Boxes
            vaults.keepPeerBox(id, seq, box, state.deviceId)
            session.takeActivityBox(box, id)
        }
        private val vl = object : VaultSession.Listener {
            override fun onContents(contents: VaultContents) { changed() }
        }
        /** The bots last sent on this session. */
        private var sentBots: List<LockedBot>? = null

        /** What the guest needs to answer a bot's ask while locked (SPEC.md 6.33), sealed to its key: when it changed, and before a package. */
        private fun sendBots(k: ByteArray) {
            val bots = lockedBots(session.sharedState(), session.contents.entries)
            if (session.isLocked || sameBots(sentBots, bots)) return
            sentBots = bots
            val sealed = if (bots.isEmpty()) ByteArray(0) else sealLockedBots(k, vaultMark(session.vaultBytes), bots)
            if (sealed.size <= MAX_LOCKED_BOTS) send(mapOf("t" to "device_bots", "bots" to B64.encode(sealed)))
        }

        override fun begin() {
            session.listeners.add(vl)
            records.announce()
            boxes.announce()
        }
        override fun onEnd() { session.listeners.remove(vl); sentBots = null }

        override fun handle(m: JsonObject) {
            if (records.handle(m) || boxes.handle(m)) return
            when (m.type) {
                "device_hello" -> {
                    if (hello != null || key != null) return
                    val k = m.bytes("key")
                    if (!validKey(k)) { finish(); return }
                    // Its quick key joins the main vault's peers: the share packages this device seals name it ([VaultSession.sealShare]).
                    try { if (vaults.isHomeVault(session.vaultBytes)) vaults.rememberPeerKeys(listOf(k), ownKey()) } catch (_: Exception) {}
                    hello = m
                    shown(peerName(state, gid))
                    serveHello()
                }
                "device_more" -> {
                    // Saves the guest made after its hello: taken in, then answered so it lets them go.
                    val k = key ?: return
                    if (!answered || session.isLocked) return
                    // Not taken in (the vault locked, or its save failed): no answer, so the guest keeps them.
                    if (!takeSaves(m)) { finish(); return }
                    tookBatch = (m["batch"] as? Number)?.toInt() ?: 0
                    if (m["asks"] != null) {
                        // The newest ask of each device stays; the others it told of before too.
                        val new = RelayAsk.parse(m["asks"]).filter { !it.key.contentEquals(k) }
                        asks = (asks.filter { a -> new.none { it.key.contentEquals(a.key) } } + new).takeLast(Vaults.MAX_PEERS)
                        keepAsks(session, new, direct = false)
                    }
                    sendPackage(k, sent[hex(k)]?.first ?: 0, onlyIfChanged = false)
                }
                "device_done" -> {
                    val name = session.contents.devices.firstOrNull { it.id.toInt() == gid }?.name?.takeIf { it.isNotBlank() } ?: peerName(state, gid)
                    try { session.noteSynced(gid, name, nowSeconds()) } catch (_: Exception) {}
                }
                else -> {} // ping and unknown t
            }
        }

        /** Saves in and the first answer, once the vault is ready (its saves must meet the whole vault). */
        private fun serveHello() {
            val h = hello ?: return
            if (!session.ready || session.isLocked) return
            hello = null
            val k = h.bytes("key")
            key = k
            (h["seen"] as? Number)?.takeIf { it !is Double }?.toLong()?.let { at ->
                seen = at to strings(h["mine"]).take(MINE_KEPT).toSet()
            }
            // With what it said it had, a change it lacks counts whenever it was made.
            guestAsk = RelayAsk.said(h, k)
            // What the other locked devices the guest met last saw: each gets a list of its own,
            // which the guest carries to it ("Changes by way of a locked device").
            asks = RelayAsk.parse(h["asks"]).filter { !it.key.contentEquals(k) }
            // Kept, so this device has a list ready for each of them after it locks too.
            guestAsk?.let { keepAsks(session, listOf(it), direct = true) }
            keepAsks(session, asks, direct = false)
            flushEarly()
            // Not taken in (the vault locked, or its save failed): no answer, so the guest keeps them.
            if (!takeSaves(h)) { finish(); return }
            tookBatch = (h["batch"] as? Number)?.toInt() ?: 0
            sendPackage(k, heldSeq(h), onlyIfChanged = false)
            answered = true
        }

        /**
         * The guest's saves, from its `device_hello` or a later `device_more`:
         * a member's, carried by the guest, join through the member checks;
         * the vault's own as at an unlock. The files among them are asked for.
         * False: the vault did not take them (a save the log refuses is not
         * that: it is skipped). The guest deletes what an answer follows, so
         * none may follow.
         */
        private fun takeSaves(h: JsonObject): Boolean {
            val raw = (h["saves"] as? List<*>).orEmpty().take(MAX_SHARE_SAVES)
            val members = strings(h["members"])
            val mark = Vaults.inboxMark(session.vaultBytes)
            val own = ArrayList<ByteArray>()
            val forMembers = ArrayList<Pair<String, ByteArray>>()
            raw.forEachIndexed { i, v ->
                val item = (v as? String)?.let { try { B64.decode(it) } catch (_: ProtocolException) { null } }
                    ?.takeIf { it.isNotEmpty() && it.size <= MAX_SHARE_SAVE + 8 } ?: return@forEachIndexed
                val member = members.getOrNull(i) ?: ""
                if (member.isEmpty()) own += item
                else if (item.size > mark.size && mark.indices.all { j -> item[j] == mark[j] }) forMembers += member to item.copyOfRange(mark.size, item.size)
            }
            try {
                session.takeInInbox(own)
                session.takeInCarried(forMembers)
            } catch (_: Exception) { return false }
            // The files among them: their blobs are on the guest only.
            val named = strings(h["blobs"]).toHashSet()
            try { pipe.want(session.missingBlobs().filter { it in named }) } catch (_: Exception) {}
            return true
        }

        /** The records that came before the vault was ready, once it is. */
        private fun flushEarly() {
            if (!session.ready || early.isEmpty()) return
            val all = early.toList()
            early.clear()
            all.forEach { try { session.applyRecords(it) } catch (_: Exception) {} }
        }

        override fun onChanged() {
            if (session.isLocked) { end(); return }
            flushEarly()
            if (hello != null) { serveHello(); return }
            records.announce()
            boxes.announce()
            val k = key ?: return
            if (answered) sendPackage(k, 0, onlyIfChanged = true)
        }

        private fun sendPackage(k: ByteArray, guestSeq: Long, onlyIfChanged: Boolean) {
            // The logins in the vault's Recent order, those in Recent marked,
            // so the device's locked Get lists them as this one's does.
            val used = session.recent
            val entries = byRecent(session.contents.entries, used)
            // Locking empties the contents: a package made from them then would empty the other device's quick store.
            if (session.isLocked) return
            sendBots(k)
            val recent = used.keys.sorted()
            val now = entries to recent
            val id = hex(k)
            val last = sent[id]
            // How many changes the guest has not seen (SPEC.md 6.26): sent beside the package, in the session only.
            // And the vault's phone members, public keys only, so the guest lets them in while locked.
            // What those changes are, and what was used on the other devices: sealed to its key as each
            // message goes (a seal is never the same twice, so what is compared is the list itself).
            val notes = seen?.let { (at, mine) ->
                try { guestAsk?.takeIf { it.from > 0 }?.let { newsNotesFor(session.contents, it, mine) } ?: newsNotesFor(session.contents, at, mine) }
                catch (_: Exception) { null }
            }
            // The same for each device the guest asked for, sealed to that device's key.
            val relayed = asks.mapNotNull { a ->
                try {
                    Triple(a, newsFor(session.contents, a), newsNotesFor(session.contents, a))
                } catch (_: Exception) { null }
            }
            fun sig(l: List<UnsyncedNote>) = l.joinToString("\u0001") { "${it.kind}\u0000${it.site}\u0000${it.username}\u0000${it.at}\u0000${it.by}" }
            val news = (seen?.let { (at, mine) ->
                try { mapOf("news" to (guestAsk?.takeIf { it.from > 0 }?.let { newsFor(session.contents, it, mine) } ?: newsFor(session.contents, at, mine))) }
                catch (_: Exception) { null }
            } ?: emptyMap()) +
                (if (relayed.isEmpty()) emptyMap() else mapOf("relaySig" to relayed.joinToString("\u0003") { (a, n, l) -> "${a.id}\u0002${a.seen}\u0002$n\u0002${sig(l)}" })) +
                (if (tookBatch > 0) mapOf("took" to tookBatch) else emptyMap()) +
                (if (notes == null) emptyMap() else mapOf("changesSig" to notes.joinToString("\u0001") { "${it.kind}\u0000${it.site}\u0000${it.username}\u0000${it.at}\u0000${it.by}" })) +
                keptMembers(session).let { (l, gone) -> mapOf("members" to l.map { it.toJson() }) + (if (gone == null) emptyMap() else mapOf("membersGone" to gone)) } +
                // And which shared logins have a code (hashes only), for a member's ask while locked (SPEC.md 6.30).
                mapOf("codeLogins" to codeLoginHashes(session))
            /** [news] as it goes on the wire. */
            fun wire(): Map<String, Any?> {
                val at = nowSeconds()
                fun sealed(to: ByteArray, l: List<UnsyncedNote>) = l.mapNotNull { n -> try { B64.encode(sealUnsyncedNote(to, n)) } catch (_: Exception) { null } }
                return (news - "changesSig" - "relaySig") +
                    (if (notes == null) emptyMap() else mapOf("changes" to sealed(k, notes), "at" to at)) +
                    (if (relayed.isEmpty()) emptyMap() else mapOf("relay" to relayed.map { (a, n, l) -> relayList(a, n, l, at).toJson() }))
            }
            if (last != null && last.second == now) {
                if (onlyIfChanged) { if (news.isNotEmpty() && news != lastNews) { send(mapOf("t" to "device_same") + wire()); lastNews = news }; return }
                if (guestSeq == last.first) { send(mapOf("t" to "device_same") + wire()); lastNews = news; return }
            }
            val seq = maxOf(nowSeconds(), guestSeq + 1, (last?.first ?: 0L) + 1)
            // The guest's piece of each code, never a whole one (SPEC.md 6.23).
            val sealed = sealDevicePackage(k, DevicePackage(vaultMark(session.vaultBytes), seq.toULong(), session.codePieces(entries, gid), recent))
            send(mapOf("t" to "device_package", "package" to sealed) + wire())
            lastNews = news
            sent[id] = seq to now
        }
    }

    /** Host: "A member", automatically: no question; a new package whenever what is shared changes. */
    private inner class MemberHost(ch: Channel, q: LinkedBlockingQueue<Any>, val session: VaultSession, val peer: ByteArray) : Conn(ch, q) {
        // (So a `login_ask` or `code_ask` that names another vault than this session's is dropped.)
        override val ofMark: String? get() = vaultMark(session.vaultBytes)
        private var hello: JsonObject? = null
        /** The member, once its hello is served. */
        @Volatile var member: SharedMember? = null
        private var lastDigest: String? = null
        /** [VaultSession.packageSig] of the package last sent: a bot's Ask first choices change its package too. */
        private var lastSig: String? = null
        private var lastSeq = 0L
        /** A bot's running grants as last sent on this session: sent again when the vault's values change. */
        private var lastGrants = emptyMap<String, LoginGrant>()
        /** The digest of the package sent and not yet confirmed by `share_done`. */
        /** The digest and version of the package sent and not yet answered. */
        private var pending: Pair<String, Long>? = null
        /**
         * "Files for a member": a blob only for a member this session knows, only while unlocked and
         * only if it is in `sharedBlobs` now ([VaultSession.memberBlob]); `blob_none` for anything else.
         */
        override val pipe = BlobPipe(::send, { id -> member?.let { session.memberBlob(id, it.id) } }, { _, _ -> })
        private val vl = object : VaultSession.Listener {
            override fun onContents(contents: VaultContents) { changed() }
        }

        override fun begin() { session.listeners.add(vl); memberHosts.add(this) }
        override fun onEnd() { session.listeners.remove(vl); dropConn(this); memberHosts.remove(this); dropLoginConn(this) }

        override fun handle(m: JsonObject) {
            when (m.type) {
                "share_hello" -> { if (hello == null && member == null) { hello = m; serveHello() } }
                "code_ask" -> member?.let { takeAsk(m, it.id, it.name, this, session) }
                "code_ask_end" -> member?.let { askEnded(m["id"] as? String, it.id) }
                // Ask first (SPEC.md 6.33).
                "login_ask" -> member?.let { takeLoginAsk(m, it, this, session) }
                "login_ask_end" -> member?.let { loginAskEnded(m["id"] as? String, it.id) }
                "login_used" -> member?.let { takeLoginUsed(m["used"], it, session) }
                "share_done" -> {
                    val (d, v) = pending ?: return
                    pending = null
                    val mem = member ?: return
                    val now = nowSeconds().toULong()
                    try { session.trackMember(mem.id) { it.copy(lastSeen = now, synced = d, syncedVersion = v.toULong()) } } catch (_: Exception) {}
                }
                else -> {}
            }
        }

        private fun serveHello() {
            val h = hello ?: return
            val members = session.membersNow() ?: return
            hello = null
            val key = try { h.bytes("key") } catch (_: Exception) { ByteArray(0) }
            val id = h["member"] as? String ?: ""
            val known = members.firstOrNull { it.id == id && id.isNotEmpty() }
            if (known == null || !Pins.same(known.identity, peer) || !known.key.contentEquals(key)) {
                // Not known here, or with another key: added or changed on a device this one has not synced with
                // yet. It keeps what it has and comes again.
                val removed = if (known == null) session.wasRemoved(id) else !Pins.same(known.identity, peer)
                if (!removed) strangersForTest++
                finish(mapOf("t" to if (removed) "share_removed" else "sync_none")); return
            }
            member = known
            shown(known.name)
            // Not taken in (the vault locked, or its save failed): no package, so the member keeps its saves.
            try { session.takeIn(decodeAll(h["saves"]).filter { it.size <= MAX_SHARE_SAVE }, from = known.name, memberId = known.id) } catch (_: Exception) { finish(); return }
            sendShare(heldSeq(h))
            (h["asks"] as? List<*>).orEmpty().take(8).forEach { takeAsk(it, known.id, known.name, this, session) }
            // Ask first: its open ask for logins, the uses it reports, and what this device owes it.
            (h["login_asks"] as? List<*>).orEmpty().take(4).forEach { takeLoginAsk(it, known, this, session) }
            takeLoginUsed(h["login_used"], known, session)
            adoptGrants(session)
            loginsOwed(known.id).forEach { sendCode(CodePiece(it)) }
            sendGrants()
        }

        /** Each running grant whose values differ from what this session sent: a password the owner changed reaches the bot. */
        private fun sendGrants() {
            val mem = member?.takeIf { it.agent } ?: return
            val now = try { session.runningGrants(mem.id) } catch (_: Exception) { return }
            now.filter { lastGrants[it.id] != it }.forEach { g ->
                try { send(mapOf("t" to "login_grant", "id" to g.id, "grant" to B64.encode(sealLoginGrant(mem.key, g))) + sessionMarkField(this)) } catch (_: Exception) { note("grant: not sent") }
            }
            lastGrants = now.associateBy { it.id }
        }

        private fun sendShare(after: Long) {
            val mem = member ?: return
            // Read before sealing: a change made meanwhile then differs from it, and onChanged sends again.
            val sig = session.packageSig(mem.id)
            val sealed = session.sealShare(mem, myName, after, ownKey())
            send(mapOf("t" to "share_package", "package" to B64.encode(sealed.bytes), "version" to sealed.version, "seq" to sealed.seq,
                "blobs" to sealed.blobs) + memberGossip())
            lastDigest = sealed.digest
            lastSig = sig
            lastSeq = sealed.seq
            pending = sealed.digest to sealed.version
        }

        override fun onChanged() {
            if (session.isLocked) { end(); return }
            if (hello != null) { serveHello(); return }
            val mem = member ?: return
            val members = session.membersNow() ?: run { end(); return }
            // Removed while connected: told at once.
            if (members.none { it.id == mem.id }) { finish(mapOf("t" to if (session.wasRemoved(mem.id)) "share_removed" else "sync_none")); return }
            if (session.packageSig(mem.id) != lastSig) sendShare(lastSeq)
            sendGrants()
        }
    }

    // ---------------------------------------------------------------- guest

    /**
     * One automatic connection as the guest, on [connect] (a local instance,
     * or a tailcat address). [retry]: try this host again after a delay
     * (local instances only; tailcat addresses are dialed again by
     * [startDialing]).
     */
    private fun guest(gen: Int, retry: ((Long) -> Unit)?, run: GuestRun? = null, connect: () -> FrameConnection?) {
        // A QR session comes first: wait for it to end.
        while (paused && running && gen == generation) Thread.sleep(200)
        if (!running || gen != generation) return
        val unlocked = session?.takeIf { !it.isLocked }
        val ownRoster: Map<Int, ByteArray>?
        val ownVault: ByteArray?
        if (unlocked != null) {
            ownRoster = unlocked.slot.state?.roster
            ownVault = unlocked.vaultBytes
        } else {
            ownRoster = vaults.mainRoster()?.roster
            ownVault = vaults.homeVault()
        }
        val me = identity.publicKey()
        val myId = ownRoster?.entries?.firstOrNull { Pins.same(it.value, me) }?.key
        val owner = ownRoster != null && ownVault != null && myId != null
        val m = vaults.membership()
        val ownPeers = if (owner) ownRoster.filterKeys { it != myId }.toSortedMap().values.toList() else emptyList()
        val pinned = ownPeers + (m?.pinned() ?: emptyList()).filter { k -> ownPeers.none { Pins.same(it, k) } }
        if (pinned.isEmpty()) return

        run?.tried = true
        val c = connect() ?: return
        run?.connected = true
        val closeIt: () -> Unit = { c.close() }
        guestEnds.add(closeIt)
        var token: Any? = null
        var hostId = 0
        var handedOver = false
        /** This connection's claim in [sessions]. */
        var sessionClaim: Any? = null
        /** A member's session that stopped answering: its device is looked for again at once. */
        var again = false
        try {
            if (gen != generation) return
            c.setReadTimeout(config.helloTimeoutMs)
            var offer: JsonObject
            try {
                do { offer = c.receive() } while (offer.type != "offer" && offer.type != "error")
            } catch (e: Exception) {
                // Closed before any offer: the host is busy with a QR session
                // (it refuses automatic guests meanwhile). Try again shortly,
                // while the instance is still there.
                retry?.invoke(config.autoRetryMs)
                return
            }
            val qr = offer["qr"] as? String ?: return
            // A person waits on something this session carries, here or there: no holding back.
            val urgent = (offer[RawFrames.NOW] as? Number)?.toInt() == 1 || priorityWaiting()
            val info = try { readOffer(qr) } catch (_: VultiException) { return }
            if (info.purpose != SessionPurpose.SYNC) return
            // Both sides pin: a host that is not ours is not even answered.
            if (pinned.none { Pins.same(it, info.identity) }) return
            run?.ours = true
            hostId = if (owner) ownRoster.entries.firstOrNull { Pins.same(it.value, info.identity) }?.key ?: 0 else 0
            val asOwner = hostId != 0 && hostId != myId
            if (asOwner && unlocked != null) {
                // Two unlocked devices: the lower id connects; the higher one only if the lower one has not.
                if (linked.containsKey(hostId)) { SyncTrace.say { "auto: device $hostId is linked already" }; run?.linked = true; return }
                if (myId!! > hostId && !urgent) {
                    SyncTrace.say { "auto: device $hostId connects first; waiting ${config.autoYieldMs} ms" }
                    Thread.sleep(config.autoYieldMs)
                    if (linked.containsKey(hostId)) { run?.linked = true; return }
                    if (gen != generation) return
                }
                val t = Any()
                if (!claim(hostId, t)) { run?.linked = true; return }
                token = t
            } else if (asOwner && deviceKey != null) {
                // Locked: one session per pair of devices, whichever side hosts; the lower id connects first.
                if (sessions.containsKey(hostId) && !twiceForTest) return
                if (myId!! > hostId && !urgent) {
                    Thread.sleep(config.autoYieldMs)
                    if (sessions.containsKey(hostId) || gen != generation) return
                }
            }
            val responder = SessionResponder(qr, identity, pinned)
            c.send(mapOf("t" to "hello", "sid" to hex(info.sessionId), "response" to B64.encode(responder.response()), RawFrames.KEY to 1, RawFrames.PACK to 1, RawFrames.SKETCH to RawFrames.sketchFlag))
            var reply: JsonObject
            do { reply = c.receive() } while (reply.type != "finish" && reply.type != "error")
            if (reply.type != "finish") {
                // An owner device that has not yet learned of this membership
                // (or of this device) refuses; a sync from another device
                // brings it, so try again, less often.
                note("guest: refused by the host")
                run?.refused = true
                retry?.invoke(config.autoRetryMs * 6)
                return
            }
            val secure = try { responder.complete(reply.bytes("finish")) } catch (_: VultiException) { return }
            c.noteFinish(reply)
            if (!Pins.same(secure.peerIdentity(), info.identity)) return
            c.setReadTimeout(0)
            val q = LinkedBlockingQueue<Any>()
            val ch = Channel(c, secure, q)
            ch.startReader()
            run?.opened = true
            if (gen != generation) return

            if (asOwner && unlocked != null) {
                val known = unlocked.slot.state
                ch.send(mapOf("t" to "sync_hello", "mark" to vaultMark(ownVault!!), "device" to myId, "unlocked" to true, "member" to "") +
                    (known?.let { gossip(it.tcs, it.tcsAt, it.roster.keys, myId!!, hostId) } ?: tcField()))
                val first = firstInner(ch, q) ?: return
                if (first.type == "sync_none") return
                try { unlocked.slot.setTc(hostId, Tailcat.parse(first["tc"]), tcAt(first)) } catch (_: Exception) {}
                try { unlocked.slot.hearTcs(Tailcat.parseAll(first["tcs"]), Tailcat.parseAt(first["tcs_at"])) } catch (_: Exception) {}
                val t = token!!
                val hid = hostId
                lateinit var l: Link
                l = Link(ch, q, peerName(unlocked.slot.state, hid), unlocked, config.pingMs, config.deadMs,
                    onEnd = { links.remove(l); unclaim(hid, t) }, peerId = hid, pending = listOf(first))
                l.onCodePiece = { m, reply -> takeCodePiece(m, { l.sendCodePiece(it) }, reply) }
                    l.onCodeAck = { codeAcked(it) }
                    l.onCodeBack = { codeCameBack(it) }
                    l.onAskDone = { askDone(it) }
                    l.onAskFwd = { askForwarded(it) }
                    l.onScan = { scanMessage(it) }
                    l.onLogin = { loginOwnMessage(it) }
                handedOver = true
                token = null
                links.add(l)
                try { listener.onLink(l) } catch (_: Exception) {}
                l.start()
                resendsWaiting().forEach { l.sendCodePiece(it) }
                if (gen != generation || session !== unlocked) l.bye()
                return
            }
            // One locked-device session per host, whichever way it came.
            if (asOwner && deviceKey != null) {
                val t = Any()
                if (sessions.putIfAbsent(hostId, t) == null) sessionClaim = t else if (!twiceForTest) return
            }
            // A member: one session per owner device too, whichever way it came (the local network, tailcat).
            val ownerId = if (!asOwner && m != null) m.idOf(info.identity) else null
            if (ownerId != null) {
                val t = Any()
                if (sessions.putIfAbsent(memberKey(ownerId), t) != null) return
                sessionClaim = t
                hostId = memberKey(ownerId)
            }
            val conn: Conn = when {
                asOwner && deviceKey != null -> DeviceGuest(ch, q, ownVault!!, myId!!, hostId)
                ownerId != null -> MemberGuest(ch, q, m!!, unlocked != null, info.identity)
                else -> return
            }
            guestEnds.remove(closeIt)
            val ender: () -> Unit = { conn.end() }
            guestEnds.add(ender)
            if (gen != generation) return
            note("guest: ${conn::class.java.simpleName}")
            conn.run()
            guestEnds.remove(ender)
            if (conn is MemberGuest && conn.lostAsk) retry?.invoke(config.autoRetryMs)
            again = conn is MemberGuest && conn.unanswered
        } catch (e: Exception) {
            note("guest: ${e::class.java.simpleName}")
        } finally {
            token?.let { unclaim(hostId, it) }
            sessionClaim?.let { sessions.remove(hostId, it) }
            guestEnds.remove(closeIt)
            if (!handedOver) c.close()
            // (After the claim is gone. The dial starts tailcatHeadStartMs later, when this one's thread has ended.)
            if (again && running && gen == generation && askWaits()) { seeAgain(); startDialing() }
        }
    }

    /** A blob id no file has ([MemberGuest.check]). */
    private val NO_BLOB = "0".repeat(64)

    /** Ticks (about a second each) between checks for new saves to carry. */
    private val INBOX_CHECK_TICKS = 5

    /** Delta parts a host keeps while its vault has no contents yet, at most. */
    private val MAX_EARLY_PARTS = 64

    /** [memberKey]: above every device id (1 to 255). */
    private val MEMBER_KEYS = 1000
    /** How often a scan ask goes again over tailcat and iroh to a device that has not taken it. */
    private val SCAN_RELAY_EVERY_MS = 10_000L

    /** This device's tailcat address as a `tc` field (sync_hello), or nothing. */
    private fun tcField(): Map<String, Any?> = tc?.address()?.let { a ->
        mapOf("tc" to a) + (tc?.addressAt()?.takeIf { it > 0 }?.let { mapOf("tc_at" to it) } ?: emptyMap())
    } ?: emptyMap()

    /** A peer's `tc_at`: when it started using the `tc` beside it; 0: not said (an older app). */
    private fun tcAt(m: JsonObject): Long = (m["tc_at"] as? Number)?.takeIf { it !is Double }?.toLong()?.takeIf { it > 0 } ?: 0L

    /**
     * Address gossip (APP-PROTOCOL.md "Over tailcat"), on the first message
     * of every automatic session: this device's own address ([tcField]) and
     * the vault's other devices' as this one knows them ([known], stamped
     * [knownAt]; never [me]'s or the receiver [to]'s), so each device and
     * member ends up with every device's newest address, even one it never
     * reached itself.
     */
    private fun gossip(known: Map<Int, String>, knownAt: Map<Int, Long>, roster: Set<Int>, me: Int, to: Int? = null): JsonObject =
        tcField() + Tailcat.fields(known.filterKeys { it != me && it != to && it in roster }, knownAt)

    /** Gossip for a member: this host's address and every other owner device's, so the member can dial each. */
    private fun memberGossip(): JsonObject {
        val unlocked = session?.takeIf { !it.isLocked }?.slot?.state
        if (unlocked != null) return gossip(unlocked.tcs, unlocked.tcsAt, unlocked.roster.keys, unlocked.deviceId)
        val kept = vaults.mainRoster() ?: return tcField()
        val me = kept.idOf(identity.publicKey()) ?: return tcField()
        return gossip(kept.tcs, kept.tcsAt, kept.roster.keys, me)
    }


    /** Guest: a locked device of the vault, with [hostId]. */
    private inner class DeviceGuest(ch: Channel, q: LinkedBlockingQueue<Any>, val main: ByteArray, val myId: Int, val hostId: Int) : Conn(ch, q) {
        override val ownDevices = true
        override val pipe = BlobPipe(::send, { vaults.blobs.read(it) }, { id, b -> vaults.blobs.write(id, b) })
        private val carrier = Carrier(pipe) { shown(it) }
        private val records = lockedRecords(::send)
        private val boxes = lockedBoxes(::send) { myId }
        private var sentIds: List<String>? = null
        /** The host is locked too ("Two locked devices"): it answered with `inbox`. */
        private var peerLocked = false
        private var ticks = 0
        /** The host said what its bots may ask for (`device_bots`). */
        private var botsCame = false

        override fun begin() {
            send(mapOf("t" to "sync_hello", "mark" to vaultMark(main), "device" to myId, "unlocked" to false, "member" to "") +
                (vaults.mainRoster()?.let { gossip(it.tcs, it.tcsAt, it.roster.keys, myId, hostId) } ?: tcField()))
            // The same as this side's first `inbox`, so the carrier knows what the host now has.
            val (ids, first) = carrier.first()
            sentIds = ids
            // When this device last saved the vault, and its own saves since: the host counts what is new to it (SPEC.md 6.26).
            val seenNow = vaults.seenAndMine()
            helloSeen = seenNow?.first
            // And what it had then, so a change that joined the vault late is counted for it.
            val had = vaults.ownAsk(deviceKey!!())?.takeIf { it.from > 0 }?.let { mapOf("have" to it.have.toList(), "from" to it.from) } ?: emptyMap()
            val seen = (seenNow?.let { (at, mine) -> mapOf("seen" to at, "mine" to mine) } ?: emptyMap()) + had
            // Each batch of saves has a number; the host's answer names the last one it took.
            send(mapOf("t" to "device_hello", "key" to B64.encode(deviceKey!!()), "seq" to vaults.deviceSeq(), "batch" to batch) + (first - "t") + seen)
            // What this device holds of the log: the host sends what it lacks, into the inbox log.
            records.announce()
            boxes.announce()
        }

        /** `news`: changes on the other devices this one has not seen (SPEC.md 6.26), for the locked home; and the vault's members. */
        private fun takeNews(m: JsonObject) {
            (m["members"] as? List<*>)?.let { l -> try {
                vaults.keepMembers(main, l.take(MAX_KEPT_MEMBERS).mapNotNull { KeptMember.from(it) },
                    KeptMember.gone(m["membersGone"]), (m["codeLogins"] as? List<*>)?.filterIsInstance<String>()?.filter { it.length == 64 }, heard = true)
            } catch (_: Exception) {} }
            // And what they are, with what was used there: for the `seen` this hello said.
            // The lists it made for the other locked devices this one told it of: carried to them.
            try { vaults.takeLists(RelayList.parse(m["relay"]), ownKey()) } catch (_: Exception) {}
            val seen = helloSeen
            val n = (m["news"] as? Number)?.takeIf { it !is Double }?.toLong()?.coerceIn(0, 1_000_000)?.toInt() ?: return
            val now = nowSeconds()
            val at = ((m["at"] as? Number)?.takeIf { it !is Double }?.toLong() ?: now).coerceIn(0, now + 3600)
            try {
                if (seen != null) vaults.takeNews(n, (m["changes"] as? List<*>)?.filterIsInstance<String>(), seen, at, direct = true)
                else vaults.saveNews(n)
            } catch (_: Exception) {}
        }

        /** The `seen` this session's hello said: the host's list of changes is for it. */
        private var helloSeen: Long? = null

        /** The host answered (a package or `device_same`) at least once. */
        private var answeredOnce = false

        /** The number of the batch last sent (the hello's is 1). */
        private var batch = 1

        /**
         * The host took them in before it answered: on the done list, out of the inbox. An answer
         * that names an earlier batch was on its way before this one reached the host (it sends a
         * package at every change): this batch waits for its own. A host from before names none,
         * and is taken at its word. True: a batch was let go.
         */
        private fun took(m: JsonObject): Boolean {
            answeredOnce = true
            val named = (m["took"] as? Number)?.toInt()
            if (named != null && named < batch) return false
            val ids = sentIds ?: return false
            vaults.settleInbox(ids)
            sentIds = null
            return true
        }

        override fun onTick() {
            if (++ticks % INBOX_CHECK_TICKS != 0) return
            records.announce()
            boxes.announce()
            if (peerLocked) carrier.next(always = false)?.let { send(it) }
            // An unlocked host: saves made since the hello go now, once it answered the last ones.
            else if (sentIds == null && answeredOnce) carrier.more()?.let { (ids, m) -> sentIds = ids; batch++; send(mapOf("t" to "device_more", "batch" to batch) + (m - "t")) }
        }

        override fun handle(m: JsonObject) {
            // The host's tailcat address comes on its first message: kept beside the main vault's roster.
            Tailcat.parse(m["tc"])?.let { try { vaults.rememberMainTc(hostId, it, tcAt(m)) } catch (_: Exception) {} }
            if (m["tcs"] != null) try { vaults.hearMainTcs(Tailcat.parseAll(m["tcs"]), Tailcat.parseAt(m["tcs_at"]), myId) } catch (_: Exception) {}
            if (records.handle(m) || boxes.handle(m)) return
            when (m.type) {
                "inbox" -> {
                    if (!peerLocked) { peerLocked = true; listener.onDeviceSynced(vaults.home, System.currentTimeMillis()) }
                    if (!carrier.take(m)) finish()
                }
                "sync_none" -> finish()
                "device_bots" -> { botsCame = true; vaults.keepLockedBots(main, m.bytes("bots").takeIf { it.size in 1..MAX_LOCKED_BOTS }) }
                "device_package" -> {
                    // From a device that sends none, the passwords kept for the bots may be old: none is better.
                    if (!botsCame) vaults.keepLockedBots(main, null)
                    vaults.storeDevicePackage(m.bytes("package"))
                    takeNews(m)
                    took(m)
                    send(mapOf("t" to "device_done"))
                    listener.onDeviceSynced(vaults.home, System.currentTimeMillis())
                }
                "device_same" -> {
                    takeNews(m)
                    val first = took(m)
                    // A new count alone (a pending save came) is not answered again.
                    if (!first && m["news"] != null) { listener.onDeviceSynced(vaults.home, System.currentTimeMillis()); return }
                    send(mapOf("t" to "device_done"))
                    listener.onDeviceSynced(vaults.home, System.currentTimeMillis())
                }
                else -> {}
            }
        }
    }

    /**
     * Guest: a member. The package is stored sealed; the next Get opens it.
     * Its saves stay until an unlocked owner device has taken them (its
     * `share_package`): a locked one only carries them (`share_held`), so
     * they go again to every owner device it reaches ("A member, while
     * locked").
     */
    private inner class MemberGuest(ch: Channel, q: LinkedBlockingQueue<Any>, val m: Membership, val unlocked: Boolean, val host: ByteArray) : Conn(ch, q) {
        override val ofMark: String? get() = m.mark.takeIf { it.isNotEmpty() }
        private var sentIds: List<String>? = null
        /** `share_done`s owed: each goes once the blobs asked for are settled. */
        private var owed = 0
        /** The shared files' blobs, into `member/blobs/`; this side never gives one. */
        override val pipe = BlobPipe(::send, { null }, { id, b ->
            if (vaults.isMember() && vaults.memberBlobs.write(id, b)) listener.onMemberUpdated(vaults.home, System.currentTimeMillis())
        }, ::settle)

        private fun settle() {
            while (owed > 0) { owed--; send(mapOf("t" to "share_done")) }
        }

        /** A locked owner device holds these asks of ours: the session stays open while one is still asking. */
        @Volatile private var held: List<String> = emptyList()

        /** The owner device is unlocked: it sent a package (Ask first's `login_used` goes only there). */
        @Volatile var ownerUnlocked = false
        /** The uses this session's hello reported: settled when the package comes. */
        private var helloUses: List<Pair<String, Long>> = emptyList()

        fun post(msg: JsonObject) = sendCode(CodePiece(msg))

        /**
         * A new ask on this session. A locked host holding asks of ours takes
         * it into the same session and answers it there, so the session stays
         * open for it too, not only for the asks its `share_held` named
         * (the host closes it if it did not take it).
         */
        fun postAsk(msg: JsonObject, id: String) {
            synchronized(this) { if (held.isNotEmpty()) held = held + id; posted += id }
            post(msg)
            check()
        }

        /** When the owner device was last asked whether it is still there, unanswered so far; 0: it answered. */
        @Volatile private var checkedAt = 0L
        /** It did not answer: the session was given up, and the device is dialed again. */
        @Volatile var unanswered = false
            private set

        /**
         * Is the owner device still there? Asks for a blob nobody has: every
         * host answers `blob_none` at once, locked or not, and says nothing
         * else by it. A check not answered yet keeps its time.
         */
        fun check() {
            if (checkedAt == 0L || ch.lastReceived >= checkedAt) checkedAt = System.currentTimeMillis()
            post(mapOf("t" to "blob_want", "ids" to listOf(NO_BLOB)))
        }

        /** An app closed without a word leaves its session open here until [EngineConfig.deadMs]: too long for an ask that waits. */
        private fun checkWhileAsking() {
            if (!askWaits()) { checkedAt = 0L; return }
            val now = System.currentTimeMillis()
            if (checkedAt > 0 && ch.lastReceived >= checkedAt) checkedAt = 0L
            if (checkedAt == 0L) { if (now - ch.lastReceived >= config.askCheckMs) check() }
            else if (now - checkedAt >= config.askAnswerMs) { unanswered = true; note("guest: no answer from the owner's device"); end() }
        }

        /** Asks sent as `code_ask` on this session, not in its hello. */
        private val posted = HashSet<String>()

        /**
         * The session ended with an ask posted on it still waiting: the host
         * had closed it before the ask came (it had just answered the last
         * one it held). A new session's hello carries it again.
         */
        val lostAsk: Boolean get() = synchronized(this) { posted.toList() }.any { myAskOpen(it) }

        override fun onTick() {
            if (synchronized(this) { held }.let { h -> h.isNotEmpty() && h.none { myAskOpen(it) } }) finish()
            if (open) checkWhileAsking()
        }

        override fun onEnd() { memberConns.remove(this) }

        override fun begin() {
            memberConns.add(this)
            helloUses = loginUsesNow()
            val saves = vaults.sharedSaves()
            sentIds = saves.map { it.first }
            send(mapOf("t" to "sync_hello", "mark" to m.mark, "device" to 0, "unlocked" to unlocked, "member" to m.member) + tcField())
            send(mapOf("t" to "share_hello", "name" to myName, "key" to B64.encode(m.key), "member" to m.member,
                "mark" to m.mark, "seq" to m.seq, "saves" to saves.map { B64.encode(it.second) },
                // Beside `saves`: each save's notes for the owner's devices ({} for none).
                "notes" to saves.map { it.notes }) +
                // Its open asks for a code (SPEC.md 6.30).
                openAsks().let { if (it.isEmpty()) emptyMap() else mapOf("asks" to it) } +
                // Ask first (SPEC.md 6.33): its open ask for logins, and the Gets of granted logins not reported yet.
                openLoginAsks().let { if (it.isEmpty()) emptyMap() else mapOf("login_asks" to it) } +
                helloUses.let { u -> if (u.isEmpty()) emptyMap() else mapOf("login_used" to usesJson(u)) })
        }

        override fun handle(msg: JsonObject) {
            // The owner device's tailcat address comes on its first message: dialed from any network from then on.
            Tailcat.parse(msg["tc"])?.let { try { vaults.rememberMemberTc(host, it, tcAt(msg)) } catch (_: Exception) {} }
            // And the other owner devices' addresses, as this one knows them.
            Tailcat.parseAll(msg["tcs"]).takeIf { it.isNotEmpty() }?.let { try { vaults.learnMemberTcs(it, Tailcat.parseAt(msg["tcs_at"])) } catch (_: Exception) {} }
            when (msg.type) {
                "sync_none" -> finish()
                // A locked owner device keeps a copy; this device keeps its own until an unlocked one takes them.
                // Holding an ask of ours, it stays open for the answer.
                "share_held" -> {
                    shown(m.from)
                    held = (msg["asks"] as? List<*>).orEmpty().filterIsInstance<String>().filter { myAskOpen(it) }
                    if (held.isEmpty()) finish()
                }
                "code_give", "code_declined" -> takeAnswer(msg, this)
                "login_grant" -> takeLoginGrant(msg, this)
                "login_declined" -> takeLoginDeclined(msg, this)
                "login_end" -> takeLoginEnd(msg)
                "share_removed" -> {
                    val left = vaults.leave(m.member)
                    if (left) dropMyLogins()
                    finish()
                    if (left) listener.onNoLongerShared(vaults.home)
                }
                "share_package" -> {
                    shown(m.from)
                    ownerUnlocked = true
                    if (helloUses.isNotEmpty()) { usesDelivered(helloUses); helloUses = emptyList() }
                    sendLoginUses()
                    vaults.storeWaitingShare(msg.bytes("package"), number(msg["version"]), number(msg["seq"]))
                    sentIds?.let { vaults.removeInbox(it) }
                    sentIds = null
                    // Its blobs not held yet, whether or not the package was stored; `share_done` once they are settled.
                    owed++
                    pipe.want(strings(msg["blobs"]).take(4096).distinct().filter { !vaults.memberBlobs.has(it) })
                    if (!pipe.waiting) settle()
                    listener.onMemberUpdated(vaults.home, System.currentTimeMillis())
                }
                else -> {}
            }
        }
    }
}

/**
 * What the device has once for automatic sync, whatever homes it has
 * (APP-PROTOCOL.md "Sessions and asks, by vault"): one listener (the local
 * network and the tunnel), one advertisement, one browser. A host pins the
 * union of every hosting home's devices and members, then takes the home
 * from the `mark` of the guest's first message.
 */
internal class SyncPort(
    private val identity: IdentityKeyProvider,
    private val advertiser: SyncAdvertiser,
    private val browser: SyncBrowser,
    private val config: EngineConfig,
    private val tc: () -> TailcatNode?,
    private val note: (String) -> Unit,
) {
    private val lock = Any()
    /** A QR session is on screen or running: new automatic connections are refused (host) or wait (guest). */
    @Volatile var paused = false
    /** The instance name advertised now, or null. */
    @Volatile var instance: String? = null
        private set

    private val hosts = ArrayList<HomeSync>()
    private var server: ServerSocket? = null
    private var tunnel: AutoCloseable? = null
    private var advertising = false

    private class Browsing(val found: (SyncInstance) -> Unit, val lost: (String) -> Unit)
    private val browsers = LinkedHashMap<HomeSync, Browsing>()
    private val known = LinkedHashMap<String, SyncInstance>()

    /** [core] hosts from now (again: its role changed). The advertisement gets a new name, so every device sees it again. */
    fun host(core: HomeSync) {
        synchronized(lock) {
            hosts.remove(core)
            hosts.add(core)
            val srv = server ?: ServerSocket(0, 8, config.bindAddress).also { s ->
                server = s
                thread(name = "vulti-auto-accept", isDaemon = true) {
                    while (!s.isClosed) {
                        val socket = try { s.accept() } catch (_: Exception) { break }
                        socket.tcpNoDelay = true
                        thread(name = "vulti-auto-host", isDaemon = true) { handle(FrameConnection(socket)) }
                    }
                }
                // The same handling for a connection that came over tailcat.
                tunnel = try { tc()?.serve(Tailcat.SYNC_PORT, ::handle) } catch (_: Exception) { null }
            }
            if (advertising) try { advertiser.stop() } catch (_: Exception) {}
            val name = hex(ByteArray(8).also { SecureRandom().nextBytes(it) })
            instance = name
            advertising = true
            try { advertiser.start(name, srv.localPort) } catch (_: Exception) {}
        }
    }

    /** [core] no longer hosts; with no home hosting, the listener and the advertisement go. */
    fun unhost(core: HomeSync) {
        synchronized(lock) {
            if (!hosts.remove(core) || hosts.isNotEmpty()) return
            try { server?.close() } catch (_: Exception) {}
            server = null
            try { tunnel?.close() } catch (_: Exception) {}
            tunnel = null
            if (advertising) try { advertiser.stop() } catch (_: Exception) {}
            advertising = false
            instance = null
        }
    }

    private fun handle(c: FrameConnection) {
        try { serve(c) } catch (t: Throwable) { note("host: ${t::class.java.simpleName}"); c.close() }
    }

    private fun serve(c: FrameConnection) {
        val cores = synchronized(lock) { hosts.sortedBy { it.home } }
        // A QR session comes first.
        if (paused || cores.isEmpty()) { c.close(); return }
        val initiator = SessionInitiator(SessionPurpose.SYNC, identity)
        val qr = initiator.qr()
        val sid = hex(readOffer(qr).sessionId)
        c.send(mapOf("t" to "offer", "qr" to qr) + (if (cores.any { it.hostPriority() }) mapOf(RawFrames.NOW to 1) else emptyMap()))
        c.setReadTimeout(config.helloTimeoutMs)
        val hello = c.receive()
        // A QR guest trying every host it sees: not this session.
        if (hello.type != "hello" || hello["sid"] != sid) {
            c.send(mapOf("t" to "error", "reason" to "unknown session")); c.close(); return
        }
        // The union of every home's devices and members: the home is taken from the first message.
        val pins = LinkedHashMap<HomeSync, List<ByteArray>>()
        for (core in cores) try { core.hostPins()?.let { pins[core] = it } } catch (_: Exception) {}
        if (pins.isEmpty()) { c.close(); return }
        val union = ArrayList<ByteArray>()
        for (p in pins.values.flatten()) if (union.none { Pins.same(it, p) }) union.add(p)
        val result = try {
            initiator.finish(hello.bytes("response"), union)
        } catch (e: VultiException) {
            note("host: refused an unpinned device")
            c.send(mapOf("t" to "error", "reason" to "unknown device")); c.close(); return
        }
        c.sendFinish(hello, result.finishMessage)
        c.setReadTimeout(0)
        val q = LinkedBlockingQueue<Any>()
        val ch = Channel(c, result.session, q)
        ch.startReader()
        val sh = cores[0].firstInner(ch, q)
        val peer = result.session.peerIdentity()
        // The home with that mark whose roster or members has the sender; with no mark (an
        // older build), or none of that mark, the home that has the sender: home 0 if both do.
        val knowing = pins.filter { (_, p) -> p.any { Pins.same(it, peer) } }.keys.toList()
        val mark = (sh?.get("mark") as? String)?.takeIf { it.isNotEmpty() }
        // No mark (a build from before marks): the home whose roster has the sender (one of its vault's
        // devices) before a home that knows it only as a member; home 0 first within each.
        // A mark that is no home's here is refused: never given to another home.
        val core = if (mark != null) knowing.firstOrNull { mark in it.hostMarks() }
            else knowing.firstOrNull { it.rosterHas(peer) } ?: knowing.firstOrNull()
        if (core == null) {
            if (mark != null) note("host: a mark that is no vault's here")
            if (sh?.type == "sync_hello" && knowing.isNotEmpty()) knowing[0].refuse(ch, q) else ch.close()
            return
        }
        core.accepted(c, ch, q, peer, sh)
    }

    /** [core] browses: every instance seen now is reported to it at once, and each one that comes. */
    fun browse(core: HomeSync, found: (SyncInstance) -> Unit, lost: (String) -> Unit) {
        val seen = synchronized(lock) {
            val first = browsers.isEmpty()
            browsers[core] = Browsing(found, lost)
            if (first) {
                known.clear()
                try { browser.start(::onFound, ::onLost) } catch (e: Exception) { browsers.remove(core); throw e }
                emptyList()
            } else known.values.toList()
        }
        seen.forEach { try { found(it) } catch (_: Exception) {} }
    }

    fun unbrowse(core: HomeSync) {
        synchronized(lock) {
            if (browsers.remove(core) == null || browsers.isNotEmpty()) return
            try { browser.stop() } catch (_: Exception) {}
            known.clear()
        }
    }

    private fun onFound(inst: SyncInstance) {
        val to = synchronized(lock) { known[inst.name] = inst; browsers.values.toList() }
        to.forEach { try { it.found(inst) } catch (_: Exception) {} }
    }

    private fun onLost(name: String) {
        val to = synchronized(lock) { known.remove(name); browsers.values.toList() }
        to.forEach { try { it.lost(name) } catch (_: Exception) {} }
    }
}

/**
 * Automatic sync for the device (APP-PROTOCOL.md "Automatic sync", "Homes"):
 * one of these, with a list of homes. Each home has its own sessions and
 * asks ([HomeSync]); they share the device's listener, advertisement and
 * browser, and a guest dials a peer once for each home whose roster has it.
 * What is asked without naming a home is asked of the home in front; an
 * answer by id goes to the home that holds the ask.
 */
class AutoSync(
    private val identity: IdentityKeyProvider,
    /** Every home's files now, home 0 first: read again at [refresh]. */
    private val homes: () -> List<Vaults>,
    advertiser: SyncAdvertiser,
    browser: SyncBrowser,
    /** This device's user-visible name: `from` of the share packages it makes, and `name` in `share_hello`. */
    private val myName: String,
    private val listener: AutoSyncListener,
    private val config: EngineConfig = EngineConfig(),
    /** The public half (X9.63) of the quick device key: what a device package for this device is sealed to. */
    private val deviceKey: (() -> ByteArray)? = null,
    /** The home in front; null: the first. */
    private val front: () -> Vaults? = { null },
) {
    /** A device with one home. */
    constructor(identity: IdentityKeyProvider, vaults: Vaults, advertiser: SyncAdvertiser, browser: SyncBrowser, myName: String,
                listener: AutoSyncListener, config: EngineConfig = EngineConfig(), deviceKey: (() -> ByteArray)? = null) :
        this(identity, { listOf(vaults) }, advertiser, browser, myName, listener, config, deviceKey)

    private val lock = Any()
    @Volatile private var running = false
    @Volatile private var cores: List<HomeSync> = emptyList()

    /** Where to say what happened (no names, keys or vault data): the app's log, or a test. */
    @Volatile var log: ((String) -> Unit)? = null
        set(value) { field = value; cores.forEach { it.log = value } }

    /** A member (vulti-agent): how a grant that came is opened. */
    @Volatile var openGrant: ((ByteArray) -> LoginGrant)? = null
        set(value) { field = value; cores.forEach { it.openGrant = value } }

    /**
     * A member (vulti-agent): where its grants outlast a restart. One store
     * holds one membership's grants, so it is the first home's and no
     * other's: a second vault here keeps its grants in memory, never in
     * the first one's file.
     */
    @Volatile var grantStore: GrantStore? = null
        set(value) { field = value; cores.firstOrNull()?.grantStore = value }

    /** A member: the grants [grantStore] kept come back. Once, after [openGrant] and [grantStore] are set. */
    fun restoreGrants() { sync().firstOrNull()?.restoreGrants() }

    private val port = SyncPort(identity, advertiser, browser, config,
        { if (config.tailcat) try { homes().firstOrNull()?.tailcat() } catch (_: Exception) { null } else null },
        { what -> try { log?.invoke(what) } catch (_: Exception) {} })

    /** A QR session (pair, unlock, reshare, share) is on screen or running: see [SyncPort.paused]. Sessions already open go on. */
    var paused: Boolean
        get() = port.paused
        set(value) { port.paused = value }

    /** The instance name advertised now, or null. */
    val instance: String? get() = port.instance

    /** The homes as they are now: a new one gets its sync, a removed one's ends. */
    private fun sync(): List<HomeSync> = synchronized(lock) {
        val now = (try { homes() } catch (_: Exception) { cores.map { it.of } }).filter { v -> gone.none { it === v } }
        val old = cores
        if (now.size == old.size && now.indices.all { now[it] === old[it].of }) return old
        val next = now.map { v ->
            old.firstOrNull { it.of === v } ?: HomeSync(identity, v, port, myName, listener, config, deviceKey).also {
                it.marked = { by, id -> cores.filter { o -> o !== by }.forEach { o -> o.giveUpPiece(id) } }
                it.log = log
                it.openGrant = openGrant
                if (v === now.first()) it.grantStore = grantStore
                if (running) it.start()
            }
        }
        old.filter { o -> next.none { it === o } }.forEach { try { it.setUnlocked(null); it.stop() } catch (_: Exception) {} }
        cores = next
        next
    }

    /** Homes ended here ([end]): never synced again, even while the app still lists them. */
    private val gone = java.util.concurrent.CopyOnWriteArrayList<Vaults>()

    /**
     * The homes of [going] are about to be removed ([Homes.leaving]):
     * their sync ends, and this waits, at most [waitMs], until no session,
     * dialer or hosted connection of theirs is left. What an ask or a piece
     * was kept under by their number is gone with them.
     */
    fun end(going: List<Vaults>, waitMs: Long = 3_000) {
        val ending = synchronized(lock) {
            gone.addAll(going)
            val e = cores.filter { c -> going.any { it === c.of } }
            cores = cores.filter { c -> e.none { it === c } }
            e
        }
        ending.forEach { it.end() }
        val until = System.currentTimeMillis() + waitMs
        while (ending.any { !it.quiet() } && System.currentTimeMillis() < until) Thread.sleep(20)
    }

    /** Each home's sync, home 0 first. */
    val all: List<HomeSync> get() = sync()

    /** The sync of home [number], or null. */
    fun home(number: Int): HomeSync? = sync().firstOrNull { it.home == number }

    /** The sync of the home in front. */
    val inFront: HomeSync? get() {
        val all = sync()
        val f = try { front() } catch (_: Exception) { null }
        // (None at all only for a moment, while the device's one vault is being deleted.)
        return all.firstOrNull { it.of === f } ?: all.firstOrNull()
    }

    /** The app came to the foreground. */
    fun start() { running = true; sync().forEach { it.start() } }

    /** The app went to the background (or closes): every automatic session ends with `bye`. */
    fun stop() { running = false; sync().forEach { it.stop() } }

    /** Re-read what the device has (a home, a membership or a vault appeared or went) and browse or not accordingly. */
    fun refresh() { sync().forEach { it.refresh() } }

    /**
     * The unlocked vault changed: [unlocked] is it (null: locked), [link] the
     * link the QR unlock made, if any. One vault is open at a time: the
     * session is its home's, and every other home is locked.
     */
    fun setUnlocked(unlocked: VaultSession?, link: Link? = null) {
        val all = sync()
        // The open vault's own home, and no other: a session that is no home's here is not taken for the one in front.
        val its = unlocked?.let { u -> all.firstOrNull { it.of === u.homeVaults } ?: return }
        if (its != null) {
            all.forEach { if (it !== its && it.unlocked != null) it.setUnlocked(null) }
            its.setUnlocked(unlocked, link)
        } else {
            val had = all.filter { it.unlocked != null }
            (if (had.isEmpty()) all else had).forEach { it.setUnlocked(null) }
        }
    }

    // Asked of the home in front.
    fun sendCodePiece(host: String, username: String, piece: Totp, both: Boolean = false): Boolean = inFront?.sendCodePiece(host, username, piece, both) ?: false
    /** The code of [piece], shown on another device for the last Get of it in the vault in front. */
    fun shownThere(piece: Totp): ShownThere? = inFront?.shownThere(piece)
    /** Show code here: it goes back through the vault the piece came to ([home]), and no other. */
    fun showThere(t: Totp, theirs: Totp, nowSec: Long = System.currentTimeMillis() / 1000, home: Int? = null): Boolean =
        of(home).map { it.showThere(t, theirs, nowSec) }.any { it }
    fun askCodeBack(host: String, username: String, piece: Totp): String? = inFront?.askCodeBack(host, username, piece)
    fun scanAsk(purpose: String, by: String): String = inFront?.scanAsk(purpose, by) ?: ""
    /** The piece for [host]/[username] was shown or set aside: in [home] (the one [AutoSyncListener.onCodePiece] named), or the home in front. */
    fun codeShown(host: String, username: String, home: Int? = null) =
        (if (home == null) inFront else sync().firstOrNull { it.home == home })?.codeShown(host, username) ?: Unit
    fun askCode(host: String, username: String, agent: String = ""): String? = inFront?.askCode(host, username, agent)
    internal fun askCode(host: String, username: String, agent: String, id: String): String? = inFront?.askCode(host, username, agent, id)
    fun askLogins(ids: List<String>, purpose: String, reason: String, agent: String = ""): String? = inFront?.askLogins(ids, purpose, reason, agent)
    fun notePendingChange(loginId: String, cred: Credential): Boolean = inFront?.notePendingChange(loginId, cred) ?: false
    fun pendingChange(loginId: String): Credential? = inFront?.pendingChange(loginId)
    fun pendingLoginAsk(): MyLoginAsk? = inFront?.pendingLoginAsk()
    fun ownerUnlockedNow(): Boolean = inFront?.ownerUnlockedNow() ?: false
    fun pendingCodeAsk(): MyAsk? = inFront?.pendingCodeAsk()
    fun myGrants(): List<LoginGrant> = inFront?.myGrants() ?: emptyList()
    fun grantedLogin(loginId: String): GrantLogin? = inFront?.grantedLogin(loginId)
    fun grantedUntil(loginId: String): Long? = inFront?.grantedUntil(loginId)
    fun grantedCode(loginId: String): GivenCode? = inFront?.grantedCode(loginId)
    fun keepGrantsFor(askFirst: Set<String>) { inFront?.keepGrantsFor(askFirst) }
    fun noteLoginUsed(loginId: String) { inFront?.noteLoginUsed(loginId) }
    internal fun askOnScanOnly(m: JsonObject, waitMs: Long): JsonObject? = inFront?.askOnScanOnly(m, waitMs)
    internal fun forgetBack() = sync().forEach { it.forgetBack() }

    // Answered by the home that holds the ask. An id alone does not say whose it is (two homes may
    // each hold an ask with the same id): with [home], only that home is asked, and no other answers.
    private fun of(home: Int?): List<HomeSync> = if (home == null) sync() else sync().filter { it.home == home }
    fun scanAskEnd(id: String) = sync().forEach { it.scanAskEnd(id) }
    fun codeBack(id: String, home: Int? = null): MyAsk? = of(home).firstNotNullOfOrNull { it.codeBack(id) }
    fun giveCodeBack(id: String, t: Totp, nowSec: Long = System.currentTimeMillis() / 1000, home: Int? = null): Boolean =
        of(home).firstOrNull { it.tookPiece(id) }?.giveCodeBack(id, t, nowSec) ?: false
    fun denyCodeBack(id: String, home: Int? = null) { of(home).firstOrNull { it.tookPiece(id) }?.denyCodeBack(id) }
    fun askPiece(id: String, home: Int? = null): Totp? = of(home).firstNotNullOfOrNull { it.askPiece(id) }
    fun sendAskPiece(id: String, piece: Totp, home: Int? = null): Boolean = of(home).any { it.sendAskPiece(id, piece) }
    fun giveCode(id: String, code: String, untilSec: Long, period: Long, next: String? = null, home: Int? = null): Boolean = of(home).any { it.giveCode(id, code, untilSec, period, next) }
    fun giveCodeOf(id: String, t: Totp, nowSec: Long = System.currentTimeMillis() / 1000, home: Int? = null): GivenCode? = of(home).firstNotNullOfOrNull { it.giveCodeOf(id, t, nowSec) }
    fun declineAsk(id: String, home: Int? = null): Boolean = of(home).any { it.declineAsk(id) }
    fun myAsk(id: String, home: Int? = null): MyAsk? = of(home).firstNotNullOfOrNull { it.myAsk(id) }
    fun allowLogins(askId: String, ids: List<String>, minutes: Int, home: Int? = null): RunningGrant? = of(home).firstNotNullOfOrNull { it.allowLogins(askId, ids, minutes) }
    internal fun allowLoginsUntil(askId: String, ids: List<String>, untilSec: Long, minutes: Int): RunningGrant? =
        sync().firstNotNullOfOrNull { it.allowLoginsUntil(askId, ids, untilSec, minutes) }
    fun declineLoginAsk(askId: String, home: Int? = null): Boolean = of(home).any { it.declineLoginAsk(askId) }
    fun endLoginAccess(askId: String, home: Int? = null): Boolean = of(home).any { it.endLoginAccess(askId) }
    fun myLoginAsk(id: String, home: Int? = null): MyLoginAsk? = of(home).firstNotNullOfOrNull { it.myLoginAsk(id) }

    // Every home's.
    internal val codesUnacked: Int get() = sync().sumOf { it.codesUnacked }
    fun memberAsks(): List<MemberAsk> = sync().flatMap { it.memberAsks() }
    fun loginAsks(): List<LoginAsk> = sync().flatMap { it.loginAsks() }
    /** While every vault here is locked, those of the home in front: nothing on a locked screen, or beside an open vault, says that another vault's bot asks. */
    fun lockedLoginAsks(): List<LockedLoginAsk> = if (sync().any { it.isOpen }) emptyList() else inFront?.lockedLoginAsks() ?: emptyList()
    fun allowLockedLogins(askId: String, bots: List<LockedBot>, ids: List<String>, minutes: Int, home: Int? = null): RunningGrant? =
        of(home).firstNotNullOfOrNull { it.allowLockedLogins(askId, bots, ids, minutes) }
    fun declineLockedAsk(askId: String, home: Int? = null): Boolean = of(home).any { it.declineLockedAsk(askId) }
    fun loginGrants(): List<RunningGrant> = sync().flatMap { it.loginGrants() }
}
