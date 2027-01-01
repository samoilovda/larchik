package icu.samoilov.archiver

import android.view.KeyEvent.*
import icu.samoilov.archiver.ui.Command.*
import icu.samoilov.archiver.ui.Screen
import icu.samoilov.archiver.ui.command
import org.junit.Assert.*
import org.junit.Test
import icu.samoilov.archiver.ArchiverModel.Shown
import icu.samoilov.archiver.engine.Entry
import java.io.File

class PlaybackTest {
    @Test fun searchKeepsTheOrderOfSiblingsAndSkipsFolders() {
        val rows = listOf("x/z.OPUS", "x/b.m4v", "x/folder.mp3", "x/y/a.wav", "y/b.ogg", "x/w.3gp", "x/a.oga", "x/f.mov")
        fun order(path: String, video: Boolean) = tracks(rows, path, video) { it.takeUnless { name -> name.contains("folder") } }
        assertEquals(listOf("x/z.OPUS", "x/w.3gp", "x/a.oga"), order("x/a.oga", false))
        assertEquals(listOf("x/b.m4v", "x/w.3gp", "x/f.mov"), order("x/w.3gp", true))
        assertEquals(listOf("y/b.ogg"), order("y/b.ogg", false))
        assertEquals(listOf("a.mp3", "b.wav"), tracks(listOf("a.mp3", "dir/b.ogg", "b.wav"), "b.wav", false) { it })
    }

    @Test fun sharePinsOnlyTheExtractedTrackAndRejectsStaleClicks() {
        val folder = File("opened/1")
        val first = folder.resolve("10/a.mp3")
        val second = folder.resolve("11/b.mp3")
        val items = listOf(first, second).mapIndexed { i, f -> Shown(Entry(f.name, false, 8, null, false, i)) }
        val view = Playback(items, 0, first, folder, false)
        assertEquals(first, view.share(items[0]))
        view.source = second
        view.at = 1
        assertNull(view.share(items[0]))
        assertTrue(first in view.shared)
        assertFalse(second in view.shared)
        assertEquals(second, view.share(items[1]))
        assertEquals(setOf(first, second), view.shared)
    }

    @Test fun extensionsOpenInTheViewer() {
        val sounds = "mp3 m4a aac ogg oga opus flac wav amr 3gp".split(" ").map { "a.$it" }
        val videos = "mp4 m4v mkv webm 3gp mov".split(" ").map { "b.$it" }
        assertTrue((sounds + videos).all { Preview.shows(it.uppercase()) })
        assertEquals(sounds, tracks(sounds + listOf("x.mp4", "x.ogg.zip", "x"), sounds.first(), false) { it })
        assertEquals(videos, tracks(videos + listOf("x.opus", "x.webm.txt"), videos.first(), true) { it })
    }

    @Test fun onlyLongOnesResumeAndTheEndClearsTheMark() {
        assertNull(playbackPlace(600000, 450000))
        assertNull(playbackPlace(-1, 40))
        assertEquals(450000, playbackPlace(600001, 450000))
        assertEquals(0, playbackPlace(600001, 600001))
        assertEquals(0, playbackPlace(600001, -1))
        assertEquals(0, playbackPlace(600001, 700000))
        assertEquals(0, seekPosition(5000, -10, 60000))
        assertEquals(35000, seekPosition(5000, 30, 60000))
        assertEquals(Int.MAX_VALUE, seekPosition(Int.MAX_VALUE - 1, 10, Int.MAX_VALUE))
    }

    @Test fun playerKeysTakePrecedenceOverFileCommands() {
        val screen = Screen.Player
        assertEquals(Toggle, command(KEYCODE_SPACE, screen, button = true))
        assertEquals(Ignore, command(KEYCODE_SPACE, screen, repeat = true))
        assertEquals(Left, command(KEYCODE_DPAD_LEFT, screen))
        assertEquals(Right, command(KEYCODE_DPAD_RIGHT, screen))
        assertEquals(Up, command(KEYCODE_DPAD_LEFT, screen, ctrl = true))
        assertEquals(Down, command(KEYCODE_DPAD_RIGHT, screen, ctrl = true))
        assertEquals(Escape, command(KEYCODE_ESCAPE, screen))
        assertNull(command(KEYCODE_FORWARD_DEL, screen))
    }
}
