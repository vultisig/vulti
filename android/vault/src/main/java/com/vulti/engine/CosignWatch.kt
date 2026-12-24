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
    private val stopped = ArrayList<Stopped>()
    /** [mark]: read before its share went, to name the vault to the phone. */
    private class Stopped(val vaultKey: ByteArray, val mark: String?)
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
        // The phone may be of two vaults this watch helps ("Homes"): the session serves each, every message for its own.
        fun mine() = store.all().filter { s -> s.owners.values.any { Pins.same(it, info.identity) } }
        val before = synchronized(lock) { stopped.size }
        val first = mine()
        if (first.isEmpty()) return
        val owners = ArrayList<ByteArray>()
        for (o in first.flatMap { it.owners.values }) if (owners.none { Pins.same(it, o) }) owners.add(o)
        val s = CosignSession.answer(link.open(), qr, identity(), owners)
        val (old, left) = synchronized(lock) {
            // Stopped while this session was opening: [stop] had no session to tell the phone on.
            val left = stopped.drop(before).filter { x -> first.any { it.vaultKey.contentEquals(x.vaultKey) } }
            (if (left.isNotEmpty()) null else session.also { session = s }) to left
        }
        if (left.isNotEmpty()) { sayLeft(s, left.mapNotNull { it.mark }); return }
        old?.ch?.close()
        hooks.changed()
        val radios = synchronized(lock) { tryRadios.also { tryRadios = false } }
        if (radios) conditions.near(s)
        CosignerServe.run(s, store, ::mine, conditions, hooks::event)
        synchronized(lock) { if (session === s) session = null }
        hooks.changed()
    }

    /** For the tests: what `cosign_left` names the vault by, in place of `mark` and `marks`. Null outside tests. */
    @Volatile internal var leftFields: ((String) -> Map<String, Any?>)? = null

    /** Stop being a co-signer: the share goes, then the phone is told, if it is there (or its session is just opening). */
    fun stop(vaultKey: ByteArray) {
        val mark = try { store.find(vaultKey)?.mark } catch (e: Exception) { null }
        store.remove(vaultKey)
        synchronized(lock) { stopped.add(Stopped(vaultKey, mark)); session.also { session = null } }?.let { sayLeft(it, listOfNotNull(mark)) }
        hooks.changed()
    }

    /** Which vault it left ([marks], the newest last): the phone may have it for two. */
    private fun sayLeft(s: CosignSession, marks: List<String>) {
        val fields = marks.lastOrNull()?.let { m -> leftFields?.invoke(m) ?: mapOf("mark" to m, "marks" to marks) } ?: emptyMap()
        try { s.ch.send(mapOf("t" to "cosign_left") + fields) } catch (e: Exception) {}
        s.ch.conn.shutdownOutput()
    }

    /** The app left the screen: it answers nothing from the background. */
    fun close() {
        synchronized(lock) { session.also { session = null } }?.ch?.close()
        link.closeAll()
    }
}
