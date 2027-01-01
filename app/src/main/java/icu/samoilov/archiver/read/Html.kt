package icu.samoilov.archiver.read

private val tags = setOf("p","div","span","main","section","article","aside","header","footer","nav","address",
    "h1","h2","h3","h4","h5","h6","blockquote","q","cite","pre","code","kbd","samp","var","b","strong","em",
    "i","s","u","del","ins","sub","sup","small","big","mark","abbr","ruby","rt","rp","bdi","bdo","center",
    "ol","ul","li","dl","dt","dd","table","thead","tbody","tfoot","th","tr","td","caption","colgroup","col",
    "a","img","br","hr","wbr","figure","figcaption","details","summary","link","style")
private val remove = setOf("script","iframe","frame","frameset","object","applet","form","button","textarea",
    "select","template","noscript","title","math","svg","audio","video","canvas")
private val empty = setOf("img","br","hr","wbr","col","link")
private val attributes = setOf("id","class","title","lang","dir","alt","width","height","colspan","rowspan",
    "start","value","align","valign","name")
private val selector = Regex("""[\p{L}0-9_#.*,: +~>\-\s]+""")
private val property = Regex("[a-z-]+")
private val simple = Regex("""[\p{L}0-9#.,% +/'"!\-_\s]+""")
private val function = Regex("""(?i)(?:rgb|rgba|hsl|hsla|calc)\([0-9.%+*/,\s-]+\)""")
private val url = Regex("""(?i)url\(\s*+['"]?([^'"()]+)['"]?\s*+\)(?:\s+format\(['"]?[a-z0-9-]+['"]?\))?""")

// Rebuild declarations. Only url() can introduce a resource, including in @font-face.
private fun declarations(source: String, base: String): String = buildString {
    for (line in source.splitToSequence(';')) {
        checkRead()
        val key = line.substringBefore(':').trim().lowercase()
        if (!property.matches(key) || key.startsWith("--") || key in setOf("behavior","-moz-binding")) continue
        val value = line.substringAfter(':', "").trim()
        if (value.isEmpty() || value.length > 8192) continue
        val clean = when {
            value.startsWith("url(", true) -> {
                val refs = value.splitToSequence(',').mapNotNull {
                    val ref = url.matchEntire(it.trim()) ?: return@mapNotNull null
                    val path = resolve(base, ref.groupValues[1]) ?: return@mapNotNull null
                    if (mime(path) == null || mime(path) == "text/css") return@mapNotNull null
                    "url(\"" + address(path) + "\")"
                }.joinToString(",")
                if (refs.isEmpty()) continue
                refs
            }
            function.matches(value) -> value
            simple.matches(value) && "/*" !in value && "//" !in value &&
                value.count { it == '"' } % 2 == 0 && value.count { it == '\'' } % 2 == 0 -> value
            else -> continue
        }
        append(key).append(':').append(clean).append(';')
    }
}

internal fun css(source: String, base: String): String = buildString {
    val text = buildString {
        var i = 0
        while (i < source.length) {
            checkRead()
            val start = source.indexOf("/*", i)
            if (start < 0) { append(source, i, source.length); break }
            append(source, i, start)
            val end = source.indexOf("*/", start + 2)
            if (end < 0) break
            i = end + 2
        }
    }
    for (block in text.splitToSequence('}')) {
        checkRead()
        val name = block.substringBefore('{').substringAfterLast(';').trim()
        if (name != "@font-face" && !selector.matches(name)) continue
        val values = declarations(block.substringAfter('{', ""), base)
        if (values.isNotEmpty()) append(name).append('{').append(values).append('}')
    }
}

internal fun Store.clean(root: Node, base: String, chapters: MutableList<Chapter>? = null): String = buildString {
    fun visit(n: Node) {
        checkRead()
        val tag = n.name
        if (tag == "") { append(n.data.escape()); return }
        if (tag in remove) return
        if (tag !in tags) { n.children.forEach(::visit); return }
        if (tag == "link" && (base.isEmpty() || !n["rel"].equals("stylesheet", true) ||
                mime(resolve(base, n["href"]).orEmpty()) != "text/css")) return
        val image = if (tag == "img") {
            val path = resolve(base, n["src"]) ?: return
            if (mime(path)?.startsWith("image/") != true) return
            address(path)
        } else null
        append('<').append(tag)
        fun attr(key: String, value: String) { append(" $key=\"").append(value.escape()).append('"') }
        for ((key, value) in n.attrs) if (key in attributes && value.isNotEmpty()) attr(key, value)
        if (chapters != null && tag.length == 2 && tag[0] == 'h' && tag[1] in '1'..'6') {
            val id = n["id"].ifEmpty { "heading" + chapters.size }
            if (n["id"].isEmpty()) attr("id", id)
            chapters.add(Chapter(n.text().trim(), tag[1] - '1', address("", id)))
        }
        if (tag == "a" || tag == "link") {
            val href = link(base, n["href"]) ?: if (tag == "a") webLink(n["href"]) else null
            if (href != null) attr("href", href)
        }
        if (tag == "link") attr("rel", "stylesheet")
        if (image != null) attr("src", image)
        if ("style" in n.attrs) declarations(n["style"], base).takeIf { it.isNotEmpty() }?.let { attr("style", it) }
        append('>')
        if (tag !in empty) {
            if (tag == "style") append(css(n.text(), base)) else n.children.forEach(::visit)
            append("</$tag>")
        }
    }
    visit(root)
}

private val breaks = setOf("p","br","hr","div","section","li","td","th","tr","h1","h2","h3","h4","h5","h6","pre")
internal fun visible(html: String): String = buildString {
    val xml = Markup(html.reader(), true)
    var style = false
    while (xml.next()) {
        val n = xml.node
        when {
            n.name == "style" -> style = !xml.end
            style -> continue
            n.name in breaks -> append(' ')
            n.name == "" -> append(n.data)
        }
    }
}.replace(Regex("""\s+"""), " ").trim()

internal fun Store.document(markdown: Boolean): Book {
    val root = if (markdown) {
        val html = input().use { markdown(it.characters().buffered().lineSequence()) }
        Markup(html.reader(), true).tree()
    } else xml("", true)
    val chapters = mutableListOf<Chapter>()
    return single(clean(root, "", chapters), chapters, root.first("title")?.text() ?: title)
}
