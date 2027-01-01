package icu.samoilov.archiver.bridge.net

/**
 * Just enough JSON for the protocol. Android's own reader is an empty stub in JVM tests, and it follows nested brackets
 * from a stranger until the stack runs out; this one stops at [DEPTH]. Two equal keys are an error, not a surprise.
 */
internal object Json {
    private const val DEPTH = 8

    class Bad(what: String) : Exception(what)

    fun read(text: String): Any? = Reader(text).run { value(0).also { space(); if (at != text.length) throw Bad("text after the end") } }

    fun write(value: Any?): String = StringBuilder().also { put(it, value) }.toString()

    private fun put(out: StringBuilder, value: Any?) {
        when (value) {
            null, is Boolean, is Number -> out.append(value.toString())
            is Map<*, *> -> { out.append('{'); value.entries.forEachIndexed { i, (k, v) -> if (i > 0) out.append(','); put(out, k.toString()); out.append(':'); put(out, v) }; out.append('}') }
            is Collection<*> -> { out.append('['); value.forEachIndexed { i, v -> if (i > 0) out.append(','); put(out, v) }; out.append(']') }
            else -> {
                out.append('"')
                for (c in value.toString()) when {
                    c == '"' || c == '\\' -> out.append('\\').append(c)
                    c < ' ' || c.isSurrogate() || c == '\u2028' || c == '\u2029' -> out.append("\\u%04x".format(c.code))
                    else -> out.append(c)
                }
                out.append('"')
            }
        }
    }

    private class Reader(val text: String) {
        var at = 0

        fun space() { while (at < text.length && text[at] in " \t\r\n") at++ }
        fun peek(): Char { space(); return text.getOrNull(at) ?: throw Bad("cut short") }
        fun expect(c: Char) { if (peek() != c) throw Bad("no $c at $at"); at++ }

        fun value(depth: Int): Any? {
            if (depth > DEPTH) throw Bad("too deep")
            return when (val c = peek()) {
                '{' -> map(depth)
                '[' -> list(depth)
                '"' -> string()
                't' -> word("true", true)
                'f' -> word("false", false)
                'n' -> word("null", null)
                else -> if (c == '-' || c in '0'..'9') number() else throw Bad("unexpected sign at $at")
            }
        }

        fun map(depth: Int): Map<String, Any?> {
            val map = LinkedHashMap<String, Any?>()
            at++
            if (peek() == '}') { at++; return map }
            while (true) {
                if (peek() != '"') throw Bad("no key at $at")
                val key = string()
                expect(':')
                if (key in map) throw Bad("a key twice")
                map[key] = value(depth + 1)
                if (peek() == ',') at++ else { expect('}'); return map }
            }
        }

        fun list(depth: Int): List<Any?> {
            val list = ArrayList<Any?>()
            at++
            if (peek() == ']') { at++; return list }
            while (true) {
                list += value(depth + 1)
                if (peek() == ',') at++ else { expect(']'); return list }
            }
        }

        fun word(word: String, value: Any?): Any? { if (!text.startsWith(word, at)) throw Bad("unexpected word at $at"); at += word.length; return value }

        fun number(): Number {
            val start = at
            while (at < text.length && (text[at] in '0'..'9' || text[at] in "+-.eE")) at++
            val part = text.substring(start, at)
            if (part.length > 40) throw Bad("a number too long")
            return part.toLongOrNull() ?: part.toDoubleOrNull() ?: throw Bad("not a number at $start")
        }

        fun string(): String {
            val out = StringBuilder()
            at++
            while (true) {
                val c = text.getOrNull(at++) ?: throw Bad("cut short")
                when {
                    c == '"' -> return out.toString()
                    c < ' ' -> throw Bad("a control character")
                    c != '\\' -> out.append(c)
                    else -> when (val e = text.getOrNull(at++) ?: throw Bad("cut short")) {
                        '"', '\\', '/' -> out.append(e)
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000C')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            val hex = text.substring(at, minOf(at + 4, text.length))
                            if (hex.length < 4 || hex.any { it.digitToIntOrNull(16) == null }) throw Bad("a broken escape")
                            out.append(hex.toInt(16).toChar()); at += 4
                        }
                        else -> throw Bad("an unknown escape")
                    }
                }
            }
        }
    }
}
