// AndroidKeyStore glue:
// - the device identity (P-256 signing key, no user authentication: the app
//   asks before it answers a session), and the AES-256-GCM key that wraps the
//   seed of its post-quantum half (ML-DSA-65, a software key; same policy);
// - the quick-tier key (P-256 key agreement, requires biometrics or the device
//   credential; see QuickKey for the exact guarantee).
// All prefer StrongBox and fall back to the TEE when the phone has no
// StrongBox (or it refuses the parameters).
package com.vulti.app

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.UserNotAuthenticatedException
import uniffi.vulti_ffi.DeviceKeyProvider
import uniffi.vulti_ffi.IdentityKeyProvider
import uniffi.vulti_ffi.VultiException
import uniffi.vulti_ffi.newPqIdentitySeed
import android.content.Context
import java.io.File
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.Key
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec

private const val KEYSTORE = "AndroidKeyStore"
private const val IDENTITY_ALIAS = "vulti-identity"
private const val IDENTITY_PQ_ALIAS = "vulti-identity-pq"
private const val QUICK_ALIAS = "vulti-quick"
private const val QUICK_TEE_ALIAS = "vulti-quick-tee"

private fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }

private fun fixed32(n: BigInteger): ByteArray {
    val raw = n.toByteArray()
    return ByteArray(32).also { out ->
        val take = minOf(raw.size, 32)
        raw.copyInto(out, 32 - take, raw.size - take, raw.size)
    }
}

private fun toX963(key: ECPublicKey) = byteArrayOf(4) + fixed32(key.w.affineX) + fixed32(key.w.affineY)

private val p256: ECParameterSpec = AlgorithmParameters.getInstance("EC")
    .apply { init(ECGenParameterSpec("secp256r1")) }
    .getParameterSpec(ECParameterSpec::class.java)

private fun fromX963(bytes: ByteArray): java.security.PublicKey {
    if (bytes.size != 65 || bytes[0] != 4.toByte()) throw VultiException.DeviceKey("bad peer key")
    val point = ECPoint(BigInteger(1, bytes.copyOfRange(1, 33)), BigInteger(1, bytes.copyOfRange(33, 65)))
    return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, p256))
}

private inline fun <T> strongBoxOrTee(make: (strongBox: Boolean) -> T): T =
    try { make(true) } catch (e: Exception) { make(false) }

enum class KeyLevel(val label: String) { STRONGBOX("StrongBox"), TEE("TEE"), SOFTWARE("Software") }

private fun levelOf(key: Key): KeyLevel {
    val info = if (key is SecretKey) {
        SecretKeyFactory.getInstance(key.algorithm, KEYSTORE).getKeySpec(key, KeyInfo::class.java) as KeyInfo
    } else {
        KeyFactory.getInstance(key.algorithm, KEYSTORE).getKeySpec(key, KeyInfo::class.java)
    }
    return when (info.securityLevel) {
        KeyProperties.SECURITY_LEVEL_STRONGBOX -> KeyLevel.STRONGBOX
        KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> KeyLevel.TEE
        else -> KeyLevel.SOFTWARE
    }
}

/**
 * This device's long-term identity, pinned by the other two devices at setup.
 * Does NOT require user authentication: the app asks for approval before it
 * answers a session (APP-PROTOCOL.md / IdentityKeyProvider docs).
 *
 * Two keys: the P-256 signing key in the keystore, and the ML-DSA-65 seed
 * (docs/PQ-HYBRID.md 3.2), a software key kept in app-private storage wrapped
 * by a keystore AES-256-GCM key ([IDENTITY_PQ_ALIAS], StrongBox or TEE, no
 * user authentication, like the identity key).
 */
