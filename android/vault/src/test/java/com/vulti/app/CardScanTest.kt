// "Scan card": the parser of the text read off a card's front (CardScan.kt).
// The same cases as the Apple harness's CardScanTest (VultiHarness --card-scan).
package com.vulti.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.vulti_ffi.readCardFront

class CardScanTest {
    /** The core's parser and the Kotlin there was. */
    @Test fun before() {
        for (lines in listOf(listOf("MY BANK", "4111 1111 1111 1111", "VALID THRU 04/27", "JANE Q SMITH"), listOf("4111-1111", "1111-1111"), emptyList(),
            listOf("", "JO. O'BRIEN"), listOf("1", "2 4111 1111 1111 1111", "01/30"), listOf("LINE ONE\nJANE SMITH"))) {
            val found = readCardFront(lines)
            val before = CardScanBefore.read(lines)
            assertEquals(before, CardScan.read(lines))
            assertEquals(before.number?.length?.toUInt(), found.number?.count)
        }
        // Where they differ: a letter with its accent apart is a letter.
        assertEquals("ZOE\u0308 SMITH", readCardFront(listOf("ZOE\u0308 SMITH")).cardholder)
        assertNull(CardScanBefore.read(listOf("ZOE\u0308 SMITH")).cardholder)
    }

    @Test fun front() {
        val f = CardScan.read(listOf("MY BANK", "DEBIT", "4111 1111 1111 1111", "VALID", "THRU", "04/27", "JANE Q SMITH", "VISA"))
        assertEquals(CardScan.Found("JANE Q SMITH", "4111111111111111", "04/27"), f)
        // The card kind's field keys, and no CVV.
        assertEquals(mapOf("cardholder" to "JANE Q SMITH", "number" to "4111111111111111", "expiry" to "04/27"), f.fields)
    }

    @Test fun number() {
        assertNull("fails the Luhn check", CardScan.read(listOf("4111 1111 1111 1112")).number)
        assertEquals("378282246310005", CardScan.read(listOf("3782 822463 10005")).number)
        assertEquals("read in two pieces", "5555555555554444", CardScan.read(listOf("5555 5555", "5555 4444")).number)
        assertEquals("the date after it is not part of it", "4111111111111111", CardScan.read(listOf("4111 1111 1111 1111 12/27")).number)
    }

    @Test fun expiry() {
        assertEquals("09/29", CardScan.read(listOf("VALID FROM 01/22", "VALID THRU 09/2029")).expiry)
        assertEquals("without a label, the later date", "09/26", CardScan.read(listOf("01/22   09/26")).expiry)
        assertNull("month 01 to 12 only", CardScan.read(listOf("13/27", "00/25")).expiry)
    }

    @Test fun cardholder() {
        assertNull(CardScan.read(listOf("MASTERCARD", "VALID THRU", "PLATINUM DEBIT")).cardholder)
        assertNull("capitals only", CardScan.read(listOf("Jane Smith")).cardholder)
        assertNull("two words or more", CardScan.read(listOf("JANE")).cardholder)
        assertTrue("nothing from a card's back", CardScan.read(listOf("CVV 123", "SIGNATURE")).isEmpty)
    }
}
