// Software P-256 keys for the fallbacks (Windows without a usable TPM is
// handled by CNG's software provider instead; these are for Linux: a key in
// the Secret Service, or, with VULTI_DEV=1 only, in a file), and the
// secret files both platforms use.
package com.vulti.desktop.platform.common

import com.vulti.desktop.platform.DeviceKey
import com.vulti.desktop.platform.KeyProtection
import com.vulti.desktop.platform.SecretStore
import uniffi.vulti_ffi.IdentityKeyProvider
import uniffi.vulti_ffi.VultiException
import uniffi.vulti_ffi.newPqIdentitySeed
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey

/** A stored software key: 32-byte scalar || 65-byte X9.63 public key. */
object SoftKeyBlob {
    const val SIZE = 97

    /** The scalar of the existing key [name]; throws if it is gone (never makes a new one). Caller wipes. */
    fun loadScalar(store: SecretStore, name: String): ByteArray {
        val blob = store.get(name) ?: throw VultiException.DeviceKey("the stored device key is missing")
        try {
            if (blob.size != SIZE) throw VultiException.DeviceKey("stored key is damaged")
            return blob.copyOfRange(0, 32)
        } finally {
            blob.wipe()
        }
    }

    /** The key under [name] in [store], made on first use. Caller wipes the scalar. */
    fun loadOrCreate(store: SecretStore, name: String): Pair<ByteArray, ByteArray> {
        store.get(name)?.let { blob ->
            try {
                if (blob.size == SIZE) return blob.copyOfRange(0, 32) to blob.copyOfRange(32, SIZE)
            } finally {
                blob.wipe()
            }
            throw VultiException.DeviceKey("stored key is damaged")
        }
        val pair = Ec.generate()
        val scalar = Ec.scalar(pair.private)
        val pub = Ec.x963(pair.public as ECPublicKey)
        val blob = scalar + pub
        try { store.put(name, blob) } finally { blob.wipe() }
        return scalar to pub
    }
}

/**
 * The ML-DSA-65 seed of this device's identity (docs/PQ-HYBRID.md 3.2): a
 * 32-byte software key kept in the same [SecretStore] as (or that protects)
 * the identity's P-256 key, under its own name. Made on first use, so a
 * device from before step 3 gets one at its next load.
 */
object PqSeedBlob {
    const val SIZE = 32
    const val NAME = "identity.pq.v1"

    fun loadOrCreate(store: SecretStore, name: String = NAME): ByteArray {
        store.get(name)?.let { blob ->
            if (blob.size == SIZE) return blob
            blob.wipe()
            throw VultiException.DeviceKey("stored post-quantum identity key is damaged")
        }
        val seed = newPqIdentitySeed()
        store.put(name, seed)
        return seed
    }
}

/**
 * A software device key gated by [window]. The private key is read from
 * [load] when a window opens and dropped when it closes, so between
 * approvals it is only in the keyring (or file), not in this process.
 */
class SoftDeviceKey(
    override val publicKey: ByteArray,
    override val protection: KeyProtection,
    private val window: KeyWindow,
    private val load: () -> ByteArray,
) : DeviceKey {
    private var cached: PrivateKey? = null

    override fun authorize(windowMs: Long) = window.authorize(windowMs)

    @Synchronized override fun revoke() {
        window.revoke()
        cached = null
    }

    @Synchronized override fun ecdh(peerPublicKey: ByteArray): ByteArray {
        try {
            window.check()
        } catch (e: VultiException) {
            cached = null
            throw e
        }
        val key = cached ?: run {
            val scalar = load()
            try { Ec.privateKey(scalar) } finally { scalar.wipe() }
        }.also { cached = it }
        return try {
            Ec.ecdh(key, peerPublicKey)
        } catch (e: VultiException) {
            throw e
        } catch (e: Exception) {
            throw VultiException.DeviceKey(e.javaClass.simpleName)
        }
    }
}

class SoftIdentityKey(private val public: ByteArray, private val private: PrivateKey, private val seed: ByteArray) : IdentityKeyProvider {
    override fun publicKey(): ByteArray = public.copyOf()
    override fun sign(message: ByteArray): ByteArray =
        Signature.getInstance("SHA256withECDSA").run { initSign(private); update(message); sign() }
    override fun pqSeed(): ByteArray = seed.copyOf()
}

/**
 * Secrets as one file each in [dir]. The file name is a hash of the secret's
 * name, so the folder does not list what is kept. [seal]/[open] wrap the
 * bytes at rest (Windows: DPAPI; Linux fallback: identity, the file is 0600).
 */
class SecretFiles(
    private val dir: Path,
    private val seal: (name: String, plain: ByteArray) -> ByteArray = { _, b -> b.copyOf() },
    private val open: (name: String, sealed: ByteArray) -> ByteArray = { _, b -> b.copyOf() },
) : SecretStore {
    fun file(name: String): Path = dir.resolve(fileName(name))

    @Synchronized override fun get(name: String): ByteArray? {
        val f = file(name)
        if (!Files.isRegularFile(f, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return null
        val sealed = Files.readAllBytes(f)
        return try { open(name, sealed) } finally { sealed.wipe() }
    }

    @Synchronized override fun put(name: String, value: ByteArray) {
        OwnerFiles.ensureDir(dir)
        val sealed = seal(name, value)
        try { OwnerFiles.writeAtomic(file(name), sealed) } finally { sealed.wipe() }
    }

    @Synchronized override fun delete(name: String) {
        Files.deleteIfExists(file(name))
    }

    companion object {
        fun fileName(name: String): String {
            require(name.isNotEmpty()) { "empty secret name" }
            val h = MessageDigest.getInstance("SHA-256").digest(("vulti/secret-name/v1\u0000" + name).toByteArray())
            return h.copyOfRange(0, 16).joinToString("") { "%02x".format(it) } + ".bin"
        }
    }
}

/** Owner-only files: 0700 folders and 0600 files on POSIX; on Windows the per-user profile's ACL already is. */
object OwnerFiles {
    val posix = FileSystems.getDefault().supportedFileAttributeViews().contains("posix")

    fun ensureDir(dir: Path) {
        if (!Files.isDirectory(dir)) {
            if (posix) {
                Files.createDirectories(dir.parent)
                try {
                    Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
                } catch (e: java.nio.file.FileAlreadyExistsException) {}
            } else {
                Files.createDirectories(dir)
            }
        }
        if (posix) Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"))
    }

    /** Whole file or nothing: a temp file beside it, synced, renamed over it. [perms] POSIX mode, default 0600. */
    fun writeAtomic(file: Path, bytes: ByteArray, perms: String = "rw-------") {
        val tmp = file.resolveSibling(".${file.fileName}.${java.lang.Long.toHexString(SecureRandom().nextLong())}.tmp")
        try {
            if (posix) Files.createFile(tmp, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING).use { ch ->
                val buf = ByteBuffer.wrap(bytes)
                while (buf.hasRemaining()) ch.write(buf)
                ch.force(true)
            }
            if (posix && perms != "rw-------") Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString(perms))
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }
}
