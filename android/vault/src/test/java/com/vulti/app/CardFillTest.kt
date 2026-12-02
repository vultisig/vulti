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
}
