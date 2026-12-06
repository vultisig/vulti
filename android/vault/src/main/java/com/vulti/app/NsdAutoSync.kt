// Automatic sync on the local network (APP-PROTOCOL.md "Automatic sync"):
// `_vulti._tcp` with the TXT record auto=1, through NsdManager. The host side
// registers under the engine's random 16-hex instance name and nothing else;
// the guest side browses, resolves each instance and reports those with
// auto=1 (a QR host has no TXT record) until it is lost.
package com.vulti.app

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import com.vulti.engine.SyncAdvertiser
import com.vulti.engine.SyncBrowser
import com.vulti.engine.SyncInstance
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val TAG = "Vulti"
private const val SERVICE_TYPE = "_vulti._tcp"

/** TXT auto=1 on a resolved service. */
internal fun isAuto(info: NsdServiceInfo): Boolean =
    info.attributes["auto"]?.let { String(it, Charsets.UTF_8) } == "1"

class NsdSyncAdvertiser(context: Context) : SyncAdvertiser {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private var registration: NsdManager.RegistrationListener? = null

    @Synchronized
    override fun start(instance: String, port: Int) {
        stop()
        val info = NsdServiceInfo().apply {
            serviceName = instance
            serviceType = SERVICE_TYPE
            this.port = port
            setAttribute("auto", "1")
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {}
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) { Log.w(TAG, "auto: register failed: $errorCode") }
            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
        }
        registration = listener
        try { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) } catch (e: Exception) { registration = null; Log.w(TAG, "auto: register: ${e::class.java.simpleName}") }
    }

    @Synchronized
    override fun stop() {
        val l = registration ?: return
        registration = null
        try { nsd.unregisterService(l) } catch (e: Exception) { Log.w(TAG, "auto: unregister: ${e::class.java.simpleName}") }
    }
}

class NsdSyncBrowser(context: Context) : SyncBrowser {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private var discovery: NsdManager.DiscoveryListener? = null
    /** One resolution at a time (older NsdManager rejects concurrent resolves). */
    private var resolver = Executors.newSingleThreadExecutor()

    @Synchronized
    override fun start(found: (SyncInstance) -> Unit, lost: (String) -> Unit) {
        stop()
        val r = Executors.newSingleThreadExecutor()
        resolver = r
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { Log.w(TAG, "auto: discovery failed: $errorCode") }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceLost(service: NsdServiceInfo) { lost(service.serviceName) }
            private val queued = java.util.concurrent.atomic.AtomicInteger()
            override fun onServiceFound(service: NsdServiceInfo) {
                // The instance name is 16 hex characters; anything else is a QR host.
                if (!service.serviceName.matches(Regex("[0-9a-f]{16}"))) return
                val seenAt = System.currentTimeMillis()
                val ahead = queued.getAndIncrement()
                try {
                    r.execute {
                        val t0 = System.currentTimeMillis()
                        val address = resolve(service)
                        queued.decrementAndGet()
                        com.vulti.engine.SyncTrace.say { "nsd: ${service.serviceName.take(4)} ${if (address == null) "not resolved" else "resolved"} in ${System.currentTimeMillis() - t0} ms, after ${t0 - seenAt} ms behind $ahead other(s)" }
                        address?.let { found(SyncInstance(service.serviceName, it)) }
                    }
                } catch (_: Exception) { queued.decrementAndGet() }
            }
        }
        discovery = listener
        try { nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) } catch (e: Exception) { discovery = null; Log.w(TAG, "auto: discover: ${e::class.java.simpleName}") }
    }

    @Synchronized
    override fun stop() {
        val l = discovery ?: return
        discovery = null
        try { nsd.stopServiceDiscovery(l) } catch (_: Exception) {}
        resolver.shutdownNow()
    }

    /** The address of an auto=1 instance, or null (not one, or not resolved in time). */
    private fun resolve(service: NsdServiceInfo): InetSocketAddress? {
        val done = CountDownLatch(1)
        var out: InetSocketAddress? = null
        fun take(info: NsdServiceInfo, hosts: List<InetAddress>) {
            if (out != null || !isAuto(info)) { done.countDown(); return }
            // IPv4 first: link-local IPv6 needs a scope that resolution doesn't always carry.
            hosts.minByOrNull { if (it is Inet4Address) 0 else 1 }?.let { out = InetSocketAddress(it, info.port) }
            done.countDown()
        }
        if (Build.VERSION.SDK_INT >= 34) {
            val callback = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) { done.countDown() }
                override fun onServiceUpdated(info: NsdServiceInfo) { if (info.hostAddresses.isNotEmpty()) take(info, info.hostAddresses) }
                override fun onServiceLost() {}
                override fun onServiceInfoCallbackUnregistered() {}
            }
            try {
                nsd.registerServiceInfoCallback(service, Runnable::run, callback)
                done.await(5, TimeUnit.SECONDS)
            } catch (_: Exception) {
            } finally {
                try { nsd.unregisterServiceInfoCallback(callback) } catch (_: Exception) {}
            }
        } else {
            @Suppress("DEPRECATION")
            try {
                nsd.resolveService(service, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) { done.countDown() }
                    override fun onServiceResolved(info: NsdServiceInfo) {
                        @Suppress("DEPRECATION")
                        val h = info.host
                        if (h != null) take(info, listOf(h)) else done.countDown()
                    }
                })
                done.await(5, TimeUnit.SECONDS)
            } catch (_: Exception) {}
        }
        return out
    }
}
