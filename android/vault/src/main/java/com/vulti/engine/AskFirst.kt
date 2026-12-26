// Ask first (SPEC.md 6.33; APP-PROTOCOL.md "A member asking for logins"):
// a bot member asks the owner before it gets a login's password. What the
// owner's devices and the bot's engine pass around; the sessions that carry
// it are in AutoSync.
package com.vulti.engine

import uniffi.vulti_ffi.ActivityEvent
import uniffi.vulti_ffi.AskFirstLogin
import uniffi.vulti_ffi.LockedBot
import uniffi.vulti_ffi.Totp
import uniffi.vulti_ffi.activityLine
import uniffi.vulti_ffi.totpCode

/** How long a bot's ask for logins stays open (SPEC.md 6.33). */
const val LOGIN_ASK_MS = 600_000L
/** At most this many logins in one ask. */
const val LOGIN_ASK_MAX = 50
/** How many asks for logins a member may make in an hour (each owner device counts its own). */
const val LOGIN_ASKS_PER_HOUR = 10
/** The owner's choices for how long an Allow lasts, in minutes: 1 day (the default), 1 week, 1 month (30 days), 1 year (365 days). */
val LOGIN_GRANT_MINUTES = listOf(1_440, 10_080, 43_200, 525_600)
/** How long after an Allow a change grant answers the bot's 2FA code asks with no prompt; then the owner is asked. */
const val CHANGE_CODES_SEC = 8 * 3600L
/** How far ahead the 2FA codes sent with an Allow reach: the sign-in it was for, and no later one. */
const val CODES_AHEAD_SEC = 300L
/** At most this many codes for one login with an Allow. */
internal const val CODES_AHEAD_MAX = 20
/** The longest reason a bot may give, in characters. */
const val LOGIN_ASK_REASON_MAX = 200
/** Uses a member keeps to report, at most (the newest). */
const val LOGIN_USES_MAX = 200

/**
 * A bot's ask for logins, as an unlocked owner device shows it: "<member>
 * wants <n> logins" (purpose "use") or "<member> wants to change <n>
 * passwords" ("change"), [reason] in quotes as the bot's words, one row per
 * login ([logins]: site, username, and for a change its health line).
 */
data class LoginAsk(
    val id: String,
    val memberId: String,
    /** The member's name, as the owner's vault knows it. */
    val member: String,
    /** The agent's name, as the ask says it ("" if none). */
    val agent: String,
    /** "use" or "change". */
    val purpose: String,
    /** The bot's own words, at most [LOGIN_ASK_REASON_MAX] characters. Never shown as Vulti's. */
    val reason: String,
    /** The logins it asks for that the member has as ask first (unknown ids already left out). */
    val logins: List<AskFirstLogin>,
    val atMs: Long,
    /** The home whose vault the member is of: the sheet wears its colour. */
    val home: Int = 0,
)

/**
 * A bot's ask for logins on a locked owner device: that there is one, and no
 * more. Who asks and for what is shown only after a user check
 * ([QuickTier.lockedBots], then [reviewed]).
 */
data class LockedLoginAsk(
    val id: String,
    val memberId: String,
    /** The entry ids it asks for, as it said them. */
    val ids: List<String>,
    val purpose: String,
    val reason: String,
    val atMs: Long,
    val home: Int = 0,
) {
    /** The ask as the prompt shows it, with [bots] opened; null: the bot is not one of them, or has none of these logins here. */
    fun reviewed(bots: List<LockedBot>): LoginAsk? {
        val bot = bots.firstOrNull { it.id == memberId } ?: return null
        val byId = bot.logins.associateBy { it.id }
        // No code goes with an Allow made while locked: the device holds a piece of each, never a whole one (SPEC.md 6.23).
        val logins = ids.mapNotNull { byId[it] }.map { AskFirstLogin(it.id, it.host, it.username, ownerCode = false, health = null) }
        return if (logins.isEmpty()) null else LoginAsk(id, memberId, bot.name, "", purpose, reason, logins, atMs, home)
    }

    /** How many of the logins and keys asked for need an unlock: secret keys, and logins not in quick access. */
    fun needUnlock(bots: List<LockedBot>): Int = ids.size - (reviewed(bots)?.logins?.size ?: 0)
}

/** How long what Review opened on a locked device stays up: then the ask is closed up again, behind a new user check. */
const val LOCKED_REVIEW_MS = 120_000L

/** An Allow that is running: what the member's page shows, with End access. No passwords. */
data class RunningGrant(
    /** The ask it answered. */
    val id: String,
    val memberId: String,
    val member: String,
    /** The logins allowed, by entry id. */
    val ids: List<String>,
    /** Unix seconds it ends. */
    val untilSec: Long,
    /** "use" or "change". */
    val purpose: String,
    /** How many of [ids] are secret keys. */
    val keys: Int = 0,
    /** Unix seconds it was allowed. */
    val atSec: Long = 0,
)

/**
 * The codes of one login sent with an Allow (`login_grant`'s `codes`): the
 * first good until [untilSec], each after it [period] seconds more. The bot
 * takes the one of the moment it types it. In memory only.
 */
internal data class CodesAhead(val untilSec: Long, val period: Long, val codes: List<String>) {
    /** The code good at [nowSec] and the one after it ("" when it is the last), or null (run out). */
    fun at(nowSec: Long): GivenCode? {
        val i = if (nowSec < untilSec) 0 else ((nowSec - untilSec) / period + 1).coerceAtMost(codes.size.toLong()).toInt()
        val code = codes.getOrNull(i) ?: return null
        val end = untilSec + i * period
        return GivenCode(code, codes.getOrElse(i + 1) { "" }, end, period, end - nowSec)
    }

