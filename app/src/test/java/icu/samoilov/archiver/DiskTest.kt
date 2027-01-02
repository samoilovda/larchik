package icu.samoilov.archiver

import icu.samoilov.archiver.engine.sweep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

class DiskTest {
    @get:Rule val temporary = TemporaryFolder()
    private val from by lazy { temporary.newFolder("from") }
    private val to by lazy { temporary.newFolder("to") }
    private val part by lazy { to.resolve(".larchik-1.part") }
    private val old = 1_500_000_000_000L

    private fun tree(root: File): Map<String, String> = root.walk().filter { it != root && !it.startsWith(part) }.associate { it.toRelativeString(root) to if (it.isDirectory) "folder" else it.readText() }
    private fun album() = from.resolve("Фото").apply {
        resolve("море/пусто").mkdirs()
        resolve("море/1.txt").apply { writeText("один"); setLastModified(old) }
        resolve("2.txt").writeText("два")
        resolve("море").setLastModified(old)
    }

    @Test fun aNameTakenWhileCopyingStopsTheMove() {
        val dir = from.resolve("D").apply { mkdir() }
        for (name in listOf("a", "b")) dir.resolve(name).writeText(name)
        val before = tree(from)
        val collision = part.resolve("0/D/b")
        assertThrows(IOException::class.java) {
            runBlocking { Disk.move(listOf(dir), to, part, atOnce = false) { if (it == 1L) collision.writeText("other") } }
        }
        assertEquals("other", collision.readText())
        assertEquals(before, tree(from))
        assertFalse(to.resolve("D").exists())
    }

    @Test fun allCopiesMustStillBeThereAtTheEnd() {
        val dir = from.resolve("D").apply { mkdir() }
        for (name in listOf("a", "b")) dir.resolve(name).writeText(name)
        val before = tree(from)
        assertThrows(IOException::class.java) {
            runBlocking { Disk.move(listOf(dir), to, part, atOnce = false) { if (it == 2L) part.resolve("0/D/a").delete() } }
        }
        assertEquals(before, tree(from))
    }

    @Test fun replacingAnEmptyFolderDoesNotDeleteTheReplacement() = runBlocking<Unit> {
        for (merge in listOf(true, false)) {
            val dir = from.resolve("D$merge")
            val empty = dir.resolve("empty").apply { mkdirs() }
            dir.resolve("file").writeText("data")
            if (merge) to.resolve(dir.name).resolve("empty").mkdirs()
            val done = Disk.move(listOf(dir), to, part, merge = merge, atOnce = false) {
                assertTrue(empty.renameTo(from.resolve("away" + dir.name)))
                empty.writeText("stay")
            }
            assertTrue(done.left.isNotEmpty())
            assertEquals("stay", empty.readText())
            Disk.erase(part)
        }
    }

    @Test fun restoreNeverMovesIntoTheEntryBeingCleaned() {
        for (note in listOf(".larchik-trash/1-0/saved", ".LARCHIK-TRASH/1-0/saved", ".larchik-1.part/saved")) {
            val original = from.resolve("saved").apply { writeText("keep") }
            val thrown = Trash.put(original, from, 1)
            thrown.entry.resolve("from").writeText(note)
            val back = Trash.restore(Trash.list(from).single())
            assertEquals(original, back)
            assertEquals("keep", back.readText())
        }
    }

    @Test fun restoreRechecksTheParentAfterListing() {
        val file = from.resolve("dir/saved").apply { parentFile!!.mkdir(); writeText("keep") }
        Trash.put(file, from)
        val thrown = Trash.list(from).single()
        assertTrue(file.parentFile!!.delete())
        Files.createSymbolicLink(file.parentFile!!.toPath(), thrown.entry.toPath())
        assertThrows(IOException::class.java) { Trash.restore(thrown) }
        assertEquals("keep", thrown.item.readText())
    }

