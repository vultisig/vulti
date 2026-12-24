package com.vulti.app

import com.vulti.engine.Home
import com.vulti.engine.Homes
import com.vulti.engine.OneDevice
import com.vulti.engine.OutsideFlows
import com.vulti.engine.QuickTier
import com.vulti.engine.VaultSession
import uniffi.vulti_ffi.ownIdentity
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import uniffi.vulti_ffi.DeviceKeyProvider
import uniffi.vulti_ffi.IdentityKeyProvider
import uniffi.vulti_ffi.Totp
import uniffi.vulti_ffi.TotpAlgorithm
import java.io.File
import java.math.BigInteger
import java.nio.file.Files
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.concurrent.Executor
import javax.crypto.KeyAgreement

/**
 * A run outside the app (the system's fill, the share sheet, a passkey) on
 * the phone's real files (FileStore.kt `HomeDirs`): what FillActivity,
 * ShareActivity and PasskeyActivity run through
 * ([com.vulti.engine.OutsideFlow], from Controller.beginOutside), with two
 * vaults that keep the same site and username and different secrets.
 * Needs the core's host build; skipped without it.
 */
class OutsideFilesTest {
    private val root = File(Files.createTempDirectory("vo").toFile(), "vulti")

    private fun pair() = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private fun fixed(n: BigInteger): ByteArray {
        val b = n.toByteArray(); val from = b.copyOfRange(maxOf(0, b.size - 32), b.size)
        return ByteArray(32).also { from.copyInto(it, 32 - from.size) }
    }
    private fun x963(k: PublicKey) = (k as ECPublicKey).let { byteArrayOf(4) + fixed(it.w.affineX) + fixed(it.w.affineY) }