    fun json(login: String): JsonObject = mapOf("id" to login, "until" to untilSec, "period" to period, "codes" to codes)

    companion object {
        /** The codes of [t] from [nowSec] on, for [CODES_AHEAD_SEC]; null: no code (a bad secret). */
        fun of(t: Totp, nowSec: Long): CodesAhead? = try {
            val first = totpCode(t, nowSec.toULong())
            val period = first.period.toLong().coerceAtLeast(1)
            val until = nowSec + first.secondsRemaining.toLong()
            val more = ((nowSec + CODES_AHEAD_SEC - until + period - 1) / period).coerceIn(1, CODES_AHEAD_MAX - 1L)
            CodesAhead(until, period, listOf(first.code) + (0 until more).map { totpCode(t, (until + it * period).toULong()).code })
        } catch (_: Exception) { null }

        /**
         * `login_grant` [grant] as it goes out at [nowSec]: with codes, it says
         * the owner device's time, on every send, so that one sent again later
         * does not make its codes look fresh.
         */
        fun sentAt(grant: JsonObject, nowSec: Long): JsonObject = if (grant["codes"] == null) grant else grant + ("now" to nowSec)

        /**
         * The `codes` of `login_grant` [grant], by login id: only of [logins], and
         * only well-formed ones. Its `now` is the owner's clock, [nowSec] this
         * device's as it comes: the ends are put on this one, which may be wrong.
         */
        fun read(grant: JsonObject, logins: Set<String>, nowSec: Long): Map<String, CodesAhead> {
            val ahead = (grant["now"] as? Number)?.let { nowSec - it.toLong() } ?: 0
            return (grant["codes"] as? List<*>).orEmpty().take(LOGIN_ASK_MAX).mapNotNull { o ->
                val m = o as? Map<*, *> ?: return@mapNotNull null
                val id = (m["id"] as? String)?.takeIf { it in logins } ?: return@mapNotNull null
                val codes = (m["codes"] as? List<*>).orEmpty().take(CODES_AHEAD_MAX).map { askCode(it) ?: return@mapNotNull null }
                val until = (m["until"] as? Number)?.toLong() ?: return@mapNotNull null
                val period = (m["period"] as? Number)?.toLong()?.takeIf { it in 1..3600 } ?: return@mapNotNull null
                if (codes.isEmpty()) null else id to CodesAhead(until + ahead, period, codes)
            }.toMap()
        }
    }
}

/** A member's own ask for logins and its answer (the bot's side). */
data class MyLoginAsk(
    val id: String,
    val logins: List<String>,
    val purpose: String,
    val reason: String,
    val agent: String,
    val atMs: Long,
    val state: State = State.ASKING,
    /** Once allowed: when the grant ends, and which of [logins] it holds. */
    val untilSec: Long = 0,
    val allowed: List<String> = emptyList(),
) {
    /**
     * ASKING: open. ALLOWED: a grant came (it may have ended since: see
     * AutoSync.grantedLogin). DECLINED. NO_ANSWER: 10 minutes with no answer.
     * ENDED: replaced by a newer ask, or its grant was ended early.
     */
    enum class State { ASKING, ALLOWED, DECLINED, NO_ANSWER, ENDED }
}

/** `AskFirstLogin.kind` of a secret key: it has a title and a type, no site or username. */
const val SECRET_KIND = "secret"

private val UNNAMED_KEY = shown("a secret key")

/** A secret key as the activity log keeps it: its title, else "a secret key" in English ([activityText] shows it). */
fun keyName(title: String): String = title.trim().ifEmpty { UNNAMED_KEY }

/** "1 login", "3 logins". */
internal fun loginsCount(n: Int): String = trn(n, "{0} logins")

/** Where a bot keeps its grants over a restart: each sealed to its own device key, nothing else. */
interface GrantStore {
    fun load(): List<ByteArray>
    fun save(sealed: List<ByteArray>)
}

/** An Allow's length as the activity log says it: "1 day", "1 week", "1 month", "1 year" (older lines: "15 min", "8 h"). */
internal fun grantLength(minutes: Int): String = when {
    minutes <= 0 -> tr("a while")
    minutes in LOGIN_GRANT_MINUTES -> LoginAskWords.CHOICES[LOGIN_GRANT_MINUTES.indexOf(minutes)]
    minutes % 60 == 0 -> tr("{0} h", minutes / 60)
    else -> tr("{0} min", minutes)
}

/**
 * An activity event as a line of Settings, Activity: the core's
 * [activityLine], and the Ask first kinds (`login_ask`, `login_allowed`,
 * `login_declined`, `login_ended`, `login_used`), which this version of the
 * core shows only by name.
 */
fun activityText(e: ActivityEvent): String {
    val who = e.name.ifEmpty { tr("a bot") }
    val n = e.count.toInt()
    val what = when (e.kind) {
        "login_ask" -> trn(n, "{1} asked for {0} logins", who)
        "login_allowed" -> trn(n, "{0} logins allowed for {1} for {2}", who, grantLength(e.site.toIntOrNull() ?: 0))
        "login_declined" -> tr("Declined {0}'s ask", who)
        "login_ended" -> tr("Ended {0}'s access", who)
        "login_used" -> if (e.site == UNNAMED_KEY) tr("{0} used a secret key", who) else tr("{0} used {1}", who, e.site)
        else -> return say(activityLine(e))
    }
    return if (e.inDecoy) tr("In the decoy vault: {0}", what) else what
}
