// Importing logins from a password-manager CSV export (docs/APP-UI.md
// "Importing passwords"; a port of apple/Shared/Core/PasswordImport.swift):
// Apple Passwords (Title, URL, Username, Password, Notes, OTPAuth), Safari,
// Chrome, Firefox, Bitwarden and most others that name their columns the
// same way. Parsing and planning are pure; the plan's entries are saved in
// one batch (VaultSession.addAll).
package com.vulti.desktop.core

import com.vulti.engine.ProtocolException
import com.vulti.engine.newEntryId
import com.vulti.engine.withoutWww
import com.vulti.engine.listSiteKey
import com.vulti.engine.nowSeconds
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.Totp
import uniffi.vulti_ffi.parseOtpauth
import uniffi.vulti_ffi.totpFromSecret

/** Why a file could not be imported; [message] is the line the sheet shows. */
class ImportException(message: String) : ProtocolException(message) {
    companion object {
        val notText = ImportException("That file is not a text CSV.")
        val noColumns = ImportException("That CSV has no URL, Username or Password column.")
        val empty = ImportException("That CSV has no logins in it.")
        val tooLarge = ImportException("That file is too large for a password export.")
    }
}

/** What the import sheet shows before anything is saved. */
data class ImportPlan(
    /** New entries, ready to save. */
    val entries: List<Entry>,
    /** Rows already in the vault (same site, username and password). */
    val duplicates: Int,
    /** Rows with no site, password, notes or code ("Empty rows skipped"). */
    val unusable: Int,
    /** Rows repeating an earlier row of the same file, imported once. */
    val repeated: Int = 0,
)

/** One login to import, from a CSV row. */
private data class ImportRow(
    val title: String = "",
    val url: String = "",
    val username: String = "",
    val password: String = "",
    val notes: String = "",
    val otp: String = "",
)

object Sites {
    /** "https://www.Bank.com:443/login" -> "www.bank.com": the hostname only, not validated. */
    fun clean(input: String): String {
        var s = input.trim().lowercase()
        s.indexOf("://").takeIf { it >= 0 }?.let { s = s.substring(it + 3) }
        s.indexOfFirst { it in "/?#" }.takeIf { it >= 0 }?.let { s = s.substring(0, it) }
        s.lastIndexOf('@').takeIf { it >= 0 }?.let { s = s.substring(it + 1) }
        if (!s.startsWith("[")) {
            val colon = s.lastIndexOf(':')
            if (colon >= 0 && s.substring(colon + 1).all { it.isDigit() }) s = s.substring(0, colon)
        }
        return s
    }
}

object PasswordImport {
    /** Largest CSV read: a password export is far smaller. */
    const val MAX_BYTES = 32L shl 20

