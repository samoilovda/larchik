package icu.samoilov.archiver

import icu.samoilov.archiver.Compare.Folder
import icu.samoilov.archiver.Compare.Inside
import icu.samoilov.archiver.Compare.Item
import icu.samoilov.archiver.Compare.Row
import icu.samoilov.archiver.Compare.Verdict.*
import icu.samoilov.archiver.engine.Entry
import icu.samoilov.archiver.engine.SourceChanged
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

class TakeTest {
    @get:Rule val folder = TemporaryFolder()
    private val home get() = folder.root
    private val source get() = home.resolve("new")
    private val target get() = home.resolve("old")
    private val part get() = home.resolve("part")
    private val row = Row(Item("OLD", false, 6), Item("old", false, 3), Different)

    private fun take(
        change: Row = row, trash: (File) -> Trash.Thrown = { Trash.put(it, home) }, progress: (Int) -> Unit = {},
    ) = runBlocking { takeRow(change, source, home, part, ByteArray(3), trash, Trash::restore, progress) }

    private fun prepare() { source.writeText("newest"); target.writeText("old") }

    private fun intact() {
        assertEquals("old", target.readText())
        assertEquals("newest", source.readText())
        assertTrue(Trash.list(home).isEmpty())
    }

    @Test fun anInPlaceEditWithRestoredTimeIsCaughtByItsContents() {
        val left = folder.newFolder("left")
        val right = folder.newFolder("right")
        val a = left.resolve("x").apply { writeText("one") }
        val b = right.resolve("x").apply { writeText("two") }
        val change = runBlocking { Compare.compare(Folder(left), Folder(right)).rows.single() }
        assertNotNull(change.left!!.crc)
        assertNotNull(change.right!!.crc)
        val before = b.stamp()
        b.writeText("abc")
        Files.setLastModifiedTime(b.toPath(), before.modified)
        assertThrows(SourceChanged::class.java) {
            runBlocking { takeRow(change, a, right, part, ByteArray(3), { Trash.put(it, home) }, Trash::restore) {} }
        }
        assertEquals("abc", b.readText())
        assertTrue(Trash.list(home).isEmpty())
    }

    @Test fun encryptedSourcesStayInThePrivateFolder() {
        val cache = folder.newFolder("cache")
        assertEquals(part.resolve("source"), comparisonSource(part, null) { fail(); cache })
        assertEquals(cache, comparisonSource(part, "password") { cache })
    }

    @Test fun replacementsWithTheSameSizeAndTimeOnEitherSide() {
        val left = folder.newFolder("left")
        val right = folder.newFolder("right")
        val a = left.resolve("x").apply { writeText("one") }
        val b = right.resolve("x").apply { writeText("two") }
        for (file in listOf(b, a)) {
            val change = runBlocking { Compare.compare(Folder(left), Folder(right)).rows.single() }
            val next = home.resolve("next").apply { writeText("abc") }
            Files.setLastModifiedTime(next.toPath(), Files.getLastModifiedTime(file.toPath()))
            Files.move(next.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            assertThrows(SourceChanged::class.java) {
                runBlocking { takeRow(change, a, right, part, ByteArray(3), { Trash.put(it, home) }, Trash::restore) {} }
            }
            assertTrue(Trash.list(home).isEmpty())
            assertEquals("abc", file.readText())
            part.delete()
        }
    }

    @Test fun copyVerifyTrashAndRename() {
        prepare()
        val gone = take(trash = {
            assertEquals("newest", part.readText())
            Trash.put(it, home)
        })!!
        assertEquals("old", gone.item.readText())
        assertEquals("newest", target.readText())
        assertEquals("newest", source.readText())
        assertFalse(part.exists())
        assertEquals("old", Trash.restore(gone).readText())
        assertEquals("newest", target.readText())
    }

    @Test fun failureWhileWritingOrVerifying() {
        prepare()
        assertThrows(IOException::class.java) { take { throw IOException() } }
        intact()
        assertTrue(part.delete())
        assertThrows(SourceChanged::class.java) { take { part.writeText("broken") } }
        intact()
        assertTrue(part.delete())
        assertThrows(SourceChanged::class.java) { take(row.copy(left = row.left!!.copy(crc = 0))) }
        intact()
    }

    @Test fun failureInTrashOrRenameRestoresOriginal() {
        prepare()
        assertThrows(IOException::class.java) { take(trash = { throw IOException() }) }
        intact()
        assertTrue(part.delete())
        assertThrows(IOException::class.java) {
            take(trash = { file -> Trash.put(file, home).also { assertTrue(part.delete()) } })
        }
        intact()
    }

    @Test fun cancelDuringCopyAndAfterTrash() {
        prepare()
        assertThrows(CancellationException::class.java) {
            runBlocking { takeRow(row, source, home, part, ByteArray(3), { fail(); error(it) }, Trash::restore) { cancel() } }
        }
        intact()
        assertTrue(part.delete())
        assertThrows(CancellationException::class.java) {
            runBlocking { takeRow(row, source, home, part, ByteArray(3), { Trash.put(it, home).also { cancel() } }, Trash::restore) {} }
        }
        assertEquals("newest", target.readText())
        assertEquals("old", Trash.list(home).single().item.readText())
    }

    @Test fun newFileNeverReplacesLateArrivalOrTraversesLink() {
        prepare()
        val new = Row(Item("sub/a", false, 6), null, OnlyLeft)
        assertNull(take(new))
        assertEquals("newest", home.resolve("sub/a").readText())
        assertThrows(IOException::class.java) { take(new) }
        intact()
        assertTrue(part.delete())
        Files.createSymbolicLink(home.resolve("link").toPath(), home.toPath())
        for (path in listOf("link/old", "../other", "/other", ".larchik-trash/other", "dir/./file")) {
            assertThrows(SourceChanged::class.java) { child(home, path, true) }
        }
        target.writeText("late arrival")
        assertThrows(SourceChanged::class.java) { take() }
        assertEquals("late arrival", target.readText())
        assertTrue(Trash.list(home).isEmpty())
    }

    @Test fun emptyFoldersOnly() {
        assertTrue(source.mkdir())
        target.writeText("old")
        val folder = row.copy(left = Item("old", true, null))
        assertEquals("old", take(folder)!!.item.readText())
        assertTrue(target.isDirectory)
        target.resolve("new").writeText("stay")
        assertThrows(SourceChanged::class.java) { take(folder.copy(right = Item("old", true, null))) }
        assertEquals("stay", target.resolve("new").readText())
    }

    @Test fun directionUsesOnlyTheVerdict() {
        for (v in Compare.Verdict.entries) {
            val original = row.copy(verdict = v)
            assertEquals(v == OnlyLeft || v == Different, original.canTake)
            assertEquals(v == OnlyRight || v == Different, original.reversed().canTake)
            assertEquals(original, original.reversed().reversed())
        }
    }

    @Test fun partialRowsKeepDatesAndSkipTrash() {
        prepare()
        Trash.put(target, home)
        val items = listOf(Entry("new", false, 3, "2026-01-01", false), Entry("more", false, 0, null, false))
        val finished = mutableListOf<Row>()
        assertThrows(CancellationException::class.java) {
            runBlocking { Compare.compare(Folder(home), Inside(items), completed = { finished += it; cancel() }) }
        }
        assertEquals(source.lastModified(), finished.single().left!!.modified)
        assertEquals(items.first().modified, finished.single().right!!.date)
        val all = runBlocking { Compare.compare(Folder(home), Inside(items)) }
        assertEquals(mapOf(Different to 1, OnlyRight to 1), all.counts)
    }
}
