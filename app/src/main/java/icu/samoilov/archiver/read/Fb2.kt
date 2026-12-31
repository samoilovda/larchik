package icu.samoilov.archiver.read

import java.io.InputStream
import java.util.Base64

private val fbTags = mapOf("p" to "p", "emphasis" to "em", "strong" to "strong", "strikethrough" to "s",
    "sub" to "sub", "sup" to "sup", "code" to "code", "subtitle" to "h4", "cite" to "blockquote",
    "epigraph" to "blockquote", "poem" to "div", "stanza" to "div", "v" to "div", "text-author" to "cite",
    "table" to "table", "tr" to "tr", "td" to "td", "th" to "th", "section" to "section", "a" to "a")

private fun Store.picture(path: String, id: String): Pair<String, ByteArray>? = input(path).use {
    val xml = Markup(it.characters())
    while (xml.next()) {
        val n = xml.node
        if (xml.end || n.name != "binary" || n["id"] != id) continue
        val type = n["content-type"].lowercase().ifEmpty { mime(id) } ?: return null
        if (type !in setOf("image/jpeg","image/png","image/gif","image/webp","image/avif")) return null
        val encoded = object : InputStream() {
            var chunk = ""
            var pos = 0
            override fun read(): Int {
                while (true) {
                    if (pos == chunk.length) {
                        if (!xml.next() || xml.end) return -1
                        if (xml.node.name.isNotEmpty()) broken()
                        chunk = xml.node.data
                        pos = 0
                        continue
                    }
                    val c = chunk[pos++]
                    if (!c.isWhitespace()) return c.code
                }
            }
        }
        return type to Base64.getDecoder().wrap(encoded).readBytes()
    }
    null
}

internal fun Store.fb2(path: String): Book {
    val root = xml(path, skip = "binary").first("fictionbook") ?: broken()
    val info = root.first("title-info")
    val name = info?.child("book-title")?.text()?.trim() ?: title
    val authors = info?.all("author")?.joinToString(", ") { author ->
        author.children.filter { it.name in setOf("first-name","middle-name","last-name","nickname") }
            .joinToString(" ") { it.text().trim() }
    }.orEmpty()
    fun image(n: Node?) = n?.get("href")?.takeIf { it.startsWith('#') }?.let { link("", it.drop(1)) }
    val cover = image(info?.child("coverpage")?.first("image"))
    val pages = mutableListOf<List<Node>>()
    for (body in root.children.filter { it.name == "body" }) {
        var group = mutableListOf<Node>()
        var section = false
        for (n in body.children) {
            checkRead()
            if (n.name == "section" && section) {
                pages.add(group)
                group = mutableListOf()
            }
            if (n.name == "section") section = true
            group.add(n)
        }
        if (group.isNotEmpty()) pages.add(group)
    }
    if (pages.isEmpty()) broken()
    val ids = mutableMapOf<String, String>()
    val sections = mutableMapOf<Node, String>()
    val chapters = mutableListOf<Chapter>()
    val refs = mutableMapOf<Node, String>()
    val back = mutableMapOf<String, MutableList<String>>()
    for ((index, page) in pages.withIndex()) {
        val file = "part$index"
        fun indexNode(n: Node, level: Int) {
            checkRead()
            val section = n.name == "section"
            val id = n["id"].ifBlank { if (section) "section" + sections.size else "" }
            if (id.isNotEmpty()) ids[id] = address(file, id)
            if (section) {
                sections[n] = id
                val label = n.child("title")?.text()?.trim().orEmpty()
                if (level == 0 || label.isNotBlank()) chapters.add(Chapter(label.ifBlank { name }, level, address(file, id)))
            }
            if (n.name == "a" && n["href"].startsWith('#')) {
                val key = id.ifBlank { "ref" + refs.size }
                refs[n] = key
                back.getOrPut(n["href"].drop(1)) { mutableListOf() }.add(address(file, key))
            }
            for (child in n.children) indexNode(child, if (section) level + 1 else level)
        }
        if (page.none { it.name == "section" }) chapters.add(Chapter(name, 0, address(file)))
        page.forEach { indexNode(it, 0) }
    }
    val html = pages.mapIndexed { i, page ->
        "part$i" to buildString {
            fun visit(n: Node, depth: Int) {
                checkRead()
                when (n.name) {
                    "" -> { append(n.data.escape()); return }
                    "empty-line" -> { append("<br>"); return }
                    "image" -> { image(n)?.let { append("<img src=\"").append(it.escape()).append("\">") }; return }
                    "binary" -> return
                }
                val tag = if (n.name == "title") "h" + depth.coerceIn(1, 6) else fbTags[n.name] ?: "span"
                val id = sections[n] ?: refs[n] ?: n["id"]
                append("<$tag")
                if (id.isNotEmpty()) append(" id=\"").append(id.escape()).append('"')
                if (tag == "a") (ids[n["href"].removePrefix("#")] ?: webLink(n["href"]))?.let { append(" href=\"").append(it.escape()).append('"') }
                if (tag == "td" || tag == "th") for (key in listOf("colspan","rowspan"))
                    n[key].toIntOrNull()?.let { append(" $key=\"$it\"") }
                append('>')
                for (child in n.children) visit(child, if (tag == "section") depth + 1 else depth)
                if (id.isNotEmpty()) back.remove(id)?.forEach { append("<a href=\"").append(it.escape()).append("\">↩</a>") }
                append("</$tag>")
            }
            page.forEach { visit(it, 0) }
        }
    }.toMap()
    return Book(this, name, authors, chapters, html.map { Part(address(it.key), it.value.length.toLong()) },
        cover, { picture(path, it) }) { html[it] ?: broken() }
}
