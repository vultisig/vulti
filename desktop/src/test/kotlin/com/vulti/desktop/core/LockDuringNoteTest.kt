package com.vulti.desktop.core

import com.vulti.engine.Outcome
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A sync that is noting the vault's logins for quick access as the vault
 * locks: a locked Get still has this device's piece of the code (SPEC.md
 * 6.23). A failure says the piece's number only, never a code or a secret.
 */
class LockDuringNoteTest : LoopbackHarness() {
    private fun open(): Phone {
        val a = phone("Pixel A"); val b = phone("Pixel B"); val c = phone("Pixel C")
        val host = a.hostSetup("home", 3)
        val qb = b.scan(a.setupQrs.next()); val qc = c.scan(a.setupQrs.next())
        a.vault = (host.next() as Outcome.SetupHosted).vault
        listOf(qb, qc).forEach { (it.next() as Outcome.SetupDone).vault!!.lock() }
        a.vault!!.add("site.com", "old", "p0", "", totp = uniffi.vulti_ffi.totpFromSecret("JBSWY3DPEHPK3PXP", "Site", "old"))
        a.approve(); a.quick.noteEntries(a.vault!!.vaultBytes, a.vault!!.contents.entries, a.vault); a.quick.rebuildIfApproved()
        return a
    }
    private fun held(a: Phone): String = a.get("site.com").single().totp.let { if (it == null) "no code" else "piece ${it.piece}, whole ${it.piece.toInt() == 0}" }

    @Test fun lockedAfterwards() { val a = open(); a.lock(); assertEquals("piece 1, whole false", held(a)) }

    @Test fun lockedWhileNoting() {
        val a = open(); val v = a.vault!!; val entries = v.contents.entries
        val inside = CountDownLatch(1); val go = CountDownLatch(1); var me: Thread? = null
        a.store.onLoadMain = { if (Thread.currentThread() === me) { inside.countDown(); go.await(20, SECONDS) } }
        val t = thread(start = false) { a.quick.noteEntries(v.vaultBytes, entries, v) }
        me = t; t.start(); assertTrue(inside.await(20, SECONDS), "the note began")
        a.lock()
        go.countDown(); t.join(20_000); a.store.onLoadMain = {}
        // As the apps do after every note, on their io thread.
        a.quick.rebuildIfApproved()
        assertEquals("piece 1, whole false", held(a))
    }
}
