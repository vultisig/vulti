// The importer as it was written in Kotlin: what [PasswordImport] answers with when [RustCore.imports] is off, and
// what the core's (`password_import.rs`) is compared with (PasswordImportTest). To go once the core's has shipped.
package com.vulti.engine

import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.Totp
import uniffi.vulti_ffi.normalizeLoginUrl
import uniffi.vulti_ffi.parseOtpauth
import uniffi.vulti_ffi.totpFromSecret

/** One login to import, from a CSV row. */
private data class ImportRow(
    val title: String = "",
    val url: String = "",
    val username: String = "",
    val password: String = "",
    val notes: String = "",
    val otp: String = "",
) { override fun toString() = "ImportRow" }

object PasswordImportBefore {
    /**
     * RFC 4180 CSV: quoted fields may hold commas, quotes ("") and line
     * breaks; CRLF, LF or CR line ends; leading BOMs are ignored.
     */
    fun parseCsv(input: String): List<List<String>> {
        val text = input.trimStart('\uFEFF')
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
        private val clean = header.map { Sites.lower(Sites.trim(it)) }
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
        if (data.size > PasswordImport.MAX_BYTES) throw ImportException.tooLarge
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
                fun cell(i: Int?) = if (i != null && i < row.size) Sites.trim(row[i]) else ""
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
        val plan = plan(imports, existing, now, noPasswords = imports.isNotEmpty() && imports.all { it.password.isEmpty() })
        if (plan.entries.isEmpty() && plan.duplicates + plan.repeated == 0) throw ImportException.empty
        return plan
    }

    /** A password as the export has it: its spaces are part of it, and only line ends at its ends go. */
    private fun password(row: List<String>, i: Int?): String = i?.let(row::getOrNull)?.trim('\r', '\n').orEmpty()

    /** A note or a custom field's value as the export has it (it may hold a secret, spaces and all); "" when there is nothing but space. */
    private fun kept(row: List<String>, i: Int?): String = i?.let(row::getOrNull)?.takeIf { Sites.trim(it).isNotEmpty() }.orEmpty()

