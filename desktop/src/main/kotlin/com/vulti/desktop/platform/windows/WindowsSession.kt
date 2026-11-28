// Session lock events on Windows: a hidden window on its own thread that
// receives
//   - WM_WTSSESSION_CHANGE (WTSRegisterSessionNotification, this session):
//     WTS_SESSION_LOCK, WTS_CONSOLE_DISCONNECT (fast user switching),
//     WTS_REMOTE_DISCONNECT, WTS_SESSION_LOGOFF;
//   - WM_POWERBROADCAST PBT_APMSUSPEND (sleep, hibernate);
//   - WM_ENDSESSION (shutdown / logoff).
// It is a hidden top-level window, not a message-only (HWND_MESSAGE)
// window: message-only windows do not receive broadcasts, and
// WM_POWERBROADCAST is one. RegisterSuspendResumeNotification is also
// called (Windows 8+), which delivers suspend to this window directly on
// systems with Modern Standby too.
//
// Unverified here (written on a Mac): the window and message loop.
package com.vulti.desktop.platform.windows

import com.sun.jna.Pointer
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.platform.win32.Wtsapi32
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Which window messages mean "lock now". Pure. */
object WinLockEvents {
    const val WM_QUERYENDSESSION = 0x0011
    const val WM_ENDSESSION = 0x0016
    const val WM_POWERBROADCAST = 0x0218
    const val WM_WTSSESSION_CHANGE = 0x02B1
    const val PBT_APMSUSPEND = 0x0004
    const val WTS_CONSOLE_DISCONNECT = 0x2
    const val WTS_REMOTE_DISCONNECT = 0x4
    const val WTS_SESSION_LOGOFF = 0x6
    const val WTS_SESSION_LOCK = 0x7

    fun shouldLock(msg: Int, wParam: Long): Boolean = when (msg) {
        WM_WTSSESSION_CHANGE -> wParam.toInt() in setOf(WTS_SESSION_LOCK, WTS_CONSOLE_DISCONNECT, WTS_REMOTE_DISCONNECT, WTS_SESSION_LOGOFF)
        WM_POWERBROADCAST -> wParam.toInt() == PBT_APMSUSPEND
        WM_ENDSESSION -> wParam != 0L
        else -> false
    }
}

internal class WindowsSessionWatcher(private val onLock: () -> Unit) : AutoCloseable {
    @Volatile private var hwnd: WinDef.HWND? = null
    private val ready = CountDownLatch(1)
    private val className = "VultiSessionWatcher" + System.identityHashCode(this)
    // Held strongly: JNA callbacks are collected with their Kotlin object.
    private val proc = WinUser.WindowProc { h, msg, wParam, lParam ->
        if (WinLockEvents.shouldLock(msg, wParam.toLong())) {
            try { onLock() } catch (e: Throwable) {}
        }
        if (msg == WM_CLOSE) {
            User32.INSTANCE.DestroyWindow(h)
            WinDef.LRESULT(0)
        } else if (msg == WM_DESTROY) {
            User32.INSTANCE.PostQuitMessage(0)
            WinDef.LRESULT(0)
        } else {
            User32.INSTANCE.DefWindowProc(h, msg, wParam, lParam)
        }
    }
    private val thread = Thread(::run, "vulti-session-watch").apply { isDaemon = true }

    init {
        thread.start()
        ready.await(5, TimeUnit.SECONDS)
    }

    private fun run() {
        val u = User32.INSTANCE
        val instance = Kernel32.INSTANCE.GetModuleHandle(null)
        var power: Pointer? = null
        try {
            val wc = WinUser.WNDCLASSEX().apply {
                hInstance = instance
                lpfnWndProc = proc
                lpszClassName = className
            }
            if (u.RegisterClassEx(wc).toInt() == 0) return
            val h = u.CreateWindowEx(0, className, "Vulti session", 0, 0, 0, 0, 0, null, null, instance, null) ?: return
            hwnd = h
            try { Wtsapi32.INSTANCE.WTSRegisterSessionNotification(h, Wtsapi32.NOTIFY_FOR_THIS_SESSION) } catch (e: Throwable) {}
            power = try {
                User32Extra.INSTANCE.RegisterSuspendResumeNotification(h.pointer, User32Extra.DEVICE_NOTIFY_WINDOW_HANDLE)
            } catch (e: Throwable) {
                null
            }
            ready.countDown()
            val msg = WinUser.MSG()
            while (u.GetMessage(msg, null, 0, 0) > 0) {
                u.TranslateMessage(msg)
                u.DispatchMessage(msg)
            }
            try { Wtsapi32.INSTANCE.WTSUnRegisterSessionNotification(h) } catch (e: Throwable) {}
        } finally {
            power?.let { try { User32Extra.INSTANCE.UnregisterSuspendResumeNotification(it) } catch (e: Throwable) {} }
            u.UnregisterClass(className, instance)
            hwnd = null
            ready.countDown()
        }
    }

    override fun close() {
        hwnd?.let { User32.INSTANCE.PostMessage(it, WM_CLOSE, WinDef.WPARAM(0), WinDef.LPARAM(0)) }
    }

    private companion object {
        const val WM_CLOSE = 0x0010
        const val WM_DESTROY = 0x0002
    }
}
