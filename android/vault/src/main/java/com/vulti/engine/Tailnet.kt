package com.vulti.engine

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket

/**
 * Reaching the vault's other devices over Tailscale (APP-PROTOCOL.md "Over
 * Tailscale"), as on the Mac and iPhone: each device sends its Tailscale
 * addresses during an unlock and keeps the others', an app's host listens
 * on [PORT] when it is free, and a guest that finds nothing over Bonjour
 * tries the scanned device's last known addresses.
 */
object Tailnet {
    const val PORT = 47823
    const val MAX_ADDRESSES = 4
    /** Tests only: what [addresses] returns instead of the real ones. */
    @Volatile var testAddresses: List<String>? = null

    /** This device's Tailscale addresses: on a tunnel interface, in Tailscale's ranges. */
    fun addresses(): List<String> = testAddresses ?: try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && (it.name.startsWith("tun") || it.name.startsWith("utun")) }
            .flatMap { it.inetAddresses.toList() }
            .mapNotNull { a -> a.hostAddress?.substringBefore('%')?.takeIf { isTailnet(it) } }
            .distinct().take(MAX_ADDRESSES)
    } catch (e: Exception) { emptyList() }

    /** 100.64.0.0/10 or fd7a:115c:a1e0::/48, as text. Only these are sent, kept or tried. */
    fun isTailnet(s: String): Boolean {
        val looksV4 = s.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))
        val looksV6 = s.contains(':') && s.matches(Regex("""[0-9a-fA-F:]+"""))
        if (!looksV4 && !looksV6) return false // never a name lookup
        val a = try { InetAddress.getByName(s) } catch (e: Exception) { return false }
        val b = a.address
        return when (a) {
            is Inet4Address -> (b[0].toInt() and 0xff) == 100 && (b[1].toInt() and 0xC0) == 64
            is Inet6Address -> b.take(6).map { it.toInt() and 0xff } == listOf(0xfd, 0x7a, 0x11, 0x5c, 0xa1, 0xe0)
            else -> false
        }
    }

    /** Received addresses: Tailscale ones only, at most [MAX_ADDRESSES]. */
    fun parse(any: Any?): List<String> =
        (any as? List<*>).orEmpty().mapNotNull { it as? String }.filter { isTailnet(it) }.distinct().take(MAX_ADDRESSES)

    /** Where to try a device at [addresses], named [name]. */
    fun hubs(addresses: List<String>, name: String): List<HubCandidate> =
        addresses.filter { isTailnet(it) }.map { HubCandidate(name, InetSocketAddress(InetAddress.getByName(it), PORT)) }

    /** The app's listener: [PORT] when free, else any port (Bonjour still finds it). */
    fun serverSocket(bind: InetAddress?): ServerSocket {
        if (bind == null) {
            try { return ServerSocket(PORT, 8) } catch (e: Exception) {}
        }
        return ServerSocket(0, 8, bind)
    }
}
