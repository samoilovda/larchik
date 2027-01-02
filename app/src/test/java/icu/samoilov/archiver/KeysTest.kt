package icu.samoilov.archiver

import android.view.KeyEvent.*
import icu.samoilov.archiver.ui.*
import icu.samoilov.archiver.ui.Command.*
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.runBlocking
import java.io.File

class KeysTest {
    private val files = Screen.Files

    @Test fun letterOnTheEscapeKeyStaysALetterInAField() {
        assertEquals(KEYCODE_ESCAPE, meant(KEYCODE_GRAVE, 1, false))
        assertEquals(KEYCODE_GRAVE, meant(KEYCODE_GRAVE, 1, true))
        assertEquals(KEYCODE_GRAVE, meant(KEYCODE_GRAVE, 41, false))
        assertEquals(KEYCODE_F2, meant(KEYCODE_F2, 1, false))
    }

    @Test fun editorOnlyTakesEscape() {
        assertEquals(Escape, command(KEYCODE_ESCAPE, Screen.Editor))
        assertEquals(Ignore, command(KEYCODE_ESCAPE, Screen.Editor, repeat = true))
        assertNull(command(KEYCODE_TAB, Screen.Editor, both = true))
        assertNull(command(KEYCODE_FORWARD_DEL, Screen.Editor))
    }

    @Test fun comparisonCannotReadThroughAnEdit() {
        assertNull(command(KEYCODE_D, Screen.Archive, ctrl = true, both = true, revising = true))
        assertEquals(ComparePanels, command(KEYCODE_D, Screen.Archive, ctrl = true, both = true))
    }

    @Test fun codesAreTheSameOnEnglishAndRussianKeyboards() {
        // The C key types Cyrillic С, X types Ч and V types М.
        assertEquals(Copy, command(31, files, ctrl = true))
        assertEquals(Cut, command(52, files, ctrl = true))
        assertEquals(Paste, command(50, files, ctrl = true))
        assertEquals(All, command(KEYCODE_A, Screen.Archive, ctrl = true))
        assertEquals(Find, command(KEYCODE_F, Screen.Recent, ctrl = true))
        assertEquals(NewFolder, command(KEYCODE_N, files, ctrl = true, shift = true))
        assertNull(command(KEYCODE_N, files, ctrl = true))
        assertNull(command(KEYCODE_X, files, ctrl = true, shift = true))
        assertNull(command(KEYCODE_C, files, ctrl = true, alt = true))
    }

    @Test fun enterBackspaceDeleteAndBackAreDistinct() {
        for (code in listOf(KEYCODE_ENTER, KEYCODE_NUMPAD_ENTER, KEYCODE_DPAD_CENTER)) {
            assertEquals(Open, command(code, Screen.Archive))
            assertEquals(List, command(code, files, field = true))
            assertNull(command(code, files, button = true))
        }
        assertEquals(Parent, command(KEYCODE_DEL, files))
        assertEquals(Parent, command(KEYCODE_DPAD_UP, Screen.Archive, alt = true))
        assertEquals(Delete, command(KEYCODE_FORWARD_DEL, Screen.Recent))
        assertEquals(Rename, command(KEYCODE_F2, files))
        assertEquals(Toggle, command(KEYCODE_SPACE, files))
        assertEquals(Undo, command(KEYCODE_Z, files, ctrl = true)); assertNull(command(KEYCODE_Z, files, ctrl = true, field = true))
        assertNull(command(KEYCODE_FORWARD_DEL, Screen.Archive))
        for (screen in Screen.entries) assertNull(command(KEYCODE_BACK, screen))
    }

    @Test fun twoPanesWithOrWithoutFunctionKeys() {
        assertNull(command(KEYCODE_TAB, files))
        assertEquals(Switch, command(KEYCODE_TAB, Screen.Recent, both = true))
        for (screen in listOf(files, Screen.Archive, Screen.Recent)) {
            assertEquals(CopyAcross, command(KEYCODE_F5, screen, both = true))
            assertEquals(CopyAcross, command(KEYCODE_C, screen, ctrl = true, shift = true, both = true))
            assertNull(command(KEYCODE_C, screen, ctrl = true, shift = true))
            val move = MoveAcross.takeUnless { screen == Screen.Archive }
            assertEquals(move, command(KEYCODE_F6, screen, both = true))
            assertEquals(move, command(KEYCODE_M, screen, ctrl = true, shift = true, both = true))
        }
        assertNull(command(KEYCODE_X, Screen.Archive, ctrl = true))
        assertNull(command(KEYCODE_V, Screen.Archive, ctrl = true))
    }

    @Test fun dialogsSearchAndHeldKeys() {
        for (code in listOf(KEYCODE_ESCAPE, KEYCODE_DPAD_DOWN, KEYCODE_ENTER, KEYCODE_F2))
            assertNull(command(code, Screen.Blocked))
        assertNull(command(KEYCODE_A, files, ctrl = true, field = true))
        assertNull(command(KEYCODE_DEL, files, field = true))
        assertNull(command(KEYCODE_TAB, files, both = true, field = true))
        assertEquals(List, command(KEYCODE_DPAD_DOWN, Screen.Hits, field = true))
        assertEquals(Escape, command(KEYCODE_ESCAPE, Screen.Archive, field = true))
        assertNull(command(KEYCODE_DPAD_DOWN, files, button = true))
        for (code in listOf(KEYCODE_ESCAPE, KEYCODE_FORWARD_DEL, KEYCODE_ENTER, KEYCODE_SPACE, KEYCODE_F2, KEYCODE_TAB)) {
            assertEquals(Ignore, command(code, files, both = true, repeat = true))
            assertEquals(Ignore, command(code, files, both = true, busy = true))
        }
        assertEquals(Down, command(KEYCODE_DPAD_DOWN, files, busy = true, repeat = true))
    }

