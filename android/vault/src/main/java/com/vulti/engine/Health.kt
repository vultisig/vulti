// Password health of the unlocked vault (docs/APP-UI.md "Password health"):
// the core's report (`passwordHealth`) over the unlocked entries, and the
// optional breach check (docs/SPEC.md "Breach check"): Have I Been Pwned's
// k-anonymity range API. Only the first five hex characters of a password's
// SHA-1 leave the phone; the core matches the reply's suffixes. Memory only,
// dropped at lock, and never used by Get, the quick store or autofill.
package com.vulti.engine

import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.PasswordHealth
import uniffi.vulti_ffi.UsageRecord
import uniffi.vulti_ffi.breachPrefixes
import uniffi.vulti_ffi.passwordHealth
import java.net.HttpURLConnection
import java.net.URL

object BreachCheck {
    fun isPrefix(p: String): Boolean = p.length == 5 && p.all { it in '0'..'9' || it in 'A'..'F' || it in 'a'..'f' }

    /**
     * The replies for [prefixes] not in [have], one fetch each. A fetch that
     * fails is left out (it is asked for again next time, and [Health.incomplete]
     * says so); so is anything that is not five hex characters.
     */
    fun ranges(prefixes: List<String>, have: Map<String, String> = emptyMap(), fetch: (String) -> String): Map<String, String> {
        val out = HashMap<String, String>()
        for (p in prefixes.toSortedSet()) {
            if (p in have || !isPrefix(p)) continue
            if (Thread.currentThread().isInterrupted) break
            try { out[p] = fetch(p) } catch (_: Exception) {}
        }
        return out
    }

    /**
     * The real fetch: `GET https://api.pwnedpasswords.com/range/<prefix>` with
     * `Add-Padding: true`, so every reply has a similar size. No cookies, no cache.
     */
    fun hibp(prefix: String): String {
        require(isPrefix(prefix))
        val c = URL("https://api.pwnedpasswords.com/range/$prefix").openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15_000
            c.readTimeout = 15_000
            c.useCaches = false
            c.instanceFollowRedirects = false
            c.setRequestProperty("Add-Padding", "true")
            c.setRequestProperty("User-Agent", "Vulti")
            if (c.responseCode != 200) throw java.io.IOException("HTTP ${c.responseCode}")
            return c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally {
            c.disconnect()
        }
    }
}

/** Thread-safe. [report] is cheap; [check] blocks on the network. */
class Health(
    private val fetch: (String) -> String = BreachCheck::hibp,
    private val now: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    private val lock = Any()
    /** The breach check's replies by prefix. Memory only. */
    private var ranges: Map<String, String> = emptyMap()
    /** Bumped by [clear]: a check that started before it keeps nothing. */
    private var generation = 0
    /** The last [check] left some prefixes without a reply. */
    private var failed = false

    /**
     * The breach check is incomplete: some passwords' replies never came
     * (offline, or Have I Been Pwned failed), so no breach warning is not an
     * all-clear for them. Health says so, with Try again.
     */
    val incomplete: Boolean get() = synchronized(lock) { failed }

    val held: Int get() = synchronized(lock) { ranges.size }

    /** The replies held now: for [VaultSession.breachRanges], so a bot's ask-first logins say "breached" too (SPEC.md 6.33). */
    fun ranges(): Map<String, String> = synchronized(lock) { ranges }

    /** [usage]: `VaultContents.usage`, for each login's uses and the unused ones (SPEC.md 6.28). */
    fun report(entries: List<Entry>, usage: List<UsageRecord> = emptyList()): PasswordHealth =
        passwordHealth(entries, now().toULong(), synchronized(lock) { ranges }, usage)

    /**
     * The breach check for [entries]: fetches the prefixes not held yet.
     * Call it only while unlocked with the check switched on, off the main
     * thread. True when something new arrived or [incomplete] changed (show
     * [report] again).
     */
    fun check(entries: List<Entry>): Boolean {
        val (gen, have) = synchronized(lock) { generation to ranges }
        val missing = breachPrefixes(entries).filter { it !in have }
        val got = if (missing.isEmpty()) emptyMap() else BreachCheck.ranges(missing, have, fetch)
        val short = missing.any { it !in got }
        synchronized(lock) {
            if (gen != generation) return false
            val changed = failed != short
            failed = short
            if (got.isNotEmpty()) ranges = ranges + got
            return got.isNotEmpty() || changed
        }
    }

    /** At lock, and when the check is switched off. */
    fun clear() = synchronized(lock) { generation++; ranges = emptyMap(); failed = false }
}
