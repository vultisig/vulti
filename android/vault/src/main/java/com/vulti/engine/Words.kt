// The apps' text in the device's language (i18n/README.md): i18n/words/*.json
// on the classpath, keyed by the English text as it stands in the code. The
// phone, the watch and the desktop all read it here. Not Android's strings.xml:
// the engine, which the desktop and the tests compile too, has text of its own.
//
// Text two devices send each other, text that is stored and text that is
// compared stays English: it is translated only where it is shown ([say]).
package com.vulti.engine

import java.text.NumberFormat
import java.util.Locale

/**
 * [en] in the device's language; {0}, {1} are [values]. scripts/i18n.py finds the text here, so it is always written out.
 * One English word with two meanings: tr("Back||of a card"); what follows || only tells them apart and is never shown.
 */
fun tr(en: String, vararg values: Any?): String = Words.put(Words.current().text(en) ?: en.substringBefore("||"), values)

/** A count: {0} is [n], {1} on are [values], in the form the language has for that number. */
fun trn(n: Number, en: String, vararg values: Any?): String =
    Words.put(Words.current().counted(n.toLong(), en), arrayOf(Words.number(n.toLong()), *values))

/** Marks English text translated later, by [say]: an enum's label, an exception's message. */
fun shown(en: String): String = en

/** English text that comes ready-made ([shown], or the core's: i18n/core.json) in the device's language; anything else as it is. */
fun say(text: String): String = Words.current().ready(text)

object Words {
    val LANGUAGES = listOf("de", "es", "fr", "it", "ja", "ko", "nl", "pl", "pt-BR", "zh-Hans")

    /** The person's languages, best first. Android sets it to the whole list from Settings. */
    @Volatile var preferred: () -> List<Locale> = { listOf(Locale.getDefault(Locale.Category.DISPLAY)) }

    @Volatile private var table: Table? = null
    @Volatile private var made: List<Locale>? = null

    /** The first of [locales] there is; English where it comes before any other, or none is there. */
    fun pick(locales: List<Locale>): String {
        for (l in locales) {
            when (l.language) {
                "en" -> return "en"
                "pt" -> return "pt-BR"
                // Traditional Chinese is another language here.
                "zh" -> if (l.script == "Hans" || (l.script.isEmpty() && l.country !in setOf("TW", "HK", "MO"))) return "zh-Hans"
                else -> if (l.language in LANGUAGES) return l.language
            }
        }
        return "en"
    }

    /** The language shown now. */
    val language: String get() = current().language

    internal fun current(): Table {
        val now = preferred()
        table?.let { if (made == now) return it }
        return synchronized(this) {
            val lang = pick(now)
            val t = table?.takeIf { it.language == lang } ?: Table(lang, read("words/$lang"), if (lang == "en") emptyMap() else read("core"))
            table = t
            made = now
            t
        }
    }

    private fun read(name: String): JsonObject = Words::class.java.getResourceAsStream("/$name.json")
        ?.use { Json.parseObject(it.readBytes().toString(Charsets.UTF_8)) } ?: emptyMap()

    private val HOLE = Regex("\\{(\\d)\\}")
    internal fun put(text: String, values: Array<out Any?>): String = if (values.isEmpty()) text
        else HOLE.replace(text) { m -> values.getOrNull(m.groupValues[1].toInt())?.toString() ?: m.value }

    /** What stands before a number's decimals in the app's language: "." or ",". */
    internal val decimalPoint: Char get() =
        java.text.DecimalFormatSymbols.getInstance(if (language == "en") Locale.getDefault() else Locale.forLanguageTag(language)).decimalSeparator

    internal fun number(n: Long): String = NumberFormat.getIntegerInstance(if (language == "en") Locale.getDefault() else Locale.forLanguageTag(language)).format(n)

    /** A line as a sentence: a capital, and the language's own full stop. */
    fun sentence(line: String): String = line.replaceFirstChar { it.uppercase() }.trimEnd('.', '。') + if (language in setOf("ja", "zh-Hans")) "。" else "."

    /** The plural form for whole numbers (CLDR), as scripts/i18n.py checks them. */
    internal fun form(language: String, n: Long): String = when (language) {
        "ja", "ko", "zh-Hans" -> "other"
        "fr", "pt-BR" -> if (n == 0L || n == 1L) "one" else "other"
        "pl" -> if (n == 1L) "one" else if (n % 10 in 2..4 && n % 100 !in 12..14) "few" else "many"
        else -> if (n == 1L) "one" else "other"
    }

    internal class Table(val language: String, private val words: JsonObject, core: JsonObject) {
        /** The core's lines with values in them: "Get for {0}", what finds one, how its value is shown. */
        private val lines = core.filterKeys { "{0}" in it }.map { (en, how) ->
            Triple(en, Regex(en.split(HOLE).joinToString("(.+)") { Regex.escape(it) }, RegexOption.DOT_MATCHES_ALL), how)
        }

        fun text(en: String): String? = words[en] as? String

        fun counted(n: Long, en: String): String {
            val forms = words[en] as? Map<*, *> ?: return en
            return (forms[form(language, n)] ?: forms["other"] ?: forms["many"]) as? String ?: en
        }

        fun ready(text: String): String {
            if (language == "en") return text
            text(text)?.let { return it }
            for ((en, find, how) in lines) {
                val values = find.matchEntire(text)?.groupValues?.drop(1) ?: continue
                if (how == "count") {
                    val n = values[0].replace(",", "").toLongOrNull() ?: continue
                    return put(counted(n, en), arrayOf(number(n), *values.drop(1).toTypedArray()))
                }
                // "nested": the value is a line of the core's too.
                return put(text(en) ?: return text, (if (how == "nested") listOf(ready(values[0])) + values.drop(1) else values).toTypedArray())
            }
            return text
        }
    }
}
