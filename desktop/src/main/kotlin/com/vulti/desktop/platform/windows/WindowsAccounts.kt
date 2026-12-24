// Accounts on Windows for the folder shared between accounts
// (docs/APP-PROTOCOL.md "Mac accounts: the shared folder", here
// C:\Users\Public\Vulti).
//
// Ids: the contract's numeric id is the RID (last sub-authority) of the
// account's SID. A RID is unique only within one domain (or one machine), so
// ids are only ever compared within the CURRENT user's SID prefix: ownerOf
// returns null for a file whose owner is in another domain or machine, and
// name(uid) resolves only "<our prefix>-<uid>". Otherwise a domain account
// with RID 1001 would pass for the local account 1001. Consequence: on a
// domain-joined PC, a domain account and a local account cannot share with
// each other (they see each other's files as untrusted). Safe, but a
// limitation; full SIDs in the protocol would lift it.
//
// Rights (SDDL, pure in WinSddl and tested):
//   folder: SYSTEM, Administrators: full control. BUILTIN\Users: list,
//           traverse, read attributes, create files, create folders, on the
//           folder itself; NOT delete-child, so another account cannot
//           delete or rename files it does not own. The creating account:
//           full control (so delete-child) on folders two levels down,
//           inbox/<mark>/ and shares/<uid>/, whose contents it manages (it
//           deletes members' saves and .seen files); on the root, people/,
//           shares/ and inbox/ it gets Users' rights plus DELETE and
//           WRITE_DAC, so nobody deletes another account's card or folder.
//           Inherited by new children: CREATOR OWNER full, Users read.
//   file:   SYSTEM, Administrators, the owner: full; Users: read.
// The owner of a file is whoever created it (non-elevated: the user's own
// SID). Changing a file's owner to someone else needs SeRestorePrivilege,
// i.e. an administrator, who is outside the threat model anyway.
//
// Unverified here (written on a Mac): every Win32 call in this file.
package com.vulti.desktop.platform.windows

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.platform.win32.Advapi32
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import com.vulti.desktop.platform.Accounts
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.SecureRandom

/** SID strings. Pure. */
object WinSid {
    /** "S-1-5-21-a-b-c-1001" to ("S-1-5-21-a-b-c", 1001), or null if it is not S-1-...-<rid>. */
    fun split(sid: String): Pair<String, Long>? {
        val m = Regex("^(S-1-\\d+(?:-\\d+)+)-(\\d+)$").matchEntire(sid.trim().uppercase()) ?: return null
        val rid = m.groupValues[2].toLongOrNull()?.takeIf { it in 0..0xffffffffL } ?: return null
        return m.groupValues[1] to rid
    }

    fun valid(sid: String) = Regex("^S-1-\\d+(-\\d+)+$").matches(sid)
}

/** SDDL for the shared area. Pure. */
object WinSddl {
    // Users on the folder itself: FILE_LIST_DIRECTORY 0x1 | FILE_ADD_FILE 0x2 | FILE_ADD_SUBDIRECTORY 0x4 |
    // FILE_READ_EA 0x8 | FILE_TRAVERSE 0x20 | FILE_READ_ATTRIBUTES 0x80 | READ_CONTROL 0x20000 |
    // SYNCHRONIZE 0x100000. No FILE_DELETE_CHILD (0x40), no DELETE.
    const val USERS_FOLDER_RIGHTS = 0x1200AF

    // The creating account on a folder whose entries others own (the root,
    // people/, shares/, inbox/): what Users have, plus DELETE (of the folder
    // itself), FILE_WRITE_ATTRIBUTES 0x100 and WRITE_DAC 0x40000. No
    // FILE_DELETE_CHILD: it cannot delete other accounts' cards or folders.
    const val CREATOR_KEEP_RIGHTS = USERS_FOLDER_RIGHTS or 0x10000 or 0x100 or 0x40000

    /**
     * [creatorDeletesChildren]: the creating account may delete any entry in
     * the folder (FA, which includes FILE_DELETE_CHILD 0x40). True for the
     * folders whose contents the creator manages: inbox/<mark>/ (the owner
     * takes members' saves in and deletes them) and shares/<uid>/ (the owner
     * deletes the member's .seen and the folder on Remove). Other accounts
     * never get delete-child, anywhere.
     */
    fun folder(ownerSid: String, creatorDeletesChildren: Boolean = true): String {
        require(WinSid.valid(ownerSid)) { "bad SID" }
        val creator = if (creatorDeletesChildren) "FA" else "0x%x".format(CREATOR_KEEP_RIGHTS)
        return "D:P" +
            "(A;OICI;FA;;;SY)" +
            "(A;OICI;FA;;;BA)" +
            "(A;;$creator;;;$ownerSid)" +
            "(A;OICIIO;FA;;;CO)" +
            "(A;;0x%x;;;BU)".format(USERS_FOLDER_RIGHTS) +
            "(A;OICIIO;FR;;;BU)"
    }

    /**
     * Which shared folders give their creator delete-child: those two or more
     * levels below the shared root (inbox/<mark>/, shares/<uid>/), not the
     * root or its top-level folders (people/, shares/, inbox/), where each
     * entry belongs to the account that made it. Outside the root: true.
     */
    fun creatorDeletesChildren(root: java.nio.file.Path?, dir: java.nio.file.Path): Boolean {
        if (root == null) return true
        val r = root.toAbsolutePath().normalize()
        val d = dir.toAbsolutePath().normalize()
        if (!d.startsWith(r)) return true
        return r.relativize(d).nameCount >= 2 && d != r
    }

