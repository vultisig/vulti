// A remote agent's Vulti (docs/REMOTE-AGENT.md): an ordinary sharing member
// (SPEC.md 6.11) with no screen and no user check, for an AI agent on its own
// server. It joins with the owner's share code, then Gets, Adds and Edits the
// logins shared with it; its saves reach the owner by automatic sync. It never
// gets 2FA codes (SPEC.md 6.23) or anything that is not shared.
package com.vulti.desktop.agent

import uniffi.vulti_ffi.SecondFactor
import com.vulti.desktop.core.DesktopStore
import com.vulti.desktop.core.Fs
import com.vulti.desktop.core.JmdnsAdvertiser
import com.vulti.desktop.core.JmdnsHubFinder
import com.vulti.desktop.core.JmdnsSyncAdvertiser
import com.vulti.desktop.core.JmdnsSyncBrowser
import com.vulti.desktop.platform.common.PqSeedBlob
import com.vulti.desktop.platform.common.SoftIdentityKey
import com.vulti.desktop.platform.dev.FileSecretStore
import com.vulti.desktop.platform.dev.SoftwareDeviceKey
import com.vulti.desktop.platform.dev.loadKeyPair
import com.vulti.engine.Advertiser
import com.vulti.engine.AutoSync
import com.vulti.engine.MyAsk
import com.vulti.engine.AutoSyncListener
import com.vulti.engine.Engine
import com.vulti.engine.EngineConfig
import com.vulti.engine.EngineListener
import com.vulti.engine.HubFinder
import com.vulti.engine.Outcome
import com.vulti.engine.QuickTier
import com.vulti.engine.SyncAdvertiser
import com.vulti.engine.SyncBrowser
import com.vulti.engine.Vaults
import com.vulti.engine.siteKey
import com.vulti.engine.siteToHost
import uniffi.vulti_ffi.PasswordStyle
import java.nio.file.Path
import java.security.SecureRandom

/** How the agent reaches the owner's devices: mDNS and tailcat in use, loopback in the tests. */
class AgentNet(
    val finder: HubFinder = JmdnsHubFinder(),
    val advertiser: () -> Advertiser = { JmdnsAdvertiser() },
    val syncAdvertiser: SyncAdvertiser = JmdnsSyncAdvertiser(),
    val syncBrowser: SyncBrowser = JmdnsSyncBrowser(),
    val engine: EngineConfig = EngineConfig(),
)

/**
 * A login as the agent gets it: never a 2FA secret. [id]: its entry id in the owner's vault ("" until the owner took it in).
 * [ask]: an ask-first login not allowed now (SPEC.md 6.33): no password, no notes; [until]: while allowed, when that ends (Unix seconds).
 */
data class AgentLogin(val site: String, val username: String, val password: String, val notes: String = "", val id: String = "",
                      val ask: Boolean = false, val until: Long = 0,
                      /** An allowed ask-first login with a change of this agent's own (in memory only), waiting for the owner. */
                      val pending: Boolean = false)

/** An ask-first login as vulti_list shows it: what it is, its health line, and the end of a grant running for it (0: none). */
data class AskFirstView(val login: uniffi.vulti_ffi.AskFirstLogin, val until: Long)

/** A shared secret key as vulti_get gives it: its secret only while allowed ([ask] false). */
data class KeyView(val id: String, val title: String, val type: String, val secret: String, val passphrase: String,
                   val public: String, val until: Long, val ask: Boolean)

/** Which shared login a call means: [id] (from vulti_get), or [site] and [username]. */
data class LoginRef(val site: String = "", val username: String = "", val id: String = "") {
    override fun toString() = if (id.isNotEmpty()) "id $id" else "$username on $site"
}

/** One login of a batch call and how it went: [error] null when it was saved. */
data class BatchResult(val ref: LoginRef, val login: AgentLogin?, val error: String?)

/** A save as vulti_status lists it: [state] in words. */
data class SaveState(val save: AgentSave, val pending: Boolean, val state: String)

/** The longest line an agent may add to a login's notes. */
const val NOTE_LINE_MAX = 500

class AgentException(message: String) : Exception(message)

/** How long a CLI wait for a 2FA code lasts (the ask itself stays open 2 minutes). */
const val NEED_CODE_MS = 90_000L

/** How long a CLI wait for ask-first logins lasts: the ask's whole life (SPEC.md 6.33). */
const val NEED_LOGINS_MS = 600_000L

/** How long after an ask for logins an answer no call waited for is still told: past it, the same words are a new job. */
const val ANSWER_TOLD_MS = 3_600_000L

/** MCP clients time out around 60 s: one tools/call waits at most this long, then the ask stays pending. */
const val MCP_WAIT_MS = 45_000L

