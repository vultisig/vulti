// "Scan card": the parser of the text read off a card's front (CardScan.kt).
// The same cases as the Apple harness's CardScanTest (VultiHarness --card-scan).
package com.vulti.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CardScanTest {
    @Test fun aLetterWithItsAccentApartIsALetter() {
        assertEquals("ZOE\u0308 SMITH", CardScan.read(listOf("ZOE\u0308 SMITH")).cardholder)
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
