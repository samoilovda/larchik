package icu.samoilov.archiver.read

internal fun Store.relationships(path: String, external: MutableMap<String, String>? = null): Map<String, String> {
    val file = path.substringBeforeLast('/') + "/_rels/" + path.substringAfterLast('/') + ".rels"
    val links = mutableMapOf<String, String>()
    for (rel in optional(file).all("relationship")) {
        if (rel["targetmode"].equals("External", true)) {
            if (external != null) webLink(rel["target"])?.let { external[rel["id"]] = it }
            continue
        }
        val target = rel["target"]
        val value = resolve(path, target, true) ?: continue
        links[rel["id"]] = value
    }
    return links
}

private val wrappers = setOf("sdt","sdtcontent","customxml","smarttag","ins","moveto","table-header-rows","table-row-group","table-rows")

private fun Node.value(name: String) = child(name)?.get("val").orEmpty()

private fun Node.format(): List<String> = buildList {
    fun on(key: String) = child(key) != null && value(key) !in setOf("none","false","off","0")
    if (on("b") || this@format["font-weight"] == "bold") add("b")
    if (on("i") || this@format["font-style"] == "italic") add("i")
    if (on("u") || this@format["text-underline-style"] !in setOf("", "none")) add("u")
    if (on("strike") || on("dstrike") || this@format["text-line-through-style"] !in setOf("", "none")) add("s")
}

private fun Node.level(): Int? {
    val n = child("ppr")?.value("outlinelvl")?.toIntOrNull()
    if (n != null) return n.takeIf { it in 0..8 }
    val name = value("name").ifEmpty { this["styleid"] }.replace(" ", "")
    if (name.startsWith("heading", true) || name.startsWith("заголовок", true))
        return name.lastOrNull()?.digitToIntOrNull()?.minus(1)?.takeIf { it in 0..8 }
    return null
}

