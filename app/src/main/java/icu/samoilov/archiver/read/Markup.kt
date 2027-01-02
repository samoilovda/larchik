package icu.samoilov.archiver.read

import java.io.InputStream
import java.io.Reader
import java.nio.charset.Charset

private fun charset(name: String): Charset = try { Charset.forName(name) } catch (_: IllegalArgumentException) { Charsets.UTF_8 }
private val meta = Regex("""(?i)<meta[^>]{0,200}?charset\s*=\s*['"]?\s*([a-z0-9_:.-]+)""")

private val encoding = Regex("""(?i)encoding\s*=\s*['"]([a-z0-9_:.-]+)['"]""")

internal fun InputStream.characters(): Reader {
    val input = buffered()
    input.mark(4096)
    val bytes = ByteArray(4096)
    var size = 0
    while (size < bytes.size) {
        val n = input.read(bytes, size, bytes.size - size)
        if (n < 0) break
        size += n
    }
    val head = String(bytes, 0, size, Charsets.ISO_8859_1)
    input.reset()
    val charset = when {
        head.startsWith("\u00ff\u00fe") || head.startsWith("\u00fe\u00ff") -> Charsets.UTF_16
        head.startsWith("<\u0000") -> Charsets.UTF_16LE
        head.startsWith("\u0000<") -> Charsets.UTF_16BE
        head.startsWith("<?xml") -> when (val it = encoding.find(head.substringBefore("?>"))?.groupValues?.get(1)?.lowercase()) {
            null, "utf-16", "utf-16le", "utf-16be" -> Charsets.UTF_8
            "koi8r" -> charset("KOI8-R")
            else -> charset(it)
        }
        // What has come this far reads as letters of one byte, whatever it says of two.
        else -> meta.find(head)?.groupValues?.get(1)?.takeIf { !it.startsWith("utf-16", true) && !it.startsWith("utf-32", true) }?.let(::charset) ?: Charsets.UTF_8
    }
    if (head.startsWith("\u00ef\u00bb\u00bf")) repeat(3) { input.read() }
    return input.reader(charset)
}

internal fun String.escape() = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

internal fun String.unescape(): String {
    if ('&' !in this) return this
    val source = this
    return buildString {
        var i = 0
        while (i < source.length) {
            if (i % 8192 == 0) checkRead()
            val c = source[i++]
            if (c != '&') { append(c); continue }
            var end = i
            while (end < source.length && end - i < 12 && source[end] != ';') end++
            val key = if (source.getOrNull(end) == ';') source.substring(i, end) else ""
            val n = when (key) {
                "amp" -> 38
                "lt" -> 60
                "gt" -> 62
                "quot" -> 34
                "apos" -> 39
                "nbsp" -> 160
                "mdash" -> 8212
                "ndash" -> 8211
                "hellip" -> 8230
                "laquo" -> 171
                "raquo" -> 187
                else -> when {
                    key.startsWith("#x", true) -> key.drop(2).toIntOrNull(16)
                    key.startsWith('#') -> key.drop(1).toIntOrNull()
                    else -> null
                }
            }
            if (n == null || n !in 1..0x10ffff || n in 0xd800..0xdfff) append('&')
            else { appendCodePoint(n); i = end + 1 }
        }
    }
}

internal class Node(val name: String, val attrs: Map<String, String> = emptyMap(), val data: String = "") {
    val children = ArrayList<Node>()
    operator fun get(key: String) = attrs[key].orEmpty()
    fun child(key: String) = children.firstOrNull { it.name == key }
    fun all(key: String): Sequence<Node> = sequence {
        for (n in children) {
            checkRead()
            if (n.name == key) yield(n)
            if (n.children.isNotEmpty()) yieldAll(n.all(key))
        }
    }
    fun first(key: String) = all(key).firstOrNull()
    fun text(): String = buildString {
        fun visit(n: Node) {
            checkRead()
            append(n.data)
            n.children.forEach(::visit)
        }
        visit(this@Node)
    }
}

private val void = setOf("br","hr","img","input","link","meta","wbr","base","area","col","embed","param","source","track")