class KeystoreIdentity private constructor(
    private val private: PrivateKey,
    private val public: ByteArray,
    private val seed: ByteArray,
) : IdentityKeyProvider {
    override fun publicKey(): ByteArray = public.copyOf()

    override fun sign(message: ByteArray): ByteArray =
        Signature.getInstance("SHA256withECDSA").run { initSign(private); update(message); sign() } // DER

    override fun pqSeed(): ByteArray = seed.copyOf()

    companion object {
        private const val PQ_FILE = "identity-pq.bin"

        /**
         * Loads the identity, creating it only on a device with no vault
         * ([vaultHere] false). With a vault here, a missing key or ML-DSA
         * seed is never made again: its peers pinned the one that is gone,
         * so the device would fail every pairing in silence (the 2026-12-20
         * incident on the Apple apps). It gets a [LostIdentity] instead,
         * which says so, and [IdentityCheck] tells the user to make a new
         * key and add the device again. A keystore that throws is an error,
         * never a missing key.
         */
        @Synchronized
        fun getOrCreate(context: Context, vaultHere: Boolean): IdentityKeyProvider {
            val ks = keyStore()
            val file = pqFile(context)
            val existing = ks.getEntry(IDENTITY_ALIAS, null) as? KeyStore.PrivateKeyEntry
            if (existing != null) {
                val seed = storedSeed(ks, file) ?: if (vaultHere) return LostIdentity(listOf(PQ_FILE)) else newSeed(ks, file)
                return KeystoreIdentity(existing.privateKey, toX963(existing.certificate.publicKey as ECPublicKey), seed)
            }
            if (vaultHere) return LostIdentity(listOf(IDENTITY_ALIAS) + if (file.isFile) emptyList() else listOf(PQ_FILE))
            return create(context)
        }

        /** Make a new key (the user's choice after [LostIdentity]); what is stored is kept. */
        @Synchronized
        fun create(context: Context): KeystoreIdentity {
            val ks = keyStore()
            val file = pqFile(context)
            val existing = ks.getEntry(IDENTITY_ALIAS, null) as? KeyStore.PrivateKeyEntry
            val seed = storedSeed(ks, file) ?: newSeed(ks, file)
            if (existing != null) return KeystoreIdentity(existing.privateKey, toX963(existing.certificate.publicKey as ECPublicKey), seed)
            val pair = strongBoxOrTee { strongBox ->
                val spec = KeyGenParameterSpec.Builder(IDENTITY_ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .setIsStrongBoxBacked(strongBox)
                    .build()
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE)
                    .apply { initialize(spec) }
                    .generateKeyPair()
            }
            return KeystoreIdentity(pair.private, toX963(pair.public as ECPublicKey), seed)
        }

        private fun pqFile(context: Context) = File(File(context.noBackupFilesDir, "vulti").apply { mkdirs() }, PQ_FILE)

        /** When the identity now stored was made: the seed file's time (the keystore keeps none we can read). */
        fun createdAtMs(context: Context): Long? = pqFile(context).takeIf { it.isFile }?.lastModified()

        /**
         * The stored ML-DSA seed: 12-byte IV || ciphertext+tag in [file], or
         * null if there is no file. A file that is there but does not open
         * is an error, never a new key: the peers pinned the old one.
         */
        private fun storedSeed(ks: KeyStore, file: File): ByteArray? {
            if (!file.isFile) return null
            val key = ks.getKey(IDENTITY_PQ_ALIAS, null) as? SecretKey
                ?: throw VultiException.DeviceKey("post-quantum identity key is missing")
            val sealed = file.readBytes()
            return try {
                Cipher.getInstance("AES/GCM/NoPadding").run {
                    init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed, 0, 12))
                    doFinal(sealed, 12, sealed.size - 12)
                }
            } catch (e: Exception) {
                throw VultiException.DeviceKey("post-quantum identity key does not open")
            }
        }

        /** A new ML-DSA seed, only where no seed file is stored: never replaces one. */
        private fun newSeed(ks: KeyStore, file: File): ByteArray {
            check(!file.isFile) { "an ML-DSA seed is stored; never replaced" }
            ks.deleteEntry(IDENTITY_PQ_ALIAS)
            val key = strongBoxOrTee { strongBox ->
                val spec = KeyGenParameterSpec.Builder(IDENTITY_PQ_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setIsStrongBoxBacked(strongBox)
                    .build()
                javax.crypto.KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
                    .apply { init(spec) }
                    .generateKey()
            }
            val seed = newPqIdentitySeed()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
            val sealed = cipher.iv + cipher.doFinal(seed)
            val tmp = File(file.path + ".tmp")
            tmp.writeBytes(sealed)
            if (!tmp.renameTo(file)) { tmp.delete(); throw VultiException.DeviceKey("could not store the post-quantum identity key") }
            return seed
        }
    }
}

/**
 * An identity that is gone on a device with a vault ([KeystoreIdentity.getOrCreate]):
 * nothing was made in its place. Every use fails, saying so, until the user
 * makes a new key and adds the device again with Add device.
 */
