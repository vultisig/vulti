// Minimal JSON for the protocol frames: objects, arrays, strings, numbers,
// booleans and null. Kept dependency-free so the engine runs unchanged on
// Android and on the desktop JVM (where org.json does not exist).
package com.vulti.engine

typealias JsonObject = Map<String, Any?>

class JsonException(message: String) : Exception(message)

object Json {
    fun parse(text: String): Any? {
        val p = Parser(text)
        p.ws()
        val v = p.value()
        p.ws()
        if (p.i != text.length) throw JsonException("trailing data")
        return v
    }

    fun parseObject(text: String): JsonObject {
        @Suppress("UNCHECKED_CAST")
        return parse(text) as? JsonObject ?: throw JsonException("not an object")
    }

    /**
     * [parseObject], with the top-level member [raw] kept as its text
     * ([Raw]; null stays null): a JSON-RPC id goes back exactly as it was
     * sent, also a number too long or too large to hold.
     */
    fun parseObject(text: String, raw: String): JsonObject {
        val p = Parser(text, raw)
        p.ws()
        val v = p.value()
        p.ws()
        if (p.i != text.length) throw JsonException("trailing data")
        @Suppress("UNCHECKED_CAST")
        return v as? JsonObject ?: throw JsonException("not an object")
    }

    /** Text put into [write]'s output as it is: valid JSON already. */
    class Raw(val text: String) {
        override fun equals(other: Any?) = other is Raw && other.text == text
        override fun hashCode() = text.hashCode()
        override fun toString() = text
    }

    fun write(value: Any?): String = StringBuilder().also { write(value, it) }.toString()

    private fun write(v: Any?, out: StringBuilder) {
        when (v) {
            null -> out.append("null")
            is String -> str(v, out)
            is Raw -> out.append(v.text)
            is Boolean -> out.append(v)
            is Int, is Long, is Short, is Byte -> out.append(v.toString())
            is UByte -> out.append(v.toInt())
            is UInt -> out.append(v.toLong())
            is Number -> out.append(v.toString())
            is Map<*, *> -> {
                out.append('{')
                var first = true
                for ((k, value) in v) {
                    if (!first) out.append(',')
                    first = false
                    str(k.toString(), out)
                    out.append(':')
                    write(value, out)
                }
                out.append('}')
            }
            is Iterable<*> -> {
                out.append('[')
                var first = true
                for (item in v) {
                    if (!first) out.append(',')
                    first = false
                    write(item, out)
                }
                out.append(']')
            }
            else -> throw JsonException("cannot encode ${v::class.java.name}")
        }
    }

    /** A character a string cannot hold as it is: a quote, a backslash, or a control character. */
    private val special = java.util.regex.Pattern.compile("[\"\\\\\\x00-\\x1f]")

