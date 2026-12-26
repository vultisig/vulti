// Ask first's words on the owner's screens (docs/APP-UI.md "Sharing", "A bot
// asking for logins"; SPEC.md 6.33), the same on Android and the desktop.
package com.vulti.engine

import uniffi.vulti_ffi.AskFirstLogin
import uniffi.vulti_ffi.AskHealth
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.MemberLogins

/** A login a bot gets, as its page lists it: no password. */
data class BotLogin(val id: String, val host: String, val username: String)

object LoginAskWords {
    /** "1 login", "3 logins". */
    fun logins(n: Int): String = loginsCount(n)

    /** "1 password", "3 passwords". */
    fun passwords(n: Int): String = trn(n, "{0} passwords")

    fun isChange(purpose: String): Boolean = purpose == "change"

    /** "1 secret key", "3 secret keys". */
    fun keys(n: Int): String = trn(n, "{0} secret keys")

    /** [logins] logins and [keys] secret keys: "3 logins", "1 secret key", "2 logins and 1 secret key". */
    fun what(logins: Int, keys: Int): String = when {
        keys == 0 -> logins(logins)
        logins == 0 -> keys(keys)
        else -> tr("{0} and {1}", logins(logins), keys(keys))
    }

    /** What [list] holds, in [what]'s words. */
    fun what(list: List<AskFirstLogin>): String = list.count { it.kind == SECRET_KIND }.let { k -> what(list.size - k, k) }

    private fun nameOf(title: String): String = title.trim().ifEmpty { tr("a secret key") }

    /** A secret key's type: one of the core's in the device's language, any other as it is. */
    private fun typeOf(type: String): String = if (type.isEmpty()) tr("Secret key")
        else if (Items.kind(SECRET_KIND)?.types.orEmpty().contains(type)) say(type) else type

    /** A login's site as a bot's asks and lists name it: whole, since accounts.google.com and admin.google.com are two logins. */
    fun site(host: String): String = withoutWww(host)

    /** An ask's row: a login's site and username, or a secret key's title and type. */
    fun rowTitle(l: AskFirstLogin): String = if (l.kind == SECRET_KIND) nameOf(l.title) else site(l.host)
    fun rowDetail(l: AskFirstLogin): String = if (l.kind == SECRET_KIND) typeOf(l.keyType)
        else listOf(l.username, if (l.ownerCode) "2FA" else "").filter { it.isNotEmpty() }.joinToString(" · ")

    /** A granted entry's row, from the vault: as [rowTitle] and [rowDetail] say it. */
    fun rowTitle(e: Entry): String = e.item?.takeIf { it.kind == SECRET_KIND }?.let { nameOf(it.title) } ?: site(e.host)
    fun rowDetail(e: Entry): String = e.item?.takeIf { it.kind == SECRET_KIND }?.let { typeOf(it.fields["type"].orEmpty()) } ?: e.username

    /** The prompt's title: "<name> wants 3 logins", "<name> wants 1 secret key". */
    fun title(a: LoginAsk): String = a.logins.count { it.kind == SECRET_KIND }.let { k ->
        val n = a.logins.size - k
        when {
            k == 0 -> trn(n, "{1} wants {0} logins", a.member)
            n == 0 -> trn(k, "{1} wants {0} secret keys", a.member)
            else -> tr("{0} wants {1} and {2}", a.member, logins(n), keys(k))
        }
    }

    /** On a locked device, before the user check: that a bot asks, and no more. */
    val lockedTitle: String get() = tr("A bot is asking for logins")
    val lockedLine: String get() = tr("Review to see which bot and what it wants. The vault stays locked.")

    /** The user check's reason for Review. */
    val reviewReason: String get() = tr("See what a bot is asking for")

    /** After it: nothing it asks for is in quick access. */
    val needsUnlock: String get() = tr("What it asks for isn't in quick access. Unlock to answer.")

    /** Under a locked device's rows: [n] more asked for that only an unlock gives. Null: none. */
    fun needUnlockLine(n: Int): String? = if (n <= 0) null else trn(n, "Unlock to answer for {0} more.")

    /** The bot's own words, in quotes. Never Vulti's. */
    fun says(a: LoginAsk): String = "“${a.reason}”"

    /** Under the rows: Allow with [chosen] (ids) ticked covers 2FA codes too ([CODES_AHEAD_SEC]; a change, [CHANGE_CODES_SEC]). Null: none of them has one. */
    fun codesLine(a: LoginAsk, chosen: Collection<String>): String? = when {
        a.logins.none { it.ownerCode && it.id in chosen } -> null
        isChange(a.purpose) -> tr("Includes 2FA codes for the next 8 hours.")
        else -> tr("Includes 2FA codes for the next 5 minutes.")
    }

