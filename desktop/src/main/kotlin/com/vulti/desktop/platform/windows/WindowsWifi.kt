// Wi-Fi Join on Windows: the Native Wifi API (wlanapi.dll) through JNA. The
// network goes in as a per-user profile (WlanSetProfile, the profile XML in
// memory: never a file, never netsh's command line), then WlanConnect, then
// the interface is watched until it is connected to that profile or the
// time runs out. Every wireless interface is tried in turn.
//
// "WPA" is joined as WPA2-Personal (AES), as Android does; WEP as an open
// network with a WEP key; "None" as an open network.
//
// Unverified here (written on a Mac): every wlanapi call; the profile XML is
// tested in WindowsPureTest.
package com.vulti.desktop.platform.windows

import com.vulti.engine.tr
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import com.vulti.desktop.platform.WifiJoin
import com.vulti.desktop.platform.WifiNetwork
import java.lang.ref.Reference

@Suppress("FunctionName")
internal interface WlanApi : StdCallLibrary {
    fun WlanOpenHandle(clientVersion: Int, reserved: Pointer?, negotiated: IntByReference, handle: PointerByReference): Int
    fun WlanCloseHandle(handle: Pointer, reserved: Pointer?): Int
    fun WlanEnumInterfaces(handle: Pointer, reserved: Pointer?, list: PointerByReference): Int
    fun WlanSetProfile(handle: Pointer, iface: Pointer, flags: Int, xml: WString, security: WString?, overwrite: Boolean, reserved: Pointer?, reason: IntByReference): Int
    fun WlanConnect(handle: Pointer, iface: Pointer, params: Pointer, reserved: Pointer?): Int
    fun WlanQueryInterface(handle: Pointer, iface: Pointer, opcode: Int, reserved: Pointer?, size: IntByReference, data: PointerByReference, type: Pointer?): Int
    fun WlanFreeMemory(p: Pointer)
}

/** The profile XML (WLAN_profile schema), pure so it is tested anywhere. */
object WlanProfile {
    private fun esc(s: String) = buildString {
        for (c in s) append(when (c) { '&' -> "&amp;"; '<' -> "&lt;"; '>' -> "&gt;"; '"' -> "&quot;"; '\'' -> "&apos;"; else -> c.toString() })
    }

    fun hex(ssid: String) = ssid.toByteArray(Charsets.UTF_8).joinToString("") { "%02X".format(it) }

    fun xml(n: WifiNetwork): String {
        val auth = when (n.security) {
            "None" -> "<authentication>open</authentication><encryption>none</encryption>"
            "WEP" -> "<authentication>open</authentication><encryption>WEP</encryption>"
            else -> "<authentication>WPA2PSK</authentication><encryption>AES</encryption>"
        }
        val key = when (n.security) {
            "None" -> ""
            "WEP" -> "<sharedKey><keyType>networkKey</keyType><protected>false</protected><keyMaterial>${esc(n.password)}</keyMaterial></sharedKey>"
            else -> "<sharedKey><keyType>passPhrase</keyType><protected>false</protected><keyMaterial>${esc(n.password)}</keyMaterial></sharedKey>"
        }
        return """<?xml version="1.0"?><WLANProfile xmlns="http://www.microsoft.com/networking/WLAN/profile/v1">""" +
            "<name>${esc(n.ssid)}</name><SSIDConfig><SSID><hex>${hex(n.ssid)}</hex><name>${esc(n.ssid)}</name></SSID></SSIDConfig>" +
            "<connectionType>ESS</connectionType><connectionMode>auto</connectionMode>" +
            "<MSM><security><authEncryption>$auth<useOneX>false</useOneX></authEncryption>$key</security></MSM></WLANProfile>"
    }
}

internal object WindowsWifi : WifiJoin {
    private const val OK = 0
    private const val CONNECTION_MODE_PROFILE = 0
    private const val BSS_INFRASTRUCTURE = 1
    private const val OPCODE_CURRENT_CONNECTION = 7
    private const val STATE_CONNECTED = 1
    /** WLAN_INTERFACE_INFO: GUID (16) + WCHAR[256] + WLAN_INTERFACE_STATE (4). */
    private const val INFO_SIZE = 16 + 512 + 4
    private const val WAIT_MS = 20_000L

    private val api: WlanApi by lazy { Native.load("wlanapi", WlanApi::class.java) }

    override fun join(n: WifiNetwork): String? {
        val negotiated = IntByReference()
        val h = PointerByReference()
        var rc = api.WlanOpenHandle(2, null, negotiated, h)
        if (rc != OK) return tr("Wi-Fi is not available ({0})", rc)
        val handle = h.value
        try {
            val listRef = PointerByReference()
            rc = api.WlanEnumInterfaces(handle, null, listRef)
            if (rc != OK) return tr("Wi-Fi is not available ({0})", rc)
            val list = listRef.value
            try {
                val count = list.getInt(0)
                if (count == 0) return tr("No Wi-Fi adapter")
                var last: String? = null
                for (i in 0 until count) {
                    // WLAN_INTERFACE_INFO_LIST: dwNumberOfItems, dwIndex, then the items.
                    val guid = Memory(16).apply { write(0, list.getByteArray(8L + i * INFO_SIZE, 16), 0, 16) }
                    last = joinOn(handle, guid, n) ?: return null
                }
                return last
            } finally { api.WlanFreeMemory(list) }
        } finally { api.WlanCloseHandle(handle, null) }
    }

    private fun joinOn(handle: Pointer, guid: Pointer, n: WifiNetwork): String? {
        val reason = IntByReference()
        // overwrite: a second Join replaces the profile (a changed password).
        var rc = api.WlanSetProfile(handle, guid, 0, WString(WlanProfile.xml(n)), null, true, null, reason)
        if (rc != OK) return tr("the network was not added ({0})", reason.value)
        // Held here until WlanConnect returns (a Memory is freed once unreachable).
        val profile = Memory((n.ssid.length + 1L) * Native.WCHAR_SIZE).apply { setWideString(0, n.ssid) }
        // WLAN_CONNECTION_PARAMETERS (x64): mode, pad, strProfile, pDot11Ssid, pDesiredBssidList, dot11BssType, dwFlags.
        val params = Memory(40).apply {
            clear()
            setInt(0, CONNECTION_MODE_PROFILE)
            setPointer(8, profile)
            setInt(32, BSS_INFRASTRUCTURE)
        }
        rc = api.WlanConnect(handle, guid, params, null)
        Reference.reachabilityFence(profile)
        if (rc != OK) return tr("it did not connect ({0})", rc)
        val until = System.currentTimeMillis() + WAIT_MS
        while (System.currentTimeMillis() < until) {
            Thread.sleep(500)
            if (connectedTo(handle, guid) == n.ssid) return null
        }
        return tr("it did not connect in time")
    }

    /** The profile this interface is connected with, or null. */
    private fun connectedTo(handle: Pointer, guid: Pointer): String? {
        val size = IntByReference()
        val data = PointerByReference()
        if (api.WlanQueryInterface(handle, guid, OPCODE_CURRENT_CONNECTION, null, size, data, null) != OK) return null
        val p = data.value ?: return null
        try {
            // WLAN_CONNECTION_ATTRIBUTES: isState, wlanConnectionMode, strProfileName WCHAR[256], ...
            return if (p.getInt(0) == STATE_CONNECTED) p.getWideString(8) else null
        } finally { api.WlanFreeMemory(p) }
    }
}