    @Test fun viewerControlsStayInTheirViewer() {
        assertEquals(Up, command(KEYCODE_DPAD_LEFT, Screen.Pictures))
        assertEquals(Down, command(KEYCODE_DPAD_RIGHT, Screen.Pictures, repeat = true))
        assertNull(command(KEYCODE_SPACE, Screen.Pictures))
        assertEquals(PageDown, command(KEYCODE_SPACE, Screen.Pdf))
        assertEquals(PageDown, command(KEYCODE_PAGE_DOWN, Screen.Pdf))
        assertEquals(PageUp, command(KEYCODE_PAGE_UP, Screen.Pdf))
        assertEquals(Home, command(KEYCODE_MOVE_HOME, Screen.Pdf))
        assertEquals(End, command(KEYCODE_MOVE_END, Screen.Pdf))
        for (screen in listOf(Screen.Pictures, Screen.Pdf, Screen.Text)) {
            assertEquals(Escape, command(KEYCODE_ESCAPE, screen))
            assertNull(command(KEYCODE_FORWARD_DEL, screen))
        }
    }

    @Test fun shiftGrowsShrinksAndCrossesTheAnchor() {
        val rows = listOf("a", "b", "c", "d", "e")
        val anchor = 2
        fun extend(code: Int) = range(rows, anchor, command(code, files, shift = true)!!.move(anchor, rows.lastIndex, 3))
        assertEquals(listOf("c", "d", "e"), extend(KEYCODE_MOVE_END))
        assertEquals(listOf("c", "d"), extend(KEYCODE_DPAD_DOWN))
        assertEquals(listOf("c"), range(rows, anchor, anchor))
        assertEquals(listOf("b", "c"), extend(KEYCODE_DPAD_UP))
        assertEquals(listOf("a", "b", "c"), extend(KEYCODE_MOVE_HOME))
        assertEquals(extend(KEYCODE_MOVE_HOME), extend(KEYCODE_PAGE_UP))
        assertEquals(extend(KEYCODE_MOVE_END), extend(KEYCODE_PAGE_DOWN))
    }

    @Test fun headingsAreSkippedInBothDirections() {
        val groups = Groups(listOf(2, 1, 3))
        val panel = Panel()
        val rows = KeyList(panel, "", panel.list(""), paths(groups.size) { it.toString() }, groups::position) {}
        assertEquals(listOf(1, 2, 4, 6, 7, 8), (0 until groups.size).map(groups::position))
        assertEquals(listOf(0, 0, 1, 2, 2, 3, 3, 4, 5), (0..8).map(rows::index))
        assertEquals(2, groups.group(4))
        assertEquals(1, groups.offset(4))
    }

    @Test fun eachPaneRemembersEachFolderAndSearchSeparately() = runBlocking {
        val (a, b) = Panels().both
        val folder = File("/books")
        val names = listOf("first", "second", "third")
        suspend fun read(panel: Panel, paths: List<String> = names): KeyList {
            val key = panel.listKey
            return KeyList(panel, key, panel.list(key), paths, { it }) {}.also { it.restore() }
        }
        a.folder = folder
        b.folder = folder
        val original = read(a)
        original.point(2)
        read(b).point(0)
        a.search = FileActions.Search("abc")
        assertFalse(original.matches)
        read(a).point(1)
        a.search = null
        assertEquals("third", read(a).current?.path)
        val right = read(b)
        assertEquals("first", right.current?.path)
        right.scrolled()
        assertNull(read(b).current)
        assertEquals(1, read(a, listOf("first", "third", "second")).current?.index)
        assertEquals("second", read(a, listOf("first", "second", "fourth")).current?.path)
        a.search = FileActions.Search("abc")
        assertEquals(1, read(a).current?.index)
    }

    @Test fun movementStopsAtTheEnds() {
        assertEquals(0, Up.move(0, 12, 3))
        assertEquals(12, Down.move(12, 12, 3))
        assertEquals(3, PageUp.move(7, 12, 4))
        assertEquals(11, PageDown.move(7, 12, 4))
        assertEquals(0, PageUp.move(0, 0, 0))
        assertEquals(1, PageDown.move(0, 2, 0))
    }

    @Test fun refreshFollowsTheFileThenItsNearestRow() {
        val original = listOf("a", "b", "c", "d")
        val first = cursor(original, 2)!!
        assertEquals(Cursor("c", 2), first)
        assertEquals(Cursor("d", 2), first.refresh(original - "c"))
        val sorted = first.refresh(original.reversed())!!
        assertEquals(Cursor("c", 1), sorted)
        assertEquals(Cursor("b", 1), sorted.refresh(listOf("d", "b")))
        assertEquals(Cursor("a", 0), sorted.refresh(listOf("a")))
        assertNull(sorted.refresh(emptyList()))
        assertNull(cursor(emptyList(), 0))
    }
}