class LostIdentity(val missing: List<String>) : IdentityKeyProvider {
    private fun lost(): Nothing = throw VultiException.DeviceKey("this device's identity key is missing")
    override fun publicKey(): ByteArray = lost()
    override fun sign(message: ByteArray): ByteArray = lost()
    override fun pqSeed(): ByteArray = lost()
}

/**
 * A P-256 key-agreement device key in the Android keystore, usable only for
 * [WINDOW_S] seconds after the user authenticates with a strong biometric or
 * the device credential
 * (setUserAuthenticationParameters(WINDOW_S, AUTH_BIOMETRIC_STRONG | AUTH_DEVICE_CREDENTIAL)).
 *
 * Why a window and not per-operation auth: QuickStore.rebuild needs one key
 * operation per site under a single approval, and an auth-per-use key needs
 * one BiometricPrompt (with a CryptoObject) per operation. So the hardware
 * guarantees "an authentication within the last WINDOW_S seconds", and the
 * app (QuickTier) guarantees one Get per BiometricPrompt.
 *
 * Two of them: [SlotKey] finds the vault slots (StrongBox where there is one;
 * an unlock asks it once or twice) and [QuickKey] seals the quick tier (the
 * TEE: about ten times faster, so a rebuild or a share of hundreds of sites
 * finishes inside one window).
 */
open class DeviceKey(private val alias: String, private val strongBox: Boolean) : DeviceKeyProvider {
    private fun privateKey(): PrivateKey {
        (keyStore().getKey(alias, null) as? PrivateKey)?.let { return it }
        fun make(sb: Boolean): PrivateKey {
            val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_AGREE_KEY)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(WINDOW_S, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
                .setIsStrongBoxBacked(sb)
                .build()
            return KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE)
                .apply { initialize(spec) }
                .generateKeyPair()
                .private
        }
        return if (strongBox) strongBoxOrTee { make(it) } else make(false)
    }

    /** Create the key now (needs a secure lock screen), so its level can be shown. */
    fun ensure() { privateKey() }

    /** Its storage level, for Settings. */
    fun level(): KeyLevel = levelOf(privateKey())

    /**
     * The public half as X9.63 (65 bytes), from the keystore's certificate:
     * no user authentication.
     */
    fun publicKey(): ByteArray {
        privateKey()
        val cert = keyStore().getCertificate(alias) ?: throw VultiException.DeviceKey("no device key")
        return toX963(cert.publicKey as ECPublicKey)
    }

    override fun ecdh(peerPublicKey: ByteArray): ByteArray {
        try {
            return KeyAgreement.getInstance("ECDH", KEYSTORE).run {
                init(privateKey())
                doPhase(fromX963(peerPublicKey), true)
                generateSecret()
            }
        } catch (e: UserNotAuthenticatedException) {
            throw VultiException.DeviceKey("not authenticated")
        } catch (e: KeyPermanentlyInvalidatedException) {
            // The lock screen was removed: the key is gone for good. The next
            // unlock creates a new key and rebuilds the store.
            keyStore().deleteEntry(alias)
            throw VultiException.DeviceKey("key invalidated")
        } catch (e: VultiException) {
            throw e
        } catch (e: Exception) {
            throw VultiException.DeviceKey(e::class.java.simpleName)
        }
    }

    companion object {
        const val WINDOW_S = 15
    }
}

/**
 * Finds the vault slots (`VaultSlot.derive`). It was the only device key
 * before [QuickKey]: quick stores built then, and a membership accepted then,
 * are read with it until they are next rebuilt.
 */
object SlotKey : DeviceKey(QUICK_ALIAS, strongBox = true)

/** The quick tier: Get, AutoFill, locked saves, shares, device packages, notes. */
object QuickKey : DeviceKey(QUICK_TEE_ALIAS, strongBox = false)

/** The weakest storage of this device's keys, for Settings. */
fun keyStorage(): KeyLevel = try {
    val ks = keyStore()
    QuickKey.ensure()
    SlotKey.ensure()
    listOf(IDENTITY_ALIAS, IDENTITY_PQ_ALIAS, QUICK_ALIAS, QUICK_TEE_ALIAS)
        .mapNotNull { ks.getKey(it, null) }
        .map(::levelOf)
        .maxByOrNull { it.ordinal } ?: KeyLevel.SOFTWARE
} catch (e: Exception) {
    KeyLevel.SOFTWARE
}
