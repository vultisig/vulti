// Rename vault, the Mac's side (docs/APP-PROTOCOL.md "Renaming the vault";
// apple/Shared/Core/Unlock.swift RenameHost): with the vault unlocked here,
// both phones scan an ordinary unlock code in turn; when both are ready, all
// three move the vault to the new name's slot together. Nothing is written
// before `rename_commit`. In the decoy vault, and when the new name's slot is
// the vault's own, the same messages run and nothing is written or removed.
package com.vulti.desktop.core

import com.vulti.engine.B64
import com.vulti.engine.ProtocolException
import com.vulti.engine.Slot
import com.vulti.engine.VaultSession
import uniffi.vulti_ffi.SessionPurpose
import uniffi.vulti_ffi.Vault

interface RenameListener {
    /** Show [qr] for phone [phone] (1: "Scan with phone 1", 2: "Now scan with phone 2"). */
    fun onRenameQr(phone: Int, qr: String) {}
    /** Both phones are ready: "Renaming vault". */
    fun onCommitting() {}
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
     * runs after both phones have written theirs: the caller copies the vault
     * into [newSlot] there if [moves] says so, and locks, so nothing is saved
     * into the old slot after it. The old slot is retired after `rename_done`
     * by the caller.
     */
    fun run(session: VaultSession, newSlot: Slot, newName: String, writeOwn: () -> Unit) {
        val slot = session.slot
        val state = slot.state ?: throw ProtocolException("no vault")
        val move = moves(session, newSlot)
        // Never over another vault.
        if (move && newSlot.state != null) throw ProtocolException("name in use")
        try {
            val challenge = Vault.fromBytes(state.vault).unlockChallenge()
            host.listen()
            val phones = mutableListOf<GuestHost.Guest>()
            for (phone in 1..2) {
                listener.onRenameQr(phone, host.offer(SessionPurpose.UNLOCK, state.others(), slot.name))
                val g = host.accept()
                val id = state.idOf(g.peerIdentity)
                if (id == null || id == state.deviceId) throw ProtocolException("unknown device")
                if (phones.any { it.id == id }) {
                    try { g.send(mapOf("t" to "error", "reason" to "scan with your other phone")) } catch (_: Exception) {}
                    throw ProtocolException("same phone twice")
                }
                g.id = id
                g.send(mapOf("t" to "rename_request", "challenge" to B64.encode(challenge), "name" to newName, "host" to myName))
                host.expect(g, "rename_ready")
                phones += g
            }
            host.stopListening()
            listener.onCommitting()
            phones.forEach { it.send(mapOf("t" to "rename_commit")) }
            // From here a cancel changes nothing: the phones may have written already.
            phones.forEach { host.expect(it, "renamed", cancellable = false) }
            writeOwn()
            phones.forEach { it.send(mapOf("t" to "rename_done")) }
            Thread.sleep(150) // let `rename_done` leave before the connections close
            host.close()
        } catch (e: Throwable) {
            host.fail(if (e is CancelledException) "cancelled" else e.message ?: "rename failed")
            host.close()
            throw e
        }
    }
}
