// Export (APP-UI.md "Settings", SPEC.md 6.17): the encrypted backup of the
// open vault, restoring one into it, and the plain CSV of its logins. The
// backup is the core's format (a sealed header holding the vault log, then
// the file blobs as stored), written to and read from streams so a phone
// holds at most one blob at a time. Nothing decrypted is written anywhere.
// Plain Kotlin; VaultSession does the vault side.
package com.vulti.engine

import uniffi.vulti_ffi.BackupBlob
import uniffi.vulti_ffi.VultiException
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** What a backup held. */
data class BackupMade(val bytes: Long, val files: Int, val missing: Int)

/** What a restore did. */
data class BackupRestore(
    /** When the backup was made, Unix seconds. */
    val createdAt: Long,
    /** False when files were left out of it. */
    val withFiles: Boolean,
    /** Entries the vault did not have before. */
    val added: Int,
    /** Files whose blob came from the backup. */
    val files: Int,
)

class BackupException(message: String) : ProtocolException(message)

object BackupText {
    const val NOT_BACKUP = "This file is not a Vulti backup."
    const val CUT_SHORT = "The backup's files are damaged or cut short. Its logins were restored."
    const val CHANGED = "A file changed during the backup. Try again."

    /** One line for a failed backup or restore. */
    fun describe(e: Throwable): String = when (e) {
        is BackupException -> e.message ?: "Failed"
        is VultiException.Other -> e.reason.replaceFirstChar { it.uppercase() } + "."
        is VultiException.Malformed -> NOT_BACKUP
        else -> "Failed"
    }

    private fun day(atMs: Long) = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(atMs))

    fun fileName(atMs: Long = System.currentTimeMillis()) = "Vulti backup ${day(atMs)}.vultibackup"

    fun csvName(atMs: Long = System.currentTimeMillis()) = "Vulti passwords ${day(atMs)}.csv"

    /** The line Settings shows after a restore. */
    fun restored(r: BackupRestore): String {
        val date = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT)
            .format(Date(r.createdAt * 1000))
        var line = if (r.added == 0) "Backup of $date: nothing was missing."
        else "Backup of $date: ${if (r.added == 1) "1 item" else "${r.added} items"} added."
        if (r.files > 0) line += " ${if (r.files == 1) "1 file" else "${r.files} files"} restored."
        if (!r.withFiles) line += " This backup has no files."
        return line
    }
}

/** Exactly [n] bytes, or null if the stream ends first. */
internal fun InputStream.readExactly(n: Int): ByteArray? {
    val out = ByteArray(n)
    var at = 0
    while (at < n) {
        val got = read(out, at, n - at)
        if (got < 0) return null
        at += got
    }
    return out
}

internal fun backupBlob(id: String, size: Int) = BackupBlob(id, size.toULong())
