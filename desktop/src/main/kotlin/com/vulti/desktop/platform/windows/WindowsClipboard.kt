// Copying a secret on Windows: CF_UNICODETEXT plus the formats that keep it
// out of clipboard history and cloud clipboard sync, and away from
// clipboard monitors that honour the convention:
//   ExcludeClipboardContentFromMonitorProcessing (any data),
//   CanIncludeInClipboardHistory = DWORD 0,
//   CanUploadToCloudClipboard = DWORD 0.
// (docs.microsoft.com "Clipboard formats", "Cloud clipboard and clipboard
// history formats".) Unverified here: the calls (written on a Mac).
package com.vulti.desktop.platform.windows

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString

internal interface ClipboardApi : Library {
    fun OpenClipboard(owner: Pointer?): Boolean
    fun EmptyClipboard(): Boolean
    fun CloseClipboard(): Boolean
    fun SetClipboardData(format: Int, mem: Pointer?): Pointer?
    fun RegisterClipboardFormatW(name: WString): Int

    companion object {
        val INSTANCE: ClipboardApi by lazy { Native.load("user32", ClipboardApi::class.java) }
        const val CF_UNICODETEXT = 13
    }
}

internal interface GlobalApi : Library {
    fun GlobalAlloc(flags: Int, bytes: Long): Pointer?
    fun GlobalLock(mem: Pointer): Pointer?
    fun GlobalUnlock(mem: Pointer): Boolean
    fun GlobalFree(mem: Pointer): Pointer?

    companion object {
        val INSTANCE: GlobalApi by lazy { Native.load("kernel32", GlobalApi::class.java) }
        const val GMEM_MOVEABLE = 0x0002
    }
}

internal object WindowsClipboard {
    private fun global(bytes: ByteArray): Pointer {
        val g = GlobalApi.INSTANCE
        val mem = g.GlobalAlloc(GlobalApi.GMEM_MOVEABLE, bytes.size.toLong()) ?: throw WinError("GlobalAlloc", 0)
        val p = g.GlobalLock(mem) ?: run { g.GlobalFree(mem); throw WinError("GlobalLock", 0) }
        p.write(0, bytes, 0, bytes.size)
        g.GlobalUnlock(mem)
        return mem
    }

    /** True if the text was placed with the privacy formats. */
    fun copySecret(text: String): Boolean {
        val c = ClipboardApi.INSTANCE
        var opened = false
        for (i in 0 until 10) {
            if (c.OpenClipboard(null)) { opened = true; break }
            Thread.sleep(20)
        }
        if (!opened) return false
        try {
            c.EmptyClipboard()
            val chars = (text + "\u0000").toByteArray(Charsets.UTF_16LE)
            val textMem = global(chars)
            java.util.Arrays.fill(chars, 0)
            // On success the system owns the memory; on failure it is ours to free.
            if (c.SetClipboardData(ClipboardApi.CF_UNICODETEXT, textMem) == null) {
                GlobalApi.INSTANCE.GlobalFree(textMem)
                return false
            }
            val zero = byteArrayOf(0, 0, 0, 0)
            for (name in listOf("CanIncludeInClipboardHistory", "CanUploadToCloudClipboard")) {
                val f = c.RegisterClipboardFormatW(WString(name))
                if (f != 0) {
                    val m = global(zero)
                    if (c.SetClipboardData(f, m) == null) GlobalApi.INSTANCE.GlobalFree(m)
                }
            }
            val exclude = c.RegisterClipboardFormatW(WString("ExcludeClipboardContentFromMonitorProcessing"))
            if (exclude != 0) {
                val m = global(byteArrayOf(0))
                if (c.SetClipboardData(exclude, m) == null) GlobalApi.INSTANCE.GlobalFree(m)
            }
            return true
        } finally {
            c.CloseClipboard()
        }
    }
}
