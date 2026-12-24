// Setup that does not finish (docs/APP-PROTOCOL.md): a device that leaves in
// the middle, and one that cannot be reached. Neither leaves half a vault, and
// the same devices can set up afterwards.
import com.vulti.engine.*
import uniffi.vulti_ffi.*

/** A device that scans a setup code, connects, and leaves before `confirmed`. */
private fun leaveAfterFinish(net: LocalNet, host: String, qr: String) {
    val offer = splitQr(qr).qr
    val c = FrameConnection.connect(net.advertised.getValue(host))
    val responder = SessionResponder(offer, SoftwareIdentity(), null)
    c.send(mapOf("t" to "hello", "sid" to hex(readOffer(offer).sessionId), "response" to B64.encode(responder.response())))
    responder.complete(c.receive().bytes("finish")).close()
    c.close()
}

private fun Outcome.failed() = this is Outcome.Failed

fun setupFailTest(net: LocalNet) {
    // ---- three devices: the first guest is in, the second leaves ----
    run {
        val g = Device("Pixel F1", net); val h = Device("Pixel F2", net); val i = Device("Pixel F3", net)
        val slots = listOf(g, h).map { it.store.slotCount }
        val outG = g.async { g.biometrics(); it.hostSetup(g.vaults.locate("cut"), 3) }
        val outH = h.scan(g.setupQrs.next().second)
        val (step, qr) = g.setupQrs.next()
        check(step == 2, "setup cut: the host shows the second code once the first device joined")
        leaveAfterFinish(net, "Pixel F1", qr)
        val rG = outG.next(); val rH = outH.next()
        check(rG.failed() && rH.failed(), "setup cut: a device that leaves mid-setup fails it on the host and the other guest ($rG / $rH)")
        check(listOf(g, h).all { !it.vaults.hasVault() && it.stored("cut") == null } && listOf(g, h).map { it.store.slotCount } == slots,
            "setup cut: neither keeps a share, a main vault or a new slot")
        check(eventually { net.advertised.isEmpty() }, "setup cut: the host stops advertising")

        val (oG, outs) = phoneSetup(g, listOf(h, i), "cut")
        check(oG is Outcome.SetupHosted && outs.all { it is Outcome.SetupDone }, "setup cut: the same name and devices set up afterwards ($oG / $outs)")
        (oG as? Outcome.SetupHosted)?.let { it.vault.lock(); it.link?.close(); it.check?.close(); it.emergency?.destroy() }
    }

    // ---- two devices: the only guest leaves ----
    run {
        val g = Device("Pixel F4", net)
        val slots = g.store.slotCount
        val out = g.async { g.biometrics(); it.hostSetup(g.vaults.locate("pair"), 2) }
        leaveAfterFinish(net, "Pixel F4", g.setupQrs.next().second)
        val r = out.next()
        check(r.failed() && !g.vaults.hasVault() && g.stored("pair") == null && g.store.slotCount == slots,
            "setup cut, two devices: the host fails and keeps nothing ($r)")
    }

    // ---- the device showing the code cannot be reached ----
    run {
        val away = LocalNet() // another network: the guest's finder never sees it
        val g = Device("Pixel F5", away); val h = Device("Pixel F6", LocalNet())
        val slots = h.store.slotCount
        val out = g.async { g.biometrics(); it.hostSetup(g.vaults.locate("far"), 2) }
        val qr = g.setupQrs.next().second
        val r = h.scan(qr).next()
        check(r == Outcome.Failed("no hub found"), "join unreachable: the guest says the other device was not found ($r)")
        check(!h.vaults.hasVault() && h.stored("far") == null && h.store.slotCount == slots, "join unreachable: the guest keeps nothing")

        // Try again on the host's network, with the code still on its screen.
        val near = Device("Pixel F7", away)
        val again = near.scan(qr).next()
        val hosted = out.next()
        check(again is Outcome.SetupDone && hosted is Outcome.SetupHosted, "join unreachable: the code still works once the device is in reach ($again / $hosted)")
        (hosted as? Outcome.SetupHosted)?.let { it.vault.lock(); it.link?.close(); it.check?.close(); it.emergency?.destroy() }
    }
}
