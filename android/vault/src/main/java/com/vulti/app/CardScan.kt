// "Scan card" (docs/APP-UI.md "Cards, IDs, Wi-Fi, notes and SSH keys"):
// from the lines of text read off the front of a card, the cardholder, the
// number and the expiry. Never the CVV: it is on the back, and the user
// types it. The parser is the core's (`card_scan.rs`), the Apple app's too;
// a JVM unit test checks it (src/test, CardScanTest).
package com.vulti.app

import com.vulti.engine.RustCore
import uniffi.vulti_ffi.readCardFront

object CardScan {
    data class Found(
        val cardholder: String? = null,
        /** Digits only, passing the Luhn check. */
        val number: String? = null,
        /** MM/YY. */
        val expiry: String? = null,
    ) {
        val isEmpty get() = cardholder == null && number == null && expiry == null

        /** The card form's fields that were read (keys of the core's card kind). */
        val fields: Map<String, String>
            get() = buildMap {
                cardholder?.let { put("cardholder", it) }
                number?.let { put("number", it) }
                expiry?.let { put("expiry", it) }
            }
    }

    fun read(lines: List<String>): Found {
        if (!RustCore.cards) return CardScanBefore.read(lines)
        val found = readCardFront(lines)
        // The core says where the number is, so that it sends none back.
        val number = found.number?.let { place ->
            lines.asSequence().flatMap { it.asSequence() }.filter { it in '0'..'9' }
                .drop(place.skip.toInt()).take(place.count.toInt()).joinToString("")
        }
        return Found(found.cardholder, number, found.expiry)
    }
}

/** The parser as it was written here, for [RustCore.cards] off. */
object CardScanBefore {
    /** Words on a card that are not a cardholder's name. */
    private val notNames = setOf(
        "VISA", "MASTERCARD", "MAESTRO", "ELECTRON", "AMEX", "AMERICAN", "EXPRESS", "DISCOVER", "UNIONPAY", "JCB",
        "DINERS", "CLUB", "DEBIT", "CREDIT", "PREPAID", "VALID", "THRU", "THROUGH", "FROM", "EXPIRES", "EXPIRY",
        "EXP", "GOOD", "UNTIL", "MONTH", "YEAR", "MEMBER", "SINCE", "CARD", "BANK", "PLATINUM", "GOLD", "CLASSIC",
        "BUSINESS", "CORPORATE", "WORLD", "ELITE", "SIGNATURE", "INFINITE", "REWARDS", "CONTACTLESS", "STANDARD",
        "PREMIER", "CUSTOMER", "AUTHORIZED", "AUTHORISED", "UNION", "FINANCIAL", "TRUST", "SAVINGS", "INTERNATIONAL",
    )

    fun read(lines: List<String>): CardScan.Found {
        val ls = lines.flatMap { it.lines() }.map { it.trim() }.filter { it.isNotEmpty() }
        return CardScan.Found(cardholder(ls), number(ls), expiry(ls))
    }

    /**
     * The longest run of 13 to 19 digits in groups (spaces or dashes
     * between) that passes the Luhn check; failing that, across two
     * neighbouring lines, as a number read in two pieces.
     */
    fun number(lines: List<String>): String? =
        longest(lines) ?: longest(lines.zipWithNext { a, b -> "$a $b" })

    private fun longest(texts: List<String>): String? {
        var best: String? = null
        for (text in texts) {
            val groups = Regex("""\d+""").findAll(text).toList()
            for (start in groups.indices) {
                val digits = StringBuilder()
                for (j in start until groups.size) {
                    if (j > start) {
                        val gap = text.substring(groups[j - 1].range.last + 1, groups[j].range.first)
                        if (gap.length > 3 || !gap.all { it == ' ' || it == '-' }) break
                    }
                    digits.append(groups[j].value)
                    if (digits.length > 19) break
                    val d = digits.toString()
                    if (d.length >= 13 && luhn(d) && d.length > (best?.length ?: 0)) best = d
                }
            }
        }
        return best
    }

    fun luhn(digits: String): Boolean {
        if (digits.isEmpty() || !digits.all { it in '0'..'9' }) return false
        var sum = 0
        digits.reversed().forEachIndexed { i, c ->
            val v = c - '0'
            sum += if (i % 2 == 1) (v * 2).let { if (it > 9) it - 9 else it } else v
        }
        return sum % 10 == 0
    }

    /**
     * MM/YY or MM/YYYY, month 01 to 12: one by "VALID THRU", "EXP" or
     * "GOOD THRU" (on its line or the line before), otherwise the latest
     * (a "VALID FROM" date is earlier).
     */
    fun expiry(lines: List<String>): String? {
        var labelled: Pair<Int, Int>? = null
        var latest: Pair<Int, Int>? = null
        val date = Regex("""(?<!\d)(0[1-9]|1[0-2]) ?[/\-] ?(\d{4}|\d{2})(?!\d)""")
        lines.forEachIndexed { i, line ->
            for (m in date.findAll(line)) {
                val month = m.groupValues[1].toInt()
                var year = m.groupValues[2].toInt()
                if (year >= 2000) year -= 2000
                if (year !in 0..99) continue
                val near = isExpiryLabel(line) || (i > 0 && isExpiryLabel(lines[i - 1]))
                if (near && labelled == null) labelled = month to year
                val l = latest
                if (l == null || (l.second to l.first).let { (y, mo) -> year > y || (year == y && month > mo) }) latest = month to year
            }
        }
        val (m, y) = labelled ?: latest ?: return null
        return "%02d/%02d".format(m, y)
    }

    private fun isExpiryLabel(line: String): Boolean {
        val u = line.uppercase()
        return listOf("THRU", "THROUGH", "EXP", "GOOD", "UNTIL").any { it in u }
    }

    /**
     * A line of two to four words in capitals, letters only (and . ' -),
     * none of them a network's, a bank's or a label's word; the last such
     * line, as the name is printed below the bank's.
     */
    fun cardholder(lines: List<String>): String? {
        var found: String? = null
        for (line in lines) {
            val words = line.split(" ").filter { it.isNotEmpty() }
            if (words.size !in 2..4 || line.length > 32) continue
            val ok = words.all { w ->
                w.any { it.isLetter() } &&
                    w.all { (it.isLetter() && it.isUpperCase()) || it in ".'-" } &&
                    w.filter { it.isLetter() } !in notNames
            }
            if (!ok || words.count { w -> w.count { it.isLetter() } >= 2 } < 2) continue
            found = words.joinToString(" ")
        }
        return found
    }
}
