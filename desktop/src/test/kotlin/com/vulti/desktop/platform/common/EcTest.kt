package com.vulti.desktop.platform.common

import uniffi.vulti_ffi.VultiException
import java.math.BigInteger
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class EcTest {
    private val rnd = SecureRandom()

    @Test fun x963RoundTripsThroughJavaKeys() {
        repeat(20) {
            val kp = Ec.generate()
            val x = Ec.x963(kp.public as ECPublicKey)
            assertEquals(65, x.size)
            assertEquals(4, x[0].toInt())
            val back = Ec.publicKey(x) as ECPublicKey
            assertEquals((kp.public as ECPublicKey).w, back.w)
        }
    }

    @Test fun rejectsPointsOffTheCurve() {
        val x = Ec.x963(Ec.generate().public as ECPublicKey)
        x[64] = (x[64].toInt() xor 1).toByte()
        assertFailsWith<VultiException.DeviceKey> { Ec.xy(x) }
        assertFailsWith<VultiException.DeviceKey> { Ec.xy(ByteArray(65)) }
        assertFailsWith<VultiException.DeviceKey> { Ec.xy(ByteArray(33)) }
    }

    @Test fun fixedAndPadKeepLeadingZeros() {
        assertContentEquals(ByteArray(31) + byteArrayOf(1), Ec.fixed(BigInteger.ONE))
        // BigInteger adds a sign byte for a high first bit: still 32 bytes.
        val high = BigInteger(1, ByteArray(32) { 0xff.toByte() })
        assertContentEquals(ByteArray(32) { 0xff.toByte() }, Ec.fixed(high))
        assertContentEquals(ByteArray(30) + byteArrayOf(1, 2), Ec.pad(byteArrayOf(1, 2)))
        assertContentEquals(ByteArray(31) + byteArrayOf(7), Ec.pad(byteArrayOf(0, 0) + ByteArray(31) + byteArrayOf(7)))
        assertFailsWith<IllegalArgumentException> { Ec.pad(ByteArray(33) { 1 }) }
    }

    @Test fun bcryptBlobRoundTrip() {
        val pub = Ec.x963(Ec.generate().public as ECPublicKey)
        val blob = Ec.x963ToBcryptBlob(pub, Ec.BCRYPT_ECDH_PUBLIC_P256_MAGIC)
        assertEquals(72, blob.size)
        // "ECK1" little-endian, then cbKey = 32 little-endian.
        assertContentEquals(byteArrayOf(0x45, 0x43, 0x4B, 0x31, 32, 0, 0, 0), blob.copyOfRange(0, 8))
        assertContentEquals(pub.copyOfRange(1, 33), blob.copyOfRange(8, 40))
        assertContentEquals(pub.copyOfRange(33, 65), blob.copyOfRange(40, 72))
        assertContentEquals(pub, Ec.bcryptBlobToX963(blob))
        val ecs1 = Ec.x963ToBcryptBlob(pub, Ec.BCRYPT_ECDSA_PUBLIC_P256_MAGIC)
        assertContentEquals(byteArrayOf(0x45, 0x43, 0x53, 0x31), ecs1.copyOfRange(0, 4))
        assertContentEquals(pub, Ec.bcryptBlobToX963(ecs1))
        assertFailsWith<IllegalArgumentException> { Ec.bcryptBlobToX963(Ec.le32(0x12345678) + blob.copyOfRange(4, 72)) }
    }

    /** CNG's BCRYPT_KDF_RAW_SECRET gives the x-coordinate little-endian; the core wants it big-endian, as java.security's ECDH. */
    @Test fun rawSecretLittleEndianToBigEndian() {
        val javaX = Ec.ecdh(Ec.generate().private, Ec.x963(Ec.generate().public as ECPublicKey))
        assertContentEquals(javaX, Ec.rawSecretLittleToBig(javaX.reversedArray()))
    }

    @Test fun derFromRawVerifiesWithJava() {
        repeat(50) {
            val kp = Ec.generate()
            val msg = ByteArray(40).also { rnd.nextBytes(it) }
            val der = Signature.getInstance("SHA256withECDSA").run { initSign(kp.private); update(msg); sign() }
            val raw = Ec.derToRaw(der)
            assertEquals(64, raw.size)
            // Java emits minimal DER, so the round trip is exact.
            assertContentEquals(der, Ec.rawToDer(raw))
            assertTrue(Signature.getInstance("SHA256withECDSA").run { initVerify(kp.public); update(msg); verify(Ec.rawToDer(raw)) })
        }
    }

    @Test fun derEdgeCases() {
        // r with its high bit set needs a 0x00 sign byte; s with leading zeros is shortened.
        val r = ByteArray(32) { 0x80.toByte() }
        val s = ByteArray(32).also { it[31] = 5 }
        val der = Ec.rawToDer(r + s)
        assertEquals(0x30, der[0].toInt())
        assertEquals(der.size - 2, der[1].toInt())
        assertContentEquals(byteArrayOf(0x02, 33, 0), der.copyOfRange(2, 5))
        assertContentEquals(byteArrayOf(0x02, 1, 5), der.copyOfRange(der.size - 3, der.size))
        assertContentEquals(r + s, Ec.derToRaw(der))
        assertFailsWith<IllegalArgumentException> { Ec.rawToDer(ByteArray(63)) }
    }
}
