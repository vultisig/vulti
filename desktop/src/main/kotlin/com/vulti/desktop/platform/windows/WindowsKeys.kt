// The device key (ECDH P-256) and the identity key (ECDSA P-256) on Windows,
// through CNG's key storage providers (NCrypt).
//
// Provider: the Microsoft Platform Crypto Provider (PCP), i.e. the TPM 2.0,
// when it works; otherwise the Microsoft Software Key Storage Provider,
// whose persisted keys are encrypted at rest with the user's DPAPI master key
// (KeyProtection.SOFTWARE_KEYRING). Both keys are per-user, persisted by
// name, and created non-exportable. Which provider a key was made in is
// remembered in the SecretStore ("<kind>.provider"), so a key is never
// silently replaced by one from the other provider while it still opens.
//
// "Works" is decided by a self-test when the key is opened, against a
// software computation with java.security:
//   - device key: one ECDH with a fresh software peer must equal the peer's
//     own ECDH with our public key. This also settles the byte order of
//     BCRYPT_KDF_RAW_SECRET on the real provider: CNG documents it as
//     little-endian, so the bytes are reversed (Ec.rawSecretLittleToBig);
//     if a provider ever returned big-endian, the test sees it and uses the
//     bytes as they are. If neither matches (for example, the PCP refuses to
//     import a peer public key, or does not implement the raw-secret KDF),
//     the PCP key is deleted and the software provider is used instead.
//   - identity key: a signature over a random message must verify.
//
// Why the user check is enforced in code and not by the key (Platform.kt
// asks for hardware enforcement "where you can"). What exists:
//   - NCRYPT_UI_POLICY (NCRYPT_UI_PROTECT_KEY_FLAG / FORCE_HIGH_PROTECTION)
//     makes the provider show its own "strong key protection" dialog. For
//     the PCP that is a separate per-key PIN the user must invent at
//     creation, unrelated to Windows Hello, and the dialog is per use or
//     cached per process, neither of which gives "one approval opens a
//     short window" (it would break the quick-store rebuild, which needs
//     about two operations per site under one approval: SPEC.md 10.1).
//   - Windows Hello keys (Microsoft Passport KSP) are reachable by a desktop
//     app only through Windows.Security.Credentials.KeyCredentialManager,
//     which offers RSA-2048 signing only: no ECDH, no P-256.
//   - A PCP key with a usage-auth value (NCRYPT_PCP_USAGEAUTH_PROPERTY)
//     derived from a Hello RSA signature over a fixed challenge would make
//     the TPM refuse the key without a Hello prompt. It is a possible later
//     step, but the derived value is a fixed secret that, once seen in this
//     process during one window, works forever, so it adds little against
//     code running as the user, and costs a second key and a WinRT
//     IBuffer round trip. Not done.
// So the TPM gives non-exportability (a copied profile is useless), and
// KeyWindow gives the approval window, exactly as SPEC.md 10.1 already
// describes for one site per approval.
//
// Unverified here (written on a Mac): every NCrypt call. The self-tests are
// what make a wrong assumption fall back safely instead of breaking keys.
package com.vulti.desktop.platform.windows

import com.vulti.engine.tr
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import com.vulti.desktop.platform.DeviceKey
import com.vulti.desktop.platform.KeyProtection
import com.vulti.desktop.platform.SecretStore
import com.vulti.desktop.platform.common.Ec
import com.vulti.desktop.platform.common.PqSeedBlob
import com.vulti.desktop.platform.common.KeyWindow
import com.vulti.desktop.platform.common.wipe
import uniffi.vulti_ffi.IdentityKeyProvider
import uniffi.vulti_ffi.VultiException
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey

/** Thin NCrypt wrappers. Every failure is a WinError carrying the status code only. */
internal object Cng {
    private val n get() = NCrypt.INSTANCE

    fun openProvider(name: String): Pointer {
        val ref = PointerByReference()
        Com.check(n.NCryptOpenStorageProvider(ref, WString(name), 0), "NCryptOpenStorageProvider")
        return ref.value
    }

    /** The persisted key [name], or null if there is none. */
    fun openKey(provider: Pointer, name: String): Pointer? {
        val ref = PointerByReference()
        val st = n.NCryptOpenKey(provider, ref, WString(name), 0, NCrypt.NCRYPT_SILENT_FLAG)
        if (st == NCrypt.NTE_BAD_KEYSET || st == NCrypt.NTE_NO_KEY || st == NCrypt.NTE_NOT_FOUND) return null
        Com.check(st, "NCryptOpenKey")
        return ref.value
    }

