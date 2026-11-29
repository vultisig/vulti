// The daily reminder (docs/APP-PROTOCOL.md "Daily reminder: saves not synced
// yet"): on an owner device (a main vault, no membership) whose inbox holds a
// save more than 12 hours old, one notification at 10:00 local time, again
// each day while it does, cancelled as soon as the inbox is empty. It names no
// vault, site or login.
//
// The desktop may not be running at 10:00, so the rule is a pure function of
// the inbox's times, now and when it last fired, checked by the running app
// every minute and at launch, and by `Vulti --remind` (Linux: the systemd user
// timer at 10:00). A launch after 10:00 catches up that same day's reminder
// once; a launch before 10:00 waits for it. Where it shows is Platform's
// (showReminder): D-Bus on Linux, the tray's toast on Windows.
package com.vulti.desktop.core

import java.nio.file.Path
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

object Reminder {
    /** 10:00 local time. */
    val AT: LocalTime = LocalTime.of(10, 0)
    /** A save counts once it has waited this long at that day's 10:00. */
    const val OLD_MS = 12 * 60 * 60 * 1000L

    /** Prefs: the setting, on by default, on this device only (not in the vault). */
    const val PREF = "remindUnsynced"
    /** Prefs: when it last fired (ms). */
    const val FIRED = "reminder.fired"

    /** The notification's words (the same as the phones' and the Mac's, for "this computer"). */
    fun text(n: Int): String =
        if (n == 1) "1 password saved on this computer hasn't synced yet. Open Vulti near your other devices to sync them."
        else "$n passwords saved on this computer haven't synced yet. Open Vulti near your other devices to sync them."

    /**
     * [fire]: show it now. [nextAtMs]: when to look again at the latest
     * (the next 10:00), or null when nothing waits (cancel: remove any shown).
     */
    data class Decision(val fire: Boolean, val nextAtMs: Long?)

    /**
     * [saves]: when each save waiting for the main vault was queued (ms);
     * [lastFiredMs]: when it last fired (0: never). Fires once per day, at or
     * after that day's 10:00, if a save was more than 12 hours old at 10:00.
     */
    fun decide(saves: List<Long>, nowMs: Long, lastFiredMs: Long, zone: ZoneId = ZoneId.systemDefault()): Decision {
        if (saves.isEmpty()) return Decision(false, null)
        val today = slot(nowMs, zone, 0)
        if (nowMs < today) return Decision(false, today)
        // A clock set back since it fired: that time says nothing.
        val last = if (lastFiredMs > nowMs) 0L else lastFiredMs
        val fire = last < today && saves.any { today - it > OLD_MS }
        return Decision(fire, slot(nowMs, zone, 1))
    }

    /**
     * `Vulti --remind` with the app not running (the Linux timer at 10:00):
     * the same rule once, on the files in [dataDir] (no key, no approval).
     * True: [show] was given the text and the firing is recorded.
     */
    fun once(dataDir: Path, nowMs: Long, show: (String) -> Unit): Boolean {
        val prefs = Prefs(dataDir.resolve("settings.json"))
        if (!prefs.bool(PREF, true)) return false
        val saves = DesktopStore.unsyncedSaves(dataDir.resolve("store"))
        if (!decide(saves, nowMs, prefs.long(FIRED, 0)).fire) return false
        prefs.set(FIRED, nowMs)
        show(text(saves.size))
        return true
    }

    /** 10:00 on the day of [nowMs], plus [days], in [zone] (across a DST change too). */
    fun slot(nowMs: Long, zone: ZoneId, days: Long): Long =
        ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zone).toLocalDate().plusDays(days).atTime(AT).atZone(zone).toInstant().toEpochMilli()
}
