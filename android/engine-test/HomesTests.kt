// Homes (docs/SPEC.md 6.37, docs/APP-PROTOCOL.md "Homes"): a device in two
// vaults. Each home has its own slots, decoy, quick store and inbox; one
// device identity and one sync listener serve both, and a first message's
// `mark` says which home it is for.
import com.vulti.engine.*
import uniffi.vulti_ffi.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/** A device's homes in memory: a [MemoryStore] per home, and the files kept beside them. */
class MemoryHomes(private val legacy: MemoryStore? = null) : HomeFiles {
    val stores = HashMap<Int, MemoryStore>()
    val info = HashMap<Int, ByteArray>()
    val fresh = HashSet<Int>()
    @Volatile var front: ByteArray? = null
    @Volatile var movedIn = 0
    /** A device from before homes: what it kept is home 0 (the real stores move the files). */
    @Synchronized override fun moveIn() { if (legacy != null && stores.isEmpty()) { stores[0] = legacy; movedIn++ } }
    @Synchronized override fun has(home: Int) = stores.containsKey(home)
    @Synchronized override fun open(home: Int): DeviceStore = stores.getOrPut(home) { MemoryStore() }
    @Synchronized override fun remove(home: Int): Boolean { stores.remove(home); info.remove(home); fresh.remove(home); return !leaves }
    /** Something of a removed home stays on the disk. */
    @Volatile var leaves = false
    /** The folder cannot be removed (the real stores throw then). */
    @Volatile var dropFails = false
    @Volatile var infoFails = false
    val made = java.util.concurrent.CopyOnWriteArrayList<Int>()
    @Synchronized override fun drop(home: Int) { if (dropFails) throw java.io.IOException("in use"); stores.remove(home); info.remove(home); fresh.remove(home) }
    override fun made(home: Int) { made.add(home) }
    override fun loadFront() = front
    override fun saveFront(bytes: ByteArray) { front = bytes }
    @Synchronized override fun loadInfo(home: Int) = info[home]
    @Synchronized override fun saveInfo(home: Int, bytes: ByteArray) { if (infoFails) throw java.io.IOException("full"); info[home] = bytes }
    @Synchronized override fun isNew(home: Int) = home in fresh
    @Synchronized override fun setNew(home: Int, on: Boolean) { if (on) fresh.add(home) else fresh.remove(home); fillers.remove(home) }
    val fillers = HashMap<Int, List<String>>()
    @Synchronized override fun noteFillers(home: Int, names: List<String>) { fillers[home] = names }
    @Synchronized override fun newFillers(home: Int) = fillers[home]
    /** Storage unread: the real stores say so while the root still has slots. */
    @Volatile var unread = false
    override fun stuck() = unread
    fun store(home: Int): MemoryStore = synchronized(this) { stores.getValue(home) }
}

/** One phone with homes: one identity, one device key, one automatic sync; a run's engine is made for the home it runs in. */
class HomePhone(val name: String, private val net: LocalNet, private val windowMs: Long = 2_000) {
    val identity = SoftwareIdentity()
    val key = WindowKey(windowMs)
    val files = MemoryHomes()
    val homes = Homes(files, key) { v -> QuickTier(v, key, authWindowMs = windowMs, publicKey = { key.publicKey }) }
    /** `scan_ask`: the home it reached, and its id. */
    val scanAsks = CopyOnWriteArrayList<Pair<Int, String>>()
    /** A code piece that came: the home it reached, and the id to send the code back by. */
    class Piece(val home: Int, val host: String, val username: String, val piece: Totp, val backId: String?)
    val pieces = CopyOnWriteArrayList<Piece>()
    /** Pieces a home gave up: they were another vault's (home to id). */
    val piecesGone = CopyOnWriteArrayList<Pair<Int, String>>()
    val codeBacks = CopyOnWriteArrayList<String>()
    val codeAsks = CopyOnWriteArrayList<MemberAsk>()
    val loginAsked = CopyOnWriteArrayList<LoginAsk>()
    val askPieces = CopyOnWriteArrayList<Pair<MemberAsk, Totp>>()
    /** The home each "synced" and "member updated" the app was told named. */
    val synced = CopyOnWriteArrayList<Int>()
    val memberUpdated = CopyOnWriteArrayList<Int>()
    val auto = AutoSync(identity, { homes.all.map { it.vaults } }, net.syncAdvertiser(), net.syncBrowser(name), name, object : AutoSyncListener {
        override fun onScanAsk(home: Int, id: String, purpose: String, by: String, left: Int) { scanAsks.add(home to id) }
        override fun onCodePiece(home: Int, host: String, username: String, piece: Totp, backId: String?) { pieces.add(Piece(home, host, username, piece, backId)) }
        override fun onCodePieceGone(home: Int, host: String, username: String, id: String) { piecesGone.add(home to id) }
        override fun onCodeBack(id: String) { codeBacks.add(id) }
        override fun onCodeAsk(ask: MemberAsk) { codeAsks.add(ask) }
        override fun onLoginAsk(ask: LoginAsk) { loginAsked.add(ask) }
        override fun onCodeAskPiece(ask: MemberAsk, piece: Totp) { askPieces.add(ask to piece) }
        override fun onDeviceSynced(home: Int, atMs: Long) { synced.add(home) }
        override fun onMemberUpdated(home: Int, atMs: Long) { memberUpdated.add(home) }
    }, fast, { key.publicKey }, front = { homes.front.vaults })
    /** Share host: the code shown, and the name "Share with <name>?" asked about. */
    val qrs = LinkedBlockingQueue<String>()
    val asked = LinkedBlockingQueue<String>()
    @Volatile var engine: Engine? = null
    var vault: VaultSession? = null
    var link: Link? = null

