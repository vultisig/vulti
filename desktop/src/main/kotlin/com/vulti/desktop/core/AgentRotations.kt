// The agent's password rotation (docs/SPEC.md 6.22) on Windows and Linux, as
// apple/Shared/Core/AgentRotation.swift on the Mac: an AI agent with a
// browser, through `vulti-relay mcp` (an MCP server the app answers),
// changes passwords on sites while the vault is unlocked, and Vulti keeps
// the new ones.
//
// What the agent never gets: a password. It sees which logins it may change
// (site, username, what is wrong with them) and asks for a fill; the
// passwords go from the app to the Vulti extension, which puts them into
// the page only when the page's host is the login's site.
//
// Flow, for each login:
//   start   the app makes a new password and seals it as a proposal (a
//           locked save: `VaultSession.propose`). It is a pending save from
//           then on, kept in the log and synced to the other devices, so a
//           password the site took is never lost, whatever happens to the
//           agent.
//   arm     the next sign-in or change-password form on the login's site
//           (within two minutes, once) gets filled by the extension.
//   commit  the pending save resolves as Update: the login's password
//           becomes the new one, the old goes into its password history.
//   abort   it resolves as Reject.
// A rotation left open stays a pending save; the user settles it in the app.
//
// Everything needs a grant: the user, in the app, while it is unlocked,
// picked which logins the agent may change and for how long. A grant ends
// at its time, at lock, or when either side ends it.
package com.vulti.desktop.core

import com.vulti.engine.JsonObject
import com.vulti.engine.VaultSession
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.SaveResolution
import uniffi.vulti_ffi.SecondFactor
import java.security.SecureRandom

/** The longest line an agent may add to a login's notes. */
const val AGENT_NOTE_LINE_MAX = 500

/** The longest secret or note an agent may add. */
const val AGENT_NOTE_MAX = 20_000

/** What an agent's secret becomes: a secret key of one of its types (SPEC.md 6.16), or a secure note. */
val SECRET_TYPES: List<String> by lazy {
    com.vulti.engine.Items.kind("secret")?.types.orEmpty() + "Secure note"
}

/** A login as the agent sees it: no password. */
data class AgentLogin(
    val id: String,
    val site: String,
    val username: String,
    /** Days since the password last changed. */
    val ageDays: Int,
    val weak: Boolean,
    val reused: Boolean,
    val old: Boolean,
    val changeUrl: String?,
    /** Its 2FA when not a code Vulti holds (SPEC.md 6.28). */
    val secondFactor: SecondFactor? = null,
    /** Its label (SPEC.md 6.29), "" when not labelled. */
    val label: String = "",
    /** Its notes, for the agent to read before it adds to them. */
    val notes: String = "",
) {
    val json: JsonObject get() = buildMap {
        put("login_id", id); put("site", site); put("username", username); put("password_age_days", ageDays)
        put("weak", weak); put("reused", reused); put("old", old)
        changeUrl?.let { put("start_url", it) }
        secondFactor?.let { put("second_factor", it.method); put("second_factor_detail", it.detail) }
        put("label", label)
        put("notes", notes)
    }

    val problems: Int get() = (if (weak) 1 else 0) + (if (reused) 1 else 0) + (if (old) 1 else 0)

    companion object {
        /** Worst first: most problems, then weak before reused before old, then the oldest password. */
        val weakestFirst: Comparator<AgentLogin> = compareBy<AgentLogin>(
            { -it.problems }, { if (it.weak) 0 else 1 }, { if (it.reused) 0 else 1 }, { if (it.old) 0 else 1 }, { -it.ageDays },
        ).thenBy { it.site }.thenBy { it.username }.thenBy { it.id }
    }
}

/** What the app shows the user when the agent asks for access. */
data class AgentAsk(val reason: String, val logins: List<AgentLogin>, val suggested: Set<String>)

/** The user's answer: these logins, for this long. */
data class AgentChoice(val ids: Set<String>, val minutes: Int)

class AgentFailure(message: String) : Exception(message)

/** The password the agent asks for. Words: the app's own style. Characters: for sites that limit length. */
data class AgentPasswordStyle(val kind: Kind = Kind.WORDS, val length: Int? = null, val symbols: Boolean = true) {
    enum class Kind { WORDS, CHARACTERS }

    fun generate(): String = when (kind) {
        Kind.WORDS -> {
            val base = uniffi.vulti_ffi.defaultPasswordStyle()
            uniffi.vulti_ffi.generatePassword(base.copy(words = (length?.coerceIn(3, 10) ?: base.words.toInt()).toUByte(), special = symbols))
        }
        Kind.CHARACTERS -> characters((length ?: 20).coerceIn(12, 64), symbols)
    }

    companion object {
        private const val LOWER = "abcdefghijkmnopqrstuvwxyz"
        private const val UPPER = "ABCDEFGHJKLMNPQRSTUVWXYZ"
        private const val DIGITS = "23456789"
        private const val SPECIAL = "!@#$%^&*-_=+?"
        private val random = SecureRandom()

        /** Random characters, at least one of each kind asked for. */
        /** A password in [style] no longer than [max] (a site's limit): as asked, then with fewer words, then random characters of that length. */
        fun fitted(style: uniffi.vulti_ffi.PasswordStyle, max: Int?): String {
            if (max == null) return uniffi.vulti_ffi.generatePassword(style)
            val limit = max.coerceIn(8, 64)
            var s = style
            while (true) {
                repeat(200) { uniffi.vulti_ffi.generatePassword(s).let { p -> if (p.length <= limit) return p } }
                if (s.words.toInt() <= 2) break
                s = s.copy(words = (s.words.toInt() - 1).toUByte())
            }
            return characters(limit, style.special)
        }

        fun characters(n: Int, symbols: Boolean): String {
            val sets = if (symbols) listOf(LOWER, UPPER, DIGITS, SPECIAL) else listOf(LOWER, UPPER, DIGITS)
            val all = sets.joinToString("")
            while (true) {
                val chars = String(CharArray(n) { all[random.nextInt(all.length)] })
                if (sets.all { set -> chars.any { it in set } }) return chars
            }
        }
    }
}

