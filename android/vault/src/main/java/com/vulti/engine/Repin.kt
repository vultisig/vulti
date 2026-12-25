package com.vulti.engine

import uniffi.vulti_ffi.PinRefused
import uniffi.vulti_ffi.pinAllowed
import uniffi.vulti_ffi.pinRefreshed
import uniffi.vulti_ffi.pinToRefresh

/**
 * Refreshing a device's key (APP-PROTOCOL.md "Refreshing a device's key"):
 * a device of the vault whose ML-DSA key changed, with the same P-256 key,
 * is pinned again at an ordinary unlock once its share has opened the
 * vault. The rules are the core's (`roster.rs`).
 */
object Repin {
    class Refused(message: String) : ProtocolException(message)

    /**
     * The roster with device [id]'s pin replaced by [pin]: whole, with the
     * P-256 key the roster has for [id] (else it is Add device's), and no
     * other device's.
     */
    fun entry(roster: Map<Int, ByteArray>, id: Int, pin: ByteArray): Map<Int, ByteArray> {
        if (RustCore.roster) try { pinAllowed(ids(roster), id.toUByte(), pin) } catch (e: PinRefused) {
            throw Refused(when (e) {
                is PinRefused.NotThisVault -> "not one of this vault's devices"
                is PinRefused.Malformed -> "malformed identity"
                is PinRefused.NewKey -> "that device has a new key: add it again with Add device"
                is PinRefused.AnotherDevice -> "that key is another device's"
            })
        } else {
            val kept = roster[id] ?: throw Refused("not one of this vault's devices")
            if (!Pins.valid(pin)) throw Refused("malformed identity")
            if (!Pins.same(kept, pin)) throw Refused("that device has a new key: add it again with Add device")
            if (roster.any { it.key != id && Pins.same(it.value, pin) }) throw Refused("that key is another device's")
        }
        return roster + (id to pin)
    }

    /** [pin] is whole and differs from the roster's entry for [id] only in its ML-DSA key (one without an ML-DSA key is refused). */
    fun changed(roster: Map<Int, ByteArray>, id: Int, pin: ByteArray): Boolean {
        val kept = roster[id] ?: return false
        return if (RustCore.roster) pinRefreshed(kept, pin) else Pins.valid(pin) && !kept.contentEquals(pin) && Pins.same(kept, pin)
    }

    /** Device [id] is pinned again as [pin] once the vault has opened with it: [changed], and a pin [entry] takes. */
    private fun toRefresh(roster: Map<Int, ByteArray>, id: Int, pin: ByteArray): Boolean =
        if (RustCore.roster) pinToRefresh(ids(roster), id.toUByte(), pin)
        else changed(roster, id, pin) && try { entry(roster, id, pin); true } catch (e: Refused) { false }

    /** A roster's ids are 1 to 3. */
    private fun ids(roster: Map<Int, ByteArray>): Map<UByte, ByteArray> = roster.mapKeys { it.key.toUByte() }

    /**
     * After an unlock with [peerId] opened the vault: the roster with its pin
     * as it showed it, and this device's [own], where either differs only in
     * its ML-DSA key. Null when nothing changes.
     */
    fun afterUnlock(roster: Map<Int, ByteArray>, me: Int, peerId: Int, peerPin: ByteArray, own: ByteArray?): Map<Int, ByteArray>? {
        var r = roster
        if (toRefresh(r, peerId, peerPin)) r = r + (peerId to peerPin)
        if (own != null && toRefresh(r, me, own)) r = r + (me to own)
        return if (r === roster) null else r
    }
}
