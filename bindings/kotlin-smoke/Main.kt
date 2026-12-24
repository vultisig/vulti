// End-to-end check of the Kotlin bindings on the desktop JVM. The key classes
// use the same java.security APIs Android does; production swaps the
// in-memory keys for AndroidKeyStore keys.
import uniffi.vulti_ffi.*
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.KeyAgreement
import kotlin.system.exitProcess

val p256: ECParameterSpec = AlgorithmParameters.getInstance("EC")
    .apply { init(ECGenParameterSpec("secp256r1")) }
    .getParameterSpec(ECParameterSpec::class.java)

fun newKeyPair() = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

fun fixed32(n: BigInteger): ByteArray {
    val raw = n.toByteArray()
    return ByteArray(32).also { out ->
        val take = minOf(raw.size, 32)
        raw.copyInto(out, 32 - take, raw.size - take, raw.size)
    }
}

fun toX963(key: ECPublicKey) = byteArrayOf(4) + fixed32(key.w.affineX) + fixed32(key.w.affineY)

fun fromX963(bytes: ByteArray): java.security.PublicKey {
    require(bytes.size == 65 && bytes[0] == 4.toByte())
    val point = ECPoint(BigInteger(1, bytes.copyOfRange(1, 33)), BigInteger(1, bytes.copyOfRange(33, 65)))
    return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, p256))
}

class SoftwareKey : DeviceKeyProvider {
    private val pair = newKeyPair()
    val public: ByteArray get() = toX963(pair.public as ECPublicKey)
    var uses = 0
    override fun ecdh(peerPublicKey: ByteArray): ByteArray {
        uses++
        return KeyAgreement.getInstance("ECDH").run {
            init(pair.private)
            doPhase(fromX963(peerPublicKey), true)
            generateSecret()
        }
    }
}

class CancelledKey : DeviceKeyProvider {
    override fun ecdh(peerPublicKey: ByteArray): ByteArray = throw VultiException.DeviceKey("user cancelled")
}

class SoftwareIdentity : IdentityKeyProvider {
    private val pair = newKeyPair()
    override fun publicKey() = toX963(pair.public as ECPublicKey)
    override fun sign(message: ByteArray): ByteArray =
        Signature.getInstance("SHA256withECDSA").run { initSign(pair.private); update(message); sign() }
    // The ML-DSA half: a seed the app keeps wrapped beside the hardware key.
    private val seed = newPqIdentitySeed()
    override fun pqSeed(): ByteArray = seed
}

fun check(ok: Boolean, what: String) {
    println((if (ok) "ok    " else "FAIL  ") + what)
    if (!ok) exitProcess(1)
}

inline fun <reified T : Throwable> throws(block: () -> Unit): Boolean =
    try { block(); false } catch (e: Throwable) { e is T }

