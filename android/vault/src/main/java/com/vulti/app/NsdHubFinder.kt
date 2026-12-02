// Browses for `_vulti._tcp` hubs with NsdManager and resolves them to
// addresses. Blocking; call from a worker thread.
package com.vulti.app

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import com.vulti.engine.HubCandidate
import com.vulti.engine.HubFinder
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val TAG = "Vulti"
private const val SERVICE_TYPE = "_vulti._tcp"
/** The instance name an automatic-sync host advertises under (AutoSync: 8 random bytes in hex). */
private val AUTO_NAME = Regex("[0-9a-f]{16}")

class NsdHubFinder(
    context: Context,
    /** Give up after this long with nothing found. */
    private val timeoutMs: Long = 10_000,
    /** After the first hub resolves, wait this long for others. */
    private val graceMs: Long = 1_500,
) : HubFinder {
    private val nsd = context.getSystemService(NsdManager::class.java)

    override fun find(): List<HubCandidate> = discover(null)

    /** Each host as it resolves, with no wait for the others: until [each] answers false, or [timeoutMs]. */
    override fun findEach(each: (HubCandidate) -> Boolean) { discover(each) }

    private fun discover(each: ((HubCandidate) -> Boolean)?): List<HubCandidate> {
        val results = LinkedHashMap<String, HubCandidate>()
        var stopped = false
        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN") // wait / notifyAll
        val lock = Object()
        var firstAt = 0L
        val resolver = Executors.newSingleThreadExecutor()

        fun add(name: String, hosts: List<InetAddress>, port: Int) {
            synchronized(lock) {
                // IPv4 first: link-local IPv6 needs a scope that resolution doesn't always carry.
                for (h in hosts.sortedBy { if (it is Inet4Address) 0 else 1 }) {
                    val c = HubCandidate(name, InetSocketAddress(h, port))
                    if (results.putIfAbsent("${h.hostAddress}:$port", c) == null && each != null && !stopped && !each(c)) stopped = true
                }
                if (firstAt == 0L && results.isNotEmpty()) firstAt = System.currentTimeMillis()
                lock.notifyAll()
            }
        }

        val discovery = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "NSD discovery failed: $errorCode")
                synchronized(lock) { lock.notifyAll() }
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceLost(service: NsdServiceInfo) {}
            override fun onServiceFound(service: NsdServiceInfo) {
                // An automatic-sync host (a random 16-hex name, TXT auto=1) never shows a code: not worth a
                // resolve, which runs one at a time and can take seconds, delaying the one being looked for.
                if (AUTO_NAME.matches(service.serviceName)) return
                resolver.execute { resolve(service)?.let { (hosts, port) -> add(service.serviceName, hosts, port) } }
            }
        }

        nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discovery)
        val start = System.currentTimeMillis()
        try {
            synchronized(lock) {
                while (true) {
                    val now = System.currentTimeMillis()
                    val deadline = if (firstAt != 0L && each == null) firstAt + graceMs else start + timeoutMs
                    if (stopped || now >= deadline) break
                    lock.wait(deadline - now)
                }
                return results.values.toList()
            }
        } finally {
            try { nsd.stopServiceDiscovery(discovery) } catch (_: Exception) {}
            resolver.shutdownNow()
        }
    }

    /** One resolution at a time (older NsdManager rejects concurrent resolves). */
    private fun resolve(service: NsdServiceInfo): Pair<List<InetAddress>, Int>? {
        val done = CountDownLatch(1)
        var out: Pair<List<InetAddress>, Int>? = null
        if (Build.VERSION.SDK_INT >= 34) {
            val callback = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) { done.countDown() }
                override fun onServiceUpdated(info: NsdServiceInfo) {
                    // An automatic-sync host (TXT auto=1) never owns a QR's session.
                    if (isAuto(info)) { done.countDown(); return }
                    if (info.hostAddresses.isNotEmpty() && out == null) {
                        out = info.hostAddresses to info.port
                        done.countDown()
                    }
                }
                override fun onServiceLost() {}
                override fun onServiceInfoCallbackUnregistered() {}
            }
            nsd.registerServiceInfoCallback(service, Runnable::run, callback)
            done.await(5, TimeUnit.SECONDS)
            try { nsd.unregisterServiceInfoCallback(callback) } catch (_: Exception) {}
        } else {
            @Suppress("DEPRECATION")
            nsd.resolveService(service, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "NSD resolve failed: $errorCode"); done.countDown()
                }
                override fun onServiceResolved(info: NsdServiceInfo) {
                    @Suppress("DEPRECATION")
                    if (!isAuto(info)) info.host?.let { out = listOf(it) to info.port }
                    done.countDown()
                }
            })
            done.await(5, TimeUnit.SECONDS)
        }
        return out
    }
}
