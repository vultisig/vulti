// A rate limit on locked lookups (Get on the home screen, autofill): someone
// who can pass the device check on one phone must not be able to try site
// after site against the quick store. The same rule as the Apple apps
// (apple/Shared/Core/GetThrottle.swift):
//   misses  5, one more every 10 minutes   (a lookup that finds nothing)
//   finds  30, one more every 2 minutes    (a lookup that finds a login)
// A lookup runs only while both have one left; otherwise it is refused
// before the user check, with how long to wait. The rule is the core's
// (`get_limit.rs`); the state is kept here. Nothing resets them: not a
// find, and not an unlock (that would tell a right vault name from a wrong one).
//
// Time is the boot clock that keeps running in sleep, so changing the date
// does nothing; after a restart the wait starts again. It limits the app,
// not the device key: code running as the app could skip it.
package com.vulti.engine

import uniffi.vulti_ffi.GetLimit
import uniffi.vulti_ffi.GetTurn
import uniffi.vulti_ffi.getRefused
import uniffi.vulti_ffi.getTurn
import uniffi.vulti_ffi.getUsed
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

class GetThrottledException(val seconds: Int) : ProtocolException("too many tries")

/** "Too many tries. Wait 3 minutes." */
fun tooManyTries(seconds: Int): String =
    if (seconds < 90) tr("Too many tries. Wait a minute.") else trn(ceil(seconds / 60.0).toInt(), "Too many tries. Wait {0} minutes.")

class GetThrottle(
    /** The saved state, or null; and how to save it. */
    private val load: () -> String?,
    private val save: (String) -> Unit,
    /** Seconds since boot, counting sleep. */
    private val clock: () -> Double,
) {
    /** What was kept: "misses finds at", then when a refusal was last put in the activity box, if one was. */
    private fun stored(): GetLimit? {
        val parts = load()?.split(' ')?.mapNotNull { it.toDoubleOrNull() }
        if (parts == null || parts.size !in 3..4) return null
        return GetLimit(parts[0], parts[1], parts[2], parts.getOrNull(3))
    }

    private fun store(s: GetLimit) = save("${s.misses} ${s.finds} ${s.at}" + (s.logged?.let { " $it" } ?: ""))

    /**
     * After a refusal: whether to record it in the activity box. At most one
     * per 10 minutes, so tapping Get over and over cannot push the older
     * events out of the box.
     */
    @Synchronized
    fun shouldLogRefusal(): Boolean {
        val s = (if (RustCore.limits) getRefused(stored(), clock()) else GetThrottleBefore.refused(stored(), clock())) ?: return false
        store(s)
        return true
    }

    /** Seconds until a lookup may run; 0 = now. Ask before the user check. */
    @Synchronized
    fun waitSeconds(): Int {
        val t = if (RustCore.limits) getTurn(stored(), clock()) else GetThrottleBefore.turn(stored(), clock())
        store(t.state) // so a restart cannot be used to refill
        return t.wait.coerceAtMost(Int.MAX_VALUE.toUInt()).toInt()
    }

    /** After a lookup: it found something, or nothing. */
    @Synchronized
    fun record(found: Boolean) =
        store(if (RustCore.limits) getUsed(stored(), clock(), found) else GetThrottleBefore.used(stored(), clock(), found))
}

/** The rule as it was written here, for [RustCore.limits] off. */
object GetThrottleBefore {
    private const val MISS_CAP = 5.0
    private const val MISS_EVERY = 600.0
    private const val FIND_CAP = 30.0
    private const val FIND_EVERY = 120.0

    /** The allowances as of now. A boot clock that went backwards is a restart: no refill for the time before it. */
    private fun current(stored: GetLimit?, now: Double): GetLimit {
        val s = stored?.copy() ?: return GetLimit(MISS_CAP, FIND_CAP, now, null)
        if (now >= s.at) {
            s.misses = min(MISS_CAP, s.misses + (now - s.at) / MISS_EVERY)
            s.finds = min(FIND_CAP, s.finds + (now - s.at) / FIND_EVERY)
        }
        s.at = now
        return s
    }

    fun turn(stored: GetLimit?, now: Double): GetTurn {
        val s = current(stored, now)
        val wait = max(if (s.misses >= 1) 0.0 else (1 - s.misses) * MISS_EVERY,
                       if (s.finds >= 1) 0.0 else (1 - s.finds) * FIND_EVERY)
        return GetTurn(s, ceil(wait).toUInt())
    }

    fun used(stored: GetLimit?, now: Double, found: Boolean): GetLimit {
        val s = current(stored, now)
        if (found) s.finds = max(0.0, s.finds - 1) else s.misses = max(0.0, s.misses - 1)
        return s
    }

    fun refused(stored: GetLimit?, now: Double): GetLimit? {
        val s = current(stored, now)
        val last = s.logged
        if (last != null && s.at >= last && s.at - last < MISS_EVERY) return null
        s.logged = s.at
        return s
    }
}
