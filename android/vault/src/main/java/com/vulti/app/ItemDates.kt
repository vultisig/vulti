// An item's date fields (`ItemField.date`: an ID's Date of birth, Issued and
// Expires) are stored as YYYY-MM-DD. These turn that text into what the form
// and the detail show, and to and from the date picker's UTC milliseconds,
// so no time zone ever moves a date by a day.
package com.vulti.app

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

object ItemDates {
    private val ISO = Regex("""\d{4}-\d{2}-\d{2}""")

    /** [text] as a date when it is exactly a valid YYYY-MM-DD; otherwise null. */
    fun parse(text: String): LocalDate? =
        if (!ISO.matches(text)) null else try { LocalDate.parse(text) } catch (e: Exception) { null }

    /** For reading: "8 Jul 2031" (the locale's medium date); the text as it is when it is not YYYY-MM-DD. */
    fun readable(text: String, locale: Locale = Locale.getDefault()): String =
        parse(text)?.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)) ?: text

    /** The picker's start: [text]'s date at UTC midnight, or null when it is not YYYY-MM-DD. */
    fun toUtcMillis(text: String): Long? = parse(text)?.atStartOfDay(ZoneOffset.UTC)?.toInstant()?.toEpochMilli()

    /** The picker's choice (UTC milliseconds) as stored: YYYY-MM-DD. */
    fun fromUtcMillis(millis: Long): String =
        Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate().format(DateTimeFormatter.ISO_LOCAL_DATE)

    /** Today, as the picker's UTC milliseconds, for an empty field. */
    fun todayUtcMillis(today: LocalDate = LocalDate.now()): Long = today.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
}