    @Test fun movesAndCopies() = runBlocking<Unit> {
        for (atOnce in listOf(true, false)) {
            val album = album()
            val before = tree(from)
            val done = Disk.move(listOf(album), to, part, atOnce = atOnce)
            assertEquals(before, tree(to)); assertEquals(emptyMap<String, String>(), tree(from)); assertEquals(emptyList<String>(), done.left)
            assertEquals(listOf(to.resolve("Фото")), done.files)
            assertEquals(old, to.resolve("Фото/море").lastModified()); assertEquals(old, to.resolve("Фото/море/1.txt").lastModified())
            Disk.erase(to.resolve("Фото")); Disk.erase(part)
        }
        val album = album()
        var bytes = 0L
        Disk.copy(listOf(album), to, part) { bytes = it }
        assertEquals(tree(from), tree(to)); assertEquals(Disk.size(listOf(album)), bytes)
    }

    @Test fun neverWritesOver() = runBlocking<Unit> {
        for (atOnce in listOf(true, false)) {
            val file = from.resolve("a.txt").apply { writeText("новый") }
            to.resolve("a.txt").writeText("старый")
            Disk.move(listOf(file), to, part, atOnce = atOnce)
            assertEquals(mapOf("a.txt" to "старый", "a (2).txt" to "новый"), tree(to))
            to.resolve("a (2).txt").delete(); Disk.erase(part)
        }
        // A copy next to the original.
        Disk.copy(listOf(to.resolve("a.txt")), to, part)
        assertEquals(mapOf("a.txt" to "старый", "a (2).txt" to "старый"), tree(to))
        // Moved to where it is.
        Disk.move(listOf(to.resolve("a.txt")), to, part)
        assertEquals(2, tree(to).size)
    }

    @Test fun foldersBecomeOne() = runBlocking<Unit> {
        for (keep in listOf(true, false)) for (atOnce in listOf(true, false)) {
            val album = album().apply { resolve("море/разное.txt").writeText("новое"); resolve("море/file").mkdirs() }
            val there = to.resolve("Фото").apply { resolve("море").mkdirs(); resolve("море/1.txt").writeText("один"); resolve("море/разное.txt").writeText("старое"); resolve("море/file").writeText("не папка"); resolve("3.txt").writeText("три") }
            val before = tree(from)
            assertEquals(listOf("Фото"), Disk.namesakes(listOf(album), to))
            val done = if (keep) Disk.copy(listOf(album), to, part, merge = true) else Disk.move(listOf(album), to, part, merge = true, atOnce = atOnce)
            assertEquals(emptyList<String>(), done.left); assertEquals(listOf(there), done.files)
            assertEquals(mapOf(
                "Фото" to "folder", "Фото/2.txt" to "два", "Фото/3.txt" to "три", "Фото/море" to "folder", "Фото/море/1.txt" to "один", "Фото/море/пусто" to "folder",
                "Фото/море/разное.txt" to "старое", "Фото/море/разное (2).txt" to "новое", "Фото/море/file" to "не папка", "Фото/море/file (2)" to "folder",
            ), tree(to))
            assertEquals(if (keep) before else emptyMap(), tree(from))
            Disk.erase(album); Disk.erase(there); Disk.erase(part)
        }
    }

    @Test fun aTwinThatChangedMeanwhileStays() = runBlocking<Unit> {
        for (root in listOf(from, to)) root.resolve("a").apply { mkdir(); resolve("1.txt").writeText("один") }
        from.resolve("a/2.txt").writeText("два")
        // It was the same when the work began, and is not by the time the originals go.
        val done = Disk.move(listOf(from.resolve("a")), to, part, merge = true, atOnce = false) { from.resolve("a/1.txt").writeText("один, исправлено") }
        assertEquals("один, исправлено", from.resolve("a/1.txt").readText()); assertEquals("один", to.resolve("a/1.txt").readText()); assertEquals("два", to.resolve("a/2.txt").readText())
        assertEquals(listOf("1.txt", "a"), done.left)
    }

    @Test fun foldersStayTwoUnlessAsked() = runBlocking<Unit> {
        to.resolve("Фото").mkdir(); to.resolve("Фото/3.txt").writeText("три")
        Disk.move(listOf(album()), to, part)
        assertEquals(setOf("Фото", "Фото (2)"), to.list()!!.toSet()); assertEquals(listOf("3.txt"), to.resolve("Фото").list()!!.toList())
        // Its own folder is no namesake.
        assertEquals(emptyList<String>(), Disk.namesakes(listOf(to.resolve("Фото")), to))
        Disk.copy(listOf(to.resolve("Фото")), to, part, merge = true)
        assertEquals("три", to.resolve("Фото (3)/3.txt").readText()); assertEquals("три", to.resolve("Фото/3.txt").readText())
    }

