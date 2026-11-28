package com.vulti.desktop.platform.common

import com.vulti.desktop.platform.KeyProtection
import uniffi.vulti_ffi.VultiException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.interfaces.ECPublicKey
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KeyWindowTest {
    private var now = 1_000_000_000L
    private val clock = { now }
    private fun advanceMs(ms: Long) { now += ms * 1_000_000 }

    @Test fun authorizeNeedsAFreshUserCheck() {
        val gate = UserCheckGate(clock)
        val w = KeyWindow(gate, clock)
        assertFailsWith<VultiException.DeviceKey> { w.authorize(15_000) }
        assertFailsWith<VultiException.DeviceKey> { w.check() }
        gate.grant()
        w.authorize(15_000)
        w.check()
        advanceMs(14_999)
        w.check()
        advanceMs(2)
        assertFailsWith<VultiException.DeviceKey> { w.check() }
    }

    @Test fun oneCheckOpensOneWindow() {
        val gate = UserCheckGate(clock)
        val w = KeyWindow(gate, clock)
        gate.grant()
        w.authorize(1_000)
        assertFailsWith<VultiException.DeviceKey> { w.authorize(1_000) }
        assertFailsWith<VultiException.DeviceKey> { w.check() } // the failed authorize closed it
    }

    @Test fun aStaleCheckDoesNotCount() {
        val gate = UserCheckGate(clock)
        val w = KeyWindow(gate, clock)
        gate.grant()
        advanceMs(UserCheckGate.GRANT_TTL_MS + 1)
        assertFailsWith<VultiException.DeviceKey> { w.authorize(1_000) }
    }

    @Test fun revokeClosesTheWindowAndDropsAPendingCheck() {
        val gate = UserCheckGate(clock)
        val w = KeyWindow(gate, clock)
        gate.grant()
        w.authorize(60_000)
        w.revoke()
        assertFailsWith<VultiException.DeviceKey> { w.check() }
        gate.grant()
        w.revoke()
        assertFailsWith<VultiException.DeviceKey> { w.authorize(1_000) }
    }

    @Test fun gatedUserCheckGrantsOnlyOnYes() {
        val gate = UserCheckGate(clock)
        var answer = false
        val asked = mutableListOf<String>()
        val uc = GatedUserCheck(gate, { true }, { asked += it; answer })
        assertFalse(uc.verify("Get example.com"))
        assertFalse(gate.take())
        answer = true
        assertTrue(uc.verify("Get example.com"))
        assertTrue(gate.take())
        assertEquals(listOf("Get example.com", "Get example.com"), asked)
        // A throwing prompt is a no.
        assertFalse(GatedUserCheck(gate, { throw IllegalStateException() }, { throw IllegalStateException() }).verify("x"))
        assertFalse(GatedUserCheck(gate, { throw IllegalStateException() }, { true }).available())
    }

    @Test fun softDeviceKeyAgreesWithItsPeerOnlyInsideTheWindow() {
        val gate = UserCheckGate(clock)
        val w = KeyWindow(gate, clock)
        val kp = Ec.generate()
        var loads = 0
        val key = SoftDeviceKey(Ec.x963(kp.public as ECPublicKey), KeyProtection.SOFTWARE_KEYRING, w) { loads++; Ec.scalar(kp.private) }
        val peer = Ec.generate()
        val peerPub = Ec.x963(peer.public as ECPublicKey)
        assertFailsWith<VultiException.DeviceKey> { key.ecdh(peerPub) }
        assertEquals(0, loads, "no key material is read outside a window")
        gate.grant()
        key.authorize(15_000)
        assertContentEquals(Ec.ecdh(peer.private, key.publicKey), key.ecdh(peerPub))
        key.ecdh(peerPub)
        assertEquals(1, loads)
        key.revoke()
        assertFailsWith<VultiException.DeviceKey> { key.ecdh(peerPub) }
    }

    @Test fun softKeyBlobIsStableAndStored() {
        val store = MemoryStore()
        val (s1, p1) = SoftKeyBlob.loadOrCreate(store, "k")
        val (s2, p2) = SoftKeyBlob.loadOrCreate(store, "k")
        assertContentEquals(s1, s2)
        assertContentEquals(p1, p2)
        assertEquals(SoftKeyBlob.SIZE, store.map["k"]!!.size)
        store.map["k"] = ByteArray(10)
        assertFailsWith<VultiException.DeviceKey> { SoftKeyBlob.loadOrCreate(store, "k") }
    }

    @Test fun missingKeysSayWhy() {
        val k = MissingDeviceKey("Vulti needs a TPM or a system keyring (GNOME Keyring, KWallet)")
        assertEquals("Vulti needs a TPM or a system keyring (GNOME Keyring, KWallet)", k.unavailableReason)
        val e = assertFailsWith<VultiException.DeviceKey> { k.publicKey }
        assertEquals(k.unavailableReason, e.reason)
        k.revoke()
    }

    @Test fun lazyDeviceKeyRetriesAfterAFailure() {
        val gate = UserCheckGate(clock)
        val w = KeyWindow(gate, clock)
        var fail = true
        val kp = Ec.generate()
        val lazy = LazyDeviceKey(w) {
            if (fail) throw IllegalStateException("keyring not running")
            SoftDeviceKey(Ec.x963(kp.public as ECPublicKey), KeyProtection.SOFTWARE_KEYRING, w) { Ec.scalar(kp.private) }
        }
        assertEquals("keyring not running", lazy.unavailableReason)
        assertNull(lazy.loaded)
        lazy.revoke() // must not try to load
        fail = false
        assertNull(lazy.unavailableReason)
        assertEquals(KeyProtection.SOFTWARE_KEYRING, lazy.protection)
    }

    @Test fun secretFilesHideNamesAndAreOwnerOnly() {
        val dir = Files.createTempDirectory("vulti-secrets").resolve("s")
        val store = SecretFiles(dir)
        store.put("devicekey.provider", byteArrayOf(1, 2, 3))
        assertContentEquals(byteArrayOf(1, 2, 3), store.get("devicekey.provider"))
        val names = Files.list(dir).use { s -> s.map { it.fileName.toString() }.toList() }
        assertEquals(listOf(SecretFiles.fileName("devicekey.provider")), names)
        assertFalse(names.single().contains("devicekey"))
        if (OwnerFiles.posix) {
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir)))
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(store.file("devicekey.provider"))))
        }
        store.delete("devicekey.provider")
        assertNull(store.get("devicekey.provider"))
        // Sealing is applied.
        val sealed = SecretFiles(dir, seal = { _, b -> b.map { (it + 1).toByte() }.toByteArray() }, open = { _, b -> b.map { (it - 1).toByte() }.toByteArray() })
        sealed.put("x", byteArrayOf(5))
        assertContentEquals(byteArrayOf(6), Files.readAllBytes(sealed.file("x")))
        assertContentEquals(byteArrayOf(5), sealed.get("x"))
    }

    private class MemoryStore : com.vulti.desktop.platform.SecretStore {
        val map = HashMap<String, ByteArray>()
        override fun get(name: String) = map[name]?.copyOf()
        override fun put(name: String, value: ByteArray) { map[name] = value.copyOf() }
        override fun delete(name: String) { map.remove(name) }
    }
}
