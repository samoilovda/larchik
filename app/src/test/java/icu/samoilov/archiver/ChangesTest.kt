package icu.samoilov.archiver

import icu.samoilov.archiver.engine.Archive
import icu.samoilov.archiver.engine.Entry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ChangesTest {
    @get:Rule val temp = TemporaryFolder()
    private val first = File("a.7z.001")
    private val result = ArchiverModel.Result(first, listOf(first, File("a.7z.002")), true, null, emptyList())
    private fun archive(vararg paths: String) = Archive(first, paths.map { Entry(it, false, 1, null, false) }, null, null, false, Archive.Core.Rust)

    @Test fun photoInAList() {
        val item = ArchiverModel.Shown(archive("a/x.jpg").entries.single())
        assertEquals("a/x.jpg", ArchiverModel.photoKey(item, null))
        assertEquals("x.jpg", ArchiverModel.photoKey(ArchiverModel.Shown(File("x.jpg")), null))
        assertNull(ArchiverModel.photoKey(item, result))
    }

    @Test fun insideArchives() = runBlocking {
        val a = archive("a/Счёт.PDF", "b/счёт.txt", "a/Счёт.PDF")
        assertEquals(listOf("a/Счёт.PDF"), matches(a, "*.pdf"))
        assertEquals(listOf("a/Счёт.PDF", "b/счёт.txt"), matches(a, "СЧЁТ"))
    }

    @Test fun furtherInTheSameFolder() = runBlocking<Unit> {
        val files = (1..1050).map { File("$it.jpg") }
        val pauses = mutableListOf<Int>()
        val shown = FileActions.pages(files.asSequence(), { true }) { page, pause -> if (pause) pauses += page.size }
        assertEquals(listOf(500, 1000), pauses)
        assertEquals(files, shown)
        FileActions.pages(files.take(500).asSequence(), { true }) { _, pause -> assertFalse(pause) }
    }

    @Test fun missingLegacyPiece() {
        for (name in listOf("a.zip", "a.z01", "a.z03", "a.rar", "a.r00", "a.r02")) temp.newFile(name)
        assertEquals(listOf("a.z02"), Storage.gaps(temp.root.resolve("a.zip")))
        assertEquals(listOf("a.r01"), Storage.gaps(temp.root.resolve("a.rar")))
    }

    @Test fun checkFirstPiece() {
        assertEquals(first, ArchiverModel.checkSource(result))
        assertNull(ArchiverModel.checkSource(result.copy(created = false)))
    }

    @Test fun bothNamesInMedia() {
        val old = temp.root.resolve("old")
        val now = temp.newFolder("new")
        for (name in listOf("a/p.jpg", "b.mp3", ".hidden/secret.jpg", ".cover.jpg")) now.resolve(name).apply { parentFile!!.mkdirs(); writeText("x") }
        assertEquals(setOf(old.resolve("a/p.jpg"), old.resolve("b.mp3"), now.resolve("a/p.jpg"), now.resolve("b.mp3")), Media.paths(old, now).toSet())
        val trash = temp.root.resolve(Trash.FOLDER)
        assertTrue(now.renameTo(trash))
        assertEquals(setOf(old.resolve("a/p.jpg"), old.resolve("b.mp3")), Media.paths(old, trash).toSet())
        assertTrue(Media.paths(null, trash).none())
    }

    @Test fun mergeReportsRealNames() = runBlocking {
        val source = temp.newFolder("album")
        val target = temp.newFolder("to")
        val home = target.resolve("album").apply { mkdir() }
        for (name in listOf("a.jpg", "b.jpg")) {
            source.resolve(name).writeText(name)
            home.resolve(name).writeText(if (name == "a.jpg") name else "different")
        }
        val changed = mutableMapOf<File?, File>()
        Disk.bring(listOf(source), target, temp.newFolder(), false, true, true, {}, changed = { old, new -> changed[old] = new })
        assertEquals(home.resolve("a.jpg"), changed[source.resolve("a.jpg")])
        assertEquals(home.resolve("b (2).jpg"), changed[source.resolve("b.jpg")])
    }

    @Test fun mediaInBatches() {
        val files = (0 until 35000).map { File("photo$it.jpg") }
        val batches = Media.batches(files.asSequence()).toList()
        assertTrue(batches.all { it.size in 1..128 })
        assertEquals(files, batches.flatten())
        val folder = temp.newFolder()
        folder.resolve(".nomedia").createNewFile()
        folder.resolve("x.mp3").createNewFile()
        assertTrue(Media.paths(null, folder).none())
    }

    @Test fun nestedUntilClosed() {
        val cache = NestedPasswords()
        cache.save(first, "a/inner.rar", "hello")
        assertEquals("hello", cache.get(first, "a/inner.rar"))
        assertNull(cache.get(first, "b/inner.rar"))
        assertNull(cache.get(File("b.zip"), "a/inner.rar"))
        cache.clear()
        assertNull(cache.get(first, "a/inner.rar"))
    }

    @Test fun allPicked() {
        val a = archive("a/x", "a/y", "b")
        assertTrue(a.covers(listOf("a", "b")))
        assertTrue(a.covers(listOf("a/x", "a/y", "b")))
        assertFalse(a.covers(listOf("a")))
        assertNull(ArchiverModel.OpenArchive(first, temp.root, a, finding = "no").extraction(emptySet(), emptyList(), false))
    }

    @Test(timeout = 5000) fun manyPhotos() {
        val names = (35000 downTo 1).map { "IMG_$it.jpg" }
        val a = ArchiverModel.OpenArchive(first, temp.root, archive(*names.toTypedArray()))
        val shown = a.shown(ArchiverModel.Order.Name)
        assertEquals("IMG_2.jpg", shown[1].path)
        assertEquals(35000, Disk.roots(names.map(::File)).size)
    }
}
