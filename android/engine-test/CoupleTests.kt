// The couple's case (docs/SPEC.md 6.37, docs/APP-PROTOCOL.md "Homes"): two
// phones that are each in BOTH vaults, with the same site, the same username
// and a code in both, and different secrets. Whatever is asked of one vault
// is answered by that vault; nothing of the other is read, written, sent or
// shown. And outside the app only the vault in front is used.
import com.vulti.engine.*
import uniffi.vulti_ffi.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private const val SITE = "bank.example"
private const val USER = "sam"

/** What a home's store holds, to see that nothing touched it. */
private fun snapshot(s: MemoryStore) = listOf(s.quick, s.decoyQuick, s.activity, s.mainRoster, s.devicePackage, s.main).map { it?.copyOf() } to
    Triple(s.quickWrites, s.inboxCount, s.slotCount)

private fun same(a: Pair<List<ByteArray?>, Triple<Int, Int, Int>>, b: Pair<List<ByteArray?>, Triple<Int, Int, Int>>) =
    a.second == b.second && a.first.indices.all { i -> a.first[i].let { x -> b.first[i].let { y -> if (x == null || y == null) x == null && y == null else x.contentEquals(y) } } }

/** Everything a memory store holds, as text: any writer that got through changes it. */
private fun fingerprint(s: MemoryStore): String {
    fun show(v: Any?): String = when (v) {
        null -> "-"
        is ByteArray -> "b${v.contentHashCode()}"
        is Map<*, *> -> v.entries.map { show(it.key) + "=" + show(it.value) }.sorted().toString()
        is Iterable<*> -> v.map { show(it) }.toString()
        is Array<*> -> v.map { show(it) }.toString()
        is Number, is String, is Boolean -> v.toString()
        is Pair<*, *> -> show(v.first) + ":" + show(v.second)
        else -> v::class.java.simpleName
    }
    var c: Class<*>? = s.javaClass
    val out = ArrayList<String>()
    while (c != null && c != Any::class.java) {
        for (f in c.declaredFields) { if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue; f.isAccessible = true; out.add(f.name + "=" + show(f.get(s))) }
        c = c.superclass
    }
    return out.sorted().joinToString(";")
}