/** What the extension gets for a page on the login's site. */
data class AgentFill(val rotation: String, val form: String, val username: String, val current: String, val new: String, val code: String?) {
    val json: JsonObject get() = buildMap {
        put("rotation", rotation); put("form", form); put("username", username); put("current", current); put("new", new)
        code?.let { put("code", it) }
    }
}

/** What the extension says it filled (counts of fields, nothing typed). */
data class AgentFillReport(
    val username: Boolean = false, val current: Boolean = false, val new: Int = 0, val code: Boolean = false,
    /** Why nothing was filled, one of [REASONS]; null when something was. */
    val reason: String? = null,
    /** What the page did after the filled form was sent, as the extension saw it. */
    val after: AgentAfterSubmit? = null,
) {
    val json: JsonObject get() = buildMap {
        put("username", username); put("current_password", current); put("new_password_fields", new); put("code", code)
        reason?.let { put("reason", it) }
        after?.let { put("after_submit", it.json) }
    }

    companion object {
        /**
         * no_fields: no sign-in or password box to type in. sign_up_form: the form makes an account. page_moved: the page
         * left the site before the fill. other_site_frame: the form is in a frame from another site. box_refused: the box
         * would not keep the value.
         */
        val REASONS = setOf("no_fields", "sign_up_form", "page_moved", "other_site_frame", "box_refused")
    }
}

/** The page after the filled form was sent: structure only, no text. */
data class AgentAfterSubmit(val leftForm: Boolean = false, val errorShown: Boolean = false, val asksCode: Boolean = false) {
    val json: JsonObject get() = mapOf("left_form" to leftForm, "error_shown" to errorShown, "asks_code" to asksCode)
}

