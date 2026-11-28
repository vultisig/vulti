// JNA declarations for the Win32 / CNG / WinRT calls jna-platform does not
// cover (or covers with awkward types). Loaded lazily: declaring them is
// harmless on any OS; calling them needs Windows 10 1803+ x64.
package com.vulti.desktop.platform.windows

import com.sun.jna.Function
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import java.util.UUID

/** ncrypt.dll. Handles (NCRYPT_PROV_HANDLE, NCRYPT_KEY_HANDLE, NCRYPT_SECRET_HANDLE) are ULONG_PTR, passed as Pointer. */
internal interface NCrypt : Library {
    fun NCryptOpenStorageProvider(phProvider: PointerByReference, pszProviderName: WString, dwFlags: Int): Int
    fun NCryptOpenKey(hProvider: Pointer, phKey: PointerByReference, pszKeyName: WString, dwLegacyKeySpec: Int, dwFlags: Int): Int
    fun NCryptCreatePersistedKey(hProvider: Pointer, phKey: PointerByReference, pszAlgId: WString, pszKeyName: WString?, dwLegacyKeySpec: Int, dwFlags: Int): Int
    fun NCryptSetProperty(hObject: Pointer, pszProperty: WString, pbInput: ByteArray, cbInput: Int, dwFlags: Int): Int
    fun NCryptFinalizeKey(hKey: Pointer, dwFlags: Int): Int
    fun NCryptExportKey(hKey: Pointer, hExportKey: Pointer?, pszBlobType: WString, pParameterList: Pointer?, pbOutput: ByteArray?, cbOutput: Int, pcbResult: IntByReference, dwFlags: Int): Int
    fun NCryptImportKey(hProvider: Pointer, hImportKey: Pointer?, pszBlobType: WString, pParameterList: Pointer?, phKey: PointerByReference, pbData: ByteArray, cbData: Int, dwFlags: Int): Int
    fun NCryptSecretAgreement(hPrivKey: Pointer, hPubKey: Pointer, phAgreedSecret: PointerByReference, dwFlags: Int): Int
    fun NCryptDeriveKey(hSharedSecret: Pointer, pwszKDF: WString, pParameterList: Pointer?, pbDerivedKey: ByteArray?, cbDerivedKey: Int, pcbResult: IntByReference, dwFlags: Int): Int
    fun NCryptSignHash(hKey: Pointer, pPaddingInfo: Pointer?, pbHashValue: ByteArray, cbHashValue: Int, pbSignature: ByteArray?, cbSignature: Int, pcbResult: IntByReference, dwFlags: Int): Int
    fun NCryptDeleteKey(hKey: Pointer, dwFlags: Int): Int
    fun NCryptFreeObject(hObject: Pointer): Int

    companion object {
        val INSTANCE: NCrypt by lazy { Native.load("ncrypt", NCrypt::class.java) }

        const val NCRYPT_SILENT_FLAG = 0x40
        const val NCRYPT_OVERWRITE_KEY_FLAG = 0x80

        const val NTE_BAD_KEYSET = 0x80090016.toInt()
        const val NTE_NO_KEY = 0x8009000D.toInt()
        const val NTE_NOT_FOUND = 0x80090011.toInt()
        const val NTE_EXISTS = 0x8009000F.toInt()

        const val MS_PLATFORM_CRYPTO_PROVIDER = "Microsoft Platform Crypto Provider"
        const val MS_KEY_STORAGE_PROVIDER = "Microsoft Software Key Storage Provider"
        const val ECDH_P256 = "ECDH_P256"
        const val ECDSA_P256 = "ECDSA_P256"
        const val BCRYPT_ECCPUBLIC_BLOB = "ECCPUBLICBLOB"
        const val BCRYPT_KDF_RAW_SECRET = "TRUNCATE"
        const val NCRYPT_EXPORT_POLICY_PROPERTY = "Export Policy"
    }
}

/** combase.dll: WinRT activation and HSTRINGs. */
internal interface Combase : Library {
    fun RoInitialize(initType: Int): Int
    fun WindowsCreateString(sourceString: WString, length: Int, string: PointerByReference): Int
    fun WindowsDeleteString(string: Pointer?): Int
    fun RoGetActivationFactory(activatableClassId: Pointer, iid: Pointer, factory: PointerByReference): Int