internal fun Store.office(odt: Boolean): Book {
    val path = if (odt) "content.xml" else "word/document.xml"
    val root = xml(path)
    val body = root.first("body") ?: broken()
    val meta = optional(if (odt) "meta.xml" else "docProps/core.xml")
    val styles = optional(if (odt) "styles.xml" else "word/styles.xml")
    val definitions = (styles.all("style") + root.all("style")).associateBy { it[if (odt) "name" else "styleid"] }
    val lists = (styles.all("list-style") + root.all("list-style")).associateBy { it["name"] }
    val numbering = if (odt) Node("") else optional("word/numbering.xml")
    val abstract = numbering.all("abstractnum").associateBy { it["abstractnumid"] }
    val numbers = numbering.all("num").associate { it["numid"] to abstract[it.value("abstractnumid")] }
    val external = mutableMapOf<String, String>()
    val links = relationships(path, external)
    val chapters = mutableListOf<Chapter>()
    val notes = mutableListOf<Pair<String, Node>>()
    val footnotes = if (odt) emptyMap() else optional("word/footnotes.xml").all("footnote").associateBy { it["id"] }
    val endnotes = if (odt) emptyMap() else optional("word/endnotes.xml").all("endnote").associateBy { it["id"] }
    val out = StringBuilder()
    fun note(id: String, content: Node?) {
        if (content == null || notes.size >= 10000) return
        val key = "fn" + notes.size
        notes.add(key to content)
        out.append("<sup><a id=\"ref$key\" href=\"#$key\">").append(id.escape()).append("</a></sup>")
    }

    fun table(n: Node, render: (Node) -> Unit) {
        // Forms and groups stand between a table and its rows, and between a row and its cells.
        fun Node.within(vararg names: String): List<Node> = children.flatMap { if (it.name in names) listOf(it) else if (it.name in wrappers) it.within(*names) else emptyList() }
        val rows = n.within("tr", "table-row")
        val spans = mutableMapOf<Node, Int>()
        val merging = mutableMapOf<Int, Node>()
        val cells = rows.map { row ->
            checkRead()
            var col = 0
            row.within("tc", "table-cell").mapNotNull { cell ->
                val props = cell.child("tcpr")
                val width = (props?.value("gridspan") ?: cell["number-columns-spanned"]).toIntOrNull()?.coerceIn(1, 16384) ?: 1
                val start = col
                col += width
                val merge = props?.child("vmerge")
                val prev = merging[start]
                when {
                    merge == null -> merging.remove(start)
                    merge["val"] == "restart" -> merging[start] = cell
                    prev != null -> { spans[prev] = (spans[prev] ?: 1) + 1; return@mapNotNull null }
                }
                cell to width
            }
        }
        out.append("<table>")
        for (row in cells) {
            out.append("<tr>")
            for ((cell, width) in row) {
                val height = spans[cell] ?: cell["number-rows-spanned"].toIntOrNull() ?: 1
                out.append("<td")
                if (width > 1) out.append(" colspan=\"$width\"")
                if (height > 1) out.append(" rowspan=\"$height\"")
                out.append('>')
                cell.children.forEach(render)
                out.append("</td>")
            }
            out.append("</tr>")
        }
        out.append("</table>")
    }

    var inNotes = false
    fun render(n: Node) {
        checkRead()
        val style = definitions[if (odt) n["style-name"] else n.child("ppr")?.value("pstyle").orEmpty()]
        fun children() {
            var list = ""
            var last = ""
            for (c in n.children) {
                if (c.name == "" && c.data.isBlank() && n.name !in setOf("p","h","span","a","t")) continue
                val num = c.child("ppr")?.child("numpr")
                val id = num?.value("numid").orEmpty()
                val level = num?.value("ilvl").orEmpty().ifEmpty { "0" }
                val format = numbers[id]?.children?.firstOrNull { it.name == "lvl" && it["ilvl"] == level }?.value("numfmt")
                val type = when {
                    id == "" || id == "0" -> ""
                    format == "bullet" || format == null && c.child("ppr")?.value("pstyle")?.contains("Bullet", true) == true -> "ul"
                    else -> "ol"
                }
                if (type != list || id != last) {
                    if (list != "") out.append("</$list>")
                    if (type != "") out.append("<$type>")
                    list = type
                    last = id
                }
                if (list != "") out.append("<li>")
                render(c)
                if (list != "") out.append("</li>")
            }
            if (list != "") out.append("</$list>")
        }
        fun wrap(tag: String) {
            out.append("<$tag>")
            children()
            out.append("</$tag>")
        }
        when (n.name) {
            "" -> if (odt) out.append(n.data.escape())
            "del","deltext","movefrom","instrtext","ppr","rpr","tcpr","tracked-changes","annotation","binary-data" -> {}
            "t" -> out.append(n.text().escape())
            "s" -> out.append(" ".repeat(n["c"].toIntOrNull()?.coerceIn(1, 1000) ?: 1))
            "tab" -> out.append("&#9;")
            "nobreakhyphen" -> out.append("\u2011")
            "sym" -> out.append(sign(n).escape())
            "br","cr","line-break" -> out.append(if (n["type"] == "page") "<hr>" else "<br>")
            "soft-page-break","lastrenderedpagebreak" -> out.append("<hr>")
            "p","h" -> {
                val p = n.child("ppr")
                val styleName = p?.value("pstyle").orEmpty()
                val level = if (n.name == "h") ((n["outline-level"].toIntOrNull() ?: 1) - 1).coerceIn(0, 8)
                    else n.level() ?: style?.level() ?: if (styleName.startsWith("Heading", true))
                        styleName.lastOrNull()?.digitToIntOrNull()?.minus(1)?.coerceIn(0, 8) else null
                if (p?.child("pagebreakbefore") != null || style?.first("paragraph-properties")?.get("break-before") == "page")
                    out.append("<hr>")
                if (level == null) wrap("p") else {
                    val id = "h" + chapters.size
                    val tag = "h" + minOf(level + 1, 6)
                    out.append("<$tag id=\"$id\">")
                    val start = out.length
                    children()
                    chapters.add(Chapter(visible(out.substring(start)), level, "/#$id"))
                    out.append("</$tag>")
                }
            }
            "r","span" -> {
                val tags = (n.child("rpr") ?: style?.child("text-properties"))?.format().orEmpty()
                for (tag in tags) out.append("<$tag>")
                children()
                for (tag in tags.asReversed()) out.append("</$tag>")
            }
            "list" -> wrap(if (lists[n["style-name"]]?.child("list-level-style-number") != null) "ol" else "ul")
            "list-item" -> wrap("li")
            "tbl","table" -> table(n, ::render)
            "bookmarkstart","bookmark-start","bookmark" -> out.append("<span id=\"").append(n["name"].escape()).append("\"></span>")
            "hyperlink","a" -> {
                val href = when {
                    n["anchor"] != "" -> link("", "#" + n["anchor"])
                    odt -> link("", n["href"]) ?: webLink(n["href"])
                    else -> external[n["id"]] ?: links[n["id"]]?.let { address(it) }
                }
                if (href != null) out.append("<a href=\"").append(href.escape()).append("\">")
                children()
                if (href != null) out.append("</a>")
            }
            "blip","image","imagedata" -> {
                val image = if (odt) resolve(path, n["href"]) else links[n["embed"].ifBlank { n["id"] }]
                if (image != null && image in names && mime(image)?.startsWith("image/") == true)
                    out.append("<img src=\"").append(address(image).escape()).append("\">")
            }
            "alternatecontent" -> (n.children.firstOrNull { it.name == "choice" } ?: n.child("fallback"))?.let(::render)
            "endnotereference" -> if (!inNotes) note(n["id"], endnotes[n["id"]])
            "footnotereference" -> if (!inNotes) note(n["id"], footnotes[n["id"]])
            "note" -> if (!inNotes) note(n.child("note-citation")?.text().orEmpty(), n.child("note-body"))
            else -> children()
        }
    }
    render(body)
    inNotes = true
    for ((key, content) in notes) {
        out.append("<aside id=\"$key\">")
        render(content)
        out.append("<a href=\"#ref$key\">↩</a></aside>")
    }
    return single(out.toString(), chapters, meta.first("title")?.text() ?: title, meta.first("creator")?.text().orEmpty())
}