    init {
        homes.all.forEach { it.vaults.ensureSlots() } // the app does this when it starts
        if (System.getenv("AUTO_LOG") != null) auto.log = { println("      [$name] $it") }
    }

    fun store(home: Home) = files.store(home.number)

    /** The user passes the device's check. */
    fun biometrics() { key.authenticate(); homes.all.forEach { it.quick.approved() } }

    /** A run of the engine in [home]. */
    fun run(home: Home, body: (Engine) -> Outcome) = async(home, body)

    private fun async(home: Home, body: (Engine) -> Outcome): LinkedBlockingQueue<Outcome> {
        val q = LinkedBlockingQueue<Outcome>()
        lateinit var made: Engine
        made = Engine(identity, home.vaults, net.finder, net.advertiser(), name, object : EngineListener {
            override fun onQr(qr: String) { qrs.put(qr) }
            override fun onShareAsk(name: String) { asked.put(name) }
            override fun onShareApproval() { biometrics(); made.approveShare(true) }
        }, fast, home.quick, { key.publicKey })
        val engine = made
        this.engine = made
        thread(name = "phone-$name", isDaemon = true) { q.put(try { body(engine) } catch (e: Throwable) { Outcome.Failed("threw $e") }) }
        return q
    }

    /** A scanned code, answered by [home]: what the app does once it knows the home. */
    fun scan(home: Home, text: String) = async(home) {
        val s = readScan(text)
        biometrics()
        it.answer(s, home.vaults.locate(s.vaultName))
    }

    /** Share with a phone, from the vault open here. */
    fun hostShare(home: Home) = async(home) { it.hostShare(vault!!) }

    /** A scanned share code, taken by [home]. */
    fun shareScan(home: Home, text: String) = async(home) { val s = readScan(text); it.joinShare(s.qr, s.tailcat) }

    /** What the app does with an Unlocked outcome in [home]. */
    fun adopt(home: Home, o: Outcome): Boolean {
        val u = o as? Outcome.Unlocked ?: return false
        vault = u.vault
        link = u.link
        u.vault.homeHint = home.number
        u.vault.listeners.add(object : VaultSession.Listener {
            override fun onContents(contents: VaultContents) { home.quick.noteEntries(u.vault.vaultBytes, contents.entries, u.vault); home.quick.rebuildIfApproved() }
        })
        u.link.start()
        auto.setUnlocked(u.vault, u.link)
        return true
    }

    fun lock(home: Home) {
        link?.bye()
        vault?.lock()
        home.quick.locked()
        link = null; vault = null
        auto.setUnlocked(null)
    }

    fun entries() = vault?.contents?.entries ?: emptyList()

    /** What is in [home]'s decoy slot (costs an approval): its vault's public bytes, or null. */
    fun decoyVault(home: Home): ByteArray? {
        biometrics()
        val at = home.vaults.locate("not a name anyone uses")
        return (if (at.isDecoy) at.slot.state else at.decoy?.state)?.vault.also { at.close() }
    }
}

/** Two devices set up a vault with [hub] as the Mac: they become devices 2 and 3. */
fun hubSetup(hub: TestHub, a: (String) -> LinkedBlockingQueue<Outcome>, b: (String) -> LinkedBlockingQueue<Outcome>, vaultName: String): Boolean {
    val setupId = randomBytes(16)
    val outA = a(hub.offer(SessionPurpose.PAIR, null, vaultName))
    val pA = hub.pairOne(2, setupId)
    val outB = b(hub.offer(SessionPurpose.PAIR, null, vaultName))
    val pB = hub.pairOne(3, setupId)
    hub.runSetup(pA, pB, setupId)
    val out = outA.next() to outB.next()
    return (out == (Outcome.SetupDone(2) to Outcome.SetupDone(3))).also { if (!it) println("      setup: $out") }
}

/** [d] unlocks [home]'s vault with the Mac. */
fun hubUnlock(hub: TestHub, d: HomePhone, home: Home, vaultName: String): TestHub.HubLink {
    val out = d.scan(home, hub.offer(SessionPurpose.UNLOCK, hub.others(), vaultName))
    val p = hub.opened.next()
    val challenge = hub.vault.unlockChallenge()
    p.send(mapOf("t" to "unlock_request", "challenge" to B64.encode(challenge), "name" to hub.name))
    hub.expect(p, "partial")
    p.send(mapOf("t" to "partial", "partial" to B64.encode(hub.share.partialUnlock(challenge))))
    val o = out.next()
    if (!d.adopt(home, o)) error("unlock with the Mac failed: $o")
    return hub.HubLink(p)
}

