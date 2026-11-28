// Owner-only, whole-or-nothing files. POSIX systems get 0700 folders and
// 0600 files; Windows has no POSIX modes, and the app's folders are under
// the user's profile (%LOCALAPPDATA%), whose ACL already admits only that
// user, SYSTEM and administrators.
package com.vulti.desktop.core

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom

object Fs {
    val posix: Boolean = FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
    private val random = SecureRandom()

    fun randomName(): String = ByteArray(16).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }

    /** Creates [dir] (and parents) and makes it owner-only. */
    fun ensureDir(dir: Path) {
        Files.createDirectories(dir)
        if (posix) Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"))
    }

    fun ownerOnly(file: Path) {
        if (posix) Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"))
    }

    /** A new empty file that only the owner can read, created that way (no window with wider rights). */
    fun createOwnerOnly(file: Path) {
        if (posix) Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        else Files.createFile(file)
    }

    /**
     * Whole file or nothing: written to a temp file beside [file] (0600 from
     * the start), synced, then renamed over it. A cut-short write leaves the
     * old file and a `*.tmp`, which the store removes at start.
     */
    fun writeAtomic(file: Path, bytes: ByteArray) {
        val tmp = file.resolveSibling(".${randomName()}.tmp")
        try {
            createOwnerOnly(tmp)
            FileChannel.open(tmp, StandardOpenOption.WRITE).use { ch ->
                val buf = ByteBuffer.wrap(bytes)
                while (buf.hasRemaining()) ch.write(buf)
                ch.force(true)
            }
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    /** Sets creation (where the system keeps one: Windows, macOS) and modification time. */
    fun setTimes(file: Path, time: FileTime) {
        try {
            Files.getFileAttributeView(file, BasicFileAttributeView::class.java).setTimes(time, null, time)
        } catch (e: Exception) {
            try { Files.setLastModifiedTime(file, time) } catch (_: Exception) {}
        }
    }

    /** Deletes [path] and everything under it; missing is fine. */
    fun deleteTree(path: Path) {
        if (!Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
        Files.walk(path).use { s -> s.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
    }
}
