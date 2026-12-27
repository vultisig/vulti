// Docs, Privacy and Terms in Settings: the site's pages as data
// (https://vulti.org/help.json, made by scripts/build-help.py), downloaded
// when one is opened and drawn by the app itself. The last copy is kept, so
// help opens at once and offline after the first time. Shared by Android and
// the desktop app.
package com.vulti.engine

import java.io.File
import java.net.HttpURLConnection
import java.net.URL

object HelpPages {
    const val BASE = "https://vulti.org/"
    const val URL_JSON = BASE + "help.json"
    /** The pages in a browser, when there is no copy and no network. */
    const val DOCS_PAGE = BASE + "docs.html"
    private const val MAX = 2 * 1024 * 1024

    sealed interface Block {
        data class Heading(val text: String) : Block
        data class Para(val text: String) : Block
        data class Bullets(val items: List<String>, val ordered: Boolean) : Block
        data class Table(val head: List<String>, val rows: List<List<String>>) : Block
    }

    data class Image(val light: String, val dark: String, val alt: String) {
        fun url(dark: Boolean) = BASE + (if (dark) this.dark else light)
    }

    data class Topic(val id: String, val group: String, val title: String, val desc: String,
                     val use: List<Block>, val image: Image?, val tech: List<Block>)

    data class Page(val title: String, val intro: List<String>, val updated: String, val note: String?, val body: List<Block>)

    data class Help(val title: String, val intro: String, val topics: List<Topic>, val privacy: Page, val terms: Page) {
        /** The topics under their group names, in order. */
        val groups: List<Pair<String, List<Topic>>>
            get() = topics.groupBy { it.group }.toList()
        fun topic(id: String) = topics.firstOrNull { it.id == id }
    }

    /**
     * What the browser opens for a link in the pages: an https address, or a
     * page of the site. Null for any other kind of address: the pages come
     * from the network, and another app must not be opened by one.
     */
    fun address(link: String): String? = when {
        link.startsWith("https://", ignoreCase = true) -> link
        link.contains(':') -> null
        else -> BASE + link
    }

    /** Which page Settings opened. */
    enum class Kind { DOCS, PRIVACY, TERMS }

    // ------------------------------------------------------------ the file

    fun parse(text: String): Help {
        val o = Json.parseObject(text)
        if ((o["v"] as? Number)?.toInt() != 1) throw JsonException("help.json: unknown version")
        val d = o.o("docs")
        return Help(d.s("title"), d.s("intro"), d.l("topics").map { topic(it as JsonObject) }, page(o.o("privacy")), page(o.o("terms")))
    }

    private fun topic(t: JsonObject) = Topic(
        t.s("id"), t.s("group"), t.s("title"), t.s("desc"), blocks(t.l("use")),
        (t["image"] as? JsonObject)?.let { Image(it.s("light"), it.s("dark"), it["alt"] as? String ?: "") },
        blocks(t.l("tech")),
    )

    private fun page(p: JsonObject) = Page(p.s("title"), p.l("intro").map { it as String }, p["updated"] as? String ?: "",
        p["note"] as? String, blocks(p.l("body")))

    private fun blocks(list: List<Any?>): List<Block> = list.mapNotNull { b ->
        val o = b as? JsonObject ?: return@mapNotNull null
        when {
            "h" in o -> Block.Heading(o.s("h"))
            "p" in o -> Block.Para(o.s("p"))
            "ul" in o -> Block.Bullets(o.l("ul").map { it as String }, false)
            "ol" in o -> Block.Bullets(o.l("ol").map { it as String }, true)
            "table" in o -> o.o("table").let { t ->
                Block.Table(t.l("head").map { it as String }, t.l("rows").map { r -> (r as List<*>).map { it as String } })
            }
            else -> null // a newer kind of block: left out
        }
    }

    private fun JsonObject.s(k: String) = this[k] as? String ?: throw JsonException("help.json: missing $k")
    private fun JsonObject.l(k: String) = this[k] as? List<Any?> ?: throw JsonException("help.json: missing $k")
    @Suppress("UNCHECKED_CAST")
    private fun JsonObject.o(k: String) = this[k] as? JsonObject ?: throw JsonException("help.json: missing $k")

    // ------------------------------------------------------- the download

    private fun file(dir: File) = File(dir, "help.json")

    /** The copy from last time, if any. */
    fun cached(dir: File): Help? = try { parse(file(dir).readText()) } catch (e: Exception) { null }

    /** Downloads the pages and keeps them (only a copy that reads). Blocking: call off the main thread. */
    fun download(dir: File): Help {
        val c = URL(URL_JSON).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15_000
            c.readTimeout = 15_000
            c.setRequestProperty("Accept", "application/json")
            if (c.responseCode != 200) throw java.io.IOException("help: HTTP ${c.responseCode}")
            val bytes = c.inputStream.use { s ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = s.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX) throw java.io.IOException("help: too big")
                }
                out.toByteArray()
            }
            val text = bytes.toString(Charsets.UTF_8)
            val help = parse(text)
            dir.mkdirs()
            val tmp = File(dir, "help.json.tmp")
            tmp.writeText(text)
            tmp.renameTo(file(dir))
            return help
        } finally {
            c.disconnect()
        }
    }

    // ---------------------------------------------------------- the text

    /**
     * A run of text in one style. [link]: "#topic" (another topic),
     * "privacy", "terms" or a web address.
     */
    data class Span(val text: String, val bold: Boolean = false, val code: Boolean = false, val link: String? = null)

    /** **bold**, `code` and [label](link), with \ escaping a mark. */
    fun spans(text: String): List<Span> {
        val out = mutableListOf<Span>()
        fun run(s: String, bold: Boolean, link: String?) {
            val buf = StringBuilder()
            var b = bold
            var i = 0
            fun flush() { if (buf.isNotEmpty()) { out += Span(buf.toString(), b, false, link); buf.clear() } }
            while (i < s.length) {
                val ch = s[i]
                when {
                    ch == '\\' && i + 1 < s.length -> { buf.append(s[i + 1]); i += 2 }
                    s.startsWith("**", i) -> { flush(); b = !b; i += 2 }
                    ch == '`' -> {
                        val end = s.indexOf('`', i + 1)
                        if (end < 0) { buf.append(ch); i++ } else {
                            flush(); out += Span(s.substring(i + 1, end), b, true, link); i = end + 1
                        }
                    }
                    ch == '[' && link == null -> {
                        val close = closing(s, i)
                        if (close > 0 && close + 1 < s.length && s[close + 1] == '(' && s.indexOf(')', close).let { it > 0 }) {
                            val end = s.indexOf(')', close)
                            flush()
                            run(s.substring(i + 1, close), b, s.substring(close + 2, end))
                            i = end + 1
                        } else { buf.append(ch); i++ }
                    }
                    else -> { buf.append(ch); i++ }
                }
            }
            flush()
        }
        run(text, false, null)
        return out
    }

    /** The ] that closes the [ at [open], skipping escaped ones. */
    private fun closing(s: String, open: Int): Int {
        var i = open + 1
        while (i < s.length) {
            if (s[i] == '\\') { i += 2; continue }
            if (s[i] == ']') return i
            i++
        }
        return -1
    }
}
