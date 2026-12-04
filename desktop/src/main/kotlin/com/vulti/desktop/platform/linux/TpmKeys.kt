// TPM 2.0 keys on Linux through tpm2-tss (libtss2-esys, libtss2-tctildr,
// libtss2-mu), loaded lazily with JNA. Optional: when /dev/tpmrm0 is not
// usable by this user (often it needs the `tss` group), or the libraries are
// missing, or anything here fails, LinuxPlatform falls back (TPM, else
// Secret Service, as chosen for this app).
//
// Keys (templates in TpmWire): a primary storage key recreated from the
// owner hierarchy's seed each session (never stored), and two children
// whose TPM2B_PUBLIC / TPM2B_PRIVATE blobs live in the SecretStore. The
// private blobs are encrypted by the TPM under the primary, so they are
// useless anywhere but this TPM.
//   device:   Esys_ECDH_ZGen(key, peer point) -> the point d*Q; its x (32
//             bytes, big-endian) is the shared secret the core wants.
//   identity: Esys_Sign over SHA-256(message), the key's ECDSA scheme ->
//             (r, s) -> DER.
// On open, each key passes a self-test against java.security (one ZGen with
// a throwaway software peer; one signature verified), so a marshalling or
// byte-order mistake shows up as "no TPM" and a fallback, not as a key that
// silently computes the wrong thing.
//
// The user check: the child keys have an empty auth value. A TPM policy
// cannot express "the person approved through polkit just now" (polkit
// yields no secret and no signed assertion the TPM could check), so the
// approval window is KeyWindow's, in code, as on Windows (SPEC.md 10.1).
// The TPM still makes the key non-exportable.
//
// Commands go to the kernel resource manager unencrypted (no parameter
// encryption session): the ZGen result crosses /dev/tpmrm0 in the clear.
// Only root could observe that, and root is out of scope.
//
// Unverified here (written on a Mac): every native call in this file. The
// wire formats and templates are unit-tested; the ESAPI call sequence is
// from the tpm2-tss ESAPI headers.
package com.vulti.desktop.platform.linux

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.LongByReference
import com.sun.jna.ptr.PointerByReference
import com.vulti.desktop.platform.DeviceKey
import com.vulti.desktop.platform.KeyProtection
import com.vulti.desktop.platform.SecretStore
import com.vulti.desktop.platform.common.Ec
import com.vulti.desktop.platform.common.KeyWindow
import com.vulti.desktop.platform.common.wipe
import uniffi.vulti_ffi.IdentityKeyProvider
import uniffi.vulti_ffi.VultiException
import java.nio.file.Files
import java.nio.file.Paths
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey

@Suppress("FunctionName")
internal interface Esys : Library {
    fun Esys_Initialize(ctx: PointerByReference, tcti: Pointer, abiVersion: Pointer?): Int
    fun Esys_Finalize(ctx: PointerByReference)
    fun Esys_CreatePrimary(
        ctx: Pointer, primaryHandle: Int, s1: Int, s2: Int, s3: Int,
        inSensitive: Pointer, inPublic: Pointer, outsideInfo: Pointer, creationPCR: Pointer,
        objectHandle: IntByReference, outPublic: PointerByReference?, creationData: PointerByReference?,
        creationHash: PointerByReference?, creationTicket: PointerByReference?,
    ): Int
    fun Esys_Create(
        ctx: Pointer, parentHandle: Int, s1: Int, s2: Int, s3: Int,
        inSensitive: Pointer, inPublic: Pointer, outsideInfo: Pointer, creationPCR: Pointer,
        outPrivate: PointerByReference, outPublic: PointerByReference, creationData: PointerByReference?,
        creationHash: PointerByReference?, creationTicket: PointerByReference?,
    ): Int
    fun Esys_Load(ctx: Pointer, parentHandle: Int, s1: Int, s2: Int, s3: Int, inPrivate: Pointer, inPublic: Pointer, objectHandle: IntByReference): Int
    fun Esys_ECDH_ZGen(ctx: Pointer, keyHandle: Int, s1: Int, s2: Int, s3: Int, inPoint: Pointer, outPoint: PointerByReference): Int
    fun Esys_Sign(ctx: Pointer, keyHandle: Int, s1: Int, s2: Int, s3: Int, digest: Pointer, inScheme: Pointer, validation: Pointer, signature: PointerByReference): Int
    fun Esys_FlushContext(ctx: Pointer, flushHandle: Int): Int
    fun Esys_Free(ptr: Pointer?)

