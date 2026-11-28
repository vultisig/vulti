// GUIDs for WinRT calls made through JNA. Pure; tested in WinRtGuidTest.
//
// A parameterized interface such as IAsyncOperation<UserConsentVerificationResult>
// has no IID in any header: WinRT derives it from the type's signature
// string (Windows Runtime type system, "Guid generation for parameterized
// types"): SHA-1 over the namespace GUID 11f47ad5-7b73-42c0-abae-878b1e16adee
// (big-endian bytes) followed by the UTF-8 signature, first 16 bytes, with
// the RFC 4122 version 5 and variant bits set, read as a big-endian GUID.
// The tests check the algorithm against IIDs published in the Windows SDK
// headers (IIterable<HSTRING>, IAsyncOperation<boolean>).
package com.vulti.desktop.platform.windows

import java.security.MessageDigest
import java.util.UUID

object WinRtGuid {
    private val NAMESPACE: UUID = UUID.fromString("11f47ad5-7b73-42c0-abae-878b1e16adee")

    /** IAsyncOperation`1. */
    val IASYNC_OPERATION: UUID = UUID.fromString("9fc2b0bb-e446-44e2-aa61-9cab8f636af2")
    /** IAsyncInfo. */
    val IASYNC_INFO: UUID = UUID.fromString("00000036-0000-0000-c000-000000000046")
    /** Windows.Security.Credentials.UI.IUserConsentVerifierStatics. */
    val IUSER_CONSENT_VERIFIER_STATICS: UUID = UUID.fromString("af4f3f91-564c-4ddc-b8b8-973447627c8c")
    /** IUserConsentVerifierInterop (UserConsentVerifierInterop.h, Windows 10 SDK 10.0.22000+). */
    val IUSER_CONSENT_VERIFIER_INTEROP: UUID = UUID.fromString("39e050c3-4e74-441a-8dc0-b81104df949c")

    const val RESULT_ENUM = "Windows.Security.Credentials.UI.UserConsentVerificationResult"
    const val AVAILABILITY_ENUM = "Windows.Security.Credentials.UI.UserConsentVerifierAvailability"

    fun signature(guid: UUID) = "{$guid}".lowercase()

    /** The IID of a parameterized type from its WinRT signature string. */
    fun parameterized(signature: String): UUID {
        val sha = MessageDigest.getInstance("SHA-1")
        sha.update(bigEndian(NAMESPACE))
        sha.update(signature.toByteArray(Charsets.UTF_8))
        val h = sha.digest().copyOf(16)
        h[6] = ((h[6].toInt() and 0x0f) or 0x50).toByte()
        h[8] = ((h[8].toInt() and 0x3f) or 0x80).toByte()
        return fromBigEndian(h)
    }

    /** pinterface({IAsyncOperation`1};enum(<name>;i4)): the IID of IAsyncOperation<that Int32 enum>. */
    fun asyncOperationOfEnum(enumName: String): UUID =
        parameterized("pinterface(${signature(IASYNC_OPERATION)};enum($enumName;i4))")

    fun bigEndian(u: UUID): ByteArray = ByteArray(16).also { b ->
        for (i in 0 until 8) b[i] = (u.mostSignificantBits ushr (56 - 8 * i)).toByte()
        for (i in 0 until 8) b[8 + i] = (u.leastSignificantBits ushr (56 - 8 * i)).toByte()
    }

    fun fromBigEndian(b: ByteArray): UUID {
        var hi = 0L
        var lo = 0L
        for (i in 0 until 8) hi = (hi shl 8) or (b[i].toLong() and 0xff)
        for (i in 0 until 8) lo = (lo shl 8) or (b[8 + i].toLong() and 0xff)
        return UUID(hi, lo)
    }

    /** The in-memory GUID struct (Data1 u32 LE, Data2 u16 LE, Data3 u16 LE, Data4 8 bytes), as a REFIID points to. */
    fun memoryLayout(u: UUID): ByteArray {
        val be = bigEndian(u)
        return byteArrayOf(be[3], be[2], be[1], be[0], be[5], be[4], be[7], be[6]) + be.copyOfRange(8, 16)
    }
}
