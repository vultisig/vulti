// TPM 2.0 structures in their wire (marshalled, big-endian) form: the key
// templates and the few results Vulti reads. Pure; tested in TpmWireTest.
//
// The native side never sees these as C structs built by hand: TpmKeys hands
// the wire bytes to libtss2-mu (Tss2_MU_<TYPE>_Unmarshal) to fill ESAPI's
// structs, and marshals ESAPI's outputs back to wire bytes. So the C struct
// layouts (unions, padding) never have to be mirrored in Kotlin.
//
// Templates (TPM 2.0 Part 2 "Structures"; TCG "TPM 2.0 Provisioning
// Guidance" / "EK Credential Profile" for the storage primary):
//   primary  ECC P-256 storage key, the TCG standard SRK template:
//            fixedTPM|fixedParent|sensitiveDataOrigin|userWithAuth|noDA|
//            restricted|decrypt (0x00030472), nameAlg SHA-256, AES-128-CFB,
//            scheme NULL, kdf NULL, unique x = y = 32 zero bytes. Created
//            under the owner hierarchy with an empty auth, it is the same key
//            every time (same seed, same template), so it is never stored.
//   device   ECC P-256 decrypt key for ECDH_ZGen, not restricted:
//            fixedTPM|fixedParent|sensitiveDataOrigin|userWithAuth|noDA|
//            decrypt (0x00020472), symmetric NULL, scheme NULL (ZGen allows
//            NULL or ECDH), kdf NULL.
//   identity ECC P-256 signing key: ...|noDA|sign (0x00040472), scheme
//            ECDSA with SHA-256.
// Child keys have an empty auth value (the user check is KeyWindow's job:
// see KeyWindow.kt and TpmKeys.kt), and are fixedTPM: their private blobs are
// useless off this TPM.
package com.vulti.desktop.platform.linux

import java.io.ByteArrayOutputStream

object TpmWire {
    // TPM_ALG_ID
    const val ALG_AES = 0x0006
    const val ALG_SHA256 = 0x000B
    const val ALG_NULL = 0x0010
    const val ALG_ECDSA = 0x0018
    const val ALG_ECC = 0x0023
    const val ALG_CFB = 0x0043
    const val ECC_NIST_P256 = 0x0003

    // TPMA_OBJECT bits
    const val FIXED_TPM = 0x00000002
    const val FIXED_PARENT = 0x00000010
    const val SENSITIVE_DATA_ORIGIN = 0x00000020
    const val USER_WITH_AUTH = 0x00000040
    const val NO_DA = 0x00000400
    const val RESTRICTED = 0x00010000
    const val DECRYPT = 0x00020000
    const val SIGN = 0x00040000

    const val BASE = FIXED_TPM or FIXED_PARENT or SENSITIVE_DATA_ORIGIN or USER_WITH_AUTH or NO_DA
    const val PRIMARY_ATTRS = BASE or RESTRICTED or DECRYPT // 0x00030472
    const val DEVICE_ATTRS = BASE or DECRYPT // 0x00020472
    const val IDENTITY_ATTRS = BASE or SIGN // 0x00040472

    const val ST_HASHCHECK = 0x8024
    const val RH_NULL = 0x40000007

    class Writer {
        private val out = ByteArrayOutputStream()
        fun u16(v: Int) = apply { out.write(v ushr 8 and 0xff); out.write(v and 0xff) }
        fun u32(v: Int) = apply { u16(v ushr 16); u16(v and 0xffff) }
        fun raw(b: ByteArray) = apply { out.write(b) }
        fun tpm2b(b: ByteArray) = apply { require(b.size <= 0xffff); u16(b.size); raw(b) }
        fun bytes(): ByteArray = out.toByteArray()
    }

    class Reader(private val b: ByteArray, private var at: Int = 0) {
        fun u16(): Int {
            require(at + 2 <= b.size) { "short TPM structure" }
            return ((b[at].toInt() and 0xff) shl 8 or (b[at + 1].toInt() and 0xff)).also { at += 2 }
        }
        fun u32(): Int = (u16() shl 16) or u16()
        fun raw(n: Int): ByteArray {
            require(n >= 0 && at + n <= b.size) { "short TPM structure" }
            return b.copyOfRange(at, at + n).also { at += n }
        }
        fun tpm2b(): ByteArray = raw(u16())
        val remaining get() = b.size - at
    }

