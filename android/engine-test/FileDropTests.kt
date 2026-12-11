// Drops (docs/APP-PROTOCOL.md "Drops"): a file handed to the vault's other
// devices, outside the vault, over the link and between locked devices.
import com.vulti.engine.*
import uniffi.vulti_ffi.*

fun fileDropTest(net: LocalNet) {
    val hub = net.hub("FileDrop Mac")
    val a = Device("FileDrop A", net)
    val b = Device("FileDrop B", net)
    check(setupVault(hub, a, b, "filedrop"), "file drop: a vault on two devices")
    check(unlockBoth(a, b, "filedrop"), "file drop: both unlock")
    val ha = a.vaults.drops!!
    val hb = b.vaults.drops!!
    check(a.vault!!.dropHub() === ha, "file drop: the open vault is the main one, with drops")
    check(eventually { a.vaults.peerKeys().any { it.contentEquals(b.key.publicKey) } && b.vaults.peerKeys().any { it.contentEquals(a.key.publicKey) } },
        "file drop: each learns the other's quick key over the link")

    // Three chunks and a bit, so it is asked for in pieces.
    val big = ByteArray(fileChunkSize().toInt() * 3 + 1234) { (it * 31 % 251).toByte() }
    val entriesBefore = a.entries().size
    val d = ha.drop(big, "clip.mov", "video/quicktime", "FileDrop A", a.key.publicKey)
    check(d.mine && d.have && d.size == big.size.toLong() && d.tickets.keys == setOf(Vaults.keyId(b.key.publicKey)),
        "file drop: sealed here with a ticket for the other device only")
    check(a.entries().size == entriesBefore, "file drop: nothing joins the vault")
    check(eventually { hb.store.get(d.id) != null }, "file drop: the other device hears of it")
    val got = hb.store.get(d.id)
    check(got != null && !got.mine && !got.have && got.size == d.size, "file drop: listed there, not taken yet")
    val approvals = b.approvals
    b.biometrics()
    val t = hb.store.ticket(d.id, b.key, b.key.publicKey)
    check(t.file.name == "clip.mov" && t.file.mime == "video/quicktime" && t.from == "FileDrop A" && b.approvals == approvals + 1,
        "file drop: its ticket opens with the quick key: one approval")
    check(throws<Exception> { ha.store.ticket(d.id, a.key, a.key.publicKey) }, "file drop: the dropping device kept no ticket for itself")

    // A seek: the last chunk first.
    val last = hb.read(t, 3)
    check(last.contentEquals(big.copyOfRange(fileChunkSize().toInt() * 3, big.size)), "file drop: a chunk asked for first comes first")
    check(eventually { hb.store.get(d.id)?.have == true }, "file drop: then the rest arrives")
    val whole = (0 until fileChunkCount(t.file.size).toLong()).map { hb.store.plain(t, it)!! }.reduce { x, y -> x + y }
    check(whole.contentEquals(big), "file drop: the same bytes")
    check(eventually { ha.store.get(d.id) == null && d.id in ha.store.gone() }, "file drop: the dropping device deletes it once taken")
    check(hb.store.get(d.id)?.have == true, "file drop: the taker keeps it")
    hb.delete(d.id)
    check(hb.store.get(d.id) == null, "file drop: until it is deleted there")

    // The other way, deleted by the dropper before it is taken.
    val d2 = hb.drop("a link".toByteArray(), "link.txt", "text/plain", "FileDrop B", b.key.publicKey)
    check(eventually { ha.store.get(d2.id) != null }, "file drop: a drop the other way")
    hb.delete(d2.id)
    check(eventually { ha.store.get(d2.id) == null }, "file drop: deleted by its device, it goes from the other too")

    // An empty file.
    val d3 = ha.drop(ByteArray(0), "empty", "", "FileDrop A", a.key.publicKey)
    check(eventually { hb.store.get(d3.id) != null }, "file drop: an empty file is told")
    hb.take(d3.id)
    check(eventually { hb.store.get(d3.id)?.have == true && ha.store.get(d3.id) == null }, "file drop: and taken")

    // With a member: only between that owner device and the member's phone.
    val m = Device("FileDrop M", net, windowMs = 14_000)
    val shared = a.vault!!.add("shared.example", "u", "p", "")
    a.vault!!.setShared(a.entry(shared.id)!!, true)
    val (hm, gm, _) = shareWith(a, m)
    check(hm is Outcome.SharedWith && gm is Outcome.SharedBy && m.vaults.isMember(), "file drop: a member joins ($hm / $gm)")
    val mem = a.vault!!.sharedState().members.first { it.kind == "phone" }
    val hm2 = m.vaults.memberDrops!!
    a.auto.start()
    a.auto.setUnlocked(a.vault, a.link)
    m.auto.start()
    check(eventually { m.memberUpdated >= 1 }, "file drop: the member's phone connects by itself")
    val own = ha.drop("ours".toByteArray(), "ours.txt", "text/plain", "FileDrop A", a.key.publicKey)
    val forM = ha.dropTo(mem.id, mem.key, "yours".toByteArray().inputStream(), "yours.txt", "text/plain", "FileDrop A")
    check(forM.with == mem.id && forM.tickets.keys == setOf(Vaults.keyId(m.key.publicKey)), "file drop: a drop to a member has a ticket for its phone only")
    check(eventually { hm2.store.get(forM.id) != null }, "file drop: the member hears of its drop")
    check(eventually { hb.store.get(own.id) != null } && hb.store.get(forM.id) == null, "file drop: the vault's other device hears of the vault's drop, not the member's")
    Thread.sleep(300)
    check(hm2.store.get(own.id) == null && hm2.store.all().size == 1, "file drop: the member never hears of a drop between the vault's devices")
    hm2.take(forM.id)
    check(eventually { hm2.store.get(forM.id)?.have == true && ha.store.get(forM.id) == null }, "file drop: the member takes it and the owner device deletes it")
    m.biometrics()
    val tm = hm2.store.ticket(forM.id, m.key, m.key.publicKey)
    check(String(hm2.store.plain(tm, 0)!!) == "yours" && tm.file.name == "yours.txt", "file drop: it opens on the member's phone")
    check(hm2.hasPeers(m.key.publicKey), "file drop: the member knows the owner device's key from its package")
    val back = hm2.drop("thanks".toByteArray(), "thanks.txt", "text/plain", "FileDrop M", m.key.publicKey)
    check(eventually { ha.store.get(back.id)?.with == mem.id }, "file drop: a member's drop reaches the owner device, as that member's")
    Thread.sleep(300)
    check(hb.store.get(back.id) == null, "file drop: and is not passed on to the vault's other devices")
    ha.take(back.id)
    check(eventually { ha.store.get(back.id)?.have == true && hm2.store.get(back.id) == null }, "file drop: taken by the owner device, deleted on the member's phone")
    hb.take(own.id)
    check(eventually { ha.store.get(own.id) == null }, "file drop: the vault's own drop is still taken")
    m.auto.stop(); a.auto.stop()

    // The owner device locked: drops still pass between it and the member's phone.
    val forM2 = ha.dropTo(mem.id, mem.key, "later".toByteArray().inputStream(), "later.txt", "text/plain", "FileDrop A")
    a.auto.setUnlocked(null)
    a.lock(); b.lock()
    val back2 = hm2.drop(ByteArray(400_000) { (it % 101).toByte() }, "locked-owner.bin", "", "FileDrop M", m.key.publicKey)
    a.auto.start(); m.auto.start()
    check(eventually(20_000) { hm2.store.get(forM2.id) != null && ha.store.get(back2.id)?.with == mem.id },
        "file drop: a locked owner device and the member's phone tell each other their drops")
    hm2.take(forM2.id); ha.take(back2.id)
    check(eventually(20_000) { hm2.store.get(forM2.id)?.have == true && ha.store.get(forM2.id) == null },
        "file drop: the member takes a drop from the locked owner device")
    check(eventually(20_000) { ha.store.get(back2.id)?.have == true && hm2.store.get(back2.id) == null },
        "file drop: the locked owner device takes the member's drop")
    a.biometrics()
    val tb = ha.store.ticket(back2.id, a.key, a.key.publicKey)
    check(tb.file.name == "locked-owner.bin" && ha.store.plain(tb, 1)!!.size == 400_000 - fileChunkSize().toInt(), "file drop: and it opens there")
    m.auto.stop(); a.auto.stop()

    // Between two locked devices.
    val d4 = ha.drop(big.copyOf(300_000), "locked.bin", "", "FileDrop A", a.key.publicKey)
    a.auto.start(); b.auto.start()
    check(eventually(15_000) { hb.store.get(d4.id) != null }, "file drop: two locked devices: the drop is told")
    hb.take(d4.id)
    check(eventually(15_000) { hb.store.get(d4.id)?.have == true }, "file drop: two locked devices: taken")
    check(eventually(15_000) { ha.store.get(d4.id) == null }, "file drop: two locked devices: the dropper deletes it")
    b.biometrics()
    val t4 = hb.store.ticket(d4.id, b.key, b.key.publicKey)
    check(hb.store.plain(t4, 1)!!.size == 300_000 - fileChunkSize().toInt(), "file drop: two locked devices: it opens")
    a.auto.stop(); b.auto.stop()

    // Removing a member deletes the drops with them.
    check(unlockBoth(a, b, "filedrop"), "file drop: both unlock again")
    val forM3 = ha.dropTo(mem.id, mem.key, "last".toByteArray().inputStream(), "last.txt", "text/plain", "FileDrop A")
    val own2 = ha.drop("ours again".toByteArray(), "ours2.txt", "text/plain", "FileDrop A", a.key.publicKey)
    check(a.vault!!.removeMember(mem.id) && ha.store.get(forM3.id) == null && ha.store.get(back2.id) == null && ha.store.get(own2.id) != null,
        "file drop: removing the member deletes the drops with them, and no others")
    a.lock(); b.lock()
}

