package icu.samoilov.archiver.read

private val blocks = setOf("p","br","hr","div","section","li","ul","ol","tr","table","h1","h2","h3","h4","h5","h6","pre","aside","blockquote","dt","dd")
private val cells = setOf("td","th")

/** What is read on a page, a paragraph to a line and a row of a table to a line. */
internal fun lines(html: String): List<String> = buildList {
    val line = StringBuilder()
    fun end() {
        val text = line.replace(Regex("\\s+"), " ").trim().trimEnd('│').trim()
        if (text.isNotEmpty()) add(text)
        line.clear()
    }
    val xml = Markup(html.reader(), true)
    var style = false
    var row = 0
    var note = false
    while (xml.next()) {
        checkRead()
        val n = xml.node
        when {
            n.name == "style" -> style = !xml.end
            style -> {}
            // The number of a note and the arrow back from it change with every note put in before.
            n.name == "a" -> note = !xml.end && (n["id"].startsWith("ref") || n["href"].startsWith("#ref"))
            note -> {}
            n.name == "tr" -> { if (xml.end) row-- else row++; if (row == 0 || !xml.end && row == 1) end() }
            n.name in cells -> if (xml.end) line.append(" │ ")
            n.name in blocks -> if (row > 0) line.append(' ') else end()
            n.name == "" -> line.append(n.data)
        }
    }
    end()
}

internal suspend fun Book.lines(): List<String> = parts.flatMap { part -> page(part.address).let { html -> reading { lines(html) } } }
