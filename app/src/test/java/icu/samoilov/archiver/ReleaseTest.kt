package icu.samoilov.archiver

import icu.samoilov.archiver.engine.Archive
import icu.samoilov.archiver.engine.NameEncoding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class ReleaseTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun unreadIsNotEmpty() = runBlocking<Unit> {
        assertNull(FolderPage().files)
        assertNull(FolderPage.read(temp.root.resolve("missing"), true, true))
        assertTrue(FolderPage.read(temp.root, false, false)!!.files!!.isEmpty())
    }

    @Test fun rowsAndTotalsComeTogether() = runBlocking<Unit> {
        val ten = temp.newFile("10").apply { writeText("a") }
        val two = temp.newFile("2").apply { writeText("bb") }
        val folder = temp.newFolder("z")
        folder.resolve("inside").writeText("not counted")
        temp.newFile(".hidden")
        val read = FolderPage.read(temp.root, false, true)!!
        assertEquals(1, read.folders)
        assertEquals(3L, read.bytes)
        assertTrue(read.info.getValue(folder).folder)
        assertEquals(two.lastModified(), read.info.getValue(two).modified)
        assertEquals(2L, read.info.getValue(two).size)
        assertEquals(listOf(folder, two, ten), read.sorted(ArchiverModel.Order.Name, emptyMap()).files)
        assertEquals(listOf(folder, ten, two), read.sorted(ArchiverModel.Order.SizeBack, emptyMap()).files)
    }

    @Test fun navigationNeverSavesPasswords() {
        val folder = File("/phone/books")
        val file = folder.resolve("one.zip")
        val content = Archive(file, emptyList(), NameEncoding.CyrillicDos, "secret", false, Archive.Core.Rust)
        val open = ArchiverModel.OpenArchive(file, File("/phone/out"), content, "chapter", finding = "*.txt")
        val saved = navigation(folder, true, "book", open, File("/cache"))
        assertFalse(saved.toString().contains("secret"))
        assertEquals(mapOf("folder" to folder.path, "choose" to "1", "search" to "book", "source" to file.path,
            "home" to "/phone/out", "encoding" to "CyrillicDos", "path" to "chapter", "find" to "*.txt"), saved)
        val picking = navigation(folder, false, "x".repeat(100_000), open, File("/cache"), File("/phone/out/sub"))
        assertFalse("search" in picking)
        assertEquals("/phone/out/sub", picking["picker"])
        assertTrue(navigation(folder, false, null, open.copy(source = File("/cache/shared/1/a.zip")), File("/cache")).isEmpty())
    }

    @Test fun chooseEvenAnArchiveToCompress() {
        val names = listOf("one.zip")
        assertEquals(0, Storage.delivery(names).first)
        assertNull(Storage.delivery(names, compress = true).first)
        assertNull(Storage.delivery(listOf("a.001", "a.002"), compress = true).first)
    }

    @Test fun oneExtensionForTheChosenFormat() {
        val zip = ArchiverModel.NewArchive(emptyList(), temp.root, "  books.2026.ZIP ")
        assertEquals("books.2026.zip", zip.title)
        assertEquals("books.2026.7z", zip.copy(sevenZ = true).title)
        assertEquals("books.7z", zip.copy(name = "books.7Z", sevenZ = true).title)
        assertEquals("books.tar.zip", zip.copy(name = "books.tar").title)
        for (bad in listOf("", " ", ".zip", "..", "../books", " . .7z")) assertFalse(zip.copy(name = bad).ready)
    }

    @Test fun hiddenPasswordNeedsAnExactMatch() {
        val plain = ArchiverModel.NewArchive(emptyList(), temp.root, "books")
        assertTrue(plain.ready)
        val locked = plain.copy(password = "Ab c ")
        assertFalse(locked.shown)
        assertFalse(locked.ready)
        assertFalse(locked.copy(again = "Ab c").ready)
        assertFalse(plain.copy(again = "Ab c ").ready)
        assertTrue(locked.copy(again = locked.password).ready)
        val shown = locked.copy(shown = true)
        assertTrue(shown.ready)
        assertFalse(shown.copy(home = File("other"), shown = false).ready)
    }

    @Test fun copyInPlaceButMoveElsewhere() {
        val home = File("/phone")
        val other = File("/card")
        val pending = FileActions.Carried(listOf(home.resolve("a"), home.resolve("b")), copy = false)
        assertEquals(home, pending.from)
        assertFalse(pending.canPut(home))
        assertTrue(pending.canPut(other))
        assertTrue(pending.copy(copy = true).canPut(home))
        val mixed = pending.copy(files = pending.files + other.resolve("c"))
        assertNull(mixed.from)
        assertTrue(mixed.canPut(home))
    }

    @Test fun knownSizesBeforeCopying() {
        assertEquals(15L, Storage.copySize(listOf(10L, null, -1L, 5L)))
        assertEquals(Long.MAX_VALUE, Storage.copySize(listOf(Long.MAX_VALUE, 1L)))
    }

    @Test fun cancelledCopyLeavesNothing() {
        val target = temp.root.resolve("delivery")
        val plan = Storage.delivery(listOf("one", "two"), compress = true)
        assertThrows(CancellationException::class.java) {
            runBlocking {
                Storage.copyFiles(target, plan) {
                    if (it == 1) throw CancellationException()
                    "first".byteInputStream()
                }
            }
        }
        assertFalse(target.exists())
    }

    @Test fun systemBackAtHome() {
        assertFalse(handleBack(false, false, 30))
        assertTrue(handleBack(false, true, 30))
        assertFalse(handleBack(false, true, 31))
        assertFalse(handleBack(false, false, 36))
        assertTrue(handleBack(true, false, 36))
    }

    @Test fun translatedResources() {
        val format = Regex("""%\d+\$[sd]""")
        fun read(dir: String, file: String): Map<String, List<String>> {
            val xml = File("src/main/res/$dir/$file.xml")
            val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml).documentElement.childNodes
            val result = mutableMapOf<String, List<String>>()
            for (i in 0 until nodes.length) {
                val element = nodes.item(i) as? Element ?: continue
                val key = element.tagName + "/" + element.getAttribute("name")
                fun args(text: String) = format.findAll(text).map { it.value }.sorted().toList()
                val items = element.getElementsByTagName("item")
                val forms = (0 until items.length).map { items.item(it) as Element }
                if (forms.isNotEmpty() && dir == "values-es")
                    assertEquals(key, setOf("one", "many", "other"), forms.map { it.getAttribute("quantity") }.toSet())
                val expected = args((forms.firstOrNull() ?: element).textContent)
                forms.forEach { assertEquals(key, expected, args(it.textContent)) }
                assertNull(result.put(key, expected))
            }
            return result
        }
        for (file in listOf("strings", "files")) for (lang in listOf("ru", "es"))
            assertEquals("$lang/$file", read("values", file), read("values-$lang", file))
    }
}
