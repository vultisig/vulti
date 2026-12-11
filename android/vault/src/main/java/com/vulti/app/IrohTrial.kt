package com.vulti.app

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import com.vulti.engine.Iroh
import com.vulti.engine.NetTrial
import com.vulti.engine.TailcatNode

/**
 * iroh beside tailcat, on trial (APP-PROTOCOL.md "Over iroh"): the phone's
 * switch, its count of which of the two connected first, and what the
 * library needs from Android. All of it is this phone's own, in its
 * settings: nothing here is in a vault or synced.
 */
object IrohTrial {
    private const val OFF = "net.iroh.off"

    private fun prefs(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /**
     * Once, when the app's process starts, before anything connects: the
     * switch as it was left (a change takes effect here, at the next start),
     * where the count is kept, and the library's view of the network.
     */
    fun start(app: Application) {
        val p = prefs(app)
        Iroh.off = p.getBoolean(OFF, false)
        NetTrial.counts = object : NetTrial.Counts {
            override fun get(key: String): Int = p.getInt(key, 0)
            @Synchronized override fun add(key: String) { p.edit().putInt(key, p.getInt(key, 0) + 1).apply() }
            @Synchronized override fun clear(keys: List<String>) { p.edit().apply { keys.forEach { remove(it) } }.apply() }
        }
        if (Iroh.off) return
        // The name servers of the phone's current network are read through this context.
        Iroh.androidInit(app)
        // iroh does not watch the network itself on Android: it is told when the phone moves to another one.
        try {
            app.getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = TailcatNode.networkChanged()
                override fun onLost(network: Network) = TailcatNode.networkChanged()
                override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = TailcatNode.networkChanged()
            })
        } catch (_: Exception) {}
    }

    /** The library is in this build: Settings shows the section. */
    val built: Boolean get() = Iroh.available

    /** Settings, "Use iroh as well as tailcat": on by default, on this phone only. */
    fun on(c: Context): Boolean = !prefs(c).getBoolean(OFF, false)

    fun setOn(c: Context, on: Boolean) = prefs(c).edit().putBoolean(OFF, !on).apply()

    /** The two count lines under the switch. */
    fun lines(): List<String> = listOf(NetTrial.line(NetTrial.Way.IROH), NetTrial.line(NetTrial.Way.TAILCAT))
}