/** The longest `wait_seconds` an MCP call may ask for. */
const val MCP_WAIT_MAX_S = 50

class RemoteAgent(
    /** Everything it keeps: keys, package, quick store, unsynced saves (0700). */
    val dir: Path,
    /** The name the owner sees ("Share with <name>?", Sharing). */
    val name: String,
    private val net: AgentNet = AgentNet(),
    /**
     * Join as a bot (`"agent":true`), which the owner's device puts on Ask
     * first (SPEC.md 6.33). False: join as a member from before Ask first
     * did, which gets every shared password (tests of what every member does).
     */
    private val asBot: Boolean = true,
) : AutoCloseable {
    init { Fs.ensureDir(dir) }

    private val secrets = FileSecretStore(dir.resolve("secrets"))
    private val identity = loadKeyPair(secrets, "identity.key").let { (k, pub) -> SoftIdentityKey(pub, k, PqSeedBlob.loadOrCreate(secrets, "identity-pq.key")) }
    /** No hardware and no user on a server: a software key, opened for each call. */
    private val key = loadKeyPair(secrets, "device.key").let { (k, pub) -> SoftwareDeviceKey(k, pub) }
    val store = DesktopStore.flat(dir.resolve("store"))
    val vaults = Vaults(store, key).also { it.ensureSlots() }
    private val quick = QuickTier(vaults, key, WINDOW_MS, publicKey = { key.publicKey })
    private val lock = Any()

    private val saves = AgentSaves(dir.resolve("saves.json"))

    @Volatile var lastUpdateMs = 0L; private set
    @Volatile var removed = false; private set

    private val auto: AutoSync by lazy {
        AutoSync(identity, vaults, net.syncAdvertiser, net.syncBrowser, name, object : AutoSyncListener {
            override fun onMemberUpdated(atMs: Long) { lastUpdateMs = atMs }
            override fun onNoLongerShared() { removed = true }
        }, net.engine, deviceKey = { key.publicKey }).also { a ->
            // A login grant is sealed to this device's key: opened as it comes, and kept on disk only as sealed, until its end.
            a.openGrant = { sealed -> key.authorize(WINDOW_MS); uniffi.vulti_ffi.openLoginGrant(key, key.publicKey, sealed) }
            a.grantStore = SealedGrants(dir.resolve("grants.json"))
            a.restoreGrants()
        }
    }

    /** Each call is its own approval: nobody is there to ask. */
    private fun approve() {
        key.authorize(WINDOW_MS)
        quick.approved()
    }

    /** Answers a share code (the text of the owner's QR). The owner's device asks "Share with <name>?". */
    fun join(code: String): Outcome = synchronized(lock) {
        lateinit var engine: Engine
        engine = Engine(identity, vaults, net.finder, net.advertiser(), name, object : EngineListener {
            override fun onShareApproval() { approve(); engine.approveShare(true) }
        }, net.engine, quick = quick, deviceKey = { key.publicKey })
        engine.joinShare(code.trim(), agent = asBot)
    }

    val isMember: Boolean get() = vaults.isMember()

    /** Who shares with it. */
    val sharedBy: String? get() = vaults.membership()?.from?.takeIf { it.isNotBlank() }

    /** Automatic sync as a member: saves go to the owner, newer packages come back. */
    fun startSync() { syncing = true; auto.start() }

    @Volatile private var syncing = false

    /** A new save goes now, not at the next round: sync starts over, so the owner's devices are reached again. */
    private fun sendNow() {
        if (syncing) try { auto.stop(); auto.start() } catch (_: Exception) {}
    }

    /** Saves not yet delivered to the owner. */
    fun unsynced(): Int = vaults.sharedSaves().size

    /** The shared sites, from the package: a login it added shows once the owner took it in (Get finds it at once). */
    fun sites(): List<String> = synchronized(lock) {
        requireMember()
        // A newer package from automatic sync first, as a Get would take it.
        approve()
        quick.useWaiting()
        approve()
        quick.sharedSites().orEmpty()
    }

    /**
     * The shared logins for [site] ("github" or "github.com"). An ask-first
     * login comes without password and notes ([AgentLogin.ask]) unless the
     * owner allowed it now; a Get of an allowed one is reported to the owner.
     */
    fun get(site: String): List<AgentLogin> = synchronized(lock) {
        requireMember()
        approve()
        quick.useWaiting()
        val whole = find(site)
        val asked = askFirstLogins().filter { matches(site, it.host) }
        val askedKeys = asked.map { hostOf(it.host) to it.username }.toSet()
        whole.filter { (hostOf(it.site) to it.username) !in askedKeys } + asked.map { a -> asView(a, whole) }
    }

    /** The shared login with entry id [id] (vulti_get gives each login's id). */
    /**
     * A shared secret key by its id (SPEC.md 6.33): always ask first, so its
     * secret only while a grant holds it (reported to the owner as a use);
     * null when [id] is not a shared key.
     */
    fun key(id: String): KeyView? = synchronized(lock) {
        requireMember()
        approve()
        quick.useWaiting()
        val a = askFirstLogins().firstOrNull { it.id == id && it.kind == com.vulti.engine.SECRET_KIND } ?: return null
        val g = auto.grantedLogin(id)?.takeIf { it.kind == com.vulti.engine.SECRET_KIND }
        if (g != null) auto.noteLoginUsed(id)
        KeyView(a.id, a.title, a.keyType, g?.password.orEmpty(), g?.passphrase.orEmpty(), g?.public.orEmpty(),
            if (g != null) auto.grantedUntil(id) ?: 0 else 0, ask = g == null)
    }

    fun byId(id: String): AgentLogin = synchronized(lock) {
        requireMember()
        approve()
        quick.useWaiting()
        askFirstLogins().firstOrNull { it.id == id }?.let { a -> return asView(a, find(a.host)) }
        locate(LoginRef(id = id))
    }

    /**
     * An ask-first login as Get gives it: allowed now, its password and notes
     * (this agent's own change of it first, kept in memory while the grant
     * lasts), counted as a use; else neither, with `ask`.
     */
    @Suppress("UNUSED_PARAMETER")
    private fun asView(a: uniffi.vulti_ffi.AskFirstLogin, found: List<AgentLogin>): AgentLogin {
        val g = auto.grantedLogin(a.id) ?: return AgentLogin(hostOf(a.host), a.username, "", "", a.id, ask = true)
        auto.noteLoginUsed(a.id)
        val until = auto.grantedUntil(a.id) ?: 0
        auto.pendingChange(a.id)?.let { p -> return AgentLogin(hostOf(a.host), p.username, p.password, p.notes, a.id, until = until, pending = true) }
        return AgentLogin(hostOf(a.host), a.username, g.password, g.notes, a.id, until = until)
    }

    /** An ask-first login (SPEC.md 6.33): its saves go to the owner sealed, and nothing readable to a file here. */
    private fun AgentLogin.isAskFirst(): Boolean = id.isNotEmpty() && askFirstLogins().any { it.id == id }

    /** After a save of an ask-first login: what it set, in memory beside the grant until it ends. */
    private fun keepPending(found: AgentLogin, cred: uniffi.vulti_ffi.Credential) {
        if (found.isAskFirst()) auto.notePendingChange(found.id, cred)
    }

    /** "github" finds every github site, "github.com" only that one (as Get does). */
    private fun matches(query: String, host: String): Boolean {
        val q = query.trim().lowercase()
        val h = hostOf(host)
        if (q.isEmpty()) return false
        if ('.' in q) return h == hostOf(q) || h.endsWith(".${hostOf(q)}")
        return h.split('.').any { it == q }
    }

    /** The ask-first logins in the last package, each with the end of a grant running for it (vulti_list). */
    fun askFirst(): List<AskFirstView> = synchronized(lock) {
        requireMember()
        approve()
        quick.useWaiting()
        askFirstLogins().map { AskFirstView(it, auto.grantedUntil(it.id) ?: 0) }
    }

    /**
     * vulti_need_logins (SPEC.md 6.33): asks the owner to allow the ask-first
     * logins [refs] to [purpose] ("use" or "change"), with [reason], and waits
     * up to [waitMs] for the answer, outside the agent's lock. The ask with its
     * answer, or null when nothing reached the owner (no membership). An ask
     * of the same that was answered since the last call is told first, and
     * nothing is asked then: the owner has just answered it.
     */
    fun needLogins(refs: List<LoginRef>, purpose: String, reason: String, waitMs: Long = NEED_LOGINS_MS,
                   cancelled: () -> Boolean = { false }): com.vulti.engine.MyLoginAsk? {
        if (purpose != "use" && purpose != "change") throw AgentException("purpose is \"use\" or \"change\"")
        if (reason.isBlank()) throw AgentException("give a reason: one sentence the owner sees as your words")
        if (refs.isEmpty() || refs.size > com.vulti.engine.LOGIN_ASK_MAX) throw AgentException("1 to ${com.vulti.engine.LOGIN_ASK_MAX} logins in one ask")
        val ids = synchronized(lock) {
            requireMember()
            approve()
            quick.useWaiting()
            val asked = askFirstLogins()
            val whole = packageLogins()
            refs.map { r ->
                val a = if (r.id.isNotEmpty()) asked.firstOrNull { it.id == r.id }
                    else asked.firstOrNull { it.kind != com.vulti.engine.SECRET_KIND && hostOf(it.host) == hostOf(r.site) && it.username == r.username }
                a?.id ?: when {
                    (r.id.isNotEmpty() && whole.any { it.id == r.id }) ||
                        (r.id.isEmpty() && whole.any { hostOf(it.host) == hostOf(r.site) && it.username == r.username }) ->
                        throw AgentException("$r is always available: vulti_get gives it without asking")
                    else -> throw AgentException("no ask-first login $r: vulti_list lists them")
                }
            }.distinct()
        }
        if (!syncing) startSync()
        untoldAnswer()?.takeIf { it.logins == ids && it.purpose == purpose && it.reason == cleanReason(reason) }?.let { untold = null; return it }
        val id = try { auto.askLogins(ids, purpose, reason, agent = name) } catch (e: com.vulti.engine.ProtocolException) {
            throw AgentException(e.message ?: "not asked")
        } ?: return null
        val end = System.currentTimeMillis() + waitMs.coerceAtLeast(0)
        while (true) {
            val a = auto.myLoginAsk(id) ?: return null
            if (a.state != com.vulti.engine.MyLoginAsk.State.ASKING || cancelled() || System.currentTimeMillis() >= end) {
                // Still open, or nobody is there to read the answer: the next call tells it.
                untold = id.takeIf { a.state == com.vulti.engine.MyLoginAsk.State.ASKING || cancelled() }
                return a
            }
            Thread.sleep(250)
        }
    }

    /** The last ask for logins, while the bot has not been told its answer. In memory only, as the ask is. */
    @Volatile private var untold: String? = null

    /** The owner's answer to the last ask when no call was waiting for it: declined, or allowed and still so. For [ANSWER_TOLD_MS] after the ask. */
    fun untoldAnswer(): com.vulti.engine.MyLoginAsk? = untold?.let { auto.myLoginAsk(it) }?.takeIf {
        System.currentTimeMillis() - it.atMs < ANSWER_TOLD_MS && when (it.state) {
            com.vulti.engine.MyLoginAsk.State.DECLINED -> true
            com.vulti.engine.MyLoginAsk.State.ALLOWED -> it.untilSec > System.currentTimeMillis() / 1000
            else -> false
        }
    }

    /** [reason] as the ask keeps it. */
    private fun cleanReason(reason: String) = reason.replace(Regex("\\s+"), " ").trim().take(com.vulti.engine.LOGIN_ASK_REASON_MAX)

    /** The ask for logins still waiting on the owner, or null. */
    fun pendingLoginAsk(): com.vulti.engine.MyLoginAsk? = try { auto.pendingLoginAsk() } catch (_: Exception) { null }

    /** Vulti is open and unlocked now on a device of the owner's, where an ask for logins shows. */
    val ownerUnlocked: Boolean get() = try { auto.ownerUnlockedNow() } catch (_: Exception) { false }

    /** The ask for a 2FA code still waiting on the owner, or null. */
    fun pendingCodeAsk(): MyAsk? = try { auto.pendingCodeAsk() } catch (_: Exception) { null }

    /** The grants running now, without passwords: (ask id, purpose, login ids, until). For vulti_status. */
    fun grants(): List<uniffi.vulti_ffi.LoginGrant> = auto.myGrants().map { g -> g.copy(logins = g.logins.map { it.copy(password = "", notes = "", passphrase = "") }) }

    /** A new login in the shared list, for the owner to take in. */
    fun add(site: String, username: String, password: String, secondFactor: SecondFactor? = null): AgentLogin = synchronized(lock) {
        requireMember()
        val host = siteToHost(site) ?: throw AgentException("not a site: $site")
        if (password.isEmpty()) throw AgentException("empty password")
        approve()
        if (find(host).any { it.username == username }) throw AgentException("$username on $host is already shared: use vulti_edit")
        logged("add", "new login", AgentLogin(host, username, ""), password = password) {
            approve()
            quick.saveLocked(host, username, password, toShared = true, secondFactor = secondFactor)
        }
        sendNow()
        AgentLogin(host, username, password)
    }

    /** A new password (or username) for a shared login; the owner keeps it or not. */
    fun edit(ref: LoginRef, password: String, newUsername: String? = null,
             secondFactor: SecondFactor? = null): AgentLogin = synchronized(lock) {
        requireMember()
        if (password.isEmpty()) throw AgentException("empty password")
        val found = locate(ref, ", vulti_add adds one")
        val username = found.username
        val user = newUsername?.takeIf { it.isNotBlank() } ?: username
        // Only what it changes (SPEC.md 6.20): the owner's Vulti keeps the rest of the login.
        val changes = listOfNotNull("password".takeIf { password != found.password }, "username".takeIf { user != username },
            "second_factor".takeIf { secondFactor != null })
        if (changes.isEmpty()) throw AgentException("nothing to change: that is the password Vulti has")
        val what = listOfNotNull("new password".takeIf { "password" in changes }, "username → $user".takeIf { "username" in changes },
            secondFactor?.let { "second factor ${it.method}" }).joinToString(", ")
        logged("edit", what, found, newUsername = user.takeIf { it != username }.orEmpty(),
            password = password.takeIf { "password" in changes }) {
            approve()
            quick.saveLocked(found.site, user, password, notes = found.notes, editOf = username, toShared = true, secondFactor = secondFactor,
                keepsPassword = password == found.password, changes = changes, quickStore = !found.isAskFirst())
            keepPending(found, uniffi.vulti_ffi.Credential(user, password, notes = found.notes))
        }
        sendNow()
        AgentLogin(found.site, user, password, found.notes, found.id)
    }

    /**
     * How a shared login's site asks for a second factor when it is not a
     * code Vulti holds (SPEC.md 6.28): an edit that keeps the password and
     * changes only that; the owner keeps it or not.
     */
    fun setSecondFactor(ref: LoginRef, secondFactor: SecondFactor): AgentLogin = synchronized(lock) {
        requireMember()
        edit(ref, locate(ref, ", vulti_add adds one").password, null, secondFactor)
    }

    /**
     * Ask the owner to retire a shared login (one no longer used, an account
     * closed): it waits under the owner's pending saves, and Retire there
     * puts it aside on every device (SPEC.md 6.28). Nothing is deleted, and
     * until then Get here still gives it.
     */
    fun retire(ref: LoginRef): AgentLogin = synchronized(lock) { retireOne(ref).also { sendNow() } }

    /** [retire] for each of [refs], sent together: one call, not one per login. */
    fun retireAll(refs: List<LoginRef>): List<BatchResult> = synchronized(lock) {
        batch(refs) { retireOne(it) }
    }

    private fun retireOne(ref: LoginRef): AgentLogin {
        requireMember()
        val found = locate(ref)
        logged("retire", "asked to retire", found) {
            approve()
            quick.saveLocked(found.site, found.username, found.password, notes = found.notes, editOf = found.username, toShared = true,
                retire = true, keepsPassword = true)
        }
        return found
    }

    /**
     * Label a shared login (SPEC.md 6.29) so the owner can sort by it. The
     * owner's device applies it at once: it changes nothing else.
     */
    fun label(ref: LoginRef, label: String): AgentLogin = synchronized(lock) { labelOne(ref, label).also { sendNow() } }

    /** [label] for each (login, label) of [items], sent together: one call, not one per login. */
    fun labelAll(items: List<Pair<LoginRef, String>>): List<BatchResult> = synchronized(lock) {
        val labels = items.toMap()
        batch(items.map { it.first }) { labelOne(it, labels.getValue(it)) }
    }

    private fun labelOne(ref: LoginRef, label: String): AgentLogin {
        requireMember()
        // A built-in's name gives the built-in; anything else is a label of the owner's own words.
        val clean = uniffi.vulti_ffi.cleanLabel(label)?.takeIf { it.isNotEmpty() }
            ?: throw AgentException("label is one of " + uniffi.vulti_ffi.loginLabels().joinToString(", ") + ", or the owner's own (24 characters at most)")
        val found = locate(ref)
        logged("label", "label ${uniffi.vulti_ffi.loginLabelName(clean)}", found) {
            approve()
            quick.saveLocked(found.site, found.username, found.password, notes = found.notes, editOf = found.username, toShared = true,
                label = clean, keepsPassword = true, changes = listOf("label"), quickStore = !found.isAskFirst())
        }
        return found
    }

    /**
     * A note on a shared login. [add]: one line added under its notes, as
     * they are on the owner's device when they keep it (newlines become
     * spaces). [replace]: all of the notes, only with [was], the notes as
     * [get] gave them, so nothing unread is lost. The owner keeps it or not.
     */
    fun note(ref: LoginRef, add: String?, replace: String?, was: String?): AgentLogin = synchronized(lock) {
        requireMember()
        if ((add == null) == (replace == null)) throw AgentException("give add (a line to append) or replace, not both")
        val found = locate(ref)
        val username = found.username
        if (add != null) {
            val line = add.replace(Regex("\\s+"), " ").trim()
            if (line.isEmpty()) throw AgentException("empty note")
            if (line.length > NOTE_LINE_MAX) throw AgentException("a note line is $NOTE_LINE_MAX characters at most")
            val notes = uniffi.vulti_ffi.withNoteLine(found.notes, line)
            if (notes == found.notes) throw AgentException("the notes end with that line already")
            logged("note", "note line added", found) {
                approve()
                quick.saveLocked(found.site, username, found.password, notes = notes, editOf = username, toShared = true,
                    keepsPassword = true, changes = listOf("note_line"), noteLine = line, quickStore = !found.isAskFirst())
                keepPending(found, uniffi.vulti_ffi.Credential(username, found.password, notes = notes))
            }
            sendNow()
            return found.copy(notes = notes)
        }
        if (was == null || was != found.notes) {
            throw AgentException("read the notes with vulti_get first and pass them, unchanged, as was: replace is only for notes you have read")
        }
        if (replace == found.notes) throw AgentException("those are the notes already")
        logged("note", "notes replaced", found) {
            approve()
            quick.saveLocked(found.site, username, found.password, notes = replace!!, editOf = username, toShared = true,
                keepsPassword = true, changes = listOf("notes"), quickStore = !found.isAskFirst())
            keepPending(found, uniffi.vulti_ffi.Credential(username, found.password, notes = replace))
        }
        sendNow()
        return found.copy(notes = replace!!)
    }

    /**
     * The saves this agent made, newest first, each waiting to be delivered
     * or delivered (and, where the owner's last package shows it, kept); and
     * how many undelivered saves it made before it kept this list.
     */
    fun saveStates(): Pair<List<SaveState>, Int> = synchronized(lock) {
        val pending = store.inboxIds()
        val all = saves.all()
        val earlier = (pending - all.map { it.id }.toSet()).size
        val pkg = if (isMember && all.any { it.id !in pending }) {
            approve()
            quick.useWaiting()
            packageLogins()
        } else emptyList()
        all.asReversed().map { SaveState(it, it.id in pending, stateOf(it, it.id in pending, pkg)) } to earlier
    }

    private fun stateOf(s: AgentSave, pending: Boolean, pkg: List<uniffi.vulti_ffi.Entry>): String {
        if (pending) return "waiting to be delivered"
        val atSite = pkg.filter { hostOf(it.host) == hostOf(s.site) }
        return when (s.kind) {
            "add", "edit" -> if (s.check.isEmpty()) "delivered; the owner keeps it or not" else {
                val match = atSite.filter { s.carries(it.password) }
                when {
                    match.isEmpty() -> "delivered, not kept yet: it waits under the owner's pending saves, or they did not keep it"
                    s.kind == "edit" && s.login.isNotEmpty() && match.none { it.id == s.login } && atSite.any { it.id == s.login } ->
                        "kept as a second login (Keep both)"
                    else -> "kept"
                }
            }
            "label" -> "delivered: the owner's Vulti applies a label as it arrives"
            else -> "delivered; the owner keeps it or not (the shared logins do not show it)"
        }
    }

    /**
     * Withdraw a save not yet delivered ([saveId] from [saveStates]). An
     * edit's login here goes back to the owner's copy, so cancel an edit
     * only when the site never took its password. Delivered ones are the
     * owner's to keep or not.
     */
    fun cancel(saveId: String): AgentSave = synchronized(lock) {
        requireMember()
        val all = saves.all()
        val s = all.firstOrNull { it.id == saveId } ?: throw AgentException("no save $saveId: vulti_status lists them")
        val pending = store.inboxIds()
        if (s.id !in pending) throw AgentException("already delivered: the owner keeps it or not now")
        if (s.kind == "edit") {
            val names = setOf(s.username, s.newUsername).filter { it.isNotEmpty() }.toSet()
            val others = all.filter { it.id != s.id && it.id in pending && it.kind == "edit" && hostOf(it.site) == hostOf(s.site) &&
                (it.username in names || it.newUsername in names) }
            if (others.isNotEmpty()) throw AgentException("another edit of this login waits too (${others.joinToString { it.id }}): " +
                "cancel works only when one edit of a login waits")
            val e = packageLogins().firstOrNull { it.id == s.login }
                ?: throw AgentException("cannot put this login back as the owner has it, so the edit stays")
            approve()
            quick.restoreShared(hostOf(s.site), s.newUsername.ifEmpty { s.username },
                uniffi.vulti_ffi.Credential(e.username, e.password, notes = e.notes))
        }
        vaults.removeInbox(listOf(s.id))
        saves.remove(s.id, pending - s.id)
        s
    }

    /**
     * vulti_need_code (SPEC.md 6.30): asks the owner's devices for the code of
     * the shared login on [site] ([username] when there are several) and waits
     * up to [waitMs] for the answer, outside the agent's lock. The ask, with
     * the answer, or null when no shared login there has a code the owner keeps.
     * A code that came with the owner's Allow (SPEC.md 6.33) is given at once,
     * with nothing asked.
     * As in [needLogins], an answer that came since the last call is told first:
     * a decline, or a code still good.
     */
    fun needCode(site: String, username: String?, waitMs: Long = NEED_CODE_MS, cancelled: () -> Boolean = { false }): MyAsk? {
        val (host, user, granted) = synchronized(lock) {
            val want = hostOf(site)
            val key = siteKey(want) ?: want
            val all = packageLogins().filter { it.ownerCode && (username == null || it.username == username) }.map { Triple(it.host, it.username, "") } +
                askFirstLogins().filter { it.ownerCode && (username == null || it.username == username) }.map { Triple(it.host, it.username, it.id) }
            // That host's; else, as vulti_list may name a login on a subdomain by its site alone, the site's; for a subdomain, the whole site's.
            val withCode = all.filter { hostOf(it.first) == want }.ifEmpty { all.filter { (if (want == key) siteKey(hostOf(it.first)) else hostOf(it.first)) == key } }
            when {
                withCode.isEmpty() -> return null
                withCode.size > 1 && withCode.map { it.second }.distinct().size == 1 && withCode.map { it.first }.distinct().size > 1 ->
                    throw AgentException("Several logins on $site have a 2FA code: pass the one you need as site (" + withCode.joinToString { it.first } + ").")
                withCode.size > 1 -> throw AgentException("Several logins on $site have a 2FA code: pass username (" +
                    withCode.joinToString { it.second } + ").")
                else -> withCode.single()
            }
        }
        if (granted.isNotEmpty()) auto.grantedCode(granted)?.let { c ->
            return MyAsk("", host, user, System.currentTimeMillis(), MyAsk.State.GIVEN, c.code, c.untilSec, c.next, c.period)
        }
        if (!syncing) startSync()
        untoldCodes.remove(host to user)?.let { auto.myAsk(it) }?.let { if (it.state == MyAsk.State.DECLINED || it.current() != null) return it }
        val id = auto.askCode(host, user, agent = name) ?: return null
        val end = System.currentTimeMillis() + waitMs.coerceAtLeast(0)
        while (true) {
            val a = auto.myAsk(id) ?: return null
            if (a.state != MyAsk.State.ASKING || cancelled() || System.currentTimeMillis() >= end) {
                if (a.state == MyAsk.State.ASKING || cancelled()) untoldCodes[host to user] = id
                return a
            }
            Thread.sleep(250)
        }
    }

    /** The asks for a code whose answer the bot has not been told, by site and username. The engine forgets them soon after they end. */
    private val untoldCodes = java.util.concurrent.ConcurrentHashMap<Pair<String, String>, String>()

    private fun find(site: String): List<AgentLogin> {
        approve()
        val found = quick.find(site)
        quick.settled()
        val logins = found.filter { it.shared && it.file == null }
        if (logins.isEmpty()) return emptyList()
        val ids = (packageLogins().map { Triple(it.host, it.username, it.id) } + askFirstLogins().map { Triple(it.host, it.username, it.id) })
            .groupBy { hostOf(it.first) to it.second }
        return logins.map { AgentLogin(it.site, it.username, it.password, it.notes,
            ids[hostOf(it.site) to it.username]?.singleOrNull()?.third.orEmpty()) }
    }

    private fun hostOf(site: String): String = siteToHost(site) ?: site.lowercase()

    /** The last package's logins (with entry ids) and its ask-first logins, opened once for each package that comes. */
    private var opened: Triple<ByteArray, List<uniffi.vulti_ffi.Entry>, List<uniffi.vulti_ffi.AskFirstLogin>>? = null

    private fun openPackage(): Pair<List<uniffi.vulti_ffi.Entry>, List<uniffi.vulti_ffi.AskFirstLogin>> {
        val sealed = vaults.sharedPackage() ?: return emptyList<uniffi.vulti_ffi.Entry>() to emptyList()
        opened?.let { (b, l, a) -> if (b.contentEquals(sealed)) return l to a }
        approve()
        val p = try { quick.sharedPackageOpened() } catch (_: Exception) { null } ?: return emptyList<uniffi.vulti_ffi.Entry>() to emptyList()
        val logins = p.logins.filter { !it.deleted && it.retiredAt == 0uL && it.file == null && it.host.isNotEmpty() }
        opened = Triple(sealed, logins, p.askFirst)
        // A login no longer shared, or now always available, leaves every grant at once (SPEC.md 6.33).
        auto.keepGrantsFor(p.askFirst.map { it.id }.toSet())
        return logins to p.askFirst
    }

    private fun packageLogins(): List<uniffi.vulti_ffi.Entry> = openPackage().first

    /** Ask first (SPEC.md 6.33): the logins this bot must ask for, from the last package. */
    private fun askFirstLogins(): List<uniffi.vulti_ffi.AskFirstLogin> = openPackage().second

    /** The shared login [ref] means, as Get gives it here (with this agent's own edits). */
    private fun locate(ref: LoginRef, hint: String = ""): AgentLogin {
        // An ask-first login: only while the owner allows it (SPEC.md 6.33).
        askFirstLogins().firstOrNull { a ->
            if (ref.id.isNotEmpty()) a.id == ref.id else hostOf(a.host) == hostOf(ref.site) && a.username == ref.username
        }?.let { a ->
            val v = asView(a, find(a.host))
            if (v.ask) throw AgentException("${a.username} on ${hostOf(a.host)} is ask first: ask the owner with vulti_need_logins")
            return v
        }
        if (ref.id.isNotEmpty()) {
            val e = packageLogins().firstOrNull { it.id == ref.id }
                ?: throw AgentException("no shared login with id ${ref.id}: vulti_get gives each login's id")
            return find(e.host).firstOrNull { it.username == e.username }
                ?: AgentLogin(hostOf(e.host), e.username, e.password, e.notes, e.id)
        }
        if (ref.site.isEmpty() || ref.username.isEmpty()) throw AgentException("give id, or site and username")
        return find(ref.site).firstOrNull { it.username == ref.username }
            ?: throw AgentException("no shared login for ${ref.username} on ${ref.site}: vulti_get lists them$hint")
    }

    /** Each of [refs] through [one]; what failed is reported, the rest go to the owner together. */
    private fun batch(refs: List<LoginRef>, one: (LoginRef) -> AgentLogin): List<BatchResult> {
        if (refs.isEmpty()) throw AgentException("no logins given")
        if (refs.size > MAX_BATCH) throw AgentException("at most $MAX_BATCH logins in one call")
        val made = ArrayList<AgentSave>()
        collecting = made
        val out = try {
            refs.map { r ->
                try {
                    BatchResult(r, one(r), null)
                } catch (e: AgentException) {
                    BatchResult(r, null, e.message)
                } catch (e: Exception) {
                    BatchResult(r, null, e.message ?: e.javaClass.simpleName)
                }
            }
        } finally {
            collecting = null
            saves.add(made, store.inboxIds())
        }
        if (out.any { it.error == null }) sendNow()
        return out
    }

    /** While a batch runs: its saves, written to the log once at the end. */
    private var collecting: MutableList<AgentSave>? = null

    /** Runs [save] and remembers the inbox item it made as an [AgentSave]. */
    private fun logged(kind: String, what: String, l: AgentLogin, newUsername: String = "", password: String? = null, save: () -> Unit) {
        val before = store.inboxIds()
        save()
        val now = store.inboxIds()
        val id = (now - before).singleOrNull() ?: return
        val entry = AgentSave(id, System.currentTimeMillis(), kind, what, l.site, l.username, newUsername, l.id,
            password?.let { AgentSave.checkOf(id, it) }.orEmpty())
        collecting?.add(entry) ?: saves.add(listOf(entry), now)
    }
    private fun requireMember() {
        if (!vaults.isMember()) throw AgentException(if (removed) "no longer shared: the owner removed this agent" else "nothing shared yet: run vulti-agent join with a share code")
    }

    override fun close() { try { auto.stop() } catch (_: Exception) {} }

    companion object {
        /** How long the key stays open after each call's approval. */
        const val WINDOW_MS = 5_000L

        /** The most logins one batch call takes. */
        const val MAX_BATCH = 2_000

        /** A new password: [words] 2 to 5 words, or [length] 12 to 64 characters. */
        fun generate(words: Int? = null, length: Int? = null, symbols: Boolean = true): String {
            if (length != null) {
                val n = length.coerceIn(12, 64)
                val letters = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
                val chars = if (symbols) "$letters!#%+-=?@_~" else letters
                val r = SecureRandom()
                while (true) {
                    val p = String(CharArray(n) { chars[r.nextInt(chars.length)] })
                    if (p.any { it.isUpperCase() } && p.any { it.isLowerCase() } && p.any { it.isDigit() } &&
                        (!symbols || p.any { !it.isLetterOrDigit() })) return p
                }
            }
            return uniffi.vulti_ffi.generatePassword(PasswordStyle((words ?: 4).coerceIn(2, 5).toUByte(), true, symbols))
        }
    }
}
