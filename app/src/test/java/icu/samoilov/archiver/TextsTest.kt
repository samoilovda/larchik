package icu.samoilov.archiver

import icu.samoilov.archiver.Diff.Kind
import icu.samoilov.archiver.read.zipped
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TextsTest {
    @get:Rule val folder = TemporaryFolder()
    private suspend fun read(file: java.io.File) = Texts.read(file, listOf("ru"), Texts.plain(file.name))
    private suspend fun lines(file: java.io.File) = read(file).lines
    private fun file(name: String, bytes: ByteArray) = folder.root.resolve(name).also { it.writeBytes(bytes) }
    private fun word(vararg paragraphs: String) = zipped(mapOf("word/document.xml" to
        "<w:document><w:body>" + paragraphs.joinToString("") { if (it.startsWith("<")) it else "<w:p><w:r><w:t>$it</w:t></w:r></w:p>" } + "</w:body></w:document>"))
    private fun cell(text: String) = "<w:tc><w:p><w:r><w:t>$text</w:t></w:r></w:p></w:tc>"

    @Test fun `a contract with another price, in Word and in Writer`() = runBlocking {
        val table = "<w:tbl><w:tr>${cell("Товар")}${cell("Цена")}</w:tr><w:tr>${cell("Стул")}${cell("100")}</w:tr></w:tbl>"
        val old = file("old.docx", word("Договор", "Срок — десять дней.", table, "Подписи"))
        val new = file("new.docx", word("Договор", "Срок — пять дней.", table.replace("100", "120"), "Подписи"))
        val a = lines(old)
        assertEquals(listOf("Договор", "Срок — десять дней.", "Товар │ Цена", "Стул │ 100", "Подписи"), a.map { it.text })
        val rows = Diff.lines(a, lines(new))
        assertEquals(listOf(Kind.Same, Kind.Changed, Kind.Same, Kind.Changed, Kind.Same), rows.map { it.kind })
        assertEquals("десять" to "пять", rows[1].pieces.let { all -> all.single { it.kind == Kind.Gone }.text to all.single { it.kind == Kind.New }.text })
        val writer = file("same.odt", zipped(mapOf("content.xml" to "<office:document-content><office:body><office:text><text:p>Договор</text:p><text:p>Срок — десять  дней.</text:p></office:text></office:body></office:document-content>")))
        assertEquals(listOf("Договор", "Срок — десять дней."), lines(writer).map { it.text })
    }

    @Test fun `rows of a sheet are told by their numbers`() = runBlocking {
        fun book(price: String) = zipped(mapOf("xl/workbook.xml" to "<workbook><sheets><sheet name=\"Смета\" r:id=\"a\"/></sheets></workbook>",
            "xl/worksheets/sheet1.xml" to "<worksheet><sheetData><row r=\"1\"><c r=\"A1\" t=\"inlineStr\"><is><t>Стул</t></is></c><c r=\"B1\"><v>$price</v></c></row><row r=\"5\"><c r=\"A5\"><v>7</v></c></row></sheetData></worksheet>"))
        val old = lines(file("a.xlsx", book("100")))
        assertEquals(listOf("1" to "Стул │ 100", "5" to "7"), old.map { it.where to it.text })
        assertEquals(listOf(Kind.Changed, Kind.Same), Diff.lines(old, lines(file("b.xlsx", book("120")))).map { it.kind })
    }

    @Test fun `texts in different encodings are compared by their letters`() = runBlocking {
        val text = "Первая строка текста\nВторая строка, подлиннее\nТретья"
        val old = file("old.txt", text.toByteArray(charset("windows-1251")))
        val new = file("new.txt", (text + "\n").replace("\n", "\r\n").toByteArray())
        assertTrue(Diff.lines(lines(old), lines(new)).all { it.kind == Kind.Same })
    }

    /** Every pair differs in something that matters: none may come out the same. */
    @Test fun `no change is passed over`() = runBlocking {
        fun p(text: String) = "<w:p><w:r><w:t>$text</w:t></w:r></w:p>"
        fun held(inner: String) = "<w:sdt><w:sdtPr/><w:sdtContent>$inner</w:sdtContent></w:sdt>"
        fun doc(body: String, vararg more: Pair<String, String>) = zipped(mapOf("word/document.xml" to "<w:document><w:body>$body</w:body></w:document>", *more))
        fun odt(body: String, styles: String = "") = zipped(mapOf("content.xml" to "<office:document-content><office:body><office:text>$body</office:text></office:body></office:document-content>", "styles.xml" to "<office:document-styles>$styles</office:document-styles>"))
        fun sheet(value: String, code: String) = zipped(mapOf("xl/workbook.xml" to "<workbook><sheets><sheet name=\"A\" r:id=\"a\"/></sheets></workbook>", "xl/styles.xml" to "<styleSheet><numFmts><numFmt numFmtId=\"170\" formatCode=\"$code\"/></numFmts><cellXfs><xf numFmtId=\"0\"/><xf numFmtId=\"170\"/></cellXfs></styleSheet>",
            "xl/worksheets/sheet1.xml" to "<worksheet><sheetData><row r=\"1\"><c r=\"A1\" s=\"1\"><v>$value</v></c></row></sheetData></worksheet>"))
        fun box(text: String) = "<w:p><w:r><mc:AlternateContent><mc:Choice><w:txbxContent>${p(text)}</w:txbxContent></mc:Choice><mc:Fallback><w:txbxContent>${p(text)}</w:txbxContent></mc:Fallback></mc:AlternateContent></w:r></w:p>"
        val pairs = listOf<Triple<String, ByteArray, ByteArray>>(
            listOf("100", "900").map { doc("<w:tbl><w:tr>${cell("Price")}${held(cell(it))}</w:tr></w:tbl>") }.let { Triple("cell.docx", it[0], it[1]) },
            listOf("100", "900").map { doc("<w:tbl><w:tr>${cell("Head")}</w:tr>${held("<w:tr>${cell(it)}</w:tr>")}</w:tbl>") }.let { Triple("row.docx", it[0], it[1]) },
            listOf("100", "900").map { doc(p("x"), "word/header2.xml" to "<w:hdr>${p(it)}</w:hdr>") }.let { Triple("header.docx", it[0], it[1]) },
            listOf("net of tax", "plus tax").map { doc(p("x"), "word/endnotes.xml" to "<w:endnotes><w:endnote w:id=\"2\">${p(it)}</w:endnote></w:endnotes>") }.let { Triple("endnote.docx", it[0], it[1]) },
            listOf("F0A8", "F0FE").map { doc("<w:p><w:r><w:sym w:font=\"Wingdings\" w:char=\"$it\"/><w:t> I agree</w:t></w:r></w:p>") }.let { Triple("sign.docx", it[0], it[1]) },
            listOf("0", "1").map { doc("<w:p><w:r><w:fldChar><w:ffData><w:checkBox><w:checked w:val=\"$it\"/></w:checkBox></w:ffData></w:fldChar></w:r></w:p>") }.let { Triple("box.docx", it[0], it[1]) },
            Triple("hyphen.docx", doc("<w:p><w:r><w:t>5</w:t><w:noBreakHyphen/><w:t>10 days</w:t></w:r></w:p>"), doc(p("510 days"))),
            Triple("break.docx", doc("<w:p><w:r><w:t>5</w:t><w:cr/><w:t>10 days</w:t></w:r></w:p>"), doc(p("510 days"))),
            Triple("struck.docx", doc(p("no right to refund")), doc("<w:p><w:r><w:rPr><w:strike/></w:rPr><w:t>no right to refund</w:t></w:r></w:p>")),
            Triple("moved.docx", doc("<w:p><w:r><w:t>One</w:t><w:footnoteReference w:id=\"1\"/></w:r></w:p>${p("Two")}"), doc("${p("One")}<w:p><w:r><w:t>Two</w:t><w:footnoteReference w:id=\"1\"/></w:r></w:p>")),
            listOf("refund in 30 days", "no refund").map { doc("<w:p><w:hyperlink w:anchor=\"refund\"><w:r><w:t>$it</w:t></w:r></w:hyperlink></w:p>") }.let { Triple("link.docx", it[0], it[1]) },
            listOf("100", "900").map { odt("<table:table><table:table-row-group><table:table-row><table:table-cell><text:p>$it</text:p></table:table-cell></table:table-row></table:table-row-group></table:table>") }.let { Triple("group.odt", it[0], it[1]) },
            listOf("100", "900").map { odt("<text:p>x</text:p>", "<style:master-page><style:footer><text:p>$it</text:p></style:footer></style:master-page>") }.let { Triple("footer.odt", it[0], it[1]) },
            listOf("100", "900").map { odt("<text:p>x<text:note><text:note-citation>1</text:note-citation><text:note-body><text:p>$it</text:p></text:note-body></text:note> y</text:p>") }.let { Triple("note.odt", it[0], it[1]) },
            listOf("сто", "две").map { "<html><head><meta charset=\"windows-1251\"></head><p>Цена $it</p></html>".toByteArray(charset("windows-1251")) }.let { Triple("old.html", it[0], it[1]) },
            listOf("100", "900").map { "<form id=\"aspnetForm\"><p>Price $it</p></form>".toByteArray() }.let { Triple("form.html", it[0], it[1]) },
            listOf("100", "900").map { "<p>Price <a id=\"ref-price\">$it</a></p>".toByteArray() }.let { Triple("ref.html", it[0], it[1]) },
            Triple("glue.html", "<article>Pay 10</article><article>0 days</article>".toByteArray(), "<article>Pay 1</article><article>00 days</article>".toByteArray()),
            listOf("100", "900").map { "<FictionBook><body><section><p>Text <a l:href=\"#x\">$it units</a></p></section><section id=\"x\"><p>t</p></section></body></FictionBook>".toByteArray() }.let { Triple("link.fb2", it[0], it[1]) },
            listOf("é", "è").map { "<?xml version=\"1.0\" encoding=\"windows-1252\"?><FictionBook><body><section><p>pay$it</p></section></body></FictionBook>".toByteArray(charset("windows-1252")) }.let { Triple("west.fb2", it[0], it[1]) },
            Triple("days.xlsx", sheet("0.5", "[h]:mm"), sheet("1.5", "[h]:mm")), Triple("hours.xlsx", sheet("1.25", "[hh]:mm"), sheet("1.75", "[hh]:mm")),
            Triple("money.xlsx", sheet("100", "#,##0 [\$USD]"), sheet("100", "#,##0 [\$EUR]")), Triple("close.xlsx", sheet("100", "0.00 [\$h]"), sheet("100.4", "0.00 [\$h]")),
            listOf("USD", "EUR").map { zipped(mapOf("content.xml" to "<office:document-content><office:body><office:spreadsheet><table:table table:name=\"A\"><table:table-row><table:table-cell office:value-type=\"currency\" office:currency=\"$it\" office:value=\"100\"><text:p>100</text:p></table:table-cell></table:table-row></table:table></office:spreadsheet></office:body></office:document-content>")) }.let { Triple("money.ods", it[0], it[1]) },
            Triple("spaces.txt", "a  b".toByteArray(), "a b".toByteArray()),
            Triple("text.docx", doc(box("100")), doc(box("900"))),
        )
        for ((name, old, new) in pairs) {
            val rows = Diff.lines(lines(file("old-$name", old)), lines(file("new-$name", new)))
            assertTrue(name, rows.any { it.kind != Kind.Same })
            for (row in rows) if (row.kind == Kind.Changed) assertTrue(name, row.pieces.any { it.kind != Kind.Same })
        }
        assertEquals("a box of text once", 1, lines(file("one.docx", doc(box("100")))).size)
    }

    @Test fun `what is not sure is told`() = runBlocking {
        val edited = "<w:p><w:r><w:t>Price </w:t></w:r><w:del><w:r><w:delText>100</w:delText></w:r></w:del><w:ins><w:r><w:t>900</w:t></w:r></w:ins></w:p>"
        val found = read(file("edited.docx", word(edited)))
        assertTrue(found.pending); assertEquals(listOf("Price 900"), found.lines.map { it.text })
        assertFalse(read(file("clean.docx", word("Price 900"))).pending)
        assertTrue(read(file("scan.docx", word("<w:p><w:r><w:drawing/></w:r></w:p>"))).lines.isEmpty())
        assertTrue(read(file("unknown.html", "<p>Цена</p>".toByteArray(charset("windows-1251")))).broken)
    }

    @Test fun `a note put in before does not change the others`() = runBlocking {
        fun doc(vararg ids: Int) = zipped(mapOf("word/document.xml" to "<w:document><w:body>" + ids.joinToString("") { "<w:p><w:r><w:t>Clause $it</w:t><w:footnoteReference w:id=\"$it\"/></w:r></w:p>" } + "</w:body></w:document>",
            "word/footnotes.xml" to "<w:footnotes>" + ids.joinToString("") { "<w:footnote w:id=\"$it\"><w:p><w:r><w:t>Note $it</w:t></w:r></w:p></w:footnote>" } + "</w:footnotes>"))
        val rows = Diff.lines(lines(file("two.docx", doc(2, 3))), lines(file("three.docx", doc(1, 2, 3))))
        assertEquals(listOf(Kind.New, Kind.Same, Kind.Same, Kind.New, Kind.Same, Kind.Same), rows.map { it.kind })
    }

    @Test fun `a very long line is cut for the screen and stays whole`() {
        val old = (0..20_000).joinToString(",") { "\"k$it\":1" }
        val new = old.replace("\"k777\":1", "\"k777\":2")
        val row = Diff.lines(listOf(Diff.Line(old)), listOf(Diff.Line(new))).single()
        assertTrue(row.parts.size > 50); assertTrue(row.parts.all { part -> part.sumOf { it.text.length } <= 2000 })
        assertEquals(new, row.pieces.filter { it.kind != Kind.Gone }.joinToString("") { it.text })
        val seen = icu.samoilov.archiver.ui.shown(listOf(row), emptySet())
        assertTrue("the change is found at once", seen.size < 8 && seen.count { it.first } == 1)
        assertEquals(row.parts.size, icu.samoilov.archiver.ui.shown(listOf(row), setOf(0, seen.last { it.row == null }.run)).count { it.row != null })
        assertEquals(listOf("1" to Kind.Gone, "2" to Kind.New), row.pieces.filter { it.kind != Kind.Same }.map { it.text to it.kind })
    }
}