class AgentRotations(
    /** The unlocked vault, or null. */
    private val session: () -> VaultSession?,
    /** Shows the access sheet and blocks until the user answers (null: not allowed). */
    private val approve: (AgentAsk) -> AgentChoice?,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Told when the grant starts or ends (the list's banner). */
    private val changed: (Grant?) -> Unit = {},
) {
    enum class State(val word: String) { STARTED("started"), ARMED("armed"), FILLED("filled"), COMMITTED("committed"), ABORTED("aborted"), DONE("done") }

    data class Rotation(
        val id: String,
        val entryId: String,
        val host: String,
        val username: String,
        val current: String,
        val new: String,
        /** The pending save's record (`PendingSave.record`). */
        val record: String,
        val state: State = State.STARTED,
        val form: String = "change",
        val armedUntil: Long? = null,
        val report: AgentFillReport? = null,
        /** Hosts of pages that asked for a fill while this was armed and were not this login's site. */
        val askedFrom: List<String> = emptyList(),
        val startedAt: Long = 0,
        /** Its new password went into a site's change form: the site may have it now. Kept across later arms. */
        val changeFilled: Boolean = false,
        /** The extension was given its new password for a change form and has not said yet what it filled. */
        val awaitingReport: Boolean = false,
        /** Armed again with no word about such a fill: what became of it is never known. */
        val unreported: Boolean = false,
        /** Aborted after its change form had the new password: the pending save stays in Review (the site may have it). */
        val keptForReview: Boolean = false,
        /** A sign-in check (vulti_check_signin): one login fill with a password Vulti holds, nothing to commit. */
        val check: Boolean = false,
    ) {
        val open: Boolean get() = state == State.STARTED || state == State.ARMED || state == State.FILLED
        /** Holds the login: no other change to it while open. */
        val holds: Boolean get() = open && !check
        /** Its new password is, or may be, in a site's change form: the site may have it, so it is never dropped, only settled. */
        val siteMayHave: Boolean get() = changeFilled || awaitingReport || unreported

        val json: JsonObject get() = buildMap {
            put("rotation_id", id); put("login_id", entryId); put("site", host); put("username", username)
            put("state", state.word); put("form", form)
            report?.let { put("filled", it.json) }
            if (check) put("kind", "sign-in check")
            if (state == State.ABORTED && !check) put("new_password", if (keptForReview) "kept in Review for the user" else "dropped")
            if (askedFrom.isNotEmpty()) put("other_sites_asked", askedFrom)
            if (keptForReview) put("kept_for_review", "The site's change form had this new password, so the site may have it: Vulti keeps it in Review for the user to settle (Discard, or The site took it). Tell the user which login.")
            uniffi.vulti_ffi.changePasswordUrl(host)?.let { put("start_url", it) }
        }
    }

    /** [session]: the unlock it was given in; a lock (or another vault) ends it. */
    /**
     * [vault]: the vault it was given for (its name on this computer): another
     * vault unlocked ends it. [session]: the unlock it is working in; a lock
     * pauses it, and the next unlock of the same vault takes it on.
     */
    /** [of]: the vault's public bytes. A device can hold two vaults, and they may share a name: the grant is for this one only. */
    class Grant(val ids: Set<String>, val until: Long, val vault: String, val session: VaultSession, val of: ByteArray = session.vaultBytes)

    companion object {
        const val ARM_MS = 120_000L
        /** An open rotation with no change form filled for this long is dropped. */
        const val ABANDON_MS = 15 * 60_000L
        const val MAX_MINUTES = 10080
        const val LOCKED = "Vulti is locked. The user needs to unlock it (with a second device) first."
        private val random = SecureRandom()

        /** Logins with a site and a password: not files, items, notes, codes alone or passkeys. */
        fun logins(entries: List<Entry>, nowMs: Long): List<AgentLogin> {
            val live = entries.filter { !it.deleted && it.retiredAt == 0uL && it.file == null && it.item == null && it.passkey == null &&
                it.host.isNotEmpty() && it.password.isNotEmpty() }
            val t = (nowMs / 1000).toULong()
            val health = uniffi.vulti_ffi.passwordHealth(live, t, emptyMap()).logins.associateBy { it.id }
            return live.map { e ->
                val h = health[e.id]
                AgentLogin(e.id, e.host, e.username, ((if (t > e.updatedAt) t - e.updatedAt else 0uL) / 86_400uL).toInt(),
                    weak = h?.weak != null, reused = (h?.reused ?: 0u) > 1u, old = h?.old ?: false,
                    changeUrl = e.loginUrl ?: uniffi.vulti_ffi.changePasswordUrl(e.host), secondFactor = e.secondFactor,
                    label = e.label, notes = e.notes)
            }.sortedWith(compareBy<AgentLogin> { it.site }.thenBy { it.username }.thenBy { it.id })
        }

        private fun hex(n: Int) = ByteArray(n).also(random::nextBytes).joinToString("") { "%02x".format(it) }

        private fun normalize(host: String): String? = try { uniffi.vulti_ffi.normalizeHost(host) } catch (e: Exception) { null }
    }

    private val lock = Any()
    @Volatile var grant: Grant? = null; private set
    private val rotations = LinkedHashMap<String, Rotation>()
    /** Entries this grant's agent made: it may retire them (a mistake). */
    private val made = mutableSetOf<String>()

    // ------------------------------------------------------------------ grant

    /**
     * Asks the user, in the app, which logins the agent may change. The answer
     * replaces the grant before it: a rotation of a login it leaves out ends,
     * as at [end].
     */
    fun requestAccess(reason: String): Pair<List<AgentLogin>, Long> {
        val s = session() ?: throw AgentFailure(LOCKED)
        val all = logins(s.contents.entries, clock())
        if (all.isEmpty()) throw AgentFailure("This vault has no logins with a password.")
        val suggested = all.filter { it.weak || it.reused || it.old }.map { it.id }.toSet()
        val choice = approve(AgentAsk(reason.take(500), all, suggested))
        if (choice == null || choice.ids.isEmpty()) throw AgentFailure("The user did not allow it.")
        // The vault may have locked while the user looked.
        if (session() !== s) throw AgentFailure(LOCKED)
        val minutes = choice.minutes.coerceIn(1, MAX_MINUTES)
        val g = Grant(choice.ids.intersect(all.map { it.id }.toSet()), clock() + minutes * 60_000L, s.slot.name, s)
        val out = synchronized(lock) {
            grant = g
            made.clear()
            rotations.values.filter { it.entryId !in g.ids }.onEach { rotations.remove(it.id) }
        }
        dropNew(s, out)
        changed(g)
        return all.filter { it.id in g.ids } to g.until
    }

    /** Ends the grant. Open rotations stay pending saves. */
    fun end() {
        session()?.let { dropUnfilled(it) }
        val had = synchronized(lock) {
            val had = grant != null || rotations.isNotEmpty()
            grant = null
            rotations.clear()
            made.clear()
            had
        }
        if (had) changed(null)
    }

    /** The session, while the grant holds. */
    private fun granted(): Pair<VaultSession, Grant> {
        var g = grant ?: throw AgentFailure("No access yet: call vulti_request_access first.")
        if (clock() >= g.until) { end(); throw AgentFailure("Access ended: its time ran out. Ask again.") }
        // Locked: the grant waits for the next unlock.
        val s = session() ?: throw AgentFailure(LOCKED)
        if (s !== g.session) {
            if (s.slot.name != g.vault || !s.vaultBytes.contentEquals(g.of)) { end(); throw AgentFailure("Access ended: another vault is open. Ask again.") }
            // Unlocked again: rotations begun before the lock end; those that
            // filled a change form stay pending saves for the user.
            dropUnfilled(s)
            synchronized(lock) {
                val now = grant ?: throw AgentFailure("No access yet: call vulti_request_access first.")
                g = Grant(now.ids, now.until, now.vault, s, now.of)
                grant = g
                rotations.clear()
            }
        }
        // A rotation left with no change form filled (its agent stopped): its new password goes.
        dropUnfilled(s, clock() - ABANDON_MS)
        return s to g
    }

    /** Discards the new password of each open rotation (begun before [startedBefore]) that never went into a change form. */
    private fun dropUnfilled(s: VaultSession, startedBefore: Long = Long.MAX_VALUE) {
        // Ended before their passwords go: none can be given to a page in between.
        val gone = synchronized(lock) {
            rotations.values.filter { it.open && !it.siteMayHave && it.startedAt < startedBefore }
                .onEach { rotations[it.id] = it.copy(state = State.ABORTED, armedUntil = null) }
        }
        dropNew(s, gone)
    }

    /** Discards the new passwords of [from] that never went into a change form; one that did stays a pending save. */
    private fun dropNew(s: VaultSession, from: List<Rotation>) {
        for (r in from) if (r.holds && !r.siteMayHave)
            s.contents.pending.firstOrNull { it.record == r.record }?.let { runCatching { s.resolve(it, SaveResolution.Reject) } }
    }


    /**
     * An allowed login's site, for a site that moved (SPEC.md 6.22): the
     * address as the Edit form takes it, its host the new site and a page
     * with a path its login page. Returns the old and new site.
     */
    fun setSite(loginId: String, url: String): JsonObject {
        val (s, e) = editable(loginId)
        val host = com.vulti.engine.siteToHost(url)?.let { com.vulti.engine.withoutWww(it) }
            ?.takeIf { !it.contains(' ') && (it.contains('.') || it == "localhost") }
            ?: throw AgentFailure("url is not a site: give an address like https://login.example.com/ or example.com.")
        val page = try { uniffi.vulti_ffi.normalizeLoginUrl(url, host) } catch (x: Exception) { null }
        val old = e.loginUrl ?: "https://${e.host}/"
        if (host != e.host || page != e.loginUrl) {
            s.edit(e, host, e.username, e.password, e.notes, e.quick, e.totp, loginUrl = page, altHosts = e.altHosts - host)
        }
        return mapOf("login_id" to loginId, "old" to old, "new" to (page ?: "https://$host/"))
    }

    /** An allowed login's username: a truncated, mistyped or placeholder one fixed. Returns the old and new. */
    fun setUsername(loginId: String, username: String): JsonObject {
        val (s, e) = editable(loginId)
        val u = username.trim()
        if (u.length > 500 || '\n' in u) throw AgentFailure("A username is one line, 500 characters at most.")
        if (u != e.username) s.edit(e, e.host, u, e.password, e.notes, e.quick, e.totp)
        return mapOf("login_id" to loginId, "old" to e.username, "new" to u)
    }

    /** A live login the grant allows, with no rotation open (it would save the old site and username back). */
    private fun editable(loginId: String): Pair<VaultSession, Entry> {
        val (s, e) = allowed(loginId)
        if (e.item != null || e.file != null) throw AgentFailure("No such login.")
        if (synchronized(lock) { rotations.values.any { it.entryId == loginId && it.holds } }) throw AgentFailure("A rotation of this login is open: commit or abort it first.")
        return s to e
    }

    private fun allowed(loginId: String): Pair<VaultSession, Entry> {
        val (s, g) = granted()
        if (loginId !in g.ids) throw AgentFailure("That login is not one the user allowed. Access is for the logins of the open vault that the user picked; a login of another vault on this device is not among them.")
        val e = s.contents.entries.firstOrNull { it.id == loginId && !it.deleted } ?: throw AgentFailure("No such login.")
        return s to e
    }

    fun logins(): List<AgentLogin> {
        val (s, g) = granted()
        return logins(s.contents.entries, clock()).filter { it.id in g.ids }
    }

    /** The 2FA a site uses when it is not a code Vulti holds (SPEC.md 6.28); an empty method clears it. */
    fun setSecondFactor(loginId: String, method: String, detail: String): JsonObject {
        val (s, e) = allowed(loginId)
        val f = if (method.isEmpty()) null else {
            if (method !in uniffi.vulti_ffi.secondFactorMethods()) throw AgentFailure("second_factor is one of " + uniffi.vulti_ffi.secondFactorMethods().joinToString(", "))
            SecondFactor(method, detail.trim())
        }
        val saved = s.setSecondFactor(e, f)
        return buildMap {
            put("login_id", loginId)
            saved.secondFactor?.let { put("second_factor", it.method); put("second_factor_detail", it.detail) }
        }
    }

    /** Label an allowed login (SPEC.md 6.29), or "" to clear it. */
    fun setLabel(loginId: String, label: String): JsonObject {
        val (s, e) = allowed(loginId)
        val clean = uniffi.vulti_ffi.cleanLabel(label) ?: throw AgentFailure("label is one of " + uniffi.vulti_ffi.loginLabels().joinToString(", ") +
            ", one of the user's own (24 characters at most), or empty to clear it")
        if (e.label != clean) s.setLabel(e, clean)
        return mapOf("login_id" to loginId, "label" to clean)
    }

    /**
     * A note on an allowed login. [add]: one line under its notes. [replace]:
     * all of the notes, only with [was] the notes as vulti_list_logins gave them.
     */
    fun note(loginId: String, add: String?, replace: String?, was: String?): JsonObject {
        val (s, e) = allowed(loginId)
        if ((add == null) == (replace == null)) throw AgentFailure("Give add (a line to append) or replace, not both.")
        val notes = if (add != null) {
            val line = add.split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
            if (line.isEmpty()) throw AgentFailure("Empty note.")
            if (line.length > AGENT_NOTE_LINE_MAX) throw AgentFailure("A note line is $AGENT_NOTE_LINE_MAX characters at most.")
            uniffi.vulti_ffi.withNoteLine(e.notes, line)
        } else {
            if (was == null || was != e.notes) throw AgentFailure("Read the notes with vulti_list_logins first and pass them, unchanged, as was: replace is only for notes you have read.")
            replace ?: ""
        }
        if (notes != e.notes) s.edit(e, e.host, e.username, e.password, notes, e.quick, e.totp)
        return mapOf("login_id" to loginId, "notes" to notes)
    }

    /** A new secret key (Private key, API key) or Secure note; not part of the grant. */
    fun addSecret(type: String, title: String, text: String): JsonObject {
        val (s, _) = granted()
        val t = title.trim()
        if (t.isEmpty()) throw AgentFailure("It needs a title.")
        if (t.length > 200) throw AgentFailure("A title is 200 characters at most.")
        if (text.isBlank()) throw AgentFailure("Empty note.")
        if (text.length > AGENT_NOTE_MAX) throw AgentFailure("It is $AGENT_NOTE_MAX characters at most.")
        val e = addSecretEntry(s, type, t, text)
        synchronized(lock) { made += e.id }
        return mapOf("entry_id" to e.id, "title" to t, "type" to type)
    }

    /**
     * Moves what an allowed login holds in its notes (or its username) into a
     * new secret key or secure note, all of it or [part], then takes it out of
     * the login's notes, or retires the login. Inside the app: the agent
     * passes no value ([part] is text it already read).
     */
    fun moveSecret(loginId: String, type: String, from: String, part: String?, title: String?, retire: Boolean): JsonObject {
        if (type !in SECRET_TYPES && type != "Code") throw AgentFailure("type is one of: ${(SECRET_TYPES + "Code").joinToString(", ")}.")
        val (s, e) = allowed(loginId)
        if (e.item != null || e.file != null) throw AgentFailure("That is not a login.")
        if (from != "notes" && from != "username") throw AgentFailure("from is notes or username.")
        if (synchronized(lock) { rotations.values.any { it.entryId == loginId && it.holds } }) throw AgentFailure("A rotation of this login is open: commit or abort it first.")
        val field = if (from == "notes") e.notes else e.username
        val moved = if (!part.isNullOrEmpty()) {
            if (part !in field) throw AgentFailure("part is not in the login's $from: pass text exactly as vulti_list_logins gave it.")
            part
        } else field
        if (moved.isBlank()) throw AgentFailure("Nothing to move: the $from is empty.")
        // A 2FA setup key in the notes becomes the login's own code, which Vulti then fills.
        if (type == "Code") {
            if (from != "notes") throw AgentFailure("A code is moved from the notes.")
            if (retire) throw AgentFailure("A code stays with its login: retire is not taken with Code.")
            if (e.totp != null) throw AgentFailure("The login has a code already: nothing was moved.")
            val code = setupKey(moved, e.host, e.username)
                ?: throw AgentFailure("That is not a 2FA setup key (base32, 16 characters or more, or an otpauth:// address): nothing was moved.")
            val login = s.edit(e, e.host, e.username, e.password, notesWithout(e.notes, moved), e.quick, code)
            return mapOf("login_id" to loginId, "type" to type, "moved_characters" to moved.length, "notes_left" to login.notes.isNotEmpty())
        }
        val fallback = listOf(e.host, if (from == "notes") e.username else "").filter { it.isNotEmpty() }.joinToString(" · ")
        val name = title?.trim().orEmpty()
        val noteTitle = if (name.isNotEmpty()) name.take(200) else fallback.ifEmpty { "Moved from a login" }
        val made = addSecretEntry(s, type, noteTitle, moved)
        synchronized(lock) { this.made += made.id }
        var login = e
        if (from == "notes") {
            val left = notesWithout(field, moved)
            if (left != e.notes) login = s.edit(e, e.host, e.username, e.password, left, e.quick, e.totp)
        } else if (!retire) {
            // A password saved as the username: it leaves it, empty until the user puts the real one in.
            val left = if (moved == field) "" else field.replace(moved, "").trim()
            if (left != e.username) login = s.edit(e, e.host, left, e.password, e.notes, e.quick, e.totp)
        }
        if (retire && login.retiredAt == 0uL) s.setRetired(login, true)
        return mapOf("entry_id" to made.id, "title" to noteTitle, "type" to type, "moved_characters" to moved.length,
            "notes_left" to (if (from == "notes") login.notes.isNotEmpty() else true), "retired" to (retire || login.retiredAt != 0uL),
            "username_cleared" to (from == "username" && !retire))
    }

    private fun notesWithout(notes: String, moved: String): String {
        var left = if (moved == notes) "" else notes.replace(moved, "")
        while ("\n\n\n" in left) left = left.replace("\n\n\n", "\n\n")
        return left.trim()
    }

    /** A 2FA setup key: an otpauth:// address, or base32 of 16 characters or more. Null for anything else. */
    private fun setupKey(text: String, issuer: String, account: String): uniffi.vulti_ffi.Totp? {
        val t = text.trim()
        if (t.lowercase().startsWith("otpauth://")) return runCatching { uniffi.vulti_ffi.parseOtpauth(t) }.getOrNull()
        val key = t.uppercase().filter { it != ' ' && it != '-' }.trimEnd('=')
        if (key.length < 16 || !key.all { it in 'A'..'Z' || it in '2'..'7' }) return null
        return runCatching { uniffi.vulti_ffi.totpFromSecret(key, issuer, account) }.getOrNull()
    }

    /**
     * A login that is not a web account (a wallet's or a network's password)
     * as a secret key or secure note (SPEC.md 6.22): its password, username,
     * site and notes go into the new entry, and the login is retired.
     */
    fun convert(loginId: String, type: String, title: String?): JsonObject {
        if (type !in SECRET_TYPES) throw AgentFailure("type is one of: ${SECRET_TYPES.joinToString(", ")}.")
        val (s, e) = editable(loginId)
        if (e.password.isEmpty()) throw AgentFailure("The login has no password to convert.")
        val name = title?.trim().orEmpty()
        val fallback = e.label.ifEmpty { listOf(e.host, e.username).filter { it.isNotEmpty() }.joinToString(" · ") }
        val entryTitle = if (name.isNotEmpty()) name.take(200) else fallback.ifEmpty { "Converted login" }
        val about = listOfNotNull(e.username.takeIf { it.isNotEmpty() }?.let { "Username: $it" }, e.host.takeIf { it.isNotEmpty() }?.let { "Site: $it" })
            .joinToString("\n")
        val rest = listOf(about, e.notes).filter { it.isNotEmpty() }.joinToString("\n\n")
        val made = if (type == "Secure note") s.addItem("note", entryTitle, emptyMap(), listOf("Password: ${e.password}", rest).filter { it.isNotEmpty() }.joinToString("\n\n"))
            else s.addItem("secret", entryTitle, mapOf("type" to type, "secret" to e.password), rest)
        synchronized(lock) { this.made += made.id }
        s.setRetired(e, true)
        return mapOf("entry_id" to made.id, "title" to entryTitle, "type" to type, "login_id" to loginId, "retired" to true)
    }

    private fun addSecretEntry(s: VaultSession, type: String, title: String, text: String): Entry {
        if (type !in SECRET_TYPES) throw AgentFailure("type is one of: ${SECRET_TYPES.joinToString(", ")}.")
        return if (type == "Secure note") s.addItem("note", title, emptyMap(), text)
        else s.addItem("secret", title, mapOf("type" to type, "secret" to text), "")
    }

    /** Retire an allowed login that is no longer used (SPEC.md 6.28). */
    fun retire(loginId: String): JsonObject {
        val (s, e) = allowed(loginId)
        if (e.retiredAt != 0uL) return mapOf("login_id" to loginId, "retired" to true)
        if (synchronized(lock) { rotations.values.any { it.entryId == loginId && it.holds } }) throw AgentFailure("A rotation of this login is open: commit or abort it first.")
        s.setRetired(e, true)
        return mapOf("login_id" to loginId, "retired" to true)
    }

    // --------------------------------------------------------------- rotation

    /**
     * [index]: which password the site still has, 0 the login's, 1 the one before it (as when a new one was kept in
     * Vulti but never reached the site), up to 4. The fills use that one as the current password.
     */
    fun start(loginId: String, style: AgentPasswordStyle, index: Int = 0): Rotation {
        if (index !in 0..4) throw AgentFailure("password_index is 0 to 4.")
        val (s, entry) = allowed(loginId)
        if (entry.host.isEmpty() || entry.password.isEmpty()) throw AgentFailure("No such login.")
        val current = (listOf(entry.password) + entry.passwordHistory.map { it.password }).getOrNull(index)
        if (current.isNullOrEmpty()) throw AgentFailure("This login has no password at that index in its history.")
        val earlier = synchronized(lock) {
            rotations.values.filter { it.entryId == loginId && it.open && it.check }.forEach { rotations[it.id] = it.copy(state = State.ABORTED, armedUntil = null) }
            rotations.values.filter { it.entryId == loginId && it.holds }.onEach { r ->
                // A form was filled, now or before a later arm: the site may have the new password already.
                if (r.state == State.FILLED || r.siteMayHave) throw AgentFailure("Rotation ${r.id} for this login has filled a form: commit or abort it first.")
                // Not armed while it is dropped: no page gets its password now.
                rotations[r.id] = r.copy(state = State.STARTED, armedUntil = null)
            }
        }
        for (r in earlier) settle(r.id, commit = false, s)
        val password = style.generate()
        val t = (clock() / 1000).toULong()
        // A locked Add for the same site and username: its Update changes only the password.
        // Flagged on every device: the site has not taken it yet.
        val proposal = Entry(com.vulti.engine.newEntryId(), entry.host, entry.username, password, "", entry.quick, t, t, false, agentChange = true)
        val contents = s.propose(proposal)
        val pending = contents.pending.firstOrNull { it.password == password && entry.id in it.matches }
            ?: throw AgentFailure("Vulti could not hold the new password; nothing was changed.")
        val r = Rotation(hex(8), entry.id, entry.host, entry.username, current, password, pending.record, startedAt = clock())
        synchronized(lock) { rotations[r.id] = r }
        // Review learns the save is held (no Update for it).
        changed(grant)
        return r
    }

    // ---------------------------------------------- sign-in checks and pending saves

    /**
     * One sign-in fill on the login's site in the next two minutes, with a password Vulti holds: [index] 0 the
     * login's, 1 the one before it, up to 4; or [pending], the newest pending save's for it. No new password,
     * nothing to commit: it tells which one the site takes.
     */
    fun checkSignin(loginId: String, index: Int, pending: Boolean): Rotation {
        if (index !in 0..4) throw AgentFailure("password_index is 0 to 4.")
        val (s, entry) = allowed(loginId)
        if (entry.host.isEmpty() || entry.item != null || entry.file != null) throw AgentFailure("No such login.")
        if (synchronized(lock) { rotations.values.any { it.entryId == loginId && it.holds } }) throw AgentFailure("A rotation of this login is open: use its own vulti_arm_fill.")
        val password = if (pending) {
            s.contents.pending.filter { loginId in it.matches && !it.retire && it.password.isNotEmpty() }.maxByOrNull { it.savedAt }?.password
                ?: throw AgentFailure("This login has no pending new password.")
        } else {
            (listOf(entry.password) + entry.passwordHistory.map { it.password }).getOrNull(index)?.takeIf { it.isNotEmpty() }
                ?: throw AgentFailure("This login has no password at that index in its history.")
        }
        val r = Rotation(hex(8), entry.id, entry.host, entry.username, password, "", "", state = State.ARMED, form = "login",
            armedUntil = clock() + ARM_MS, startedAt = clock(), check = true)
        synchronized(lock) {
            rotations.values.filter { it.entryId == loginId && it.open && it.check }.forEach { rotations[it.id] = it.copy(state = State.ABORTED, armedUntil = null) }
            rotations[r.id] = r
        }
        return r
    }

    /** The pending saves for logins the user allowed (no passwords). */
    fun pendingList(): List<JsonObject> {
        val (s, g) = granted()
        val rots = synchronized(lock) { rotations.values.toList() }
        return s.contents.pending.mapNotNull { p ->
            val login = p.matches.firstOrNull { it in g.ids } ?: return@mapNotNull null
            val rot = rots.firstOrNull { it.record == p.record }
            val source = when {
                rot != null -> "rotation ${rot.id} (${rot.state.word})"
                p.agentChange -> "an agent's rotation (ended)"
                p.retire -> "a retire"
                p.editOf != null -> "an edit"
                else -> "a sign-in or sign-up in the browser"
            }
            mapOf("pending_id" to p.record, "login_id" to login, "site" to p.host, "username" to p.username,
                "agent_change" to p.agentChange, "source" to source, "saved_at" to p.savedAt.toLong(),
                "kind" to (if (p.retire) "retire" else if (p.editOf != null) "edit" else "password"))
        }
    }

    /**
     * Keeps or discards a pending save for a login the user allowed. An agent's new password is kept only with
     * [siteTookIt] (the site showed it took it); an open rotation's is settled by commit or abort.
     */
    fun settlePending(pendingId: String, keep: Boolean, siteTookIt: Boolean): JsonObject {
        val (s, g) = granted()
        val p = s.contents.pending.firstOrNull { it.record == pendingId } ?: throw AgentFailure("No such pending save.")
        val login = p.matches.firstOrNull { it in g.ids } ?: throw AgentFailure("That pending save is not for a login the user allowed.")
        synchronized(lock) { rotations.values.firstOrNull { it.record == pendingId && it.open } }?.let {
            throw AgentFailure("That is rotation ${it.id}'s new password: commit or abort the rotation.")
        }
        if (keep && p.agentChange && !siteTookIt) throw AgentFailure("An agent's new password: keep it only once the site showed it took it (site_took_it: true); otherwise discard it.")
        s.resolve(p, if (keep) SaveResolution.Update(login) else SaveResolution.Reject)
        return mapOf("pending_id" to pendingId, "login_id" to login, "settled" to (if (keep) "kept" else "discarded"))
    }

    /** Retires an entry this grant's agent made (a secret key or note made by mistake). Nothing is deleted. */
    fun retireMade(entryId: String): JsonObject {
        val (s, _) = granted()
        if (synchronized(lock) { entryId !in made }) throw AgentFailure("Only an entry you made in this access (vulti_move_secret, vulti_convert) can be retired this way.")
        val e = s.contents.entries.firstOrNull { it.id == entryId && !it.deleted } ?: throw AgentFailure("No such entry.")
        if (e.retiredAt == 0uL) s.setRetired(e, true)
        return mapOf("entry_id" to entryId, "retired" to true)
    }

    private fun rotation(id: String): Rotation = synchronized(lock) { rotations[id] } ?: throw AgentFailure("No such rotation.")

    /** The next form on the login's site gets filled, once, within two minutes. */
    fun arm(id: String, form: String): Rotation {
        granted()
        synchronized(lock) {
            val r = rotation(id)
            if (!r.open) throw AgentFailure("That rotation is ${r.state.word}.")
            if (r.check) throw AgentFailure("That is a sign-in check: call vulti_check_signin again.")
            if (form != "login" && form != "change") throw AgentFailure("form is \"login\" or \"change\".")
            val armed = r.copy(form = form, state = State.ARMED, armedUntil = clock() + ARM_MS, report = null, askedFrom = emptyList(),
                awaitingReport = false, unreported = r.unreported || r.awaitingReport)
            rotations[id] = armed
            return armed
        }
    }

    /**
     * From the extension: a page on [host] has a password form. The armed
     * rotation for that site, if any; it is disarmed by this. The login's
     * alternate sites count as its site (SPEC.md 6.32: a vendor's sign-in
     * or account pages on another domain): the user's list, read now, which
     * no agent tool can change.
     */
    fun fill(host: String): AgentFill? {
        val (s, _) = try { granted() } catch (e: AgentFailure) { return null }
        val site = normalize(host) ?: return null
        val now = clock()
        val entries = s.contents.entries
        fun onSite(r: Rotation) = normalize(r.host) == site ||
            entries.firstOrNull { it.id == r.entryId && !it.deleted }?.altHosts.orEmpty().any { normalize(it) == site }
        val r = synchronized(lock) {
            val r = rotations.values.firstOrNull { it.state == State.ARMED && (it.armedUntil ?: 0) > now && onSite(it) }
            if (r == null) {
                // Armed, and a page of another site asked: told in the status (the sign-in is kept on a site not on the login's list).
                rotations.values.filter { it.state == State.ARMED && (it.armedUntil ?: 0) > now && host !in it.askedFrom && it.askedFrom.size < 3 }
                    .forEach { rotations[it.id] = it.copy(askedFrom = it.askedFrom + host) }
                return null
            }
            // The arm stays until the extension says a password went in
            // ([filled]): a step with no usable password field yet does not spend it.
            r.copy(state = State.FILLED, awaitingReport = r.form == "change" && !r.check).also { rotations[it.id] = it }
        }
        val code = if (r.form == "login") s.contents.entries.firstOrNull { it.id == r.entryId }?.totp?.let {
            try { uniffi.vulti_ffi.totpCode(it, (now / 1000).toULong()).code } catch (e: Exception) { null }
        } else null
        return AgentFill(r.id, r.form, r.username, r.current, r.new, code)
    }

    /** From the extension: what it filled. */
    fun filled(id: String, report: AgentFillReport) = synchronized(lock) {
        val r0 = rotations[id] ?: return
        // A sign-in check is done once a password went in; what the page did after it was sent comes later, and is kept.
        if (r0.check && r0.state == State.DONE && report.after != null) { rotations[id] = r0.copy(report = report); return }
        if (!r0.open) return
        // A new password went into a box (a change form, or a reset page's new-password boxes),
        // whenever the report comes: the site may have it.
        val r = if (report.new > 0 && !r0.check) r0.copy(changeFilled = true) else r0
        if (r.state != State.FILLED) { rotations[id] = r; return }
        // (What the page did after a fill is a later word on one already reported.)
        val awaiting = r.awaitingReport && report.after != null
        if (r.check && report.current) { rotations[id] = r.copy(report = report, state = State.DONE, armedUntil = null); return }
        // No password went in: armed again for the rest of its two minutes, for the sign-in's next step.
        val again = !report.current && report.new == 0 && (r.armedUntil ?: 0) > clock()
        val changed = r.changeFilled
        rotations[id] = if (again) r.copy(report = report, state = State.ARMED, changeFilled = changed, awaitingReport = awaiting)
            else r.copy(report = report, armedUntil = null, changeFilled = changed, awaitingReport = awaiting)
    }

    fun status(id: String): Rotation {
        granted()
        synchronized(lock) {
            val r = rotation(id)
            if (r.state == State.ARMED && (r.armedUntil ?: 0) <= clock()) {
                val back = r.copy(state = State.STARTED, armedUntil = null)
                rotations[id] = back
                return back
            }
            return r
        }
    }

    fun commit(id: String): Rotation {
        val (s, _) = granted()
        val r = rotation(id)
        if (!r.open) throw AgentFailure("That rotation is ${r.state.word}.")
        if (r.check) throw AgentFailure("A sign-in check has nothing to commit.")
        // Kept only once the site's change form had it, unless the user kept it already.
        val kept = s.contents.entries.firstOrNull { it.id == r.entryId }?.password == r.new
        if (!r.changeFilled && !kept) throw AgentFailure("The site's change form was never filled with this new password, so the site still has the old one. Arm a \"change\" fill and fill the change form first, or abort.")
        settle(id, commit = true, s)
        return rotation(id)
    }

    fun abort(id: String): Rotation {
        val (s, _) = granted()
        val r = synchronized(lock) {
            val r = rotation(id)
            if (!r.open) throw AgentFailure("That rotation is ${r.state.word}.")
            // Not armed from here on: no page gets a password that is about to be dropped.
            if (r.check || !r.siteMayHave) rotations[id] = r.copy(state = if (r.check) State.ABORTED else State.STARTED, armedUntil = null)
            r
        }
        if (r.check) return rotation(id)
        // A change form had it, or may have: the site may have it, so it is not dropped.
        if (r.siteMayHave && s.contents.pending.any { it.record == r.record }) {
            val kept = r.copy(state = State.ABORTED, armedUntil = null, keptForReview = true)
            synchronized(lock) { rotations[id] = kept }
            return kept
        }
        settle(id, commit = false, s)
        return rotation(id)
    }

    /**
     * Resolves the rotation's pending save. Already settled (by the user, or
     * on another device): commit holds if the login now has the new
     * password, abort if it does not.
     */
    private fun settle(id: String, commit: Boolean, s: VaultSession) {
        val r = synchronized(lock) { rotations[id] } ?: return
        val p = s.contents.pending.firstOrNull { it.record == r.record }
        if (p != null) {
            s.resolve(p, if (commit) SaveResolution.Update(r.entryId) else SaveResolution.Reject)
        } else {
            val now = s.contents.entries.firstOrNull { it.id == r.entryId }?.password
            if (commit && now != r.new) throw AgentFailure("The new password was already settled in Vulti, and not kept. Nothing changed.")
            if (!commit && now == r.new) {
                // The user kept it in Review: ended, and said plainly.
                synchronized(lock) { rotations[id] = r.copy(state = State.ABORTED, armedUntil = null) }
                throw AgentFailure("Not aborted cleanly: the user kept this new password in Vulti before you finished, so Vulti now holds it while the site may still have the old one. Tell the user which login, so they can sign in with the old password and set this one, or put the old one back in Vulti.")
            }
        }
        synchronized(lock) { rotations[id] = r.copy(state = if (commit) State.COMMITTED else State.ABORTED, armedUntil = null) }
    }
}