    companion object {
        const val ESYS_TR_NONE = 0xfff
        const val ESYS_TR_PASSWORD = 0x0ff
        const val ESYS_TR_RH_OWNER = 0x101
    }
}

@Suppress("FunctionName")
internal interface TctiLdr : Library {
    fun Tss2_TctiLdr_Initialize(nameConf: String, tcti: PointerByReference): Int
    fun Tss2_TctiLdr_Finalize(tcti: PointerByReference)
}

/** libtss2-mu: wire bytes <-> ESAPI structs. size_t is 64-bit on the targets (checked at load). */
@Suppress("FunctionName")
internal interface Mu : Library {
    fun Tss2_MU_TPM2B_PUBLIC_Unmarshal(buf: ByteArray, size: Long, offset: LongByReference?, dest: Pointer): Int
    fun Tss2_MU_TPM2B_PUBLIC_Marshal(src: Pointer, buf: ByteArray, size: Long, offset: LongByReference): Int
    fun Tss2_MU_TPM2B_PRIVATE_Unmarshal(buf: ByteArray, size: Long, offset: LongByReference?, dest: Pointer): Int
    fun Tss2_MU_TPM2B_PRIVATE_Marshal(src: Pointer, buf: ByteArray, size: Long, offset: LongByReference): Int
    fun Tss2_MU_TPM2B_SENSITIVE_CREATE_Unmarshal(buf: ByteArray, size: Long, offset: LongByReference?, dest: Pointer): Int
    fun Tss2_MU_TPM2B_DATA_Unmarshal(buf: ByteArray, size: Long, offset: LongByReference?, dest: Pointer): Int
    fun Tss2_MU_TPML_PCR_SELECTION_Unmarshal(buf: ByteArray, size: Long, offset: LongByReference?, dest: Pointer): Int
    fun Tss2_MU_TPM2B_ECC_POINT_Unmarshal(buf: ByteArray, size: Long, offset: LongByReference?, dest: Pointer): Int
    fun Tss2_MU_TPM2B_ECC_POINT_Marshal(src: Pointer, buf: ByteArray, size: Long, offset: LongByReference): Int
    fun Tss2_MU_TPM2B_DIGEST_Unmarshal(buf: ByteArray, size: Long, offset: LongByReference?, dest: Pointer): Int
    fun Tss2_MU_TPMT_SIG_SCHEME_Unmarshal(buf: ByteArray, size: Long, offset: LongByReference?, dest: Pointer): Int
    fun Tss2_MU_TPMT_TK_HASHCHECK_Unmarshal(buf: ByteArray, size: Long, offset: LongByReference?, dest: Pointer): Int
    fun Tss2_MU_TPMT_SIGNATURE_Marshal(src: Pointer, buf: ByteArray, size: Long, offset: LongByReference): Int
}

internal class TpmError(what: String, val rc: Int) : Exception("$what failed: 0x%08x".format(rc))

internal object TpmLibs {
    const val DEVICE = "/dev/tpmrm0"

    /** Why the TPM cannot be used by this account, or null if it looks usable. Pure file checks. */
    fun deviceProblem(): String? {
        val dev = Paths.get(DEVICE)
        if (!Files.exists(dev)) return "no $DEVICE"
        if (!Files.isReadable(dev) || !Files.isWritable(dev)) return "$DEVICE not accessible (add the account to the tss group)"
        if (Native.SIZE_T_SIZE != 8) return "32-bit system"
        return null
    }

    private fun <T : Library> load(names: List<String>, c: Class<T>): T {
        var last: Throwable? = null
        for (n in names) {
            try { return Native.load(n, c) } catch (e: UnsatisfiedLinkError) { last = e }
        }
        throw IllegalStateException("tpm2-tss library missing (${names.first()})", last)
    }

    val esys: Esys by lazy { load(listOf("libtss2-esys.so.0", "tss2-esys"), Esys::class.java) }
    val tcti: TctiLdr by lazy { load(listOf("libtss2-tctildr.so.0", "tss2-tctildr"), TctiLdr::class.java) }
    val mu: Mu by lazy { load(listOf("libtss2-mu.so.0", "tss2-mu"), Mu::class.java) }
}

