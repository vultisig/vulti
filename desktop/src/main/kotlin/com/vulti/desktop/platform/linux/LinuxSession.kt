// Session lock events on Linux, over D-Bus (dbus-java):
//   system bus, logind (org.freedesktop.login1):
//     - Session.Lock on our session (loginctl lock-session, idle lock
//       policies, some lockers);
//     - Session PropertiesChanged: LockedHint -> true (GNOME, KDE and most
//       lockers set it when the screen locks, including Super+L, which does
//       NOT go through Session.Lock), Active -> false (another session took
//       the seat: user switch);
//     - Manager.PrepareForSleep(true).
//   session bus, as a fallback for lockers that bypass logind:
//     - org.freedesktop.ScreenSaver.ActiveChanged(true) (KDE, others),
//     - org.gnome.ScreenSaver.ActiveChanged(true).
// Our session: $XDG_SESSION_ID; else logind's "auto" session (the caller's
// session, or the user's display session for a process outside any session,
// as GNOME's systemd-user-launched apps are); else GetSessionByPID.
// Any part that cannot be set up is skipped; if none can, nothing locks the
// app on screen lock but its own idle timer (PLATFORM-TESTING.md).
//
// Unverified here (written on a Mac): the D-Bus wiring. LockDecision (pure)
// is unit-tested.
package com.vulti.desktop.platform.linux

import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.messages.DBusSignal
import org.freedesktop.dbus.types.UInt32

@Suppress("FunctionName")
@DBusInterfaceName("org.freedesktop.login1.Manager")
interface Login1Manager : DBusInterface {
    fun GetSession(sessionId: String): DBusPath
    fun GetSessionByPID(pid: UInt32): DBusPath

    class PrepareForSleep(path: String, val start: Boolean) : DBusSignal(path, start)
}

@DBusInterfaceName("org.freedesktop.login1.Session")
interface Login1Session : DBusInterface {
    class Lock(path: String) : DBusSignal(path)
}

@DBusInterfaceName("org.freedesktop.ScreenSaver")
interface FdoScreenSaver : DBusInterface {
    class ActiveChanged(path: String, val active: Boolean) : DBusSignal(path, active)
}

@DBusInterfaceName("org.gnome.ScreenSaver")
interface GnomeScreenSaver : DBusInterface {
    class ActiveChanged(path: String, val active: Boolean) : DBusSignal(path, active)
}

/** Which property changes on our logind session mean "lock now". Pure. */
object LockDecision {
    const val SESSION_INTERFACE = "org.freedesktop.login1.Session"

    fun onPropertiesChanged(iface: String, changed: Map<String, Any?>): Boolean {
        if (iface != SESSION_INTERFACE) return false
        return changed["LockedHint"] == true || changed["Active"] == false
    }
}

internal class LinuxSessionWatcher(private val onLock: () -> Unit) : AutoCloseable {
    private val closers = mutableListOf<AutoCloseable>()
    private var system: DBusConnection? = null
    private var session: DBusConnection? = null

    private fun fire() { try { onLock() } catch (e: Throwable) {} }

    init {
        try { watchLogind() } catch (e: Throwable) {}
        try { watchScreenSaver() } catch (e: Throwable) {}
    }

    private fun sessionPath(bus: DBusConnection, manager: Login1Manager): String? {
        System.getenv("XDG_SESSION_ID")?.takeIf { it.isNotBlank() }?.let { id ->
            try { return manager.GetSession(id).path } catch (e: Exception) {}
        }
        try {
            val auto = bus.getRemoteObject(LOGIN1, "/org/freedesktop/login1/session/auto", Properties::class.java, false)
            val id: String = auto.Get(LockDecision.SESSION_INTERFACE, "Id")
            return manager.GetSession(id).path
        } catch (e: Exception) {}
        return try { manager.GetSessionByPID(UInt32(ProcessHandle.current().pid())).path } catch (e: Exception) { null }
    }

    private fun watchLogind() {
        val bus = DBusConnectionBuilder.forSystemBus().withShared(false).build()
        system = bus
        val manager = bus.getRemoteObject(LOGIN1, "/org/freedesktop/login1", Login1Manager::class.java, false)
        closers += bus.addSigHandler(Login1Manager.PrepareForSleep::class.java) { s -> if (s.start) fire() }
        val path = sessionPath(bus, manager) ?: return
        closers += bus.addSigHandler(Login1Session.Lock::class.java) { s -> if (s.path == path) fire() }
        closers += bus.addSigHandler(Properties.PropertiesChanged::class.java) { s ->
            if (s.path == path) {
                val changed = s.propertiesChanged.mapValues { it.value.value }
                if (LockDecision.onPropertiesChanged(s.interfaceName, changed)) fire()
            }
        }
    }

    private fun watchScreenSaver() {
        if (System.getenv("DBUS_SESSION_BUS_ADDRESS").isNullOrBlank() && System.getenv("XDG_RUNTIME_DIR").isNullOrBlank()) return
        val bus = DBusConnectionBuilder.forSessionBus().withShared(false).build()
        session = bus
        closers += bus.addSigHandler(FdoScreenSaver.ActiveChanged::class.java) { s -> if (s.active) fire() }
        closers += bus.addSigHandler(GnomeScreenSaver.ActiveChanged::class.java) { s -> if (s.active) fire() }
    }

    override fun close() {
        closers.forEach { try { it.close() } catch (e: Throwable) {} }
        closers.clear()
        try { system?.close() } catch (e: Throwable) {}
        try { session?.close() } catch (e: Throwable) {}
    }

    private companion object {
        const val LOGIN1 = "org.freedesktop.login1"
    }
}
