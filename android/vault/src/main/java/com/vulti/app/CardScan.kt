// "Scan card" (docs/APP-UI.md "Cards, IDs, Wi-Fi, notes and SSH keys"):
// from the lines of text read off the front of a card, the cardholder, the
// number and the expiry. Never the CVV: it is on the back, and the user
// types it. The parser is the core's (`card_scan.rs`), the Apple app's too;
// a JVM unit test checks it (src/test, CardScanTest).
package com.vulti.app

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
        val found = readCardFront(lines)
        // The core says where the number is, so that it sends none back.
        val number = found.number?.let { place ->
            lines.asSequence().flatMap { it.asSequence() }.filter { it in '0'..'9' }
                .drop(place.skip.toInt()).take(place.count.toInt()).joinToString("")
        }
        return Found(found.cardholder, number, found.expiry)
    }
}
