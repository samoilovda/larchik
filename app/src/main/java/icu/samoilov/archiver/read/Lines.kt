package icu.samoilov.archiver.read

import java.io.File

/** Where in a document a line stands. */
internal enum class Spot { Body, Edge, Note, Comment }

/**
 * All the words of a document, a paragraph to a line and a row of a table to a line. The page made for reading leaves out what does not
 * matter there; here whatever is left out could be the very change that is looked for.
 * @property pending somebody's corrections are in it, neither taken nor refused; the text is as if they were taken
 */
internal class Wording(val lines: List<Pair<String, Spot>>, val pending: Boolean)

private val blocks = setOf("p","br","hr","div","section","main","article","header","footer","nav","address","li","ul","ol","dl","dt","dd","tr","table","caption",
    "h1","h2","h3","h4","h5","h6","pre","aside","blockquote","center","figure","figcaption","details","summary","form","fieldset","legend","option","textarea","title",
    "h","list-item","v","subtitle","text-author","empty-line","txbxcontent","line-break","cr")
private val cells = setOf("td","th","tc","table-cell")
private val rows = setOf("tr","table-row")
/** A mark for a note: its number changes with every note put in before. */
private const val NOTE = "[*]"

private class Writer {
    val lines = mutableListOf<Pair<String, Spot>>()
    var pending = false
    private val line = StringBuilder()
    private var row = 0
    var spot = Spot.Body

    fun add(text: String) { line.append(text) }
    fun end() {
        val text = line.replace(Regex("[\\s\\u00A0]+"), " ").trim().trimEnd('│', ' ')
        if (text.isNotEmpty()) lines += text to spot
        line.clear()
    }

    /** @param inside what to do with what is in it */
    fun around(name: String, inside: () -> Unit) = when (name) {
        in rows -> { if (row == 0) end(); row++; inside(); row--; if (row == 0) end() else add(" ") }
        in cells -> { inside(); add(" │ ") }
        in blocks -> { if (row > 0) add(" ") else end(); inside(); if (row > 0) add(" ") else end() }
        else -> inside()
    }
    /** A note or a comment stands apart from the paragraph it is in. */
    fun apart(to: Spot, inside: () -> Unit) {
        end()
        val before = spot
        val depth = row
        spot = to; row = 0
        inside()
        end()
        spot = before; row = depth
    }
}

/** What stands for a letter of a font of signs, and boxes to tick among them. */
internal fun sign(n: Node): String = when (val code = n["char"].uppercase()) {
    "F0A8", "F06F", "F071", "2610" -> "☐"
    "F0FE", "2611", "F052" -> "☑"
    "F0FD", "F078", "F053", "2612" -> "☒"
    "F0FC" -> "✓"
    else -> code.toIntOrNull(16)?.takeIf { it in 0x20..0xD7FF }?.toChar()?.toString() ?: "[$code]"
}

private fun off(value: String) = value in setOf("0", "false", "off", "none")

private fun Writer.word(n: Node, notes: Boolean = false) {
    checkRead()
    fun inside() { for (c in n.children) word(c, notes) }
    when (n.name) {
        "", "instrtext", "deltext", "binary-data", "softhyphen" -> {}
        "del", "movefrom" -> pending = true
        "ins", "moveto" -> { if (n.children.isNotEmpty()) pending = true; inside() }
        "t" -> add(n.text())
        "tab", "ptab" -> if (n["pos"].isEmpty() && n["val"].isEmpty()) add("\t")
        "nobreakhyphen" -> add("\u2011")
        "sym" -> add(sign(n))
        "checkbox" -> {
            val box = n.child("checked") ?: n.child("default")
            // The newer kind has its sign in the text as well.
            if (n.child("checkedstate") == null) add(if (box != null && !off(box["val"])) "☑" else "☐")
        }
        "ddlist" -> { val at = (n.child("result") ?: n.child("default"))?.get("val")?.toIntOrNull() ?: 0; add(n.children.filter { it.name == "listentry" }.getOrNull(at)?.get("val").orEmpty()) }
        "footnotereference", "endnotereference" -> add(NOTE)
        // The same box of text for new and for old programs.
        "alternatecontent" -> word(n.children.firstOrNull { it.name == "choice" && it.first("t") != null } ?: n.child("fallback") ?: return, notes)
        "r" -> {
            val format = n.child("rpr")
            val struck = listOf("strike", "dstrike").any { format?.child(it)?.let { mark -> !off(mark["val"]) } == true }
            if (struck) add("~~")
            inside()
            if (struck) add("~~")
        }
        "ppr", "rpr" -> if (n.first("ins") != null || n.first("del") != null) pending = true
        "sectpr", "tblpr", "tcpr", "trpr" -> if (n.child("ins") != null || n.child("del") != null) pending = true
        else -> around(n.name, ::inside)
    }
}

