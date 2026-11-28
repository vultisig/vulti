// Setup (`pair` sessions) as the Mac runs it (docs/APP-PROTOCOL.md "Setup";
// apple/Shared/Core/Setup.swift SetupHost): this computer is device 1 and
// hosts; the phones become 2 and 3 in the order they scan. Nothing for the
// user to confirm. On success the vault and its decoy vault are saved here
// and this computer opens the vault at once (it holds the entry key anyway).
package com.vulti.desktop.core

import com.vulti.engine.B64
import com.vulti.engine.Located
import com.vulti.engine.ProtocolException
import com.vulti.engine.VaultSession
import com.vulti.engine.VaultState
import com.vulti.engine.Vaults
import com.vulti.engine.bytes
import com.vulti.engine.int
import com.vulti.engine.nowSeconds
import uniffi.vulti_ffi.DecoyState
import uniffi.vulti_ffi.IdentityKeyProvider
import uniffi.vulti_ffi.SessionPurpose
import uniffi.vulti_ffi.SetupSession
import uniffi.vulti_ffi.VaultLog
import uniffi.vulti_ffi.createVaultUnlocked
import uniffi.vulti_ffi.decoyEntry
import java.security.SecureRandom

interface SetupListener {
    /** Show [qr] for phone [phone] (1: "Scan with phone 1", 2: "Now scan with phone 2"). */
    fun onSetupQr(phone: Int, qr: String) {}
    /** Both phones are paired: "Creating vault". */
    fun onCreating() {}
}

class SetupHost(
    private val identity: IdentityKeyProvider,
    private val vaults: Vaults,
    private val host: GuestHost,
    private val listener: SetupListener,
) {
    private fun idJson(m: Map<Int, ByteArray>) = m.toSortedMap().entries.associate { it.key.toString() to B64.encode(it.value) }

    /**
     * Runs the whole setup of the vault [at] was found for, which must hold
     * nothing (no vault, no decoy vault). Returns the new vault, unlocked and
     * not linked. On any failure every phone gets `error` and nothing is saved.
     * [at] is closed on failure; on success its slots belong to the session.
     */
    fun run(at: Located): VaultSession {
        val decoySlot = at.decoy
        if (!at.isEmpty || decoySlot == null) { at.close(); throw ProtocolException("already set up") }
        val slot = at.slot
        try {
            val setupId = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val me = SetupSession(1u, setupId)
            val myKey = identity.publicKey()
            host.listen()

            // 1-3. Two phones, in turn.
            val phones = mutableListOf<GuestHost.Guest>()
            for (id in 2..3) {
                listener.onSetupQr(id - 1, host.offer(SessionPurpose.PAIR, null, slot.name))
                val g = host.accept()
                host.expect(g, "confirmed")
                val key = g.peerIdentity
                if (key.contentEquals(myKey) || phones.any { it.peerIdentity.contentEquals(key) }) {
                    throw ProtocolException("device already paired")
                }
                g.id = id
                g.send(mapOf("t" to "assigned", "device_id" to id, "setup_id" to B64.encode(setupId)))
                phones += g
            }
            // Advertised only while a code is shown.
            host.stopListening()
            listener.onCreating()
            val (g2, g3) = phones

            // 4. Roster; from here the phones' relayed peer link goes straight through (5-7, 9).
            val roster = mapOf(1 to myKey, 2 to g2.peerIdentity, 3 to g3.peerIdentity)
            g2.relayTo = g3
            g3.relayTo = g2
            val rosterMsg = mapOf("t" to "roster", "devices" to idJson(roster))
            phones.forEach { it.send(rosterMsg) }

            // 8. Dealings.
            val dealings = mapOf(1 to me.dealing(), 2 to host.expect(g2, "dealing").bytes("dealing"),
                3 to host.expect(g3, "dealing").bytes("dealing"))
            val dealingsMsg = mapOf("t" to "dealings", "dealings" to idJson(dealings))
            phones.forEach { it.send(dealingsMsg) }

            // 9. Private shares, this computer <-> each phone.
            phones.forEach { it.send(mapOf("t" to "share", "from" to 1, "share" to B64.encode(me.shareFor(it.id.toUByte())))) }
            val mine = mutableMapOf<UByte, ByteArray>(1u.toUByte() to me.shareFor(1u))
            for (g in phones) {
                val m = host.expect(g, "share")
                if (m.int("from") != g.id) throw ProtocolException("share from the wrong device")
                mine[g.id.toUByte()] = m.bytes("share")
            }

            // 10. Every device must have the same vault key.
            val share = me.finalize(listOf(1, 2, 3).map { dealings.getValue(it) }, mine)
            val vaultKey = share.vaultPublicKey()
            for (g in phones) {
                if (!host.expect(g, "ready").bytes("vault_key").contentEquals(vaultKey)) throw ProtocolException("vault key mismatch")
            }
            phones.forEach { it.relayTo = null }

            // 11. The vault, its decoy vault, and the decoy's record (no ids) in the new log.
            val created = createVaultUnlocked(share)
            val vault = created.vault
            val decoy = created.unlocked.createDecoy(share)
            val log = VaultLog()
            val t = nowSeconds().toULong()
            log.add(created.unlocked.sealEntry(vault, decoyEntry(DecoyState(decoy.toBytes(), emptyList(), t, t))))
            val vaultBytes = vault.toBytes()
            val vaultMsg = mapOf("t" to "vault", "vault" to B64.encode(vaultBytes), "decoy" to B64.encode(decoy.toBytes()))
            phones.forEach { it.send(vaultMsg) }

            // 12. `done`, then save: the vault in its slot, the decoy vault with an empty log in the decoy slot.
            phones.forEach { it.send(mapOf("t" to "done")) }
            slot.save(VaultState(share.toBytes(), roster, vaultBytes, log.toBytes()))
            decoySlot.save(VaultState(share.toBytes(), roster, decoy.toBytes(), VaultLog().toBytes()))
            vaults.setMain(vaultBytes)
            // Let `done` leave before the connections close.
            Thread.sleep(150)
            host.close()
            return VaultSession(vault, log, created.unlocked, slot, vaults.blobs, decoySlot)
        } catch (e: Throwable) {
            host.fail(if (e is CancelledException) "cancelled" else e.message ?: "setup failed")
            host.close()
            at.close()
            throw e
        }
    }

}
