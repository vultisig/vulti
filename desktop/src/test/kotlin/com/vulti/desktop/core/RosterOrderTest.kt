package com.vulti.desktop.core

import com.vulti.engine.FrameConnection
import com.vulti.engine.Outcome
import java.io.DataOutputStream
import java.net.InetAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The guest with the lower id opens the peer link as soon as it has the
 * `roster` (APP-PROTOCOL.md, setup step 5), through the host. The other guest
 * must have its `roster` by then, however long the host takes between the
 * two: here the host stops for a moment right after the first guest's.
 */
class RosterOrderTest : LoopbackHarness() {
    /** The host's next frame to this guest is sent, and then the host's thread stands still for a while. */
    private fun stopAfterNextFrame(guest: Any) {
        val conn = guest.javaClass.getDeclaredField("conn").apply { isAccessible = true }.get(guest) as FrameConnection
        val field = FrameConnection::class.java.getDeclaredField("output").apply { isAccessible = true }
        val once = AtomicBoolean(true)
        field.set(conn, object : DataOutputStream(field.get(conn) as DataOutputStream) {
            override fun flush() { super.flush(); if (once.getAndSet(false)) Thread.sleep(500) }
        })
    }

    /** The first guest of the run [host]'s engine is in. */
    private fun firstGuest(host: Phone): Any {
        val run = host.engine.javaClass.getDeclaredField("run").apply { isAccessible = true }.get(host.engine)
        return (run.javaClass.getDeclaredField("guests").apply { isAccessible = true }.get(run) as List<*>).first()!!
    }

    private fun phoneSetup(a: Phone, b: Phone, c: Phone, stop: Boolean): Triple<Outcome, Outcome, Outcome> {
        val host = a.hostSetup("home", 3)
        val qb = b.scan(a.setupQrs.next())
        val second = a.setupQrs.next()
        if (stop) stopAfterNextFrame(firstGuest(a))
        val qc = c.scan(second)
        return Triple(host.next(), qb.next(), qc.next())
    }

    @Test fun setupHostedByTheDesktop() {
        val h = phone("Test PC"); val b = phone("Pixel A"); val c = phone("Pixel B")
        h.key.authorize(60_000)
        val codes = LinkedBlockingQueue<String>()
        GuestHost(h.identity, net.advertiser(), h.name, InetAddress.getLoopbackAddress()).use { host ->
            val made = LinkedBlockingQueue<Any>()
            thread(isDaemon = true) {
                made.put(try {
                    SetupHost(h.identity, h.vaults, host, object : SetupListener { override fun onSetupQr(phone: Int, qr: String) { codes.put(qr) } }, h.name)
                        .run(h.vaults.locate("home"))
                } catch (e: Throwable) { e })
            }
            val qb = b.scan(codes.next())
            val second = codes.next()
            stopAfterNextFrame(host.guests.first())
            val qc = c.scan(second)
            val got = Triple(made.next(), qb.next(), qc.next())
            assertTrue(got.first is SetupHost.Created && got.second is Outcome.SetupDone && got.third is Outcome.SetupDone, "$got")
        }
    }

    @Test fun setupHostedByAPhone() {
        val got = phoneSetup(phone("Pixel A"), phone("Pixel B"), phone("Pixel C"), stop = true)
        assertTrue(got.first is Outcome.SetupHosted && got.second is Outcome.SetupDone && got.third is Outcome.SetupDone, "$got")
    }

    @Test fun addDeviceHostedByAPhone() {
        val a = phone("Pixel A"); val b = phone("Pixel B"); val c = phone("Pixel C"); val new = phone("Pixel D")
        val (made, sb, sc) = phoneSetup(a, b, c, stop = false)
        (made as Outcome.SetupHosted).vault.lock()
        listOf(sb, sc).forEach { (it as Outcome.SetupDone).vault!!.lock() }
        // C (3) is lost: B (2), the lower id, opens the peer link with the new device (3).
        val host = a.addDevice("home")
        val qb = b.scan(a.addQrs.next().second)
        val second = a.addQrs.next().second
        stopAfterNextFrame(firstGuest(a))
        val qn = new.scan(second)
        val got = Triple(host.next(), qb.next(), qn.next())
        assertTrue(got.first is Outcome.AddedDevice && got.second is Outcome.Added && got.third is Outcome.AddedHere, "$got")
    }
}
