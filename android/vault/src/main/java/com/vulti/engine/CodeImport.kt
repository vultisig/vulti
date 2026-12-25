// Importing one-time codes from authenticator apps (docs/APP-UI.md
// "Importing passwords"), shared by the Android and desktop apps. The
// decoding is Rust core, reached through the FFI (readScannedCode,
// parseCodeExport, planCodeImport); this gathers scanned Google transfer
// codes or an export file's codes and works out what to save.
package com.vulti.engine

import uniffi.vulti_ffi.CodeAction
import uniffi.vulti_ffi.CodePlacement
import uniffi.vulti_ffi.CodeScanException
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.SkippedCode
import uniffi.vulti_ffi.Totp
import uniffi.vulti_ffi.codeImportActions
import uniffi.vulti_ffi.codeSite
import uniffi.vulti_ffi.codesNotHeld
import uniffi.vulti_ffi.parseCodeExport
import uniffi.vulti_ffi.planCodeImport
import uniffi.vulti_ffi.readScannedCode

object CodeImport {
    /** Codes gathered so far, from scans or an export file. */
    data class Gathered(
        val codes: List<Totp> = emptyList(),
        val skipped: List<SkippedCode> = emptyList(),
        /** Google transfer batches seen: batch id -> (indexes in, size). */
        val batches: Map<UInt, Pair<Set<UInt>, UInt>> = emptyMap(),
    ) {
        override fun toString() = "Gathered" // never what it holds in a log
        /** A batch has been started but not every QR of it scanned yet. */
        val batchIncomplete: Boolean get() = batches.any { it.value.first.size < it.value.second.toInt() }
    }

    /**
     * Add a scanned QR: a Google transfer code (`otpauth-migration://`, one
     * of several) or a single `otpauth://` link. Returns the gathered codes,
     * or null when the text is not a one-time code.
     */
    fun scan(prev: Gathered, text: String): Gathered? {
        val batch = try { readScannedCode(text) } catch (e: CodeScanException) { return null }
        val batches = if (batch.batchSize <= 1u) prev.batches else
            prev.batches + (batch.batchId to ((prev.batches[batch.batchId]?.first ?: emptySet()) + batch.batchIndex to batch.batchSize))
        return Gathered(prev.codes + notHeld(prev.codes, batch.codes), prev.skipped + batch.skipped, batches)
    }

    /** The [fresh] ones that are not [held] yet: a QR may be scanned twice. */
    private fun notHeld(held: List<Totp>, fresh: List<Totp>): List<Totp> =
        codesNotHeld(held, fresh).map { fresh[it.toInt()] }

    /** An authenticator app's export file; throws for an encrypted or unknown one. */
    fun fromFile(bytes: ByteArray): Gathered {
        val got = parseCodeExport(bytes)
        return Gathered(got.codes, got.skipped)
    }

    /** Where each gathered code goes among [entries]. */
    fun placements(entries: List<Entry>, codes: List<Totp>): List<CodePlacement> = planCodeImport(entries, codes)

    /** A login to make (with a code), or a code to attach to an existing login. */
    data class Actions(val newLogins: List<Entry>, val attach: List<Pair<Entry, Totp>>) { override fun toString() = "Actions" }

    /**
     * Resolve the gathered codes into logins to create and codes to attach.
     * [choice] overrides a code the user placed by hand (index -> an entry
     * id, or "" for a new login); an unresolved placement defaults to a new
     * login so nothing is lost.
     */
    fun resolve(entries: List<Entry>, codes: List<Totp>, choice: Map<Int, String> = emptyMap()): Actions {
        val actions = codeImportActions(entries, codes, choice.mapKeys { it.key.toUInt() }, guess = false)
        val byId = entries.associateBy { it.id }
        val newLogins = ArrayList<Entry>()
        val attach = ArrayList<Pair<Entry, Totp>>()
        for ((code, action) in codes.zip(actions)) when (action) {
            is CodeAction.Nothing -> {}
            is CodeAction.Attach -> attach.add(byId.getValue(action.entryId) to code)
            is CodeAction.NewLogin ->
                newLogins.add(PasswordImport.newEntry(action.site, code.account, "", quick = action.site.isNotEmpty(), totp = code))
        }
        return Actions(newLogins, attach)
    }
}

/** A starting site for a new login from a code's issuer. */
object CodeSite {
    fun of(issuer: String): String = codeSite(issuer, guess = false)
}
