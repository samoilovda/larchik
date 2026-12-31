package icu.samoilov.archiver

import icu.samoilov.archiver.Sums.State.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class SumsTest {
    @get:Rule val folder = TemporaryFolder()
    private val hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"

    @Test fun stopsBetweenBlocks() {
        val file = folder.newFile("big").apply { writeBytes(ByteArray(300_000)) }
        var read = 0L
        assertThrows(CancellationException::class.java) {
            runBlocking { Sums.create(listOf(file), folder.root) { read = it; cancel() } }
        }
        assertTrue(read in 1 until file.length())
    }

    @Test fun formats() = runBlocking<Unit> {
        val dir = folder.newFolder("base")
        val file = dir.resolve("d/a\\b\nname").apply { parentFile!!.mkdir(); writeText("abc") }
        val one = dir.resolve("one").apply { writeText("abc") }
        val sums = dir.resolve("test")
        Sums.write(sums, listOf(file, one), dir)
        assertEquals("\\$hash  d/a\\\\b\\nname\n$hash  one\n", sums.readText())
        assertEquals(listOf(Ok, Ok), Sums.check(sums).map { it.state })
        one.writeText("abd")
        sums.writeText("\uFEFF# note\r\n\r\n$hash *one\r\nSHA256 (one) = " + hash.uppercase() + "\r\n$hash  none\r\n$hash  d\nbad")
        assertEquals(listOf(Differs, Differs, Missing, Unreadable, Refused), Sums.check(sums).map { it.state })
    }

    @Test fun staysBelowBase() = runBlocking<Unit> {
        val dir = folder.newFolder("base")
        val outside = folder.newFile("other").apply { writeText("abc") }
        val inside = dir.resolve("file").apply { writeText("abc") }
        Files.createSymbolicLink(dir.resolve("link").toPath(), outside.toPath())
        Files.createSymbolicLink(dir.resolve("folder").toPath(), folder.root.toPath())
        Files.createSymbolicLink(dir.resolve("safe").toPath(), inside.toPath())
        val names = listOf(outside.path, "../other", "a/../../other", "C:\\other", "a\u0000", "link", "folder/other", "safe")
        val sums = dir.resolve("sums").apply { writeText(names.joinToString("\n") { "$hash  $it" }) }
        var read = 0L
        assertEquals(List(7) { Refused } + Ok, Sums.check(sums) { read = it }.map { it.state })
        assertEquals(3L, read)
    }
}
