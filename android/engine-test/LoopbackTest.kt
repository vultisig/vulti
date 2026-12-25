// Desktop JVM test of the phone protocol engine (com.vulti.engine) over real
// loopback TCP, against docs/APP-PROTOCOL.md: engines with software P-256 keys
// in place of AndroidKeyStore, a test Mac and a member phone written from the
// document (TestHub.kt), and the harness in Harness.kt.
//
// This file: setup with the test Mac; unlock as its guest; unlock with one
// phone hosting; live sync, ping, bye, dropped and silent links, denied and
// unknown devices; the quick tier, locked saves and passkeys. Beside it:
//  - Units.kt: password health, the list model, autofill rules, photos;
//  - ContentTests.kt: files over the link, items, backup and the CSV;
//  - DecoyTests.kt: the decoy vault and the activity box;
//  - DeviceTests.kt: rename, Add device, the main vault and delete, the
//    emergency key, two-device vaults;
//  - ShareTests.kt: sharing, and automatic sync.
//
// Run with android/engine-test/run.sh [rounds | auto].
import com.vulti.engine.*
import uniffi.vulti_ffi.*
import kotlin.system.exitProcess

// ------------------------------------------------------------------ main

fun main(args: Array<String>) {
    val rounds = args.firstOrNull()?.toIntOrNull() ?: 1
    // The tests' devices use tailcat alone, as before the trial; the iroh test says what each of its devices uses.
    Iroh.off = true
    try {
        listTests()
        rawFrameTests()
        // `list`: only the list model checks above.
        if (args.firstOrNull() == "list") Unit
        // `auto`: only the automatic-sync checks (quicker while working on them).
        else if (args.firstOrNull() == "auto") autoSyncTest(LocalNet().also { it.fixed += HubCandidate("Decoy", decoyHub()) })
        // `interop <dir>`: the inbox with the Apple harness in another process (scripts/interop-inbox.sh).
        else if (args.firstOrNull() == "interop") interopTest(java.io.File(args[1]))
        // `share`: only the sharing checks.
        // `carry`: only two locked devices carrying each other's saves.
        else if (args.firstOrNull() == "carry") lockedInboxTest(LocalNet().also { it.fixed += HubCandidate("Decoy", decoyHub()) })
        // `records`: changes reaching locked devices, and a member's saves through a locked owner device.
        else if (args.firstOrNull() == "records") recordsTest(LocalNet().also { it.fixed += HubCandidate("Decoy", decoyHub()) })
        // `relay`: only the changes a locked device hears of by way of another locked one.
        else if (args.firstOrNull() == "relay") relayTest(LocalNet().also { it.fixed += HubCandidate("Decoy", decoyHub()) })
        else if (args.firstOrNull() == "drop") lockedDropTest(LocalNet().also { it.fixed += HubCandidate("Decoy", decoyHub()) })
        // `item`: only a typed item saved while locked.
        else if (args.firstOrNull() == "item") lockedItemTest(LocalNet().also { it.fixed += HubCandidate("Decoy", decoyHub()) })
        // `recent`: only Recent and last used across devices.
        else if (args.firstOrNull() == "recent") recentSyncTest(LocalNet())
        // `history`: only use history, Retired and the second factor (SPEC.md 6.28).
        else if (args.firstOrNull() == "history") historyTest(LocalNet())
        // `retireddecoy`: only "Use retired logins as decoy" (SPEC.md 6.12).
        else if (args.firstOrNull() == "retireddecoy") retiredDecoyTest(LocalNet())
        // `quickrace`: only a rebuild running when the vault stops being main.
        else if (args.firstOrNull() == "quickrace") quickRaceTest(LocalNet())
        else if (args.firstOrNull() == "share") shareTest(LocalNet().also { it.fixed += HubCandidate("Decoy", decoyHub()) })
        // `recent`: only Recent shared between the devices of a vault.
        else if (args.firstOrNull() == "recent") recentSyncTest(LocalNet().also { it.fixed += HubCandidate("Decoy", decoyHub()) })
        // `add`: only Add device (hosted by the Mac and by a phone).
        else if (args.firstOrNull() == "add") addDeviceTest(LocalNet().also { it.fixed += HubCandidate("Decoy", decoyHub()) })
        // `rename`: only a rename hosted by a phone.
        else if (args.firstOrNull() == "rename") phoneRenameTest(LocalNet().also { it.fixed += HubCandidate("Decoy", decoyHub()) })
        // `pq`: only post-quantum device identities.
        else if (args.firstOrNull() == "pq") pqIdentityTest(LocalNet().also { it.fixed += HubCandidate("Decoy", decoyHub()) })
        // `two`: only the setup checks for two and three devices.
        else if (args.firstOrNull() == "two") twoDeviceTest(LocalNet().also { it.fixed += HubCandidate("Decoy", decoyHub()) })
        // `handles`: only a Rust object destroyed while a call is using it.
        else if (args.firstOrNull() == "handles") handleTest()
        // `setupfail`: only a setup that a device leaves, or that cannot reach the other device.
        else if (args.firstOrNull() == "setupfail") setupFailTest(LocalNet())
        // `emergency`: only the emergency key (export, recover, Add device with the key).
        else if (args.firstOrNull() == "emergency") emergencyTest(LocalNet().also { it.fixed += HubCandidate("Decoy", decoyHub()) })
        // `prev`: only the previous key share (kept until confirmed, the unlock fallback) and rejoining through Add device.
        else if (args.firstOrNull() == "prev") prevShareTest(LocalNet().also { it.fixed += HubCandidate("Decoy", decoyHub()) })
        // `root`: only a key change with an app from before the signing root.
        else if (args.firstOrNull() == "root") signingRootTest(LocalNet())
        // `picture`: only the picture sent to every device (picture key, export).
        else if (args.firstOrNull() == "picture") pictureSentTest(LocalNet().also { it.fixed += HubCandidate("Decoy", decoyHub()) })
        // `one`: only one-device vaults (setup alone, its two keys, Add device with a key).
        else if (args.firstOrNull() == "one") oneDeviceTest(LocalNet().also { it.fixed += HubCandidate("Decoy", decoyHub()) })
        // `backup`: only the encrypted backup, restore and the CSV.
        else if (args.firstOrNull() == "backup") backupTest(LocalNet().also { it.fixed += HubCandidate("Decoy", decoyHub()) })
        // `fetch`: only the progress of getting many records over a link.
        else if (args.firstOrNull() == "fetch") fetchTest(LocalNet().also { it.fixed += HubCandidate("Decoy", decoyHub()) })
        // `link`: only showing the unlock code again from an open vault.
        else if (args.firstOrNull() == "link") linkAgainTest(LocalNet().also { it.fixed += HubCandidate("Decoy", decoyHub()) })
        // `codes`: only importing one-time codes (Google transfer, Aegis / 2FAS / otpauth exports, gather and resolve).
        else if (args.firstOrNull() == "codes") codeImportTest()
        // `tailcat`: only the tailcat checks (needs libtailcat and the internet; not in the full run).
        else if (args.firstOrNull() == "tailcat") tailcatTest()
        // `iroh`: only iroh beside tailcat (needs libtailcat, libvulti_net and the internet; not in the full run).
        else if (args.firstOrNull() == "iroh") irohTest()
        // `netlab`: only the tailcat flows over the in-memory network lab, with latency, bandwidth, silence and cuts (offline).
        else if (args.firstOrNull() == "netlab") netLabTest()
        // `bench [n]`: how long an unlock of n logins takes.
        else if (args.firstOrNull() == "bench") benchTest(args.getOrNull(1)?.toIntOrNull() ?: 1500)
        // `cosign`: only co-signers.
        else if (args.firstOrNull() == "cosign") { cosignTest(LocalNet()); watchTest(LocalNet()) }
        // `health`: only password health and the breach check.
        else if (args.firstOrNull() == "health") healthTest()
        else {
            healthTest()
            photoTests()
            codeImportTest()
            cosignTest(LocalNet())
            watchTest(LocalNet())
            for (r in 1..rounds) {
                println("---- round $r of $rounds")
                runAll()
            }
        }
    } catch (e: Throwable) {
        e.printStackTrace(); println("FAIL  test aborted: $e"); exitProcess(1)
    }
    println(if (failures == 0) "all $checks checks passed" else "$failures of $checks check(s) FAILED")
    exitProcess(if (failures == 0) 0 else 1)
}