    /** The user check's reason for Allow with [chosen] (ids) ticked: "Let Helper use 2 logins and 1 secret key". */
    fun checkReason(a: LoginAsk, chosen: Collection<String>): String {
        val list = a.logins.filter { it.id in chosen }
        val k = list.count { it.kind == SECRET_KIND }
        val n = list.size - k
        return when {
            k == 0 -> trn(n, "Let {1} use {0} logins", a.member)
            n == 0 -> trn(k, "Let {1} use {0} secret keys", a.member)
            else -> tr("Let {0} use {1} and {2}", a.member, logins(n), keys(k))
        }
    }

    /** For: the choices' labels, in the order of [LOGIN_GRANT_MINUTES]. */
    val CHOICES: List<String> get() = listOf(tr("1 day"), tr("1 week"), tr("1 month"), tr("1 year"))

    /** The default choice: 1 day. */
    const val DEFAULT_CHOICE = 0

    /** When a grant ends: [time] ("15:40") if that is today, else the date. */
    fun until(untilSec: Long, time: String, nowMs: Long = System.currentTimeMillis()): String {
        val end = java.util.Date(untilSec * 1000)
        val day = java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM)
        return if (day.format(end) == day.format(java.util.Date(nowMs))) time else day.format(end)
    }

    /** A grant running, on the bot's page: "Using 3 logins until 15:40" / "Changing 3 passwords until 15:40". */
    fun grantLine(g: RunningGrant, until: String): String {
        val n = g.ids.size - g.keys
        return when {
            g.keys == 0 -> trn(n, "Using {0} logins until {1}", until)
            n == 0 -> trn(g.keys, "Using {0} secret keys until {1}", until)
            else -> tr("Using {0} and {1} until {2}", logins(n), keys(g.keys), until)
        }
    }

    /** The bot's page: the Logins choice's explanatory line. */
    fun choiceLine(name: String, askFirst: Boolean): String =
        if (askFirst) tr("{0} sees its logins, and asks before it gets a password.", name)
        else tr("{0} holds the passwords of the logins it gets.", name)

    /** The "Always available" row: "None" or "<n> logins". */
    fun alwaysLine(n: Int): String = if (n == 0) tr("None") else logins(n)

    val ALWAYS_FOOTER: String get() = tr("For jobs that run with nobody to approve them.")

    /**
     * A change ask's health line: "Breached · Reused on 3 logins · Weak. Too
     * short · Changed 2 years ago". [nowSec]: now, in unix seconds.
     */
    fun health(h: AskHealth, nowSec: Long): String = h.why.mapNotNull { w ->
        when (w) {
            "breached" -> tr("Breached")
            "reused" -> if (h.reused.toInt() > 0) trn(h.reused.toInt() + 1, "Reused on {0} logins") else tr("Reused")
            "weak" -> if (h.weak.isEmpty()) tr("Weak") else tr("Weak. {0}", say(h.weak))
            "old" -> if (h.changed > 0uL) changed(nowSec - h.changed.toLong()) else tr("Old")
            else -> null
        }
    }.joinToString(" · ")

    /** "Changed today", "Changed 3 days ago", "Changed 5 months ago", "Changed 2 years ago". */
    private fun changed(sec: Long): String {
        val days = (sec.coerceAtLeast(0) / 86_400).toInt()
        return when {
            days < 1 -> tr("Changed today")
            days < 60 -> trn(days, "Changed {0} days ago")
            days < 730 -> trn(days / 30, "Changed {0} months ago")
            else -> trn(days / 365, "Changed {0} years ago")
        }
    }

    /**
     * The logins a bot gets, Always available or not, from
     * [VaultSession.memberLoginsNow]: its whole logins and its ask-first
     * ones, A to Z by site, then username.
     */
    fun botLogins(ml: MemberLogins): List<BotLogin> {
        val whole = ml.logins.filter { !it.deleted && it.item == null && it.file == null }.map { BotLogin(it.id, it.host, it.username) }
        // A secret key is always ask first: never in the Always available list.
        val ask = ml.askFirst.filter { it.kind != SECRET_KIND }.map { BotLogin(it.id, it.host, it.username) }
        return (whole + ask).distinctBy { it.id }
            .sortedWith(compareBy<BotLogin, String>(String.CASE_INSENSITIVE_ORDER) { shownSite(it.host) }.thenBy { it.username.lowercase() })
    }
}