    /**
     * Runs of characters that need no escape go out whole, found by the
     * platform's matcher: a vault's blob is megabytes of base64, and a loop
     * over its characters here takes seconds in a debug build on a phone.
     */
    private fun str(s: String, out: StringBuilder) {
        out.ensureCapacity(out.length + s.length + 2)
        out.append('"')
        var from = 0
        // A short string (most of them: ids, names) is quicker to look over here than to give a matcher.
        val m = if (s.length < 256) null else special.matcher(s)
        var k = 0
        while (true) {
            val i = if (m != null) { if (m.find()) m.start() else break } else {
                while (k < s.length && s[k] >= ' ' && s[k] != '"' && s[k] != '\\') k++
                if (k == s.length) break
                k++
            }
            out.append(s.substring(from, i))
            from = i + 1
            when (val c = s[i]) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else -> out.append(String.format("\\u%04x", c.code))
            }
        }
        out.append(if (from == 0) s else s.substring(from))
        out.append('"')
    }

    /** [keep]: the member of the outermost object that stays [Raw]. */
    private class Parser(val s: String, val keep: String? = null) {
        var i = 0
        var depth = 0

        /**
         * One matcher for the whole text, only ever moved forward: a restart
         * at each string (find(i)) copies the text again on Android, which
         * made a summary of a few thousand ids take seconds.
         */
        private val m = special.matcher(s)
        private var next = -1

        /** Where the first quote, backslash or control character at or after [from] is, or -1. */
        fun special(from: Int): Int {
            while (next != Int.MAX_VALUE && next < from) next = if (m.find()) m.start() else Int.MAX_VALUE
            return if (next == Int.MAX_VALUE) -1 else next
        }

        fun ws() {
            while (i < s.length && (s[i] == ' ' || s[i] == '\n' || s[i] == '\r' || s[i] == '\t')) i++
        }

        fun fail(what: String): Nothing = throw JsonException("$what at $i")

        fun value(): Any? {
            if (i >= s.length) fail("unexpected end")
            return when (val c = s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> string()
                't' -> lit("true", true)
                'f' -> lit("false", false)
                'n' -> lit("null", null)
                else -> if (c == '-' || c in '0'..'9') number() else fail("unexpected '$c'")
            }
        }

        fun lit(word: String, v: Any?): Any? {
            if (!s.startsWith(word, i)) fail("bad literal")
            i += word.length
            return v
        }

        fun nest() { if (++depth > 32) fail("too deep") }

        fun obj(): JsonObject {
            nest()
            i++
            val m = LinkedHashMap<String, Any?>()
            ws()
            if (i < s.length && s[i] == '}') { i++; depth--; return m }
            while (true) {
                ws()
                if (i >= s.length || s[i] != '"') fail("expected key")
                val k = string()
                ws()
                if (i >= s.length || s[i] != ':') fail("expected ':'")
                i++
                ws()
                val from = i
                m[k] = if (keep == null || depth != 1 || k != keep) value() else {
                    val number = i < s.length && (s[i] == '-' || s[i] in '0'..'9')
                    val v = if (number) number(held = false) else value()
                    v?.let { Raw(s.substring(from, i)) }
                }
                ws()
                if (i >= s.length) fail("unexpected end")
                when (s[i++]) {
                    ',' -> continue
                    '}' -> { depth--; return m }
                    else -> fail("expected ',' or '}'")
                }
            }
        }

        fun arr(): List<Any?> {
            nest()
            i++
            val l = ArrayList<Any?>()
            ws()
            if (i < s.length && s[i] == ']') { i++; depth--; return l }
            while (true) {
                ws()
                l.add(value())
                ws()
                if (i >= s.length) fail("unexpected end")
                when (s[i++]) {
                    ',' -> continue
                    ']' -> { depth--; return l }
                    else -> fail("expected ',' or ']'")
                }
            }
        }

        fun string(): String {
            i++
            // Runs with no escape are taken whole (a string with none is one substring), as in `str`.
            var b: StringBuilder? = null
            var from = i
            while (true) {
                i = special(i).takeIf { it >= 0 } ?: fail("unterminated string")
                val c = s[i++]
                when {
                    c == '"' -> return b?.append(s.substring(from, i - 1))?.toString() ?: s.substring(from, i - 1)
                    c == '\\' -> {
                        val out = b ?: StringBuilder().also { b = it }
                        out.append(s.substring(from, i - 1))
                        if (i >= s.length) fail("bad escape")
                        when (val e = s[i++]) {
                            '"' -> out.append('"'); '\\' -> out.append('\\'); '/' -> out.append('/')
                            'b' -> out.append('\b'); 'f' -> out.append('\u000C'); 'n' -> out.append('\n')
                            'r' -> out.append('\r'); 't' -> out.append('\t')
                            'u' -> {
                                // Four hex digits and nothing else: toInt(16) alone takes a sign too.
                                if (i + 4 > s.length) fail("bad \\u")
                                var u = 0
                                for (k in i until i + 4) {
                                    val d = when (val h = s[k]) {
                                        in '0'..'9' -> h - '0'
                                        in 'a'..'f' -> h - 'a' + 10
                                        in 'A'..'F' -> h - 'A' + 10
                                        else -> fail("bad \\u")
                                    }
                                    u = u * 16 + d
                                }
                                out.append(u.toChar())
                                i += 4
                            }
                            else -> fail("bad escape '$e'")
                        }
                        from = i
                    }
                    else -> fail("control character in string")
                }
            }
        }

        fun number(held: Boolean = true): Any {
            val start = i
            // RFC 8259: no leading zero, a digit on both sides of the point, ASCII digits only.
            fun digits() {
                val from = i
                while (i < s.length && s[i] in '0'..'9') i++
                if (i == from) fail("bad number")
            }
            if (s[i] == '-') i++
            if (i < s.length && s[i] == '0') i++ else digits()
            var whole = true
            if (i < s.length && s[i] == '.') { i++; digits(); whole = false }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                digits(); whole = false
            }
            if (!held) return 0
            val t = s.substring(start, i)
            return (if (whole) t.toLongOrNull() else null) ?: t.toDouble().takeIf { it.isFinite() } ?: fail("bad number")
        }
    }
}

// Typed accessors that turn malformed frames into protocol errors.
fun JsonObject.str(key: String): String = this[key] as? String ?: throw ProtocolException("missing \"$key\"")
fun JsonObject.int(key: String): Int = (this[key] as? Number)?.toLong()?.takeIf { it in 0..255 && (this[key] !is Double) }?.toInt()
    ?: throw ProtocolException("missing or bad \"$key\"")
fun JsonObject.obj(key: String): JsonObject {
    @Suppress("UNCHECKED_CAST")
    return this[key] as? JsonObject ?: throw ProtocolException("missing \"$key\"")
}
/** Base64 in JSON, or the bytes themselves: a raw frame's attachment ([RawFrames]). */
fun JsonObject.bytes(key: String): ByteArray = this[key] as? ByteArray ?: B64.decode(str(key))
val JsonObject.type: String? get() = this["t"] as? String
