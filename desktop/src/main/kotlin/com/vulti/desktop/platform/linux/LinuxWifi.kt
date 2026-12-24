// Wi-Fi Join on Linux: NetworkManager on the system bus, over dbus-java
// (as nmcli does, without putting the password on a command line, where
// /proc/<pid>/cmdline shows it to every user). A connection Vulti added
// before for the same network name is deleted, the new one added
// (Settings.AddConnection: NetworkManager keeps its password as it keeps
// nmcli's), then activated on the first Wi-Fi device and watched until it
// is up or failed. Polkit decides whether this user may add networks (the
// active desktop user normally may).
//
// "WPA" is joined as WPA-Personal (wpa-psk), WEP with its key (a 5 or 13
// character or 10 or 26 hex digit key, else a passphrase), "None" open.
//
// Unverified here (written on a Mac): every D-Bus call; the settings are
// tested in LinuxPureTest.
package com.vulti.desktop.platform.linux

import com.vulti.engine.tr
import com.vulti.desktop.platform.WifiJoin
import com.vulti.desktop.platform.WifiNetwork
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant

typealias NmSettings = Map<String, @JvmSuppressWildcards Map<String, @JvmSuppressWildcards Variant<*>>>

@DBusInterfaceName("org.freedesktop.NetworkManager")
interface NetworkManager : DBusInterface {
    fun GetDevices(): List<DBusPath>
    fun ActivateConnection(connection: DBusPath, device: DBusPath, specificObject: DBusPath): DBusPath
}

@DBusInterfaceName("org.freedesktop.NetworkManager.Settings")
interface NmSettingsService : DBusInterface {
    fun ListConnections(): List<DBusPath>
    fun AddConnection(connection: NmSettings): DBusPath
}

@DBusInterfaceName("org.freedesktop.NetworkManager.Settings.Connection")
interface NmConnection : DBusInterface {
    fun GetSettings(): NmSettings
    fun Delete()
}

/** The connection's settings, pure so they are tested anywhere. */
object NmWifi {
    const val COMMENT = "Added by Vulti"
    private val hexKey = Regex("^[0-9A-Fa-f]{10}$|^[0-9A-Fa-f]{26}$")

    fun settings(n: WifiNetwork, uuid: String = java.util.UUID.randomUUID().toString()): NmSettings {
        val out = linkedMapOf<String, Map<String, Variant<*>>>(
            "connection" to mapOf("id" to Variant(n.ssid), "uuid" to Variant(uuid), "type" to Variant("802-11-wireless")),
            "802-11-wireless" to buildMap {
                put("ssid", Variant(n.ssid.toByteArray(Charsets.UTF_8)))
                put("mode", Variant("infrastructure"))
                if (n.security != "None") put("security", Variant("802-11-wireless-security"))
            },
            "ipv4" to mapOf("method" to Variant("auto")),
            "ipv6" to mapOf("method" to Variant("auto")),
        )
        when (n.security) {
            "None" -> {}
            "WEP" -> out["802-11-wireless-security"] = mapOf(
                "key-mgmt" to Variant("none"),
                "wep-key0" to Variant(n.password),
                // 1: the key itself (ASCII or hex); 2: a passphrase hashed into one.
                "wep-key-type" to Variant(UInt32(if (n.password.length == 5 || n.password.length == 13 || hexKey.matches(n.password)) 1 else 2)),
            )
            else -> out["802-11-wireless-security"] = mapOf("key-mgmt" to Variant("wpa-psk"), "psk" to Variant(n.password))
        }
        return out
    }

    /** The network name a connection's settings are for, or null when not Wi-Fi. */
    fun ssidOf(s: NmSettings): String? = (s["802-11-wireless"]?.get("ssid")?.value as? ByteArray)?.toString(Charsets.UTF_8)
}

internal object LinuxWifi : WifiJoin {
    private const val NM = "org.freedesktop.NetworkManager"
    private const val DEVICE_WIFI = 2L
    private const val ACTIVATED = 2L
    private const val DEACTIVATED = 4L
    private const val WAIT_MS = 30_000L

    /** Whether NetworkManager is running, for showing Join at all. */
    val available: Boolean by lazy {
        try { DBusConnectionBuilder.forSystemBus().withShared(false).build().use { it.getRemoteObject(NM, "/org/freedesktop/NetworkManager", NetworkManager::class.java).GetDevices(); true } }
        catch (e: Throwable) { false }
    }

    override fun join(n: WifiNetwork): String? = try {
        DBusConnectionBuilder.forSystemBus().withShared(false).build().use { bus ->
            val nm = bus.getRemoteObject(NM, "/org/freedesktop/NetworkManager", NetworkManager::class.java)
            val device = nm.GetDevices().firstOrNull { d ->
                try {
                    bus.getRemoteObject(NM, d.path, Properties::class.java)
                        .Get<UInt32>("$NM.Device", "DeviceType").toLong() == DEVICE_WIFI
                } catch (e: Exception) { false }
            } ?: return tr("No Wi-Fi adapter")
            val settings = bus.getRemoteObject(NM, "/org/freedesktop/NetworkManager/Settings", NmSettingsService::class.java)
            // A second Join replaces the first (a changed password): the old one Vulti added for this name goes.
            for (c in settings.ListConnections()) {
                try {
                    val conn = bus.getRemoteObject(NM, c.path, NmConnection::class.java)
                    val s = conn.GetSettings()
                    if (NmWifi.ssidOf(s) == n.ssid && s["connection"]?.get("id")?.value == n.ssid) conn.Delete()
                } catch (e: Exception) {}
            }
            val path = settings.AddConnection(NmWifi.settings(n))
            val active = nm.ActivateConnection(path, device, DBusPath("/"))
            val props = bus.getRemoteObject(NM, active.path, Properties::class.java)
            val until = System.currentTimeMillis() + WAIT_MS
            while (System.currentTimeMillis() < until) {
                Thread.sleep(500)
                val state = try { props.Get<UInt32>("$NM.Connection.Active", "State").toLong() } catch (e: Exception) { DEACTIVATED }
                if (state == ACTIVATED) return null
                if (state == DEACTIVATED) return tr("it did not connect")
            }
            tr("it did not connect in time")
        }
    } catch (e: org.freedesktop.dbus.exceptions.DBusExecutionException) {
        // NetworkManager's own reason ("Insufficient privileges", "802-11-wireless-security.psk: property is invalid").
        e.message?.take(200) ?: tr("NetworkManager refused it")
    } catch (e: Exception) {
        tr("NetworkManager is not available")
    }
}
