package icu.samoilov.archiver

import icu.samoilov.archiver.Revision.State
import icu.samoilov.archiver.engine.Archive
import icu.samoilov.archiver.engine.Entry
import icu.samoilov.archiver.engine.Program
import icu.samoilov.archiver.engine.RustCore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class RevisionTest {
    @get:Rule val folder = TemporaryFolder()
    private val entries = listOf("a", "a/b", "abc", "old").mapIndexed { i, path -> Entry(path, i == 0, 1, null, false, i) }
    private val archive = Archive(File("a.zip"), entries, null, null, false, Archive.Core.Rust)

    @Test fun undoAnyChange() = runBlocking<Unit> {
        val original = Revision(archive)
        val change = original.remove("a").add("", listOf(folder.newFile("OLD"), folder.newFolder("dir").apply { resolve("file").writeText("x") }))
        assertEquals(mapOf(State.Same to 1, State.New to 2, State.Replaced to 1, State.Removed to 2), change.counts)
        assertEquals(listOf("abc", "OLD", "dir", "dir/file"), change.rows.filter { it.state != State.Removed }.map { it.entry.path })
        assertEquals(4, change.undo(1).undo(0).counts[State.Same])
        assertEquals(4, original.counts[State.Same])
        val file = folder.newFile("elsewhere")
        val replaced = original.replace("a/b", file)
        assertEquals(file, replaced.rows.single { it.state == State.Replaced }.source)
        assertEquals(original.rows, replaced.undo(0).rows)
        assertEquals(1, change.undo(2).counts[State.Replaced])
        assertEquals(Revision.Reason.Encrypted, Revision(archive.copy(entries = listOf(entries[1].copy(encrypted = true)))).reason)
        assertEquals(Revision.Reason.Damaged, Revision(archive.copy(damaged = true)).reason)
        assertEquals(Revision.Reason.Format, Revision(archive.copy(file = File("a.7z"))).reason)
        assertEquals(Revision.Reason.Duplicate, Revision(archive.copy(entries = entries + entries.last().copy(path = "OLD"))).reason)
    }

    @Test fun roundTrip() = runBlocking<Unit> {
        val binary = File("../build/rust/release/archiver-core").absoluteFile
        assumeTrue(binary.exists())
        val core = RustCore(Program(binary, folder.root)) { listOf("en") }
        val source = folder.newFile("source.apk")
        ZipOutputStream(source.outputStream()).use { z ->
            for (entry in entries) {
                z.putNextEntry(ZipEntry(entry.path + if (entry.isFolder) "/" else ""))
                if (!entry.isFolder) z.write(5)
                z.closeEntry()
            }
        }
        val revision = Revision(core.open(source, null, null)!!).remove("a")
            .add("", listOf(folder.newFile("old").apply { writeText("new") }))
            .add("d", listOf(folder.newFile("tab\tx")))
        val copy = folder.root.resolve("new.zip")
        core.revise(revision, copy) {}
        ZipFile(copy).use { z ->
            assertEquals(listOf("abc", "old", "d/tab\tx"), z.entries().asSequence().map { it.name }.toList())
            assertEquals("new", z.getInputStream(z.getEntry("old")).reader().readText())
        }
        val before = source.readBytes()
        assertThrows(FileAlreadyExistsException::class.java) { runBlocking { core.revise(revision, source) {} } }
        assertArrayEquals(before, source.readBytes())
    }
}