fun main() {
    val ids = listOf<UByte>(1u, 2u, 3u)

    // --- setup ---
    val context = "pairing-session-42".toByteArray()
    val sessions = ids.map { SetupSession(it, context) }
    val dealings = sessions.map { it.dealing() }
    val shares = ids.map { me ->
        val mine = ids.zip(sessions).associate { (dealer, s) -> dealer to s.shareFor(me) }
        sessions[me.toInt() - 1].finalize(dealings, mine)
    }
    check(shares[0].vaultPublicKey().contentEquals(shares[2].vaultPublicKey()), "three devices agree on the vault key")

    // --- full tier ---
    val vault = Vault.fromBytes(Vault.create(shares[0]).toBytes())
    val entry = Entry("e1", "bank.com", "alice", "hunter2", "pin 1234", true, 1_800_000_000uL, 1_800_000_000uL, false)
    val sealed = vault.sealEntry(entry)
    val challenge = vault.unlockChallenge()
    fun unlock(a: KeyShare, b: KeyShare) =
        vault.unlock(a.publicShares(), listOf(a.partialUnlock(challenge), b.partialUnlock(challenge)))
    check(unlock(shares[0], shares[1]).openEntry(sealed) == entry, "two devices unlock and read the entry")
    check(throws<VultiException.NotEnoughDevices> {
        vault.unlock(shares[0].publicShares(), listOf(shares[0].partialUnlock(challenge)))
    }, "one device alone is refused")

    // --- reshare after losing device 3 ---
    val participants = byteArrayOf(1, 2)
    val oldPublic = shares[0].publicShares()
    val re = listOf(shares[0], shares[1]).map { ReshareSession(it, participants) }
    val reDealings = re.map { it.dealing() }
    val fresh = ids.map { me ->
        reshareFinalize(me, oldPublic, participants, reDealings,
            mapOf<UByte, ByteArray>(1u.toUByte() to re[0].shareFor(me), 2u.toUByte() to re[1].shareFor(me)))
    }
    check(fresh[2].vaultPublicKey().contentEquals(shares[0].vaultPublicKey()) && fresh[2].epoch() == 1u,
        "reshare keeps the vault key and advances the epoch")
    check(unlock(fresh[0], fresh[2]).openEntry(sealed) == entry, "new device unlocks the old entry")
    check(throws<VultiException.StaleShare> { unlock(fresh[0], shares[2]) }, "lost device's share is rejected as stale")

    // --- emergency key: all three deal to 1, 2, 3 and 4; the QR plus any one device opens ---
    val all = byteArrayOf(1, 2, 3)
    val emPublic = fresh[0].publicShares()
    val em = fresh.map { ReshareSession(it, all) }
    val emDealings = em.map { it.dealing() }
    val emShares = (ids + emergencyDeviceId()).map { me ->
        emergencyFinalize(me, emPublic, all, emDealings, ids.zip(em).associate { (d, s) -> d to s.shareFor(me) })
    }
    val emQr = sealEmergencyKey(emShares[3], "lantern 42 river", "main")
    check(isEmergencyKey(emQr) && emQr.length == 332, "the emergency key is a ${emQr.length}-character QR")
    val opened4 = EmergencyKey.open(emQr, "lantern 42 river")
    check(unlock(emShares[1], opened4.shareFor(emShares[1])).openEntry(sealed) == entry, "the emergency key and one device unlock")
    check(throws<VultiException.Other> { EmergencyKey.open(emQr, "lantern 42 rivers") }, "a wrong passphrase is refused")
    check(throws<VultiException.StaleShare> { opened4.shareFor(fresh[0]) }, "the key does not belong to the shares from before the export")
    check(HiddenPicture().seal(emShares[3]).size == emergencyDecoySealed().size,
        "the picture key seals the share; the decoy's is as long")
    check(throws<VultiException.Other> { EmergencyKey.fromPicture(ByteArray(300 * 300 * 4) { 128.toByte() }, 300u, 300u) }, "an image with no key in it is refused")

    // --- quick tier through a JCA key ---
    val key = SoftwareKey()
    val store = QuickStore()
    store.upsert(key, "login.bank.com", Credential("alice", "hunter2"))
    check(store.get(key, "www.bank.com") == listOf(Credential("alice", "hunter2")), "quick lookup works through a Java ECDH key")
    check(store.get(key, "other.org").isEmpty() && key.uses == 4, "unknown site returns nothing; a save costs two key uses, a lookup one")
    check(store.get(SoftwareKey(), "bank.com").isEmpty(), "another device's key finds nothing")
    check(throws<VultiException.DeviceKey> { store.get(CancelledKey(), "bank.com") }, "cancelled biometric surfaces as DeviceKey")

    // --- pairing and sessions through JCA signing keys ---
    val macId = SoftwareIdentity(); val phoneId = SoftwareIdentity(); val stranger = SoftwareIdentity()
    val init = SessionInitiator(SessionPurpose.UNLOCK, macId)
    val info = readOffer(init.qr())
    check(info.purpose == SessionPurpose.UNLOCK && info.identity.contentEquals(macId.publicKey()), "phone reads the QR")
    val resp = SessionResponder(init.qr(), phoneId, listOf(ownIdentity(macId)))
    val done = init.finish(resp.response(), listOf(ownIdentity(phoneId)))
    val phoneSide = resp.complete(done.finishMessage)
    check(done.session.confirmationCode() == phoneSide.confirmationCode(), "both sides derive the same code (Java ECDSA signatures verify)")
    val partial = done.session.open(phoneSide.seal(fresh[1].partialUnlock(challenge)))
    val unlocked = vault.unlock(fresh[0].publicShares(), listOf(fresh[0].partialUnlock(challenge), partial))
    check(unlocked.openEntry(sealed) == entry, "unlock using a partial sent over the session")
    check(throws<VultiException.UnknownDevice> {
        SessionResponder(SessionInitiator(SessionPurpose.UNLOCK, stranger).qr(), phoneId, listOf(ownIdentity(macId)))
    }, "QR from an unpinned device is refused")

    // --- sync and merge ---
    fun login(id: String, host: String, pw: String, at: ULong, deleted: Boolean = false) =
        Entry(id, host, if (deleted) "" else "alice", pw, "", true, at, at, deleted)
    val macLog = VaultLog(); val phoneLog = VaultLog()
    val now = 1000uL
    macLog.add(unlocked.sealEntry(vault, login("aaa", "bank.com", "old-pw", 10uL)))
    phoneLog.add(vault.sealEntry(login("zzz", "login.bank.com", "new-pw", 30uL)))
    phoneLog.add(vault.sealEntry(login("yyy", "shop.example", "shop-pw", 31uL)))
    phoneLog.add(vault.sealEntry(Entry("aaa", "", "", "", "", true, 99_999uL, 99_999uL, true)))
    macLog.apply(vault, phoneLog.deltaFor(macLog.summary()))
    val held = unlocked.reconcile(vault, macLog, now)
    check(held.accepted == 1u && held.dropped == 1u && held.pending.size == 1 &&
        held.entries.first { it.id == "aaa" }.password == "old-pw",
        "locked saves: new login accepted, change held, delete dropped")
    unlocked.resolve(vault, macLog, held.pending[0].record, SaveResolution.Update("aaa"), now)
    val contents = unlocked.reconcile(vault, macLog, now)
    check(contents.pending.isEmpty() && contents.entries.first { it.id == "aaa" }.let { it.password == "new-pw" && it.host == "bank.com" },
        "confirming a held save updates only the password")
    phoneLog.apply(vault, macLog.deltaFor(phoneLog.summary()))
    macLog.apply(vault, phoneLog.deltaFor(macLog.summary()))
    check(phoneLog.toBytes().contentEquals(macLog.toBytes()), "logs converge")
    val rebuilt = QuickStore.rebuild(key, contents.entries, 2u)
    check(rebuilt.count() == 16uL && rebuilt.get(key, "bank.com")[0].password == "new-pw", "quick store rebuilt from the vault")
    check(normalizeHost("A.B.Bank.co.uk") == "bank.co.uk", "host normalisation matches the core")

    // A file: sealed into a blob, its entry saved by the unlocked session.
    val fileData = "%PDF-1.7 passport".toByteArray()
    val sealedFile = sealFile(fileData)
    val fileRef = FileRef("passport", "passport.pdf", "application/pdf", fileData.size.toULong(), sealedFile.blobId, sealedFile.key)
    val fileEntry = Entry("file1", "", "", "", "", false, now, now, false, fileRef)
    macLog.add(unlocked.sealEntry(vault, fileEntry))
    val withFile = unlocked.reconcile(vault, macLog, now)
    check(withFile.blobs == listOf(sealedFile.blobId) && withFile.goneBlobs.isEmpty(), "reconcile lists the blob of a file entry")
    check(fileBlobId(sealedFile.blob) == sealedFile.blobId && isFileBlobId(sealedFile.blobId) && !isFileBlobId("../x"), "a blob is named by its hash")
    val stored = withFile.entries.first { it.id == "file1" }.file!!
    check(openFile(stored, sealedFile.blob).contentEquals(fileData), "the entry opens its blob")
    check(throws<VultiException> { openFile(stored, sealedFile.blob.copyOf(sealedFile.blob.size - 1)) }, "a changed blob does not open")
    macLog.add(unlocked.sealEntry(vault, fileEntry.copy(deleted = true, updatedAt = now + 1uL)))
    check(unlocked.reconcile(vault, macLog, now).goneBlobs == listOf(sealedFile.blobId), "a deleted file names its blob")
    check(maxFileSize() == 16uL * 1024uL * 1024uL && maxBlobSize() == maxFileSize() + 40uL, "size limits")

    // Sharing: the owner marks a login and seals a package to a member's key.
    val memberKey = SoftwareKey()
    macLog.add(unlocked.sealEntry(vault, Entry("s1", "shop.example", "kim", "pw-shop", "private note", true, now, now + 5uL, false)))
    macLog.add(unlocked.sealEntry(vault, Entry("s2", "bank.example", "kim", "pw-bank", "", true, now, now + 5uL, false)))
    val member = SharedMember("m1", "Kim's phone", "phone", memberKey.public, byteArrayOf(4, 1), 0u, now)
    val sharedState = SharedState(false, listOf("s1", "gone"), listOf(member), now, now + 5uL)
    macLog.add(unlocked.sealEntry(vault, sharedEntry(sharedState)))
    val withShared = unlocked.reconcile(vault, macLog, now)
    val gotState = withShared.shared!!
    check(gotState.ids == sharedState.ids && !gotState.all && gotState.members.single().let {
        it.id == "m1" && it.kind == "phone" && it.key.contentEquals(memberKey.public) && it.identity.contentEquals(byteArrayOf(4, 1)) },
        "the sharing record round-trips through the vault")
    check(withShared.entries.none { it.id == "vulti-shared" }, "the sharing record is never an entry")
    val toSend = sharedLogins(gotState, withShared.entries)
    check(toSend.map { it.id } == listOf("s1"), "only marked logins are shared")
    check(sharedLogins(gotState.copy(all = true), withShared.entries).map { it.id }.containsAll(listOf("s1", "s2")), "share all shares every login")
    val sealedPackage = sealSharePackage(memberKey.public, SharePackage(vault.toBytes(), mapOf(1.toUByte() to byteArrayOf(4, 9)), "Test Mac", "m1", now + 9uL, toSend))
    val usesBefore = memberKey.uses
    val opened = openSharePackage(memberKey, memberKey.public, sealedPackage)
    check(memberKey.uses == usesBefore + 1, "opening a package is one key operation")
    check(opened.from == "Test Mac" && opened.member == "m1" && opened.seq == now + 9uL && opened.vault.contentEquals(vault.toBytes())
        && opened.roster.getValue(1.toUByte()).contentEquals(byteArrayOf(4, 9)), "the package says who shared it and carries the public vault")
    check(opened.logins.single().let { it.host == "shop.example" && it.password == "pw-shop" && it.notes == "private note" && it.quick },
        "the member gets the login with its notes")
    check(throws<VultiException> { openSharePackage(SoftwareKey(), memberKey.public, sealedPackage) }, "another device cannot open it")
    // An unsynced note: what a locked device keeps beside a queued save.
    val unsyncedNote = UnsyncedNote("shop.example", "kim", "add", now)
    val sealedNote = sealUnsyncedNote(memberKey.public, unsyncedNote)
    check(openUnsyncedNote(memberKey, memberKey.public, sealedNote) == unsyncedNote, "an unsynced note opens on its device")
    check(throws<VultiException> { openUnsyncedNote(memberKey, memberKey.public, sealedPackage) } &&
        throws<VultiException> { openSharePackage(memberKey, memberKey.public, sealedNote) },
        "a share package is not a note, and a note is not a share package")
    val memberStore = QuickStore.rebuild(memberKey, opened.logins, 0u)
    check(memberStore.get(memberKey, "shop.example").map { it.password } == listOf("pw-shop") && memberStore.get(memberKey, "bank.example").isEmpty(),
        "the member looks up shared logins only")
    // Sharing anything: a card and a file by their kinds' switches; the member
    // finds both, the card without its CVV and PIN, the file with its key.
    val shBlob = sealFile("deed".toByteArray())
    val shLogin = Entry("s1", "shop.example", "kim", "pw-shop", "private note", true, now, now + 5uL, false)
    val shCard = Entry("c1", "", "", "", "", false, now, now, false,
        item = Item("card", "Visa", mapOf("cardholder" to "Kim", "number" to "4111111111111111", "expiry" to "12/30", "cvv" to "737", "pin" to "9876")))
    val shFile = Entry("f1", "", "", "", "", false, now, now, false,
        file = FileRef("Deed", "deed.pdf", "application/pdf", 4uL, shBlob.blobId, shBlob.key))
    val shEntries = listOf(shLogin, shCard, shFile)
    check(shareKinds().map { it.kind } == listOf("login", "note", "card", "identity", "wifi", "secret", "ssh", "file"), "the kinds that can be shared, in order")
    check(shareableKinds(shEntries) == mapOf("s1" to "login", "c1" to "card", "f1" to "file"), "each entry's share kind")
    check(sharedState.kinds.isEmpty() && sharedState.codes, "a state built the old way shares no kinds")
    val byKind = sharedState.copy(kinds = listOf("card", "file"))
    val shSent = sharedLogins(byKind, shEntries)
    check(shSent.map { it.id } == listOf("c1", "f1", "s1") && shSent[0].item!!.fields.keys.sorted() == listOf("cardholder", "expiry", "number"),
        "a card goes without its CVV and PIN")
    check(sharedBlobs(byKind, shEntries) == listOf(shBlob.blobId) && sharedBlobs(sharedState, shEntries).isEmpty(), "the shared files' blobs")
    check(sharedDigest(byKind, shEntries) != sharedDigest(sharedState, shEntries), "sharing a kind is a change for members")
    val shOpened = openSharePackage(memberKey, memberKey.public,
        sealSharePackage(memberKey.public, SharePackage(vault.toBytes(), emptyMap(), "Test Mac", "m1", now + 10uL, shSent))).logins
    val shStore = QuickStore.rebuild(memberKey, shOpened, 0u)
    check(shStore.findWithFiles(memberKey, "visa").single().let { it.card?.number == "4111111111111111" && it.totp == null && it.id == "c1" },
        "the member's Get finds the shared card")
    val shFoundFile = shStore.findWithFiles(memberKey, "deed").single()
    check(shFoundFile.file == "deed.pdf" && shFoundFile.id == "f1", "the member's Get finds the shared file")
    check(openFile(shFoundFile.fileRef!!, shBlob.blob).contentEquals("deed".toByteArray()), "and opens it with the reference it was given")
    check(QuickStore.rebuild(memberKey, shEntries, 0u).findWithFiles(memberKey, "deed").single().fileRef == null,
        "a vault's own store never holds a file's key")
    val memberSave = Vault.fromBytes(opened.vault).sealEntry(Entry("x", "new.example", "kim", "pw-new", "", true, now, now, false))
    val willBe = unlocked.acceptedIdOf(memberSave)
    macLog.add(memberSave)
    check(unlocked.reconcile(vault, macLog, now).entries.any { it.id == willBe && it.host == "new.example" },
        "a member's save becomes an entry with the id known in advance")
    check(readOffer(SessionInitiator(SessionPurpose.SHARE, SoftwareIdentity()).qr()).purpose == SessionPurpose.SHARE, "a share QR says share")
        // Importing one-time codes from authenticator apps.
    val gaURI = "otpauth-migration://offline?data=CjUKCkhlbGxvId6tvu8SF0dpdEh1YjpvY3RvQGV4YW1wbGUuY29tGgZHaXRIdWIgASgBMAI4AAopChQxMjM0NTY3ODkwMTIzNDU2Nzg5MBIHQmFuazpqbxoAIAIoAjACOAAKLQoOY291bnRlci1zZWNyZXQSCk9sZCBWUE46bWUaB09sZCBWUE4gASgBMAE4BxABGAIgACiSIQ%3D%3D"
    check(isCodeTransfer(gaURI) && !isCodeTransfer("otpauth://totp/x"), "a transfer code is recognised")
    val ga = parseCodeTransfer(gaURI)
    check(ga.codes.size == 2 && ga.batchSize == 2u && ga.batchIndex == 0u && ga.batchId == 4242u &&
          ga.codes[0].issuer == "GitHub" && ga.codes[0].secret == "JBSWY3DPEHPK3PXP" &&
          ga.skipped.size == 1 && ga.skipped[0].reason == CodeSkipReason.COUNTER, "a Google transfer code decodes, HOTP skipped")
    val aegis = ("{\"version\":1,\"header\":{\"slots\":null,\"params\":null},\"db\":{\"version\":3,\"entries\":[" +
        "{\"type\":\"totp\",\"name\":\"octo@example.com\",\"issuer\":\"GitHub\",\"info\":{\"secret\":\"JBSWY3DPEHPK3PXP\",\"algo\":\"SHA1\",\"digits\":6,\"period\":30}}]}}").toByteArray()
    check(parseCodeExport(aegis).codes.first().issuer == "GitHub", "an Aegis export reads")
    check(throws<VultiException> { parseCodeExport("{\"services\":[],\"reference\":\"x\"}".toByteArray()) }, "an encrypted export is refused")
    val placements = planCodeImport(
        listOf(Entry("gh", "github.com", "octo@example.com", "p", "", true, now, now, false)), ga.codes)
    check(placements.first() == CodePlacement.Attach("gh"), "a code attaches to its login")
    println("all checks passed")
}
