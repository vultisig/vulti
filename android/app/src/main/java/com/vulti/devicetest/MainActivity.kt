// On-device check of the Vulti core through the Kotlin bindings, using keys
// held in this phone's hardware keystore. Results go to the screen and to
// logcat under the tag "VultiTest".
//
// The keys here are NOT gated on biometrics; this proves the core, the
// bindings and the hardware keystore work together on a real device.
package com.vulti.devicetest

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.util.Log
import android.widget.ScrollView
import android.widget.TextView
import uniffi.vulti_ffi.*
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.KeyAgreement
import kotlin.concurrent.thread

private const val TAG = "VultiTest"
private const val KEYSTORE = "AndroidKeyStore"

private val p256: ECParameterSpec = AlgorithmParameters.getInstance("EC")
    .apply { init(ECGenParameterSpec("secp256r1")) }
    .getParameterSpec(ECParameterSpec::class.java)

private fun fixed32(n: BigInteger): ByteArray {
    val raw = n.toByteArray()
    return ByteArray(32).also { out ->
        val take = minOf(raw.size, 32)
        raw.copyInto(out, 32 - take, raw.size - take, raw.size)
    }
}

private fun toX963(key: ECPublicKey) = byteArrayOf(4) + fixed32(key.w.affineX) + fixed32(key.w.affineY)

private fun fromX963(bytes: ByteArray): java.security.PublicKey {
    require(bytes.size == 65 && bytes[0] == 4.toByte())
    val point = ECPoint(BigInteger(1, bytes.copyOfRange(1, 33)), BigInteger(1, bytes.copyOfRange(33, 65)))
    return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, p256))
}

/** Creates a fresh P-256 key in the keystore, in StrongBox if the phone has one. */
private fun keystoreKey(alias: String, purpose: Int): Pair<KeyPair, String> {
    KeyStore.getInstance(KEYSTORE).apply { load(null); deleteEntry(alias) }
    fun generate(strongBox: Boolean): KeyPair {
        val spec = KeyGenParameterSpec.Builder(alias, purpose)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setIsStrongBoxBacked(strongBox)
            .build()
        return KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE)
            .apply { initialize(spec) }
            .generateKeyPair()
    }
    val pair = try { generate(true) } catch (e: Exception) { generate(false) }
    val info = KeyFactory.getInstance(pair.private.algorithm, KEYSTORE).getKeySpec(pair.private, KeyInfo::class.java)
    val level = when (info.securityLevel) {
        KeyProperties.SECURITY_LEVEL_STRONGBOX -> "StrongBox secure element"
        KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> "trusted execution environment"
        KeyProperties.SECURITY_LEVEL_SOFTWARE -> "SOFTWARE ONLY"
        else -> "unknown level ${info.securityLevel}"
    }
    return pair to level
}

class KeystoreDeviceKey(alias: String) : DeviceKeyProvider {
    private val made = keystoreKey(alias, KeyProperties.PURPOSE_AGREE_KEY)
    val level = made.second
    var uses = 0
    /** X9.63, from the keystore: what a share package is sealed to. */
    fun publicKey() = toX963(made.first.public as ECPublicKey)
    override fun ecdh(peerPublicKey: ByteArray): ByteArray {
        uses++
        return KeyAgreement.getInstance("ECDH", KEYSTORE).run {
            init(made.first.private)
            doPhase(fromX963(peerPublicKey), true)
            generateSecret()
        }
    }
}

class KeystoreIdentity(alias: String) : IdentityKeyProvider {
    private val made = keystoreKey(alias, KeyProperties.PURPOSE_SIGN)
    val level = made.second
    override fun publicKey() = toX963(made.first.public as ECPublicKey)
    override fun sign(message: ByteArray): ByteArray =
        Signature.getInstance("SHA256withECDSA").run { initSign(made.first.private); update(message); sign() }
    /** The ML-DSA half: a software seed, new per run (this test pins nothing across runs). */
    private val seed = newPqIdentitySeed()
    override fun pqSeed(): ByteArray = seed.copyOf()
}

class CheckFailed(what: String) : Exception(what)

class MainActivity : Activity() {
    private lateinit var view: TextView

    private fun line(text: String) {
        Log.i(TAG, text)
        runOnUiThread { view.append(text + "\n") }
    }

    private fun check(ok: Boolean, what: String) {
        line((if (ok) "ok    " else "FAIL  ") + what)
        if (!ok) throw CheckFailed(what)
    }