fun coupleTest(net: LocalNet) {
    val totA = totpFromSecret("JBSWY3DPEHPK3PXP", "Bank", USER)
    val totB = totpFromSecret("KRSXG5CTMVRXEZLUKRSXG5CT", "Bank", USER)
    fun codeOf(t: Totp, at: Long) = totpCode(t, at.toULong()).code

    // The gate has every method of a store: one added later with a default would pass it by.
    val gated = GatedStore::class.java.declaredMethods.map { it.name to it.parameterTypes.toList() }.toSet()
    val missing = DeviceStore::class.java.methods.filter { !it.name.startsWith("access$") && (it.name to it.parameterTypes.toList()) !in gated }.map { it.name }
    check(missing.isEmpty(), "couple: a home's store behind its gate has every method of a store ($missing)")

    val hubA = net.hub("Couple Mac A")
    val hubB = net.hub("Couple Mac B")
    val x = HomePhone("Couple X", net)
    val q = HomePhone("Couple Q", net)
    val x0 = x.homes.front
    val q0 = q.homes.front
    check(hubSetup(hubA, { x.scan(x0, it) }, { q.scan(q0, it) }, "alpha"), "couple: alpha in home 0 of both phones")
    val x1 = x.homes.addSecond()!!
    val q1 = q.homes.addSecond()!!
    check(hubSetup(hubB, { x.scan(x1, it) }, { q.scan(q1, it) }, "beta") && x.homes.keepNew(x1) && q.homes.keepNew(q1), "couple: beta in home 1 of both")
    val markA = vaultMark(x0.vaults.homeVault()!!)
    val markB = vaultMark(x1.vaults.homeVault()!!)
    x.homes.leaving.add { going -> x.auto.end(going.map { it.vaults }) }

    var mac: TestHub.HubLink? = null
    fun open(home: Home) {
        if (x.vault != null) { x.lock(x.homes.front); mac = null }
        x.homes.bringToFront(home.number)
        mac = hubUnlock(if (home === x0) hubA else hubB, x, home, if (home === x0) "alpha" else "beta")
        waitFor("the vault opens on X") { x.vault!!.ready }
        x.biometrics(); home.quick.noteEntries(x.vault!!.vaultBytes, x.entries(), x.vault); home.quick.rebuildIfApproved()
    }

    // ---- the same login in both vaults, added in each; sync both ways for both ----
    x.auto.start(); q.auto.start()
    open(x0)
    val eA = x.vault!!.add(SITE, USER, "pw-A", "", totp = totA)
    check(eventually { q.biometrics(); try { q0.quick.lookup(SITE).any { it.password == "pw-A" } } catch (e: Exception) { false } },
        "couple: X adds the login to alpha; Q, locked, gets it in home 0")
    q.biometrics(); q0.quick.saveLocked("from-q.example", "qa", "only-A")
    check(eventually { x.entries().any { it.host == "from-q.example" && it.password == "only-A" } }, "couple: Q's locked save in home 0 reaches alpha on X")
    open(x1)
    val eB = x.vault!!.add(SITE, USER, "pw-B", "", totp = totB)
    check(eventually { q.biometrics(); try { q1.quick.lookup(SITE).any { it.password == "pw-B" } } catch (e: Exception) { false } },
        "couple: X adds the same site and username to beta; Q gets it in home 1")
    q.biometrics(); q1.quick.saveLocked("from-q.example", "qb", "only-B")
    check(eventually { x.entries().any { it.host == "from-q.example" && it.password == "only-B" } } &&
        x.entries().none { it.password == "pw-A" || it.password == "only-A" } && x.entries().count { it.host == SITE } == 1,
        "couple: Q's save in home 1 reaches beta; nothing of alpha is in beta (${x.entries().map { it.host to it.username }})")
    q.biometrics(); val getA = q0.quick.lookup(SITE)
    q.biometrics(); val getB = q1.quick.lookup(SITE)
    x.biometrics(); val getXA = x0.quick.lookup(SITE)
    check(getA.map { it.password } == listOf("pw-A") && getB.map { it.password } == listOf("pw-B") && getXA.map { it.password } == listOf("pw-A"),
        "couple: a Get in each home gives that vault's password and never the other's (${getA.size} ${getB.size} ${getXA.size})")

    // ---- outside the app: the vault in front only ----
    q.auto.stop(); Thread.sleep(1_500)
    q.homes.bringToFront(1)
    val idle0 = snapshot(q.store(q0))
    q.biometrics(); val outB = q.homes.front.quick.lookup(SITE)
    q.biometrics(); val foundB = q.homes.front.quick.find("bank")
    q.biometrics(); val noneB = q.homes.front.quick.lookup("nowhere.example")
    q.biometrics(); q.homes.front.quick.saveLocked("outside.example", "o", "saved-in-B")
    check(outB.map { it.password } == listOf("pw-B") && foundB.all { it.password != "pw-A" } && foundB.isNotEmpty() && noneB.isEmpty() &&
        q.store(q1).inboxCount > 0 && same(idle0, snapshot(q.store(q0))),
        "couple, outside the app: a lookup, a search, one that finds nothing and a save use beta, in front; alpha's stores, inbox and activity box are as they were")
    q.homes.bringToFront(0)
    val idle1 = snapshot(q.store(q1))
    q.biometrics(); val outA = q.homes.front.quick.lookup(SITE)
    q.biometrics(); val noneA = q.homes.front.quick.lookup("nowhere.example")
    q.biometrics(); val savedOnlyB = q.homes.front.quick.lookup("outside.example")
    check(outA.map { it.password } == listOf("pw-A") && noneA.isEmpty() && savedOnlyB.isEmpty() && same(idle1, snapshot(q.store(q1))),
        "couple, outside the app: with alpha in front, only alpha; beta's stores, inbox and activity box are as they were")
    q.synced.clear()
    q.auto.start()
    // The vault that is not in front still takes what its own device sends, by its mark.
    val scanB = x.auto.scanAsk("export", x.name)
    check(eventually { q.scanAsks.any { it.second == scanB } } && run { Thread.sleep(500); q.scanAsks.filter { it.second == scanB } == listOf(1 to scanB) } &&
        q.homes.front === q0, "couple: beta, not in front on Q, still takes a marked message from its own device (${q.scanAsks.filter { it.second == scanB }})")
    x.auto.scanAskEnd(scanB)
    check(eventually { q.store(q1).inboxCount == 0 && x.entries().any { it.host == "outside.example" } }, "couple: and still syncs: its save reaches beta on X")
    check(eventually { 1 in q.synced } && q.homes.front === q0, "couple: the app is told it was home 1 that synced, though home 0 is in front (${q.synced})")

    // ---- a run outside the app (a fill, a share, a passkey) stays in the vault it began in ----
    run {
        val flows = OutsideFlows(q.homes, { q.auto }, java.util.concurrent.Executor { it.run() }) { q.vault }
        val flow = flows.begin() // alpha is in front
        q.biometrics(); val listed = flow.quick.lookup(SITE)
        flow.shown()
        // What alpha itself keeps for the login: the list is checked against that, and beta keeps another.
        q.biometrics(); val ownA = q0.quick.lookup(SITE).single().password
        q.biometrics(); val ownB = q1.quick.lookup(SITE).single().password
        check(ownA != ownB && listed.map { it.password } == listOf(ownA), "couple, outside: the run lists alpha's login (the two vaults keep different ones)")
        check(!q.homes.bringToFront(1) && q.homes.front === q0 && q.homes.held,
            "couple, outside: while the run shows, the other vault is refused the front (front ${q.homes.front.number})")
        check(flow.filled(SITE, listed, 3) && !flow.gone, "couple, outside: its pick is filled from alpha")
        // Left in the background; the user brings beta forward in the app; then the pick is made.
        flow.hidden()
        check(q.homes.bringToFront(1) && q.homes.front === q1, "couple, outside: once it no longer shows, beta may come to the front")
        val was0 = snapshot(q.store(q0)); val was1 = snapshot(q.store(q1))
        val asFound = FoundLogin::class.java.let { q.biometrics(); q0.quick.find("bank").first { it.site == SITE } }
        q.biometrics()
        val stillA = try { flow.quick.lookup(SITE).map { it.password } } catch (e: Exception) { listOf("threw") }
        val pick = flow.filled(SITE, listed, 3)
        val picked = flow.filledOn("other.example", asFound)
        val inApp = flow.filledInApp(asFound)
        val back = flow.askCodeBack(SITE, listed.single())
        check(flow.gone && !pick && !picked && !inApp && back == null && flow.vault == null && flow.codeBack("any") == null,
            "couple, outside: a pick made after another vault came to the front is refused: nothing filled, nothing asked (gone ${flow.gone}, $pick $picked $inApp ${back != null})")
        check(stillA == listOf(ownA), "couple, outside: and what the run reads is still alpha's, never the vault now in front ($stillA)")
        Thread.sleep(300)
        check(same(was1, snapshot(q.store(q1))) && q.store(q0).inboxCount == was0.second.second,
            "couple, outside: beta, now in front, was not written by the run that began in alpha")
        flow.end()
        q.homes.bringToFront(0)
        check(!q.homes.held, "couple, outside: the run over, nothing holds the front")
    }

    // ---- a code piece, and the code sent back, for the vault that is not in front ----
    val pieceB = x.vault!!.codePieces(listOf(x.entries().first { it.id == eB.id })).single().totp!!
    val backB = x.auto.askCodeBack(SITE, USER, pieceB)!!
    check(eventually { q.pieces.any { it.backId == backB } } && run { Thread.sleep(500); q.pieces.filter { it.backId == backB }.map { it.home } == listOf(1) },
        "couple: beta's code piece reaches Q's home 1, once, though home 0 is in front (${q.pieces.filter { it.backId == backB }.map { it.home }})")
    // The front changes while the ask waits: the answer still goes by the piece's own home.
    q.homes.bringToFront(1); q.homes.bringToFront(0)
    check(q.auto.giveCodeBack(backB, totB) && eventually { x.auto.codeBack(backB)?.state == MyAsk.State.GIVEN },
        "couple: Send code for it goes back through beta's home and reaches the device that asked")
    val gotB = x.auto.codeBack(backB)
    check(gotB != null && gotB.code == codeOf(totB, gotB.untilSec - 1) && gotB.code != codeOf(totA, gotB.untilSec - 1) && x.auto.home(0)!!.codeBack(backB) == null,
        "couple: it is beta's code, and alpha's home on X never hears of it")
    // Q is device 3 of beta (the Mac, which shows no pieces, is 1).
    check(3 in x.auto.home(1)!!.codesWaitingOn(), "couple: until it is shown on Q, X waits for Q's acknowledgement")
    q.auto.codeShown(SITE, USER, 1)
    check(eventually { 3 !in x.auto.home(1)!!.codesWaitingOn() }, "couple: shown, the piece is acknowledged by the home that took it (${x.auto.home(1)!!.codesWaitingOn()})")
    val denyB = x.auto.askCodeBack(SITE, USER, pieceB)!!
    check(eventually { q.pieces.any { it.backId == denyB } }, "couple: another piece arrives")
    q.auto.denyCodeBack(denyB)
    check(eventually { x.auto.codeBack(denyB)?.state == MyAsk.State.DECLINED }, "couple: Deny goes back through beta's home too")
    q.auto.codeShown(SITE, USER, 1)
    check(eventually { 3 !in x.auto.home(1)!!.codesWaitingOn() }, "couple: and is acknowledged")

    // ---- a first message whose mark is no vault's here is refused, never given to another home ----
    fun sheet(id: String, mark: String?): Map<String, Any?> = mapOf("t" to "code_piece", "id" to id, "host" to SITE, "username" to USER,
        "totp" to codePieceJson(pieceB), "back" to true) + (mark?.let { mapOf("mark" to it) } ?: emptyMap())
    val strayId = java.util.UUID.randomUUID().toString()
    thread { x.auto.home(1)!!.askOnScanOnly(sheet(strayId, "00ff00ff00ff00ff"), 2_500) }
    Thread.sleep(2_500)
    check(q.pieces.none { it.backId == strayId }, "couple: a piece whose mark is no vault's on Q is refused, though Q knows the sender (${q.pieces.filter { it.backId == strayId }.map { it.home }})")
    // No mark at all (an older sheet): the fallback's guess is corrected by the marked message for the same piece.
    val guessId = java.util.UUID.randomUUID().toString()
    val first = CompletableFuture<Map<String, Any?>?>()
    thread { first.complete(x.auto.home(1)!!.askOnScanOnly(sheet(guessId, null), 8_000)) }
    check(eventually { q.pieces.any { it.backId == guessId } } && q.pieces.single { it.backId == guessId }.home == 0,
        "couple: a piece with no mark falls back to the first home that knows the sender")
    val second = CompletableFuture<Map<String, Any?>?>()
    thread { second.complete(x.auto.home(1)!!.askOnScanOnly(sheet(guessId, markB), 8_000)) }
    check(eventually { q.pieces.any { it.backId == guessId && it.home == 1 } } && eventually { q.piecesGone.contains(0 to guessId) },
        "couple: the marked message for the same piece is taken by its own home, and the guess is given up (${q.piecesGone})")
    Thread.sleep(300)
    check(q.auto.giveCodeBack(guessId, totB), "couple: Send code for it")
    val back2 = second.get(15, TimeUnit.SECONDS)
    val back1 = first.get(15, TimeUnit.SECONDS)
    check(back2 != null && back2["mark"] == markB && back1 == null,
        "couple: the code goes back for beta only: nothing over the connection the guess kept (${back1?.get("mark")} / ${back2?.get("mark")})")
    q.auto.codeShown(SITE, USER, 1)
    listOf(x, q).forEach { it.auto.forgetBack() }
    // The same id held by both homes (an id alone does not say whose it is): answered by the home named, and no other.
    val bothId = java.util.UUID.randomUUID().toString()
    val viaA = CompletableFuture<Map<String, Any?>?>(); val viaB = CompletableFuture<Map<String, Any?>?>()
    thread { viaA.complete(x.auto.home(0)!!.askOnScanOnly(sheet(bothId, markA), 6_000)) }
    thread { viaB.complete(x.auto.home(1)!!.askOnScanOnly(sheet(bothId, markB), 6_000)) }
    check(eventually { q.pieces.filter { it.backId == bothId }.map { it.home }.toSet() == setOf(0, 1) }, "couple: a piece with one id reaches each home under its own mark")
    Thread.sleep(300)
    check(q.auto.giveCodeBack(bothId, totB, home = 1), "couple: Send code for the one in home 1")
    val gotViaB = viaB.get(15, TimeUnit.SECONDS); val gotViaA = viaA.get(15, TimeUnit.SECONDS)
    check(gotViaB != null && gotViaB["mark"] == markB && gotViaA == null,
        "couple: with one id in both homes, the answer goes through the home it was given for and never the other (alpha ${gotViaA != null}, beta ${gotViaB?.get("mark") == markB})")
    q.auto.codeShown(SITE, USER, 0); q.auto.codeShown(SITE, USER, 1)
    listOf(x, q).forEach { it.auto.forgetBack() }

    // ---- a member's ask for a code, for each vault ----
    val n = Device("Couple N", net, windowMs = 14_000)
    val m = Device("Couple M", net, windowMs = 14_000)
    fun shareFrom(home: Home, entry: Entry, to: Device): Boolean {
        x.vault!!.setShared(x.entries().first { it.id == entry.id }, true)
        x.qrs.clear(); x.asked.clear()
        val h = x.hostShare(home)
        val g = to.shareScan(x.qrs.next())
        x.asked.next(); x.engine!!.answerShare(true)
        val out = h.next() to g.next()
        return (out.first is Outcome.SharedWith && out.second is Outcome.SharedBy && to.vaults.isMember()).also { if (!it) println("      share: $out") }
    }
    check(shareFrom(x1, eB, n), "couple: beta's login is shared with N")
    n.auto.start()
    val askB = n.auto.askCode(SITE, USER)!!
    check(eventually { x.codeAsks.any { it.id == askB } && q.codeAsks.any { it.id == askB } } &&
        (x.codeAsks + q.codeAsks).filter { it.id == askB }.all { it.home == 1 && it.mark == markB },
        "couple: N's ask is held by beta's home on both phones (${(x.codeAsks + q.codeAsks).filter { it.id == askB }.map { it.home }})")
    /** Send code, as the app runs it after its user check: [Homes.askFrom], then [Homes.AskFrom.answer]. */
    fun sendCode(d: HomePhone, ask: MemberAsk): String {
        val from = d.homes.askFrom(ask, d.vault) ?: return "none: no home"
        if (from.vault == null) d.biometrics()
        return when (val a = from.answer(d.auto, ask)) {
            is Homes.AskAnswer.Given -> "code"
            is Homes.AskAnswer.None -> "none"
            is Homes.AskAnswer.Piece -> if (a.sent) "piece" else "unreachable"
        }
    }
    check(sendCode(x, x.codeAsks.first { it.id == askB }) == "code" && eventually { n.auto.myAsk(askB)?.state == MyAsk.State.GIVEN },
        "couple: X, with beta open, sends N the code")
    n.auto.myAsk(askB)!!.let { a ->
        check(a.code == codeOf(totB, a.untilSec - 1), "couple: beta's code")
    }
    open(x0)
    check(shareFrom(x0, eA, m), "couple: alpha's login is shared with M")
    m.auto.start()
    // Now alpha is open and in front on X. N asks for beta's code again.
    val askB2 = n.auto.askCode(SITE, USER)!!
    check(askB2 != askB && eventually(30_000) { x.codeAsks.any { it.id == askB2 } }, "couple: N asks again while X has alpha open")
    val heldB2 = x.codeAsks.first { it.id == askB2 }
    val from = x.homes.askFrom(heldB2, x.vault)
    check(heldB2.home == 1 && from != null && from.home === x1 && from.vault == null,
        "couple: the ask is beta's: the open alpha vault is not what answers it (home ${from?.home?.number}, open vault ${from?.vault != null})")
    val sentB2 = sendCode(x, heldB2)
    if (sentB2 == "piece") {
        check(eventually { q.askPieces.any { it.first.id == askB2 } }, "couple: X's piece of beta's code goes to Q with the ask")
        val atQ = q.askPieces.first { it.first.id == askB2 }.first
        val joined = sendCode(q, atQ)
        check(atQ.home == 1 && joined == "code", "couple: Q joins it with its own piece of beta's code (home ${atQ.home}, $joined)")
    }
    check(eventually { n.auto.myAsk(askB2)?.state == MyAsk.State.GIVEN }, "couple: N gets a code ($sentB2)")
    n.auto.myAsk(askB2)?.let { a ->
        check(a.code == codeOf(totB, a.untilSec - 1) && a.code != codeOf(totA, a.untilSec - 1), "couple: it is beta's code, never the open alpha vault's")
    }
    val askA = m.auto.askCode(SITE, USER)!!
    check(eventually { x.codeAsks.any { it.id == askA && it.home == 0 && it.mark == markA } }, "couple: M's ask is alpha's")
    check(sendCode(x, x.codeAsks.first { it.id == askA }) == "code" && eventually { m.auto.myAsk(askA)?.state == MyAsk.State.GIVEN } &&
        m.auto.myAsk(askA)!!.let { a -> a.code == codeOf(totA, a.untilSec - 1) }, "couple: and gets alpha's code from the open alpha vault")
    check(x.homes.askFrom(heldB2.copy(mark = "0000000000000000"), x.vault) == null && x.homes.askFrom(heldB2.copy(home = 7), x.vault) == null,
        "couple: an ask of a vault that is no longer that home's, or of a home that is gone, is answered by none")

    // ---- a bot's ask for logins: listed while its own vault is open, and at no other time ----
    val bot = Device("Couple Bot", net, windowMs = 14_000)
    bot.auto.openGrant = { sealed -> bot.key.authenticate(); openLoginGrant(bot.key, bot.key.publicKey, sealed) }
    x.qrs.clear(); x.asked.clear()
    val hostBot = x.hostShare(x0)
    val qrBot = x.qrs.next()
    val guestBot = bot.async { it.joinShare(readScan(qrBot).qr, "", agent = true) }
    x.asked.next(); x.engine!!.answerShare(true)
    val outBot = hostBot.next() to guestBot.next()
    check(outBot.first is Outcome.SharedWith && outBot.second is Outcome.SharedBy, "couple: a bot joins alpha ($outBot)")
    bot.auto.start()
    val askL = bot.auto.askLogins(listOf(eA.id), "use", "Pay the bill", "Couple Bot")!!
    check(eventually { x.auto.loginAsks().any { it.id == askL && it.home == 0 } && x.loginAsked.count { it.id == askL } == 1 }, "couple: alpha, open on X, takes the bot's ask")
    x.lock(x0); mac = null
    check(x.auto.loginAsks().isEmpty(), "couple: alpha locked: no ask is listed")
    open(x1)
    Thread.sleep(2_000)
    check(x.auto.loginAsks().isEmpty() && x.loginAsked.count { it.id == askL } == 1, "couple: beta open: alpha's ask is not listed, nor said again")
    open(x0)
    check(eventually { x.auto.loginAsks().map { it.id } == listOf(askL) && x.loginAsked.count { it.id == askL } == 2 }, "couple: alpha open again: its ask is back, and said again")
    check(x.auto.allowLogins(askL, listOf(eA.id), 15, 0) != null && eventually { bot.auto.myLoginAsk(askL)?.state == MyLoginAsk.State.ALLOWED } &&
        bot.auto.grantedLogin(eA.id)?.password == "pw-A", "couple: and Allow still reaches the bot")
    bot.auto.stop()

    // ---- a share of a vault the device already holds in its other home ----
    q.homes.bringToFront(1)
    x.qrs.clear(); x.asked.clear()
    val hostOwn = x.hostShare(x0)
    val guestOwn = q.shareScan(q1, x.qrs.next())
    val askedOwn = x.asked.poll(4, TimeUnit.SECONDS)
    if (askedOwn != null) x.engine!!.answerShare(true)
    val outOwn = hostOwn.next() to guestOwn.next()
    check(askedOwn == null && outOwn.first == Outcome.Failed("own vault") && q1.vaults.membership() == null && !q1.vaults.isMember() &&
        q.store(q1).membership == null && q.store(q1).shared == null,
        "couple: Q, which holds alpha in its other home, is never made a member of alpha in the home in front (asked ${askedOwn != null}, $outOwn)")
    q.homes.bringToFront(0)

    // ---- deleting home 0: the other vault stays home 1 (no folder is renamed) ----
    x.lock(x0); mac = null
    val wasB = x.files.store(1)
    x.biometrics()
    val before = wasB.inboxCount
    val syncA = x.auto.home(0)!!
    val syncB = x.auto.home(1)!!
    val keptHome = x.homes.delete(x0)
    check(x.homes.all.size == 1 && keptHome.number == 1 && keptHome === x1 && keptHome.vaults.homeVault()?.let { vaultMark(it) } == markB &&
        x.files.store(1) === wasB && !x.files.has(0) && String(x.files.front!!) == "1",
        "couple: alpha is deleted on X; beta's home stays home 1, the same objects over the same files, and is in front")
    check((x0.files as GatedStore).gate.isShut && !(x1.files as GatedStore).gate.isShut && x0.files.loadMain() == null && x0.files.inbox().isEmpty() &&
        x1.files.loadMain()?.let { vaultMark(it) } == markB,
        "couple: the objects made for the home that went read nothing more; the vault that stayed reads as before")
    x.biometrics()
    try { x0.quick.saveLocked("late.example", "l", "late-A") } catch (_: Exception) {}
    x0.files.addInbox(byteArrayOf(1, 2, 3)); x0.files.saveActivity(byteArrayOf(7)); x0.files.saveMain(byteArrayOf(8))
    check(wasB.inboxCount == before && vaultMark(wasB.main!!) == markB && x.files.stores.keys == setOf(1),
        "couple: a late write through them lands nowhere: not in the vault that stayed, and no folder comes back (${wasB.inboxCount} / $before)")
    check(x.auto.all.size == 1 && x.auto.all[0] === syncB && x.auto.all[0].of === keptHome.vaults && x.auto.all[0].home == 1,
        "couple: one sync is left, the kept vault's own, under its number")
    // Every writer of a store, through the objects of the home that went: none reaches the vault that stayed.
    val printBefore = fingerprint(wasB)
    val tried = ArrayList<String>()
    for (gone in listOf(x0.files)) for (m in DeviceStore::class.java.methods) {
        if (m.returnType != Void.TYPE && m.returnType != java.lang.Boolean.TYPE && m.returnType != Unit::class.java) continue
        if (m.name.startsWith("load") || m.name == "level" || m.name.startsWith("get") || m.name == "saveTailcat") continue
        val args = m.parameterTypes.map { t -> when (t) {
            ByteArray::class.java -> byteArrayOf(9, 9, 9)
            String::class.java -> "late"
            java.lang.Boolean.TYPE -> true
            java.lang.Integer.TYPE -> 1
            java.lang.Long.TYPE -> 1L
            List::class.java -> emptyList<Any>()
            Map::class.java -> emptyMap<Any, Any>()
            else -> null
        } }
        try { m.invoke(gone, *args.toTypedArray()); tried.add(m.name) } catch (_: Exception) { tried.add(m.name) }
    }
    check(tried.size > 20 && fingerprint(wasB) == printBefore && x.files.stores.keys == setOf(1),
        "couple: every writer of a store (${tried.toSet().size} of them: quick store, blobs, passkeys, device package, logs), called through the home that went, changes nothing in the vault that stayed and brings no folder back")
    // A session of the home that went may still run a moment: the app hears nothing more of it.
    val toldBefore = x.memberUpdated.size to x.synced.size
    run {
        val f = HomeSync::class.java.getDeclaredField("listener").also { it.isAccessible = true }
        val l = f.get(syncA) as AutoSyncListener
        l.onMemberUpdated(syncA.home, 5L); l.onDeviceSynced(syncA.home, 5L); l.onNoLongerShared(syncA.home)
    }
    check(x.memberUpdated.size to x.synced.size == toldBefore, "couple: what a sync of the home that went would still tell the app is dropped (${x.memberUpdated.size to x.synced.size} / $toldBefore)")
    x.biometrics()
    check(keptHome.quick.lookup(SITE).map { it.password } == listOf("pw-B"), "couple: a Get there gives beta's password")
    val scanKept = q.auto.home(1)!!.scanAsk("unlock", q.name)
    check(eventually { x.scanAsks.any { it.second == scanKept } } && x.scanAsks.single { it.second == scanKept }.first == 1, "couple: Q's beta home still reaches it, as home 1")
    q.auto.home(1)!!.scanAskEnd(scanKept)
    // Alpha is no vault of X's now: Q's alpha home is known to X only through beta, and its mark is refused.
    val scanGone = q.auto.home(0)!!.scanAsk("unlock", q.name)
    Thread.sleep(2_500)
    check(x.scanAsks.none { it.second == scanGone }, "couple: a message of the deleted vault is refused, never taken by the vault that stayed (${x.scanAsks.filter { it.second == scanGone }})")
    q.auto.home(0)!!.scanAskEnd(scanGone)
    mac = hubUnlock(hubB, x, keptHome, "beta")
    waitFor("beta opens again on X") { x.vault!!.ready }
    check(x.entries().any { it.host == SITE && it.password == "pw-B" } && x.entries().none { it.password == "pw-A" || it.password == "only-A" || it.password.startsWith("late-") },
        "couple: beta opens as before, with nothing of alpha and nothing written late in it")
    x.lock(keptHome); mac = null
    // ---- a first message with no mark, from a build before marks: the roster's home before a member's ----
    // X holds beta in home 1, with Q in its roster. (+) makes home 0: delta, with P as its other phone; and Q is given a
    // login of delta. So home 0, asked first, knows Q as a member, and home 1 has Q in its roster.
    val hubD = net.hub("Couple Mac D")
    val pd = Device("Couple P", net, windowMs = 14_000)
    val xd = x.homes.addSecond()!!
    check(xd.number == 0 && hubSetup(hubD, { x.scan(xd, it) }, { pd.scan(it) }, "delta") && x.homes.keepNew(xd) && x.homes.front === xd &&
        x.homes.all.map { it.number } == listOf(0, 1) && x.homes.home(1) === keptHome,
        "couple: (+) on X makes home 0: delta, with P; beta is still home 1")
    val macD = hubUnlock(hubD, x, xd, "delta")
    waitFor("delta opens on X") { x.vault!!.ready }
    val eD = x.vault!!.add(SITE, USER, "pw-D", "")
    x.vault!!.setShared(x.entries().first { it.id == eD.id }, true)
    x.qrs.clear(); x.asked.clear()
    val hostD = x.hostShare(xd)
    val guestD = q.shareScan(q.homes.front, x.qrs.next())
    x.asked.next(); x.engine!!.answerShare(true)
    val outD = hostD.next() to guestD.next()
    check(outD.first is Outcome.SharedWith && outD.second is Outcome.SharedBy, "couple: delta's login is shared with Q ($outD)")
    x.lock(xd)
    // Q is a build from before marks: nothing it sends first names a vault.
    q.auto.stop()
    q.auto.all.forEach { it.marks = false }
    x.auto.start(); q.auto.start()
    val qId = q.identity.publicKey()
    check(eventually { x.auto.all.size == 2 && x.auto.home(0)!!.hostPins().orEmpty().any { Pins.same(it, qId) } &&
        x.auto.home(1)!!.rosterHas(qId) && !x.auto.home(0)!!.rosterHas(qId) },
        "couple: on X, home 0 knows Q as a member and home 1 has Q in its roster")
    // A connection of its own whose first message is the piece (as an AutoFill sheet sends it), so nothing else says which home.
    val oldId = java.util.UUID.randomUUID().toString()
    thread { q.auto.home(1)!!.askOnScanOnly(sheet(oldId, null), 4_000) }
    check(eventually { x.pieces.any { it.backId == oldId } } && x.pieces.filter { it.backId == oldId }.map { it.home } == listOf(1),
        "couple: Q's first message with no mark is taken by the home whose roster has Q, not the home 0 that knows it as a member (${x.pieces.filter { it.backId == oldId }.map { it.home }})")
    listOf(x.auto, q.auto, n.auto, m.auto, pd.auto).forEach { it.stop() }

    coupleWatchTest(net)
}
