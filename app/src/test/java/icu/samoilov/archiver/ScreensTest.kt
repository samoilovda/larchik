package icu.samoilov.archiver

import android.view.KeyEvent.*
import icu.samoilov.archiver.engine.Archive
import icu.samoilov.archiver.engine.Entry
import icu.samoilov.archiver.ui.Command.*
import icu.samoilov.archiver.ui.Screen
import icu.samoilov.archiver.ui.command
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ScreensTest {
    @get:Rule val temp = TemporaryFolder()
    private val files = listOf("dir/a", "dir/b", "other").map { Entry(it, false, 1, null, false) }
    private val archive = Archive(File("a.zip"), files, null, null, false, Archive.Core.Rust)

    @Test fun editSelectionIncludingImplicitFolders() = runBlocking<Unit> {
        val base = Revision(archive)
        val removed = base.edit(setOf("dir", "other"), false)
        assertEquals(3, removed.counts[Revision.State.Removed])
        assertEquals(Revision.State.Removed, removed.states()["dir"])
        assertEquals(removed.changes, removed.edit(setOf("other"), false).changes)
        val restored = removed.edit(setOf("dir"), true)
        assertEquals(2, restored.counts[Revision.State.Same])
        assertEquals("other", restored.rows.single { it.state == Revision.State.Removed }.entry.path)
        val next = restored.add("dir", listOf(temp.newFile("A"), temp.newFile("extra")))
        assertEquals(1, next.counts[Revision.State.Replaced])
        assertEquals(1, next.counts[Revision.State.New])
        assertEquals(restored.rows, next.edit(setOf("dir/A", "dir/extra"), true).rows)
        assertEquals(base.rows, restored.edit(setOf("other"), true).rows)
    }

    @Test fun copyOnlyIntoAnEditingPanel() {
        val (left, right) = Panels().both
        val transfer = Transfer(left, setOf("/folder/doc"))
        right.archive = ArchiverModel.OpenArchive(archive.file, temp.root, archive)
        assertFalse(right.accepts(transfer))
        right.revision = Revision(archive)
        assertTrue(right.accepts(transfer))
        assertNull(right.destination(transfer))
        assertFalse(right.accepts(right.drag("dir/a")))
        assertFalse(right.accepts(null))
        assertNull(left.destination(right.drag("dir/a")))
        right.forget()
        assertFalse(right.accepts(transfer))
    }

    @Test fun keysInAndOutOfSearch() {
        assertEquals(Find, command(KEYCODE_F, Screen.Text, ctrl = true))
        assertEquals(NextMatch, command(KEYCODE_ENTER, Screen.Text, field = true))
        assertEquals(PreviousMatch, command(KEYCODE_NUMPAD_ENTER, Screen.Text, field = true, shift = true))
        assertNull(command(KEYCODE_ENTER, Screen.Text))
        assertEquals(Escape, command(KEYCODE_ESCAPE, Screen.Text, field = true))
        for (screen in listOf(Screen.Files, Screen.Archive)) {
            assertEquals(ComparePanels, command(KEYCODE_D, screen, ctrl = true, both = true))
            assertNull(command(KEYCODE_D, screen, ctrl = true))
        }
        assertNull(command(KEYCODE_D, Screen.Text, ctrl = true, both = true))
        assertEquals(Paste, command(KEYCODE_V, Screen.Archive, ctrl = true, revising = true))
    }

    @Test fun searchOffsetsAcrossCrLfAndLongLines() = runBlocking<Unit> {
        val whole = "one\r\n\n" + "x".repeat(1999) + "abc\rZ\n"
        val text = Preview.text(whole.toByteArray(), emptyList())
        val hit = Table.find(whole, "ABC").single()
        assertEquals(2, text.rowAt(hit.first))
        assertEquals(3, text.rowAt(hit.last))
        for ((i, row) in text.rows.withIndex()) {
            assertEquals(i, text.rowAt(text.offsets[i]))
            assertEquals(row, whole.substring(text.offsets[i], text.offsets[i] + row.length))
        }
    }

    @Test fun largeTableAndSampledWidths() = runBlocking<Unit> {
        val plain = (0 until 30).joinToString("\t")
        val text = buildString {
            appendLine("x".repeat(500) + plain)
            repeat(9998) { appendLine(plain) }
            appendLine(plain + "\t" + "y".repeat(500))
        }
        val (rows, widths) = Table(text).cells()
        assertEquals(10_000, rows.size)
        assertEquals("29", rows.last()[29])
        assertEquals(24, widths.first())
        assertEquals(5, widths.last())
        assertTrue(" -42,2 ".numeric())
        assertTrue("9.81".numeric())
        assertFalse("A1".numeric())
    }

    @Test fun checksumErrorsBeforeGoodFilesInOriginalOrder() = runBlocking<Unit> {
        val states = listOf(Sums.State.Ok, Sums.State.Missing, Sums.State.Ok, Sums.State.Refused, Sums.State.Differs, Sums.State.Unreadable)
        val lines = states.mapIndexed { i, state -> Sums.Line("file", state, i) }
        assertEquals(listOf(1, 3, 4, 5, 0, 2), lines.problemsFirst().map { it.number })
    }

    @Test fun checkOnlyFilesListedBesideTheSumInTheArchive() = runBlocking<Unit> {
        val root = temp.newFolder("sums")
        val file = root.resolve("list.sha256")
        val sum = "0".repeat(64)
        file.writeText("$sum  ./a\n$sum  ../other\n$sum  /bad\n$sum  ./sub/one\n")
        val entries = files + files.first().copy(path = "dir/sub/one")
        val wanted = checksumEntries(entries, "dir/list.sha256", Sums.check(file))
        assertEquals(listOf("dir/a", "dir/sub/one"), wanted.map { it.path })
        assertTrue(checksumEntries(entries, "dir/list.sha256", emptyList()).isEmpty())
    }

    @Test fun tableAndSumNames() {
        for (name in listOf("f.SHA256", "a/b.sha256sum", "SHA256SUM.TXT")) {
            assertTrue(Preview.isSum(name))
            assertTrue(Preview.shows(name))
        }
        assertFalse(Preview.isSum("notsHA256sum.txt"))
        assertTrue(Preview.isTable("x.CSV"))
        assertTrue(Preview.isTable("a/b.tsv"))
        assertFalse(Preview.isTable("csv.txt"))
    }
}
