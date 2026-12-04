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
data class AgentFillReport(val username: Boolean = false, val current: Boolean = false, val new: Int = 0, val code: Boolean = false) {
    val json: JsonObject get() = mapOf("username" to username, "current_password" to current, "new_password_fields" to new, "code" to code)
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
    enum class State(val word: String) { STARTED("started"), ARMED("armed"), FILLED("filled"), COMMITTED("committed"), ABORTED("aborted") }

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
    ) {
        val open: Boolean get() = state == State.STARTED || state == State.ARMED || state == State.FILLED

        val json: JsonObject get() = buildMap {
            put("rotation_id", id); put("login_id", entryId); put("site", host); put("username", username)
            put("state", state.word); put("form", form)
            report?.let { put("filled", it.json) }
            uniffi.vulti_ffi.changePasswordUrl(host)?.let { put("start_url", it) }
        }
    }

    /** [session]: the unlock it was given in; a lock (or another vault) ends it. */
    class Grant(val ids: Set<String>, val until: Long, val session: VaultSession)

    companion object {
        const val ARM_MS = 120_000L
        const val MAX_MINUTES = 120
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

    // ------------------------------------------------------------------ grant

    /** Asks the user, in the app, which logins the agent may change. */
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
        val g = Grant(choice.ids.intersect(all.map { it.id }.toSet()), clock() + minutes * 60_000L, s)
        synchronized(lock) { grant = g }
        changed(g)
        return all.filter { it.id in g.ids } to g.until
    }

    /** Ends the grant. Open rotations stay pending saves. */
    fun end() {
        val had = synchronized(lock) {
            val had = grant != null || rotations.isNotEmpty()
            grant = null
            rotations.clear()
            had
        }
        if (had) changed(null)
    }

    /** The session, while the grant holds. */
    private fun granted(): Pair<VaultSession, Grant> {
        val g = grant ?: throw AgentFailure("No access yet: call vulti_request_access first.")
        if (clock() >= g.until) { end(); throw AgentFailure("Access ended: its time ran out. Ask again.") }
        val s = session()
        if (s == null || s !== g.session) { end(); throw AgentFailure(LOCKED) }
        return s to g
    }

    private fun allowed(loginId: String): Pair<VaultSession, Entry> {
        val (s, g) = granted()
        if (loginId !in g.ids) throw AgentFailure("That login is not one the user allowed.")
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

    /** Retire an allowed login that is no longer used (SPEC.md 6.28). */
    fun retire(loginId: String): JsonObject {
        val (s, e) = allowed(loginId)
        if (e.retiredAt != 0uL) return mapOf("login_id" to loginId, "retired" to true)
        if (synchronized(lock) { rotations.values.any { it.entryId == loginId && it.open } }) throw AgentFailure("A rotation of this login is open: commit or abort it first.")
        s.setRetired(e, true)
        return mapOf("login_id" to loginId, "retired" to true)
    }

    // --------------------------------------------------------------- rotation

    fun start(loginId: String, style: AgentPasswordStyle): Rotation {
        val (s, entry) = allowed(loginId)
        if (entry.host.isEmpty() || entry.password.isEmpty()) throw AgentFailure("No such login.")
        val earlier = synchronized(lock) { rotations.values.filter { it.entryId == loginId && it.open } }
        for (r in earlier) {
            // A form was filled: the site may have the new password already.
            if (r.state == State.FILLED) throw AgentFailure("Rotation ${r.id} for this login has filled a form: commit or abort it first.")
            settle(r.id, commit = false, s)
        }
        val password = style.generate()
        val t = (clock() / 1000).toULong()
        // A locked Add for the same site and username: its Update changes only the password.
        val proposal = Entry(com.vulti.engine.newEntryId(), entry.host, entry.username, password, "", entry.quick, t, t, false)
        val contents = s.propose(proposal)
        val pending = contents.pending.firstOrNull { it.password == password && entry.id in it.matches }
            ?: throw AgentFailure("Vulti could not hold the new password; nothing was changed.")
        val r = Rotation(hex(8), entry.id, entry.host, entry.username, entry.password, password, pending.record)
        synchronized(lock) { rotations[r.id] = r }
        return r
    }

    private fun rotation(id: String): Rotation = synchronized(lock) { rotations[id] } ?: throw AgentFailure("No such rotation.")

    /** The next form on the login's site gets filled, once, within two minutes. */
    fun arm(id: String, form: String): Rotation {
        granted()
        val r = rotation(id)
        if (!r.open) throw AgentFailure("That rotation is ${r.state.word}.")
        if (form != "login" && form != "change") throw AgentFailure("form is \"login\" or \"change\".")
        val armed = r.copy(form = form, state = State.ARMED, armedUntil = clock() + ARM_MS, report = null)
        synchronized(lock) { rotations[id] = armed }
        return armed
    }

    /** From the extension: a page on [host] has a password form. The armed rotation for that site, if any; it is disarmed by this. */
    fun fill(host: String): AgentFill? {
        val (s, _) = try { granted() } catch (e: AgentFailure) { return null }
        val site = normalize(host) ?: return null
        val now = clock()
        val r = synchronized(lock) {
            val r = rotations.values.firstOrNull { it.state == State.ARMED && (it.armedUntil ?: 0) > now && normalize(it.host) == site } ?: return null
            r.copy(state = State.FILLED, armedUntil = null).also { rotations[it.id] = it }
        }
        val code = if (r.form == "login") s.contents.entries.firstOrNull { it.id == r.entryId }?.totp?.let {
            try { uniffi.vulti_ffi.totpCode(it, (now / 1000).toULong()).code } catch (e: Exception) { null }
        } else null
        return AgentFill(r.id, r.form, r.username, r.current, r.new, code)
    }

    /** From the extension: what it filled. */
    fun filled(id: String, report: AgentFillReport) = synchronized(lock) {
        val r = rotations[id] ?: return
        if (r.state == State.FILLED) rotations[id] = r.copy(report = report)
    }

    fun status(id: String): Rotation {
        granted()
        val r = rotation(id)
        if (r.state == State.ARMED && (r.armedUntil ?: 0) <= clock()) {
            val back = r.copy(state = State.STARTED, armedUntil = null)
            synchronized(lock) { rotations[id] = back }
            return back
        }
        return r
    }

    fun commit(id: String): Rotation {
        val (s, _) = granted()
        val r = rotation(id)
        if (!r.open) throw AgentFailure("That rotation is ${r.state.word}.")
        settle(id, commit = true, s)
        return rotation(id)
    }

    fun abort(id: String): Rotation {
        val (s, _) = granted()
        val r = rotation(id)
        if (!r.open) throw AgentFailure("That rotation is ${r.state.word}.")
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
            if (!commit && now == r.new) throw AgentFailure("The new password was already saved in Vulti; it stays.")
        }
        synchronized(lock) { rotations[id] = r.copy(state = if (commit) State.COMMITTED else State.ABORTED, armedUntil = null) }
    }
}
