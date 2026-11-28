// The daily reminder (APP-PROTOCOL.md "Automatic sync", "Daily reminder:
// saves not synced yet"): on an owner device (a main vault, no membership)
// whose inbox holds a save more than 12 hours old, one local notification at
// 10:00 local time, again each day while it does; cancelled as soon as the
// inbox is empty. It names no vault, site or login. This is the only
// notification Vulti sends.
//
// AlarmManager with an inexact window (no exact-alarm permission), armed
// again after every firing, at boot and when the app is updated or the clock
// or time zone changes. The check reads only the inbox and the main vault's
// public bytes outside the slots (FileStore.unsyncedSaves): no key, no
// approval. App layer only: the desktop compiles the engine, not this.
package com.vulti.app

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import java.util.Calendar

object Reminder {
    private const val CHANNEL = "unsynced"
    private const val NOTIFICATION_ID = 1
    const val ACTION_FIRE = "com.vulti.app.REMIND_UNSYNCED"
    private const val PREF = "remind_unsynced"
    /** A save counts once it has waited this long. */
    private const val OLD_MS = 12 * 60 * 60 * 1000L
    private const val HOUR = 10

    private fun prefs(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Settings, "Remind me about unsynced passwords": on by default, on this device only. */
    fun enabled(c: Context): Boolean = prefs(c).getBoolean(PREF, true)

    fun setEnabled(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean(PREF, on).apply()
        update(c)
    }

    /** The notification's text (the same words as the iPhone and the desktop). */
    fun text(n: Int): String =
        if (n == 1) "1 password saved on this phone hasn't synced yet. Open Vulti near your other devices to sync them."
        else "$n passwords saved on this phone haven't synced yet. Open Vulti near your other devices to sync them."

    /**
     * After anything that may change the inbox (a locked save, an unlock, an
     * automatic sync, Leave, Delete vault) or the setting: armed while there is
     * something waiting, otherwise disarmed and any reminder showing removed.
     */
    fun update(c: Context) {
        val app = c.applicationContext
        val waiting = try { FileStore.unsyncedSaves(app) } catch (e: Exception) { emptyList() }
        if (!enabled(app) || waiting.isEmpty()) { disarm(app); dismiss(app); return }
        arm(app)
    }

    /** The alarm went off: show the reminder if a save is old enough, and arm the next day. */
    fun fire(c: Context) {
        val app = c.applicationContext
        val waiting = try { FileStore.unsyncedSaves(app) } catch (e: Exception) { emptyList() }
        if (!enabled(app) || waiting.isEmpty()) { disarm(app); dismiss(app); return }
        val now = System.currentTimeMillis()
        if (waiting.any { now - it > OLD_MS }) notify(app, waiting.size)
        arm(app)
    }

    /** The next 10:00 local time (today if it is not 10:00 yet). */
    fun nextAt(nowMs: Long = System.currentTimeMillis()): Long {
        val cal = Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, HOUR); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        if (cal.timeInMillis <= nowMs) cal.add(Calendar.DAY_OF_YEAR, 1)
        return cal.timeInMillis
    }

    private fun alarmIntent(c: Context): PendingIntent =
        PendingIntent.getBroadcast(c, 0, Intent(c, ReminderReceiver::class.java).setAction(ACTION_FIRE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun arm(c: Context) {
        val am = c.getSystemService(AlarmManager::class.java) ?: return
        // Inexact: within 15 minutes after 10:00. Needs no exact-alarm permission.
        try { am.setWindow(AlarmManager.RTC_WAKEUP, nextAt(), 15 * 60_000L, alarmIntent(c)) } catch (e: Exception) { Log.w("Vulti", "reminder: ${e::class.java.simpleName}") }
    }

    private fun disarm(c: Context) {
        try { c.getSystemService(AlarmManager::class.java)?.cancel(alarmIntent(c)) } catch (_: Exception) {}
    }

    private fun dismiss(c: Context) {
        try { c.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) } catch (_: Exception) {}
    }

    /** May the app post it? Below Android 13 always; from 13 only once the user allowed it. */
    fun allowed(c: Context): Boolean = Build.VERSION.SDK_INT < 33 ||
        c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun notify(c: Context, n: Int) {
        if (!allowed(c)) return // declining changes nothing else
        val nm = c.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Unsynced passwords", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val text = text(n)
        val note = Notification.Builder(c, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC) // it names nothing
            .build()
        try { nm.notify(NOTIFICATION_ID, note) } catch (e: SecurityException) {}
    }

    /** Ask for notifications once: the first time a locked save is queued, never before. */
    fun shouldAsk(c: Context): Boolean {
        if (Build.VERSION.SDK_INT < 33 || allowed(c)) return false
        val p = prefs(c)
        if (p.getBoolean("asked_notifications", false)) return false
        p.edit().putBoolean("asked_notifications", true).apply()
        return true
    }
}

/** The alarm, and the moments it must be armed again (boot, an update, a clock or time zone change). */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        Thread {
            try {
                if (intent.action == Reminder.ACTION_FIRE) Reminder.fire(context) else Reminder.update(context)
            } finally {
                pending.finish()
            }
        }.start()
    }
}
