package com.vulti.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CardFillTest {
    @Test fun expiryFormsAllReadAsMonthAndTwoDigitYear() {
        assertEquals(4 to 29, CardForm.monthYear("04/29"))
        assertEquals(4 to 29, CardForm.monthYear("4/2029"))
        assertEquals(12 to 30, CardForm.monthYear("12-30"))
        assertEquals(1 to 27, CardForm.monthYear("0127"))
        assertNull(CardForm.monthYear("13/29"))
        assertNull(CardForm.monthYear("soon"))
    }

    /** A label tells a card by its last four digits, and never shows a whole number. */
    @Test fun aLabelNeverHasAWholeNumber() {
        fun label(number: String) = CardForm.label(uniffi.vulti_ffi.Entry("c", "", "", "", "", false, 1u, 1u, false,
            item = uniffi.vulti_ffi.Item("card", " Gym ", mapOf("number" to number), "")))
        assertEquals("Gym ending 1111", label("4111 1111 1111 1111"))
        assertEquals("Gym ending 5678", label("12345678"))
        assertEquals("Gym", label("1234567"))
        assertEquals("Gym", label("4321"))
        assertEquals("Gym", label(""))
    }

    /** A bank's payment page: cardholderName, creditCardNumber, expiryDateMonth, expiryDateYear, cvn. */
    @Test fun aBanksFieldNamesAreKnown() {
        fun kind(vararg names: String) = CardForm.byName(names.map { it.lowercase() })
        assertEquals(CardForm.Kind.HOLDER, kind("cardholderName"))
        assertEquals(CardForm.Kind.NUMBER, kind("creditCardNumber"))
        assertEquals(CardForm.Kind.MONTH, kind("expiryDateMonth"))
        assertEquals(CardForm.Kind.YEAR, kind("expiryDateYear"))
        assertEquals(CardForm.Kind.CVV, kind("cvn"))
        assertEquals(CardForm.Kind.CVV, kind("securityCode"))
        // As before.
        assertEquals(CardForm.Kind.MONTH, kind("exp_month"))
        assertEquals(CardForm.Kind.YEAR, kind("expirationYY"))
        assertEquals(CardForm.Kind.EXPIRY, kind("expiryDate"))
        assertEquals(CardForm.Kind.CVV, kind("card_cvv"))
        assertNull(kind("username"))
        assertNull(kind("convert"))
    }
}
