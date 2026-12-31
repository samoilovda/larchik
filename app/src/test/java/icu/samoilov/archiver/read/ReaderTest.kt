package icu.samoilov.archiver.read

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.count
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random

class ReaderTest {
    @get:Rule val folder = TemporaryFolder(File("build"))

    private fun sample(ext: String, bytes: ByteArray) = folder.newFile("Книга-" + folder.root.list()!!.size + ".$ext")
        .apply { writeBytes(bytes) }

    private suspend fun rejects(reason: Reason, block: suspend () -> Unit) {
        try { block(); fail("Expected $reason") }
        catch (e: ReadError) { assertEquals(reason, e.reason) }
    }

    @Test fun formats() = runBlocking {
        for (ext in listOf("EPUB","fb2","Fb2.ZIP","docx","odt","xlsx","ods","MD","Markdown","html","htm","xhtml"))
            assertTrue(reads("книга.$ext"))
        for (ext in listOf("doc","xls","zip","epub.zip","jpg","html.bak")) assertFalse(reads("книга.$ext"))
        rejects(Reason.DOC) { openBook(sample("doc", byteArrayOf())) }
        rejects(Reason.XLS) { openTable(sample("xls", byteArrayOf())) }
    }

    private fun safe(html: String) {
        for (token in listOf("bad","script","iframe","<meta","<form","onerror","https:","//","@import","image-set"))
            assertFalse(html, html.contains(token, true))
        assertTrue("color:red" in html && "font-weight:bold" in html)
    }

    @Test fun spineAndResources() = runBlocking {
        for (old in listOf(false, true)) openBook(sample("epub", zipped(epub(old)))).use { book ->
            assertEquals("Книга", book.title)
            assertEquals("Лев", book.author)
            assertEquals(listOf("Первая","Далее"), book.chapters.map { it.title })
            assertEquals(listOf(0,1), book.chapters.map { it.depth })
            assertTrue(book.parts.all { it.size > 0 })
            val page = book.page(book.chapters.first().address)
            safe(page)
            assertTrue("%20" in book.parts.first().address)
            assertTrue(book.parts.last().address in page && book.cover!! in page)
            assertEquals("фото", book.file(book.cover!!)!!.second.decodeToString())
            val style = book.file("/Книга/css/a.css")!!
            assertEquals("text/css", style.first)
            val css = style.second.decodeToString()
            assertTrue(css, "color:green" in css && "bad" !in css && "a.ttf" in css && "@font-face" in css && "Слово" in css)
            assertEquals("font/ttf", book.file("/Книга/a.ttf")!!.first)
            assertNull(book.file("/%2e%2e/Книга/рис.png"))
            assertNull(book.file("https://host/рис.png"))
            assertEquals(listOf(2,1), book.find("зиМа").map { it.count })
            assertTrue(book.find("bold").isEmpty())
            val search = launch(start = CoroutineStart.UNDISPATCHED) { book.find("Зима") }
            search.cancel()
            search.join()
            assertTrue(search.isCancelled)
        }
    }

    @Test fun restrictions() = runBlocking {
        rejects(Reason.FIXED) { openBook(sample("epub", zipped(epub(layout =
            """<meta property="rendition:layout">pre-paginated</meta>""")))) }
        rejects(Reason.DRM) { openBook(sample("epub", zipped(epub(lock = "other")))) }
        val parts = epub(lock = "http://www.idpf.org/2008/embedding")
        openBook(sample("epub", zipped(parts))).use {
            val font = it.file("/Книга/a.ttf")!!.second
            val mask = MessageDigest.getInstance("SHA-1").digest("123".toByteArray())
            for (i in font.indices) font[i] = (font[i].toInt() xor mask[i].toInt()).toByte()
            assertEquals("шрифт", font.decodeToString())
        }
    }