    private inline fun <reified T : Throwable> throws(block: () -> Unit): Boolean =
        try { block(); false } catch (e: Throwable) { e is T }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        view = TextView(this).apply { setPadding(32, 96, 32, 32); textSize = 13f; setTextIsSelectable(true) }
        setContentView(ScrollView(this).apply { addView(view) })
        thread {
            try {
                line("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.SUPPORTED_ABIS[0]}")
                runChecks()
                line("ALL CHECKS PASSED")
            } catch (e: Throwable) {
                line("STOPPED: ${e::class.java.simpleName}: ${e.message}")
                Log.e(TAG, "failure", e)
            }
        }
    }

    private fun runChecks() {
        val ids = listOf<UByte>(1u, 2u, 3u)

        // --- vault setup, three "devices" in one process ---
        val context = "device-test".toByteArray()
        val sessions = ids.map { SetupSession(it, context) }
        val dealings = sessions.map { it.dealing() }
        val shares = ids.map { me ->
            sessions[me.toInt() - 1].finalize(dealings, ids.zip(sessions).associate { (d, s) -> d to s.shareFor(me) })
        }
        check(shares[0].vaultPublicKey().contentEquals(shares[2].vaultPublicKey()), "native library loaded; three shares agree on the vault key")

        // --- full tier ---
        val vault = Vault.create(shares[0])
        val entry = Entry("e1", "bank.com", "alice", "hunter2", "pin 1234", true, 1_800_000_000uL, 1_800_000_000uL, false)
        val sealed = vault.sealEntry(entry)
        val challenge = vault.unlockChallenge()
        fun unlock(a: KeyShare, b: KeyShare) =
            vault.unlock(a.publicShares(), listOf(a.partialUnlock(challenge), b.partialUnlock(challenge)))
        check(unlock(shares[0], shares[1]).openEntry(sealed) == entry, "two shares unlock and read the entry")
        check(throws<VultiException.NotEnoughDevices> {
            vault.unlock(shares[0].publicShares(), listOf(shares[0].partialUnlock(challenge)))
        }, "one share alone is refused")

        // --- reshare ---
        val participants = byteArrayOf(1, 2)
        val re = listOf(shares[0], shares[1]).map { ReshareSession(it, participants) }
        val fresh = ids.map { me ->
            reshareFinalize(me, shares[0].publicShares(), participants, re.map { it.dealing() },
                mapOf<UByte, ByteArray>(1u.toUByte() to re[0].shareFor(me), 2u.toUByte() to re[1].shareFor(me)))
        }
        check(unlock(fresh[0], fresh[2]).openEntry(sealed) == entry, "after reshare, the replacement share unlocks")
        check(throws<VultiException.StaleShare> { unlock(fresh[0], shares[2]) }, "the lost share is rejected")

        // --- quick tier with a hardware ECDH key ---
        val key = KeystoreDeviceKey("vulti-test-quick")
        line("      quick-tier key lives in: ${key.level}")
        val store = QuickStore()
        var started = System.nanoTime()
        store.upsert(key, "login.bank.com", Credential("alice", "hunter2"))
        val found = store.get(key, "www.bank.com")
        val perOp = (System.nanoTime() - started) / 2_000_000
        check(found == listOf(Credential("alice", "hunter2")), "quick lookup through the hardware key (${perOp} ms per operation)")
        check(store.get(key, "other.org").isEmpty() && key.uses == 3, "unknown site returns nothing; one hardware operation each")
        val other = KeystoreDeviceKey("vulti-test-quick-other")
        check(store.get(other, "bank.com").isEmpty(), "a different hardware key finds nothing")
        check(!String(store.toBytes()).contains("bank"), "store has no readable host names")

        // --- pairing with hardware signing keys ---
        val macId = KeystoreIdentity("vulti-test-id-a")
        val phoneId = KeystoreIdentity("vulti-test-id-b")
        val stranger = KeystoreIdentity("vulti-test-id-c")
        line("      identity key lives in: ${macId.level}")
        started = System.nanoTime()
        val init = SessionInitiator(SessionPurpose.UNLOCK, macId)
        val resp = SessionResponder(init.qr(), phoneId, listOf(macId.publicKey()))
        val done = init.finish(resp.response(), listOf(phoneId.publicKey()))
        val phoneSide = resp.complete(done.finishMessage)
        val handshakeMs = (System.nanoTime() - started) / 1_000_000
        check(done.session.confirmationCode() == phoneSide.confirmationCode(), "handshake with hardware signatures (${handshakeMs} ms)")
        val partial = done.session.open(phoneSide.seal(fresh[1].partialUnlock(challenge)))
        val unlocked = vault.unlock(fresh[0].publicShares(), listOf(fresh[0].partialUnlock(challenge), partial))
        check(unlocked.openEntry(sealed) == entry, "unlock using a partial sent over the session")
        check(throws<VultiException.UnknownDevice> {
            SessionResponder(SessionInitiator(SessionPurpose.UNLOCK, stranger).qr(), phoneId, listOf(macId.publicKey()))
        }, "QR from an unpinned device is refused")

        // --- sync, merge, quick rebuild ---
        fun login(id: String, host: String, pw: String, at: ULong) = Entry(id, host, "alice", pw, "", true, at, at, false)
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
        check(rebuilt.get(key, "bank.com").single().password == "new-pw", "quick store rebuilt with the hardware key")

        // --- sharing: a package sealed to the hardware quick key (APP-PROTOCOL.md "The package") ---
        val shared = sharedLogins(SharedState(true, emptyList(), emptyList(), now, now), contents.entries)
        val pkg = SharePackage(vault.toBytes(), mapOf<UByte, ByteArray>(1u.toUByte() to macId.publicKey(), 2u.toUByte() to phoneId.publicKey(),
            3u.toUByte() to stranger.publicKey()), "Owner", "0123456789abcdef0123456789abcdef", 1_800_000_000uL, shared)
        val box = sealSharePackage(key.publicKey(), pkg)
        val usesBefore = key.uses
        val opened = openSharePackage(key, key.publicKey(), box)
        check(opened.logins == shared && opened.member == pkg.member && key.uses == usesBefore + 1,
            "a share package opens with the hardware key in one operation")
        check(throws<VultiException> { openSharePackage(other, other.publicKey(), box) }, "and not with another hardware key")

        KeyStore.getInstance(KEYSTORE).apply {
            load(null)
            aliases().toList().filter { it.startsWith("vulti-test-") }.forEach { deleteEntry(it) }
        }
    }
}
