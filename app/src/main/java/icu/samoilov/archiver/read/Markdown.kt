package icu.samoilov.archiver.read

private val heading = Regex("""^(#{1,6})\s+(.+)""")
private val item = Regex("""^([-*+]|[0-9]+[.)])\s+(.+)""")
private val divider = Regex(""":?-{3,}:?""")

private fun StringBuilder.inline(text: String, level: Int = 0) {
    if (level > 8) { append(text.escape()); return }
    var links = true
    var start = 0
    var i = 0
    while (i < text.length) {
        checkRead()
        val ch = text[i]
        if (ch !in "*_`[!") { i++; continue }
        val image = text.startsWith("![", i)
        if (ch == '[' || image) {
            if (!links) { i++; continue }
            val from = i + if (image) 2 else 1
            val middle = text.indexOf("](", from)
            val end = if (middle < 0) -1 else text.indexOf(')', middle + 2)
            if (end < 0) { links = false; i++; continue }
            append(text.substring(start, i).escape())
            val url = text.substring(middle + 2, end).escape()
            val label = text.substring(from, middle)
            if (image) append("<img src=\"$url\" alt=\"").append(label.escape()).append("\">")
            else { append("<a href=\"$url\">"); inline(label, level + 1); append("</a>") }
            i = end + 1
        } else if (ch != '!') {
            val bold = ch != '`' && text.getOrNull(i + 1) == ch
            val mark = if (bold) "$ch$ch" else "$ch"
            val end = text.indexOf(mark, i + mark.length)
            if (end <= i + mark.length) { i++; continue }
            append(text.substring(start, i).escape())
            val tag = if (bold) "strong" else if (ch == '`') "code" else "em"
            val inner = text.substring(i + mark.length, end)
            append("<$tag>")
            if (ch == '`') append(inner.escape()) else inline(inner, level + 1)
            append("</$tag>")
            i = end + mark.length
        } else { i++; continue }
        start = i
    }
    append(text.substring(start).escape())
}

internal fun markdown(lines: Sequence<String>): String = buildString {
    var open = ""
    fun block(tag: String) {
        if (open == tag) return
        if (open.isNotEmpty()) append("</$open>")
        if (tag.isNotEmpty()) append("<$tag>")
        open = tag
    }
    fun line(tag: String, text: String) {
        append("<$tag>")
        inline(text)
        append("</$tag>")
    }
    fun cells(text: String) = text.trim('|').split('|').map { it.trim() }
    fun row(text: String, cell: String) {
        append("<tr>")
        for (value in cells(text)) line(cell, value)
        append("</tr>")
    }
    val it = lines.iterator()
    var next = if (it.hasNext()) it.next() else null
    var fence = ""
    while (next != null) {
        checkRead()
        val raw = next
        next = if (it.hasNext()) it.next() else null
        val text = raw.trim()
        if (fence != "") {
            if (text.startsWith(fence)) { append("</code></pre>"); fence = "" }
            else appendLine(raw.escape())
            continue
        }
        val h = heading.matchEntire(text)
        val bullet = item.matchEntire(text)
        when {
            text.startsWith("```") || text.startsWith("~~~") -> {
                block("")
                fence = text.take(3)
                append("<pre><code>")
            }
            h != null -> { block(""); line("h" + h.groupValues[1].length, h.groupValues[2]) }
            bullet != null -> { block(if (text[0].isDigit()) "ol" else "ul"); line("li", bullet.groupValues[2]) }
            text.startsWith('>') -> { block("blockquote"); line("p", text.drop(1).trimStart()) }
            '|' in text && open == "table" -> row(text, "td")
            '|' in text && next != null && cells(next.trim()).all { divider.matches(it) } -> {
                block("table")
                row(text, "th")
                next = if (it.hasNext()) it.next() else null
            }
            else -> { block(""); if (text.isNotEmpty()) line("p", text) }
        }
    }
    block("")
    if (fence != "") append("</code></pre>")
}
