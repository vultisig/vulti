// The daily unsynced reminder on Linux: org.freedesktop.Notifications on the
// session bus (GNOME Shell, KDE Plasma, and the notification daemons of the
// other desktops), over dbus-java. One notification, replaced in place
// (replaces_id) and closed with CloseNotification when the inbox empties.
// Its "default" action (a click on it) opens Vulti; NotificationClosed says
// it went. With no notification service on the bus, the AWT tray icon is
// tried instead (TrayReminder).
//
// While the app runs, this is the app's own connection. At 10:00 when the
// app is not running, the systemd user timer (packaging/linux/
// vulti-remind.timer) starts `Vulti --remind`, which uses this the same way
// and exits once the notification is clicked or closed (Main.kt).
//
// Written on a Mac: not yet run against a real notification daemon.
package com.vulti.desktop.platform.linux

import com.vulti.engine.tr
import com.vulti.desktop.platform.common.TrayReminder
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.messages.DBusSignal
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant

@DBusInterfaceName("org.freedesktop.Notifications")
interface FdoNotifications : DBusInterface {
    fun Notify(
        appName: String, replacesId: UInt32, appIcon: String, summary: String, body: String,
        actions: List<String>, hints: Map<String, @JvmSuppressWildcards Variant<*>>, expireTimeout: Int,
    ): UInt32

    fun CloseNotification(id: UInt32)

    class ActionInvoked(path: String, val id: UInt32, val actionKey: String) : DBusSignal(path, id, actionKey)
    class NotificationClosed(path: String, val id: UInt32, val reason: UInt32) : DBusSignal(path, id, reason)
}

/** What the reminder's notification carries. Pure, tested in LinuxPureTest. */
object ReminderNotification {
    const val APP = "Vulti"
    /** The icon postinst installs (hicolor/512x512/apps/vulti.png). */
    const val ICON = "vulti"
    /** A click on the notification itself. */
    val ACTIONS: List<String> get() = listOf("default", tr("Open Vulti"))
    /** The .desktop entry, so the desktop groups it with Vulti and shows its name. */
    fun hints(): Map<String, Variant<*>> = mapOf("desktop-entry" to Variant("vulti"))
    /** Stays until the person dismisses it (0 = never expires). */
    const val TIMEOUT = 0
}

internal class LinuxNotifier {
    private var bus: DBusConnection? = null
    private var service: FdoNotifications? = null
    private val closers = mutableListOf<AutoCloseable>()
    /** The notification shown now, 0 if none. */
    @Volatile private var shown = 0L
    @Volatile private var onOpen: () -> Unit = {}
    @Volatile private var onClosed: () -> Unit = {}
    private var tray = false

    private fun connect(): FdoNotifications {
        service?.let { return it }
        val b = DBusConnectionBuilder.forSessionBus().withShared(false).build()
        bus = b
        val s = b.getRemoteObject("org.freedesktop.Notifications", "/org/freedesktop/Notifications", FdoNotifications::class.java)
        closers += b.addSigHandler(FdoNotifications.ActionInvoked::class.java) { sig ->
            if (shown != 0L && sig.id.toLong() == shown) try { onOpen() } catch (_: Throwable) {}
        }
        closers += b.addSigHandler(FdoNotifications.NotificationClosed::class.java) { sig ->
            if (shown != 0L && sig.id.toLong() == shown) { shown = 0L; try { onClosed() } catch (_: Throwable) {} }
        }
        service = s
        return s
    }

    @Synchronized
    fun show(text: String, open: () -> Unit, closed: () -> Unit) {
        onOpen = open
        onClosed = closed
        try {
            val id = connect().Notify(ReminderNotification.APP, UInt32(shown), ReminderNotification.ICON, "Vulti", text,
                ReminderNotification.ACTIONS, ReminderNotification.hints(), ReminderNotification.TIMEOUT)
            shown = id.toLong()
            tray = false
        } catch (_: Throwable) {
            // No notification service: the tray, if this desktop has one.
            disconnect()
            TrayReminder.show("Vulti", text, open)
            tray = true
        }
    }

    @Synchronized
    fun clear() {
        if (tray) { TrayReminder.clear(); tray = false }
        val id = shown
        shown = 0L
        if (id != 0L) try { service?.CloseNotification(UInt32(id)) } catch (_: Throwable) {}
    }

    private fun disconnect() {
        closers.forEach { try { it.close() } catch (_: Throwable) {} }
        closers.clear()
        try { bus?.close() } catch (_: Throwable) {}
        bus = null
        service = null
        shown = 0L
    }
}
