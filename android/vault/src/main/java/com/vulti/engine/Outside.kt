package com.vulti.engine

import uniffi.vulti_ffi.Credential
import uniffi.vulti_ffi.FoundLogin
import uniffi.vulti_ffi.Totp
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What runs outside the app (the system's fill, the share sheet, a
 * passkey): each run is an [OutsideFlow], which belongs to the home in
 * front when it started (APP-PROTOCOL.md "Homes"). That home is captured
 * once; no step reads "the front" again.
 */
class OutsideFlows(
    private val homes: Homes,
    /** The device's automatic sync, once it runs. */
    private val sync: () -> AutoSync?,
    /** Where the quick store is written (the app's one file thread). */
    private val io: Executor,
    /** Where what goes to the vault's other devices is sent from (it may wait on the network): not the file thread. */
    private val net: Executor = io,
    /** The vault open now, if any. */
    private val open: () -> VaultSession?,
) {
    /** A run starts: its home is the one in front now. */
    fun begin(): OutsideFlow = OutsideFlow(homes, homes.front, sync, io, open, net)
}

class OutsideFlow internal constructor(
    private val homes: Homes,
    /** The home this run began in, and stays in. */
    val home: Home,
    private val sync: () -> AutoSync?,
    private val io: Executor,
    private val open: () -> VaultSession?,
    private val net: Executor,
) {
    /** That home's quick tier: every lookup, link and save of the run. */
    val quick: QuickTier get() = home.quick

    private var hold: Homes.Hold? = null
    private val ended = AtomicBoolean(false)

    /**
     * The run's home is no longer the one in front (the user brought the
     * other vault forward in the app while this was in the background, or
     * the vault was deleted): the run is over. Each step asks first, and
     * with true it gives nothing and writes nothing.
     */
    val gone: Boolean get() = ended.get() || homes.front !== home

    /** On screen: while it is, no other home comes to the front ([Homes.hold]). */
    @Synchronized fun shown() { if (hold == null && !ended.get()) hold = homes.hold() }

    /** No longer on screen. */
    @Synchronized fun hidden() { hold?.close(); hold = null }

    /** The run is over. */
    @Synchronized fun end() { ended.set(true); hold?.close(); hold = null }

    /** The open vault, if it is this run's home's and no decoy. */
    val vault: VaultSession? get() = if (gone) null else open()?.takeIf { !it.isLocked && !it.isDecoy && it.homeVaults === home.vaults }

    private fun mine(): HomeSync? = sync()?.all?.firstOrNull { it.of === home.vaults }

    /**
     * [found] were filled for [site]: each one's piece of its code goes to
     * the vault's other devices, as after a Get (SPEC.md 6.23), and a single
     * login counts as used (Recent). False: [gone], nothing is to be filled.
     */
    fun filled(site: String, found: List<Credential>, most: Int): Boolean {
        if (gone) return false
        val host = siteToHost(site) ?: return true
        val withPieces = found.filter { (it.totp?.piece?.toInt() ?: 0) != 0 }.take(most)
        if (withPieces.isNotEmpty()) net.execute { val s = mine(); withPieces.forEach { try { s?.sendCodePiece(it.home.ifEmpty { host }, it.username, it.totp!!) } catch (_: Exception) {} } }
        found.singleOrNull()?.let { one -> io.execute { try { quick.used(one.home.ifEmpty { host }, one.username) } catch (_: Exception) {} } }
        return true
    }

    /**
     * A login the search found, picked for [page], a site it is not saved
     * for: used, its piece sent on, and [page] joins its alternate sites
     * (SPEC.md 6.32), now when the home's vault is open, else at its next
     * unlock. Not a shared login (its owner's). False: [gone].
     */
    fun filledOn(page: String, login: FoundLogin): Boolean {
        if (gone) return false
        if (login.shared) return true
        val piece = login.totp?.takeIf { it.piece.toInt() != 0 }
        if (piece != null) net.execute { try { mine()?.sendCodePiece(login.site, login.username, piece) } catch (_: Exception) {} }
        io.execute {
            try {
                quick.used(login.site, login.username)
                vault?.addAltSite(login.site, login.username, page) ?: quick.usedOn(login.site, login.username, page)
            } catch (_: Exception) {}
        }
        return true
    }

    /** [login], found by the search, was filled in an app: used, and its piece sent on. False: [gone]. */
    fun filledInApp(login: FoundLogin): Boolean {
        if (gone) return false
        if (login.shared) return true
        val piece = login.totp?.takeIf { it.piece.toInt() != 0 }
        if (piece != null) net.execute { try { mine()?.sendCodePiece(login.site, login.username, piece) } catch (_: Exception) {} }
        io.execute { try { quick.used(login.site, login.username) } catch (_: Exception) {} }
        return true
    }

    /**
     * A code field, and [c]'s code needs two devices: this device's piece
     * goes to the home's vault's other devices with the ask to send the
     * code back; [codeBack] with the id tells where it stands. Null:
     * nothing was asked ([gone], or no piece).
     */
    fun askCodeBack(site: String, c: Credential): String? {
        if (gone) return null
        val host = siteToHost(site) ?: return null
        val piece: Totp = c.totp?.takeIf { it.piece.toInt() != 0 && !it.fixed } ?: return null
        val own = c.home.ifEmpty { host }
        io.execute { try { quick.used(own, c.username) } catch (_: Exception) {} }
        return try { mine()?.askCodeBack(own, c.username, piece) } catch (e: Exception) { null }
    }

    /** Where the ask [id] of [askCodeBack] stands: this home's sync alone answers. Null: over, or [gone]. */
    fun codeBack(id: String): MyAsk? = if (gone) null else try { mine()?.codeBack(id) } catch (e: Exception) { null }
}
