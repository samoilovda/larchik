package icu.samoilov.archiver

import icu.samoilov.archiver.ui.Command
import icu.samoilov.archiver.ui.move
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FoldersTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun gridBelongsToOneFolder() {
        val a = File("/a")
        val b = File("/b")
        val list = Views(false, emptyList())
        val details = list.next(a)
        val grid = details.next(a)
        assertEquals(Layout.List, list.at(a))
        assertEquals(Layout.Details, details.at(a))
        assertEquals(Layout.Grid, grid.at(a))
        assertEquals(Layout.Details, grid.at(b))
        assertEquals(Layout.Details, grid.at(null))
        assertEquals(Layout.List, grid.next(null).at(null))
        assertEquals(Layout.Grid, grid.next(null).at(a))
        assertEquals(list, grid.next(a))
        val many = (1..201).fold(details) { views, i -> views.next(File("/$i")) }
        assertEquals(200, many.grids.size)
        assertEquals(Layout.Details, many.at(File("/1")))
        assertEquals(Layout.Grid, many.at(File("/2")))
        assertEquals(Layout.Grid, many.at(File("/201")))
    }

    @Test fun gridSteps() {
        assertEquals(6, Command.Left.move(7, 10, 8, 4))
        assertEquals(8, Command.Right.move(7, 10, 8, 4))
        assertEquals(3, Command.Up.move(7, 10, 8, 4))
        assertEquals(9, Command.Down.move(5, 10, 8, 4))
        assertEquals(10, Command.Down.move(7, 10, 8, 4))
    }

    @Test fun pinsFirstWithoutDuplicates() {
        val a = File("/one/books")
        val b = File("/two/books")
        val c = File("/music")
        val pins = emptyList<File>().pin(a).pin(b)
        val row = pins.quickFolders(listOf(Storage.Card(a, a.name), Storage.Card(c, c.name))) { it.name }
        assertEquals(listOf(b, a, c), row.map { it.folder })
        assertEquals(3, row.map { it.name }.distinct().size)
        assertEquals(listOf(a), pins.pin(b))
        val full = (1..20).map { File("/$it") }
        assertEquals(full, full.pin(a))
        assertEquals(20, full.pin(full.last()).pin(a).size)
    }

    @Test fun renameAndMoveFollowTheActualFolder() = runBlocking {
        val source = temp.newFolder("a")
        val child = source.resolve("child").apply { mkdir() }
        val similar = temp.newFolder("ab")
        val into = temp.newFolder("dest")
        val renamed = source.resolveSibling("b")
        var pins = listOf(source, child, similar)
        assertTrue(Disk.rename(source, renamed.name))
        pins = pins.moved(source, renamed)
        assertEquals(listOf(renamed, renamed.resolve("child"), similar), pins)
        into.resolve("b").mkdir()
        Disk.bring(listOf(renamed), into, temp.newFolder(), false, false, false, {},
            movedFolder = { old, new -> pins = pins.moved(old, new) })
        assertTrue(pins.all { it.isDirectory })
        assertNotEquals(into.resolve("b"), pins.first())
        assertEquals(into, pins.first().parentFile)
        assertEquals(pins.first(), pins[1].parentFile)
        assertEquals(similar, pins.last())
    }

    @Test fun mergedPinsUseTheExistingFolderOnce() = runBlocking {
        val source = temp.newFolder("album")
        val child = source.resolve("pictures").apply { mkdir() }
        val into = temp.newFolder("destination")
        val album = into.resolve("album").apply { mkdir() }
        val pictures = album.resolve("pictures").apply { mkdir() }
        var pins = listOf(source, child, album)
        Disk.bring(listOf(source), into, temp.newFolder(), false, true, true, {},
            movedFolder = { old, new -> pins = pins.moved(old, new) })
        assertEquals(listOf(album, pictures), pins)
        assertFalse(source.exists())
    }

    @Test fun nextMatchesStayBelowTheSortedPage() {
        val walk = listOf(File("b"), File("a"), File("c"))
        val first = walk.take(2).sorted()
        assertEquals(first, FileActions.appendMatches(first, walk.take(2)))
        assertEquals(first + walk.last(), FileActions.appendMatches(first, walk))
    }

    @Test fun combineNameKindsSizeAndDate() {
        val now = 900000000L
        val week = 7 * 86400000L
        val limit = 100L shl 20
        val fits = filter("a*", setOf(Filter.Photos, Filter.Documents, Filter.Large, Filter.Week), now)
        val row = FileInfo(false, now - week, limit + 1)
        assertTrue(fits(File("a.JPG"), row))
        assertTrue(fits(File("A.pdf"), row))
        assertFalse(fits(File("b.jpg"), row))
        assertFalse(fits(File("a.zip"), row))
        assertFalse(fits(File("a.jpg"), FileInfo(false, now, limit)))
        assertFalse(fits(File("a.jpg"), FileInfo(false, now - week - 1, limit + 1)))
        assertFalse(fits(File("a.jpg"), FileInfo(true, now, limit + 1)))
        assertTrue(filter("", setOf(Filter.Apk), now)(File("b.APK"), row))
        assertFalse(filter("", setOf(Filter.Archives), now)(File("b.apk"), row))
        assertTrue(filter("", setOf(Filter.Archives), now)(File("b.7z"), row))
        assertTrue(filter("", setOf(Filter.Large), now)(File("b.bin"), row))
    }

    @Test fun onlyChoosingKeepsFilesOutsideResults() {
        val picked = setOf("/a", "/b", "/b/c")
        val results = mapOf(File("/b/c") to FileInfo(false, 1, 1))
        assertEquals(setOf("/b/c"), visibleSelection(picked, results, false))
        assertTrue(visibleSelection(picked, emptyMap(), false).isEmpty())
        assertEquals(picked, visibleSelection(picked, results, true))
        assertEquals(picked, visibleSelection(picked, emptyMap(), true))
    }

    @Test fun noFolderActionForSharedCopiesOrOldNotificationsPointingAtThem() {
        val cache = File("/data/app/cache")
        val opened = cache.resolve("opened")
        assertNull(resultFolder(opened, cache))
        assertNull(resultFolder(opened.resolve("123"), cache))
        val saved = File("/storage/emulated/0/opened")
        assertEquals(saved, resultFolder(saved, cache))
    }

    @Test fun notifyOnlyAfterLongWorkInBackground() {
        assertTrue(notifyAfter(10001, foreground = false, cancelled = false))
        assertFalse(notifyAfter(10000, foreground = false, cancelled = false))
        assertFalse(notifyAfter(10001, foreground = true, cancelled = false))
        assertFalse(notifyAfter(10001, foreground = false, cancelled = true))
    }
}