    /** TPM2B_PUBLIC for an ECC P-256 key. */
    fun eccPublic(attrs: Int, symmetricAes128Cfb: Boolean, scheme: Int, schemeHash: Int?, uniqueSize: Int): ByteArray {
        val t = Writer().u16(ALG_ECC).u16(ALG_SHA256).u32(attrs).tpm2b(ByteArray(0))
        if (symmetricAes128Cfb) t.u16(ALG_AES).u16(128).u16(ALG_CFB) else t.u16(ALG_NULL)
        t.u16(scheme)
        if (scheme != ALG_NULL) t.u16(schemeHash ?: ALG_SHA256)
        t.u16(ECC_NIST_P256)
        t.u16(ALG_NULL) // kdf
        t.tpm2b(ByteArray(uniqueSize)).tpm2b(ByteArray(uniqueSize))
        return Writer().tpm2b(t.bytes()).bytes()
    }

    fun primaryTemplate() = eccPublic(PRIMARY_ATTRS, true, ALG_NULL, null, 32)
    fun deviceTemplate() = eccPublic(DEVICE_ATTRS, false, ALG_NULL, null, 0)
    fun identityTemplate() = eccPublic(IDENTITY_ATTRS, false, ALG_ECDSA, ALG_SHA256, 0)

    /** TPM2B_SENSITIVE_CREATE with an empty auth value and no data. */
    fun emptySensitiveCreate(): ByteArray = Writer().tpm2b(Writer().tpm2b(ByteArray(0)).tpm2b(ByteArray(0)).bytes()).bytes()

    /** TPM2B_DATA, empty. */
    fun emptyData(): ByteArray = Writer().tpm2b(ByteArray(0)).bytes()

    /** TPML_PCR_SELECTION with no selections. */
    fun emptyPcrSelection(): ByteArray = Writer().u32(0).bytes()

    /** TPM2B_ECC_POINT from 32-byte big-endian coordinates. */
    fun eccPoint(x: ByteArray, y: ByteArray): ByteArray {
        require(x.size == 32 && y.size == 32)
        return Writer().tpm2b(Writer().tpm2b(x).tpm2b(y).bytes()).bytes()
    }

    /** TPM2B_DIGEST. */
    fun digest(d: ByteArray): ByteArray = Writer().tpm2b(d).bytes()

    /** TPMT_SIG_SCHEME TPM_ALG_NULL: use the key's own scheme (ECDSA/SHA-256). */
    fun nullSigScheme(): ByteArray = Writer().u16(ALG_NULL).bytes()

    /** TPMT_TK_HASHCHECK, the NULL ticket (allowed for a key that is not restricted). */
    fun nullHashcheck(): ByteArray = Writer().u16(ST_HASHCHECK).u32(RH_NULL).tpm2b(ByteArray(0)).bytes()

    /** The x and y of an ECC key from its TPM2B_PUBLIC. */
    fun publicXY(tpm2bPublic: ByteArray): Pair<ByteArray, ByteArray> {
        val outer = Reader(tpm2bPublic)
        val r = Reader(outer.tpm2b())
        require(r.u16() == ALG_ECC) { "not an ECC key" }
        r.u16() // nameAlg
        r.u32() // attributes
        r.tpm2b() // authPolicy
        if (r.u16() != ALG_NULL) { r.u16(); r.u16() } // symmetric: keyBits, mode
        if (r.u16() != ALG_NULL) r.u16() // scheme: hashAlg
        require(r.u16() == ECC_NIST_P256) { "not P-256" }
        if (r.u16() != ALG_NULL) r.u16() // kdf: hashAlg
        return r.tpm2b() to r.tpm2b()
    }

    /** The x-coordinate of a TPM2B_ECC_POINT (ECDH_ZGen's outPoint). */
    fun pointX(tpm2bEccPoint: ByteArray): ByteArray {
        val r = Reader(Reader(tpm2bEccPoint).tpm2b())
        val x = r.tpm2b()
        r.tpm2b()
        return x
    }

    /** r and s of a TPMT_SIGNATURE holding an ECDSA signature. */
    fun ecdsaRS(tpmtSignature: ByteArray): Pair<ByteArray, ByteArray> {
        val r = Reader(tpmtSignature)
        require(r.u16() == ALG_ECDSA) { "not an ECDSA signature" }
        r.u16() // hash
        return r.tpm2b() to r.tpm2b()
    }

    /** What Vulti stores for a child key: TPM2B_PUBLIC then TPM2B_PRIVATE, each with a u32 length. */
    fun packBlobs(pub: ByteArray, priv: ByteArray): ByteArray = Writer().u32(pub.size).raw(pub).u32(priv.size).raw(priv).bytes()

    fun unpackBlobs(b: ByteArray): Pair<ByteArray, ByteArray> {
        val r = Reader(b)
        val pub = r.raw(r.u32())
        val priv = r.raw(r.u32())
        require(r.remaining == 0) { "trailing bytes" }
        return pub to priv
    }
}