/**
 * One ESAPI connection with the primary key loaded. Not thread-safe:
 * TpmKeys serialises every use. Reopened after an error.
 */
internal class TpmSession : AutoCloseable {
    private val esys = TpmLibs.esys
    private val mu = TpmLibs.mu
    private var tcti: Pointer? = null
    private var ctx: Pointer? = null
    var primary: Int = Esys.ESYS_TR_NONE
        private set

    init {
        try {
            val t = PointerByReference()
            rc(TpmLibs.tcti.Tss2_TctiLdr_Initialize("device:${TpmLibs.DEVICE}", t), "Tss2_TctiLdr_Initialize")
            tcti = t.value
            val c = PointerByReference()
            rc(esys.Esys_Initialize(c, tcti!!, null), "Esys_Initialize")
            ctx = c.value
            val handle = IntByReference()
            rc(esys.Esys_CreatePrimary(ctx!!, Esys.ESYS_TR_RH_OWNER, Esys.ESYS_TR_PASSWORD, Esys.ESYS_TR_NONE, Esys.ESYS_TR_NONE,
                native(TpmWire.emptySensitiveCreate(), mu::Tss2_MU_TPM2B_SENSITIVE_CREATE_Unmarshal),
                native(TpmWire.primaryTemplate(), mu::Tss2_MU_TPM2B_PUBLIC_Unmarshal),
                native(TpmWire.emptyData(), mu::Tss2_MU_TPM2B_DATA_Unmarshal),
                native(TpmWire.emptyPcrSelection(), mu::Tss2_MU_TPML_PCR_SELECTION_Unmarshal),
                handle, null, null, null, null), "Esys_CreatePrimary")
            primary = handle.value
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    private fun rc(v: Int, what: String) { if (v != 0) throw TpmError(what, v) }

    /** Wire bytes into a zeroed native buffer big enough for any of these ESAPI structs. */
    private fun native(wire: ByteArray, unmarshal: (ByteArray, Long, LongByReference?, Pointer) -> Int): Memory {
        val m = Memory(STRUCT_BYTES).apply { clear() }
        val off = LongByReference(0)
        rc(unmarshal(wire, wire.size.toLong(), off, m), "Tss2_MU unmarshal")
        return m
    }

    /** An ESAPI-allocated struct back to wire bytes; frees it (after zeroing [secretBytes] of it). */
    private fun wire(p: Pointer?, marshal: (Pointer, ByteArray, Long, LongByReference) -> Int, secretBytes: Long = 0): ByteArray {
        requireNotNull(p) { "no output" }
        val buf = ByteArray(STRUCT_BYTES.toInt())
        try {
            val off = LongByReference(0)
            rc(marshal(p, buf, buf.size.toLong(), off), "Tss2_MU marshal")
            return buf.copyOf(off.value.toInt())
        } finally {
            if (secretBytes > 0) p.clear(secretBytes)
            esys.Esys_Free(p)
            buf.wipe()
        }
    }

    private val ctxOrThrow get() = ctx ?: throw IllegalStateException("TPM session closed")

    /** Creates a child of the primary from [template]: (TPM2B_PUBLIC, TPM2B_PRIVATE) wire bytes. */
    fun create(template: ByteArray): Pair<ByteArray, ByteArray> {
        val priv = PointerByReference()
        val pub = PointerByReference()
        rc(esys.Esys_Create(ctxOrThrow, primary, Esys.ESYS_TR_PASSWORD, Esys.ESYS_TR_NONE, Esys.ESYS_TR_NONE,
            native(TpmWire.emptySensitiveCreate(), mu::Tss2_MU_TPM2B_SENSITIVE_CREATE_Unmarshal),
            native(template, mu::Tss2_MU_TPM2B_PUBLIC_Unmarshal),
            native(TpmWire.emptyData(), mu::Tss2_MU_TPM2B_DATA_Unmarshal),
            native(TpmWire.emptyPcrSelection(), mu::Tss2_MU_TPML_PCR_SELECTION_Unmarshal),
            priv, pub, null, null, null), "Esys_Create")
        val pubWire = wire(pub.value, mu::Tss2_MU_TPM2B_PUBLIC_Marshal)
        val privWire = wire(priv.value, mu::Tss2_MU_TPM2B_PRIVATE_Marshal)
        return pubWire to privWire
    }

    fun load(pub: ByteArray, priv: ByteArray): Int {
        val h = IntByReference()
        rc(esys.Esys_Load(ctxOrThrow, primary, Esys.ESYS_TR_PASSWORD, Esys.ESYS_TR_NONE, Esys.ESYS_TR_NONE,
            native(priv, mu::Tss2_MU_TPM2B_PRIVATE_Unmarshal), native(pub, mu::Tss2_MU_TPM2B_PUBLIC_Unmarshal), h), "Esys_Load")
        return h.value
    }

    /** ECDH_ZGen: the 32-byte big-endian x of d*peer. Caller wipes. */
    fun zgen(key: Int, peerX963: ByteArray): ByteArray {
        val (x, y) = Ec.xy(peerX963)
        val out = PointerByReference()
        rc(esys.Esys_ECDH_ZGen(ctxOrThrow, key, Esys.ESYS_TR_PASSWORD, Esys.ESYS_TR_NONE, Esys.ESYS_TR_NONE,
            native(TpmWire.eccPoint(x, y), mu::Tss2_MU_TPM2B_ECC_POINT_Unmarshal), out), "Esys_ECDH_ZGen")
        // sizeof(TPM2B_ECC_POINT) = 2 + 2 * (2 + TPM2_MAX_ECC_KEY_BYTES 128) = 262: zeroed before Esys_Free.
        val point = wire(out.value, mu::Tss2_MU_TPM2B_ECC_POINT_Marshal, secretBytes = 262)
        try {
            val xs = TpmWire.pointX(point)
            try { return Ec.pad(xs) } finally { xs.wipe() }
        } finally {
            point.wipe()
        }
    }

    /** ECDSA over a SHA-256 digest with the key's scheme: DER. */
    fun sign(key: Int, digest: ByteArray): ByteArray {
        val out = PointerByReference()
        rc(esys.Esys_Sign(ctxOrThrow, key, Esys.ESYS_TR_PASSWORD, Esys.ESYS_TR_NONE, Esys.ESYS_TR_NONE,
            native(TpmWire.digest(digest), mu::Tss2_MU_TPM2B_DIGEST_Unmarshal),
            native(TpmWire.nullSigScheme(), mu::Tss2_MU_TPMT_SIG_SCHEME_Unmarshal),
            native(TpmWire.nullHashcheck(), mu::Tss2_MU_TPMT_TK_HASHCHECK_Unmarshal), out), "Esys_Sign")
        val sig = wire(out.value, mu::Tss2_MU_TPMT_SIGNATURE_Marshal)
        val (r, s) = TpmWire.ecdsaRS(sig)
        return Ec.rsToDer(Ec.pad(r), Ec.pad(s))
    }

    fun flush(handle: Int) {
        ctx?.let { esys.Esys_FlushContext(it, handle) }
    }

    override fun close() {
        ctx?.let { c ->
            if (primary != Esys.ESYS_TR_NONE) esys.Esys_FlushContext(c, primary)
            esys.Esys_Finalize(PointerByReference(c))
        }
        ctx = null
        primary = Esys.ESYS_TR_NONE
        tcti?.let { TpmLibs.tcti.Tss2_TctiLdr_Finalize(PointerByReference(it)) }
        tcti = null
    }

    private companion object {
        /** Larger than sizeof any struct used here in tpm2-tss (TPM2B_PRIVATE, the largest, is under 2 KiB). */
        const val STRUCT_BYTES = 8192L
    }
}

/** A child key: its stored blobs, and its handle in the current session. */
internal class TpmChild(val name: String, val pub: ByteArray, val priv: ByteArray) {
    val publicKey: ByteArray = TpmWire.publicXY(pub).let { (x, y) -> Ec.x963(x, y) }
    var handle: Int? = null
}

/** All TPM use goes through here, one operation at a time. */
internal class TpmKeys(private val secrets: SecretStore) {
    private var session: TpmSession? = null
    private val children = mutableListOf<TpmChild>()

    @Synchronized fun <T> use(child: TpmChild, op: (TpmSession, Int) -> T): T {
        for (attempt in 0..1) {
            try {
                val s = session ?: TpmSession().also { session = it; children.forEach { c -> c.handle = null } }
                val h = child.handle ?: s.load(child.pub, child.priv).also { child.handle = it }
                return op(s, h)
            } catch (e: Exception) {
                reset()
                if (attempt == 1) throw e
            }
        }
        throw IllegalStateException("unreachable")
    }

    @Synchronized private fun reset() {
        try { session?.close() } catch (e: Throwable) {}
        session = null
        children.forEach { it.handle = null }
    }

    /** The child [name], created on first use from [template]. */
    @Synchronized fun child(name: String, template: ByteArray): TpmChild {
        secrets.get(name)?.let { blob ->
            val (pub, priv) = TpmWire.unpackBlobs(blob)
            return TpmChild(name, pub, priv).also { children.add(it) }
        }
        val s = session ?: TpmSession().also { session = it }
        val (pub, priv) = s.create(template)
        secrets.put(name, TpmWire.packBlobs(pub, priv))
        return TpmChild(name, pub, priv).also { children.add(it) }
    }

    @Synchronized fun forget(child: TpmChild) {
        children.remove(child)
        secrets.delete(child.name)
    }

    companion object {
        const val DEVICE_BLOBS = "tpm.device.v1"
        const val IDENTITY_BLOBS = "tpm.identity.v1"

        /** Opens (or creates) both keys and self-tests them; throws if the TPM is not usable. */
        fun open(secrets: SecretStore): Pair<TpmKeys, Pair<TpmChild, TpmChild>> {
            TpmLibs.deviceProblem()?.let { throw IllegalStateException(it) }
            val keys = TpmKeys(secrets)
            val device = keys.child(DEVICE_BLOBS, TpmWire.deviceTemplate())
            val identity = keys.child(IDENTITY_BLOBS, TpmWire.identityTemplate())
            // Self-tests against java.security.
            val peer = Ec.generate()
            val expected = Ec.ecdh(peer.private, device.publicKey)
            val got = keys.use(device) { s, h -> s.zgen(h, Ec.x963(peer.public as ECPublicKey)) }
            val ok = got.contentEquals(expected)
            got.wipe(); expected.wipe()
            if (!ok) throw IllegalStateException("TPM ECDH self-test failed")
            val msg = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val der = keys.use(identity) { s, h -> s.sign(h, MessageDigest.getInstance("SHA-256").digest(msg)) }
            val verified = Signature.getInstance("SHA256withECDSA").run { initVerify(Ec.publicKey(identity.publicKey)); update(msg); verify(der) }
            if (!verified) throw IllegalStateException("TPM signature self-test failed")
            return keys to (device to identity)
        }
    }
}

internal class TpmDeviceKey(private val keys: TpmKeys, private val child: TpmChild, private val window: KeyWindow) : DeviceKey {
    override val publicKey: ByteArray get() = child.publicKey.copyOf()
    override val protection: KeyProtection get() = KeyProtection.TPM
    override fun authorize(windowMs: Long) = window.authorize(windowMs)
    override fun revoke() = window.revoke()

    override fun ecdh(peerPublicKey: ByteArray): ByteArray {
        window.check()
        Ec.xy(peerPublicKey) // a bad peer is the caller's error, not a reason to reopen the TPM
        return try {
            keys.use(child) { s, h -> s.zgen(h, peerPublicKey) }
        } catch (e: VultiException) {
            throw e
        } catch (e: Exception) {
            throw VultiException.DeviceKey(e.message ?: "TPM ECDH failed")
        }
    }
}

internal class TpmIdentityKey(private val keys: TpmKeys, private val child: TpmChild, private val seed: ByteArray) : IdentityKeyProvider {
    override fun publicKey(): ByteArray = child.publicKey.copyOf()
    override fun pqSeed(): ByteArray = seed.copyOf()
    override fun sign(message: ByteArray): ByteArray = try {
        keys.use(child) { s, h -> s.sign(h, MessageDigest.getInstance("SHA-256").digest(message)) }
    } catch (e: Exception) {
        throw VultiException.DeviceKey(e.message ?: "TPM sign failed")
    }
}
