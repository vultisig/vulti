// Setup (`pair` sessions) as the Mac runs it (docs/APP-PROTOCOL.md "Setup";
// apple/Shared/Core/Setup.swift SetupHost): this computer is device 1 and
// hosts; the other devices become 2 and 3 in the order they scan. `assigned`
// and `roster` carry the names heard so far (`names`), and each device's
// name is kept in the vault state. Nothing for the
// user to confirm. On success the vault and its decoy vault are saved here
// and this computer opens the vault at once (it holds the entry key anyway).
// With two devices (SPEC 6.21) one phone becomes 2 and this computer also
// runs the emergency key's member 4, whose share it hands back for the key
// screens and never saves.
package com.vulti.desktop.core

import com.vulti.engine.B64
import com.vulti.engine.JoinProgress
import com.vulti.engine.Pins
import com.vulti.engine.Located
import com.vulti.engine.ProtocolException
import com.vulti.engine.Tailcat
import com.vulti.engine.UPDATE_OTHER_DEVICE
import com.vulti.engine.VaultSession
import com.vulti.engine.VaultState
import com.vulti.engine.Vaults
import com.vulti.engine.bytes
import com.vulti.engine.int
import com.vulti.engine.nowSeconds
import uniffi.vulti_ffi.DecoyState
import uniffi.vulti_ffi.HiddenPicture
import uniffi.vulti_ffi.IdentityKeyProvider
import uniffi.vulti_ffi.KeyShare
import uniffi.vulti_ffi.SessionPurpose
import uniffi.vulti_ffi.SetupSession
import uniffi.vulti_ffi.VaultLog
import uniffi.vulti_ffi.createVaultUnlocked
import uniffi.vulti_ffi.decoyEntry
import uniffi.vulti_ffi.ownIdentity
import java.security.SecureRandom

interface SetupListener {
    /** Show [qr] for guest [phone] (1: "Scan with another device", 2: "Now scan with the third device"). */
    fun onSetupQr(phone: Int, qr: String) {}
    /** Every guest is paired: "Creating vault". */
    fun onCreating() {}
    /** Who has joined so far, for the steps above the code (APP-UI.md "Joining"). */
    fun onJoin(progress: JoinProgress) {}
}

