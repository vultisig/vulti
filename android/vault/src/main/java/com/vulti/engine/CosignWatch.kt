// A watch as a co-signer (docs/APP-PROTOCOL.md "A watch and its phone"):
// what the watch app runs, with no screen and no radio of its own, so the
// tests run it too. The counterpart of apple/Shared/Core/CosignWatch.swift.
package com.vulti.engine

import uniffi.vulti_ffi.*
import kotlin.concurrent.thread

class CosignWatch(
    private val link: WatchLink,
    private val identity: () -> IdentityKeyProvider,
    val store: CosignerStore,
    private val radio: NearRadio,
    private val hooks: Hooks,
) {
    /** The watch app's side of it. All of it is called off the main thread. */
    interface Hooks {
        /** "Be a co-signer for <phone>?": the name it takes, or null for Cancel. Blocks. */
        fun ask(host: String): String?
        /** Joined (null), or why not. */
        fun joined(error: Throwable?)
        /** A session with the phone opened or ended, or what it keeps changed. */
        fun changed()
        fun event(e: CosignerServe.Event)
        /** Vulti is on the watch's screen, and the watch on the wrist and unlocked. */
        val foreground: Boolean
    }

    private val lock = Any()
    private var session: CosignSession? = null
    private var joining = false
    /** The vaults [stop] was called for, in order: a session still opening then is not in [session] yet, and must say so itself. */
    private val stopped = ArrayList<ByteArray>()
    /**
     * The first session after joining tries the nearby check once, so that
     * both devices ask for the radios' permissions now and not at an unlock.
     */
    private var tryRadios = false

    private val conditions = object : CosignConditions {
        override val foreground get() = hooks.foreground
        override fun near(s: CosignSession) = NearCheck.run(s, radio)
    }

    init {
        link.onOffer = { text, from -> thread(name = "vulti-watch-offer", isDaemon = true) { offered(text, from) } }
    }

    /** The phone is there: a session with it is open. */
    val connected: Boolean get() = synchronized(lock) { session != null }

    private fun offered(text: String, host: String) {
        val qr = try { splitQr(text).qr } catch (e: Exception) { text }
        val info = try { readOffer(qr) } catch (e: Exception) { return }
        when (info.purpose) {
            SessionPurpose.COSIGN -> join(qr, host)
            SessionPurpose.SYNC -> try { serve(qr, info) } catch (e: Exception) { hooks.changed() }
            else -> {}
        }
    }

    private fun join(qr: String, host: String) {
        synchronized(lock) { if (joining) return; joining = true }
        try {
            // Nothing is answered before the user says so.
            val name = hooks.ask(host) ?: run { link.declined(); return }
            val error = try { CosignJoin.run(link.open(), qr, identity(), name, store); null } catch (e: Throwable) { e }
            if (error == null) synchronized(lock) { tryRadios = true }
            hooks.joined(error)
            hooks.changed()
        } finally { synchronized(lock) { joining = false } }
    }

    private fun serve(qr: String, info: OfferInfo) {
        // Only a phone whose vault it helps, pinned: the code names it.
        val before = synchronized(lock) { stopped.size }
        val state = store.all().firstOrNull { s -> s.owners.values.any { Pins.same(it, info.identity) } } ?: return
        val s = CosignSession.answer(link.open(), qr, identity(), state.owners.values.toList())
        val (old, left) = synchronized(lock) {
            // Stopped while this session was opening: [stop] had no session to tell the phone on.
            val left = stopped.drop(before).any { it.contentEquals(state.vaultKey) }
            (if (left) null else session.also { session = s }) to left
        }
        if (left) { sayLeft(s); return }
        old?.ch?.close()
        hooks.changed()
        val first = synchronized(lock) { tryRadios.also { tryRadios = false } }
        if (first) conditions.near(s)
        CosignerServe.run(s, state.vaultKey, store, conditions, hooks::event)
        synchronized(lock) { if (session === s) session = null }
        hooks.changed()
    }

    /** Stop being a co-signer: the share goes, then the phone is told, if it is there (or its session is just opening). */
    fun stop(vaultKey: ByteArray) {
        store.remove(vaultKey)
        synchronized(lock) { stopped.add(vaultKey); session.also { session = null } }?.let(::sayLeft)
        hooks.changed()
    }

    private fun sayLeft(s: CosignSession) {
        try { s.ch.send(mapOf("t" to "cosign_left")) } catch (e: Exception) {}
        s.ch.conn.shutdownOutput()
    }

    /** The app left the screen: it answers nothing from the background. */
    fun close() {
        synchronized(lock) { session.also { session = null } }?.ch?.close()
        link.closeAll()
    }
}
