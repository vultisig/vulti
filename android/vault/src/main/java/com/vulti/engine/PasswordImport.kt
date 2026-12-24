// Importing logins from a password-manager CSV export (docs/APP-UI.md
// "Importing passwords"; a port of apple/Shared/Core/PasswordImport.swift):
// Apple Passwords (Title, URL, Username, Password, Notes, OTPAuth), Safari,
// Chrome, Firefox, Bitwarden and most others that name their columns the
// same way. Parsing and planning are pure; the plan's entries are saved in
// one batch (VaultSession.addAll). Shared by Android and the desktop apps.
package com.vulti.engine

import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.Totp
import uniffi.vulti_ffi.normalizeLoginUrl
import uniffi.vulti_ffi.parseOtpauth
import uniffi.vulti_ffi.totpFromSecret

/** Why a file could not be imported; [message] is the line the sheet shows, in English (`say`). */
class ImportException(message: String) : ProtocolException(message) {
    companion object {
        val notText = ImportException(shown("That file is not a text CSV."))
        val noColumns = ImportException(shown("That CSV has no URL, Username or Password column."))
        val empty = ImportException(shown("That CSV has no logins in it."))
        val tooLarge = ImportException(shown("That file is too large for a password export."))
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
        val text = input.removePrefix("\uFEFF")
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

    /**
     * Column positions found in the header row (names in priority order, case-insensitive).
     * Covers Apple Passwords, Chrome, Firefox, Bitwarden, 1Password, Dashlane
     * (otpSecret/otpUrl for the code, username2/username3 as extra identifiers)
     * and RoboForm (Name/Url/Login/Pwd/Note).
     */
    class Columns(header: List<String>) {
        private val clean = header.map { it.trim().lowercase() }
        private fun find(vararg names: String): Int? = names.firstNotNullOfOrNull { n -> clean.indexOf(n).takeIf { it >= 0 } }
        private fun all(vararg names: String): List<Int> = clean.withIndex().filter { it.value in names }.map { it.index }
        val title = find("title", "name")
        val url = find("url", "website", "login_uri", "web site", "login url")
        val username = find("username", "user name", "login", "login_username", "email")
        val password = find("password", "login_password", "pwd")
        val notes = find("notes", "note", "comments", "extra")
        val otp = find("otpauth", "otp", "totp", "login_totp", "otpsecret", "otpurl")
        /** Dashlane's secondary logins: kept in the notes so nothing is lost. */
        val extras = all("username2", "username3")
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
        val imports = when {
            cols.usable -> rows.drop(1).map { row ->
                fun cell(i: Int?) = if (i != null && i < row.size) row[i].trim() else ""
                var notes = kept(row, cols.notes)
                for (i in cols.extras) {
                    val extra = cell(i)
                    if (extra.isNotEmpty()) notes = if (notes.isEmpty()) extra else "$notes\n$extra"
                }
                ImportRow(cell(cols.title), cell(cols.url), cell(cols.username), password(row, cols.password), notes, cell(cols.otp))
            }
            // Keeper exports have no header row: fixed columns, then custom name/value pairs.
            keeperShaped(rows) -> rows.map(::keeperRow)
            else -> throw ImportException.noColumns
        }
        val plan = plan(imports, existing, now)
        if (plan.entries.isEmpty() && plan.duplicates + plan.repeated == 0) throw ImportException.empty
        return plan
    }

    /** A password as the export has it: its spaces are part of it, and only line ends at its ends go. */
    private fun password(row: List<String>, i: Int?): String = i?.let(row::getOrNull)?.trim('\r', '\n').orEmpty()

    /** A note or a custom field's value as the export has it (it may hold a secret, spaces and all); "" when there is nothing but space. */
    private fun kept(row: List<String>, i: Int?): String = i?.let(row::getOrNull)?.takeIf { it.isNotBlank() }.orEmpty()

    /**
     * Keeper's headerless CSV: folder, title, login, password, url, notes,
     * then pairs of custom field name and value. The code is the custom
     * field named `TFC:Keeper` or `$oneTimeCode`, holding an otpauth URI.
     */
    private fun keeperRow(row: List<String>): ImportRow {
        fun cell(i: Int) = row.getOrNull(i)?.trim().orEmpty()
        var notes = kept(row, 5)
        var otp = ""
        // 0 folder, 1 title, 2 login, 3 password, 4 url, 5 notes, 6 shared
        // folder, then pairs of custom field name and value.
        var i = 7
        while (i + 1 < row.size) {
            val name = cell(i)
            val value = kept(row, i + 1)
            when {
                name.equals("TFC:Keeper", true) || name.equals("\$oneTimeCode", true) -> if (otp.isEmpty()) otp = value
                name.isNotEmpty() && value.isNotEmpty() -> notes = if (notes.isEmpty()) "$name: $value" else "$notes\n$name: $value"
            }
            i += 2
        }
        // Title is Keeper's own label, url is the site; plan() folds a label
        // with no site into the notes, as it does for every other export.
        return ImportRow(cell(1), cell(4), cell(2), password(row, 3), notes, otp)
    }

    /**
     * Whether rows with no recognised header look like a Keeper export: every
     * row has at least the six fixed columns, and some row carries a title
     * with a password or a site. Keeps a truly unknown CSV from being misread.
     */
    private fun keeperShaped(rows: List<List<String>>): Boolean =
        rows.isNotEmpty() && rows.all { it.size >= 6 } && rows.any { row ->
            fun cell(i: Int) = row[i].trim()
            cell(1).isNotEmpty() && (kept(row, 3).isNotEmpty() || cell(4).contains('.'))
        }

    /**
     * What makes two logins the same for an import: root domain (what the list groups by and Get
     * matches on, so beta.example.com is example.com), username and password. Without a
     * password (a note, or a code alone), the notes and code too, so two different notes are both kept
     * (the spaces round a note aside: earlier versions imported it without them).
     */
    private fun key(e: Entry): String {
        val base = "${rootSiteKey(e.host)}\u0000${e.username.lowercase()}\u0000${e.password}"
        return if (e.password.isEmpty()) "$base\u0000${e.notes.trim()}\u0000${e.totp?.secret ?: ""}" else base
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
            // The row's own URL is its login page; a site read from the title has none.
            val page = if (site.isEmpty()) "" else row.url
            if (site.isEmpty() && title.isNotEmpty() && ' ' !in title) site = Sites.clean(title)

            var notes = row.notes.ifBlank { "" }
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
            val entry = newEntry(site, row.username, row.password, notes, quick = site.isNotEmpty(), totp = totp, loginPage = page, now = now)
            val k = key(entry)
            if (k in inVault) { duplicates++; continue }
            if (!inFile.add(k)) { repeated++; continue }
            entries.add(entry)
        }
        return ImportPlan(entries, duplicates, unusable, repeated)
    }

    /** A new entry as the + form makes it: new id, added now, the site cleaned, the username trimmed, [loginPage] as the core keeps it (SPEC.md 6.20). */
    fun newEntry(site: String, username: String, password: String, notes: String = "", quick: Boolean = true,
                 totp: Totp? = null, loginPage: String = "", now: Long = nowSeconds()): Entry {
        val host = withoutWww(Sites.clean(site))
        val page = if (loginPage.isEmpty()) null else try { normalizeLoginUrl(loginPage, host) } catch (e: Exception) { null }
        return Entry(newEntryId(), host, username.trim(), password, notes, quick, now.toULong(), now.toULong(), false, totp = totp, loginUrl = page)
    }
}