// A small pull reader shared by loose HTML, broken FB2 and streaming worksheets.
// Only literal character references are decoded. No entity tables or external resolver.
internal class Markup(private val reader: Reader, private val html: Boolean = false,
                      private val active: () -> Unit = ::checkRead) {
    private val buf = CharArray(8192)
    private var pos = 0
    private var len = 0
    private var c = advance()
    private val stack = ArrayList<String>()
    private var pending = false
    var end = false
        private set
    var node = Node("")
        private set
    val depth get() = stack.size

    private fun advance(): Int {
        if (pos >= len) {
            active()
            len = reader.read(buf)
            pos = 0
            if (len <= 0) return -1
        }
        return buf[pos++].code
    }

    private fun take(): Char {
        val old = c.toChar()
        c = advance()
        return old
    }

    private fun space() { while (c in 0..32) take() }

    private fun word(): String = buildString {
        while (c > 32 && c.toChar() !in "/>=<") {
            if (length >= 4096) tooLarge()
            append(take())
        }
    }.substringAfter(':').lowercase()

    private fun until(stop: String, keep: Boolean): String {
        val result = StringBuilder()
        while (c >= 0) {
            result.append(take())
            if (result.endsWith(stop)) return if (keep) result.dropLast(stop.length).toString() else ""
            if (!keep && result.length > 8192) result.delete(0, 8192 - stop.length)
        }
        return if (keep) result.toString() else ""
    }

    fun next(): Boolean {
        if (end) stack.removeAt(stack.lastIndex)
        end = pending
        pending = false
        if (end) return true
        while (c >= 0) {
            if (takeText()) return true
            take()
            when (c.toChar()) {
                '?' -> { until("?>", false); continue }
                '!' -> {
                    take()
                    when (c.toChar()) {
                        '-' -> until("-->", false)
                        '[' -> {
                            for (ch in "[CDATA[") if (take() != ch) broken()
                            node = Node("", data = until("]]>", true))
                            return true
                        }
                        else -> while (c >= 0) {
                            val ch = take()
                            if (ch == '[') broken()
                            if (ch == '>') break
                        }
                    }
                    continue
                }
                '/' -> {
                    take()
                    space()
                    val name = word()
                    until(">", false)
                    val index = stack.lastIndexOf(name)
                    if (index < 0) continue
                    while (stack.lastIndex > index) stack.removeAt(stack.lastIndex)
                    end = true
                    node = Node(name)
                    return true
                }
            }
            val name = word()
            if (name.isEmpty()) {
                node = Node("", data = "<")
                return true
            }
            val attrs = mutableMapOf<String, String>()
            while (c >= 0) {
                space()
                if (c < 0 || c == '<'.code) break
                if (c == '>'.code) { take(); break }
                if (c == '/'.code) { take(); pending = true; continue }
                val attr = word()
                if (attr.isEmpty()) { take(); continue }
                space()
                if (c != '='.code) continue
                take()
                space()
                val quote = if (c.toChar() in "\"'") take().code else -1
                val value = buildString {
                    while (c >= 0 && c != quote && (quote >= 0 || c > 32 && c != '>'.code)) {
                        if (length > 1024 * 1024) tooLarge()
                        append(take())
                    }
                }
                if (quote >= 0 && c == quote) take()
                if (attrs.size >= 1024) tooLarge()
                attrs[attr] = value.unescape()
            }
            if (html && name in void) pending = true
            if (stack.size >= 200) throw ReadError(Reason.DEPTH)
            stack.add(name)
            node = Node(name, attrs)
            return true
        }
        return false
    }

    private fun takeText(): Boolean {
        if (c == '<'.code) return false
        val text = buildString {
            while (c >= 0 && c != '<'.code) {
                append(take())
                if (length >= 32768 && (length >= 32800 || indexOf("&", length - 13) < 0)) break
            }
        }
        node = Node("", data = text.unescape())
        return true
    }

    // Consume just the current subtree, or the whole input when called before next().
    fun tree(skip: String? = null): Node {
        val root = if (depth == 0) Node("root") else node
        val base = depth
        val parents = arrayListOf(root)
        var count = 0
        while (next()) {
            if (end) {
                if (depth <= base) break
                while (parents.size > depth - base) parents.removeAt(parents.lastIndex)
            } else if (node.name == skip) {
                val level = depth
                while (next() && !(end && depth <= level)) { /* skip binary data */ }
            } else {
                if (++count > 750_000) tooLarge()
                parents.last().children.add(node)
                if (node.name.isNotEmpty()) parents.add(node)
            }
        }
        return root
    }
}
