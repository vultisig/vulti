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

/** A login as the agent gets it: never a 2FA secret. */
data class AgentLogin(val site: String, val username: String, val password: String, val notes: String = "")

/** The longest line an agent may add to a login's notes. */
const val NOTE_LINE_MAX = 500

class AgentException(message: String) : Exception(message)

class RemoteAgent(
    /** Everything it keeps: keys, package, quick store, unsynced saves (0700). */
    val dir: Path,
    /** The name the owner sees ("Share with <name>?", Sharing). */
    val name: String,
    private val net: AgentNet = AgentNet(),
) : AutoCloseable {
    init { Fs.ensureDir(dir) }

    private val secrets = FileSecretStore(dir.resolve("secrets"))
    private val identity = loadKeyPair(secrets, "identity.key").let { (k, pub) -> SoftIdentityKey(pub, k, PqSeedBlob.loadOrCreate(secrets, "identity-pq.key")) }
    /** No hardware and no user on a server: a software key, opened for each call. */
    private val key = loadKeyPair(secrets, "device.key").let { (k, pub) -> SoftwareDeviceKey(k, pub) }
    val store = DesktopStore(dir.resolve("store"))
    val vaults = Vaults(store, key).also { it.ensureSlots() }
    private val quick = QuickTier(vaults, key, WINDOW_MS, publicKey = { key.publicKey })
    private val lock = Any()

    @Volatile var lastUpdateMs = 0L; private set
    @Volatile var removed = false; private set

    private val auto: AutoSync by lazy {
        AutoSync(identity, vaults, net.syncAdvertiser, net.syncBrowser, name, object : AutoSyncListener {
            override fun onMemberUpdated(atMs: Long) { lastUpdateMs = atMs }
            override fun onNoLongerShared() { removed = true }
        }, net.engine, deviceKey = { key.publicKey })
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
        engine.joinShare(code.trim())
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

    /** The shared logins for [site] ("github" or "github.com"). */
    fun get(site: String): List<AgentLogin> = synchronized(lock) {
        requireMember()
        approve()
        find(site)
    }

    /** A new login in the shared list, for the owner to take in. */
    fun add(site: String, username: String, password: String, secondFactor: SecondFactor? = null): AgentLogin = synchronized(lock) {
        requireMember()
        val host = siteToHost(site) ?: throw AgentException("not a site: $site")
        if (password.isEmpty()) throw AgentException("empty password")
        approve()
        if (find(host).any { it.username == username }) throw AgentException("$username on $host is already shared: use vulti_edit")
        approve()
        quick.saveLocked(host, username, password, toShared = true, secondFactor = secondFactor)
        sendNow()
        AgentLogin(host, username, password)
    }

    /** A new password (or username) for a shared login; the owner keeps it or not. */
    fun edit(site: String, username: String, password: String, newUsername: String? = null,
             secondFactor: SecondFactor? = null): AgentLogin = synchronized(lock) {
        requireMember()
        if (password.isEmpty()) throw AgentException("empty password")
        approve()
        val found = find(site).firstOrNull { it.username == username }
            ?: throw AgentException("no shared login for $username on $site: vulti_get lists them, vulti_add adds one")
        val user = newUsername?.takeIf { it.isNotBlank() } ?: username
        // Only what it changes (SPEC.md 6.20): the owner's Vulti keeps the rest of the login.
        val changes = listOfNotNull("password".takeIf { password != found.password }, "username".takeIf { user != username },
            "second_factor".takeIf { secondFactor != null })
        if (changes.isEmpty()) throw AgentException("nothing to change: that is the password Vulti has")
        approve()
        quick.saveLocked(found.site, user, password, notes = found.notes, editOf = username, toShared = true, secondFactor = secondFactor,
            keepsPassword = password == found.password, changes = changes)
        sendNow()
        AgentLogin(found.site, user, password)
    }

    /**
     * Ask the owner to retire a shared login (one no longer used, an account
     * closed): it waits under the owner's pending saves, and Retire there
     * puts it aside on every device (SPEC.md 6.28). Nothing is deleted, and
     * until then Get here still gives it.
     */
    fun retire(site: String, username: String): AgentLogin = synchronized(lock) {
        requireMember()
        approve()
        val found = find(site).firstOrNull { it.username == username }
            ?: throw AgentException("no shared login for $username on $site: vulti_get lists them")
        approve()
        quick.saveLocked(found.site, username, found.password, notes = found.notes, editOf = username, toShared = true, retire = true,
            keepsPassword = true)
        sendNow()
        found
    }

    /**
     * Label a shared login (SPEC.md 6.29) so the owner can sort by it. The
     * owner's device applies it at once: it changes nothing else.
     */
    fun label(site: String, username: String, label: String): AgentLogin = synchronized(lock) {
        requireMember()
        // A built-in's name gives the built-in; anything else is a label of the owner's own words.
        val clean = uniffi.vulti_ffi.cleanLabel(label)?.takeIf { it.isNotEmpty() }
            ?: throw AgentException("label is one of " + uniffi.vulti_ffi.loginLabels().joinToString(", ") + ", or the owner's own (24 characters at most)")
        approve()
        val found = find(site).firstOrNull { it.username == username }
            ?: throw AgentException("no shared login for $username on $site: vulti_get lists them")
        approve()
        quick.saveLocked(found.site, username, found.password, notes = found.notes, editOf = username, toShared = true, label = clean,
            keepsPassword = true, changes = listOf("label"))
        sendNow()
        found
    }

    /**
     * A note on a shared login. [add]: one line added under its notes, as
     * they are on the owner's device when they keep it (newlines become
     * spaces). [replace]: all of the notes, only with [was], the notes as
     * [get] gave them, so nothing unread is lost. The owner keeps it or not.
     */
    fun note(site: String, username: String, add: String?, replace: String?, was: String?): AgentLogin = synchronized(lock) {
        requireMember()
        if ((add == null) == (replace == null)) throw AgentException("give add (a line to append) or replace, not both")
        approve()
        val found = find(site).firstOrNull { it.username == username }
            ?: throw AgentException("no shared login for $username on $site: vulti_get lists them")
        if (add != null) {
            val line = add.replace(Regex("\\s+"), " ").trim()
            if (line.isEmpty()) throw AgentException("empty note")
            if (line.length > NOTE_LINE_MAX) throw AgentException("a note line is $NOTE_LINE_MAX characters at most")
            val notes = uniffi.vulti_ffi.withNoteLine(found.notes, line)
            if (notes == found.notes) throw AgentException("the notes end with that line already")
            approve()
            quick.saveLocked(found.site, username, found.password, notes = notes, editOf = username, toShared = true,
                keepsPassword = true, changes = listOf("note_line"), noteLine = line)
            sendNow()
            return found.copy(notes = notes)
        }
        if (was == null || was != found.notes) {
            throw AgentException("read the notes with vulti_get first and pass them, unchanged, as was: replace is only for notes you have read")
        }
        if (replace == found.notes) throw AgentException("those are the notes already")
        approve()
        quick.saveLocked(found.site, username, found.password, notes = replace!!, editOf = username, toShared = true,
            keepsPassword = true, changes = listOf("notes"))
        sendNow()
        return found.copy(notes = replace)
    }

    private fun find(site: String): List<AgentLogin> {
        val found = quick.find(site)
        quick.settled()
        return found.filter { it.shared && it.file == null }.map { AgentLogin(it.site, it.username, it.password, it.notes) }
    }

    private fun requireMember() {
        if (!vaults.isMember()) throw AgentException(if (removed) "no longer shared: the owner removed this agent" else "nothing shared yet: run vulti-agent join with a share code")
    }

    override fun close() { try { auto.stop() } catch (_: Exception) {} }

    companion object {
        /** How long the key stays open after each call's approval. */
        const val WINDOW_MS = 5_000L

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