    companion object {
        val INSTANCE: Combase by lazy { Native.load("combase", Combase::class.java) }
        const val RO_INIT_MULTITHREADED = 1
        const val RPC_E_CHANGED_MODE = 0x80010106.toInt()
    }
}

/** Security descriptors from SDDL, and owner lookups on an open handle (advapi32). */
internal interface Sec : Library {
    fun ConvertStringSecurityDescriptorToSecurityDescriptorW(sddl: WString, revision: Int, sd: PointerByReference, size: IntByReference?): Boolean
    fun GetSecurityDescriptorDacl(sd: Pointer, present: IntByReference, dacl: PointerByReference, defaulted: IntByReference): Boolean
    fun SetNamedSecurityInfoW(name: WString, objectType: Int, info: Int, owner: Pointer?, group: Pointer?, dacl: Pointer?, sacl: Pointer?): Int
    fun GetSecurityInfo(handle: Pointer, objectType: Int, info: Int, owner: PointerByReference?, group: PointerByReference?, dacl: PointerByReference?, sacl: PointerByReference?, sd: PointerByReference): Int
    fun ConvertSidToStringSidW(sid: Pointer, out: PointerByReference): Boolean

    companion object {
        val INSTANCE: Sec by lazy { Native.load("advapi32", Sec::class.java) }
        const val SE_FILE_OBJECT = 1
        const val OWNER_SECURITY_INFORMATION = 1
        const val DACL_SECURITY_INFORMATION = 4
        const val PROTECTED_DACL_SECURITY_INFORMATION = 0x80000000.toInt()
    }
}

internal interface Kernel32Extra : Library {
    fun CreateFileW(name: WString, access: Int, share: Int, security: Pointer?, disposition: Int, flags: Int, template: Pointer?): Pointer
    fun CloseHandle(h: Pointer): Boolean
    fun LocalFree(p: Pointer?): Pointer?

    companion object {
        val INSTANCE: Kernel32Extra by lazy { Native.load("kernel32", Kernel32Extra::class.java) }
        const val READ_CONTROL = 0x00020000
        const val FILE_SHARE_ALL = 0x1 or 0x2 or 0x4
        const val OPEN_EXISTING = 3
        const val FILE_FLAG_BACKUP_SEMANTICS = 0x02000000
        const val FILE_FLAG_OPEN_REPARSE_POINT = 0x00200000
    }
}

/** netapi32: an account's full name. */
internal interface NetApi : Library {
    fun NetUserGetInfo(server: WString?, user: WString, level: Int, buf: PointerByReference): Int
    fun NetApiBufferFree(buf: Pointer): Int

    companion object {
        val INSTANCE: NetApi by lazy { Native.load("netapi32", NetApi::class.java) }
    }
}

internal interface User32Extra : Library {
    fun RegisterSuspendResumeNotification(recipient: Pointer, flags: Int): Pointer?
    fun UnregisterSuspendResumeNotification(handle: Pointer): Boolean
    fun GetForegroundWindow(): Pointer?

    companion object {
        val INSTANCE: User32Extra by lazy { Native.load("user32", User32Extra::class.java) }
        const val DEVICE_NOTIFY_WINDOW_HANDLE = 0
    }
}

/** Calls into COM / WinRT objects through their vtables. */
internal object Com {
    fun call(obj: Pointer, index: Int, vararg args: Any?): Int {
        val vtbl = obj.getPointer(0)
        val fn = Function.getFunction(vtbl.getPointer(index.toLong() * Native.POINTER_SIZE))
        return fn.invokeInt(arrayOf<Any?>(obj, *args))
    }

    fun release(obj: Pointer?) { if (obj != null) call(obj, 2) }

    fun queryInterface(obj: Pointer, iid: UUID): Pointer? {
        val out = PointerByReference()
        return if (call(obj, 0, guid(iid), out) >= 0) out.value else null
    }

    /** A REFIID: the GUID struct in native memory. */
    fun guid(u: UUID): Memory = Memory(16).apply { write(0, WinRtGuid.memoryLayout(u), 0, 16) }

    fun check(hr: Int, what: String) {
        if (hr < 0) throw WinError(what, hr)
    }
}

/** A failed Win32 / COM call. The message carries only the call's name and its status code. */
internal class WinError(what: String, val code: Int) : Exception("$what failed: 0x%08x".format(code))
