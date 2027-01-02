package icu.samoilov.archiver

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class LibraryTest {
    private fun tag(title: String?, artist: String? = null, album: String? = null, band: String? = null, number: Int = 0) = Tag(title, artist, album, 1000, band, number)

    @Test fun `an artist hidden in the name is found and a tag is believed`() {
        fun both(file: String, tag: Tag = tag(null)) = named(file, tag).let { it.artist to it.title }
        assertEquals("Lady Gaga" to "Abracadabra", both("Lady Gaga - Abracadabra.mp3"))
        assertEquals("Juanes" to "La camisa negra", both("x.mp3", tag("07. Juanes \u2013 La camisa negra")))
        assertEquals("50 Cent" to "In da Club", both("50 Cent - In da Club.mp3"))
        assertEquals(null to null, both("01 - Intro.mp3"))
        assertEquals(null to null, both("well-known.mp3"))
        assertEquals("Gorillaz" to "A - B", both("x.mp3", tag("A - B", "Gorillaz")))
    }

    @Test fun `artists go by name, guests belong to who leads and nobody goes last`() {
        val files = listOf("b", "a", "c", "d").map { File("/m/$it.mp3") }
        val tags = mapOf("/m/b.mp3" to tag("1", "zaz"), "/m/a.mp3" to tag("2", "Labrinth feat. Tinie Tempah"), "/m/c.mp3" to tag("3", "labrinth"))
        val found = groups(files, tags, Group.Kind.Artist)
        assertEquals(listOf("Labrinth", "zaz", null), found.map { it.name })
        assertEquals(2, found[0].files.size)
    }

    @Test fun `albums of one name are kept apart and go by the numbers`() {
        val files = listOf("/a/2.mp3", "/a/1.mp3", "/b/1.mp3").map(::File)
        val tags = mapOf("/a/2.mp3" to tag("t", "A", "Hits", number = 1), "/a/1.mp3" to tag("t", "A", "Hits", number = 2), "/b/1.mp3" to tag("t", "B", "Hits"))
        val found = groups(files, tags, Group.Kind.Album)
        assertEquals(listOf("A" to 2, "B" to 1), found.map { it.by to it.files.size })
        assertEquals(listOf("2.mp3", "1.mp3"), found[0].files.map { it.name })
    }

    @Test fun `a part is played and then everything again`() {
        val files = listOf("/m/1.mp3", "/m/2.mp3", "/m/3.mp3").map(::File)
        val view = Playback(files.map { ArchiverModel.Shown(it) }, 1, files[1], null, false)
        view.replace(files, File("/m"), true)
        val part = Group(Group.Kind.Artist, "x", "X", null, listOf(files[2], files[1]))
        val now = view.item
        assertTrue(view.narrow(part)); assertEquals(1, view.at); assertSame(now, view.item); assertEquals(2, view.items.size)
        assertFalse(view.narrow(Group(Group.Kind.Artist, "y", "Y", null, listOf(files[0])))); assertSame(part, view.part)
        assertTrue(view.narrow(null)); assertEquals(3, view.items.size); assertSame(now, view.item)
        view.turn(part, files[2]); assertEquals(0, view.at); assertEquals(files[2], view.source)
    }
}