    fun createKey(provider: Pointer, algorithm: String, name: String): Pointer {
        val ref = PointerByReference()
        Com.check(n.NCryptCreatePersistedKey(provider, ref, WString(algorithm), WString(name), 0, 0), "NCryptCreatePersistedKey")
        val key = ref.value
        try {
            // Not exportable, in any form (0 is also the default; set so it is not left to a policy).
            val zero = ByteArray(4)
            Com.check(n.NCryptSetProperty(key, WString(NCrypt.NCRYPT_EXPORT_POLICY_PROPERTY), zero, 4, 0), "NCryptSetProperty(Export Policy)")
            Com.check(n.NCryptFinalizeKey(key, NCrypt.NCRYPT_SILENT_FLAG), "NCryptFinalizeKey")
        } catch (e: Exception) {
            n.NCryptDeleteKey(key, 0)
            throw e
        }
        return key
    }

    fun publicKey(key: Pointer): ByteArray {
        val size = IntByReference()
        Com.check(n.NCryptExportKey(key, null, WString(NCrypt.BCRYPT_ECCPUBLIC_BLOB), null, null, 0, size, 0), "NCryptExportKey(size)")
        val blob = ByteArray(size.value)
        Com.check(n.NCryptExportKey(key, null, WString(NCrypt.BCRYPT_ECCPUBLIC_BLOB), null, blob, blob.size, size, 0), "NCryptExportKey")
        return Ec.bcryptBlobToX963(blob.copyOf(size.value))
    }

    /** The raw secret exactly as the provider returns it (documented little-endian). Caller wipes. */
    fun rawAgreement(provider: Pointer, key: Pointer, peerX963: ByteArray): ByteArray {
        val blob = Ec.x963ToBcryptBlob(peerX963, Ec.BCRYPT_ECDH_PUBLIC_P256_MAGIC)
        val pubRef = PointerByReference()
        Com.check(n.NCryptImportKey(provider, null, WString(NCrypt.BCRYPT_ECCPUBLIC_BLOB), null, pubRef, blob, blob.size, 0), "NCryptImportKey(peer)")
        val peer = pubRef.value
        try {
            val secretRef = PointerByReference()
            Com.check(n.NCryptSecretAgreement(key, peer, secretRef, NCrypt.NCRYPT_SILENT_FLAG), "NCryptSecretAgreement")
            val secret = secretRef.value
            try {
                val out = ByteArray(32)
                val got = IntByReference()
                Com.check(n.NCryptDeriveKey(secret, WString(NCrypt.BCRYPT_KDF_RAW_SECRET), null, out, out.size, got, 0), "NCryptDeriveKey(raw)")
                if (got.value != 32) { out.wipe(); throw WinError("NCryptDeriveKey length", got.value) }
                return out
            } finally {
                n.NCryptFreeObject(secret)
            }
        } finally {
            n.NCryptFreeObject(peer)
        }
    }

    /** ECDSA over a 32-byte hash: r || s, 64 bytes. */
    fun signHash(key: Pointer, hash: ByteArray): ByteArray {
        val sig = ByteArray(64)
        val got = IntByReference()
        Com.check(n.NCryptSignHash(key, null, hash, hash.size, sig, sig.size, got, NCrypt.NCRYPT_SILENT_FLAG), "NCryptSignHash")
        if (got.value != 64) throw WinError("NCryptSignHash length", got.value)
        return sig
    }

    fun delete(key: Pointer) { n.NCryptDeleteKey(key, 0) }
    fun free(handle: Pointer?) { if (handle != null) n.NCryptFreeObject(handle) }
}

/** How a provider's raw secret maps to the big-endian x-coordinate, as the self-test found. */
internal enum class RawOrder { LITTLE, BIG }

internal class CngKey(val provider: Pointer, val key: Pointer, val protection: KeyProtection, val publicKey: ByteArray)

internal object WindowsKeys {
    const val DEVICE_KEY_NAME = "Vulti device key v1"
    const val IDENTITY_KEY_NAME = "Vulti identity key v1"
    private const val TPM = "tpm"
    private const val SOFT = "software"

    private fun providers(marker: String?): List<Pair<String, KeyProtection>> {
        val tpm = NCrypt.MS_PLATFORM_CRYPTO_PROVIDER to KeyProtection.TPM
        val soft = NCrypt.MS_KEY_STORAGE_PROVIDER to KeyProtection.SOFTWARE_KEYRING
        // VULTI_NO_TPM=1 (testing the fallback on a machine with a TPM).
        if (System.getenv("VULTI_NO_TPM") == "1") return listOf(soft)
        return if (marker == SOFT) listOf(soft) else listOf(tpm, soft)
    }