    @Test fun aCancelledMergeLosesNothing() {
        val names = (1..4).map { "$it.bin" }
        from.resolve("a").mkdir(); to.resolve("a").mkdir()
        names.forEach { from.resolve("a/$it").writeBytes(ByteArray(2_000_000) { 1 }) }
        assertThrows(CancellationException::class.java) { runBlocking { val context = currentCoroutineContext(); Disk.move(listOf(from.resolve("a")), to, part, merge = true, atOnce = false) { if (it > 5_000_000) context.cancel() } } }
        Disk.erase(part)
        for (name in names) assertTrue(name, listOf(from, to).count { it.resolve("a/$name").length() == 2_000_000L } == 1)
    }

    @Test fun notIntoItself() = runBlocking<Unit> {
        val album = album()
        val before = tree(from)
        for (into in listOf(album, album.resolve("море/пусто"))) for (atOnce in listOf(true, false)) {
            assertThrows(IllegalArgumentException::class.java) { runBlocking { Disk.move(listOf(album), into, into.resolve("part"), atOnce = atOnce) } }
            assertThrows(IllegalArgumentException::class.java) { runBlocking { Disk.copy(listOf(album), into, into.resolve("part")) } }
        }
        assertEquals(before, tree(from))
    }

    @Test fun aCancelLosesNothing() {
        val files = (1..3).map { from.resolve("$it.bin").apply { writeBytes(ByteArray(3_000_000) { i -> (i * it).toByte() }) } }
        assertThrows(CancellationException::class.java) {
            runBlocking {
                val context = currentCoroutineContext()
                // In the middle of the second one.
                Disk.move(files, to, part, atOnce = false) { if (it > 4_000_000) context.cancel() }
            }
        }
        Disk.erase(part)
        assertEquals(listOf("1.bin"), to.list()!!.toList()); assertEquals(listOf("2.bin", "3.bin"), from.list()!!.sorted())
        assertArrayEquals(ByteArray(3_000_000) { it.toByte() }, to.resolve("1.bin").readBytes())
        assertEquals(3_000_000, from.resolve("2.bin").length())
    }

    @Test fun whatChangedOnTheWayStays() = runBlocking<Unit> {
        val album = album()
        val done = Disk.move(listOf(album), to, part, atOnce = false) {
            album.resolve("2.txt").writeText("два и ещё"); album.resolve("море/новый.txt").writeText("только что")
        }
        assertEquals(listOf("Фото"), done.left)
        assertEquals(mapOf("Фото" to "folder", "Фото/2.txt" to "два и ещё", "Фото/море" to "folder", "Фото/море/новый.txt" to "только что"), tree(from))
        assertEquals("один", to.resolve("Фото/море/1.txt").readText())
    }

    @Test fun aFolderThatCannotBeReadIsNotEmpty() {
        val album = album()
        val closed = album.resolve("море")
        assumeTrue(closed.setReadable(false) && closed.listFiles() == null)
        try {
            for (keep in listOf(true, false)) assertThrows(IOException::class.java) { runBlocking { if (keep) Disk.copy(listOf(album), to, part) else Disk.move(listOf(album), to, part, atOnce = false) } }
        } finally { closed.setReadable(true) }
        assertEquals("один", album.resolve("море/1.txt").readText()); assertEquals(emptyMap<String, String>(), tree(to))
    }

    @Test fun aFolderAndAFileInIt() = runBlocking<Unit> {
        val album = album()
        for (atOnce in listOf(true, false)) Disk.move(listOf(album.resolve("2.txt"), album), to, part, atOnce = atOnce).also { assertEquals(1, it.files.size) ; assertTrue(it.files[0].renameTo(album)) }
        assertEquals(5, tree(from).size)
    }

