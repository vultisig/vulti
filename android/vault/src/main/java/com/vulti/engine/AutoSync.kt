// Automatic sync on the local network, with no QR (APP-PROTOCOL.md
// "Automatic sync"). Plain Kotlin: no Android imports, so the desktop app and
// the loopback test compile it unchanged.
//
// Host: while a vault is unlocked and the app is in the foreground, listen on
// a port of its own and advertise it (SyncAdvertiser: `_vulti._tcp`, TXT
// auto=1, a new random instance name each time). Per connection the host
// speaks first with a plain `offer` carrying a new SessionInitiator(sync);
// both sides pin. After `sync_hello` the session becomes a link (the guest is
// an unlocked device of the same vault), a device session (a locked device of
// the vault: its locked saves come in, a device package goes out, and again
// whenever the entries change) or a member session (share_hello /
// share_package / share_done with no question, and again whenever what is
// shared changes). A guest of another vault, or any guest while this is the
// decoy vault, gets `sync_none`.
//
// Guest: while the app is in the foreground and the device has a main vault
// or a membership, every auto=1 instance it sees (SyncBrowser) is connected to
// once per appearance. Nothing is ever shown and nothing is ever asked: a
// locked device stores the device package beside its main vault and a member
// the sealed share package; the next Get opens either (QuickTier.useWaiting).
//
// A QR session comes first: while [AutoSync.paused] is set the host refuses
// new connections and the guest waits before connecting.
//
// Threading: every call may come from any thread. Each connection runs on its
// own daemon thread; listener calls come from those threads.
package com.vulti.engine

import uniffi.vulti_ffi.*
import java.net.ServerSocket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** What automatic sync tells the app. Never a prompt, a sound or a notification. */
interface AutoSyncListener {
    /**
     * A link with another unlocked device of this vault, made by automatic
     * sync (either side). Add listeners here, on the calling thread: the link
     * starts as soon as this returns.
     */
    fun onLink(link: Link) {}
    /** A locked device of the vault got a device package, or was told nothing changed: "Synced <time>". */
    fun onDeviceSynced(atMs: Long) {}
    /** A member got a share package: "Updated <time>", whether or not anything changed. */
    fun onMemberUpdated(atMs: Long) {}
    /** A member was told `share_removed` and has left (Vaults.leave). */
    fun onNoLongerShared() {}
}

