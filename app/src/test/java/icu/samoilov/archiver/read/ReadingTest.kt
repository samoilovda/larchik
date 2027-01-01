package icu.samoilov.archiver.read

import android.view.KeyEvent.*
import icu.samoilov.archiver.*
import icu.samoilov.archiver.ui.Command
import icu.samoilov.archiver.ui.Screen
import icu.samoilov.archiver.ui.command
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ReadingTest {
    @get:Rule val folder = TemporaryFolder(File("build"))

    @Test fun readingTypes() {
        for (ext in listOf("epub","fb2","fb2.zip","docx","odt","xlsx","ods","md","html","xhtml","doc","xls")) {
            val name = "A.$ext"
            assertTrue(Preview.shows(name.uppercase()))
            assertEquals(name, readingName("A", readingMime(name)))
        }
        assertEquals("book.fb2.zip", readingName("book.fb2.zip", "application/zip"))
        assertEquals("A", readingName("A", "text/plain"))
        assertEquals("A.md", readingName("A.md", "text/html"))
        assertFalse(readable("A.zip"))
    }

    @Test fun linksAreOptInAndOnlyForAnchors() = runBlocking {
        val file = folder.newFile("book.html")
        val url = "https://example.org/path?q=1#here"
        file.writeText("""<a href="$url">go</a><a href="http://example.org/">go</a>
            <a href="#next">next</a><img src="$url"><link rel="stylesheet" href="$url">$attacks""")
        openBook(file).use { assertFalse(url in it.page("/")) }
        openBook(file, webLinks = true).use {
            val page = it.page("/")
            assertTrue("href=\"$url\"" in page)
            assertTrue("href=\"http://example.org/\"" in page)
            assertTrue("href=\"#next\"" in page)
            assertFalse("src=\"$url\"" in page)
            assertFalse("bad" in page)
            assertNull(it.file(url))
        }
    }

    @Test fun onlyLocalPicturesReachThePage() = runBlocking {
        val parts = epub() + ("Книга/2.xhtml" to """<body><img src="рис.png"/>
            <img src="https://example.org/p.png" alt="remote"/><img src="//example.org/q.png"/></body>""")
        val file = folder.newFile("pictures.epub").apply { writeBytes(zipped(parts)) }
        openBook(file, webLinks = true).use { book ->
            val html = book.page(book.parts.last().address)
            val image = Regex("<img[^>]*>").findAll(html).single().value
            val src = image.substringAfter("src=\"").substringBefore('"')
            assertEquals(book.cover, src)
            val (mime, bytes) = book.file(src)!!
            assertEquals("image/png", mime)
            assertArrayEquals(parts.getValue("Книга/рис.png").toByteArray(), bytes)
        }
    }

    @Test fun externalLinksInBooksAndDocuments() = runBlocking {
        val url = "https://example.org/page"
        val link = """<a href="$url">go</a>"""
        val rels = """<Relationships><Relationship Id="pic" TargetMode="External" Target="$url"/></Relationships>"""
        val documents = mapOf(
            "md" to "[go]($url)".toByteArray(),
            "fb2" to fb.replace("Эпиграф", link).toByteArray(),
            "epub" to zipped(epub() + ("Книга/главы/т а.xhtml" to "<html><body>$link</body></html>")),
            "odt" to zipped(odt + ("content.xml" to odt.getValue("content.xml").replace("#узел", url))),
            "docx" to zipped(docx + mapOf("word/_rels/document.xml.rels" to rels,
                "word/document.xml" to docx.getValue("word/document.xml").replace("w:anchor=\"узел\"", "r:id=\"pic\"")))
        )
        for ((extension, data) in documents) {
            val file = folder.newFile("book.$extension").apply { writeBytes(data) }
            openBook(file, webLinks = true).use {
                val page = it.page(it.parts.first().address)
                assertTrue(extension, "href=\"$url\"" in page)
                assertFalse(extension, "src=\"$url\"" in page)
            }
        }
    }

    @Test fun weightedProgressAndPlace() {
        val outline = Outline(listOf(Part("/a", 100), Part("/b", 300)),
            listOf(Chapter("A", 0, "/a"), Chapter("B", 0, "/b#one"), Chapter("C", 1, "/b#two"))) {}
        assertEquals(1, outline.part("/b#two"))
        assertNull(outline.part("/unknown"))
        assertEquals(1, outline.chapter("/b"))
        assertEquals(2, outline.chapter("/b#two"))
        assertEquals(0, outline.percent(Place()))
        assertEquals(25, outline.percent(Place(1)))
        val mark = Place(1, .5f)
        assertEquals(62, outline.percent(mark))
        assertEquals(100, outline.percent(Place(1, 1f)))
        assertEquals(mark, Place.restore(mark.saved, 2))
        assertEquals(Place(), Place.restore(mark.saved, 1))
        assertEquals(Place(), Place.restore(Place(1, Float.NaN).saved, 2))
    }

    @Test fun wholeBookMatches() {
        val matches = Matches(listOf(Hit("/a", 2), Hit("/c", 3))) {}
        assertEquals(5, matches.count)
        assertEquals("/a" to 1, matches.at(1))
        assertEquals("/c" to 0, matches.at(2))
        assertEquals("/c" to 2, matches.at(-1))
        assertEquals("/a" to 0, matches.at(5))
        assertNull(Matches(emptyList()) {}.at(0))
    }

    @Test fun documentProgressAfterLayout() = runBlocking {
        val file = folder.newFile("long.docx").apply { writeBytes(zipped(docx)) }
        openBook(file).use { book ->
            val outline = Outline(book.parts, book.chapters) {}
            val start = Place().scrolled(0, 0)
            assertEquals(0, outline.percent(start))
            val top = start.scrolled(0, 2000, drawn = true)
            assertEquals(0, outline.percent(top))
            val middle = top.scrolled(1000, 2000)
            assertEquals(50, outline.percent(middle))
            assertEquals(25, outline.percent(middle.scrolled(1000, 4000, drawn = true)))
            assertEquals(100, outline.percent(middle.scrolled(2000, 2000)))
        }
    }

    @Test fun wideTables() = runBlocking {
        val excel = xlsx + ("xl/worksheets/а.xml" to """<worksheet><row><c r="XFD1"><v>7</v></c></row></worksheet>""")
        val calc = mapOf("content.xml" to """<table name="A"><table-row>
            <table-cell number-columns-repeated="16383"/><table-cell value="7"/></table-row></table>""")
        suspend fun check(row: List<String>, widths: IntArray) {
            assertEquals(16384, widths.size)
            val edges = columnEdges(widths) { it * 9 + 24 }
            val room = 345
            val end = edges.last() - room
            assertTrue(end > 1_000_000)
            val last = visibleColumns(edges, end, room)
            assertEquals(16379..16383, last)
            assertEquals("7", row[last.last])
            assertEquals(0..5, visibleColumns(edges, 1, room))
            assertEquals(0..4, visibleColumns(edges, 0, room))
        }
        for ((name, data) in mapOf("wide.xlsx" to excel, "wide.ods" to calc)) {
            val file = folder.newFile(name).apply { writeBytes(zipped(data)) }
            openTable(file).use {
                val sheet = sheetPages(it.rows(0), flowOf(0)).single()
                check(sheet[0]!!, sheet.widths)
            }
        }
        val (rows, widths) = icu.samoilov.archiver.Table(",".repeat(16383) + "7").cells()
        check(rows.single(), widths)
    }

    @Test fun partialColumns() {
        val edges = intArrayOf(0, 100, 400, 500)
        assertEquals(1..1, visibleColumns(edges, 150, 200))
        assertEquals(1..2, visibleColumns(edges, 350, 150))
        assertEquals(0..2, visibleColumns(edges, 0, 800))
        assertTrue(visibleColumns(edges, 0, 0).isEmpty())
        assertTrue(visibleColumns(intArrayOf(0), 0, 800).isEmpty())
    }

    @Test fun keys() {
        val screen = Screen.Reading
        assertEquals(Command.PageDown, command(KEYCODE_SPACE, screen))
        assertEquals(Command.PageUp, command(KEYCODE_PAGE_UP, screen))
        assertEquals(Command.Right, command(KEYCODE_DPAD_RIGHT, screen))
        assertEquals(Command.End, command(KEYCODE_MOVE_END, screen))
        assertEquals(Command.Find, command(KEYCODE_F, screen, ctrl = true))
        assertEquals(Command.Escape, command(KEYCODE_ESCAPE, screen, field = true))
        assertEquals(Command.PreviousMatch, command(KEYCODE_ENTER, screen, shift = true, field = true))
        assertNull(command(KEYCODE_SPACE, screen, field = true))
        assertNull(command(KEYCODE_DPAD_LEFT, screen, field = true))
    }

    @Test fun sheetStreamsStaySeparate() = runBlocking {
        for ((name, data) in mapOf("a.xlsx" to xlsx, "b.ods" to ods)) {
            val file = folder.newFile(name).apply { writeBytes(zipped(data)) }
            openTable(file).use { table ->
                val first = sheetPages(table.rows(0), flowOf(0)).single()
                val second = sheetPages(table.rows(1), flowOf(0)).single()
                assertEquals("Слово", first[0]?.first())
                assertEquals(7, first.widths.size)
                if (name == "a.xlsx") {
                    assertTrue(second[0]!!.isEmpty())
                    assertEquals("2024-01-01", second[2]?.single())
                } else assertEquals(listOf("1","1"), second[0])
            }
        }
    }

    @Test(timeout = 10000) fun boundedWindow() = runBlocking {
        var opened = 0
        var read = 0
        val rows = flow {
            opened++
            repeat(100000) { n ->
                read++
                emit(if (n == 500) listOf("a","b") else listOf(n.toString()))
            }
        }
        val start = sheetPages(rows, flowOf(0)).last()
        assertEquals(2 * pageRows, start.count)
        assertTrue(read < 1000)
        opened = 0
        val far = sheetPages(rows, (0 until 100000 step pageRows).asFlow()).last()
        assertEquals(1, opened)
        assertEquals(100000, far.count)
        assertEquals("0", far[0]?.single())
        assertEquals("99999", far[99999]?.single())
        assertNull(far[500])
        assertEquals(2, far.widths.size)
        val back = sheetPages(rows, flowOf(0, 5000, 500)).last()
        assertEquals(listOf("a","b"), back[500])
        assertNull(back[5000])
        assertEquals(0, sheetPages(emptyFlow(), flowOf(0)).single().count)
    }
}
