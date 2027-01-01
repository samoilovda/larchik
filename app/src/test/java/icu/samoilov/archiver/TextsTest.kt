package icu.samoilov.archiver

import icu.samoilov.archiver.Diff.Kind
import icu.samoilov.archiver.read.lines
import icu.samoilov.archiver.read.zipped
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TextsTest {
    @get:Rule val folder = TemporaryFolder()
    private fun file(name: String, bytes: ByteArray) = folder.root.resolve(name).also { it.writeBytes(bytes) }
    private fun word(vararg paragraphs: String) = zipped(mapOf("word/document.xml" to
        "<w:document><w:body>" + paragraphs.joinToString("") { if (it.startsWith("<")) it else "<w:p><w:r><w:t>$it</w:t></w:r></w:p>" } + "</w:body></w:document>"))
    private fun cell(text: String) = "<w:tc><w:p><w:r><w:t>$text</w:t></w:r></w:p></w:tc>"

    @Test fun `a contract with another price, in Word and in Writer`() = runBlocking {
        val table = "<w:tbl><w:tr>${cell("Товар")}${cell("Цена")}</w:tr><w:tr>${cell("Стул")}${cell("100")}</w:tr></w:tbl>"
        val old = file("old.docx", word("Договор", "Срок — десять дней.", table, "Подписи"))
        val new = file("new.docx", word("Договор", "Срок — пять дней.", table.replace("100", "120"), "Подписи"))
        val a = Texts.lines(old, emptyList())
        assertEquals(listOf("Договор", "Срок — десять дней.", "Товар │ Цена", "Стул │ 100", "Подписи"), a.map { it.text })
        val rows = Diff.lines(a, Texts.lines(new, emptyList()))
        assertEquals(listOf(Kind.Same, Kind.Changed, Kind.Same, Kind.Changed, Kind.Same), rows.map { it.kind })
        assertEquals("десять" to "пять", rows[1].pieces.let { all -> all.single { it.kind == Kind.Gone }.text to all.single { it.kind == Kind.New }.text })
        val writer = file("same.odt", zipped(mapOf("content.xml" to "<office:document-content><office:body><office:text><text:p>Договор</text:p><text:p>Срок — десять  дней.</text:p></office:text></office:body></office:document-content>")))
        assertEquals(listOf("Договор", "Срок — десять дней."), Texts.lines(writer, emptyList()).map { it.text })
    }

    @Test fun `rows of a sheet are told by their numbers`() = runBlocking {
        fun book(price: String) = zipped(mapOf("xl/workbook.xml" to "<workbook><sheets><sheet name=\"Смета\" r:id=\"a\"/></sheets></workbook>",
            "xl/worksheets/sheet1.xml" to "<worksheet><sheetData><row r=\"1\"><c r=\"A1\" t=\"inlineStr\"><is><t>Стул</t></is></c><c r=\"B1\"><v>$price</v></c></row><row r=\"5\"><c r=\"A5\"><v>7</v></c></row></sheetData></worksheet>"))
        val old = Texts.lines(file("a.xlsx", book("100")), emptyList())
        assertEquals(listOf("1" to "Стул │ 100", "5" to "7"), old.map { it.where to it.text })
        assertEquals(listOf(Kind.Changed, Kind.Same), Diff.lines(old, Texts.lines(file("b.xlsx", book("120")), emptyList())).map { it.kind })
    }

    @Test fun `texts in different encodings are compared by their letters`() = runBlocking {
        val text = "Первая строка текста\nВторая строка, подлиннее\nТретья"
        val old = file("old.txt", text.toByteArray(charset("windows-1251")))
        val new = file("new.txt", (text + "\n").replace("\n", "\r\n").toByteArray())
        assertTrue(Diff.lines(Texts.lines(old, listOf("ru")), Texts.lines(new, listOf("ru"))).all { it.kind == Kind.Same })
    }

    @Test fun `a note put in before does not change the others`() {
        fun page(n: Int) = "<p>One<sup><a id=\"ref$n\" href=\"#fn$n\">${n + 1}</a></sup> two.</p><aside id=\"fn$n\"><p>Note</p><a href=\"#ref$n\">↩</a></aside>"
        assertEquals(listOf("One two.", "Note"), lines(page(0)))
        assertEquals(lines(page(0)), lines(page(4)))
    }
}
