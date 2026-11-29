// DNS-SD for `_vulti._tcp` (docs/APP-PROTOCOL.md "Roles and transport") over
// JmDNS: the engine's HubFinder (find hosts to try) and Advertiser (be found,
// only while a QR is shown or a link is open), and for automatic sync
// ("Automatic sync") its SyncAdvertiser (TXT auto=1 under a random 16-hex
// instance name, while the vault is unlocked) and SyncBrowser. A QR session's
// finder skips auto=1 instances: they never own a QR's session. One JmDNS
// responder per app, on the interface that carries the default route (the
// Wi-Fi the phones are on), started on first use.
package com.vulti.desktop.core

import com.vulti.engine.Advertiser
import com.vulti.engine.HubCandidate
import com.vulti.engine.HubFinder
import com.vulti.engine.SyncAdvertiser
import com.vulti.engine.SyncBrowser
import com.vulti.engine.SyncInstance
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener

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
            // An automatic-sync host (TXT auto=1) never owns a QR's session.
            val found = mdns.list(Mdns.TYPE, waitMs).filter { !isAuto(it) }.flatMap { info ->
                val addrs = (info.inet4Addresses.toList() + info.inet6Addresses.toList())
                addrs.map { HubCandidate(info.name, InetSocketAddress(it, info.port)) }
            }.distinctBy { it.address }
            if (found.isNotEmpty() || System.currentTimeMillis() >= end) return found
        }
    }
}

/** TXT auto=1: an automatic-sync host (a QR host has no TXT record). */
internal fun isAuto(info: ServiceInfo): Boolean = try { info.getPropertyString("auto") == "1" } catch (_: Exception) { false }

/** An automatic-sync instance name: 16 lowercase hex characters. */
internal fun isAutoName(name: String): Boolean = name.length == 16 && name.all { it in '0'..'9' || it in 'a'..'f' }

/** Where an instance listens: IPv4 first (link-local IPv6 needs a scope that resolution does not always carry). */
internal fun addressOf(info: ServiceInfo): InetSocketAddress? =
    (info.inet4Addresses.toList() + info.inet6Addresses.toList()).firstOrNull()?.let { InetSocketAddress(it, info.port) }

/** Automatic sync, host: `_vulti._tcp` under the engine's instance name, TXT auto=1 and nothing else. */
class JmdnsSyncAdvertiser : SyncAdvertiser {
    private var info: ServiceInfo? = null

    @Synchronized
    override fun start(instance: String, port: Int) {
        stop()
        val i = ServiceInfo.create(Mdns.TYPE, instance, port, 0, 0, mapOf("auto" to "1"))
        try { Mdns.instance().registerService(i); info = i } catch (_: Exception) {}
    }

    @Synchronized
    override fun stop() {
        val i = info ?: return
        info = null
        try { Mdns.instance().unregisterService(i) } catch (_: Exception) {}
    }
}

/** Automatic sync, guest: every auto=1 instance as it is resolved, and its going away. */
class JmdnsSyncBrowser : SyncBrowser {
    private var listener: ServiceListener? = null

    @Synchronized
    override fun start(found: (SyncInstance) -> Unit, lost: (String) -> Unit) {
        stop()
        val mdns = try { Mdns.instance() } catch (_: Exception) { return }
        val l = object : ServiceListener {
            override fun serviceAdded(event: ServiceEvent) {
                // The instance name is 16 hex characters; anything else is a QR host.
                if (isAutoName(event.name)) try { mdns.requestServiceInfo(event.type, event.name, 5_000) } catch (_: Exception) {}
            }
            override fun serviceRemoved(event: ServiceEvent) { if (isAutoName(event.name)) lost(event.name) }
            override fun serviceResolved(event: ServiceEvent) {
                val info = event.info ?: return
                if (!isAutoName(event.name) || !isAuto(info)) return
                addressOf(info)?.let { found(SyncInstance(event.name, it)) }
            }
        }
        listener = l
        try { mdns.addServiceListener(Mdns.TYPE, l) } catch (_: Exception) { listener = null }
    }

    @Synchronized
    override fun stop() {
        val l = listener ?: return
        listener = null
        try { Mdns.instance().removeServiceListener(Mdns.TYPE, l) } catch (_: Exception) {}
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
