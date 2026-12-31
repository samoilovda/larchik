package icu.samoilov.archiver

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class TwinsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun samplesAreNotProof() = runBlocking<Unit> {
        val bytes = ByteArray(200_000)
        val a = folder.newFile("a").apply { writeBytes(bytes) }
        val b = folder.newFile("b").apply { writeBytes(bytes) }
        val c = folder.newFile("c").apply { bytes[100_000] = 1; writeBytes(bytes) }
        Files.createLink(folder.root.resolve("hard").toPath(), a.toPath())
        Files.createSymbolicLink(folder.root.resolve("soft").toPath(), b.toPath())
        for (name in listOf(".hidden", "trash")) folder.newFolder(name).resolve("c").writeBytes(bytes)
        for (name in listOf("1", "2", "3")) folder.newFile(name).writeText("one")
        folder.newFile("zero")
        folder.newFile("empty")
        val result = Twins.find(listOf(folder.root), setOf("trash"))
        assertEquals(listOf(200_000L, 6L), result.groups.map { it.waste })
        val group = result.groups.first()
        assertTrue(b in group.files && c !in group.files)
        val marked = group.mark(b, true)
        val other = group.files.first { it != b }
        assertEquals(setOf(b), marked.mark(other, true).marked)
        assertEquals(setOf(other), group.keep(b).marked)
        assertFalse(Twins.still(marked, other))
        assertTrue(Twins.still(marked, b))
        b.writeBytes(bytes)
        assertFalse(Twins.still(marked, b))
        assertTrue(Twins.find(listOf(folder.root.resolve("gone"))).unreadable.isNotEmpty())
    }
}