fun runAll() {
    handleTest()
    val net = LocalNet()
    net.fixed += HubCandidate("Decoy", decoyHub())
    val hub = net.hub("Test Mac")
    val a = Device("Pixel A", net)
    val b = Device("Pixel B", net)

    // ---- a phone with no vault ----
    val decoysA = a.store.slotCount
    val decoysB = b.store.slotCount
    check(decoysA in 5..11 && decoysB in 5..11, "new phone: the slots start with 5 to 11 decoys ($decoysA, $decoysB)")
    check(!a.vaults.hasMain() && a.store.quick == null, "new phone: no main vault, so nothing for Get and Add")
    check(a.scan(hub.offer(SessionPurpose.UNLOCK, null)).next() == Outcome.Failed("no vault") && hub.opened.isEmpty(),
        "new phone: an unlock code for a vault it does not have is refused before connecting")
    a.biometrics()
    check(a.quick.lookup("bank.com").isEmpty() && throws<ProtocolException> { a.quick.saveLocked("bank.com", "u", "p") } && a.store.inboxCount == 0,
        "new phone: Get finds nothing and a locked save is refused without a main vault")

    // ---- setup (Mac hosts; phones are guests) ----
    check(setupVault(hub, a, b, "main"), "setup: phones become devices 2 and 3")
    check(a.stages.firstOrNull() == Stage.WAITING_FOR_OTHER_PHONE && b.stages.first() == Stage.CREATING_VAULT,
        "setup: first phone is told to wait for the other phone, second goes straight to creating")
    check(a.joins.first() == JoinProgress(mapOf(1 to "Other device", 2 to "Pixel A")) &&
        a.joins.last() == JoinProgress(mapOf(1 to "Other device", 2 to "Pixel A", 3 to "Other device"), complete = true) &&
        b.joins.last() == JoinProgress(mapOf(1 to "Other device", 2 to "Other device", 3 to "Pixel B"), complete = true),
        "setup: the join picture fills in, with fallback names from a Mac that sends none (${a.joins.size} / ${b.joins.size})")
    check(JoinProgress.parse(mapOf("1" to " Mac ", "4" to "x", "2" to "", "3" to 5)) == mapOf(1 to "Mac") &&
        !JoinProgress(mapOf(1 to "a", 2 to "b", 3 to "c"), newcomer = 3).edge(1, 3) &&
        JoinProgress(mapOf(1 to "a", 2 to "b", 3 to "c"), newcomer = 3).edge(1, 2) && !JoinProgress(mapOf(1 to "a")).edge(1, 2),
        "join picture: received names cleaned; the new device's lines only when complete")
    check(JoinProgress(mapOf(1 to "a", 2 to "b", 3 to "c"), newcomer = 3, received = 2 to 5).let {
        it.steps()[2].detail == "Receiving the vault, part 2 of 5" && it.completed().received == null && it.completed().steps()[2].detail == "Added" },
        "join steps: the new device counts the vault's parts, and the count goes when it is done")
    val mainA = a.stored("Main ")
    val mainB = b.stored("main")
    check(mainA != null && mainB != null && mainA.deviceId == 2 &&
        KeyShare.fromBytes(mainA.share).vaultPublicKey().contentEquals(hub.share.vaultPublicKey()) &&
        mainA.roster.getValue(3).contentEquals(ownIdentity(b.identity)) &&
        mainB.vault.contentEquals(hub.vault.toBytes()), "setup: share, roster and vault are in the slot for the QR's name")
    check(a.store.slotCount == decoysA + 2 && b.store.slotCount == decoysB + 2, "setup: two more slots among the fillers (the vault and its decoy vault)")
    val heldA = a.decoyStored()
    val heldB = b.decoyStored()
    check(heldA != null && heldB != null && heldA.vault.contentEquals(hub.decoyVault.toBytes()) && heldB.vault.contentEquals(hub.decoyVault.toBytes()) &&
        !heldA.vault.contentEquals(hub.vault.toBytes()) && heldA.share.contentEquals(mainA!!.share) && heldA.deviceId == 2 && heldB.deviceId == 3 &&
        heldA.roster.getValue(3).contentEquals(ownIdentity(b.identity)) && VaultLog.fromBytes(heldA.log).count() == 0uL,
        "setup: the decoy vault the Mac sent is in the decoy slot, with the same share and roster and an empty log")
    check(a.vaults.isMain(hub.vault.toBytes()) && b.vaults.isMain(hub.vault.toBytes()), "setup: the first vault on a phone becomes its main vault")
    check(a.stored("mian") == null && a.stored("main2") == null, "a wrong name has no slot of its own")
    check(a.scan(hub.offer(SessionPurpose.PAIR, null)).next() == Outcome.Failed("already set up") && hub.opened.isEmpty(),
        "setup: a pair code for a name this phone already has is refused before connecting")
    check(a.scan(hub.offer(SessionPurpose.PAIR, null, "second")).next() == Outcome.Failed("already set up") && hub.opened.isEmpty() &&
        a.store.slotCount == decoysA + 2, "setup: one vault per phone; a pair code for any other name is refused too")

    // Mac has one login before any unlock.
    val bank = login("bank.com", "alice", "hunter2", at = nowSeconds() - 100)
    synchronized(hub.logLock) { hub.log.add(hub.unlocked.sealEntry(hub.vault, bank)) }

    // ---- phone B as guest of the v3 Mac ----
    val unlockQr = hub.offer(SessionPurpose.UNLOCK, hub.others())
    val approvalsBefore = b.approvals
    val outU = b.scan(unlockQr)
    val pU = hub.opened.next()
    check(pU.session.peerIdentity().contentEquals(hub.roster.getValue(3)), "guest: session authenticates device 3 against the pinned roster")
    val challenge = hub.vault.unlockChallenge()
    pU.send(mapOf("t" to "unlock_request", "challenge" to B64.encode(challenge), "name" to hub.name))
    val partialMsg = hub.expect(pU, "partial")
    check(partialMsg["name"] == "Pixel B", "guest: partial carries the guest's name (${partialMsg["name"]})")
    val hubUnlocked = hub.vault.unlock(hub.share.publicShares(), listOf(hub.share.partialUnlock(challenge), partialMsg.bytes("partial")))
    check(hubUnlocked.openEntry(hub.unlocked.sealEntry(hub.vault, bank)).password == "hunter2", "guest: Mac unlocks with the phone's partial")
    pU.send(mapOf("t" to "partial", "partial" to B64.encode(hub.share.partialUnlock(challenge))))
    val resU = outU.next()
    check(resU is Outcome.Unlocked && b.unlockingWith == hub.name, "guest: phone is unlocked too, showing \"Unlocking with ${b.unlockingWith}\" ($resU)")
    check(b.approvals - approvalsBefore == 1, "guest: one approval, right after the scan, and no second question")
    b.adopt(resU)
    val hubLink = hub.HubLink(pU)
    check(eventually { same(b.entries(), hub.entries()) && b.entries().any { it.password == "hunter2" } },
        "guest: initial sync gives the phone the Mac's list")
    check(b.link!!.linked && b.link!!.peerName == hub.name, "guest: phone shows Linked to ${b.link!!.peerName}")
    check(eventually { b.link!!.syncedAtMs > 0 }, "guest: phone records a sync time")

    // Mac edits -> changed -> phone sees it.
    val bank2 = bank.copy(password = "hunter3", updatedAt = bank.updatedAt + 10u)
    hubLink.save(bank2)
    check(eventually { b.entries().any { it.id == bank.id && it.password == "hunter3" } }, "link: an edit on the Mac appears on the phone (changed -> summary -> delta)")
    // Phone adds -> changed -> Mac sees it.
    val mail = b.vault!!.add("mail.example", "alice", "m41l", "")
    check(eventually { hub.entries().any { it.id == mail.id } }, "link: an add on the phone appears on the Mac")
    check(eventually { same(b.entries(), hub.entries()) }, "link: Mac and phone lists identical")
    // Ping keeps an idle link (fast config: ping 300 ms, lost after 1.2 s).
    Thread.sleep(2_000)
    check(b.link!!.linked, "link: idle for 2 s with pings (lost-after 1.2 s) stays linked")
    // Mac locks -> bye.
    hubLink.bye()
    check(eventually { !b.link!!.linked } && b.link!!.endReason == "bye received", "bye from the Mac: phone shows Not linked (${b.link!!.endReason})")
    check(!b.vault!!.isLocked && b.entries().isNotEmpty(), "bye: phone stays unlocked with its list")
    b.vault!!.add("late.example", "x", "y", "")
    check(b.entries().any { it.host == "late.example" }, "not linked: phone still saves while unlocked")
    b.lock()
    check(b.stored("main")?.names?.get(1) == hub.name, "the Mac's device name is remembered in the vault's blob")

    // ---- wrong challenge from the Mac ----
    b.unlockingWith = null
    val qrBad = hub.offer(SessionPurpose.UNLOCK, hub.others())
    val outBad = b.scan(qrBad)
    val pBad = hub.opened.next()
    pBad.send(mapOf("t" to "unlock_request", "challenge" to B64.encode(hub.identity.publicKey()), "name" to hub.name))
    val err = hub.expect(pBad, "error")
    check(outBad.next() is Outcome.Failed && b.unlockingWith == null && b.finding == hub.name,
        "guest: a challenge that is not this vault's is refused, no partial sent (${err["reason"]})")
    pBad.conn.close()

    // ---- the Mac denies after the guest's partial ----
    val qrDeny = hub.offer(SessionPurpose.UNLOCK, hub.others())
    val outD = b.scan(qrDeny)
    val pD = hub.opened.next()
    pD.send(mapOf("t" to "unlock_request", "challenge" to B64.encode(challenge), "name" to hub.name))
    hub.expect(pD, "partial")
    pD.send(mapOf("t" to "denied"))
    check(outD.next() == Outcome.Denied, "guest: a host that answers denied ends the unlock as Denied")
    pD.conn.close()

    // ---- unknown device QR, and codes that are not Vulti's ----
    val stranger = SessionInitiator(SessionPurpose.UNLOCK, SoftwareIdentity())
    check(b.scan(qrWithVault(stranger.qr(), "main")).next() == Outcome.Failed("unknown device"), "guest: QR from a device outside the roster is refused")
    check(throws<ProtocolException> { readScan("https://example.com") }, "scan: a code that is not Vulti's is refused before any approval")
    val named = readScan(qrWithVault(stranger.qr(), "  Family  Vault "))
    check(named.vaultName == "family vault" && named.purpose == SessionPurpose.UNLOCK && named.qr == stranger.qr(),
        "scan: the QR gives the offer, its purpose and the normalised vault name")

    // ---- quick tier while locked (phone A) ----
    a.biometrics()
    a.quick.saveLocked("https://shop.example/login", "bob", "sh0p")
    a.biometrics()
    val usesBefore = a.key.uses
    check(a.quick.lookup("www.shop.example").map { it.password } == listOf("sh0p"), "locked Add: Get finds it on this phone straight away")
    check(a.key.uses - usesBefore == 1, "Get costs exactly one key operation")
    check(throws<NotApprovedException> { a.quick.lookup("shop.example") }, "Get needs a fresh approval every time")
    // Locked Edit: a new password for the same login keeps its one-time code.
    val code = parseOtpauth("otpauth://totp/Shop:bob?secret=JBSWY3DPEHPK3PXP&issuer=Shop")
    a.biometrics()
    a.quick.saveLocked("shop.example", "bob", "sh0p2", code)
    a.biometrics()
    val edited = a.quick.find("shop")
    check(edited.size == 1 && edited[0].password == "sh0p2" && edited[0].totp == null,
        "locked Edit: Get shows the new password at once; a code saved while locked waits for the next unlock (its pieces)")
    a.biometrics()
    check(a.quick.lookup("nothing.example").isEmpty(), "Get for an unknown site: None found")
    a.biometrics()
    // A locked Edit of the Mac's entry: new username, password and notes; becomes a pending save.
    a.quick.saveLocked("bank.com", "alice.b", "locked-pw", notes = "pin 4321", editOf = "alice")
    a.biometrics()
    val bankNow = a.quick.find("bank.com")
    check(bankNow.size == 1 && bankNow[0].username == "alice.b" && bankNow[0].notes == "pin 4321",
        "locked Edit: Get shows the new username and notes at once, in place of the old login")
    check(a.store.inboxCount == 3 && VaultLog.fromBytes(a.stored("main")!!.log).count() == 0uL,
        "all three locked saves are in the inbox; the vault's blob is untouched while locked")

    // ---- passkeys while locked (phone A) ----
    a.quick.locked() // the stored() check above left an approval unused
    check(a.vaults.passkeys().isEmpty(), "no passkeys listed with the system yet")
    check(throws<NotApprovedException> { a.quick.createPasskey("login.shop.example", "bob", byteArrayOf(1, 2, 3), emptyList()) },
        "saving a passkey needs an approval")
    a.biometrics()
    val pkUses = a.key.uses
    val pk = a.quick.createPasskey("Login.Shop.example", "bob", byteArrayOf(1, 2, 3), emptyList())
    check(a.key.uses - pkUses == 1 && pk.rpId == "login.shop.example" && pk.privateKey.size == 32,
        "a new passkey: one approval, one key operation, its rpId lowercased")
    val listed = a.vaults.passkeys()
    check(listed.size == 1 && listed[0].credentialId.contentEquals(pk.credentialId) && listed[0].userName == "bob" &&
        listed[0].userHandle.contentEquals(byteArrayOf(1, 2, 3)) && a.store.passkeys!!.toString(Charsets.UTF_8).let { s ->
            !s.contains(B64.encode(pk.privateKey)) && !s.contains(hex(pk.privateKey)) },
        "it is listed with the system at once, without its key")
    check(a.store.inboxCount == 4, "the passkey waits in the inbox like any locked save")

    // ---- unsynced changes (phone A): the count, the sealed notes, the list ----
    check(a.vaults.unsyncedCount() == 4 && unsyncedLabel(4) == "4 unsynced changes" && unsyncedLabel(1) == "1 unsynced change",
        "unsynced: every locked save counts, with no approval (${unsyncedLabel(a.vaults.unsyncedCount())})")
    val noteBytes = a.store.inboxNotes().values.toList()
    check(noteBytes.size == 4 && noteBytes.map { it.size }.toSet().size == 1 &&
        listOf("shop.example", "bank.com", "bob", "alice", "sh0p", "passkey", "edit").none { plain ->
            noteBytes.any { String(it, Charsets.ISO_8859_1).contains(plain) } },
        "unsynced: each save has a note of one length that shows no site, username or password")
    check(throws<NotApprovedException> { a.quick.unsynced() }, "unsynced: the list needs an approval")
    a.biometrics()
    val listUses = a.key.uses
    val unsynced = a.quick.unsynced()
    val unsyncedRows = unsynced.changes.map { "${it.site} ${it.username} ${it.what}" }
    check(a.key.uses - listUses == 4 && unsynced.more == 0 && unsynced.changes.none { it.shared } &&
        unsyncedRows == listOf("login.shop.example bob Passkey added", "bank.com alice.b Edited", "shop.example bob Added", "shop.example bob Added"),
        "unsynced: one approval opens each note: newest first, the site, the username and what it was ($unsyncedRows)")
    check(unsynced.changes.all { kotlin.math.abs(it.atMs - System.currentTimeMillis()) < 60_000 }, "unsynced: and when")
    // A save from a version without notes, and one for another vault.
    a.vaults.addToInbox(a.vaults.mainVault()!!, Vault.fromBytes(a.vaults.mainVault()!!).sealEntry(login("old.example", "o", "old-pw")))
    a.store.addInbox(ByteArray(8) { 7 } + ByteArray(80))
    a.biometrics()
    val withOld = a.quick.unsynced()
    check(a.vaults.unsyncedCount() == 5 && withOld.changes.size == 5 && withOld.changes[0].site == null && withOld.changes[0].what == "Saved change",
        "unsynced: a save without a note counts and is listed without a site; another vault's item is not counted")
    val capped = a.vaults.unsynced(limit = 2) { null }
    check(capped.changes.size == 2 && capped.more == 3, "unsynced: past the cap the rest are only counted")
    val stranger2 = WindowKey(2_000).also { it.authenticate() }
    check(a.vaults.unsynced { openUnsyncedNote(stranger2, stranger2.publicKey, it) }.changes.all { it.site == null },
        "unsynced: another device's key opens no note")
    // Both go again: the checks after this count what the locked saves above became.
    a.store.inbox().keys.filter { it !in a.store.inboxNotes() }.forEach { a.store.removeInbox(it) }
    check(a.store.inboxCount == 4 && a.store.noteCount == 4, "unsynced: the four saves and their notes are as they were")
    a.biometrics()
    check(throws<PasskeyExistsException> { a.quick.createPasskey("login.shop.example", "bob", byteArrayOf(1, 2, 3), listOf(pk.credentialId)) } &&
        a.store.inboxCount == 4 && a.vaults.passkeys().size == 1,
        "a site that excludes a passkey this device has: refused, nothing saved")
    check(throws<NotApprovedException> { a.quick.passkeys("login.shop.example", emptyList()) }, "sign-in needs its own approval")
    a.biometrics()
    val signIn = a.quick.passkeys("login.shop.example", emptyList())
    check(signIn.size == 1 && signIn[0].privateKey.contentEquals(pk.privateKey), "sign-in finds it with one approval")
    a.biometrics()
    check(a.quick.passkeys("shop.example", emptyList()).isEmpty(), "only for exactly its rpId, not the parent domain")
    a.biometrics()
    check(a.quick.passkeys("login.shop.example", listOf(byteArrayOf(9))).isEmpty(), "not when the site allows other ids only")
    a.biometrics()
    check(a.quick.lookup("login.shop.example").map { it.password } == listOf("sh0p2"),
        "fill on the same site gets the password only, never the passkey as an empty login")
    val assertion = passkeyAssert(signIn[0], ByteArray(32))
    check(assertion.userHandle.contentEquals(byteArrayOf(1, 2, 3)) && assertion.signature.isNotEmpty(), "the found passkey signs")

    webAuthnTest(pk, signIn[0])

    // ---- engine as host (A) with engine as guest (B) ----
    val (hA, gB) = hostAndJoin(a, b) // a phone host asks for biometrics before showing the QR
    check(splitQr(a.qr!!).vaultName == "main", "phone host: the QR it shows carries the vault name")
    check(hA is Outcome.Unlocked && gB is Outcome.Unlocked, "phone host + phone guest: both unlocked ($hA / $gB)")
    a.adopt(hA); b.adopt(gB)
    check(a.link!!.peerName == "Pixel B" && b.link!!.peerName == "Pixel A", "both show Linked to the other's name")
    check(eventually { same(a.entries(), b.entries()) && a.entries().any { it.host == "late.example" } && a.entries().any { it.host == "shop.example" } },
        "both end with identical entries (A got B's, the locked shop.example save was accepted)")
    check(a.store.inboxCount == 0, "unlock moved the locked saves from the inbox into the main vault's log")
    check(a.vaults.unsyncedCount() == 0 && a.store.noteCount == 0, "unsynced: their notes went with them; the count is zero")
    check(eventually { a.vault!!.contents.pending.size == 1 }, "the locked bank.com change is a pending save on the host")
    val pending = a.vault!!.contents.pending.firstOrNull()
    check(pending?.host == "bank.com" && pending.username == "alice.b" && pending.editOf == "alice" && pending.notes == "pin 4321",
        "pending save shows site, the new username, the old one and the notes")
    check(eventually { !a.quick.isDirty } && a.quick.rebuilds >= 1, "host rebuilt its quick store under the approval it gave for Unlock")
    check(a.entries().count { it.passkey != null } == 1 && a.entries().first { it.passkey != null }.let { it.password.isEmpty() && it.host == "login.shop.example" },
        "unlock added the locked passkey as its own entry, with no password")
    check(a.vaults.passkeys().map { it.credentialId.toList() } == listOf(pk.credentialId.toList()),
        "the rebuild lists the vault's passkeys with the system")
    if (pending != null) a.vault!!.resolve(pending, SaveResolution.Update(updateTarget(pending.matches)!!))
    check(eventually { b.entries().any { it.id == bank.id && it.password == "locked-pw" && it.username == "alice.b" && it.notes == "pin 4321" && it.editOf == null } } &&
        a.vault!!.contents.pending.isEmpty(),
        "Update on the host changes username, password and notes, and reaches the guest")
    val gift = b.vault!!.add("gift.example", "carol", "g1ft", "notes")
    check(eventually { a.entries().any { it.id == gift.id && it.notes == "notes" } }, "an add on the guest appears on the host")
    a.vault!!.edit(a.vault!!.entry(gift.id)!!, "gift.example", "carol", "g1ft-2", "notes", true)
    check(eventually { b.entry(gift.id)?.password == "g1ft-2" }, "an edit on the host appears on the guest")
    // Password history travels with the login.
    check(b.entry(gift.id)?.passwordHistory?.map { it.password } == listOf("g1ft") &&
        b.entry(gift.id)!!.passwordHistory[0].replacedAt >= gift.updatedAt,
        "history: the guest has the replaced password, dated, under Password history")
    b.vault!!.edit(b.entry(gift.id)!!, "gift.example", "carol", "g1ft-2", "notes changed", true)
    check(eventually { a.entry(gift.id)?.notes == "notes changed" } && a.entry(gift.id)!!.passwordHistory.size == 1,
        "history: an edit that keeps the password adds nothing")
    b.vault!!.edit(b.entry(gift.id)!!, "gift.example", "carol", "g1ft-3", "notes", true)
    check(eventually { a.entry(gift.id)?.passwordHistory?.map { it.password } == listOf("g1ft-2", "g1ft") },
        "history: a change on the guest reaches the host with both earlier passwords, newest first")
    check(sharedLogins(SharedState(true, emptyList(), emptyList(), 0u, 0u), a.entries()).let { s ->
            s.any { it.id == gift.id } && s.all { it.passwordHistory.isEmpty() } },
        "history: what members get carries no earlier password")
    b.vault!!.delete(b.vault!!.entry(gift.id)!!)
    check(eventually { a.vault!!.entry(gift.id) == null }, "a delete on the guest disappears on the host")
    check(eventually { same(a.entries(), b.entries()) }, "lists identical after edits on both sides")
    // Each device records its last sync in the vault; the others see it, never as an entry.
    val t0 = nowSeconds()
    check(a.vault!!.noteSynced(1, "Pixel A", t0) && !a.vault!!.noteSynced(1, "Pixel A", t0 + 60),
        "a device's sync record is written, then not again within 5 minutes")
    check(eventually { b.vault!!.contents.devices.any { it.id.toInt() == 1 && it.name == "Pixel A" && it.syncedAt >= t0.toULong() } } &&
        b.entries().none { it.id.startsWith("vulti-device") } && a.entries().none { it.id.startsWith("vulti-device") },
        "the other device sees when it last synced; the record is never a login")
    check(a.entries().first { it.id == bank.id }.createdAt == bank.createdAt, "edits keep createdAt")
    // The guest's quick store follows its list (B approved just before; A's window may be over).
    b.rebuildQuick()
    b.biometrics()
    check(b.quick.lookup("bank.com").map { it.password } == listOf("locked-pw"), "guest's rebuilt quick store has the updated password")
    b.biometrics()
    check(b.quick.lookup("gift.example").isEmpty(), "deleted entry is gone from the rebuilt quick store")
    // Quick store goes stale when the approval window has passed.
    Thread.sleep(2_100)
    b.vault!!.add("after.example", "d", "e", "")
    check(b.quick.isDirty, "after the approval window a change leaves the quick store dirty (rebuilt at next approval/unlock)")
    b.biometrics()
    check(b.quick.rebuildIfApproved() && !b.quick.isDirty, "the next approval rebuilds it")
    // Changing only a login's notes also rebuilds it, so a locked Edit starts from the notes it has.
    b.biometrics()
    b.vault!!.edit(b.entries().first { it.host == "after.example" }, "after.example", "d", "e", "gate 12", true, null)
    check(eventually { b.entries().any { it.host == "after.example" && it.notes == "gate 12" } && !b.quick.isDirty },
        "a notes-only change is rebuilt into the quick store")
    b.biometrics()
    check(b.quick.lookup("after.example").map { it.notes } == listOf("gate 12"), "Get shows the changed notes, for a locked Edit to start from")
    // Guest locks -> bye -> host not linked, still unlocked.
    b.lock()
    check(eventually { !a.link!!.linked } && a.link!!.endReason == "bye received", "guest locks: host shows Not linked (${a.link!!.endReason})")
    check(!a.vault!!.isLocked && a.entries().isNotEmpty(), "host stays unlocked")
    check(eventually { net.advertised.isEmpty() }, "host stopped advertising when the link ended")
    a.lock()

    check(lateHostTest(a, b, net), "a host that could not be reached at first is tried again")

    // ---- dropped connection (Wi-Fi goes away) ----
    val proxied = dropTest(a, b, net, freeze = false)
    check(proxied, "dropped connection: both sides show Not linked, both stay unlocked")
    // ---- silent connection (no frames at all) ----
    check(dropTest(b, a, net, freeze = true), "silent connection: both sides time out to Not linked, both stay unlocked")

    // ---- host denied by a guest (the Mac's app never scans; a v3 guest written from the doc) ----
    a.qrs.clear()
    val hDq = a.host("main")
    val denyQr = splitQr(a.qrs.next()).qr
    run {
        val c = FrameConnection.connect(net.advertised.getValue("Pixel A"))
        val responder = SessionResponder(denyQr, hub.identity, listOf(hub.roster.getValue(2)))
        c.send(mapOf("t" to "hello", "sid" to hex(readOffer(denyQr).sessionId), "response" to B64.encode(responder.response())))
        val session = responder.complete(c.receive().bytes("finish"))
        val request = Json.parseObject(String(session.open(c.receive().bytes("c"))))
        check(request.type == "unlock_request" && request["name"] == "Pixel A", "phone host: sends unlock_request with its name")
        c.send(mapOf("t" to "s", "c" to B64.encode(session.seal(Json.write(mapOf("t" to "denied")).toByteArray()))))
        val hD = hDq.next()
        check(hD == Outcome.Denied, "phone host: a guest's denied is still accepted ($hD)")
        c.close()
    }
    check(eventually { net.advertised.isEmpty() }, "host stopped advertising after a denied unlock")

    // ---- unknown device connects to a phone host ----
    a.qrs.clear()
    val hU = a.host("main")
    val hostQr = splitQr(a.qrs.next()).qr
    val strangerReply = run {
        val addr = net.advertised.getValue("Pixel A")
        val c = FrameConnection.connect(addr)
        val responder = SessionResponder(hostQr, SoftwareIdentity(), null)
        c.send(mapOf("t" to "hello", "sid" to hex(readOffer(hostQr).sessionId), "response" to B64.encode(responder.response())))
        c.receive().also { c.close() }
    }
    check(strangerReply.type == "error" && hU.next() == Outcome.Failed("unknown device"),
        "phone host: a device outside the roster gets error and the host reports unknown device")

    // ---- wrong session id at a phone host; host cancel ----
    a.qrs.clear()
    val hC = a.host("main")
    a.qrs.next()
    val wrong = FrameConnection.connect(net.advertised.getValue("Pixel A"))
    wrong.send(mapOf("t" to "hello", "sid" to "00", "response" to ""))
    check(wrong.receive().type == "error", "phone host answers error for a session id it does not own")
    wrong.close()
    a.engine.cancel()
    check(hC.next() == Outcome.Cancelled && eventually { net.advertised.isEmpty() }, "host cancel: stops listening and advertising")

    // ---- device A unlocks as guest of the Mac too ----
    val hubLink2 = unlockWithHub(hub, a)
    check(eventually { same(a.entries(), hub.entries()) }, "the Mac catches up with everything the phones did (third device syncs at its next unlock)")
    a.link!!.bye()
    check(eventually { hubLink2.ended == "bye" }, "phone lock sends bye to the Mac")
    a.lock()

    filesTest(hub, a, b)
    itemsTest(hub, a, b)
    decoyTest(net, hub, a, b, bank.id)
    activityTest(a, b)
    renameTest(net)
    addDeviceTest(net)
    vaultsTest(net, a, b)
    shareTest(net)
    lockedDropTest(net)
    lockedItemTest(net)
    autoSyncTest(net)
    lockedInboxTest(net)
    recordsTest(net)
    relayTest(net)
    linkAgainTest(net)
    backupTest(net)
    emergencyTest(net)
    prevShareTest(net)
    signingRootTest(LocalNet())
    pictureSentTest(net)
    twoDeviceTest(net)
    setupFailTest(LocalNet())
    oneDeviceTest(net)
    pqIdentityTest(net)
    historyTest(net)
    retiredDecoyTest(net)
    quickRaceTest(net)
}

