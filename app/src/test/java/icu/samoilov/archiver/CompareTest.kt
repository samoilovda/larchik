package icu.samoilov.archiver

import icu.samoilov.archiver.Compare.Folder
import icu.samoilov.archiver.Compare.Inside
import icu.samoilov.archiver.Compare.Verdict.*
import icu.samoilov.archiver.engine.Entry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class CompareTest {
    @get:Rule val folder = TemporaryFolder()
    private fun entry(name: String, size: Long = 1, crc: String? = null) = Entry("top/$name", false, size, null, false, crc = crc)

    @Test fun cancellationDuringWalk() {
        repeat(10) { folder.newFile("f$it") }
        var calls = 0
        assertThrows(CancellationException::class.java) {
            runBlocking { Compare.compare(Folder(folder.root), Inside(emptyList())) { calls++; cancel() } }
        }
        assertEquals(1, calls)
    }

    @Test fun crcAndSize() = runBlocking<Unit> {
        val root = folder.newFolder("root")
        for (name in listOf("é", "other", "size", "missingSum", "left")) root.resolve(name).writeText("a")
        root.resolve("dir/empty").mkdirs()
        Files.createSymbolicLink(root.resolve("link").toPath(), root.toPath())
        val inside = Inside(listOf(entry("E\u0301", crc = "E8B7BE43"), entry("other", crc = "00000000"), entry("size", 2),
            entry("missingSum"), entry("right"), entry("dir/empty").copy(isFolder = true), entry("x").copy(path = "topx/x")), "top")
        val result = Compare.compare(Folder(root), inside)
        assertEquals(mapOf(Same to 2, Different to 2, OnlyLeft to 1, OnlyRight to 1, Unsure to 1), result.counts)
        assertEquals(setOf("left", "other", "size"), result.take(true).map { it.path }.toSet())
        assertEquals(setOf("right", "other", "size"), result.take(false).map { it.path }.toSet())
        assertEquals(6, Compare.compare(Folder(root), Folder(root)).counts[Same])
    }

    @Test fun emptyFilesNeedNoSum() = runBlocking<Unit> {
        val root = folder.newFolder("empty")
        root.resolve("none").createNewFile()
        assertEquals(mapOf(Same to 1), Compare.compare(Folder(root), Inside(listOf(entry("none", 0)), "top")).counts)
    }

    @Test fun ambiguousAndUnreadable() = runBlocking<Unit> {
        val side = Inside(listOf(entry("a"), entry("A"), entry("b"), entry("a/b"), entry("c/one"), entry("C/two")), "top")
        assertEquals(4, Compare.compare(side, Inside(emptyList())).counts[Unsure])
        val result = Compare.compare(side, Folder(folder.root.resolve("gone")))
        assertTrue(result.rows.all { it.verdict == Unsure })
        assertEquals("gone", result.rows.last().right!!.file!!.name)
        assertTrue(result.take(true).isEmpty())
    }
}