    @Test fun privateDestinationsIncludeTheirChildrenAndAliases() {
        val cache = temporary.newFolder("cache")
        val files = temporary.newFolder("files")
        val privateFolders = listOf(cache, files)
        val opened = cache.resolve("opened").apply { mkdir() }
        val alias = Files.createSymbolicLink(to.resolve("link").toPath(), opened.toPath()).toFile()
        for (dir in listOf(cache, files, opened, alias, files.resolve("new"), to.resolve("../cache/opened"))) {
            assertThrows(Disk.Reserved::class.java) { Disk.checkDestination(dir, privateFolders) }
        }
        Disk.checkDestination(to.resolve("cache"), privateFolders)
        Disk.checkDestination(temporary.newFolder("files2"), privateFolders)
    }

    @Test fun mergingCannotMoveAnOriginalIntoTheCache() {
        val cache = to.resolve("cache").apply { mkdir() }
        val source = from.resolve("cache").apply { mkdir() }
        val note = source.resolve("note").apply { writeText("keep") }
        for (keep in listOf(true, false)) for (into in listOf(cache, to)) {
            val item = if (into == cache) note else source
            assertThrows(Disk.Reserved::class.java) {
                runBlocking { Disk.bring(listOf(item), into, part, keep, !keep, true, {}, listOf(cache)) }
            }
            assertEquals("keep", note.readText())
            assertTrue(cache.list()!!.isEmpty())
        }
        runBlocking { Disk.bring(listOf(note), cache, part, true, false, false, {}) }
        assertEquals("keep", cache.resolve("note").readText())
    }

    @Test fun reservedDestinationsStayEmpty() {
        val file = from.resolve("note").apply { writeText("keep") }
        for (name in listOf(Trash.FOLDER, ".LARCHIK-TRASH", ".Larchik-123.part")) {
            val into = to.resolve("$name/1-0/item/sub").apply { mkdirs() }
            val inside = into.resolve("other").apply { writeText("stay") }
            assertThrows(IllegalArgumentException::class.java) { runBlocking { Disk.copy(listOf(file), into, part) } }
            assertThrows(IllegalArgumentException::class.java) { runBlocking { Disk.move(listOf(file), into, part) } }
            assertThrows(IllegalArgumentException::class.java) { Disk.rename(inside, "new") }
            assertEquals("keep", file.readText())
            assertEquals(listOf("other"), into.list()!!.toList())
        }
    }