    @Test fun fb2EncodingsAndNotes() = runBlocking {
        val files = listOf("windows-1251","UTF-8","UTF-16","KOI8-R").map {
            sample("fb2", ("<?xml version=\"1.0\" encoding=\"$it\"?>" + fb).toByteArray(charset(it)))
        } + sample("fb2.zip", zipped(mapOf("книга.fb2" to fb)))
        for (file in files) openBook(file).use { book ->
            assertEquals("Лев Толстой", book.author)
            assertEquals("Книга", book.title)
            assertEquals(listOf("Глава","Внутри","Сноска"), book.chapters.map { it.title })
            assertEquals(listOf(0,1,0), book.chapters.map { it.depth })
            val html = book.page(book.chapters.first().address)
            assertTrue(html, "А &amp; Б" in html && "<blockquote>" in html && "Строка" in html && "<table>" in html)
            val note = book.chapters.last().address
            assertTrue(note in html && "/part0#ref0" in book.page(note))
            assertEquals("Д", book.file(book.cover!!)!!.second.decodeToString())
            rejects(Reason.BROKEN) { book.file("/сломано") }
        }
        openBook(sample("fb2", fb.substringBefore("</epigraph>").toByteArray())).use {
            assertEquals(1, it.find("ЭПИГРАФ").single().count)
        }
    }

    @Test fun wordAndWriter() = runBlocking {
        for ((ext, parts) in mapOf("docx" to docx, "odt" to odt)) openBook(sample(ext, zipped(parts))).use {
            val chapter = it.chapters.single()
            assertEquals("Заголовок", chapter.title)
            assertEquals(1, chapter.depth)
            val html = it.page(chapter.address)
            for (token in listOf("<b>","важно","<hr>","<a href=","<ul>","<img src=","colspan=\"2\"","rowspan=\"2\"","Ячейка","Примечание","#ref"))
                assertTrue("$token in $html", token in html)
            if (ext == "docx") for (token in listOf("<i>","<u>","<s>","<ol>")) assertTrue(html, token in html)
            assertFalse("удалено" in html)
            val image = html.substringAfter("<img src=\"").substringBefore('"')
            assertEquals("фото", it.file(image)!!.second.decodeToString())
        }
    }

    @Test fun sheets() = runBlocking {
        for ((ext, parts) in mapOf("xlsx" to xlsx, "ods" to ods)) openTable(sample(ext, zipped(parts))).use {
            assertEquals(listOf("Лист","Итог"), it.sheets)
            val row = listOf("Слово","","Тут","2024-01-01","TRUE","#REF!","5")
            assertEquals(List(if (ext == "ods") 2 else 1) { row }, it.rows(0).toList())
            assertEquals(row.map(String::length), it.widths(0))
            if (ext == "ods") assertEquals(listOf("1","1"), it.rows(1).first())
            else assertEquals(listOf(emptyList(),emptyList(),listOf("2024-01-01")), it.rows(1).toList())
        }
    }

    @Test(timeout = 60000) fun streaming() = runBlocking {
        val path = "xl/worksheets/а.xml"
        val row = """<row><c t="s"><v>0</v></c></row>"""
        fun sheet(body: String) = sample("xlsx", zipped(xlsx + (path to "<worksheet>$body</worksheet>")))
        val table = openTable(sheet(row.repeat(100000)))
        table.use {
            assertEquals("Слово", it.rows(0).first().single())
            assertEquals(100000, it.rows(0).count())
        }
        rejects(Reason.CLOSED) { table.rows(0).first() }
        val body = "<table name=\"Строки\">" +
            "<table-row><table-cell><p>да</p></table-cell></table-row>".repeat(100000) + "</table>"
        openTable(sample("ods", zipped(mapOf("content.xml" to body)))).use {
            assertEquals("да", it.rows(0).first().single())
            assertEquals(100000, it.rows(0).count())
        }
        openTable(sheet(row.repeat(500) + "<x>".repeat(201))).use {
            assertEquals("Слово", it.rows(0).first().single())
            rejects(Reason.DEPTH) { it.rows(0).count() }
        }
    }

    @Test fun localFiles() = runBlocking {
        val html = "<h2>Шапка</h2><img src='рис%20а.png'>" + attacks
        folder.newFile("рис а.png").writeText("фото")
        folder.newFile("50% #.png").writeText("кадр")
        val dir = folder.newFolder("внутри")
        Files.createSymbolicLink(dir.resolve("ссылка.png").toPath(), folder.root.resolve("рис а.png").absoluteFile.toPath())
        val sub = dir.resolve("текст.html").apply { writeText(html) }
        openBook(sub).use {
            assertNull(it.file("ссылка.png"))
            assertNull(it.file("%2e%2e/рис%20а.png"))
            assertNull(it.file("%252e%252e/рис%20а.png"))
        }
        openBook(sample("html", html.toByteArray())).use {
            safe(it.page(it.chapters.single().address))
            assertEquals("кадр", it.file("/50%25%20%23.png")!!.second.decodeToString())
            assertEquals("фото", it.file("/рис%20а.png")!!.second.decodeToString())
        }
        val md = """
            # Книга
            **жирно** *курсив* [сюда](#начало) ![рисунок](рис%20а.png)
            > Цитата
            - пункт
            1. пункт
            | что | где |
            | --- | --- |
            | это | тут |
            ~~~
            <код>
            ~~~
            [нет](https://bad)
        """.trimIndent()
        openBook(sample("md", md.toByteArray())).use {
            val page = it.page(it.parts.single().address)
            val src = page.substringAfter("src=\"").substringBefore('"')
            assertEquals("фото", it.file(src)!!.second.decodeToString())
            for (token in listOf("<strong>","<em>","<a href=","<img ","src=\"/","<blockquote>","<ol>","<ul>","<table>","<code>","&lt;код&gt;"))
                assertTrue(page, token in page)
            assertFalse("bad" in page)
        }
    }

