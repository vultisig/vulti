package com.vulti.desktop.core

import com.vulti.engine.Words
import com.vulti.engine.say
import com.vulti.engine.tr
import com.vulti.engine.trn
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The apps' languages (engine/Words.kt, i18n/words). */
class WordsTest {
    private val before = Words.preferred
    @AfterTest fun back() { Words.preferred = before }
    private fun speak(vararg tags: String) { Words.preferred = { tags.map(Locale::forLanguageTag) } }

    @Test fun `the first language there is, else English`() {
        fun pick(vararg tags: String) = Words.pick(tags.map(Locale::forLanguageTag))
        assertEquals("de", pick("de-CH"))
        assertEquals("es", pick("ca-ES", "es-ES"))
        assertEquals("en", pick("en-AU", "de-DE"))
        assertEquals("en", pick("sv-SE"))
        assertEquals("pt-BR", pick("pt-PT"))
        assertEquals("zh-Hans", pick("zh-Hans-CN"))
        assertEquals("zh-Hans", pick("zh-CN"))
        assertEquals("en", pick("zh-TW"))
        assertEquals("en", pick("zh-Hant-HK"))
    }

    @Test fun `the same text in two languages, and what has no translation as it is`() {
        speak("de")
        assertEquals("Abrufen: a.com", tr("Get: {0}", "a.com"))
        assertEquals("no such text 7", tr("no such text {0}", 7))
        assertEquals("handshake failed", say("handshake failed"))
        speak("sv")
        assertEquals("Get: a.com", tr("Get: {0}", "a.com"))
        assertEquals("1 login", trn(1, "{0} logins"))
    }

    @Test fun `each language's own plural forms`() {
        speak("pl")
        assertEquals(listOf("1 konto", "2 konta", "5 kont", "12 kont", "22 konta", "25 kont"), listOf(1, 2, 5, 12, 22, 25).map { trn(it, "{0} logins") })
        speak("ja")
        assertEquals("1件のログイン情報", trn(1, "{0} logins"))
        speak("fr")
        assertEquals("0 identifiant", trn(0, "{0} logins"))
    }

    @Test fun `the core's lines, with a value in them`() {
        speak("de")
        for (line in listOf("Get for bank.com", "Used 23 times · mostly on iPhone", "Takes about 1,200 years to guess.", "In the decoy vault: Get for a.com"))
            assert(say(line) != line) { "still English: $line" }
        assert("bank.com" in say("Get for bank.com"))
        assert("iPhone" in say("Used 23 times · mostly on iPhone"))
    }
}