    @Test fun aLinkDoesNotMakeTheTrashAnOrdinaryDestination() {
        val dir = to.resolve("${Trash.FOLDER}/1-0/item").apply { mkdirs() }
        val alias = Files.createSymbolicLink(to.resolve("link").toPath(), dir.toPath()).toFile()
        val file = from.resolve("note").apply { writeText("keep") }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { Disk.move(listOf(file), alias, part) } }
        assertEquals("keep", file.readText())
        assertTrue(dir.list()!!.isEmpty())
    }

    @Test fun reservedNamesCannotBeCreatedByRenameOrMerge() {
        val dir = from.resolve("trash").apply { mkdir() }
        for (name in listOf(Trash.FOLDER, ".LARCHIK-123.part")) {
            assertFalse(Disk.allowed(name))
            assertThrows(IllegalArgumentException::class.java) { Disk.rename(dir, name) }
            val file = dir.resolve("$name/note").apply { parentFile!!.mkdir(); writeText("keep") }
            to.resolve("trash/$name").mkdirs()
            assertThrows(IllegalArgumentException::class.java) { runBlocking { Disk.move(listOf(dir), to, part, merge = true) } }
            assertEquals("keep", file.readText())
        }
    }

    @Test fun renames() {
        val file = from.resolve("note.txt").apply { writeText("1") }
        assertTrue(Disk.rename(file, "Note.txt")); assertEquals(listOf("Note.txt"), from.list()!!.toList())
        from.resolve("b.txt").writeText("2")
        assertFalse(Disk.rename(from.resolve("Note.txt"), "b.txt")); assertEquals("2", from.resolve("b.txt").readText())
        for (bad in listOf("", " ", ".", "..", "a/b", "a:b", "a?", "a\nb", "a.", " a", "a ", "я".repeat(128))) {
            assertFalse(bad, Disk.allowed(bad)); assertThrows(IllegalArgumentException::class.java) { Disk.rename(from.resolve("b.txt"), bad) }
        }
        for (good in listOf("a", ".hidden", "Счёт №5 (2).pdf", "я".repeat(127))) assertTrue(good, Disk.allowed(good))
    }

    @Test fun linksAreNotFollowed() {
        val album = album()
        val other = temporary.newFolder("other").apply { resolve("чужое.txt").writeText("не трогать") }
        Files.createSymbolicLink(album.resolve("link").toPath(), other.toPath())
        assertThrows(IOException::class.java) { runBlocking { Disk.move(listOf(album), to, part, atOnce = false) } }
        assertTrue(Disk.erase(album)); assertFalse(album.exists()); assertEquals("не трогать", other.resolve("чужое.txt").readText())
    }

    // --- the trash

    private val day = 24 * 60 * 60 * 1000L

    @Test fun throwsAwayAndPutsBack() {
        val album = album()
        val before = tree(from)
        Trash.put(album, from, now = 1000); from.resolve("a.txt").writeText("1"); Trash.put(from.resolve("a.txt"), from, now = 1000)
        assertEquals(listOf(Trash.FOLDER), from.list()!!.toList()); assertTrue(from.resolve("${Trash.FOLDER}/.nomedia").exists())
        assertEquals(setOf("Фото", "a.txt"), Trash.list(from).map { it.from }.toSet())
        // Its name is taken meanwhile.
        from.resolve("a.txt").writeText("2")
        for (thrown in Trash.list(from)) Trash.restore(thrown)
        assertEquals("1", from.resolve("a (2).txt").readText()); assertEquals("2", from.resolve("a.txt").readText())
        assertEquals(before, tree(from).filterKeys { it.startsWith("Фото") }); assertEquals(emptyList<Any>(), Trash.list(from))
    }

    @Test fun aNoteWithADotOrASpaceAtTheEndStillLeadsHome() {
        for (name in listOf("dir. ", "dir.")) {
            val file = from.resolve("$name/a").apply { parentFile!!.mkdir(); writeText("a") }
            Trash.put(file, from)
            assertEquals(file, Trash.restore(Trash.list(from).single()))
        }
    }

    @Test fun putsBackIntoAFolderThatIsGone() {
        val album = album()
        Trash.put(album.resolve("море/1.txt"), from)
        Disk.erase(album)
        assertEquals("один", Trash.restore(Trash.list(from).single()).readText()); assertTrue(from.resolve("Фото/море/1.txt").exists())
    }

    @Test fun automaticCleanupNeedsAnIntactEntry() {
        val trash = from.resolve(Trash.FOLDER)
        fun entry(id: String, note: String?): File {
            val dir = trash.resolve(id)
            dir.resolve("item").mkdirs()
            dir.resolve("item/doc").writeText("keep")
            if (note != null) dir.resolve("from").writeText(note)
            return dir
        }
        entry("2025", null)
        entry("1-0", null)
        entry("2-0", "")
        entry("3-0", "../doc")
        entry("4-0", "dir/other")
        entry("5-0", ".LARCHIK-trash/doc")
        entry("6-0", "dir\bad/doc")
        entry("7-x", "doc")
        entry("8-0", "doc").resolve("extra").writeText("mine")
        val note = from.resolve("note").apply { writeText("doc") }
        Files.createSymbolicLink(entry("9-0", null).resolve("from").toPath(), note.toPath())
        entry("10-0", null).resolve("from").writeBytes(byteArrayOf(-1, 47) + "doc".toByteArray())
        entry("11-0", "folder//doc")
        val before = tree(trash)
        Trash.clean(from, 100 * day)
        assertEquals(before, tree(trash))
    }

    @Test fun waitsAMonth() {
        val now = 100 * day
        for ((name, time) in listOf("old" to now - 31 * day, "young" to now - 29 * day, "future" to now + 400 * day)) { from.resolve(name).writeText(name); Trash.put(from.resolve(name), from, time) }
        Trash.clean(from, now)
        assertEquals(listOf("future", "young"), Trash.list(from).map { it.from }); assertEquals(listOf(30, 1), Trash.list(from).map { it.daysLeft(now) })
    }

    @Test fun aSpoiltNoteLeadsNowhere() {
        for (note in listOf("../../evil", "/etc/evil", "", "a//b")) {
            from.resolve("a.txt").writeText("1"); val thrown = Trash.put(from.resolve("a.txt"), from)
            thrown.item.parentFile!!.parentFile!!.resolve("from").writeText(note)
            assertEquals("a.txt", Trash.list(from).single().from); assertEquals(from.resolve("a.txt"), Trash.restore(Trash.list(from).single()))
        }
        assertThrows(IllegalArgumentException::class.java) { Trash.put(from, from) }
        assertThrows(IllegalArgumentException::class.java) { Trash.put(from.resolve(Trash.FOLDER), from) }
    }

    @Test fun unfinishedWorkIsHiddenAndKnown() {
        val name = temporaryName()
        assertTrue(name, Regex("""\.larchik-[0-9a-f-]{36}\.part""").matches(name))
        assertTrue(Disk.reserved(name))
    }

    // --- the way back

    private suspend fun put(files: List<File>, merge: Boolean = false, atOnce: Boolean = true): Pair<List<Disk.Moved>, Boolean> {
        val moves = mutableListOf<Disk.Moved>()
        var whole = true
        Disk.bring(files, to, part, false, atOnce, merge, {}) { if (it == null) whole = false else moves += it }
        part.sweep()
        return moves to whole
    }
    private suspend fun back(moves: List<Disk.Moved>, atOnce: Boolean = true) =
        Disk.back(moves, atOnce = atOnce, part = { folder, use -> val place = folder.resolve(".part"); try { use(place) } finally { place.sweep() } })
    private fun why(moves: List<Disk.Moved>) = assertThrows(Disk.NoWayBack::class.java) { runBlocking { back(moves) } }.why

    @Test fun `what was moved goes back under its old name`() = runBlocking {
        for (atOnce in listOf(true, false)) {
            from.resolve("x.txt").writeText("new"); from.resolve("d").mkdir(); from.resolve("d/in.txt").writeText("in"); to.resolve("x.txt").writeText("old")
            val (moves, whole) = put(listOf(from.resolve("x.txt"), from.resolve("d")), atOnce = atOnce)
            assertTrue(whole); assertEquals(2, moves.size); assertTrue(from.list()!!.isEmpty())
            back(moves, atOnce)
            assertEquals("new", from.resolve("x.txt").readText()); assertEquals("in", from.resolve("d/in.txt").readText())
            assertEquals(listOf("x.txt"), to.list()!!.toList()); assertEquals("old", to.resolve("x.txt").readText())
        }
    }

    @Test fun `all go back or none`() = runBlocking {
        listOf("x", "y").forEach { from.resolve(it).writeText(it) }
        val (moves, _) = put(listOf(from.resolve("x"), from.resolve("y")))
        from.resolve("y").writeText("another")
        assertEquals(Disk.NoWayBack.Why.Taken, why(moves))
        assertEquals("another", from.resolve("y").readText()); assertEquals(setOf("x", "y"), to.list()!!.toSet())
        from.resolve("y").delete(); to.resolve("x").writeText("changed since")
        assertEquals(Disk.NoWayBack.Why.Changed, why(moves))
        assertEquals("changed since", to.resolve("x").readText()); assertTrue(from.list()!!.isEmpty())
    }

    @Test fun `no way back into a folder that is gone`() = runBlocking {
        val home = from.resolve("home").apply { mkdir() }
        home.resolve("x").writeText("x")
        val (moves, _) = put(listOf(home.resolve("x")))
        home.delete()
        assertEquals(Disk.NoWayBack.Why.NoFolder, why(moves)); assertEquals("x", to.resolve("x").readText())
    }

    @Test fun `folders made one are not taken apart`() = runBlocking {
        from.resolve("m").mkdir(); from.resolve("m/1").writeText("1"); to.resolve("m").mkdir(); to.resolve("m/2").writeText("2")
        assertFalse(put(listOf(from.resolve("m")), merge = true).second)
    }

    @Test fun `a name goes back, also in other letters`() = runBlocking {
        val file = from.resolve("note.txt").apply { writeText("1") }
        for (name in listOf("other.txt", "Note.txt")) {
            assertTrue(Disk.rename(file, name))
            back(listOf(Disk.Moved(file, from.resolve(name))))
            assertEquals(listOf("note.txt"), from.list()!!.toList())
        }
    }
}
