// P-256 encodings shared by the Windows and Linux key code. Pure functions,
// unit-tested against java.security (src/test/.../common/EcTest.kt).
//
// - X9.63 uncompressed: 0x04 | X (32, big-endian) | Y (32, big-endian).
// - BCRYPT_ECCPUBLIC_BLOB (Windows CNG): BCRYPT_ECCKEY_BLOB { ULONG dwMagic;
//   ULONG cbKey; } in little-endian, then X and Y, each cbKey bytes,
//   big-endian. P-256 ECDH public magic "ECK1" (0x314B4345), ECDSA "ECS1"
//   (0x31534345).
// - ECDSA signatures: CNG and the TPM give r and s as fixed-size big-endian
//   integers; the core wants DER: SEQUENCE { INTEGER r, INTEGER s }.
package com.vulti.desktop.platform.common

import uniffi.vulti_ffi.VultiException
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import javax.crypto.KeyAgreement

object Ec {
    const val BCRYPT_ECDH_PUBLIC_P256_MAGIC = 0x314B4345
    const val BCRYPT_ECDSA_PUBLIC_P256_MAGIC = 0x31534345

    val p256: ECParameterSpec = AlgorithmParameters.getInstance("EC")
        .apply { init(ECGenParameterSpec("secp256r1")) }
        .getParameterSpec(ECParameterSpec::class.java)

    /** [n] as exactly [size] big-endian bytes (n must fit). */
    fun fixed(n: BigInteger, size: Int = 32): ByteArray {
        require(n.signum() >= 0) { "negative" }
        val raw = n.toByteArray()
        var start = 0
        while (start < raw.size - 1 && raw[start] == 0.toByte()) start++
        val len = raw.size - start
        require(len <= size) { "integer too large" }
        return ByteArray(size).also { raw.copyInto(it, size - len, start, raw.size) }
    }

    /** Left-pads (or rejects) a big-endian integer to [size] bytes. */
    fun pad(bytes: ByteArray, size: Int = 32): ByteArray {
        var start = 0
        while (bytes.size - start > size && bytes[start] == 0.toByte()) start++
        require(bytes.size - start <= size) { "integer too large" }
        return ByteArray(size).also { bytes.copyInto(it, size - (bytes.size - start), start, bytes.size) }
    }

    fun x963(x: ByteArray, y: ByteArray): ByteArray = byteArrayOf(4) + pad(x) + pad(y)

    fun x963(pub: ECPublicKey): ByteArray = x963(fixed(pub.w.affineX), fixed(pub.w.affineY))

    /** Splits and checks an X9.63 P-256 point (on the curve). Throws DeviceKey on anything else. */
    fun xy(x963: ByteArray): Pair<ByteArray, ByteArray> {
        if (x963.size != 65 || x963[0] != 4.toByte()) throw VultiException.DeviceKey("bad peer key")
        val x = x963.copyOfRange(1, 33)
        val y = x963.copyOfRange(33, 65)
        if (!onCurve(BigInteger(1, x), BigInteger(1, y))) throw VultiException.DeviceKey("bad peer key")
        return x to y
    }

    /** y^2 = x^3 - 3x + b mod p, with 0 <= x, y < p. */
    fun onCurve(x: BigInteger, y: BigInteger): Boolean {
        val p = (p256.curve.field as java.security.spec.ECFieldFp).p
        if (x.signum() < 0 || y.signum() < 0 || x >= p || y >= p) return false
        val a = p256.curve.a
        val b = p256.curve.b
        return y.multiply(y).mod(p) == x.pow(3).add(a.multiply(x)).add(b).mod(p)
    }

