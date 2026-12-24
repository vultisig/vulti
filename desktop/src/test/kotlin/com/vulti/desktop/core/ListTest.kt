package com.vulti.desktop.core

import com.vulti.engine.*
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.SetupSession
import uniffi.vulti_ffi.UnlockedVault
import uniffi.vulti_ffi.Vault
import uniffi.vulti_ffi.VaultLog
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The vault list the core holds (`list_model.rs`), on a real vault. */
class ListTest {
    private fun realVault(): Pair<Vault, UnlockedVault> {
        val ids = listOf<UByte>(1u, 2u, 3u)
        val setup = ids.map { SetupSession(it, ByteArray(32) { 7 }) }
        val dealings = setup.map { it.dealing() }
        val shares = ids.map { me -> setup[me.toInt() - 1].finalize(dealings, ids.zip(setup).associate { (d, s) -> d to s.shareFor(me) }) }
        val vault = Vault.create(shares[0])
        val c = vault.unlockChallenge()
        return vault to vault.unlock(shares[0].publicShares(), listOf(shares[0].partialUnlock(c), shares[1].partialUnlock(c)))
    }

    /** [VaultSession.lock] destroys the unlocked vault: a list a screen still has must hold nothing of it, at once and not when it is collected. */
    @Test fun `a list asked from several threads is empty once its vault is locked`() {
        val (vault, unlocked) = realVault()
        val log = VaultLog()
        repeat(50) { i -> log.add(unlocked.sealEntry(vault, Entry("%032x".format(i), "site$i.com", "me", "p", "", false, 1u, 1u, false))) }
        val held = HeldList.of(unlocked.reconcile(vault, log, 9u))
        fun asked(q: String) = held.view(q, Sort.NAME, Kind.ALL, null, false, emptyMap()).visible.size
        assertEquals(50, asked(""))
        val stop = java.util.concurrent.atomic.AtomicBoolean()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        val seen = List(4) { t -> pool.submit<Set<Int>> { HashSet<Int>().also { while (!stop.get()) it += asked("site".take(1 + t)) } } }
        Thread.sleep(50)
        unlocked.destroy()
        assertEquals(0, asked(""))
        assertEquals(0, asked("site"))
        stop.set(true)
        // Before, during and after: the whole list or none of it, and no thread failed.
        for (s in seen) assertTrue((s.get() - setOf(0, 50)).isEmpty())
        pool.shutdown()
        assertTrue(held.site("site1.com", emptyMap()).isEmpty() && held.folders(emptySet()).isEmpty())
    }
}