private fun Store.docx(out: Writer) {
    val body = xml("word/document.xml").first("body") ?: broken()
    out.word(body)
    out.end()
    fun parts(name: String) = names.filter { Regex("word/$name\\d*\\.xml").matches(it) }.sortedWith(compareBy({ it.length }, { it }))
    for ((spot, list) in listOf(Spot.Edge to parts("header") + parts("footer"), Spot.Note to parts("footnotes") + parts("endnotes"), Spot.Comment to parts("comments")))
        for (path in list) out.apart(spot) { for (n in xml(path).children) out.word(n) }
}

private fun Store.odt(out: Writer) {
    val apart = mutableListOf<Pair<Spot, Node>>()
    fun visit(n: Node, inText: Boolean) {
        checkRead()
        fun inside(text: Boolean = inText) { for (c in n.children) visit(c, text) }
        when (n.name) {
            "" -> if (inText) out.add(n.data)
            "tracked-changes" -> if (n.children.any { it.name.isNotEmpty() }) out.pending = true
            "binary-data", "title", "desc", "annotation-end" -> {}
            "s" -> out.add(" ".repeat(n["c"].toIntOrNull()?.coerceIn(1, 1000) ?: 1))
            "tab" -> out.add("\t")
            "note" -> { out.add(NOTE); n.child("note-body")?.let { apart += Spot.Note to it } }
            "annotation" -> apart += Spot.Comment to n
            "p", "h" -> out.around(n.name) { inside(true) }
            else -> out.around(n.name) { inside() }
        }
    }
    visit(xml("content.xml").first("body") ?: broken(), false)
    out.end()
    for (page in optional("styles.xml").all("master-page")) for (edge in page.children) if (edge.name.startsWith("header") || edge.name.startsWith("footer")) out.apart(Spot.Edge) { visit(edge, false) }
    // A note may have a comment in it.
    var i = 0
    while (i < apart.size) apart[i++].let { (spot, n) -> out.apart(spot) { for (c in n.children) if (c.name !in setOf("creator", "date", "date-string")) visit(c, false) } }
}

private fun Writer.web(n: Node) {
    checkRead()
    when (n.name) {
        "" -> add(n.data)
        "script", "style", "template", "binary" -> {}
        "input" -> if (n["type"].lowercase() in setOf("checkbox", "radio")) add(if ("checked" in n.attrs) "☑" else "☐") else if (!n["type"].equals("hidden", true)) add(n["value"])
        "a" -> if (n["type"] == "note") add(NOTE) else n.children.forEach { web(it) }
        else -> around(n.name) { n.children.forEach { web(it) } }
    }
}

internal suspend fun wording(source: File): Wording {
    val out = Writer()
    open(source) { store ->
        store.use {
            when (val kind = source.extension.lowercase()) {
                "docx" -> { store.unzip(); store.docx(out) }
                "odt" -> { store.unzip(); store.odt(out) }
                "html", "htm", "xhtml" -> out.web(store.xml("", true))
                "fb2", "zip" -> {
                    val path = if (kind == "fb2") "" else { store.unzip(); store.names.firstOrNull { it.endsWith(".fb2", true) } ?: throw ReadError(Reason.UNKNOWN) }
                    for (body in (store.xml(path, skip = "binary").first("fictionbook") ?: broken()).children) if (body.name == "body") out.web(body)
                }
                "epub" -> { store.unzip(); for (part in store.epub().parts) out.web(store.xml(resolve("", part.address, true) ?: broken(), true)) }
                else -> throw ReadError(if (kind == "doc") Reason.DOC else Reason.UNKNOWN)
            }
            out.end()
        }
    }
    return Wording(out.lines, out.pending)
}
