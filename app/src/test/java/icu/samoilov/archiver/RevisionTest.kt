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
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class RevisionTest {
    @get:Rule val folder = TemporaryFolder()
    private val entries = listOf("a", "a/b", "abc", "old").mapIndexed { i, path -> Entry(path, i == 0, 1, null, false, i) }
    private val archive = Archive(File("a.zip"), entries, null, null, false, Archive.Core.Rust)

    @Test fun privateFilesStopTheWholeAddition() {
        val dir = folder.newFolder("photos")
        val hidden = dir.resolve(".album").apply { mkdir() }
        val original = Revision(archive)
        val part = hidden.resolve(".LaRchik-1.part").apply { writeText("private") }
        val error = assertThrows(Disk.Reserved::class.java) { runBlocking { original.add("a", listOf(dir)) } }
        assertEquals(dir.name, error.message)
        assertThrows(Disk.Reserved::class.java) { runBlocking { original.replace("old", part) } }
        assertTrue(part.renameTo(hidden.resolve(".photo")))
        val change = runBlocking { original.add("a", listOf(dir)) }
        assertTrue(change.rows.any { it.entry.path == "a/photos/.album/.photo" })
        folder.newFolder("photos", ".larchik-trash")
        assertThrows(Disk.Reserved::class.java) { runBlocking { original.replace("a", dir) } }
    }

    @Test fun restoreOneChildOfARemovedFolder() = runBlocking<Unit> {
        val all = archive.copy(entries = entries + listOf("a/c", "a/sub/d", "a/sub/e").map { entries.last().copy(path = it) })
        val removed = Revision(all).remove("a")
        val one = removed.edit(setOf("a/sub/d"), true)
        assertEquals(setOf("a/b", "a/c", "a/sub/e"), one.rows.filter { it.state == State.Removed }.map { it.entry.path }.toSet())
        assertEquals(all.entries.size, one.edit(setOf("a"), true).counts[State.Same])
        val sub = removed.edit(setOf("a/sub"), true)
        assertEquals(setOf("a/b", "a/c"), sub.rows.filter { it.state == State.Removed }.map { it.entry.path }.toSet())
    }

    @Test fun restoringOneFileLeavesOtherEditsAlone() = runBlocking<Unit> {
        val extra = folder.newFile("extra")
        val removed = Revision(archive).add("a", listOf(extra)).remove("a")
        val restored = removed.edit(setOf("a/b"), true)
        assertEquals(archive.entries, restored.rows.map { it.entry })
        val dir = folder.newFolder("a")
        dir.resolve("b").writeText("replace")
        dir.resolve("c").writeText("another")
        val added = Revision(archive).add("", listOf(dir)).edit(setOf("a/b"), true)
        assertEquals(State.Same, added.rows.single { it.entry.path == "a/b" }.state)
        assertEquals(State.New, added.rows.single { it.entry.path == "a/c" }.state)
    }

    @Test fun fileSizeAndTimeMatterButFolderTimeDoesNot() = runBlocking<Unit> {
        val dir = folder.newFolder("new")
        val file = dir.resolve("file").apply { writeText("one") }
        val change = Revision(archive).add("", listOf(dir))
        val before = file.stamp()
        assertTrue(file.delete())
        file.writeText("two")
        Files.setLastModifiedTime(file.toPath(), before.modified)
        assertTrue(dir.setLastModified(1_500_000_000_000L))
        val added = change.rows.filter { it.state == State.New }
        assertEquals(setOf(dir, file), added.map { it.checkedSource() }.toSet())
        assertTrue(file.delete())
        assertTrue(file.mkdir())
        val error = assertThrows(Revision.Refused::class.java) { added.single { it.source == file }.checkedSource() }
        assertEquals("new/file", error.path)
    }

    @Test fun additionsMustStillMatchThePreview() = runBlocking<Unit> {
        val binary = File("../build/rust/release/archiver-core").absoluteFile
        assumeTrue(binary.exists())
        val core = RustCore(Program(binary, folder.root)) { listOf("en") }
        val source = folder.newFile("source.zip")
        ZipOutputStream(source.outputStream()).use { it.putNextEntry(ZipEntry("old")) }
        val original = Revision(core.open(source, null, null)!!)
        val copy = folder.root.resolve("copy.zip")
        fun refused(change: Revision, path: String) {
            val error = assertThrows(Revision.Refused::class.java) { runBlocking { core.revise(change, copy) {} } }
            assertEquals(Revision.Reason.Changed, error.reason)
            assertEquals(path, error.path)
            assertFalse(copy.exists())
        }
        val file = folder.newFile("old").apply { writeText("one") }
        val before = file.stamp()
        val replaced = original.add("", listOf(file))
        file.writeText("longer")
        Files.setLastModifiedTime(file.toPath(), before.modified)
        refused(replaced, "old")

        val dir = folder.newFolder("photos")
        val photo = dir.resolve("one").apply { writeText("one") }
        dir.resolve("two").writeText("two")
        val added = original.add("a", listOf(dir))
        photo.writeText("new")
        assertTrue(photo.setLastModified(1_500_000_000_000L))
        refused(added.edit(setOf("a/photos/two"), true), "a/photos/one")
        assertTrue(photo.delete())
        refused(added, "a/photos/one")
        core.revise(added.remove("a/photos/one"), copy) {}
        ZipFile(copy).use { assertNotNull(it.getEntry("a/photos/two")); assertNull(it.getEntry("a/photos/one")) }
    }

    @Test fun aDifferentZipCannotSupplyTheKeptIndices() = runBlocking<Unit> {
        val binary = File("../build/rust/release/archiver-core").absoluteFile
        assumeTrue(binary.exists())
        val core = RustCore(Program(binary, folder.root)) { listOf("en") }
        val source = folder.newFile("source.zip")
        fun write(vararg names: String) = ZipOutputStream(source.outputStream()).use { z ->
            for (name in names) { z.putNextEntry(ZipEntry(name)); z.write(1); z.closeEntry() }
        }
        write("public", "secret")
        val revision = Revision(core.open(source, null, null)!!).remove("secret")
        val before = Files.getLastModifiedTime(source.toPath())
        write("secret", "public")
        Files.setLastModifiedTime(source.toPath(), before)
        val copy = folder.root.resolve("new.zip")
        val error = assertThrows(Revision.Refused::class.java) { runBlocking { core.revise(revision, copy) {} } }
        assertEquals(Revision.Reason.Changed, error.reason)
        assertFalse(copy.exists())
    }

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

    @Test fun aDamagedKeptEntryStopsSavingWithItsName() = runBlocking<Unit> {
        val binary = File("../build/rust/release/archiver-core").absoluteFile
        assumeTrue(binary.exists())
        val core = RustCore(Program(binary, folder.root)) { listOf("en") }
        for (method in listOf(ZipEntry.STORED, ZipEntry.DEFLATED)) {
            val source = folder.newFile("bad$method.zip")
            val data = "some bytes".toByteArray()
            ZipOutputStream(source.outputStream()).use { z ->
                for (name in listOf("kept", "drop")) {
                    val entry = ZipEntry(name)
                    entry.method = method
                    entry.size = data.size.toLong()
                    entry.crc = java.util.zip.CRC32().apply { update(data) }.value
                    z.putNextEntry(entry); z.write(data); z.closeEntry()
                }
            }
            val bytes = source.readBytes()
            bytes[34] = (bytes[34].toInt() xor 16).toByte()
            source.writeBytes(bytes)
            val opened = Revision(core.open(source, null, null)!!)
            val copy = folder.root.resolve("new$method.zip")
            val error = assertThrows(Revision.Refused::class.java) { runBlocking { core.revise(opened.remove("drop"), copy) {} } }
            assertEquals(Revision.Reason.Verification, error.reason)
            assertTrue(error.message!!.contains("kept"))
            assertFalse(copy.exists())
            core.revise(opened.remove("kept"), copy) {}
            ZipFile(copy).use { assertArrayEquals(data, it.getInputStream(it.getEntry("drop")).readBytes()) }
        }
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