    fun file(ownerSid: String): String {
        require(WinSid.valid(ownerSid)) { "bad SID" }
        return "D:P(A;;FA;;;SY)(A;;FA;;;BA)(A;;FA;;;$ownerSid)(A;;FR;;;BU)"
    }
}

internal class WindowsAccounts(private val sharedRoot: Path? = null) : Accounts {
    /** This user's SID string, from the process token. */
    private val currentSid: String by lazy {
        val token = WinNT.HANDLEByReference()
        check(Advapi32.INSTANCE.OpenProcessToken(Kernel32.INSTANCE.GetCurrentProcess(), WinNT.TOKEN_QUERY, token)) { "OpenProcessToken" }
        try {
            Advapi32Util.getTokenAccount(token.value).sidString
        } finally {
            Kernel32.INSTANCE.CloseHandle(token.value)
        }
    }

    private val prefixAndRid: Pair<String, Long> by lazy {
        WinSid.split(currentSid) ?: throw IllegalStateException("unexpected SID form")
    }

    override val currentUid: Long get() = prefixAndRid.second

    override fun name(uid: Long): String? = try {
        val account = Advapi32Util.getAccountBySid("${prefixAndRid.first}-$uid")
        if (account.accountType != WinNT.SID_NAME_USE.SidTypeUser) {
            null
        } else {
            fullName(account.name)?.takeIf { it.isNotBlank() } ?: account.name
        }
    } catch (e: Exception) {
        null
    }

    /** USER_INFO_10.usri10_full_name for a local account, or null. */
    private fun fullName(user: String): String? = try {
        val buf = PointerByReference()
        if (NetApi.INSTANCE.NetUserGetInfo(null, WString(user), 10, buf) != 0) {
            null
        } else {
            try {
                // USER_INFO_10 { LPWSTR name, comment, usr_comment, full_name; }
                buf.value.getPointer(3L * Native.POINTER_SIZE)?.getWideString(0)
            } finally {
                NetApi.INSTANCE.NetApiBufferFree(buf.value)
            }
        }
    } catch (e: Exception) {
        null
    }

    /** The owner SID of [path] itself (a link or junction is not followed), as a string. */
    fun ownerSid(path: Path): String? {
        val k = Kernel32Extra.INSTANCE
        val h = k.CreateFileW(WString(path.toAbsolutePath().toString()), Kernel32Extra.READ_CONTROL, Kernel32Extra.FILE_SHARE_ALL, null,
            Kernel32Extra.OPEN_EXISTING, Kernel32Extra.FILE_FLAG_BACKUP_SEMANTICS or Kernel32Extra.FILE_FLAG_OPEN_REPARSE_POINT, null)
        if (Pointer.nativeValue(h) == -1L || Pointer.nativeValue(h) == 0L) return null
        try {
            val owner = PointerByReference()
            val sd = PointerByReference()
            if (Sec.INSTANCE.GetSecurityInfo(h, Sec.SE_FILE_OBJECT, Sec.OWNER_SECURITY_INFORMATION, owner, null, null, null, sd) != 0) return null
            try {
                val str = PointerByReference()
                if (owner.value == null || !Sec.INSTANCE.ConvertSidToStringSidW(owner.value, str)) return null
                try { return str.value.getWideString(0) } finally { k.LocalFree(str.value) }
            } finally {
                k.LocalFree(sd.value)
            }
        } finally {
            k.CloseHandle(h)
        }
    }

    override fun ownerOf(path: Path): Long? = try {
        val (prefix, rid) = WinSid.split(ownerSid(path) ?: return null) ?: return null
        if (prefix == prefixAndRid.first) rid else null
    } catch (e: Exception) {
        null
    }

    private fun setDacl(path: Path, sddl: String) {
        val sd = PointerByReference()
        check(Sec.INSTANCE.ConvertStringSecurityDescriptorToSecurityDescriptorW(WString(sddl), 1, sd, null)) { "bad SDDL" }
        try {
            val present = IntByReference()
            val dacl = PointerByReference()
            val defaulted = IntByReference()
            check(Sec.INSTANCE.GetSecurityDescriptorDacl(sd.value, present, dacl, defaulted) && present.value != 0) { "no DACL" }
            val rc = Sec.INSTANCE.SetNamedSecurityInfoW(WString(path.toAbsolutePath().toString()), Sec.SE_FILE_OBJECT,
                Sec.DACL_SECURITY_INFORMATION or Sec.PROTECTED_DACL_SECURITY_INFORMATION, null, null, dacl.value, null)
            if (rc != 0) throw WinError("SetNamedSecurityInfo", rc)
        } finally {
            Kernel32Extra.INSTANCE.LocalFree(sd.value)
        }
    }

    override fun makeSharedDir(path: Path) {
        if (Files.isSymbolicLink(path)) throw java.io.IOException("shared folder is a link")
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            // Missing parents inside the shared area get the same rights.
            path.parent?.let { if (!Files.exists(it, LinkOption.NOFOLLOW_LINKS)) makeSharedDir(it) }
            try { Files.createDirectory(path) } catch (e: java.nio.file.FileAlreadyExistsException) {}
        }
        // Only the folder's owner can (and should) set its rights; another
        // account's folder is used as it is.
        if (ownerSid(path) == currentSid) {
            setDacl(path, WinSddl.folder(currentSid, WinSddl.creatorDeletesChildren(sharedRoot, path)))
        }
    }

    override fun makeSharedFile(path: Path, data: ByteArray) {
        val tmp = path.resolveSibling(".${path.fileName}.${java.lang.Long.toHexString(SecureRandom().nextLong())}.tmp")
        try {
            Files.write(tmp, data, java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE)
            setDacl(tmp, WinSddl.file(currentSid))
            Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

}