fun homesTest(net: LocalNet) {
    // ---- units: colours, the files, a start after a cut-short run ----
    check(HomeColour.ALL == listOf("gold", "teal", "blue", "violet", "magenta", "red", "green", "grey") &&
        HomeColour.stored(HomeColour.toBytes("teal")) == "teal" &&
        Json.parseObject(String(HomeColour.toBytes("teal"))).let { it.keys == setOf("v", "colour") && (it["v"] as Number).toInt() == 1 },
        "homes: eight colours, kept as {\"v\":1,\"colour\":\"<name>\"}")
    check(HomeColour.shown("plaid", 0, null) == "gold" && HomeColour.shown("plaid", 1, "gold") == "teal" && HomeColour.shown(null, 1, "gold") == "teal" &&
        HomeColour.stored("not json".toByteArray()) == null && HomeColour.firstFree("gold") == "teal" && HomeColour.firstFree("teal") == "gold",
        "homes: a missing colour is gold (home 0) or teal; one this version does not know is gold, or teal beside gold")
    check(HomeColour.ALL.all { c -> listOf(false, true).all { dark -> HomeTones.of(c).let { t ->
        HomeTones.contrast(t.onPrimary.of(dark), t.primary.of(dark)) >= 4.5 && HomeTones.contrast(t.onPrimaryContainer.of(dark), t.primaryContainer.of(dark)) >= 4.5 &&
            HomeTones.contrast(t.primary.of(dark), t.surface.of(dark)) >= 4.5 && HomeTones.contrast(t.onSurface.of(dark), t.surface.of(dark)) >= 4.5 &&
            HomeTones.contrast(t.onSurfaceVariant.of(dark), t.surfaceContainerHigh.of(dark)) >= 4.5 } } },
        "homes: every colour, light and dark, keeps 4.5:1 for text on the accent, the accent on the surface and text on the surfaces")
    val unitKey = WindowKey(2_000)
    fun homesOver(f: MemoryHomes) = Homes(f, unitKey) { v -> QuickTier(v, unitKey, authWindowMs = 2_000, publicKey = { unitKey.publicKey }) }
    val old = MemoryStore().also { it.main = byteArrayOf(1, 2, 3); it.tailcat = byteArrayOf(9) }
    val moved = MemoryHomes(old)
    val movedHomes = homesOver(moved)
    check(moved.movedIn == 1 && movedHomes.all.size == 1 && movedHomes.front.number == 0 && (movedHomes.front.files as GatedStore).under === old &&
        movedHomes.front.vaults.homeVault().contentEquals(byteArrayOf(1, 2, 3)) && HomeColour.stored(moved.info[0]) == "gold" && movedHomes.colour(0) == "gold",
        "homes: a device from before homes is moved in before anything is read: what it had is home 0, gold, in front")
    val cut = MemoryHomes().also { it.open(0); it.open(1); it.setNew(1, true) }
    check(homesOver(cut).all.size == 1 && !cut.has(1), "homes: a (+) run that never saved a vault leaves nothing at the next start")
    // Cut short after the vault was saved and before the mark went: the vault is never deleted.
    val saved = MemoryHomes().also { it.open(0); (it.open(1) as MemoryStore).main = byteArrayOf(4, 5); it.setNew(1, true) }
    val savedHomes = homesOver(saved)
    check(savedHomes.all.size == 2 && saved.has(1) && !saved.isNew(1) && savedHomes.front.number == 0 && saved.front == null &&
        savedHomes.home(1)!!.vaults.homeVault().contentEquals(byteArrayOf(4, 5)),
        "homes: a new home whose vault's public bytes are there is kept at the next start: the mark goes, the front stays")
    val shared = MemoryHomes().also {
        it.open(0); it.open(1).createSlots(mapOf("f1" to byteArrayOf(1), "f2" to byteArrayOf(2), "real" to byteArrayOf(3)))
        it.setNew(1, true); it.noteFillers(1, listOf("f1", "f2"))
    }
    check(homesOver(shared).all.size == 2 && !shared.isNew(1), "homes: so is one whose slots hold a file that is not one of the fillers named in its mark")
    val fillersOnly = MemoryHomes().also {
        it.open(0); it.open(1).createSlots(mapOf("f1" to byteArrayOf(1), "f2" to byteArrayOf(2))); it.setNew(1, true); it.noteFillers(1, listOf("f1", "f2"))
    }
    check(homesOver(fillersOnly).all.size == 1 && !fillersOnly.has(1), "homes: one with only its fillers is removed")
    val noList = MemoryHomes().also { it.open(0); it.open(1).createSlots(mapOf("f1" to byteArrayOf(1))); it.setNew(1, true) }
    check(homesOver(noList).all.size == 1 && !noList.has(1), "homes: with no list of fillers in the mark, only the public bytes keep a new home")
    // Storage unread: nothing is written, added or opened until the move is whole.
    val unread = MemoryHomes().also { it.unread = true }
    val unreadHomes = homesOver(unread)
    unreadHomes.front.vaults.ensureSlots()
    val refused = try { unreadHomes.front.vaults.locate("alpha").close(); null } catch (e: ProtocolException) { e.message }
    check(unreadHomes.stuck && !unread.store(0).hasSlots() && !unread.store(0).noVaultMark() && !unreadHomes.front.vaults.hasNoVault() &&
        !unreadHomes.canAdd && unreadHomes.addSecond() == null && refused == STORAGE_PROBLEM && unread.info[0] == null && !unreadHomes.retryStorage(),
        "homes: storage unread: no fillers, no no-vault mark, no home is said to be without a vault, none is added and no slot is opened ($refused)")
    unread.unread = false
    unreadHomes.front.let { before ->
        check(unreadHomes.retryStorage() && !unreadHomes.stuck && unreadHomes.front === before && run { before.vaults.ensureSlots(); unread.store(0).hasSlots() } &&
            HomeColour.stored(unread.info[0]) == "gold",
            "homes: Try again with storage whole finishes the start: the same home, now with its fillers")
    }
    val half = MemoryHomes().also { it.open(1); it.saveInfo(1, HomeColour.toBytes("blue")); it.saveFront("1".toByteArray()) }
    val halfHomes = homesOver(half)
    check(!half.has(0) && half.has(1) && halfHomes.all.size == 1 && halfHomes.front.number == 1 && halfHomes.colour(1) == "blue",
        "homes: a device whose one vault is in home 1 starts with that home, under its number, colour kept: nothing is renamed and no home 0 is made")
    val noFront = MemoryHomes().also { it.open(1); it.saveInfo(1, HomeColour.toBytes("blue")) }
    val staleFront = MemoryHomes().also { it.open(1); it.saveFront("0".toByteArray()) }
    check(homesOver(noFront).front.number == 1 && homesOver(staleFront).front.number == 1,
        "homes: with no front file, or one naming a home that is not there, the home that is there is in front")
    val newZero = halfHomes.addSecond()
    check(newZero != null && newZero.number == 0 && half.has(0) && half.isNew(0) && halfHomes.adding === newZero && halfHomes.front.number == 1 &&
        halfHomes.colour(0) != "blue" && halfHomes.all.map { it.number } == listOf(0, 1),
        "homes: (+) beside a vault in home 1 makes home 0, marked new, in a colour the other does not have; the vault here stays in front")
    halfHomes.discardNew()
    check(!half.has(0) && halfHomes.all.map { it.number } == listOf(1) && halfHomes.front.number == 1, "homes: cancelled, home 0 goes and home 1 is as it was")
    val newOnly = MemoryHomes().also { it.open(1); it.open(0).createSlots(mapOf("f1" to byteArrayOf(1))); it.setNew(0, true); it.noteFillers(0, listOf("f1")); it.saveFront("1".toByteArray()) }
    check(homesOver(newOnly).all.map { it.number } == listOf(1) && !newOnly.has(0), "homes: a start removes a new home 0 that holds no vault, as it does a new home 1")

    // ---- two phones, each in two vaults ----
    val hubA = net.hub("Homes Mac A")
    val hubB = net.hub("Homes Mac B")
    val x = HomePhone("Homes X", net)
    val q = HomePhone("Homes Q", net)
    check(x.homes.all.size == 1 && !x.homes.two && !x.homes.canAdd && x.homes.other == null, "homes: a new phone has one home, and no (+) before it holds a vault")
    val x0 = x.homes.front
    val q0 = q.homes.front
    check(hubSetup(hubA, { x.scan(x0, it) }, { q.scan(q0, it) }, "alpha") && x.homes.canAdd && x0.vaults.hasVault(),
        "homes: a vault in home 0 on both; now (+) is offered")
    // (+), cancelled: nothing of it stays.
    val tried = x.homes.addSecond()!!
    check(x.files.has(1) && x.files.isNew(1) && x.homes.adding === tried && x.homes.front === x0 && x.homes.colour(1) == "teal" &&
        x.store(tried).slotCount > 0 && !x.homes.canAdd, "homes: (+) makes home 1, marked new, with its slots and fillers and a colour home 0 does not have; home 0 stays in front")
    x.homes.discardNew()
    check(!x.files.has(1) && x.homes.all.size == 1 && x.homes.adding == null && x.homes.canAdd, "homes: Cancel removes it")
    // (+), a second vault saved in it.
    val x1 = x.homes.addSecond()!!
    val q1 = q.homes.addSecond()!!
    val setB = hubSetup(hubB, { x.scan(x1, it) }, { q.scan(q1, it) }, "beta")
    check(setB && x.homes.keepNew(x1) && q.homes.keepNew(q1) && x.homes.front === x1 && String(x.files.front!!) == "1" && !x.files.isNew(1) &&
        x.homes.two && !x.homes.canAdd && x.homes.addSecond() == null && x.homes.adding == null,
        "homes: a vault saved in the new home keeps it and brings it to the front; two homes is the most")
    val alpha = x0.vaults.homeVault()!!
    val beta = x1.vaults.homeVault()!!
    check(!alpha.contentEquals(beta) && x1.vaults.inAnotherHome(alpha) && x0.vaults.inAnotherHome(beta) && !x0.vaults.inAnotherHome(alpha) &&
        x.homes.withMark(vaultMark(beta)) === x1 && x.homes.withMark(vaultMark(alpha)) === x0 && x1.vaults.home == 1,
        "homes: each home has its own vault, found by its mark; a vault in one home is refused in the other")
    check(!x.homes.setColour(1, "gold") && x.homes.setColour(1, "violet") && x.homes.colour(1) == "violet" && !x.homes.setColour(0, "violet") &&
        !x.homes.setColour(0, "plaid") && HomeColour.stored(x.files.info[1]) == "violet",
        "homes: a colour is kept in the home's home.json; the other home's colour is refused")

    // ---- finding the vault a scanned code names ----
    x.biometrics()
    val byName = x.homes.find("alpha", null)
    check(byName.home === x0 && byName.known && byName.at.hasVault && !byName.at.isDecoy, "homes: a code's name is looked up in the home in front, then the other: the real slot answers")
    byName.at.close()
    x.biometrics()
    val byRoster = x.homes.find("no such vault", ownIdentity(q.identity))
    check(byRoster.known && byRoster.home === x1, "homes: no real slot: the home whose roster has the showing device, the one in front first")
    byRoster.at.close()
    x.biometrics()
    val stranger = x.homes.find("no such vault", ownIdentity(SoftwareIdentity()))
    check(!stranger.known && stranger.home === x1, "homes: no home knows it: the front home answers, as a device with one home does")
    stranger.at.close()

    // Two vaults of one name on a phone: nothing refuses it (that would tell the vault's name from the decoy's); the showing device settles which.
    val hubTC = net.hub("Homes Mac C")
    val hubTD = net.hub("Homes Mac D")
    val twinA = HomePhone("Homes T", net)
    val twinB = HomePhone("Homes W", net)
    val twinA0 = twinA.homes.front
    val twinC = hubSetup(hubTC, { twinA.scan(twinA0, it) }, { twinB.scan(twinB.homes.front, it) }, "twin")
    val twinA1 = twinA.homes.addSecond()!!
    val twinB1 = twinB.homes.addSecond()!!
    val twinD = hubSetup(hubTD, { twinA.scan(twinA1, it) }, { twinB.scan(twinB1, it) }, "twin")
    check(twinC && twinD && twinA.homes.keepNew(twinA1) && twinA.homes.two && !twinA0.vaults.homeVault()!!.contentEquals(twinA1.vaults.homeVault()!!),
        "homes: from (+), a second vault under the first one's name is saved, with nothing said of the name")
    fun twin(identity: ByteArray?): Home { twinA.biometrics(); return twinA.homes.find("twin", identity).let { f -> f.at.close(); check(f.known && !f.at.isDecoy, "homes: a vault of that name answers"); f.home } }
    check(twinA.homes.front === twinA1 && twin(ownIdentity(hubTC.identity)) === twinA0 && twin(ownIdentity(hubTD.identity)) === twinA1,
        "homes: two vaults of one name: the code opens the one the showing device is in, in front or not")
    check(twin(ownIdentity(twinB.identity)) === twinA1 && twin(ownIdentity(SoftwareIdentity())) === twinA1, "homes: a device in both, or in neither: the one in front")

    // ---- unlocking one home never touches the other's quick store or inbox ----
    q.biometrics(); q0.quick.saveLocked("alpha-only.example", "qa", "pw-a")
    q.biometrics(); q1.quick.saveLocked("beta-only.example", "qb", "pw-b")
    x.biometrics(); x1.quick.saveLocked("x-beta.example", "xb", "pw-xb")
    check(q.store(q0).inboxCount == 1 && q.store(q1).inboxCount == 1 && x.store(x1).inboxCount == 1 && x.store(x0).inboxCount == 0,
        "homes: a locked save goes into its own home's inbox")
    val s1 = x.store(x1)
    val was = listOf(s1.quick, s1.decoyQuick, s1.activity, s1.mainRoster, s1.devicePackage, s1.main)
    val wasWrites = s1.quickWrites
    val wasSlots = s1.slotCount
    x.homes.bringToFront(0)
    check(String(x.files.front!!) == "0" && x.homes.front === x0 && x.homes.other === x1, "homes: the other home comes to the front, and `front` says so")
    val macA = hubUnlock(hubA, x, x0, "alpha")
    waitFor("alpha opens on X") { x.vault!!.ready }
    x.biometrics(); x0.quick.noteEntries(x.vault!!.vaultBytes, x.entries(), x.vault); x0.quick.rebuildIfApproved()
    x.vault!!.add("alpha.example", "a", "pw-alpha", "")
    waitFor("the alpha login is in X's quick store") { x.biometrics(); x0.quick.lookup("alpha.example").size == 1 }
    val now = listOf(s1.quick, s1.decoyQuick, s1.activity, s1.mainRoster, s1.devicePackage, s1.main)
    check(was.indices.all { i -> was[i].contentEquals(now[i]) } && s1.quickWrites == wasWrites && s1.inboxCount == 1 && s1.slotCount == wasSlots,
        "homes: unlocking home 0's vault, and using it, leaves home 1's quick store, inbox, slots and activity as they were")
    x.biometrics()
    check(x1.quick.lookup("alpha.example").isEmpty() && run { x.biometrics(); x1.quick.lookup("x-beta.example").size == 1 },
        "homes: a Get in home 1 finds its own locked save, and nothing of the vault open in home 0")

    // ---- two devices in two vaults: each vault syncs on its own session ----
    x.auto.start(); q.auto.start()
    check(eventually { q.store(q0).inboxCount == 0 && x.entries().any { it.host == "alpha-only.example" && it.password == "pw-a" } } &&
        eventually { q.store(q0).devicePackage != null },
        "homes: Q, locked, hands home 0's inbox to X's open alpha vault and gets a device package for it")
    // Meanwhile the two locked beta homes are on a session of their own: each carries the other's save
    // (APP-PROTOCOL.md "Locked devices carry"), and none of it reaches the open alpha vault.
    check(eventually { q.store(q1).inboxCount == 2 && x.store(x1).inboxCount == 2 } && run { Thread.sleep(1_000); true } &&
        q.store(q1).devicePackage == null && x.entries().none { it.host == "beta-only.example" || it.host == "x-beta.example" } && x.store(x0).inboxCount == 0,
        "homes: the beta homes, both locked, sync with each other on their own session; nothing of beta is in alpha (${q.store(q1).inboxCount} ${x.store(x1).inboxCount} ${x.entries().map { it.host }})")
    // scan_ask with a mark reaches the home of that vault, whatever is in front there (Q's front is home 1).
    val askA = x.auto.scanAsk("export", x.name)
    check(eventually { q.scanAsks.any { it.second == askA } } && run { Thread.sleep(600); q.scanAsks.filter { it.second == askA } == listOf(0 to askA) } && q.homes.front === q1,
        "homes: scan_ask from the alpha vault reaches Q's home 0, once, though its home 1 is in front (${q.scanAsks})")
    x.auto.scanAskEnd(askA)
    // The other vault: lock, bring it to the front, unlock.
    x.lock(x0)
    x.homes.bringToFront(1)
    val macB = hubUnlock(hubB, x, x1, "beta")
    waitFor("beta opens on X") { x.vault!!.ready }
    check(eventually { q.store(q1).inboxCount == 0 && x.entries().any { it.host == "beta-only.example" && it.password == "pw-b" } } &&
        eventually { x.entries().any { it.host == "x-beta.example" } } && x.entries().none { it.host == "alpha-only.example" || it.host == "alpha.example" },
        "homes: with beta open, Q's home 1 inbox (and X's own) joins it; nothing of alpha is in it")
    val askB = x.auto.scanAsk("export", x.name)
    check(eventually { q.scanAsks.any { it.second == askB } } && run { Thread.sleep(600); q.scanAsks.filter { it.second == askB } == listOf(1 to askB) },
        "homes: scan_ask from the beta vault reaches Q's home 1 (${q.scanAsks.filter { it.second == askB }})")
    x.auto.scanAskEnd(askB)
    x.lock(x1)

    // ---- each home has its own decoy ----
    val decoy0 = x.decoyVault(x0)
    val decoy1 = x.decoyVault(x1)
    check(decoy0 != null && decoy1 != null && !decoy0.contentEquals(decoy1) && !decoy0.contentEquals(alpha) && !decoy1.contentEquals(beta),
        "homes: each home has its own decoy vault, in its own slots")
    x.biometrics()
    val wrong0 = x0.vaults.locate("beta")
    x.biometrics()
    val wrong1 = x1.vaults.locate("alpha")
    check(!(wrong0.hasVault && !wrong0.isDecoy) && !(wrong1.hasVault && !wrong1.isDecoy), "homes: a vault's name opens nothing real in the other home")
    wrong0.close(); wrong1.close()

    // ---- a device from before homes sends no mark: the home that knows it answers ----
    val hubD = net.hub("Homes Mac D")
    val hubE = net.hub("Homes Mac E")
    val z = HomePhone("Homes Z", net)
    val w = Device("Homes W", net)
    val o = Device("Homes Old", net)
    val z0 = z.homes.front
    val setD = hubSetup(hubD, { z.scan(z0, it) }, { w.scan(it) }, "delta")
    val z1 = z.homes.addSecond()!!
    val setE = hubSetup(hubE, { z.scan(z1, it) }, { o.scan(it) }, "eps")
    check(setD && setE && z.homes.keepNew(z1), "homes: Z is in delta (home 0, with W) and eps (home 1, with an old device)")
    o.auto.home(0)!!.marks = false
    z.homes.bringToFront(0)
    listOf(z.auto, w.auto, o.auto).forEach { it.start() }
    val askOld = o.auto.scanAsk("unlock", o.name)
    check(eventually { z.scanAsks.any { it.second == askOld } } && run { Thread.sleep(600); z.scanAsks.filter { it.second == askOld } == listOf(1 to askOld) },
        "homes: scan_ask with no mark falls back to the home whose roster has the sender: home 1, though home 0 is asked first (${z.scanAsks})")
    val askNew = w.auto.scanAsk("unlock", w.name)
    check(eventually { z.scanAsks.any { it.second == askNew } } && run { Thread.sleep(600); z.scanAsks.filter { it.second == askNew } == listOf(0 to askNew) },
        "homes: and one with a mark goes to the home of that vault (${z.scanAsks.filter { it.second == askNew }})")
    o.auto.scanAskEnd(askOld); w.auto.scanAskEnd(askNew)
    listOf(z.auto, w.auto, o.auto, q.auto).forEach { it.stop() }

    // ---- delete: one home goes; the other stays under its number ----
    x.auto.stop()
    val x1Before = x.homes.home(1)!!
    val x1Store = x.files.store(1)
    val left = x.homes.delete(x0)
    val kept = x.homes.front
    check(left === kept && kept === x1Before && x.files.store(1) === x1Store && x.homes.all.size == 1 && kept.number == 1 && kept.vaults.home == 1 &&
        !x.files.has(0) && x.files.has(1) && String(x.files.front!!) == "1" && x.homes.colour(1) == "violet" && kept.vaults.homeVault().contentEquals(beta) && x.homes.canAdd,
        "homes: deleting home 0's vault removes its folder; the other stays home 1, the same objects over the same files, with its colour and vault, in front, and (+) is back")
    // A restart: the same files, read again.
    val again = Homes(x.files, x.key) { v -> QuickTier(v, x.key, authWindowMs = 2_000, publicKey = { x.key.publicKey }) }
    x.biometrics()
    val reopened = again.front.vaults.locate("beta")
    check(again.all.map { it.number } == listOf(1) && again.front.number == 1 && !x.files.has(0) && again.colour(1) == "violet" &&
        again.front.vaults.homeVault().contentEquals(beta) && reopened.hasVault && !reopened.isDecoy && again.canAdd,
        "homes: after a restart the vault is still home 1, alone and in front, and opens by its name; no home 0 was made")
    reopened.close()
    val plus = again.addSecond()
    check(plus != null && plus.number == 0 && x.files.has(0) && x.files.isNew(0) && again.front.number == 1 && again.colour(0) != "violet",
        "homes: (+) then makes home 0")
    again.discardNew()
    check(!x.files.has(0) && again.all.map { it.number } == listOf(1), "homes: and cancelling it leaves home 1 alone again")
    // A home (+) made that holds a share is never discarded: a slot that is not one of its fillers, with or without the public bytes.
    run {
        val f = MemoryHomes()
        val hs = homesOver(f)
        hs.front.vaults.ensureSlots(); hs.front.vaults.keepVault(byteArrayOf(1, 2, 3))
        val n = hs.addSecond()!!
        check(f.made == listOf(0, 1), "homes: (+) says the home is made under its number (a removal noted for it is over)")
        check(!hs.newHoldsVault(n) && hs.discardNew() && !f.has(1), "homes: a new home with only its fillers is discarded")
        val m = hs.addSecond()!!
        f.store(1).writeSlot("share", byteArrayOf(9))
        check(hs.newHoldsVault(m) && !hs.discardNew() && f.has(1) && !f.isNew(1) && hs.all.size == 2 && hs.front.number == 1 && String(f.front!!) == "1",
            "homes: a new home that holds a share is kept when its run ends, and comes to the front")
        check(homesOver(f).all.size == 2, "homes: and a start keeps it")
        // The only vault deleted while its folder cannot be dropped: the re-made home 0 is still said to be made.
        val g = MemoryHomes()
        val one = homesOver(g)
        one.front.vaults.ensureSlots(); one.front.vaults.keepVault(byteArrayOf(1))
        g.dropFails = true
        one.delete(one.front)
        check(g.made == listOf(0, 0) && one.all.map { it.number } == listOf(0), "homes: the re-made home 0 ends any removal noted for it, also when the drop fails")
        // A device with no home at all: home 0 is made at the start, and said to be.
        val fresh = MemoryHomes()
        homesOver(fresh)
        check(fresh.made == listOf(0), "homes: a start that makes home 0 ends any removal noted for it")
        // A new home with no list of its fillers: kept when its slots hold a file and its public bytes are there, even empty.
        val bare = MemoryHomes().also { it.open(1).also { s -> s.createSlots(mapOf("a" to byteArrayOf(1))); s.saveMain(byteArrayOf(1)) }
            it.open(0).also { s -> s.createSlots(mapOf("f" to byteArrayOf(1))); s.saveMain(ByteArray(0)) }; it.setNew(0, true) }
        check(homesOver(bare).all.size == 2, "homes: a new home with no list is kept when slots hold a file and the public bytes' file exists")
        val none = MemoryHomes().also { it.open(1).also { s -> s.createSlots(mapOf("a" to byteArrayOf(1))); s.saveMain(byteArrayOf(1)) }
            it.open(0).createSlots(mapOf("f" to byteArrayOf(1))); it.setNew(0, true) }
        check(homesOver(none).all.size == 1, "homes: and removed when the public bytes' file is not there")
        // A real unlock makes the opened vault the home's: stale public bytes are repaired, never with the other home's vault.
        val rep = MemoryHomes()
        val rh = homesOver(rep)
        rh.front.vaults.ensureSlots(); rh.front.vaults.keepVault(byteArrayOf(1, 2, 3))
        val r2 = rh.addSecond()!!
        r2.vaults.keepVault(byteArrayOf(7, 7, 7)); rh.keepNew(r2)
        rh.home(0)!!.vaults.keepVaultIfNone(byteArrayOf(4, 5, 6))
        check(rh.home(0)!!.vaults.homeVault().contentEquals(byteArrayOf(4, 5, 6)), "homes: a real unlock writes the opened vault's public bytes over stale ones")
        rh.home(0)!!.vaults.keepVaultIfNone(byteArrayOf(7, 7, 7))
        check(rh.home(0)!!.vaults.homeVault().contentEquals(byteArrayOf(4, 5, 6)), "homes: never with the vault of the device's other home")
        // A start where the colour cannot be written and a new home cannot be removed still starts.
        val full = MemoryHomes().also { it.open(0).also { s -> s.createSlots(mapOf("f" to byteArrayOf(1))); s.saveMain(byteArrayOf(1)) }
            it.open(1); it.setNew(1, true); it.dropFails = true; it.infoFails = true }
        check(!throws<Exception> { homesOver(full) }, "homes: a start whose writes fail (a full disk, a file in use) still starts")
        // The new home's folder cannot be removed when its run is cancelled: it is no home here all the same.
        val stuck = MemoryHomes()
        val sh = homesOver(stuck)
        sh.front.vaults.ensureSlots(); sh.front.vaults.keepVault(byteArrayOf(1, 2, 3))
        val dead = sh.addSecond()!!
        stuck.dropFails = true
        check(sh.discardNew() && sh.all.none { it === dead } && sh.all.size == 1 && sh.front.number == 0,
            "homes: a cancelled new home whose folder cannot be removed is unlisted, not left as a dead home")
        // The pinned executors: a task cancelled while it waits, or never run, lets its hold go.
        var held = 0
        val hp = HomePin({ null }, { synchronized(fresh) { held += it } })
        val under = java.util.concurrent.Executors.newSingleThreadExecutor()
        val px = hp.executor(under, flows = true)
        val gate = java.util.concurrent.CountDownLatch(1)
        px.execute { gate.await() }
        val waiting = px.submit { }
        val never = px.submit(java.util.concurrent.Callable { 1 })
        waiting.cancel(false)
        check(synchronized(fresh) { held } == 3, "pin: three tasks hold the front (${synchronized(fresh) { held }})")
        gate.countDown()
        check(never.get() == 1 && eventually { synchronized(fresh) { held } == 0 }, "pin: a task cancelled while it waited lets its hold go")
        val gate2 = java.util.concurrent.CountDownLatch(1)
        px.execute { gate2.await() }
        px.execute { }
        px.shutdownNow()
        gate2.countDown()
        check(eventually { synchronized(fresh) { held } == 0 }, "pin: tasks that never ran let their holds go at shutdown")
        check(throws<UnsupportedOperationException> { px.invokeAll(listOf(java.util.concurrent.Callable { 1 })) }, "pin: invokeAll is refused, never run unpinned")
    }
    x.biometrics()
    val still = kept.vaults.locate("beta")
    x.biometrics()
    val gone = kept.vaults.locate("alpha")
    check(still.hasVault && !still.isDecoy && !(gone.hasVault && !gone.isDecoy), "homes: the vault that stayed still opens by its name; the deleted one's name finds nothing real")
    still.close(); gone.close()
    val empty = x.homes.delete(kept)
    check(x.homes.all.size == 1 && empty.number == 0 && !x.files.has(1) && String(x.files.front!!) == "0" && !empty.vaults.hasVault() && empty.vaults.hasNoVault() && x.homes.colour(0) == "gold" &&
        !x.homes.canAdd && x.files.store(0).slotCount > 0 && x.files.store(0).inboxCount == 0,
        "homes: deleting the only vault (it was in home 1) leaves one empty home 0: gold, marked no-vault, with fresh fillers")
}