    /** The quick key in software, always approved. */
    private inner class Key : DeviceKeyProvider {
        private val p = pair()
        val publicKey: ByteArray = x963(p.public)
        override fun ecdh(peerPublicKey: ByteArray): ByteArray {
            val point = ECPoint(BigInteger(1, peerPublicKey.copyOfRange(1, 33)), BigInteger(1, peerPublicKey.copyOfRange(33, 65)))
            val peer = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, (p.public as ECPublicKey).params))
            return KeyAgreement.getInstance("ECDH").run { init(p.private); doPhase(peer, true); generateSecret() }
        }
    }

    private inner class Identity : IdentityKeyProvider {
        private val p = pair()
        private val seed = uniffi.vulti_ffi.newPqIdentitySeed()
        override fun publicKey() = x963(p.public)
        override fun sign(message: ByteArray): ByteArray = Signature.getInstance("SHA256withECDSA").run { initSign(p.private); update(message); sign() }
        override fun pqSeed(): ByteArray = seed.copyOf()
    }

    private fun core(): Boolean = try { uniffi.vulti_ffi.normalizeHost("a.example"); true } catch (e: Throwable) { false }

    /** Every file under [dir], by path, with its bytes. */
    private fun bytesUnder(dir: File): Map<String, List<Byte>> =
        dir.walkTopDown().filter { it.isFile }.associate { it.relativeTo(dir).path to it.readBytes().toList() }

    @Test fun aRunOutsideTheAppStaysInTheVaultItBeganInOnTheRealFiles() {
        assumeTrue("needs the core's host build (cargo build -p vulti-ffi) and JNA's desktop jar", core())
        val key = Key(); val id = Identity()
        val homes = Homes(HomeDirs(root), key) { v -> QuickTier(v, key, 60_000, publicKey = { key.publicKey }) }
        homes.all.forEach { it.vaults.ensureSlots() }
        fun vault(h: Home, name: String, password: String, secret: String): VaultSession {
            h.quick.approved()
            val s = OneDevice.commit(h.vaults, OneDevice.prepare(h.vaults.locate(name), ownIdentity(id)))
            s.add("bank.example", "sam", password, "", totp = Totp(secret, "", "", 6u, 30u, TotpAlgorithm.SHA1, 0u, false))
            h.quick.noteEntries(s.vaultBytes, s.contents.entries, s)
            h.quick.rebuildIfApproved()
            return s
        }
        val h0 = homes.front
        val first = vault(h0, "one", "pw-A", "JBSWY3DPEHPK3PXP")
        val h1 = homes.addSecond()!!
        val second = vault(h1, "two", "pw-B", "KRSXG5CTMVRXEZLUKRSXG5CT")
        assertTrue(homes.keepNew(h1))
        first.lock(); second.lock(); h0.quick.locked(); h1.quick.locked()
        assertTrue(homes.bringToFront(0))
        assertTrue(File(root, "homes/0/quick.bin").isFile && File(root, "homes/1/quick.bin").isFile)
        // What each vault's own files keep for the login: the run is checked against these.
        h0.quick.approved(); val ownA = h0.quick.lookup("bank.example").single()
        h1.quick.approved(); val ownB = h1.quick.lookup("bank.example").single()
        assertNotEquals("the two vaults keep different passwords for the same login", ownA.password, ownB.password)
        assertNotEquals("and different code secrets", ownA.totp!!.secret, ownB.totp!!.secret)

        // The run begins with the first vault in front, and lists its login.
        val flow = OutsideFlows(homes, { null }, Executor { it.run() }) { null }.begin()
        flow.quick.approved()
        val listed = flow.quick.lookup("bank.example")
        assertEquals(listOf(ownA.password), listed.map { it.password })
        // While it shows, the other vault is refused the front.
        flow.shown()
        assertFalse("refused while the run shows", homes.bringToFront(1))
        assertTrue(homes.front === h0)
        assertTrue("its pick is filled", flow.filled("bank.example", listed, 3))
        // In the background, the other vault is brought forward in the app; then a pick is made in the run.
        flow.hidden()
        assertTrue(homes.bringToFront(1))
        assertEquals("1", File(root, "front").readText())
        val other = bytesUnder(File(root, "homes/1"))
        h0.quick.approved()
        val found = h0.quick.find("bank").first { it.site == "bank.example" }
        assertTrue("the run is over", flow.gone)
        assertFalse("nothing is filled", flow.filled("bank.example", listed, 3))
        assertFalse(flow.filledOn("other.example", found))
        assertFalse(flow.filledInApp(found))
        assertNull("no code is asked for", flow.askCodeBack("bank.example", listed.single()))
        assertNull(flow.vault)
        // What the run still reads is its own vault's, never the one in front now.
        flow.quick.approved()
        assertEquals(listOf(ownA.password), flow.quick.lookup("bank.example").map { it.password })
        assertEquals("no file of the vault now in front was written by the run", other, bytesUnder(File(root, "homes/1")))
        flow.end()
        assertFalse(homes.held)
    }

    /**
     * Delete vault on the real files: the first vault's folder goes and the
     * second stays homes/1 (no folder is renamed). What was made for the
     * home that went (its store, quick tier and a run outside the app that
     * was still up) writes nothing afterwards. After a restart the vault is
     * still homes/1 and works, and (+) makes homes/0.
     */
    @Test fun afterADeleteNothingMadeForTheHomesThatWentWritesOnTheRealFiles() {
        assumeTrue("needs the core's host build (cargo build -p vulti-ffi) and JNA's desktop jar", core())
        val key = Key(); val id = Identity()
        val homes = Homes(HomeDirs(root), key) { v -> QuickTier(v, key, 60_000, publicKey = { key.publicKey }) }
        homes.all.forEach { it.vaults.ensureSlots() }
        fun vault(h: Home, name: String, password: String): VaultSession {
            h.quick.approved()
            val s = OneDevice.commit(h.vaults, OneDevice.prepare(h.vaults.locate(name), ownIdentity(id)))
            s.add("bank.example", "sam", password, "")
            h.quick.noteEntries(s.vaultBytes, s.contents.entries, s)
            h.quick.rebuildIfApproved()
            return s
        }
        val h0 = homes.front
        val first = vault(h0, "one", "pw-A")
        val h1 = homes.addSecond()!!
        val second = vault(h1, "two", "pw-B")
        assertTrue(homes.keepNew(h1))
        second.lock(); h1.quick.locked()
        assertTrue(homes.bringToFront(0))
        // A run outside the app is still up for the first vault when it is deleted.
        val flow = OutsideFlows(homes, { null }, Executor { it.run() }) { null }.begin()
        val secondMain = File(root, "homes/1/main.vault").readBytes()
        val kept = homes.delete(h0, first.slot, first.decoySlot)
        // No folder is renamed: the second vault stays homes/1, with the objects it had.
        assertTrue(homes.all.size == 1 && kept === h1 && kept.number == 1)
        assertFalse(File(root, "homes/0").exists())
        assertFalse(File(root, "homes/removing").exists())
        assertEquals("1", File(root, "front").readText())
        assertTrue(File(root, "homes/1/main.vault").readBytes().contentEquals(secondMain))
        val after = bytesUnder(File(root, "homes/1"))
        // Every way the objects of the home that went could still write.
        h0.files.addInbox(byteArrayOf(1, 2, 3)); h0.files.saveMain(byteArrayOf(8)); h0.files.saveQuick(byteArrayOf(7)); h0.files.saveActivity(byteArrayOf(6))
        h0.quick.approved()
        try { h0.quick.saveLocked("late.example", "l", "late") } catch (_: Exception) {}
        try { h0.quick.used("bank.example", "sam") } catch (_: Exception) {}
        assertTrue("the run of the vault that went is over", flow.gone)
        assertFalse(flow.filled("bank.example", emptyList(), 3))
        try { flow.quick.approved(); flow.quick.saveLocked("late.example", "o", "late-outside") } catch (_: Exception) {}
        assertEquals("nothing reached the vault that stayed", after, bytesUnder(File(root, "homes/1")))
        assertFalse("and the folder of the home that went did not come back", File(root, "homes/0").exists())
        kept.quick.approved()
        assertEquals(listOf("pw-B"), kept.quick.lookup("bank.example").map { it.password })
        kept.quick.approved()
        assertTrue(kept.quick.lookup("late.example").isEmpty())
        // Past the gate (the second layer), a write of the home that went can only land where its folder was:
        // a bare folder, which is no home and never the other vault's.
        val settled = bytesUnder(File(root, "homes/1"))
        File(root, "homes/0/inbox").mkdirs()
        File(root, "homes/0/inbox/late").writeBytes(byteArrayOf(9))
        assertEquals(settled, bytesUnder(File(root, "homes/1")))
        // A restart: the vault is still homes/1, alone, in front, and still works.
        val again = Homes(HomeDirs(root), key) { v -> QuickTier(v, key, 60_000, publicKey = { key.publicKey }) }
        assertEquals(listOf(1), again.all.map { it.number })
        assertEquals(1, again.front.number)
        again.front.quick.approved()
        assertEquals(listOf("pw-B"), again.front.quick.lookup("bank.example").map { it.password })
        again.front.quick.approved()
        again.front.quick.saveLocked("new.example", "n", "pw-new")
        assertTrue(File(root, "homes/1/inbox").list().orEmpty().isNotEmpty())
        assertTrue("the late write is still only a bare folder", File(root, "homes/0/inbox/late").isFile)
        // (+) then makes homes/0, with nothing of that bare folder in it.
        val plus = again.addSecond()!!
        assertEquals(0, plus.number)
        assertTrue(File(root, "homes/0/new").isFile && File(root, "homes/0/slots").isDirectory)
        assertFalse(File(root, "homes/0/inbox/late").exists())
        assertEquals(1, again.front.number)
        again.discardNew()
        assertFalse(File(root, "homes/0").exists())
        assertEquals(listOf(1), again.all.map { it.number })
    }

    /**
     * A home (+) made that holds a share is never discarded (a share saved
     * by Add device may be all this phone has of a vault whose other devices
     * already count it in): the engine's homes on the phone's real files,
     * then a start.
     */
    @Test fun aNewHomeThatHoldsAShareIsNeverDiscardedOnTheRealFiles() {
        assumeTrue("needs the core's host build (cargo build -p vulti-ffi) and JNA's desktop jar", core())
        val key = Key()
        fun fresh(): Pair<Homes, Home> {
            root.deleteRecursively()
            val h = Homes(HomeDirs(root), key) { v -> QuickTier(v, key, 60_000, publicKey = { key.publicKey }) }
            h.front.vaults.ensureSlots()
            h.front.vaults.keepVault(byteArrayOf(1, 2, 3))
            return h to h.addSecond()!!
        }
        val share = File(root, "homes/1/slots/share")
        // Only its fillers: Cancel removes it.
        val (none, bare) = fresh()
        assertFalse(none.newHoldsVault(bare))
        assertTrue("nothing saved: the new home goes", none.discardNew())
        assertFalse(File(root, "homes/1").exists())
        // A share saved and the public bytes not written: the run's end keeps it, in front.
        val (h, made) = fresh()
        share.writeBytes(byteArrayOf(9))
        assertTrue(h.newHoldsVault(made))
        assertFalse("a home that holds a share is not discarded", h.discardNew())
        assertEquals(listOf(0, 1), h.all.map { it.number }.sorted())
        assertEquals(1, h.front.number)
        assertFalse(File(root, "homes/1/new").exists())
        assertArrayEquals(byteArrayOf(9), share.readBytes())
        Homes(HomeDirs(root), key) { v -> QuickTier(v, key, 60_000, publicKey = { key.publicKey }) }.let { again ->
            assertEquals("and a start keeps it", listOf(0, 1), again.all.map { it.number }.sorted())
            assertEquals(1, again.front.number)
            assertArrayEquals(byteArrayOf(9), share.readBytes())
        }
        // The same when the app says a vault was saved in it.
        val (k, kept) = fresh()
        share.writeBytes(byteArrayOf(9))
        assertTrue(k.keepNew(kept))
        assertTrue(share.exists() && !File(root, "homes/1/new").exists())
        // Add device that saved everything and opened nothing: Done keeps it.
        val (p, whole) = fresh()
        whole.vaults.keepVault(byteArrayOf(4, 5, 6))
        share.writeBytes(byteArrayOf(9))
        assertFalse(p.discardNew())
        val again = Homes(HomeDirs(root), key) { v -> QuickTier(v, key, 60_000, publicKey = { key.publicKey }) }
        assertArrayEquals(byteArrayOf(4, 5, 6), again.home(1)!!.vaults.homeVault())
        assertArrayEquals(byteArrayOf(9), share.readBytes())
        assertEquals(1, again.front.number)
        // The only vault deleted with a removal noted for homes/0: the re-made homes/0 is no removal's.
        val one = Homes(HomeDirs(File(root, "solo")), key) { v -> QuickTier(v, key, 60_000, publicKey = { key.publicKey }) }
        one.front.vaults.ensureSlots()
        one.front.vaults.keepVault(byteArrayOf(1))
        one.delete(one.front)
        assertFalse(File(root, "solo/homes/removing").exists())
        assertTrue(File(root, "solo/homes/0/slots").isDirectory && !File(root, "solo/homes/0/removing").exists())
        val solo = Homes(HomeDirs(File(root, "solo")), key) { v -> QuickTier(v, key, 60_000, publicKey = { key.publicKey }) }
        assertEquals(listOf(0), solo.all.map { it.number })
        assertTrue("and a start leaves it", File(root, "solo/homes/0/slots").isDirectory)
    }
}
