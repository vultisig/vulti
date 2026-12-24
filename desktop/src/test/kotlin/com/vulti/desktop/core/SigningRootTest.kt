// A key change with a device whose app is from before the signing root (0.1.6
// to 0.1.12): this computer's new share would have none, so SSH keys two
// devices sign with would stop working (docs/SPEC.md 6.31). It asks before
// any device has saved; Cancel leaves every device as it was. The engine's
// own checks are in android/engine-test/SigningRootTests.kt.
package com.vulti.desktop.core

import com.vulti.engine.*
import uniffi.vulti_ffi.*
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SigningRootTest : LoopbackHarness() {
    private fun root(p: Phone): Pair<Boolean, UInt> {
        p.approve()
        val at = p.vaults.locate("home")
        try { return KeyShare.fromBytes(at.slot.state!!.share).use { it.hasSigningRoot() to it.epoch() } } finally { at.close() }
    }

    /** [p] scans the export's code [text] as an old app: no `sign` in its dealing, no `s` in its parts. True: saved. */
    private fun oldAppScans(p: Phone, text: String): LinkedBlockingQueue<Boolean> {
        val end = LinkedBlockingQueue<Boolean>()
        thread(isDaemon = true) { end.put(try { oldApp(p, text); true } catch (e: Exception) { false }) }
        return end
    }

    private fun oldApp(p: Phone, text: String) {
        fun without(field: String, blob: ByteArray): ByteArray {
            val o = Json.parseObject(String(blob))
            check(field in o)
            return Json.write(o - field).toByteArray()
        }
        fun ids(o: Any?) = (o as Map<*, *>).entries.associate { (k, v) -> (k as String).toInt() to B64.decode(v as String) }.toSortedMap()
        fun wire(m: Map<Int, ByteArray>) = m.entries.associate { it.key.toString() to B64.encode(it.value) }
        val scan = readScan(text)
        p.approve()
        val at = p.vaults.locate(scan.vaultName)
        val state = at.slot.state!!
        val me = state.deviceId
        val responder = SessionResponder(scan.qr, p.identity, state.others())
        val c = FrameConnection.connect(net.advertised.filterKeys { !net.autoAds.containsKey(it) }.values.single())
        try {
            c.send(mapOf("t" to "hello", "sid" to hex(readOffer(scan.qr).sessionId), "response" to B64.encode(responder.response())))
            val session = responder.complete(c.receive().bytes("finish"))
            fun send(m: JsonObject) = c.send(mapOf("t" to "s", "c" to B64.encode(session.seal(Json.write(m).toByteArray()))))
            fun next(t: String): JsonObject {
                while (true) {
                    val f = c.receive()
                    if (f.type != "s") continue
                    val m = Json.parseObject(String(session.open(f.bytes("c"))))
                    if (m.type == "error") error("host: ${m["reason"]}")
                    if (m.type == t) return m
                }
            }
            next("emergency_request")
            send(mapOf("t" to "emergency_ready"))
            val who = (next("emergency_deal")["participants"] as List<*>).map { (it as Number).toByte() }.toByteArray()
            val current = KeyShare.fromBytes(state.share)
            val s = ReshareSession(current, who)
            fun part(to: Int) = without("s", s.shareFor(to.toUByte()))
            send(mapOf("t" to "dealing", "dealing" to B64.encode(without("sign", s.dealing())),
                "shares" to wire((emergencyMembers(who).map { it.toInt() } - me).associateWith { part(it) })))
            val m = next("dealings")
            val share = emergencyFinalize(me.toUByte(), current.publicShares(), who, ids(m["dealings"]).values.toList(),
                (ids(m["shares"]) + (me to part(me))).mapKeys { it.key.toUByte() })
            send(mapOf("t" to "ready", "vault_key" to B64.encode(share.vaultPublicKey())))
            next("emergency_commit")
            p.vaults.reshared(at, share.toBytes(), state.roster)
            send(mapOf("t" to "saved"))
            next("done")
        } finally { c.close(); at.close() }
    }

    @Test fun thisComputerAsksBeforeAnyDeviceSaves() {
        val (d, a, b) = newVault()
        val before = root(a)
        assertTrue(before.first && root(b) == before)

        // This computer shows the codes. The other current phone asks too: it says Continue.
        fun export(): Triple<Screen.RootLossAsk, LinkedBlockingQueue<Outcome>, LinkedBlockingQueue<Boolean>> {
            d.model.openExportKey()
            d.screen<Screen.ExportKey>("export")
            d.model.makeEmergencyKey(false, "correct horse battery", "correct horse battery")
            val first = d.screen<Screen.ShowCode>("first code", 60_000) { it.title == "Scan with your other device" }
            val qa = a.scan(first.qr)
            val second = d.screen<Screen.ShowCode>("second code") { it.title == "Now scan with your third device" }
            val old = oldAppScans(b, second.qr)
            return Triple(d.screen<Screen.RootLossAsk>("asked"), qa, old)
        }
        val (_, qa, old) = export()
        assertEquals(1, a.rootAsks, "the phone was asked as well, before its ready")
        d.model.answerRootLoss(false)
        assertTrue(qa.next() is Outcome.Failed)
        assertFalse(old.next(), "the old app heard that the run ended")
        d.await("cancelled") { it.screen is Screen.Home }
        assertEquals(listOf(before, before), listOf(root(a), root(b)), "no device saved")
        unlockHosted(d, a)
        assertFalse(d.state.keyNotSaved)
        a.lock()

        // Continue: the key is made, and every device moves on, with no root.
        val (ask, again, saved) = export()
        assertTrue(ask.before is Screen.Busy)
        d.model.answerRootLoss(true)
        d.screen<Screen.KeyShown>("the key", 60_000)
        val o = again.next()
        assertTrue(o is Outcome.EmergencyKeyMade, "the phone: $o")
        lockOpened(o)
        assertTrue(saved.next())
        val after = false to before.second + 1u
        assertEquals(listOf(after, after), listOf(root(a), root(b)))
        d.model.done()
        d.await("the list") { it.unlocked && it.screen == Screen.VaultList }
        d.lock()

        // Every app current again: a phone hosts, this computer scans. The root is made anew, and nothing is asked.
        val host = a.exportKey("home", "correct horse battery")
        d.model.startScan(); d.screen<Screen.Scan>("scan")
        d.model.scanned(a.emergencyQrs.next().second)
        val qb = b.scan(a.emergencyQrs.next().second)
        val made = listOf(host.next(), qb.next())
        assertTrue(made.all { it is Outcome.EmergencyKeyMade }, "$made")
        made.forEach { lockOpened(it) }
        assertEquals(listOf(true, true), listOf(root(a).first, root(b).first))
        assertEquals(2, a.rootAsks, "not asked with current apps")
    }

    /** This computer scans: it asks before its `ready`, and leaving the question is Cancel. */
    @Test fun aScanningComputerAsksToo() {
        val (d, a, b) = newVault()
        d.lock()
        val before = root(a)
        for (yes in listOf(false, true)) {
            val host = a.exportKey("home", "correct horse battery")
            d.model.startScan(); d.screen<Screen.Scan>("scan")
            d.model.scanned(a.emergencyQrs.next().second)
            val old = oldAppScans(b, a.emergencyQrs.next().second)
            d.screen<Screen.RootLossAsk>("asked")
            assertEquals(0, a.rootAsks, "the host asks once every guest is ready")
            if (yes) d.model.answerRootLoss(true) else d.model.back()
            val h = host.next()
            assertEquals(yes, h is Outcome.EmergencyKeyMade, "$h")
            assertEquals(yes, old.next())
            if (!yes) { d.await("cancelled") { it.screen is Screen.Home }; assertEquals(listOf(before, before), listOf(root(a), root(b))) }
            else { lockOpened(h); assertEquals(1, a.rootAsks); assertFalse(root(a).first) }
        }
    }
}