    /**
     * RFC 4180 CSV: quoted fields may hold commas, quotes ("") and line
     * breaks; CRLF or LF line ends; a leading BOM is ignored.
     */
    fun parseCsv(input: String): List<List<String>> {
        val text = input.removePrefix("﻿")
        val rows = ArrayList<List<String>>()
        var row = ArrayList<String>()
        val field = StringBuilder()
        var quoted = false
        fun endField() { row.add(field.toString()); field.setLength(0) }
        fun endRow() {
            endField()
            if (!(row.size == 1 && row[0].isEmpty())) rows.add(row)
            row = ArrayList()
        }
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < text.length && text[i + 1] == '"') { field.append('"'); i++ } else quoted = false
                } else field.append(c)
            } else when (c) {
                '"' -> quoted = true
                ',' -> endField()
                '\r' -> { endRow(); if (i + 1 < text.length && text[i + 1] == '\n') i++ }
                '\n' -> endRow()
                else -> field.append(c)
            }
            i++
        }
        if (field.isNotEmpty() || row.isNotEmpty()) endRow()
        return rows
    }

    /** Column positions found in the header row (names in priority order, case-insensitive). */
    class Columns(header: List<String>) {
        private val clean = header.map { it.trim().lowercase() }
        private fun find(vararg names: String): Int? = names.firstNotNullOfOrNull { n -> clean.indexOf(n).takeIf { it >= 0 } }
        val title = find("title", "name")
        val url = find("url", "website", "login_uri", "web site", "login url")
        val username = find("username", "user name", "login", "login_username", "email")
        val password = find("password", "login_password")
        val notes = find("notes", "note", "comments", "extra")
        val otp = find("otpauth", "otp", "totp", "login_totp")
        val usable: Boolean get() = url != null || username != null || password != null
    }

    /** The CSV file's rows as new entries, minus duplicates of [existing] and of each other. */
    fun plan(data: ByteArray, existing: List<Entry>, now: Long = nowSeconds()): ImportPlan {
        if (data.size > MAX_BYTES) throw ImportException.tooLarge
        val text = try {
            Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(data)).toString()
        } catch (e: java.nio.charset.CharacterCodingException) {
            throw ImportException.notText
        }
        val rows = parseCsv(text)
        val header = rows.firstOrNull() ?: throw ImportException.empty
        val cols = Columns(header)
        if (!cols.usable) throw ImportException.noColumns
        val imports = rows.drop(1).map { row ->
            fun cell(i: Int?) = if (i != null && i < row.size) row[i].trim() else ""
            // Passwords keep their spaces; only line ends from the export go.
            val password = cols.password?.let { if (it < row.size) row[it].trim('\r', '\n') else null } ?: ""
            ImportRow(cell(cols.title), cell(cols.url), cell(cols.username), password, cell(cols.notes), cell(cols.otp))
        }
        val plan = plan(imports, existing, now)
        if (plan.entries.isEmpty() && plan.duplicates + plan.repeated == 0) throw ImportException.empty
        return plan
    }

    /** What makes two logins the same for an import. */
    /**
     * What makes two logins the same for an import: site (without "www."), username and password. Without a
     * password (a note, or a code alone), the notes and code too, so two different notes are both kept.
     */
    private fun key(e: Entry): String {
        val base = "${listSiteKey(e.host)}\u0000${e.username.lowercase()}\u0000${e.password}"
        return if (e.password.isEmpty()) "$base\u0000${e.notes}\u0000${e.totp?.secret ?: ""}" else base
    }

    private fun keys(entries: List<Entry>): Set<String> =
        entries.filter { it.file == null && !it.deleted }.mapTo(HashSet()) { key(it) }

    /** An `otpauth://totp/` URI, or a bare base32 setup key (some exports carry only the secret); null for anything else. */
    fun oneTimeCode(s: String, title: String, username: String): Totp? = try {
        if (s.lowercase().startsWith("otpauth://")) parseOtpauth(s) else totpFromSecret(s, title, username)
    } catch (e: Exception) {
        null
    }

    /** [entries] without those already in [existing] (logins that reached the vault since the sheet opened). */
    fun notIn(existing: List<Entry>, entries: List<Entry>): List<Entry> {
        val have = keys(existing)
        return entries.filter { key(it) !in have }
    }

    /** Rows as new entries, minus duplicates of [existing] and of each other. */
    private fun plan(rows: List<ImportRow>, existing: List<Entry>, now: Long = nowSeconds()): ImportPlan {
        val inVault = keys(existing)
        val inFile = HashSet<String>()
        val entries = ArrayList<Entry>()
        var duplicates = 0
        var repeated = 0
        var unusable = 0
        for (row in rows) {
            val title = row.title.trim()
            val otp = row.otp.trim()
            var site = Sites.clean(row.url)
            if (site.isEmpty() && title.isNotEmpty() && ' ' !in title) site = Sites.clean(title)

            var notes = row.notes.trim()
            if (site.isEmpty() && title.isNotEmpty()) notes = if (notes.isEmpty()) title else "$title\n$notes"
            // The first one-time-code setup that reads becomes the login's code; any other
            // (a second code, or one that does not parse) is kept in the notes so nothing is lost.
            var totp: Totp? = null
            val leftover = ArrayList<String>()
            for (line in otp.lines().map { it.trim() }.filter { it.isNotEmpty() }) {
                val t = if (totp == null) oneTimeCode(line, title, row.username) else null
                if (t != null) totp = t else leftover.add(line)
            }
            for (line in leftover) notes = if (notes.isEmpty()) line else "$notes\n$line"

            if (site.isEmpty() && row.password.isEmpty() && notes.isEmpty() && totp == null) { unusable++; continue }
            val entry = newEntry(site, row.username, row.password, notes, quick = site.isNotEmpty(), totp = totp, now = now)
            val k = key(entry)
            if (k in inVault) { duplicates++; continue }
            if (!inFile.add(k)) { repeated++; continue }
            entries.add(entry)
        }
        return ImportPlan(entries, duplicates, unusable, repeated)
    }

    /** A new entry as the + form makes it: new id, added now, the site cleaned, the username trimmed. */
    fun newEntry(site: String, username: String, password: String, notes: String = "", quick: Boolean = true,
                 totp: Totp? = null, now: Long = nowSeconds()): Entry =
        Entry(newEntryId(), withoutWww(Sites.clean(site)), username.trim(), password, notes, quick, now.toULong(), now.toULong(), false, totp = totp)
}