/** How fast a drop moves over a link and between two locked devices (loopback): printed, not checked. */
fun fileDropBench(net: LocalNet) {
    val hub = net.hub("Bench Mac")
    val a = Device("Bench A", net)
    val b = Device("Bench B", net)
    check(setupVault(hub, a, b, "bench") && unlockBoth(a, b, "bench"), "bench: a vault on two unlocked devices")
    val ha = a.vaults.drops!!
    val hb = b.vaults.drops!!
    eventually { ha.hasPeers(a.key.publicKey) }
    val mb = 64
    val big = ByteArray(mb * 1024 * 1024) { (it * 7).toByte() }
    fun run(what: String) {
        val t0 = System.nanoTime()
        val d = ha.drop(big, "big.bin", "", "Bench A", a.key.publicKey)
        val t1 = System.nanoTime()
        eventually(30_000) { hb.store.get(d.id) != null }
        val t2 = System.nanoTime()
        hb.take(d.id)
        val ok = eventually(300_000) { hb.store.get(d.id)?.have == true }
        val t3 = System.nanoTime()
        println("bench $what: seal ${"%.0f".format(mb / ((t1 - t0) / 1e9))} MB/s, told after ${(t2 - t1) / 1_000_000} ms, " +
            "transfer ${"%.1f".format(mb / ((t3 - t2) / 1e9))} MB/s ($ok)")
        hb.delete(d.id)
    }
    run("link")
    a.lock(); b.lock()
    a.auto.start(); b.auto.start()
    run("locked")
    a.auto.stop(); b.auto.stop()
}