/** What a browser sends through Credential Manager and what it gets back (WebAuthn.kt), for the passkey [pk] that sign-in [found]. */
fun webAuthnTest(pk: Passkey, found: Passkey) {
    check(WebAuthn.rpMatchesOrigin("shop.example", "https://login.shop.example") &&
        WebAuthn.rpMatchesOrigin("login.shop.example", "https://login.shop.example:443") &&
        !WebAuthn.rpMatchesOrigin("login.shop.example", "https://shop.example") &&
        !WebAuthn.rpMatchesOrigin("shop.example", "https://evilshop.example") &&
        !WebAuthn.rpMatchesOrigin("shop.example", "http://shop.example") &&
        !WebAuthn.rpMatchesOrigin("co.uk", "https://bank.co.uk") &&
        !WebAuthn.rpMatchesOrigin("other.example", "https://shop.example"),
        "a site's passkey only for its own https origin or a subdomain, never a public suffix")
    // A domain that gives each customer a name of their own (the core's SHARED_HOSTING) is a site to a browser like any other.
    check(WebAuthn.rpMatchesOrigin("okta.com", "https://acme.okta.com") &&
        WebAuthn.rpMatchesOrigin("okta.com", "https://okta.com") &&
        WebAuthn.rpMatchesOrigin("acme.okta.com", "https://acme.okta.com") &&
        WebAuthn.rpMatchesOrigin("acme.okta.com", "https://login.acme.okta.com") &&
        !WebAuthn.rpMatchesOrigin("acme.okta.com", "https://evil.okta.com") &&
        !WebAuthn.rpMatchesOrigin("acme.okta.com", "https://okta.com") &&
        !WebAuthn.rpMatchesOrigin("okta.com", "https://evilokta.com") &&
        !WebAuthn.rpMatchesOrigin("com", "https://acme.okta.com"),
        "a passkey for okta.com is used on acme.okta.com, as browsers allow; one for acme.okta.com on no other customer's")
    // A bucket's address has its own public suffix (s3.amazonaws.com) under a site.
    check(!WebAuthn.rpMatchesOrigin("amazonaws.com", "https://bucket.s3.amazonaws.com") &&
        !WebAuthn.rpMatchesOrigin("s3.amazonaws.com", "https://bucket.s3.amazonaws.com") &&
        WebAuthn.rpMatchesOrigin("bucket.s3.amazonaws.com", "https://bucket.s3.amazonaws.com") &&
        !WebAuthn.rpMatchesOrigin("github.io", "https://acme.github.io") &&
        !WebAuthn.rpMatchesOrigin("0.0.1", "https://10.0.0.1") &&
        !WebAuthn.rpMatchesOrigin("shop.example ", "https://shop.example") &&
        !WebAuthn.rpMatchesOrigin("shop.example .", "https://shop.example"),
        "a passkey's site: never a public suffix below another site, part of an address or a name with a space")
    val createJson = """{"rp":{"id":"Shop.Example","name":"Shop"},"user":{"id":"${WebAuthn.b64url(byteArrayOf(7, 8))}","name":"bob@shop","displayName":"Bob"},
        "challenge":"${WebAuthn.b64url(byteArrayOf(1, 2, 3, 4))}","pubKeyCredParams":[{"type":"public-key","alg":-8},{"type":"public-key","alg":-7}],
        "excludeCredentials":[{"type":"public-key","id":"${WebAuthn.b64url(pk.credentialId)}"}]}"""
    val cr = WebAuthn.parseCreate(createJson, "https://shop.example")
    check(cr.rpId == "shop.example" && cr.userHandle.contentEquals(byteArrayOf(7, 8)) && cr.userName == "bob@shop" && cr.es256 &&
        cr.challenge.contentEquals(byteArrayOf(1, 2, 3, 4)) && cr.excluded.single().contentEquals(pk.credentialId),
        "create(): rpId, user, challenge, ES256 and the excluded ids are read")
    check(!WebAuthn.parseCreate(createJson.replace("\"alg\":-7", "\"alg\":-257"), "https://shop.example").es256 &&
        WebAuthn.parseCreate(createJson.replace("\"rp\":{\"id\":\"Shop.Example\",", "\"rp\":{"), "https://www.shop.example").rpId == "www.shop.example",
        "create(): a site without ES256 is refused; no rp id means the origin's host")
    val getJson = """{"rpId":"login.shop.example","challenge":"${WebAuthn.b64url(byteArrayOf(5))}","allowCredentials":[{"type":"public-key","id":"${WebAuthn.b64url(pk.credentialId)}"}]}"""
    val gr = WebAuthn.parseGet(getJson, "https://login.shop.example")
    check(gr.rpId == "login.shop.example" && gr.allow.single().contentEquals(pk.credentialId) && WebAuthn.rpIdOf(getJson) == "login.shop.example" &&
        WebAuthn.allowOf(getJson).size == 1 && WebAuthn.rpIdOf("not json") == null, "get(): rpId, challenge and allowed ids are read")
    val (cdj, hash) = WebAuthn.clientData("webauthn.get", gr.challenge, "https://login.shop.example", null)
    val cd = Json.parseObject(cdj.toString(Charsets.UTF_8))
    check(cd["type"] == "webauthn.get" && cd["origin"] == "https://login.shop.example" && cd["challenge"] == WebAuthn.b64url(byteArrayOf(5)) &&
        hash.contentEquals(java.security.MessageDigest.getInstance("SHA-256").digest(cdj)) &&
        WebAuthn.clientData("webauthn.get", gr.challenge, "https://x.example", ByteArray(32) { 3 }).second.contentEquals(ByteArray(32) { 3 }),
        "clientDataJSON for the origin; the browser's own hash is signed when it sends one")
    val aj = Json.parseObject(WebAuthn.assertionJson(passkeyAssert(found, hash), cdj))
    val ar = aj["response"] as Map<*, *>
    check(aj["id"] == WebAuthn.b64url(pk.credentialId) && aj["type"] == "public-key" &&
        WebAuthn.unb64url(ar["userHandle"] as String).contentEquals(byteArrayOf(1, 2, 3)) &&
        WebAuthn.unb64url(ar["authenticatorData"] as String).size == 37,
        "get() answer: the credential id, user handle and authenticator data, base64url")
    val rj = Json.parseObject(WebAuthn.registrationJson(passkeyRegister(found, hash), cdj))
    val rr = rj["response"] as Map<*, *>
    check((rr["publicKeyAlgorithm"] as Number).toInt() == -7 && WebAuthn.unb64url(rr["publicKey"] as String).size == 91 &&
        (rr["attestationObject"] as String).isNotEmpty() && !(rr["publicKey"] as String).contains('='),
        "create() answer: an ES256 public key (SPKI) and the attestation object")
}