    @Test(timeout = 10000) fun entitiesAndDepth() = runBlocking {
        val billion = buildString {
            append("<!ENTITY x0 'ах'>")
            for (i in 1..9) append("<!ENTITY x$i '" + ("&x" + (i - 1) + ";").repeat(10) + "'>")
        }
        val uri = folder.newFile("секрет").apply { writeText("не читать") }.toURI()
        for (defs in listOf(billion, """<!ENTITY x9 SYSTEM "$uri">""")) {
            val xml = "<!DOCTYPE FictionBook [$defs]><FictionBook><body><p>&x9;</p></body></FictionBook>"
            rejects(Reason.BROKEN) { openBook(sample("fb2", xml.toByteArray())) }
            rejects(Reason.BROKEN) { openBook(sample("html", xml.toByteArray())) }
        }
        rejects(Reason.DEPTH) { openBook(sample("html", "<div>".repeat(201).toByteArray())) }
    }

    @Test fun bombs() = runBlocking {
        val buffer = ByteArray(1024 * 1024)
        for (sizes in listOf(listOf(101),listOf(80,80,41))) {
            val zip = folder.newFile("бомба" + sizes.size + ".epub")
            ZipOutputStream(zip.outputStream()).use {
                for ((i, size) in sizes.withIndex()) {
                    it.putNextEntry(ZipEntry("$i"))
                    repeat(size) { _ -> it.write(buffer) }
                    it.closeEntry()
                }
            }
            rejects(Reason.LARGE) { openBook(zip) }
        }
    }

    @Test(timeout = 90000) fun mutations() = runBlocking {
        val random = Random(3107)
        fun mutate(bytes: ByteArray): ByteArray {
            val copy = bytes.copyOf()
            repeat(random.nextInt(1, 7)) {
                val i = random.nextInt(copy.size)
                copy[i] = (copy[i].toInt() xor random.nextInt(1, 256)).toByte()
            }
            return if (random.nextInt(5) == 0) copy.copyOf(random.nextInt(copy.size)) else copy
        }
        suspend fun exercise(ext: String, parts: Map<String, String>) {
            val file = folder.newFile("битая-" + folder.root.list()!!.size + ".$ext")
            val raw = parts[""]
            val source = raw?.toByteArray() ?: zipped(parts)
            repeat(300) { i ->
                val bytes = if (raw != null || i % 5 == 0) mutate(source) else {
                    val key = parts.keys.random(random)
                    zipped(parts + (key to mutate(parts.getValue(key).toByteArray()).decodeToString()))
                }
                file.writeBytes(bytes)
                try {
                    if (isTable(file.name)) openTable(file).use { table ->
                        for (sheet in table.sheets.indices) table.rows(sheet).count()
                    } else openBook(file).use { book ->
                        for (part in book.parts) book.text(part.address)
                        book.cover?.let { book.file(it) }
                        book.find("Книга")
                    }
                } catch (_: ReadError) { /* malformed input */ }
            }
        }
        exercise("epub", epub())
        exercise("epub", epub(true))
        exercise("fb2", mapOf("" to fb))
        exercise("fb2.zip", mapOf("первая.fb2" to fb))
        exercise("docx", docx)
        exercise("odt", odt)
        exercise("xlsx", xlsx)
        exercise("ods", ods)
        exercise("html", mapOf("" to attacks))
        exercise("md", mapOf("" to "# Заголовок\n> **Я**\n![картинка](рядом.png)\n* [слово](#тут)"))
    }
}
