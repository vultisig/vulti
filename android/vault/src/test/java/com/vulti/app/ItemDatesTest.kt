package com.vulti.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.util.Locale

class ItemDatesTest {
    @Test fun parsesOnlyValidIsoDates() {
        assertEquals(LocalDate.of(2031, 7, 8), ItemDates.parse("2031-07-08"))
        assertEquals(LocalDate.of(2024, 2, 29), ItemDates.parse("2024-02-29"))
        assertNull(ItemDates.parse("2023-02-29"))
        assertNull(ItemDates.parse("2031-13-01"))
        assertNull(ItemDates.parse("2031-7-8"))
        assertNull(ItemDates.parse("08/07/2031"))
        assertNull(ItemDates.parse(" 2031-07-08"))
        assertNull(ItemDates.parse("+2031-07-08"))
        assertNull(ItemDates.parse(""))
    }

    @Test fun readableUsesTheLocaleOrKeepsTheText() {
        assertEquals("8 Jul 2031", ItemDates.readable("2031-07-08", Locale.UK))
        assertEquals("Jul 8, 2031", ItemDates.readable("2031-07-08", Locale.US))
        assertEquals("July 2031", ItemDates.readable("July 2031", Locale.UK))
        assertEquals("", ItemDates.readable("", Locale.UK))
    }

    @Test fun utcMillisRoundTripWithoutShifting() {
        assertEquals(0L, ItemDates.toUtcMillis("1970-01-01"))
        assertEquals(1_941_235_200_000L, ItemDates.toUtcMillis("2031-07-08"))
        assertEquals("2031-07-08", ItemDates.fromUtcMillis(1_941_235_200_000L))
        // Any time within the UTC day is that day.
        assertEquals("2031-07-08", ItemDates.fromUtcMillis(1_941_235_200_000L + 86_399_999L))
        assertEquals("1950-01-31", ItemDates.fromUtcMillis(ItemDates.toUtcMillis("1950-01-31")!!))
        assertNull(ItemDates.toUtcMillis("soon"))
        assertEquals(ItemDates.toUtcMillis("2026-12-05"), ItemDates.todayUtcMillis(LocalDate.of(2026, 12, 5)))
    }
}