class SetupHost(
    private val identity: IdentityKeyProvider,
    private val vaults: Vaults,
    private val host: GuestHost,
    private val listener: SetupListener,
    /** This device's name, sent in `names` as id 1. */
    private val myName: String? = null,
) {
    private fun idJson(m: Map<Int, ByteArray>) = m.toSortedMap().entries.associate { it.key.toString() to B64.encode(it.value) }

    /**
     * A finished setup: the new vault, unlocked and not linked; with two
     * devices also the emergency key's share and the picture key (whose
     * picture the user may choose next), in memory only.
     */
    class Created(
        val session: VaultSession, val emergency: KeyShare?, val picture: HiddenPicture? = null,
        /**
         * With [picture]: the other device's connection, still open for the
         * key screens (APP-PROTOCOL.md "The picture on every device"). The
         * caller closes it when they end.
         */
        val link: KeyLink? = null,
    )

    /**
     * Runs the whole setup of the vault [at] was found for, which must hold
     * nothing (no vault, no decoy vault). [twoDevices]: this computer and one
     * phone, members 1, 2 and the emergency key 4, whose session runs here
     * too (APP-PROTOCOL.md "Setup with two devices"). On any failure every
     * phone gets `error` and nothing is saved. [at] is closed on failure; on
     * success its slots belong to the session.
     */
    fun run(at: Located, twoDevices: Boolean = false): Created {
        val decoySlot = at.decoy
        if (!at.isEmpty || decoySlot == null) { at.close(); throw ProtocolException("already set up") }
        val slot = at.slot
        try {
            val setupId = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val me = if (twoDevices) SetupSession.twoDevices(1u, setupId) else SetupSession(1u, setupId)
            // Two devices: the emergency key's own session, here, in memory.
            val key = if (twoDevices) SetupSession.twoDevices(EMERGENCY.toUByte(), setupId) else null
            // This computer's identity as the phones pin it (P-256 and ML-DSA).
            val myKey = ownIdentity(identity)
            var join = JoinProgress(devices = if (twoDevices) 2 else 3).with(1, myName)
            listener.onJoin(join)
            host.listen()

            // 1-3. The phones, in turn: two, or one with two devices.
            val phoneIds = if (twoDevices) listOf(2) else listOf(2, 3)
            val phones = mutableListOf<GuestHost.Guest>()
            // The guests' tailcat addresses (APP-PROTOCOL.md "Over tailcat"), sent on in `assigned` and `roster` and kept.
            val tcs = mutableMapOf<Int, String>()
            for (id in phoneIds) {
                listener.onSetupQr(id - 1, host.offer(SessionPurpose.PAIR, null, slot.name))
                val g = host.accept()
                val confirmed = host.expect(g, "confirmed")
                val peer = g.peerIdentity
                if (Pins.same(peer, myKey) || phones.any { Pins.same(it.peerIdentity, peer) }) {
                    throw ProtocolException("device already paired")
                }
                g.id = id
                join = join.with(id, confirmed["name"] as? String)
                listener.onJoin(join)
                Tailcat.parse(confirmed["tc"])?.let { tcs[id] = it }
                g.send(mapOf("t" to "assigned", "device_id" to id, "setup_id" to B64.encode(setupId),
                    "names" to JoinProgress.wire(join.joined)) + (if (twoDevices) mapOf("devices" to 2) else emptyMap()) + host.tcsField(tcs, 1))
                phones += g
            }
            // Advertised only while a code is shown.
            host.stopListening()
            listener.onCreating()

            // 4. Roster; with three devices the phones' relayed peer link goes straight through from here (5-7, 9).
            val roster = mapOf(1 to myKey) + phones.associate { it.id to it.peerIdentity }
            if (!twoDevices) {
                val (g2, g3) = phones
                g2.relayTo = g3
                g3.relayTo = g2
            }
            val members = if (twoDevices) listOf(1, 2, EMERGENCY) else listOf(1, 2, 3)
            val rosterMsg = mapOf("t" to "roster", "devices" to idJson(roster), "names" to JoinProgress.wire(join.joined)) +
                (if (twoDevices) mapOf("members" to members) else emptyMap()) + host.tcsField(tcs, 1)
            phones.forEach { it.send(rosterMsg) }

            // 8. Dealings. A phone too old for two devices fails at the roster (it wants ids 1, 2 and 3).
            val dealings = mutableMapOf(1 to me.dealing())
            if (key != null) dealings[EMERGENCY] = key.dealing()
            for (g in phones) {
                dealings[g.id] = try {
                    host.expect(g, "dealing").bytes("dealing")
                } catch (e: com.vulti.engine.RemoteError) {
                    if (twoDevices) throw ProtocolException(UPDATE_OTHER_DEVICE) else throw e
                }
            }
            val dealingsMsg = mapOf("t" to "dealings", "dealings" to idJson(dealings))
            phones.forEach { it.send(dealingsMsg) }

            // 9. Private shares, this computer <-> each phone; with two devices also the key's, from 4 and to 4.
            for (g in phones) {
                g.send(mapOf("t" to "share", "from" to 1, "share" to B64.encode(me.shareFor(g.id.toUByte()))))
                if (key != null) g.send(mapOf("t" to "share", "from" to EMERGENCY, "share" to B64.encode(key.shareFor(g.id.toUByte()))))
            }
            val mine = mutableMapOf<UByte, ByteArray>(1u.toUByte() to me.shareFor(1u))
            val forKey = mutableMapOf<UByte, ByteArray>()
            if (key != null) {
                mine[EMERGENCY.toUByte()] = key.shareFor(1u)
                forKey[1u] = me.shareFor(EMERGENCY.toUByte())
                forKey[EMERGENCY.toUByte()] = key.shareFor(EMERGENCY.toUByte())
            }
            for (g in phones) {
                // Any order: with two devices one for this computer (no `to`) and one `to` 4.
                repeat(if (key != null) 2 else 1) {
                    val m = host.expect(g, "share")
                    if (m.int("from") != g.id) throw ProtocolException("share from the wrong device")
                    val target = if (m.containsKey("to")) m.int("to") else 1
                    val into = when {
                        target == 1 -> mine
                        target == EMERGENCY && key != null -> forKey
                        else -> throw ProtocolException("share for the wrong device")
                    }
                    if (into.containsKey(g.id.toUByte())) throw ProtocolException("share twice")
                    into[g.id.toUByte()] = m.bytes("share")
                }
            }

            // 10. Every device must have the same vault key; with two devices the key's share too.
            val ordered = members.map { dealings.getValue(it) }
            var share = me.finalize(ordered, mine)
            val emergency = key?.finalize(ordered, forKey)
            val vaultKey = share.vaultPublicKey()
            if (emergency != null && !emergency.vaultPublicKey().contentEquals(vaultKey)) throw ProtocolException("vault key mismatch")
            // Two devices: a picture key, should the user pick a picture; each device keeps
            // the key's share sealed under it with its own (SPEC.md 6.18).
            val picture = if (emergency != null) HiddenPicture() else null
            if (picture != null && emergency != null) share = share.withSealedKey(picture.seal(emergency))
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

            // 12. `done`, then save: the vault in its slot (with two devices flagged "key not checked"),
            // the decoy vault with an empty log in the decoy slot (no flag).
            // With two devices `done` carries the key's share (id 4), so the other device can show the key too,
            // and the picture key, so it keeps the key's share sealed under it as this computer does.
            // With three, `done` carries this computer's partial unlock instead, so each phone opens the vault too.
            val done = if (emergency != null) mapOf("t" to "done", "key" to B64.encode(emergency.toBytes()),
                    "picture_key" to B64.encode(picture!!.bytes()))
                else mapOf("t" to "done", "partial" to B64.encode(share.partialUnlock(vault.unlockChallenge())))
            // Saved here and read back before the other devices are told `done`: a home that went
            // meanwhile (its (+) run was ended) kept nothing, and then no device is left with a vault this one lacks.
            // (Failing before any device was told `done`, what was written here goes again: no other device saved
            // anything, and a vault only this computer holds opens nothing. Once one was told, it stays.)
            val noVaultBefore = vaults.noVaultMarked
            try {
                slot.save(VaultState(share.toBytes(), roster, vaultBytes, log.toBytes(), join.heard(1), keyUnchecked = emergency?.let { share.epoch() },
                    tcs = tcs.toMap()))
                vaults.keepVault(vaultBytes, roster)
                decoySlot.save(VaultState(share.toBytes(), roster, decoy.toBytes(), VaultLog().toBytes()))
                if (!vaults.holds(slot)) throw ProtocolException("not saved")
                com.vulti.engine.JoinSeam.telling?.invoke()
                phones[0].send(done)
            } catch (e: Throwable) {
                try { vaults.unsave(listOf(slot, decoySlot), vaultBytes, noVaultBefore) } catch (_: Throwable) {}
                throw e
            }
            phones.drop(1).forEach { it.send(done) }
            val session = VaultSession(vault, log, created.unlocked, slot, vaults.blobs, decoySlot, activity = vaults)
            // With a picture key the connection stays open through the key screens:
            // a picture made, or a check passed, on one device counts on the other.
            if (picture != null) return Created(session, emergency, picture, HostKeyLink(host, picture))
            // Let `done` leave before the connections close.
            Thread.sleep(150)
            host.close()
            return Created(session, emergency, picture)
        } catch (e: Throwable) {
            host.fail(if (e is CancelledException) "cancelled" else e.message ?: "setup failed")
            host.close()
            at.close()
            throw e
        }
    }

    companion object {
        /** The emergency key's id (`emergencyDeviceId()`). */
        const val EMERGENCY = 4
    }
}