    /**
     * Opens (or creates) the key [name] in the first provider where it passes
     * [selfTest]. Returns the key and what the self-test found.
     */
    private fun <T> load(secrets: SecretStore, markerName: String, algorithm: String, name: String, selfTest: (CngKey) -> T?): Pair<CngKey, T> {
        val marker = secrets.get(markerName)?.toString(Charsets.UTF_8)
        var lastError: Exception? = null
        for ((providerName, protection) in providers(marker)) {
            var provider: Pointer? = null
            var key: Pointer? = null
            var created = false
            try {
                provider = Cng.openProvider(providerName)
                key = Cng.openKey(provider, name) ?: Cng.createKey(provider, algorithm, name).also { created = true }
                val k = CngKey(provider, key, protection, Cng.publicKey(key))
                val found = selfTest(k)
                if (found != null) {
                    val m = if (protection == KeyProtection.TPM) TPM else SOFT
                    if (marker != m) secrets.put(markerName, m.toByteArray())
                    return k to found
                }
                lastError = IllegalStateException("self-test failed in $providerName")
            } catch (e: Exception) {
                lastError = e
            } catch (e: LinkageError) {
                lastError = IllegalStateException(e.message ?: "native library missing")
            }
            // A key this provider cannot use properly: delete it only if we just made it.
            // An existing key that fails is never deleted or replaced (the failure may be
            // transient, e.g. a busy TPM): the error goes to the caller instead.
            if (key != null) { if (created) Cng.delete(key) else Cng.free(key) }
            Cng.free(provider)
            if (key != null && !created) {
                throw VultiException.DeviceKey(tr("the stored key failed ({0})", lastError.message ?: tr("unknown")))
            }
        }
        throw VultiException.DeviceKey(tr("no usable key provider ({0})", lastError?.message ?: tr("unknown")))
    }

    fun device(secrets: SecretStore, window: KeyWindow): WindowsDeviceKey {
        val (k, order) = load(secrets, "devicekey.provider", NCrypt.ECDH_P256, DEVICE_KEY_NAME) { selfTestEcdh(it) }
        return WindowsDeviceKey(k, order, window)
    }

    fun identity(secrets: SecretStore): WindowsIdentityKey {
        val (k, _) = load(secrets, "identitykey.provider", NCrypt.ECDSA_P256, IDENTITY_KEY_NAME) { selfTestSign(it) }
        // The ML-DSA seed: a software key, its own DPAPI-sealed secret beside the CNG key's record.
        return WindowsIdentityKey(k, PqSeedBlob.loadOrCreate(secrets))
    }

    /** One agreement with a throwaway software peer, compared with the peer's side of it. */
    private fun selfTestEcdh(k: CngKey): RawOrder? {
        val peer = Ec.generate()
        val expected = Ec.ecdh(peer.private, k.publicKey)
        val raw = Cng.rawAgreement(k.provider, k.key, Ec.x963(peer.public as ECPublicKey))
        val big = Ec.rawSecretLittleToBig(raw)
        return try {
            when {
                big.contentEquals(expected) -> RawOrder.LITTLE
                raw.contentEquals(expected) -> RawOrder.BIG
                else -> null
            }
        } finally {
            raw.wipe(); big.wipe(); expected.wipe()
        }
    }

    private fun selfTestSign(k: CngKey): Unit? {
        val msg = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val der = WindowsIdentityKey.signWith(k, msg)
        val ok = Signature.getInstance("SHA256withECDSA").run { initVerify(Ec.publicKey(k.publicKey)); update(msg); verify(der) }
        return if (ok) Unit else null
    }
}

internal class WindowsDeviceKey(private val k: CngKey, private val order: RawOrder, private val window: KeyWindow) : DeviceKey {
    override val publicKey: ByteArray get() = k.publicKey.copyOf()
    override val protection: KeyProtection get() = k.protection
    override fun authorize(windowMs: Long) = window.authorize(windowMs)
    override fun revoke() = window.revoke()

    @Synchronized override fun ecdh(peerPublicKey: ByteArray): ByteArray {
        window.check()
        val raw = try {
            Cng.rawAgreement(k.provider, k.key, peerPublicKey)
        } catch (e: VultiException) {
            throw e
        } catch (e: Exception) {
            throw VultiException.DeviceKey(e.message ?: "key agreement failed")
        }
        return when (order) {
            RawOrder.LITTLE -> Ec.rawSecretLittleToBig(raw).also { raw.wipe() }
            RawOrder.BIG -> raw
        }
    }
}

internal class WindowsIdentityKey(private val k: CngKey, private val seed: ByteArray) : IdentityKeyProvider {
    val protection: KeyProtection get() = k.protection
    override fun publicKey(): ByteArray = k.publicKey.copyOf()
    override fun pqSeed(): ByteArray = seed.copyOf()

    @Synchronized override fun sign(message: ByteArray): ByteArray = try {
        signWith(k, message)
    } catch (e: VultiException) {
        throw e
    } catch (e: Exception) {
        throw VultiException.DeviceKey(e.message ?: "sign failed")
    }

    companion object {
        fun signWith(k: CngKey, message: ByteArray): ByteArray {
            val hash = MessageDigest.getInstance("SHA-256").digest(message)
            return Ec.rawToDer(Cng.signHash(k.key, hash))
        }
    }
}
