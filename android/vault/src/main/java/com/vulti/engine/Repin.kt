package com.vulti.engine

/**
 * Refreshing a device's key (APP-PROTOCOL.md "Refreshing a device's key"):
 * a device of the vault whose ML-DSA key changed, with the same P-256 key,
 * is pinned again at an ordinary unlock once its share has opened the
 * vault. The same rules as the Apple apps' `Repin` (Refresh.swift).
 */
object Repin {
    class Refused(message: String) : ProtocolException(message)

    /**
     * The roster with device [id]'s pin replaced by [pin]: whole, with the
     * P-256 key the roster has for [id] (else it is Add device's), and no
     * other device's.
     */
    fun entry(roster: Map<Int, ByteArray>, id: Int, pin: ByteArray): Map<Int, ByteArray> {
        val kept = roster[id] ?: throw Refused("not one of this vault's devices")
        if (!Pins.valid(pin)) throw Refused("malformed identity")
        if (!Pins.same(kept, pin)) throw Refused("that device has a new key: add it again with Add device")
        if (roster.any { it.key != id && Pins.same(it.value, pin) }) throw Refused("that key is another device's")
        return roster + (id to pin)
    }

    /** [pin] is whole and differs from the roster's entry for [id] only in its ML-DSA key (one without an ML-DSA key is refused). */
    fun changed(roster: Map<Int, ByteArray>, id: Int, pin: ByteArray): Boolean {
        val kept = roster[id] ?: return false
        return Pins.valid(pin) && !kept.contentEquals(pin) && Pins.same(kept, pin)
    }

    /**
     * After an unlock with [peerId] opened the vault: the roster with its pin
     * as it showed it, and this device's [own], where either differs only in
     * its ML-DSA key. Null when nothing changes.
     */
    fun afterUnlock(roster: Map<Int, ByteArray>, me: Int, peerId: Int, peerPin: ByteArray, own: ByteArray?): Map<Int, ByteArray>? {
        var r = roster
        if (changed(r, peerId, peerPin)) r = try { entry(r, peerId, peerPin) } catch (e: Refused) { r }
        if (own != null && changed(r, me, own)) r = try { entry(r, me, own) } catch (e: Refused) { r }
        return if (r === roster) null else r
    }
}
