// UserCheck on Windows: Windows Hello (face, fingerprint, or the Hello PIN)
// through Windows.Security.Credentials.UI.UserConsentVerifier.
//
// Route chosen: WinRT called directly through JNA (combase.dll
// RoGetActivationFactory + COM vtables), with
// IUserConsentVerifierInterop::RequestVerificationForWindowAsync, which takes
// the app window's HWND so the Hello dialog is owned by the Vulti window and
// comes up in front of it. Why this route:
//   - It is the documented API for desktop (Win32) apps since Windows 11 /
//     SDK 22000; the plain UserConsentVerifier.RequestVerificationAsync is
//     for UWP and, from a desktop process, opens behind the app or fails.
//   - No helper process: a PowerShell or C# helper would need shipping and
//     signing, could not get our HWND reliably, and adds a process boundary
//     another program could imitate.
//   - The calls are few and fixed: activation, one method, then IAsyncInfo
//     polling (Status every 50 ms) instead of a COM completion-handler
//     object, which JNA would have to fake with a hand-built vtable.
// The IID of IAsyncOperation<UserConsentVerificationResult> is derived from
// its WinRT signature (WinRtGuid, checked against SDK IIDs in tests).
//
// All WinRT calls run on one daemon thread initialised for the MTA.
// available() reflects CheckAvailabilityAsync (cached for 10 s). Without
// Windows Hello set up (no PIN), available() is false and verify() returns
// false: the UI must tell the user to set up a Windows Hello PIN.
//
// Unverified here (written on a Mac): every call in this file. In
// particular, that the interop interface works from a JVM process whose
// window is an AWT/Compose window (it should: it needs only an HWND).
package com.vulti.desktop.platform.windows

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class WindowsHello {
    private val thread = Executors.newSingleThreadExecutor { r ->
        Thread(r, "vulti-hello").apply { isDaemon = true }
    }
    @Volatile private var initialized = false
    @Volatile private var window: java.awt.Window? = null
    @Volatile private var cachedAt = 0L
    @Volatile private var cached = false

    fun attach(w: java.awt.Window) { window = w }

    private fun <T> onThread(timeoutMs: Long, body: () -> T): T {
        val f = thread.submit(Callable {
            if (!initialized) {
                val hr = Combase.INSTANCE.RoInitialize(Combase.RO_INIT_MULTITHREADED)
                // S_OK, S_FALSE (already), or RPC_E_CHANGED_MODE (someone made it STA; still usable for these calls).
                if (hr < 0 && hr != Combase.RPC_E_CHANGED_MODE) throw WinError("RoInitialize", hr)
                initialized = true
            }
            body()
        })
        return f.get(timeoutMs, TimeUnit.MILLISECONDS)
    }

    private fun hstring(s: String): Pointer {
        val ref = PointerByReference()
        Com.check(Combase.INSTANCE.WindowsCreateString(WString(s), s.length, ref), "WindowsCreateString")
        return ref.value
    }

    private fun factory(iid: UUID): Pointer {
        val cls = hstring(CLASS)
        try {
            val ref = PointerByReference()
            Com.check(Combase.INSTANCE.RoGetActivationFactory(cls, Com.guid(iid), ref), "RoGetActivationFactory")
            return ref.value
        } finally {
            Combase.INSTANCE.WindowsDeleteString(cls)
        }
    }

    /**
     * Waits for an IAsyncOperation<Int32 enum> and returns its result, or
     * null if it was cancelled, failed, or took longer than [timeoutMs].
     */
    private fun await(op: Pointer, timeoutMs: Long): Int? {
        val info = Com.queryInterface(op, WinRtGuid.IASYNC_INFO) ?: throw WinError("QueryInterface(IAsyncInfo)", -1)
        try {
            val deadline = System.nanoTime() + timeoutMs * 1_000_000
            val status = IntByReference()
            while (true) {
                Com.check(Com.call(info, 7, status), "IAsyncInfo.Status") // get_Status
                when (status.value) {
                    STARTED -> {}
                    COMPLETED -> {
                        val result = IntByReference()
                        Com.check(Com.call(op, 8, result), "IAsyncOperation.GetResults") // GetResults
                        return result.value
                    }
                    else -> return null // Canceled, Error
                }
                if (System.nanoTime() > deadline) {
                    Com.call(info, 9) // Cancel
                    return null
                }
                Thread.sleep(POLL_MS)
            }
        } finally {
            Com.call(info, 10) // Close
            Com.release(info)
        }
    }

    fun available(): Boolean {
        val now = System.nanoTime()
        if (cachedAt != 0L && now - cachedAt < 10_000_000_000L) return cached
        val ok = try {
            onThread(15_000) {
                val statics = factory(WinRtGuid.IUSER_CONSENT_VERIFIER_STATICS)
                try {
                    val op = PointerByReference()
                    Com.check(Com.call(statics, 6, op), "CheckAvailabilityAsync") // IUserConsentVerifierStatics::CheckAvailabilityAsync
                    try { await(op.value, 10_000) == AVAILABLE } finally { Com.release(op.value) }
                } finally {
                    Com.release(statics)
                }
            }
        } catch (e: Exception) {
            false
        }
        cached = ok
        cachedAt = now
        return ok
    }

    /** Shows the Hello dialog with [reason]; true only for UserConsentVerificationResult.Verified. */
    fun verify(reason: String): Boolean = try {
        val hwnd = hwnd()
        onThread(VERIFY_TIMEOUT_MS + 5_000) {
            val interop = factory(WinRtGuid.IUSER_CONSENT_VERIFIER_INTEROP)
            val message = hstring(reason.take(200))
            try {
                val op = PointerByReference()
                val iid = Com.guid(WinRtGuid.asyncOperationOfEnum(WinRtGuid.RESULT_ENUM))
                // IUserConsentVerifierInterop::RequestVerificationForWindowAsync(HWND, HSTRING, REFIID, void**)
                Com.check(Com.call(interop, 6, hwnd, message, iid, op), "RequestVerificationForWindowAsync")
                try { await(op.value, VERIFY_TIMEOUT_MS) == VERIFIED } finally { Com.release(op.value) }
            } finally {
                Combase.INSTANCE.WindowsDeleteString(message)
                Com.release(interop)
            }
        }
    } catch (e: Exception) {
        false
    }

    /** The attached window's HWND, else the foreground window (the dialog then still appears, perhaps not in front). */
    private fun hwnd(): Pointer? {
        window?.let { w ->
            try {
                if (w.isDisplayable) Native.getWindowPointer(w)?.let { return it }
            } catch (e: Throwable) {}
        }
        return try { User32Extra.INSTANCE.GetForegroundWindow() } catch (e: Throwable) { null }
    }

    companion object {
        const val CLASS = "Windows.Security.Credentials.UI.UserConsentVerifier"
        // AsyncStatus
        const val STARTED = 0
        const val COMPLETED = 1
        // UserConsentVerifierAvailability.Available, UserConsentVerificationResult.Verified
        const val AVAILABLE = 0
        const val VERIFIED = 0
        const val POLL_MS = 50L
        /** The person may take a while; after this the request is cancelled and counts as no. */
        const val VERIFY_TIMEOUT_MS = 5 * 60_000L
    }
}