    /**
     * Keeper's headerless CSV: folder, title, login, password, url, notes,
     * then pairs of custom field name and value. The code is the custom
     * field named `TFC:Keeper` or `$oneTimeCode`, holding an otpauth URI.
     */
    private fun keeperRow(row: List<String>): ImportRow {
        fun cell(i: Int) = row.getOrNull(i)?.let(Sites::trim).orEmpty()
        var notes = kept(row, 5)
        var otp = ""
        // 0 folder, 1 title, 2 login, 3 password, 4 url, 5 notes, 6 shared
        // folder, then pairs of custom field name and value.
        var i = 7
        while (i + 1 < row.size) {
            val name = cell(i)
            val known = Sites.lower(name)
            val value = kept(row, i + 1)
            when {
                known == "tfc:keeper" || known == "\$onetimecode" -> if (otp.isEmpty()) otp = value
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
            fun cell(i: Int) = Sites.trim(row[i])
            cell(1).isNotEmpty() && (kept(row, 3).isNotEmpty() || cell(4).contains('.'))
        }

    /**
     * What makes two logins the same for an import: root domain (what the list groups by and Get
     * matches on, so beta.example.com is example.com), username and password. Without a
     * password (a note, or a code alone), the notes and code too, so two different notes are both kept
     * (the spaces round a note aside: earlier versions imported it without them). The password is compared
     * character for character (a composed é and an e with an accent are two passwords, as a site takes them), the
     * username too but for capitals (`Sites.lower`).
     */
    private fun key(e: Entry): String {
        val base = "${rootSiteKey(e.host)}\u0000${Sites.lower(e.username)}\u0000${e.password}"
        if (e.password.isNotEmpty()) return base
        return "$base\u0000${Sites.trim(e.notes)}\u0000${e.totp?.let(::secret) ?: ""}"
    }

    /** A code's setup key: the core keeps a new one in one form; one kept before is as it was typed. */
    private fun secret(t: Totp): String = try { totpFromSecret(t.secret, "", "").secret } catch (e: Exception) { t.secret }

    /** Whether both give the same numbers; not known, so no, of one device's piece of a code and of a fixed value. */
    private fun sameCode(a: Totp, b: Totp): Boolean {
        fun made(t: Totp) = listOf(secret(t), t.algorithm, t.digits.toInt().coerceIn(6, 8), if (t.period == 0u) 30u else t.period)
        return listOf(a, b).none { it.piece.toInt() != 0 || it.fixed } && made(a) == made(b)
    }

    /** Whether [part]'s lines are in [notes], one after another, whatever the spaces at a line's ends. */
    private fun has(notes: String, part: String): Boolean {
        fun lines(s: String) = s.split('\n').joinToString("\n", "\n", "\n") { Sites.trim(it) }
        val p = Sites.trim(part)
        return p.isEmpty() || lines(p) in lines(notes)
    }

    private fun live(e: Entry) = e.file == null && !e.deleted

    private fun keys(entries: List<Entry>): Set<String> = entries.filter(::live).mapTo(HashSet()) { key(it) }

    /** An `otpauth://totp/` URI, or a bare base32 setup key (some exports carry only the secret); null for anything else. */
    fun oneTimeCode(s: String, title: String, username: String): Totp? = try {
        if (Sites.lower(s).startsWith("otpauth://")) parseOtpauth(s) else totpFromSecret(s, title, username)
    } catch (e: Exception) {
        null
    }

    /** [entries] without those already in [existing] (logins that reached the vault since the sheet opened). */
    fun notIn(existing: List<Entry>, entries: List<Entry>): List<Entry> {
        val have = keys(existing)
        return entries.filter { key(it) !in have }
    }

    /** Rows as new entries, minus duplicates of [existing] and of each other. */
    private fun plan(rows: List<ImportRow>, existing: List<Entry>, now: Long, noPasswords: Boolean): ImportPlan {
        val inVault = existing.filter(::live).groupBy(::key)
        // Each login's place among the entries.
        val inFile = HashMap<String, Int>()
        val entries = ArrayList<Entry>()
        var duplicates = 0
        var repeated = 0
        var unusable = 0
        var added = 0
        var other = 0
        for (row in rows) {
            val title = Sites.trim(row.title)
            val otp = Sites.trim(row.otp)
            var site = Sites.clean(row.url)
            // The row's own URL is its login page; a site read from the title has none.
            val page = if (site.isEmpty()) "" else row.url
            if (site.isEmpty() && title.isNotEmpty() && ' ' !in title) site = Sites.clean(title)

            // What the notes are put together from.
            val said = ArrayList<String>()
            if (site.isEmpty()) said.add(title)
            if (Sites.trim(row.notes).isNotEmpty()) said.add(row.notes)
            // The first one-time-code setup that reads becomes the login's code; any other
            // (a second code, or one that does not parse) is kept in the notes so nothing is lost.
            var totp: Totp? = null
            var setup = ""
            for (line in otp.lines().map(Sites::trim).filter { it.isNotEmpty() }) {
                val t = if (totp == null) oneTimeCode(line, title, row.username) else null
                if (t != null) { totp = t; setup = line } else said.add(line)
            }
            val notes = said.filter { it.isNotEmpty() }.joinToString("\n")

            if (site.isEmpty() && Sites.trim(row.username).isEmpty() && row.password.isEmpty() && notes.isEmpty() && totp == null) { unusable++; continue }
            val entry = newEntry(site, row.username, row.password, notes, quick = site.isNotEmpty(), totp = totp, loginPage = page, now = now)
            val k = key(entry)
            val held = inVault[k]
            if (held != null) {
                duplicates++
                // One of them has each of these notes, and one the code; or the notes its setup text.
                fun there(part: String) = held.any { has(it.notes, part) }
                if (!said.all(::there) || (totp != null && held.none { it.totp?.let { t -> sameCode(t, totp) } == true } && !there(setup))) other++
                continue
            }
            val at = inFile[k]
            if (at != null) {
                repeated++
                val first = entries[at]
                val now = merged(first, said, totp, setup)
                if (now != first) { entries[at] = now; added++ }
                continue
            }
            inFile[k] = entries.size
            entries.add(entry)
        }
        return ImportPlan(entries, duplicates, unusable, repeated, noPasswords, added, other)
    }

    /**
     * [first] with what a row that repeats it says and it does not have: notes, and its code. A code beside another
     * goes to the notes, as a second one in a row does.
     */
    private fun merged(first: Entry, said: List<String>, totp: Totp?, setup: String): Entry {
        val mine = first.totp
        val parts = if (mine != null && totp != null && !sameCode(mine, totp)) said + setup else said
        val notes = parts.fold(first.notes) { n, p -> if (has(n, p)) n else if (n.isEmpty()) p else "$n\n$p" }
        return first.copy(notes = notes, totp = mine ?: totp)
    }

    /** A new entry as the + form makes it: new id, added now, the site cleaned, the username trimmed, [loginPage] as the core keeps it (SPEC.md 6.20). */
    fun newEntry(site: String, username: String, password: String, notes: String = "", quick: Boolean = true,
                 totp: Totp? = null, loginPage: String = "", now: Long = nowSeconds()): Entry {
        val host = withoutWww(Sites.clean(site))
        val page = if (loginPage.isEmpty()) null else try { normalizeLoginUrl(loginPage, host) } catch (e: Exception) { null }
        return Entry(newEntryId(), host, Sites.trim(username), password, notes, quick, now.toULong(), now.toULong(), false, totp = totp, loginUrl = page)
    }
}
