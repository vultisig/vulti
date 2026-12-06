// Rename vault, the host's side (docs/APP-PROTOCOL.md "Renaming the vault";
// apple/Shared/Core/Unlock.swift RenameHost): with the vault unlocked here,
// every other device of the vault (two, or one in a two-device vault) scans
// an ordinary unlock code in turn; when all are ready, every device moves
// the vault to the new name's slot together. Nothing is written
// before `rename_commit`. In the decoy vault, and when the new name's slot is
// the vault's own, the same messages run and nothing is written or removed.
package com.vulti.desktop.core

import com.vulti.engine.B64
import com.vulti.engine.JoinProgress
import com.vulti.engine.ProtocolException
import com.vulti.engine.Slot
import com.vulti.engine.VaultSession
import uniffi.vulti_ffi.KeyShare
import uniffi.vulti_ffi.SessionPurpose
import uniffi.vulti_ffi.Vault

interface RenameListener {
    /** Show [qr] for the [phone]th other device of [of] (1: "Scan with another device", 2: "Now scan with the third device"). */
    fun onRenameQr(phone: Int, of: Int, qr: String) {}
    /** Every other device is ready: "Renaming vault". */
    fun onCommitting() {}
    /** Who has joined so far, for the joining steps. */
    fun onJoin(progress: JoinProgress) {}
}

/**
 * How many other devices take part in a rename: the vault's devices but
 * this one (`VaultState.devices`, two in a two-device vault), at least one.
 */
fun othersOf(state: com.vulti.engine.VaultState): Int {
    val devices = try { state.devices() } catch (e: Exception) { state.roster.keys.toList() }
    return maxOf(1, devices.count { it != state.deviceId })
}

/** This device moves the vault: the real vault, to a slot that is not its own. */
fun moves(session: VaultSession, newSlot: Slot): Boolean = !session.isDecoy && newSlot.tag != session.slot.tag

class RenameHost(
    private val host: GuestHost,
    /** This device's name, sent as `host`. */
    private val myName: String,
    private val listener: RenameListener,
) {
    /**
     * [session] is the unlocked vault (real or decoy), [newSlot] the slot for
     * [newName] on this device, derived under the user's approval. [writeOwn]
     * runs after every other device has written its own: the caller copies the vault
     * into [newSlot] there if [moves] says so, and locks, so nothing is saved
     * into the old slot after it. The old slot is retired after `rename_done`
     * by the caller.
     *
     * `rename_done` carries this device's partial unlock, so every other
     * device opens the vault under its new name; returned are theirs, from
     * `renamed` (null from an older device), with which this one opens it
     * again (APP-PROTOCOL.md "Ending unlocked").
     */
    fun run(session: VaultSession, newSlot: Slot, newName: String, writeOwn: () -> Unit): List<ByteArray?> {
        val slot = session.slot
        val state = slot.state ?: throw ProtocolException("no vault")
        val move = moves(session, newSlot)
        // Never over another vault.
        if (move && newSlot.state != null) throw ProtocolException("name in use")
        try {
            val challenge = Vault.fromBytes(state.vault).unlockChallenge()
            // Before the lock in [writeOwn]: the share does not change in a rename.
            val mine = try {
                val k = KeyShare.fromBytes(state.share)
                try { k.partialUnlock(challenge) } finally { k.destroy() }
            } catch (_: Exception) { null }
            host.listen()
            val phones = mutableListOf<GuestHost.Guest>()
            // Every other device of the vault: one in a two-device vault.
            val others = othersOf(state)
            var join = JoinProgress.pairing(state).with(state.deviceId, myName)
            listener.onJoin(join)
            for (phone in 1..others) {
                listener.onRenameQr(phone, others, host.offer(SessionPurpose.UNLOCK, state.others(), slot.name))
                val g = host.accept()
                val id = state.idOf(g.peerIdentity)
                if (id == null || id == state.deviceId) throw ProtocolException("unknown device")
                if (phones.any { it.id == id }) {
                    try { g.send(mapOf("t" to "error", "reason" to "scan with your other device")) } catch (_: Exception) {}
                    throw ProtocolException("same phone twice")
                }
                g.id = id
                g.send(mapOf("t" to "rename_request", "challenge" to B64.encode(challenge), "name" to newName, "host" to myName))
                host.expect(g, "rename_ready")
                phones += g
                join = join.with(id, state.names[id])
                listener.onJoin(join)
            }
            host.stopListening()
            listener.onCommitting()
            phones.forEach { it.send(mapOf("t" to "rename_commit")) }
            // From here a cancel changes nothing: the phones may have written already.
            val partials = phones.map { g ->
                val m = host.expect(g, "renamed", cancellable = false)
                if (m["partial"] is String) try { B64.decode(m["partial"] as String) } catch (_: Exception) { null } else null
            }
            writeOwn()
            val done = mapOf("t" to "rename_done") + (mine?.let { mapOf("partial" to B64.encode(it)) } ?: emptyMap())
            phones.forEach { it.send(done) }
            Thread.sleep(150) // let `rename_done` leave before the connections close
            host.close()
            return partials
        } catch (e: Throwable) {
            host.fail(if (e is CancelledException) "cancelled" else e.message ?: "rename failed")
            host.close()
            throw e
        }
    }
}
