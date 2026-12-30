// Accounts on Linux for the folder shared between accounts
// (docs/APP-PROTOCOL.md "Mac accounts: the shared folder"), here
// /var/lib/vulti/shared, created 1777 root:root by the package
// (desktop/packaging/linux/postinst). As on the Mac: folders 0777, files
// 0644, set explicitly after creating them; trust comes only from the
// owner uid (lstat, links not followed).
package com.vulti.desktop.platform.linux

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import com.vulti.desktop.platform.Accounts
import com.vulti.desktop.platform.common.OwnerFiles
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermissions

/** /etc/passwd lines and GECOS. Pure. */
object Passwd {
    /** (name, full name or null) for [uid] in passwd-format [text]. */
    fun lookup(text: String, uid: Long): Pair<String, String?>? {
        for (line in text.lineSequence()) {
            val f = line.split(':')
            if (f.size < 7 || f[2].toLongOrNull() != uid) continue
            return f[0] to fullName(f[4])
        }
        return null
    }

    /** The first GECOS field (the full name), or null if empty. */
    fun fullName(gecos: String?): String? = gecos?.substringBefore(',')?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * How an account is shown: its login name, then its full name. An account
     * may set its own full name on a Linux desktop (AccountsService), so that
     * alone could be another's; the login name comes first, so a long full
     * name can't push it out where a name is cut.
     */
    fun display(login: String, full: String?): String = if (full == null || full == login) login else "$login ($full)"
}

@Suppress("FunctionName")
internal interface LibC : Library {
    fun getuid(): Int
    fun getpwuid_r(uid: Int, pwd: Pointer, buf: Pointer, buflen: Long, result: PointerByReference): Int
}

internal class LinuxAccounts : Accounts {
    private val libc: LibC? by lazy { try { Native.load("c", LibC::class.java) } catch (e: Throwable) { null } }

    override val currentUid: Long
        get() = libc?.getuid()?.toLong()?.and(0xffffffffL)
            ?: (Files.getAttribute(Paths.get("/proc/self"), "unix:uid") as Number).toLong()

    override fun name(uid: Long): String? {
        if (uid < 0 || uid > 0xfffffffeL) return null
        // getpwuid_r sees NSS accounts too (LDAP, systemd-homed); /etc/passwd is the fallback.
        val viaLibc = try { pwuid(uid) } catch (e: Throwable) { null }
        val entry = viaLibc ?: try { Passwd.lookup(String(Files.readAllBytes(Paths.get("/etc/passwd"))), uid) } catch (e: Exception) { null }
        return entry?.let { (login, full) -> Passwd.display(login, full) }
    }

    /**
     * struct passwd on LP64 glibc: pw_name @0, pw_passwd @8, pw_uid @16,
     * pw_gid @20, pw_gecos @24, pw_dir @32, pw_shell @40; 48 bytes.
     */
    private fun pwuid(uid: Long): Pair<String, String?>? {
        val c = libc ?: return null
        val pwd = Memory(48).apply { clear() }
        val buf = Memory(16384)
        val result = PointerByReference()
        if (c.getpwuid_r(uid.toInt(), pwd, buf, 16384, result) != 0 || result.value == null) return null
        val name = pwd.getPointer(0)?.getString(0) ?: return null
        return name to Passwd.fullName(pwd.getPointer(24)?.getString(0))
    }

    override fun ownerOf(path: Path): Long? = try {
        (Files.getAttribute(path, "unix:uid", LinkOption.NOFOLLOW_LINKS) as Number).toLong()
    } catch (e: Exception) {
        null
    }

    override fun makeSharedDir(path: Path) {
        if (Files.isSymbolicLink(path)) throw java.io.IOException("shared folder is a link")
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            // Missing parents inside the shared area get the same rights.
            path.parent?.let { if (!Files.exists(it, LinkOption.NOFOLLOW_LINKS)) makeSharedDir(it) }
            try { Files.createDirectory(path) } catch (e: java.nio.file.FileAlreadyExistsException) {}
        }
        // Only the owner can chmod; another account's folder is used as it is.
        if (ownerOf(path) == currentUid) Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxrwxrwx"))
    }

    override fun makeSharedFile(path: Path, data: ByteArray) = OwnerFiles.writeAtomic(path, data, "rw-r--r--")
}