    fun publicKey(x963: ByteArray): PublicKey {
        val (x, y) = xy(x963)
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(BigInteger(1, x), BigInteger(1, y)), p256))
    }

    fun privateKey(scalar: ByteArray): PrivateKey =
        KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(BigInteger(1, scalar), p256))

    fun generate(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    /** The raw private scalar of a software key, 32 bytes. Caller zeroizes. */
    fun scalar(key: PrivateKey): ByteArray = fixed((key as java.security.interfaces.ECPrivateKey).s)

    /** Software ECDH: the 32-byte big-endian x-coordinate of d·Q (what the core expects). */
    fun ecdh(private: PrivateKey, peerX963: ByteArray): ByteArray =
        KeyAgreement.getInstance("ECDH").run { init(private); doPhase(publicKey(peerX963), true); generateSecret() }

    // ---- Windows CNG public blobs ----

    fun x963ToBcryptBlob(x963: ByteArray, magic: Int): ByteArray {
        val (x, y) = xy(x963)
        return le32(magic) + le32(32) + x + y
    }

    fun bcryptBlobToX963(blob: ByteArray): ByteArray {
        require(blob.size >= 8) { "short CNG blob" }
        val magic = readLe32(blob, 0)
        val cb = readLe32(blob, 4)
        require(magic == BCRYPT_ECDH_PUBLIC_P256_MAGIC || magic == BCRYPT_ECDSA_PUBLIC_P256_MAGIC) { "not a P-256 public blob" }
        require(cb == 32 && blob.size >= 8 + 64) { "bad CNG blob size" }
        return byteArrayOf(4) + blob.copyOfRange(8, 40) + blob.copyOfRange(40, 72)
    }

    fun le32(v: Int) = byteArrayOf(v.toByte(), (v ushr 8).toByte(), (v ushr 16).toByte(), (v ushr 24).toByte())

    fun readLe32(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xff) or ((b[at + 1].toInt() and 0xff) shl 8) or
            ((b[at + 2].toInt() and 0xff) shl 16) or ((b[at + 3].toInt() and 0xff) shl 24)

    /**
     * CNG's BCRYPT_KDF_RAW_SECRET returns the shared secret's x-coordinate in
     * LITTLE-endian byte order (documented for NCryptDeriveKey /
     * BCryptDeriveKey: "the raw secret ... is returned in little-endian
     * format"). The core needs big-endian, the SEC1 / CryptoKit / Java
     * convention, so the bytes are reversed. EcTest checks the conversion
     * against a java.security agreement, and the Windows key self-test checks
     * it against the real provider at key creation (WindowsKeys.selfTest).
     */
    fun rawSecretLittleToBig(raw: ByteArray): ByteArray {
        require(raw.size == 32) { "raw secret must be 32 bytes" }
        return raw.reversedArray()
    }

    // ---- DER ----

    /** r || s (64 bytes) to DER SEQUENCE { INTEGER r, INTEGER s }. */
    fun rawToDer(rs: ByteArray): ByteArray {
        require(rs.size == 64) { "raw signature must be 64 bytes" }
        return rsToDer(rs.copyOfRange(0, 32), rs.copyOfRange(32, 64))
    }

    fun rsToDer(r: ByteArray, s: ByteArray): ByteArray {
        val ri = derInt(r)
        val si = derInt(s)
        val body = ri + si
        require(body.size < 128) { "signature too long" }
        return byteArrayOf(0x30, body.size.toByte()) + body
    }

    private fun derInt(v: ByteArray): ByteArray {
        var start = 0
        while (start < v.size - 1 && v[start] == 0.toByte()) start++
        var mag = v.copyOfRange(start, v.size)
        if (mag.isEmpty()) mag = byteArrayOf(0)
        if (mag[0].toInt() and 0x80 != 0) mag = byteArrayOf(0) + mag
        return byteArrayOf(0x02, mag.size.toByte()) + mag
    }

    /** DER back to r || s, for tests and checks. */
    fun derToRaw(der: ByteArray): ByteArray {
        require(der.size >= 8 && der[0] == 0x30.toByte() && der[1].toInt() == der.size - 2) { "bad DER" }
        var i = 2
        fun int(): ByteArray {
            require(der[i] == 0x02.toByte()) { "bad DER" }
            val n = der[i + 1].toInt()
            val v = der.copyOfRange(i + 2, i + 2 + n)
            i += 2 + n
            return pad(v)
        }
        val r = int()
        val s = int()
        require(i == der.size) { "bad DER" }
        return r + s
    }
}

/** Overwrites a buffer that held a secret. */
fun ByteArray.wipe() = java.util.Arrays.fill(this, 0)
