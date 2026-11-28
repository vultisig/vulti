// DNS-SD for `_vulti._tcp` (docs/APP-PROTOCOL.md "Roles and transport") over
// JmDNS: the engine's HubFinder (find hosts to try) and Advertiser (be found,
// only while a QR is shown or a link is open). One JmDNS responder per app,
// on the interface that carries the default route (the Wi-Fi the phones are
// on), started on first use.
package com.vulti.desktop.core

import com.vulti.engine.Advertiser
import com.vulti.engine.HubCandidate
import com.vulti.engine.HubFinder
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo

object Mdns {
    const val TYPE = "_vulti._tcp.local."

    @Volatile private var jmdns: JmDNS? = null

    @Synchronized
    fun instance(): JmDNS = jmdns ?: JmDNS.create(localAddress(), "vulti").also { jmdns = it }

    /** Stop answering and close the responder (app exit). */
    @Synchronized
    fun close() {
        try { jmdns?.close() } catch (_: Exception) {}
        jmdns = null
    }

    /**
     * The address the system would send to the local network from: a UDP
     * "connect" picks the route without sending anything. Else the first
     * non-loopback IPv4 address that is up.
     */
    fun localAddress(): InetAddress {
        try {
            DatagramSocket().use { s ->
                s.connect(InetAddress.getByName("224.0.0.251"), 5353)
                val a = s.localAddress
                if (a is Inet4Address && !a.isAnyLocalAddress && !a.isLoopbackAddress) return a
            }
        } catch (_: Exception) {}
        return NetworkInterface.networkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.isVirtual }
            .flatMap { it.inetAddresses().toList() }
            .firstOrNull { it is Inet4Address && !it.isLinkLocalAddress } ?: InetAddress.getLocalHost()
    }
}

/**
 * Browses `_vulti._tcp` and returns every host seen within [waitMs] (asking
 * again until one shows up, up to [giveUpMs]). The engine tries each; a host
 * answers `error` for a session it does not own.
 */
class JmdnsHubFinder(private val waitMs: Long = 1500, private val giveUpMs: Long = 8000) : HubFinder {
    override fun find(): List<HubCandidate> {
        val end = System.currentTimeMillis() + giveUpMs
        val mdns = try { Mdns.instance() } catch (e: Exception) { return emptyList() }
        while (true) {
            val found = mdns.list(Mdns.TYPE, waitMs).flatMap { info ->
                val addrs = (info.inet4Addresses.toList() + info.inet6Addresses.toList())
                addrs.map { HubCandidate(info.name, InetSocketAddress(it, info.port)) }
            }.distinctBy { it.address }
            if (found.isNotEmpty() || System.currentTimeMillis() >= end) return found
        }
    }
}

/** One registration of this device as a host. Each engine run or host gets its own. */
class JmdnsAdvertiser : Advertiser {
    private var info: ServiceInfo? = null

    @Synchronized
    override fun start(name: String, port: Int) {
        stop()
        val i = ServiceInfo.create(Mdns.TYPE, name, port, "")
        try { Mdns.instance().registerService(i); info = i } catch (_: Exception) {}
    }

    @Synchronized
    override fun stop() {
        val i = info ?: return
        info = null
        try { Mdns.instance().unregisterService(i) } catch (_: Exception) {}
    }
}
