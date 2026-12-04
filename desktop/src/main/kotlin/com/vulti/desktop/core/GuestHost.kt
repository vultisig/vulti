// The host side of setup and Rename vault as this computer runs them, where
// it shows one code after another and keeps the other devices'
// connections open (docs/APP-PROTOCOL.md). Unlock and Add device are hosted
// by the engine (Engine.host, Engine.addDevice); this is the same machinery
// (listen, advertise, check `hello` against the code shown now, a pump
// thread per guest that relays the peer link) for the other two. Over tailcat
// too (APP-PROTOCOL.md "Over tailcat"): it also listens inside the tunnel on
// Tailcat.QR_PORT, and a pair code carries this computer's address.
//
// Threading: one run per GuestHost, on one worker thread; cancel() and
// close() may be called from any thread.
package com.vulti.desktop.core

import com.vulti.engine.Advertiser
import com.vulti.engine.B64
import com.vulti.engine.Channel
import com.vulti.engine.FrameConnection
import com.vulti.engine.JsonObject
import com.vulti.engine.ProtocolException
import com.vulti.engine.RemoteError
import com.vulti.engine.Tailcat
import com.vulti.engine.TailcatNode
import com.vulti.engine.bytes
import com.vulti.engine.hex
import com.vulti.engine.int
import com.vulti.engine.obj
import com.vulti.engine.type
import uniffi.vulti_ffi.IdentityKeyProvider
import uniffi.vulti_ffi.SecureSession
import uniffi.vulti_ffi.SessionInitiator
import uniffi.vulti_ffi.SessionPurpose
import uniffi.vulti_ffi.VultiException
import uniffi.vulti_ffi.qrWithTailcat
import uniffi.vulti_ffi.qrWithVault
import uniffi.vulti_ffi.readOffer
import java.io.EOFException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/** The user (or the app closing) stopped the run. */
class CancelledException : ProtocolException("cancelled")

