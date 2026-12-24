// Importing one-time codes from authenticator apps (docs/APP-UI.md
// "Importing passwords"), shared by the Android and desktop apps. The
// decoding is Rust core, reached through the FFI (parseCodeTransfer,
// parseCodeExport, planCodeImport); this gathers scanned Google transfer
// codes or an export file's codes and works out what to save.
package com.vulti.engine

import uniffi.vulti_ffi.CodePlacement
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.SkippedCode
import uniffi.vulti_ffi.Totp
import uniffi.vulti_ffi.isCodeTransfer
import uniffi.vulti_ffi.parseCodeExport
import uniffi.vulti_ffi.parseCodeTransfer
import uniffi.vulti_ffi.parseOtpauth
import uniffi.vulti_ffi.planCodeImport

object CodeImport {
    /** Codes gathered so far, from scans or an export file. */
    data class Gathered(
        val codes: List<Totp> = emptyList(),
        val skipped: List<SkippedCode> = emptyList(),
        /** Google transfer batches seen: batch id -> (indexes in, size). */
        val batches: Map<UInt, Pair<Set<UInt>, UInt>> = emptyMap(),
        /** issuer\u0000account\u0000secret of every code held, to drop a re-scan. */
        val seen: Set<String> = emptySet(),
    ) {
        override fun toString() = "Gathered" // never what it holds in a log
        /** A batch has been started but not every QR of it scanned yet. */
        val batchIncomplete: Boolean get() = batches.any { it.value.first.size < it.value.second.toInt() }
    }

    private fun key(t: Totp) = "${t.issuer.lowercase()}\u0000${t.account.lowercase()}\u0000${t.secret.uppercase()}"

    /**
     * Add a scanned QR: a Google transfer code (`otpauth-migration://`, one
     * of several) or a single `otpauth://` link. Returns the gathered codes,
     * or null when the text is not a one-time code.
     */
    fun scan(prev: Gathered, text: String): Gathered? {
        val trimmed = text.trim()
        val fresh: List<Totp>
        var skipped = prev.skipped
        var batches = prev.batches
        when {
            isCodeTransfer(trimmed) -> {
                val batch = try { parseCodeTransfer(trimmed) } catch (e: Exception) { return null }
                if (batch.batchSize > 1u) {
                    val have = (batches[batch.batchId]?.first ?: emptySet()) + batch.batchIndex
                    batches = batches + (batch.batchId to (have to batch.batchSize))
                }
                fresh = batch.codes
                skipped = skipped + batch.skipped
            }
            trimmed.startsWith("otpauth://", ignoreCase = true) -> {
                val t = try { parseOtpauth(trimmed) } catch (e: Exception) { return null }
                fresh = listOf(t)
            }
            else -> return null
        }
        val seen = prev.seen.toMutableSet()
        val codes = prev.codes.toMutableList()
        for (c in fresh) if (seen.add(key(c))) codes.add(c)
        return Gathered(codes, skipped, batches, seen)
    }

    /** An authenticator app's export file; throws for an encrypted or unknown one. */
    fun fromFile(bytes: ByteArray): Gathered {
        val got = parseCodeExport(bytes)
        return Gathered(got.codes, got.skipped, seen = got.codes.map(::key).toSet())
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
        val plan = planCodeImport(entries, codes)
        val byId = entries.associateBy { it.id }
        val newLogins = ArrayList<Entry>()
        val attach = ArrayList<Pair<Entry, Totp>>()
        fun attachOrNew(code: Totp, id: String?) {
            val old = id?.let { byId[it] }
            if (old != null && old.totp == null && !old.deleted) {
                attach.add(old to code)
            } else {
                val site = CodeSite.of(code.issuer)
                newLogins.add(PasswordImport.newEntry(site, code.account, "", quick = site.isNotEmpty(), totp = code))
            }
        }
        for ((i, code) in codes.withIndex()) {
            when (val p = plan.getOrElse(i) { CodePlacement.NewLogin("") }) {
                is CodePlacement.AlreadyThere -> {}
                is CodePlacement.Attach -> attachOrNew(code, p.entryId)
                is CodePlacement.NewLogin -> attachOrNew(code, null)
                is CodePlacement.Place -> {
                    val c = choice[i]
                    attachOrNew(code, if (c.isNullOrEmpty()) null else c)
                }
            }
        }
        return Actions(newLogins, attach)
    }
}

/** A starting site for a new login from a code's issuer. */
object CodeSite {
    fun of(issuer: String): String {
        val s = issuer.lowercase().filter { !it.isWhitespace() }
        return if ('.' in s) Sites.clean(s) else ""
    }
}