/** Unlock [host]/[guest] where nobody answers at the host's address for the first [ms]: the guest tries it again. */
fun lateHostTest(host: Device, guest: Device, net: LocalNet, ms: Long = 1_000): Boolean {
    host.qrs.clear()
    val h = host.host("main")
    val qr = host.qrs.next()
    val port = java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { it.localPort }
    net.rewrite[host.name] = java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), port)
    val g = guest.scan(qr)
    Thread.sleep(ms)
    val proxy = Proxy(net.advertised.getValue(host.name), port)
    val got = g.next()
    val ok = guest.adopt(got)
    // A guest that gave up leaves the host showing its code.
    if (!ok) println("      late host: the guest ended with $got") else if (!host.adopt(h.next())) return false
    net.rewrite.remove(host.name)
    if (ok) { host.lock(); guest.lock() }
    proxy.close()
    return ok
}

/** Unlock [host]/[guest] through a proxy, then break the connection. */
fun dropTest(host: Device, guest: Device, net: LocalNet, freeze: Boolean): Boolean {
    host.qrs.clear()
    val h = host.host("main")
    val qr = host.qrs.next()
    val proxy = Proxy(net.advertised.getValue(host.name))
    net.rewrite[host.name] = proxy.address
    val g = guest.scan(qr)
    val ok = host.adopt(h.next()) && guest.adopt(g.next())
    net.rewrite.remove(host.name)
    if (!ok) return false
    val synced = eventually { same(host.entries(), guest.entries()) }
    if (freeze) proxy.frozen = true else proxy.drop()
    // Each side ends its link once it has heard nothing for deadMs, counted from
    // its own last frame, so allow a margin past that, not deadMs itself.
    val down = eventually(host.config.deadMs + 3_000) { !host.link!!.linked && !guest.link!!.linked }
    println("      ${if (freeze) "silent" else "dropped"}: host ${host.link!!.endReason}, guest ${guest.link!!.endReason}")
    val stillOpen = !host.vault!!.isLocked && !guest.vault!!.isLocked
    proxy.close()
    host.lock(); guest.lock()
    return synced && down && stillOpen && eventually { net.advertised.isEmpty() }
}
