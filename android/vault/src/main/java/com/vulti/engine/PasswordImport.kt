// Importing logins from a password-manager CSV export (docs/APP-UI.md
// "Importing passwords"): the core's rule (crates/vulti-core/src/password_import.rs)
// under the names the apps use. The plan's entries are saved in one batch
// (VaultSession.addAll). Shared by Android and the desktop apps.
package com.vulti.engine

import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.LoginImport
import uniffi.vulti_ffi.LoginImportCounts
import uniffi.vulti_ffi.LoginImportException
import uniffi.vulti_ffi.Totp
import uniffi.vulti_ffi.importNotIn
import uniffi.vulti_ffi.newLogin
import uniffi.vulti_ffi.planPasswordImport

/** Why a file could not be imported; [message] is the line the sheet shows, in English (`say`). */
class ImportException(message: String) : ProtocolException(message) {
    companion object {
        val notText = ImportException(shown("That file is not a text CSV."))
        val noColumns = ImportException(shown("That CSV has no URL, Username or Password column."))
        val empty = ImportException(shown("That CSV has no logins in it."))
        val tooLarge = ImportException(shown("That file is too large for a password export."))
    }
}

/**
 * What the import sheet shows before anything is saved. The logins themselves stay in the core (Rust) until
 * [toSave]; [wipe] drops them there.
 */
class ImportPlan private constructor(
    private val core: LoginImport?,
    private val before: List<Entry>,
    /** New logins, ready to save. */
    val count: Int,
    /** Rows already in the vault (same site, username and password). */
    val duplicates: Int,
    /** Rows with nothing in them ("Empty rows skipped"). */
    val unusable: Int,
    /** Rows repeating an earlier row of the same file, imported once. */
    val repeated: Int,
    /** Not one row of the file has a password: the sheet says so (the column may have a name Vulti does not know). */
    val noPasswords: Boolean,
    /** The first [LISTED] new logins, as (site, username): no sheet lists more. */
    val listed: List<Pair<String, String>>,
    /** Of [repeated], the rows whose note or code was added to the first's. */
    val added: Int,
    /** Of [duplicates], the rows with a note or a code the vault's login has not. */
    val other: Int,
) {
    constructor(entries: List<Entry>, duplicates: Int, unusable: Int, repeated: Int = 0, noPasswords: Boolean = false, added: Int = 0, other: Int = 0) :
        this(null, entries, entries.size, duplicates, unusable, repeated, noPasswords, entries.take(LISTED).map { it.host to it.username }, added, other)

    internal constructor(core: LoginImport, c: LoginImportCounts = core.counts()) :
        this(core, emptyList(), c.new.toInt(), c.duplicates.toInt(), c.unusable.toInt(), c.repeated.toInt(), c.noPasswords,
            core.listed(LISTED.toUInt()).map { it.host to it.username }, c.added.toInt(), c.other.toInt())

    /** The new entries, with their passwords. */
    val entries: List<Entry> get() = core?.toSave(emptyList()) ?: before

    /** The new entries but for those already in [existing] (logins that reached the vault since the sheet opened). Throws after [wipe]. */
    fun toSave(existing: List<Entry>): List<Entry> = core?.toSave(existing) ?: PasswordImport.notIn(existing, before)

    /** The logins are saved, or will not be. */
    fun wipe() { core?.wipe() }

    override fun toString() = "ImportPlan"

    companion object { const val LISTED = 500 }
}

/**
 * A site as typed or exported, and what an import reads and compares text by. White space, lower case and
 * equality are spelled out here, not left to the language, so that Kotlin and Swift (`Sites` in
 * apple/Shared/Core/QuickTier.swift) answer the same for every text.
 */
object Sites {
    /** Unicode's spaces and line ends, the ASCII separators, and the invisible U+200B and U+FEFF that spreadsheets and web pages leave behind. */
    fun isSpace(c: Char): Boolean = when (c) {
        in '\u0009'..'\u000D', in '\u001C'..'\u0020', '\u0085', '\u00A0', '\u1680', in '\u2000'..'\u200B',
        '\u2028', '\u2029', '\u202F', '\u205F', '\u3000', '\uFEFF' -> true
        else -> false
    }

    /** [s] without the white space at its ends. */
    fun trim(s: String): String = s.trim { isSpace(it) }

    /**
     * [s] in lower case, letter by letter: Latin, Greek, Cyrillic and Armenian, whose letters no longer change
     * between Unicode versions. A Greek capital sigma is always σ, as in a site's address.
     */
    fun lower(s: String): String {
        if (s.all { it < '\u0080' }) return s.lowercase()
        return buildString(s.length) {
            for (c in s) if (c < '\u0590' || c in '\u1E00'..'\u1FFF' || c in '\uFF21'..'\uFF3A') append(c.lowercase()) else append(c)
        }
    }

    /** [s] as the list compares, groups and searches text: in lower case, a Greek final sigma as any other. */
    fun fold(s: String): String = s.lowercase().replace('ς', 'σ')

    /** "https://www.Bank.com:443/login" -> "www.bank.com": the hostname only, not validated. */
    fun clean(input: String): String = if (RustCore.sites) uniffi.vulti_ffi.siteClean(input) else SitesBefore.clean(input)
}

object PasswordImport {
    /** Largest CSV read: a password export is far smaller. The core's limit too (`max_password_import`). */
    const val MAX_BYTES = 32L shl 20

    /** The CSV file's rows as new entries, minus duplicates of [existing] and of each other. */
    fun plan(data: ByteArray, existing: List<Entry>, now: Long = nowSeconds()): ImportPlan {
        if (!RustCore.imports) return PasswordImportBefore.plan(data, existing, now)
        // Not worth carrying across to be refused there.
        if (data.size > MAX_BYTES) throw ImportException.tooLarge
        return try {
            ImportPlan(planPasswordImport(data, existing, now.toULong()))
        } catch (e: LoginImportException) {
            throw when (e) {
                is LoginImportException.NotText -> ImportException.notText
                is LoginImportException.NoColumns -> ImportException.noColumns
                is LoginImportException.Empty -> ImportException.empty
                is LoginImportException.TooLarge -> ImportException.tooLarge
            }
        }
    }

    /** [entries] without those an import takes for one of [existing]. */
    fun notIn(existing: List<Entry>, entries: List<Entry>): List<Entry> =
        if (RustCore.imports) importNotIn(existing, entries).map { entries[it.toInt()] } else PasswordImportBefore.notIn(existing, entries)

    /** A new entry as the + form makes it: new id, added now, the site cleaned, the username trimmed, [loginPage] as the core keeps it (SPEC.md 6.20). */
    fun newEntry(site: String, username: String, password: String, notes: String = "", quick: Boolean = true,
                 totp: Totp? = null, loginPage: String = "", now: Long = nowSeconds()): Entry =
        if (RustCore.imports) newLogin(site, username, password, notes, quick, totp, loginPage, now.toULong())
        else PasswordImportBefore.newEntry(site, username, password, notes, quick, totp, loginPage, now)
}
