package icu.samoilov.archiver

import androidx.compose.foundation.lazy.LazyListState
import icu.samoilov.archiver.engine.Archive
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PanelTest {
    @get:Rule val temp = TemporaryFolder()

    private fun open(name: String): ArchiverModel.OpenArchive {
        val source = File("/phone/$name")
        val content = Archive(source, emptyList(), null, "guess", false, Archive.Core.Rust)
        return ArchiverModel.OpenArchive(source, File("/phone"), content, guessed = true)
    }

    @Test fun eitherEditingPaneBlocksComparison() {
        val pair = Panels()
        for (panel in pair.both) panel.archive = open("test.zip")
        for (panel in pair.both) {
            panel.revision = Revision(panel.archive!!.content)
            for (active in pair.both) {
                pair.active = active
                assertFalse(pair.canCompare)
            }
            panel.revision = null
            assertTrue(pair.canCompare)
        }
    }

    @Test fun aClosedOrRestartedSearchCannotOpenALatePicture() {
        val panel = Panel()
        panel.folder = File("/phone")
        panel.search = FileActions.Search("jpg")
        val current = panel.sameList()
        assertTrue(current())
        panel.endSearch()
        assertFalse(current())
        panel.search = FileActions.Search("jpg")
        assertFalse(current())
    }

    @Test fun openingAndLeavingARecentKeepsBothLists() {
        val pair = Panels()
        val (left, right) = pair.both
        val books = File("/phone/books")
        assertSame(right, pair.showOther(books))
        assertTrue(left.start)
        assertEquals(pair.both, pair.visible(true))
        right.selected = setOf("/phone/books/a")
        val recent = left.list("")
        val files = right.list(books.path)
        val zip = open("a.zip")
        left.archive = zip
        assertFalse(left.start)
        assertEquals(listOf(left), pair.visible(false))
        assertEquals(pair.both, pair.visible(true))
        left.leave(zip)
        assertTrue(left.start)
        assertSame(recent, left.list(""))
        assertEquals(books, right.folder)
        assertSame(files, right.list(books.path))
        assertEquals(setOf("/phone/books/a"), right.selected)
    }

    @Test fun backFromRootFocusesVisibleRecentsOnlyInTwoPanes() {
        val pair = Panels()
        val (left, right) = pair.both
        val root = File("/phone")
        right.folder = root
        left.selected = setOf("/phone/book.zip")
        pair.active = right
        assertNull(pair.showOther(root))
        assertEquals(listOf(right), pair.visible(false))
        assertEquals(pair.both, pair.visible(true))
        assertTrue(left.start)
        assertTrue(right.selected.isEmpty())
        pair.backFromRoot(true)
        assertSame(left, pair.active)
        assertEquals(setOf("/phone/book.zip"), left.selected)
        assertEquals(root, right.folder)
        pair.active = right
        pair.backFromRoot(false)
        assertSame(right, pair.active)
        assertTrue(right.start)
        assertEquals(listOf(right), pair.visible(false))
        assertSame(left, pair.showOther(root))
        assertTrue(right.start)
        assertTrue(left.selected.isEmpty())
    }

    @Test fun rightCanGoToRecentsWhenLeftIsBusyBrowsing() {
        val pair = Panels()
        val (left, right) = pair.both
        left.archive = open("a.zip")
        right.folder = File("/phone")
        pair.active = right
        pair.backFromRoot(true)
        assertSame(right, pair.active)
        assertTrue(right.start)
        pair.active = left
        assertNull(pair.showOther(File("/phone")))
        assertEquals(pair.both, pair.visible(true))
        assertNull(right.destination(null))
        assertNull(right.destination(left.drag("a")))
        left.leave(left.archive!!)
        assertSame(right, pair.showOther(File("/phone")))
        assertEquals(listOf(left), pair.visible(true).filter { it.start })
    }

    @Test fun restoreRecentsBesideAFolderWithEitherSideActive() {
        val pair = Panels()
        val (left, right) = pair.both
        val books = File("/phone/books")
        left.lists[""] = LazyListState(8, 19)
        right.folder = books
        right.lists[books.path] = LazyListState(2, 7)
        for ((index, panel) in pair.both.withIndex()) {
            pair.active = panel
            val restored = Panels()
            restored.locations(pair.location(File("/cache")))
            val (recent, files) = restored.both
            assertSame(restored.both[index], restored.active)
            assertTrue(recent.start)
            assertEquals(books, files.folder)
            assertEquals(8, recent.list("").firstVisibleItemIndex)
            assertEquals(19, recent.list("").firstVisibleItemScrollOffset)
            assertEquals(2, files.list(books.path).firstVisibleItemIndex)
            assertEquals(7, files.list(books.path).firstVisibleItemScrollOffset)
            assertEquals(listOf(restored.active), restored.visible(false))
            assertEquals(restored.both, restored.visible(true))
        }
    }

    @Test fun checkboxesBeforeTheFirstPickBelongToOnePanel() {
        val (left, right) = Panels().both
        left.selecting = true
        assertTrue(left.selected.isEmpty())
        assertTrue(left.picking)
        assertFalse(right.picking)
        left.selected = setOf("/a")
        left.selected = emptySet()
        assertTrue(left.picking)
        left.dropSelection()
        assertFalse(left.picking)
        left.selected = setOf("/b")
        assertTrue(left.picking)
        left.dropSelection()
        assertTrue(left.selected.isEmpty())
        assertFalse(left.picking)
    }

    @Test fun aPasswordForAnInnerArchiveDoesNotFollowNavigation() {
        val panel = Panel()
        panel.archive = open("outer.zip")
        var retried = false
        val ask = panel.question(false, "inner.7z") { retried = true }
        assertEquals("inner.7z", ask.archive)
        assertFalse(ask.skip)
        panel.archive = open("other.zip")
        ask.answer("secret")
        assertFalse(retried)
    }

    @Test fun replyAfterSwitchStaysWithItsArchive() {
        val pair = Panels()
        val left = pair.active
        left.archive = open("a.zip")
        left.selected = setOf("one")
        val question = left.question(true) { left.reveal("books/two") }
        assertEquals("a.zip", question.archive)
        assertFalse(question.skip)
        pair.active = pair.other
        pair.active.archive = open("b.zip")
        pair.active.selected = setOf("three")
        question.answer("secret")
        assertNull(left.archive!!.content.password)
        assertEquals("books", left.archive!!.path)
        assertEquals(setOf("books/two"), left.selected)
        assertEquals("guess", pair.active.archive!!.content.password)
        assertEquals("", pair.active.archive!!.path)
        assertEquals(setOf("three"), pair.active.selected)
    }

    @Test fun climbOnlyWithinMountedStorage() {
        val phone = temp.newFolder("phone")
        val books = phone.resolve("books").apply { mkdir() }
        val card = temp.newFolder("card")
        assertEquals(books, nearest(books.resolve("gone/sub"), listOf(phone, card)))
        assertEquals(card, nearest(card.resolve("gone/sub"), listOf(phone, card)))
        assertEquals(phone, nearest(card.resolve("sub"), listOf(phone)))
    }

    @Test fun dragUsesTheSelectionBeforeTheLongPress() {
        val panel = Panel()
        panel.selected = setOf("/a/x", "/a/y")
        val drag = panel.drag("/a/y")
        assertEquals(listOf("/a/z"), panel.drag("/a/z").paths)
        panel.selected = emptySet()
        assertEquals(listOf(File("/a/x"), File("/a/y")), drag.files)
    }

    @Test fun noDropOrPasteIntoReservedFolders() {
        val pair = Panels()
        val file = File("/a/file")
        pair.active.folder = file.parentFile
        val into = File("/b/.LaRchik-trash/1-0/item/folder")
        pair.other.folder = into
        assertNull(pair.other.destination(pair.active.drag(file.path)))
        assertNull(pair.other.destination(null))
        assertFalse(FileActions.Carried(listOf(file), copy = true).canPut(into))
        assertFalse(ArchiverModel.NewArchive(listOf(file), File("/b"), " .Larchik-temp").ready)
    }

    @Test fun folderRowTakesPriorityOverTheOpenFolder() {
        val pair = Panels()
        pair.active.folder = File("/a")
        pair.other.folder = File("/b")
        val drag = pair.active.drag("/a/x")
        assertNull(pair.active.destination(drag))
        assertEquals(File("/b"), pair.other.destination(drag))
        assertEquals(File("/b"), pair.other.destination(drag, File("/b/file")))
        assertNull(pair.active.destination(drag, File("/a/other")))
        assertEquals(File("/a/y"), pair.active.destination(drag, File("/a/y"), true))
        assertNull(pair.active.destination(drag, File("/a/x"), true))
        pair.other.folder = File("/a/x/b")
        assertNull(pair.other.destination(drag))
        pair.other.folder = File("/a")
        assertNull(pair.other.destination(drag))
        pair.other.archive = open("book.zip")
        assertNull(pair.other.destination(drag, File("/b"), true))
        assertNull(pair.other.destination(null))
        assertEquals(File("/a"), pair.active.destination(null))
    }

    @Test fun takeFoldersAndFilesWithoutTheirParents() {
        val left = temp.newFolder("book", "images")
        val right = temp.newFolder("other", "images")
        val file = temp.newFile("part_1.txt")
        left.resolve("x.jpg").writeText("a")
        val roots = extractedRoots(temp.root, listOf("book/images", "other/images", "part:1.txt"))
        assertEquals(setOf(left, right, file), roots.toSet())
        assertEquals("a", left.resolve("x.jpg").readText())
    }

    @Test fun acceptOnlyForeignContent() {
        assertFalse(Storage.foreign("file", "host", "mine.files"))
        assertFalse(Storage.foreign("https", "host", "mine.files"))
        assertFalse(Storage.foreign("content", "10@mine.files", "mine.files"))
        assertFalse(Storage.foreign("content", "mine.files", "mine.files"))
        assertTrue(Storage.foreign("content", "media", "mine.files"))
    }

    @Test fun providerNamesStayInsideTheFolder() = runBlocking<Unit> {
        val folder = temp.root.resolve("drop")
        val names = listOf("../../one.txt", "..\\one.txt", "..", ".larchik-trash", "a\u0000b?", "文".repeat(200)).map(Storage::incomingName)
        val files = Storage.copyFiles(folder, Storage.delivery(names, true), dropped = true) { "$it".byteInputStream() }
        assertTrue(files.all { it.parentFile == folder && Disk.allowed(it.name) && !it.name.startsWith(".") })
        assertEquals(listOf("one.txt", "one (2).txt", "file", "larchik-trash", "a_b_"), files.take(5).map { it.name })
        assertEquals(names.indices.map { it.toString() }, files.map { it.readText() })
    }

    @Test fun refuseBeforeOpeningAndRemoveShortOrOversizedStreams() {
        val folder = temp.root.resolve("drop")
        val plan = Storage.delivery(listOf("a"), true)
        fun copy(size: Long?, open: () -> String) {
            assertThrows(java.io.IOException::class.java) {
                runBlocking { Storage.copyFiles(folder, plan, listOf(size), 8, true) { open().byteInputStream() } }
            }
            assertFalse(folder.exists())
        }
        copy(9) { error("should not open") }
        copy(null) { "123456789" }
        copy(8) { "short" }
    }

    @Test fun restoreTwoPlacesWithoutCredentialsOrLongStrings() {
        val pair = Panels()
        val left = pair.active
        val right = pair.other
        left.folder = File("/phone/a")
        left.search = FileActions.Search("book")
        left.archive = open("a.zip").copy(path = "first", finding = "*.pdf")
        right.folder = File("/phone/b")
        right.search = FileActions.Search("x".repeat(4100))
        right.archive = open("b.7z").copy(path = "second")
        pair.active = right
        val saved = pair.location(File("/cache"), File("/phone/out"))
        assertTrue(saved.values.all { it.length <= 4096 })
        assertFalse("guess" in saved.values)
        val restored = Panels()
        val places = restored.locations(saved)
        val one = places.getValue(restored.other)
        val two = places.getValue(restored.active)
        assertEquals("/phone/a", one["folder"])
        assertEquals("book", one["search"])
        assertEquals("/phone/a.zip", one["source"])
        assertEquals("first", one["path"])
        assertEquals("*.pdf", one["find"])
        assertNull(one["picker"])
        assertNull(two["search"])
        assertEquals("/phone/b.7z", two["source"])
        assertEquals("second", two["path"])
        assertEquals("/phone/out", two["picker"])
    }

    @Test fun losingTheTwinDuringMergeKeepsTheOriginal() = runBlocking<Unit> {
        val from = temp.newFolder("from", "books")
        val into = temp.newFolder("to")
        val original = from.resolve("same").apply { writeText("abc") }
        val twin = into.resolve("books").apply { mkdir() }.resolve("same").apply { writeText("abc") }
        from.resolve("another").writeText("xyz")
        val done = Disk.move(listOf(from), into, into.resolve(".part"), merge = true, atOnce = false) { twin.delete() }
        assertEquals("abc", original.readText())
        assertEquals("xyz", into.resolve("books/another").readText())
        assertTrue("same" in done.left)
    }

    @Test fun archiveTransferOnlyGoesOutToDisk() {
        val pair = Panels()
        pair.active.archive = open("a.zip")
        pair.other.folder = File("/phone/dest")
        val drag = pair.active.drag("folder/book")
        assertTrue(drag.files.isEmpty())
        assertEquals(listOf("folder/book"), drag.paths)
        assertEquals(pair.other.folder, pair.other.destination(drag))
        assertNull(pair.active.destination(drag))
        pair.other.archive = open("a.zip")
        assertNull(pair.other.destination(drag))
    }

    @Test fun exportOnlyCompleteSetsOfOrdinaryFiles() {
        val panel = Panel()
        val file = temp.newFile("a")
        val folder = temp.newFolder("b")
        assertEquals(listOf(file), panel.drag(file.path).exportable())
        assertTrue(Transfer(panel, listOf(file.path, folder.path)).exportable().isEmpty())
        assertTrue(Transfer(panel, List(101) { file.path }).exportable().isEmpty())
        panel.archive = open("a.zip")
        assertTrue(panel.drag(file.path).exportable().isEmpty())
    }

    @Test fun twoScrollPositionsInTheSameFolder() {
        val pair = Panels()
        val folder = temp.root
        pair.both.forEachIndexed { i, panel ->
            panel.folder = folder
            panel.lists[folder.path] = LazyListState(7 + i, 15 + i)
        }
        val saved = pair.locations(pair.location(File("/cache")))
        assertEquals("7,15", saved.getValue(pair.active)["scroll"])
        assertEquals("8,16", saved.getValue(pair.other)["scroll"])
    }
}
