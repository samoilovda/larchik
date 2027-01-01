package icu.samoilov.archiver

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class RoomTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun skipsPrivateTreesEvenInPartialResults() = runBlocking<Unit> {
        val root = folder.root
        val dir = folder.newFolder(".photos")
        val photo = dir.resolve("photo").apply { writeText("ok") }
        val trash = folder.newFolder(Trash.FOLDER, "2025", "item")
        trash.resolve("lost").writeText("document")
        dir.resolve(".LARCHIK-x.part").apply { mkdir(); resolve("large").writeText("large") }
        folder.newFile(".larchik-y.part").writeText("unfinished")
        val result = Room.scan(root, 10) {
            assertTrue(it.children.keys.all { file -> file == dir })
            assertTrue(it.biggest.all { item -> item.file == photo })
        }
        assertEquals(mapOf(dir to 2L), result.children)
        assertEquals(setOf(dir), result.folders)
        assertEquals(listOf(Room.Item(photo, 2)), result.biggest)
        assertTrue(Room.scan(trash, 10).children.isEmpty())
    }

    @Test fun partialAndWhole() = runBlocking<Unit> {
        val root = folder.root
        val dir = folder.newFolder("tree")
        val big = dir.resolve("sub/file").apply { parentFile!!.mkdir(); writeText("biggest") }
        dir.resolve("small").writeText("x")
        Files.createLink(dir.resolve("hard").toPath(), big.toPath())
        Files.createSymbolicLink(dir.resolve("loop").toPath(), root.toPath())
        val other = folder.newFile("other").apply { writeText("test") }
        val empty = folder.newFolder("empty")
        val updates = mutableListOf<Room.Result>()
        val result = Room.scan(root, 2, updates::add)
        assertEquals(mapOf(dir to 8L, other to 4L, empty to 0L), result.children)
        assertEquals(listOf(7L, 4L), result.biggest.map { it.size })
        assertTrue(updates.size > 1)
        assertEquals(result, updates.last())
        assertTrue(updates.first().children.size < result.children.size)
        val gone = root.resolve("gone")
        assertEquals(setOf(gone), Room.scan(gone, 0).unreadable)
    }

    @Test fun cancels() {
        repeat(20) { folder.newFile("$it") }
        assertThrows(CancellationException::class.java) { runBlocking { Room.scan(folder.root, 0) { cancel() } } }
    }
}
