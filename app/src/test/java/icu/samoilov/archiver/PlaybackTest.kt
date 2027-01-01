package icu.samoilov.archiver

import android.media.AudioDeviceInfo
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

class QueueTest {
    @Test fun whatFollows() {
        assertEquals(1, following(0, 1, 3, null, false))
        assertNull(following(2, 1, 3, null, false))
        assertNull(following(0, -1, 3, null, false))
        assertEquals(0, following(2, 1, 3, null, true))
        assertEquals(2, following(0, -1, 3, null, true))
        assertNull(following(0, 1, 1, null, true))
        assertNull(following(0, 1, 0, null, true))
        assertEquals(0, following(2, 1, 3, listOf(1, 2, 0), false))
        assertNull(following(0, 1, 3, listOf(1, 2, 0), false))
    }

    @Test fun shuffledGoesThroughAllOfThemOnce() {
        val files = (0 until 50).map { File("/m/$it.mp3") }
        val view = Playback(files.map(::Shown), 7, files[7], null, false)
        view.shuffle(true, kotlin.random.Random(1))
        val seen = generateSequence(7) { view.next(it, 1) }.toList()
        assertEquals((0 until 50).toSet(), seen.toSet())
        assertEquals(50, seen.size)
        view.shuffle(false)
        assertEquals(8, view.next(7, 1))
    }

    @Test fun widerFolderKeepsTheTrack() {
        val files = listOf("/m/a/1.mp3", "/m/a/2.mp3").map(::File)
        val view = Playback(files.map(::Shown), 1, files[1], null, false)
        val now = view.item
        view.replace(listOf(File("/m/0.mp3")) + files + File("/m/b/3.mp3"), File("/m"), true)
        assertSame(now, view.item)
        assertEquals(2, view.at)
        assertTrue(view.deep)
        view.replace(listOf(File("/m/x.mp3")), File("/m"), false)
        assertSame(now, view.item)
    }

    @Test fun kindsAnotherAppTakes() {
        assertTrue(Kinds(emptyList()).takes("x/y"))
        assertTrue(Kinds(listOf("image/*", "*/*")).any)
        val photos = Kinds(listOf("image/*", "VIDEO/mp4"))
        assertTrue(photos.visual && photos.takes("image/png") && photos.takes("video/mp4"))
        assertFalse(photos.takes("video/webm") || photos.takes("imagery/x"))
        assertFalse(Kinds(listOf("application/pdf")).visual)
    }

    @Test fun pathsOfLentFiles() {
        val root = "/storage/emulated/0"
        assertEquals("$root/Download/a.pdf", publicPath("/mnt/user/0/emulated/0/Download/a.pdf", root))
        assertEquals("$root/a b.pdf", publicPath("$root/a b.pdf", root))
        assertEquals("/storage/12AB-34CD/x/y.mp3", publicPath("/mnt/media_rw/12AB-34CD/x/y.mp3", root))
        assertNull(publicPath("/data/user/0/org.telegram/cache/a.pdf", root))
        assertNull(publicPath("/storage/emulated/01/a", root))
        assertEquals("note.pdf", viewName("note", "application/pdf"))
        assertEquals("a.PDF", viewName("a.PDF", "text/plain"))
        assertEquals("log.1.txt", viewName("log.1", "text/x-log"))
        assertEquals("a.7z", viewName("a.7z", "text/plain"))
        assertEquals("thing.bin", viewName("thing.bin", "application/octet-stream"))
    }

    private fun queue(count: Int): Playback {
        val files = List(count) { File("Music/$it.mp3") }
        return Playback(files.map { Shown(it) }, 0, files[0], null, false)
    }

    @Test fun theChosenOneGoesNextAndNothingIsLost() {
        val view = queue(8)
        view.shuffle(true, kotlin.random.Random(1))
        val before = generateSequence(0) { view.next(it, 1) }.toList()
        val chosen = before[5]
        view.pick(chosen)
        assertEquals(chosen, view.next(view.at, 1))
        view.move(chosen, view.items[chosen].file!!)
        assertEquals(1, view.place)
        assertEquals(before - chosen, generateSequence(0) { view.next(it, 1) }.toList() - chosen)
        // One that has sounded already comes again, and the way on is the same.
        val next = view.next(view.at, 1)
        view.pick(0)
        view.move(0, view.items[0].file!!)
        assertEquals(next, view.next(view.at, 1))
    }

    @Test fun twoTracksOverlapOnlyWhereItFits() {
        assertEquals(5000, overlap(5, 200_000))
        assertEquals(3000, overlap(12, 9_000))
        val top = File("Music")
        assertTrue(album(File("Music/A/1.mp3"), File("Music/A/2.mp3"), top, false))
        assertFalse(album(File("Music/A/1.mp3"), File("Music/A/2.mp3"), top, true))
        assertFalse(album(File("Music/A/2.mp3"), File("Music/B/1.mp3"), top, false))
        assertFalse(album(File("Music/1.mp3"), File("Music/2.mp3"), top, false))
    }

    @Test fun curveIsKeptAndChangesEvenly() {
        val curve = Curve(true, Curve.BASS)
        assertEquals(curve, Curve.of(curve.text()))
        for (bad in listOf(null, "", "1;3", "1;NaN;0;0;0;0;0;0;0;0;0", "x;;;")) assertEquals(Curve(), Curve.of(bad))
        assertEquals(12f, Curve.of("1;99;0;0;0;0;0;0;0;0;0").gains[0])
        assertEquals(6f, curve.at(20f)); assertEquals(0f, curve.at(20000f)); assertEquals(3f, curve.at(177f), .05f)
        assertEquals(-6f, curve.headroom); assertEquals(0f, Curve(true, List(10) { -3f }).headroom, 0f)
        assertTrue(Tone.centre(0) < 21 && Tone.centre(Tone.BANDS - 1) in 15_000f..17_000f)
        assertTrue((0 until Tone.BANDS).all { Tone.edge(it) > Tone.centre(it) && (it == 0 || Tone.edge(it - 1) < Tone.centre(it)) })
    }

    @Test fun everyDeviceHasItsOwnCurve() {
        fun key(type: Int, name: String, address: String = "") = Output.of(type, name, address).key
        assertEquals(key(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, "x"), key(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, "y"))
        assertNotEquals(key(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "Speaker", "1"), key(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "Speaker", "2"))
        assertNotEquals(key(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "Speaker"), key(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, "Speaker"))
    }

    @Test fun queueIsFoundByAnyOfItsWords() {
        val tag = Tag("One More Time", "Daft Punk", "Discovery", 321_000)
        assertEquals("Daft Punk — One More Time", heading("01.mp3", tag))
        assertEquals("01", heading("01.mp3", null))
        assertTrue(matches("time daft", "01.mp3", tag)); assertTrue(matches("discov", "01.mp3", tag)); assertFalse(matches("daft moon", "01.mp3", tag))
        assertTrue(matches("01", "01.mp3", null))
    }
}