class AutoSync(
    private val identity: IdentityKeyProvider,
    private val vaults: Vaults,
    private val advertiser: SyncAdvertiser,
    private val browser: SyncBrowser,
    /** This device's user-visible name: `from` of the share packages it makes, and `name` in `share_hello`. */
    private val myName: String,
    private val listener: AutoSyncListener,
    private val config: EngineConfig = EngineConfig(),
    /** The public half (X9.63) of the quick device key: what a device package for this device is sealed to. */
    private val deviceKey: (() -> ByteArray)? = null,
) {
    private val lock = Any()
    @Volatile private var running = false
    @Volatile private var session: VaultSession? = null
    private var hosting: Hosting? = null
    private var browsing = false
    /** Instances seen in their current appearance. */
    private val seen = HashSet<String>()
    /** Bumped at every change of state: guest connections of an older one end. */
    @Volatile private var generation = 0
    /** Ways to end the guest connections now open. */
    private val guestEnds = CopyOnWriteArrayList<() -> Unit>()
    /** Links with another unlocked device, by its id: at most one each (the QR link included). */
    private val linked = ConcurrentHashMap<Int, Any>()
    /** Every link this made, to say `bye` at lock or in the background. */
    private val links = CopyOnWriteArrayList<Link>()
    /** Host: per device key (hex), the `seq` and entries of the device package last sent to it. */
    private val sent = ConcurrentHashMap<String, Pair<Long, List<Entry>>>()

    /**
     * A QR session (pair, unlock, reshare, share) is on screen or running:
     * new automatic connections are refused (host) or wait (guest). Sessions
     * already open go on.
     */
    @Volatile var paused = false

    /** Where to say what happened (no names, keys or vault data): the app's log, or a test. */
    @Volatile var log: ((String) -> Unit)? = null
    private fun note(what: String) { try { log?.invoke(what) } catch (_: Exception) {} }

    /** The instance name advertised now, or null. */
    @Volatile var instance: String? = null
        private set

    /** The app came to the foreground. */
    fun start() { running = true; refresh(restart = false) }

    /** The app went to the background (or closes): every automatic session ends with `bye`. */
    fun stop() { running = false; refresh(restart = true) }

    /**
     * The unlocked vault changed: [unlocked] is it (null: locked), [link] the
     * link the QR unlock made, if any. Automatic sessions start over in the
     * new role: hosting starts or stops, and every instance is seen again.
     */
    fun setUnlocked(unlocked: VaultSession?, link: Link? = null) {
        synchronized(lock) {
            session = unlocked
            if (unlocked == null) { linked.clear(); sent.clear() }
            links.forEach { it.bye() }
            links.clear()
            if (link != null && link.peerId != 0 && link.linked) {
                linked[link.peerId] = link
                link.listeners.add(object : LinkListener {
                    override fun onLinkState(linked: Boolean, peerName: String, syncedAtMs: Long) {
                        if (!linked) this@AutoSync.linked.remove(link.peerId, link)
                    }
                })
            }
        }
        refresh(restart = true)
    }

    /** Re-read what the device has (a membership or main vault appeared or went) and browse or not accordingly. */
    fun refresh() = refresh(restart = false)

    private fun refresh(restart: Boolean) {
        synchronized(lock) {
            if (restart) generation++
            val s = session?.takeIf { !it.isLocked }
            val wantHost = running && s != null
            if (!wantHost || hosting?.session !== s) {
                hosting?.stop(); hosting = null
            }
            if (wantHost && hosting == null) hosting = Hosting(s!!).also { it.start() }
            val wantBrowse = running && (s != null || hasOwnOrMembership())
            if (restart || !wantBrowse) {
                guestEnds.forEach { try { it() } catch (_: Exception) {} }
                guestEnds.clear()
            }
            if (browsing && (restart || !wantBrowse)) {
                try { browser.stop() } catch (_: Exception) {}
                browsing = false
                seen.clear()
            }
            if (wantBrowse && !browsing) {
                browsing = true
                try { browser.start(::found, ::lost) } catch (_: Exception) { browsing = false }
            }
            if (!running) { links.forEach { it.bye() }; links.clear() }
        }
    }

    private fun hasOwnOrMembership(): Boolean = try { vaults.hasMain() || vaults.isMember() } catch (_: Exception) { false }

    private fun found(inst: SyncInstance) {
        val gen: Int
        synchronized(lock) {
            if (!running || !browsing || inst.name == instance || !seen.add(inst.name)) return
            gen = generation
        }
        thread(name = "vulti-auto-guest", isDaemon = true) {
            try { guest(inst, gen) } catch (t: Throwable) { note("guest: ${t::class.java.simpleName}") }
        }
    }

    private fun lost(name: String) { synchronized(lock) { seen.remove(name) } }

    /** Sees [inst] again after [delayMs], unless it went away or the role changed meanwhile. */
    private fun retryLater(inst: SyncInstance, gen: Int, delayMs: Long = config.autoRetryMs) {
        thread(name = "vulti-auto-retry", isDaemon = true) {
            Thread.sleep(delayMs)
            synchronized(lock) {
                if (!running || gen != generation || !seen.remove(inst.name)) return@thread
            }
            found(inst)
        }
    }

    private fun claim(id: Int, token: Any): Boolean = linked.putIfAbsent(id, token) == null

    private fun peerName(state: VaultState?, id: Int): String = state?.names?.get(id)?.takeIf { it.isNotBlank() } ?: roleName(id)

    // ----------------------------------------------------------------- host

    /** P for the host: the other two devices of the vault, and every phone member's identity. */
    private fun hostPinned(s: VaultSession): List<ByteArray> {
        val state = s.slot.state ?: return emptyList()
        val members = try { s.sharedState().members } catch (_: Exception) { emptyList() }
        return state.others() + members.filter { it.kind == "phone" && it.identity.size == 65 }.map { it.identity }
    }

    private inner class Hosting(val session: VaultSession) {
        private val server = ServerSocket(0, 8, config.bindAddress)
        private val name = hex(ByteArray(8).also { SecureRandom().nextBytes(it) })
        private val conns = CopyOnWriteArrayList<Conn>()
        @Volatile private var stopped = false

        fun start() {
            instance = name
            try { advertiser.start(name, server.localPort) } catch (_: Exception) {}
            thread(name = "vulti-auto-accept", isDaemon = true) {
                while (!server.isClosed) {
                    val socket = try { server.accept() } catch (_: Exception) { break }
                    socket.tcpNoDelay = true
                    thread(name = "vulti-auto-host", isDaemon = true) {
                        val c = FrameConnection(socket)
                        try { serve(c) } catch (t: Throwable) { note("host: ${t::class.java.simpleName}"); c.close() }
                    }
                }
            }
        }

        fun stop() {
            stopped = true
            try { server.close() } catch (_: Exception) {}
            try { advertiser.stop() } catch (_: Exception) {}
            if (instance == name) instance = null
            conns.forEach { it.end() }
        }

        private fun serve(c: FrameConnection) {
            // A QR session comes first.
            if (paused || stopped || session.isLocked) { c.close(); return }
            val initiator = SessionInitiator(SessionPurpose.SYNC, identity)
            val qr = initiator.qr()
            val sid = hex(readOffer(qr).sessionId)
            c.send(mapOf("t" to "offer", "qr" to qr))
            c.setReadTimeout(config.helloTimeoutMs)
            val hello = c.receive()
            // A QR guest trying every host it sees: not this session.
            if (hello.type != "hello" || hello["sid"] != sid) {
                c.send(mapOf("t" to "error", "reason" to "unknown session")); c.close(); return
            }
            // The members are known once the vault has its first contents (right after an unlock, the peer's first delta).
            val until = System.currentTimeMillis() + config.helloTimeoutMs / 2
            while (!session.ready && !stopped && !session.isLocked && System.currentTimeMillis() < until) Thread.sleep(50)
            val result = try {
                initiator.finish(hello.bytes("response"), hostPinned(session))
            } catch (e: VultiException) {
                note("host: refused an unpinned device")
                c.send(mapOf("t" to "error", "reason" to "unknown device")); c.close(); return
            }
            c.send(mapOf("t" to "finish", "finish" to B64.encode(result.finishMessage)))
            c.setReadTimeout(0)
            val q = LinkedBlockingQueue<Any>()
            val ch = Channel(c, result.session, q)
            ch.startReader()
            val sh = firstInner(ch, q)
            val state = session.slot.state
            if (sh == null || sh.type != "sync_hello" || stopped || session.isLocked || state == null) { c.close(); return }
            // The decoy vault, or another vault: nothing, exactly as after a sync with nothing new.
            if (sh["mark"] != vaultMark(session.vaultBytes)) { note("host: sync_none"); lastWord(ch, q, mapOf("t" to "sync_none")); return }
            val peer = result.session.peerIdentity()
            val gid = state.idOf(peer)
            if (gid != null && gid != state.deviceId) {
                if (sh["unlocked"] == true) {
                    val token = Any()
                    if (!claim(gid, token)) { c.close(); return }
                    lateinit var l: Link
                    l = Link(ch, q, peerName(state, gid), session, config.pingMs, config.deadMs,
                        onEnd = { linked.remove(gid, token); links.remove(l) }, peerId = gid)
                    links.add(l)
                    try { listener.onLink(l) } catch (_: Exception) {}
                    l.start()
                    if (stopped) l.bye()
                } else {
                    DeviceHost(ch, q, session, gid, state).also { conns.add(it); if (stopped) it.end(); it.run(); conns.remove(it) }
                }
            } else {
                MemberHost(ch, q, session, peer).also { conns.add(it); if (stopped) it.end(); it.run(); conns.remove(it) }
            }
        }
    }

    /** The first inner message, or null: closed, an error, or nothing within the hello timeout. */
    private fun firstInner(ch: Channel, q: LinkedBlockingQueue<Any>): JsonObject? {
        val end = System.currentTimeMillis() + config.helloTimeoutMs
        while (true) {
            val left = end - System.currentTimeMillis()
            if (left <= 0) return null
            when (val e = q.poll(left, TimeUnit.MILLISECONDS)) {
                is Channel.Frame -> try { ch.unwrap(e.frame)?.let { return it } } catch (_: Exception) { return null }
                is Channel.Closed -> return null
                else -> {}
            }
        }
    }

    /** Send [m] as the last message and close once the other side has (or after a moment): it arrives even if more was on its way. */
    private fun lastWord(ch: Channel, q: LinkedBlockingQueue<Any>, m: JsonObject) {
        try { ch.send(m) } catch (_: Exception) {}
        ch.conn.shutdownOutput()
        val end = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < end) {
            if (q.poll(end - System.currentTimeMillis(), TimeUnit.MILLISECONDS) is Channel.Closed) break
        }
        ch.close()
    }

    /**
     * One automatic session that is not a link: in-order handling on the
     * calling thread, pings every [EngineConfig.pingMs] of silence, lost after
     * [EngineConfig.deadMs] with nothing received, `bye` when it is ended here.
     */
    private abstract inner class Conn(val ch: Channel, val q: LinkedBlockingQueue<Any>) {
        @Volatile protected var open = true
        private val byeEvent = Any()
        private val changedEvent = Any()
        private val tickEvent = Any()
        /** Set when the last message must still reach the other side ([lastWord]). */
        private var closing: JsonObject? = null

        fun end() { q.put(byeEvent) }
        fun changed() { if (open) q.put(changedEvent) }
        protected fun send(m: JsonObject) = ch.send(m)
        /** End the session after [m]. */
        protected fun finish(m: JsonObject? = null) { closing = m; open = false }

        protected open fun begin() {}
        protected abstract fun handle(m: JsonObject)
        protected open fun onChanged() {}
        protected open fun onEnd() {}

        fun run() {
            var lastReceived = System.currentTimeMillis()
            thread(name = "vulti-auto-tick", isDaemon = true) {
                while (open) {
                    try { Thread.sleep(minOf(1000L, config.pingMs / 4).coerceAtLeast(10)) } catch (_: InterruptedException) { break }
                    q.put(tickEvent)
                }
            }
            try {
                begin()
                while (open) {
                    when (val e = q.poll(1, TimeUnit.SECONDS)) {
                        is Channel.Frame -> {
                            lastReceived = System.currentTimeMillis()
                            val m = ch.unwrap(e.frame)
                            if (m?.type == "bye") { open = false; break }
                            if (m != null) handle(m)
                        }
                        is Channel.Closed -> { open = false; break }
                        changedEvent -> onChanged()
                        byeEvent -> { try { send(mapOf("t" to "bye")) } catch (_: Exception) {}; open = false; break }
                        else -> {}
                    }
                    if (!open) break
                    val now = System.currentTimeMillis()
                    if (now - maxOf(lastReceived, ch.lastReceived) >= config.deadMs) { open = false; break }
                    if (now - ch.lastSent >= config.pingMs) send(mapOf("t" to "ping"))
                }
            } catch (e: Exception) {
                note("session: ${e::class.java.simpleName}")
            } finally {
                open = false
                val last = closing
                if (last != null) lastWord(ch, q, last) else ch.close()
                try { onEnd() } catch (_: Exception) {}
            }
        }
    }

    /** The `seq` the other side says it holds, no further ahead than an hour. */
    /** A whole number from a message, else 0. */
    private fun number(v: Any?): Long = (v as? Number)?.takeIf { it !is Double }?.toLong()?.coerceAtLeast(0L) ?: 0L

    private fun heldSeq(m: JsonObject): Long =
        ((m["seq"] as? Number)?.takeIf { it !is Double }?.toLong() ?: 0L).coerceIn(0L, nowSeconds() + 3600)

    private fun decodeAll(v: Any?): List<ByteArray> = (v as? List<*>).orEmpty().take(MAX_SHARE_SAVES).mapNotNull { s ->
        (s as? String)?.let { try { B64.decode(it) } catch (_: ProtocolException) { null } }?.takeIf { it.isNotEmpty() && it.size <= MAX_SHARE_SAVE + 8 }
    }

    private fun validKey(k: ByteArray) = k.size == 65 && k[0] == 4.toByte()

    /** Host: "A locked device of the vault". */
    private inner class DeviceHost(ch: Channel, q: LinkedBlockingQueue<Any>, val session: VaultSession, val gid: Int, val state: VaultState) : Conn(ch, q) {
        private var key: ByteArray? = null
        /** The guest's `device_hello`, until the vault has its first contents. */
        private var hello: JsonObject? = null
        private var answered = false
        private val vl = object : VaultSession.Listener {
            override fun onContents(contents: VaultContents) { changed() }
        }

        override fun begin() { session.listeners.add(vl) }
        override fun onEnd() { session.listeners.remove(vl) }

        override fun handle(m: JsonObject) {
            when (m.type) {
                "device_hello" -> {
                    if (hello != null || key != null) return
                    val k = m.bytes("key")
                    if (!validKey(k)) { finish(); return }
                    hello = m
                    serveHello()
                }
                "device_done" -> {
                    val name = session.contents.devices.firstOrNull { it.id.toInt() == gid }?.name?.takeIf { it.isNotBlank() } ?: peerName(state, gid)
                    try { session.noteSynced(gid, name, nowSeconds()) } catch (_: Exception) {}
                }
                else -> {} // ping and unknown t
            }
        }

        /** Saves in and the first answer, once the vault is ready (its saves must meet the whole vault). */
        private fun serveHello() {
            val h = hello ?: return
            if (!session.ready || session.isLocked) return
            hello = null
            val k = h.bytes("key")
            key = k
            try { session.takeInInbox(decodeAll(h["saves"])) } catch (_: Exception) {}
            sendPackage(k, heldSeq(h), onlyIfChanged = false)
            answered = true
        }

        override fun onChanged() {
            if (session.isLocked) { end(); return }
            if (hello != null) { serveHello(); return }
            val k = key ?: return
            if (answered) sendPackage(k, 0, onlyIfChanged = true)
        }

        private fun sendPackage(k: ByteArray, guestSeq: Long, onlyIfChanged: Boolean) {
            val entries = session.contents.entries
            val id = hex(k)
            val last = sent[id]
            if (last != null && last.second == entries) {
                if (onlyIfChanged) return
                if (guestSeq == last.first) { send(mapOf("t" to "device_same")); return }
            }
            val seq = maxOf(nowSeconds(), guestSeq + 1, (last?.first ?: 0L) + 1)
            val sealed = sealDevicePackage(k, DevicePackage(vaultMark(session.vaultBytes), seq.toULong(), entries))
            send(mapOf("t" to "device_package", "package" to B64.encode(sealed)))
            sent[id] = seq to entries
        }
    }

    /** Host: "A member", automatically: no question; a new package whenever what is shared changes. */
    private inner class MemberHost(ch: Channel, q: LinkedBlockingQueue<Any>, val session: VaultSession, val peer: ByteArray) : Conn(ch, q) {
        private var hello: JsonObject? = null
        private var member: SharedMember? = null
        private var lastDigest: String? = null
        private var lastSeq = 0L
        /** The digest of the package sent and not yet confirmed by `share_done`. */
        /** The digest and version of the package sent and not yet answered. */
        private var pending: Pair<String, Long>? = null
        private val vl = object : VaultSession.Listener {
            override fun onContents(contents: VaultContents) { changed() }
        }

        override fun begin() { session.listeners.add(vl) }
        override fun onEnd() { session.listeners.remove(vl) }

        override fun handle(m: JsonObject) {
            when (m.type) {
                "share_hello" -> { if (hello == null && member == null) { hello = m; serveHello() } }
                "share_done" -> {
                    val (d, v) = pending ?: return
                    pending = null
                    val mem = member ?: return
                    val now = nowSeconds().toULong()
                    try { session.trackMember(mem.id) { it.copy(lastSeen = now, synced = d, syncedVersion = v.toULong()) } } catch (_: Exception) {}
                }
                else -> {}
            }
        }

        private fun serveHello() {
            val h = hello ?: return
            if (!session.ready || session.isLocked) return
            hello = null
            val key = try { h.bytes("key") } catch (_: Exception) { ByteArray(0) }
            val id = h["member"] as? String ?: ""
            val known = session.sharedState().members.firstOrNull { it.id == id && id.isNotEmpty() }
            if (known == null || !known.identity.contentEquals(peer) || !known.key.contentEquals(key)) {
                finish(mapOf("t" to "share_removed")); return
            }
            member = known
            try { session.takeIn(decodeAll(h["saves"]).filter { it.size <= MAX_SHARE_SAVE }) } catch (_: Exception) {}
            sendShare(heldSeq(h))
        }

        private fun sendShare(after: Long) {
            val mem = member ?: return
            val sealed = session.sealShare(mem, myName, after)
            send(mapOf("t" to "share_package", "package" to B64.encode(sealed.bytes), "version" to sealed.version, "seq" to sealed.seq))
            lastDigest = sealed.digest
            lastSeq = sealed.seq
            pending = sealed.digest to sealed.version
        }

        override fun onChanged() {
            if (session.isLocked) { end(); return }
            if (hello != null) { serveHello(); return }
            val mem = member ?: return
            // Removed while connected: told at once.
            if (session.sharedState().members.none { it.id == mem.id }) { finish(mapOf("t" to "share_removed")); return }
            if (session.currentSharedDigest() != lastDigest) sendShare(lastSeq)
        }
    }

    // ---------------------------------------------------------------- guest

    private fun guest(inst: SyncInstance, gen: Int) {
        // A QR session comes first: wait for it to end.
        while (paused && running && gen == generation) Thread.sleep(200)
        if (!running || gen != generation) return
        val unlocked = session?.takeIf { !it.isLocked }
        val ownRoster: Map<Int, ByteArray>?
        val ownVault: ByteArray?
        if (unlocked != null) {
            ownRoster = unlocked.slot.state?.roster
            ownVault = unlocked.vaultBytes
        } else {
            ownRoster = vaults.mainRoster()?.roster
            ownVault = vaults.mainVault()
        }
        val me = identity.publicKey()
        val myId = ownRoster?.entries?.firstOrNull { it.value.contentEquals(me) }?.key
        val owner = ownRoster != null && ownVault != null && myId != null
        val m = vaults.membership()
        val ownPeers = if (owner) ownRoster!!.filterKeys { it != myId }.toSortedMap().values.toList() else emptyList()
        val pinned = ownPeers + (m?.pinned() ?: emptyList()).filter { k -> ownPeers.none { it.contentEquals(k) } }
        if (pinned.isEmpty()) return

        val c = try { FrameConnection.connect(inst.address) } catch (_: Exception) { return }
        val closeIt: () -> Unit = { c.close() }
        guestEnds.add(closeIt)
        var token: Any? = null
        var hostId = 0
        var handedOver = false
        try {
            if (gen != generation) return
            c.setReadTimeout(config.helloTimeoutMs)
            var offer: JsonObject
            try {
                do { offer = c.receive() } while (offer.type != "offer" && offer.type != "error")
            } catch (e: Exception) {
                // Closed before any offer: the host is busy with a QR session
                // (it refuses automatic guests meanwhile). Try again shortly,
                // while the instance is still there.
                retryLater(inst, gen)
                return
            }
            val qr = offer["qr"] as? String ?: return
            val info = try { readOffer(qr) } catch (_: VultiException) { return }
            if (info.purpose != SessionPurpose.SYNC) return
            // Both sides pin: a host that is not ours is not even answered.
            if (pinned.none { it.contentEquals(info.identity) }) return
            hostId = if (owner) ownRoster!!.entries.firstOrNull { it.value.contentEquals(info.identity) }?.key ?: 0 else 0
            val asOwner = hostId != 0 && hostId != myId
            if (asOwner && unlocked != null) {
                // Two unlocked devices: the lower id connects; the higher one only if the lower one has not.
                if (linked.containsKey(hostId)) return
                if (myId!! > hostId) {
                    Thread.sleep(config.autoYieldMs)
                    if (linked.containsKey(hostId) || gen != generation) return
                }
                val t = Any()
                if (!claim(hostId, t)) return
                token = t
            }
            val responder = SessionResponder(qr, identity, pinned)
            c.send(mapOf("t" to "hello", "sid" to hex(info.sessionId), "response" to B64.encode(responder.response())))
            var reply: JsonObject
            do { reply = c.receive() } while (reply.type != "finish" && reply.type != "error")
            if (reply.type != "finish") {
                // An owner device that has not yet learned of this membership
                // (or of this device) refuses; a sync from another device
                // brings it, so try again, less often.
                note("guest: refused by the host")
                retryLater(inst, gen, config.autoRetryMs * 6)
                return
            }
            val secure = try { responder.complete(reply.bytes("finish")) } catch (_: VultiException) { return }
            if (!secure.peerIdentity().contentEquals(info.identity)) return
            c.setReadTimeout(0)
            val q = LinkedBlockingQueue<Any>()
            val ch = Channel(c, secure, q)
            ch.startReader()
            if (gen != generation) return

            if (asOwner && unlocked != null) {
                ch.send(mapOf("t" to "sync_hello", "mark" to vaultMark(ownVault!!), "device" to myId, "unlocked" to true, "member" to ""))
                val first = firstInner(ch, q) ?: return
                if (first.type == "sync_none") return
                val t = token!!
                val hid = hostId
                lateinit var l: Link
                l = Link(ch, q, peerName(unlocked.slot.state, hid), unlocked, config.pingMs, config.deadMs,
                    onEnd = { linked.remove(hid, t); links.remove(l) }, peerId = hid, pending = listOf(first))
                handedOver = true
                token = null
                links.add(l)
                try { listener.onLink(l) } catch (_: Exception) {}
                l.start()
                if (gen != generation || session !== unlocked) l.bye()
                return
            }
            val conn: Conn = when {
                asOwner && deviceKey != null -> DeviceGuest(ch, q, ownVault!!, myId!!)
                !asOwner && m != null && m.roster.values.any { it.contentEquals(info.identity) } -> MemberGuest(ch, q, m, unlocked != null)
                else -> return
            }
            guestEnds.remove(closeIt)
            val ender: () -> Unit = { conn.end() }
            guestEnds.add(ender)
            if (gen != generation) return
            note("guest: ${conn::class.java.simpleName}")
            conn.run()
            guestEnds.remove(ender)
        } catch (e: Exception) {
            note("guest: ${e::class.java.simpleName}")
        } finally {
            token?.let { linked.remove(hostId, it) }
            guestEnds.remove(closeIt)
            if (!handedOver) c.close()
        }
    }

    /** Guest: a locked device of the vault. */
    private inner class DeviceGuest(ch: Channel, q: LinkedBlockingQueue<Any>, val main: ByteArray, val myId: Int) : Conn(ch, q) {
        private var sentIds: List<String>? = null

        override fun begin() {
            val saves = vaults.mainSaves()
            sentIds = saves.map { it.first }
            send(mapOf("t" to "sync_hello", "mark" to vaultMark(main), "device" to myId, "unlocked" to false, "member" to ""))
            send(mapOf("t" to "device_hello", "key" to B64.encode(deviceKey!!()), "seq" to vaults.deviceSeq(),
                "saves" to saves.map { B64.encode(it.second) }))
        }

        /** The host took them in before it answered. */
        private fun took() { sentIds?.let { vaults.removeInbox(it) }; sentIds = null }

        override fun handle(m: JsonObject) {
            when (m.type) {
                "sync_none" -> finish()
                "device_package" -> {
                    vaults.storeDevicePackage(m.bytes("package"))
                    took()
                    send(mapOf("t" to "device_done"))
                    listener.onDeviceSynced(System.currentTimeMillis())
                }
                "device_same" -> {
                    took()
                    send(mapOf("t" to "device_done"))
                    listener.onDeviceSynced(System.currentTimeMillis())
                }
                else -> {}
            }
        }
    }

    /** Guest: a member. The package is stored sealed; the next Get opens it. */
    private inner class MemberGuest(ch: Channel, q: LinkedBlockingQueue<Any>, val m: Membership, val unlocked: Boolean) : Conn(ch, q) {
        private var sentIds: List<String>? = null

        override fun begin() {
            val saves = vaults.sharedSaves()
            sentIds = saves.map { it.first }
            send(mapOf("t" to "sync_hello", "mark" to m.mark, "device" to 0, "unlocked" to unlocked, "member" to m.member))
            send(mapOf("t" to "share_hello", "name" to myName, "key" to B64.encode(m.key), "member" to m.member,
                "mark" to m.mark, "seq" to m.seq, "saves" to saves.map { B64.encode(it.second) }))
        }

        override fun handle(msg: JsonObject) {
            when (msg.type) {
                "sync_none" -> finish()
                "share_removed" -> {
                    vaults.leave()
                    finish()
                    listener.onNoLongerShared()
                }
                "share_package" -> {
                    vaults.storeWaitingShare(msg.bytes("package"), number(msg["version"]), number(msg["seq"]))
                    sentIds?.let { vaults.removeInbox(it) }
                    sentIds = null
                    send(mapOf("t" to "share_done"))
                    listener.onMemberUpdated(System.currentTimeMillis())
                }
                else -> {}
            }
        }
    }
}
