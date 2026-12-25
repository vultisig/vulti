package com.vulti.engine

import uniffi.vulti_ffi.OwnIdentityCheck
import uniffi.vulti_ffi.checkOwnIdentity
import java.security.MessageDigest
import java.text.DateFormat
import java.util.Date

/**
 * The identity check at launch: this device's own identity (P-256 key, 65
 * bytes, then the ML-DSA key) against the roster it keeps. A mismatch means
 * its key changed after the other devices pinned it, and every pairing with
 * them fails as UnknownDevice; the app says so instead (the 2026-12-20
 * incident, where a Mac and an iPhone got new ML-DSA keys in silence).
 * Same rules as the Apple apps' `IdentityCheck` (Storage.swift).
 */
object IdentityCheck {
    enum class Result { OK, KEY_CHANGED, PQ_CHANGED }

    private const val EC_LENGTH = 65

    private fun ec(pin: ByteArray) = pin.copyOfRange(0, minOf(EC_LENGTH, pin.size))

    /**
     * [own] against the roster: OK when an entry is exactly [own] (or there
     * is no roster); PQ_CHANGED when an entry has its P-256 key and another
     * ML-DSA key; KEY_CHANGED when no entry has its P-256 key.
     */
    fun compare(own: ByteArray, roster: Map<Int, ByteArray>?): Result {
        if (roster.isNullOrEmpty()) return Result.OK
        if (RustCore.roster) return when (checkOwnIdentity(own, roster.values.toList())) {
            OwnIdentityCheck.SAME -> Result.OK
            OwnIdentityCheck.KEY_CHANGED -> Result.KEY_CHANGED
            OwnIdentityCheck.PQ_CHANGED -> Result.PQ_CHANGED
        }
        if (roster.values.any { it.contentEquals(own) }) return Result.OK
        return if (roster.values.any { it.size >= EC_LENGTH && ec(it).contentEquals(ec(own)) }) Result.PQ_CHANGED else Result.KEY_CHANGED
    }

    /** The line the app shows for a mismatch; null for none. */
    fun message(r: Result, changedAtMs: Long?): String? {
        if (r == Result.OK) return null
        val on = changedAtMs?.let { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it)) }
        // Only its ML-DSA key: an unlock refreshes it. A new P-256 key is Add device's.
        if (r == Result.PQ_CHANGED) return if (on != null) tr("This device's key changed on {0}, so your other devices no longer recognise it. Unlock here and scan the code with another device to refresh it.", on)
            else tr("This device's key changed, so your other devices no longer recognise it. Unlock here and scan the code with another device to refresh it.")
        return if (on != null) tr("This device's key changed on {0}, so your other devices no longer recognise it. Add it again with Add device.", on)
            else tr("This device's key changed, so your other devices no longer recognise it. Add it again with Add device.")
    }

    /** The line for an identity that is gone (no key or seed, with a vault here). */
    val LOST_MESSAGE: String get() = tr("This device's key is missing, so your other devices can't reach it. Make a new key, then add this device again with Add device.")

    /** Short fingerprints for the log: the first 8 bytes of SHA-256 of each half of a pin (never secret material). */
    fun fingerprint(pin: ByteArray): String {
        fun fp(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).copyOf(8).joinToString("") { "%02x".format(it) }
        val pq = if (pin.size > EC_LENGTH) pin.copyOfRange(EC_LENGTH, pin.size) else ByteArray(0)
        return "p256=${fp(ec(pin))} mldsa=${if (pq.isEmpty()) "none" else fp(pq)}"
    }

    /**
     * The launch line: own fingerprints (or why there are none), when the
     * key was stored, and the roster's, with the check's result. Read on the
     * Pixel with `adb logcat -d -s Vulti | grep "identity check"`.
     */
    fun line(own: ByteArray?, lost: List<String>?, roster: Map<Int, ByteArray>?, createdAtMs: Long?): String {
        val sb = StringBuilder("identity check: ")
        sb.append(when {
            own != null -> "own ${fingerprint(own)}"
            lost != null -> "own LOST (not stored: ${lost.joinToString(", ")})"
            else -> "own unreadable"
        })
        sb.append(", key stored ").append(createdAtMs?.let { java.time.Instant.ofEpochMilli(it).toString() } ?: "unknown")
        if (roster == null) sb.append("; no main vault roster") else {
            sb.append("; roster: ").append(roster.toSortedMap().entries.joinToString(" ") { (id, pin) ->
                "$id${if (own != null && pin.contentEquals(own)) " (me)" else ""}=[${fingerprint(pin)}]"
            })
            if (own != null) sb.append("; check: ").append(compare(own, roster))
        }
        return sb.toString()
    }
}