class GuestHost(
    private val identity: IdentityKeyProvider,
    private val advertiser: Advertiser,
    /** This device's name: the advertised service name. */
    private val myName: String,
    private val bindAddress: InetAddress? = null,
    private val helloTimeoutMs: Int = 15_000,
    /** This computer on tailcat, or null (off, or no library). */
    private val tailcat: TailcatNode? = null,
) : AutoCloseable {
    private object Cancel
    /** close(): the thread [serve] started ends. */
    private object Stop
    private class Accepted(val conn: FrameConnection, val session: SecureSession)
    private class HostFailed(val reason: String)
    private class GuestMsg(val guest: Guest, val m: JsonObject)
    private class GuestFailed(val guest: Guest, val error: Throwable)
    private class Offered(val initiator: SessionInitiator, val sid: String, val allowed: List<ByteArray>?) {
        var taken = false
    }

    private val events = LinkedBlockingQueue<Any>()
    private val held = ArrayDeque<GuestMsg>()
    val guests = CopyOnWriteArrayList<Guest>()
    @Volatile private var server: ServerSocket? = null
    @Volatile private var tunnel: AutoCloseable? = null
    @Volatile private var advertising = false
    @Volatile private var offered: Offered? = null
    @Volatile var cancelled = false
        private set

    /** One phone's open session. Its pump thread relays `relay` frames once [relayTo] is set. */
    inner class Guest(val conn: FrameConnection, val session: SecureSession) {
        private val inbox = LinkedBlockingQueue<Any>()
        private val channel = Channel(conn, session, inbox)
        @Volatile var id = 0
        @Volatile var relayTo: Guest? = null
        val peerIdentity: ByteArray get() = session.peerIdentity()

        fun send(m: JsonObject) = channel.send(m)

        internal fun start() {
            channel.startReader()
            thread(name = "vulti-guest", isDaemon = true) {
                while (true) {
                    val e = inbox.take()
                    if (e is Channel.Closed) { events.put(GuestFailed(this, e.error)); return@thread }
                    if (e !is Channel.Frame) continue
                    try {
                        val m = channel.unwrap(e.frame) ?: continue
                        val to = relayTo
                        if (m.type == "relay" && to != null) {
                            if (m.int("to") != to.id) throw ProtocolException("relay to unexpected device")
                            // Forwarded without reading `m` (setup steps 5-9).
                            to.send(mapOf("t" to "relay", "from" to id, "m" to m.obj("m")))
                        } else events.put(GuestMsg(this, m))
                    } catch (t: Throwable) {
                        events.put(GuestFailed(this, t)); return@thread
                    }
                }
            }
        }
    }

    /** Listen on a free port and advertise; each `hello` is checked against the code shown now. */
    fun listen() {
        val srv = ServerSocket(0, 8, bindAddress)
        server = srv
        advertiser.start(myName, srv.localPort)
        advertising = true
        thread(name = "vulti-accept", isDaemon = true) {
            while (!srv.isClosed) {
                val socket = try { srv.accept() } catch (_: Exception) { break }
                socket.tcpNoDelay = true
                thread(name = "vulti-hello", isDaemon = true) { hello(FrameConnection(socket)) }
            }
        }
        // A connection over tailcat is handled the same way.
        tunnel = try { tailcat?.serve(Tailcat.QR_PORT, ::hello) } catch (_: Exception) { null }
    }

    /** The tailcat addresses this host knows (its own as [me] included), as a `tcs` field, or nothing. */
    fun tcsField(known: Map<Int, String>, me: Int): Map<String, Any?> {
        val all = known + (tailcat?.address()?.let { mapOf(me to it) } ?: emptyMap())
        return if (all.isEmpty()) emptyMap() else mapOf("tcs" to Tailcat.wire(all))
    }

    private fun hello(c: FrameConnection) {
        try {
            c.setReadTimeout(helloTimeoutMs)
            val hello = c.receive()
            val o = offered
            val mine = o != null && hello.type == "hello" && hello["sid"] == o.sid &&
                synchronized(o) { if (o.taken) false else { o.taken = true; true } }
            if (!mine) {
                c.send(mapOf("t" to "error", "reason" to "unknown session")); c.close()
                return
            }
            val result = try {
                o.initiator.finish(hello.bytes("response"), o.allowed)
            } catch (e: VultiException) {
                c.send(mapOf("t" to "error", "reason" to "unknown device")); c.close()
                events.put(HostFailed(if (e is VultiException.UnknownDevice) "unknown device" else "handshake failed"))
                return
            }
            c.send(mapOf("t" to "finish", "finish" to B64.encode(result.finishMessage)))
            c.setReadTimeout(0)
            events.put(Accepted(c, result.session))
        } catch (_: Exception) {
            c.close()
        }
    }

    /**
     * A new code for [purpose] (the one a guest may answer now); returns the
     * QR, which carries [vaultName] and this computer's tailcat address
     * when it has one.
     */
    fun offer(purpose: SessionPurpose, allowed: List<ByteArray>?, vaultName: String): String {
        val initiator = SessionInitiator(purpose, identity)
        offered = Offered(initiator, hex(readOffer(initiator.qr()).sessionId), allowed)
        val address = tailcat?.address(waitMs = 5_000)
        if (address != null) try { return qrWithTailcat(initiator.qr(), vaultName, address) } catch (_: VultiException) {}
        return qrWithVault(initiator.qr(), vaultName)
    }

    /** Stop listening and advertising (no code is shown any more). Open sessions stay. */
    fun stopListening() {
        offered = null
        try { server?.close() } catch (_: Exception) {}
        try { tunnel?.close() } catch (_: Exception) {}
        tunnel = null
        if (advertising) { advertising = false; try { advertiser.stop() } catch (_: Exception) {} }
    }

    private fun guestError(e: Throwable): Throwable = when {
        e is RemoteError || e is ProtocolException -> e
        e is EOFException || e is SocketException -> ProtocolException("connection closed")
        else -> e
    }

    /** Waits for a guest to answer the code shown. A guest already connected that drops ends the wait. */
    fun accept(): Guest {
        while (true) {
            when (val e = events.take()) {
                is Accepted -> {
                    offered = null
                    return Guest(e.conn, e.session).also { guests.add(it); it.start() }
                }
                is HostFailed -> throw ProtocolException(e.reason)
                is GuestFailed -> throw guestError(e.error)
                is GuestMsg -> held.addLast(e)
                Cancel -> throw CancelledException()
                else -> {}
            }
        }
    }

    /**
     * The next message of [type] from [g]. Either guest failing, or Cancel
     * (while [cancellable]), ends the run.
     */
    fun expect(g: Guest, type: String, cancellable: Boolean = true): JsonObject {
        val i = held.indexOfFirst { it.guest === g && it.m.type == type }
        if (i >= 0) return held.removeAt(i).m
        while (true) {
            when (val e = events.take()) {
                is GuestMsg -> if (e.guest === g && e.m.type == type) return e.m else held.addLast(e)
                is GuestFailed -> throw guestError(e.error)
                is HostFailed -> {} // a stray scan of a code no longer shown
                Cancel -> if (cancellable) throw CancelledException()
                else -> {}
            }
        }
    }

    /**
     * After the run, while the connections stay open (APP-PROTOCOL.md "The
     * picture on every device"): every guest's messages, held ones first, go
     * to [onMessage], and a guest whose connection closed is dropped and goes
     * to [onClosed], on one thread of its own, until [close].
     */
    fun serve(onMessage: (Guest, JsonObject) -> Unit, onClosed: (Guest) -> Unit) {
        val early = held.toList().also { held.clear() }
        thread(name = "vulti-guests", isDaemon = true) {
            for (h in early) try { onMessage(h.guest, h.m) } catch (_: Exception) {}
            while (true) {
                when (val e = events.take()) {
                    is GuestMsg -> try { onMessage(e.guest, e.m) } catch (_: Exception) {}
                    is GuestFailed -> { guests.remove(e.guest); try { onClosed(e.guest) } catch (_: Exception) {} }
                    Stop -> return@thread
                    else -> {}
                }
            }
        }
    }

    fun cancel() {
        cancelled = true
        events.put(Cancel)
    }

    /** Best effort: tell every guest why, then close. */
    fun fail(reason: String) {
        for (g in guests) {
            try { g.send(mapOf("t" to "error", "reason" to reason)) } catch (_: Exception) {}
            g.conn.close()
        }
    }

    override fun close() {
        stopListening()
        guests.forEach { it.conn.close() }
        events.put(Stop)
    }
}
