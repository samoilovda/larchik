package icu.samoilov.archiver

import icu.samoilov.archiver.engine.sweep
import icu.samoilov.archiver.Renames.Problem.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.ZoneId

class RenamesTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun recoveryWaitsForOpeningAndChecksAgainIfWorkStartsDuringRead() = runBlocking<Unit> {
        val opening = Job()
        val next = Job()
        var work = opening
        var reads = 0
        val recovery = async(start = CoroutineStart.UNDISPATCHED) {
            Renames.needsRecovery({ work }) {
                assertTrue(work.isCompleted)
                if (++reads == 1) { work = next; false } else true
            }
        }
        assertEquals(0, reads)
        assertFalse(recovery.isCompleted)
        opening.complete()
        yield()
        assertEquals(1, reads)
        assertFalse(recovery.isCompleted)
        next.complete()
        assertTrue(recovery.await())
        assertEquals(2, reads)
    }

    @Test fun privateNamesAreForbidden() = runBlocking<Unit> {
        val files = listOf(folder.newFolder("trash"), folder.newFile("x.part"))
        for (prefix in listOf(".larchik-", ".LARCHIK-")) {
            val rows = Renames.plan(files, Renames.Rule(prefix = prefix))
            assertEquals(listOf(Forbidden, Forbidden), rows.map { it.problem })
        }
        assertTrue(Renames.plan(files, Renames.Rule(prefix = ".hidden-")).all { it.problem == null })
    }

    @Test fun inodeCanChangeBetweenMovesAndBeforeUndo() = runBlocking<Unit> {
        val a = folder.newFile("a").apply { writeText("one"); setLastModified(1600000000000L) }
        val log = folder.root.resolve("log")
        fun replace(file: File) {
            val copy = Files.createTempFile(folder.root.toPath(), "copy", "")
            Files.write(copy, file.readBytes())
            Files.setLastModifiedTime(copy, Files.getLastModifiedTime(file.toPath()))
            Files.delete(file.toPath())
            Files.move(copy, file.toPath())
        }
        val done = Renames.execute(Renames.plan(mapOf(a to "b")), log) {
            if (it.from != a) replace(it.from)
        }
        assertTrue(done.complete)
        replace(folder.root.resolve("b"))
        assertTrue(Renames.undo(Renames.read(log)).complete)
        assertEquals("one", a.readText())
    }

    @Test fun undoKeepsNewFolderContents() = runBlocking<Unit> {
        val dir = folder.newFolder("old")
        val log = folder.root.resolve("log")
        val done = Renames.execute(Renames.plan(mapOf(dir to "new")), log)
        val target = done.moves.last().to
        target.resolve("extra").writeText("new")
        target.setLastModified(1600000000000L)
        assertTrue(Renames.undo(Renames.read(log)).complete)
        assertEquals("new", dir.resolve("extra").readText())
    }

    @Test fun aHiddenFileInARenamedFolderKeepsItsRecord() = runBlocking<Unit> {
        val dir = folder.newFolder("dir")
        val a = dir.resolve("a").apply { writeText("a") }
        val log = folder.root.resolve("log")
        val cut = Renames.execute(Renames.plan(mapOf(a to "b")), log) { if (it.to == dir.resolve("b")) throw IOException("killed") }
        assertFalse(cut.complete)
        val away = folder.root.resolve("away")
        assertTrue(dir.renameTo(away))
        assertFalse(Renames.undo(Renames.read(log)).complete)
        assertTrue(away.renameTo(dir))
        assertTrue(Renames.undo(Renames.read(log)).complete)
        assertEquals("a", a.readText())
    }

    @Test fun aDeletedFileDoesNotHoldUpTheOthers() = runBlocking<Unit> {
        val files = listOf("a", "b", "c").map { name -> folder.newFile(name).apply { writeText(name) } }
        val log = folder.root.resolve("log")
        val done = Renames.execute(Renames.plan(files, Renames.Rule(prefix = "x")), log)
        assertTrue(folder.root.resolve("xb").delete())
        assertTrue(Renames.undo(Renames.read(log)).complete)
        assertEquals(3, files.size)
        assertEquals("a", files[0].readText())
        assertFalse(files[1].exists())
        assertEquals("c", files[2].readText())
        assertTrue(done.complete)
    }

    @Test fun deletedFolderDoesNotHideFilesInOtherFolders() = runBlocking<Unit> {
        val a = folder.newFolder("A").resolve("a").apply { writeText("one") }
        val b = folder.newFolder("B").resolve("b").apply { writeText("two") }
        val log = folder.root.resolve("log")
        assertTrue(Renames.execute(Renames.plan(mapOf(a to "xa", b to "xb")), log).complete)
        assertTrue(a.parentFile!!.sweep())
        val undone = Renames.undo(Renames.read(log))
        assertEquals("two", b.readText())
        assertTrue(undone.complete)
        assertFalse(Renames.pending(log))
    }

    @Test fun changedFileDoesNotBlockAnIndependentSwap() = runBlocking<Unit> {
        val a = folder.newFile("a").apply { writeText("one") }
        val b = folder.newFile("b").apply { writeText("two") }
        val c = folder.newFile("c").apply { writeText("three") }
        val log = folder.root.resolve("log")
        val done = Renames.execute(Renames.plan(mapOf(a to "b", b to "a", c to "xc")), log)
        val xc = c.resolveSibling("xc")
        val saved = c.resolveSibling("saved")
        assertTrue(xc.renameTo(saved))
        xc.writeText("changed")
        val partial = Renames.undo(Renames.read(log))
        assertFalse(partial.complete)
        assertEquals("one", a.readText())
        assertEquals("two", b.readText())
        assertEquals("changed", xc.readText())
        assertEquals(listOf(done.moves[2], done.moves[5]), partial.moves)
        assertEquals(partial.moves, Renames.read(log).moves)
        assertTrue(xc.delete() && saved.renameTo(xc))
        assertTrue(Renames.undo(Renames.read(log)).complete)
        assertEquals("three", c.readText())
        assertFalse(Renames.pending(log))
    }

    @Test fun absentCardKeepsOnlyItsOwnMovesUntilItReturns() = runBlocking<Unit> {
        val card = folder.newFolder("card")
        val a = card.resolve("a").apply { writeText("one") }
        val b = folder.newFile("b").apply { writeText("two") }
        val log = folder.root.resolve("log")
        val done = Renames.execute(Renames.plan(mapOf(a to "xa", b to "xb")), log)
        val away = card.resolveSibling("away")
        assertTrue(card.renameTo(away))
        val partial = Renames.undo(done, mounted = { !it.startsWith(card) })
        assertFalse(partial.complete)
        assertEquals("two", b.readText())
        assertEquals(listOf(done.moves[0], done.moves[2]), partial.moves)
        assertEquals(partial.moves, Renames.read(log).moves)
        assertTrue(Renames.pending(log))
        assertTrue(away.renameTo(card))
        assertTrue(Renames.undo(Renames.read(log)).complete)
        assertEquals("one", a.readText())
        assertFalse(Renames.pending(log))
    }

    @Test fun interruptedUndoAfterSkippingAGroup() = runBlocking<Unit> {
        val a = folder.newFile("a").apply { writeText("one") }
        val b = folder.newFile("b").apply { writeText("two") }
        val log = folder.root.resolve("log")
        val done = Renames.execute(Renames.plan(mapOf(a to "xa", b to "xb")), log)
        assertThrows(CancellationException::class.java) {
            runBlocking {
                Renames.undo(done) { step ->
                    if (step.to.name == "xb") throw IOException()
                    Files.move(step.to.toPath(), step.from.toPath())
                    throw CancellationException()
                }
            }
        }
        val pending = Renames.read(log)
        assertEquals(done.moves - done.moves[2], pending.moves)
        assertTrue(Renames.undo(pending).complete)
        assertEquals("one", a.readText())
        assertEquals("two", b.readText())
        assertFalse(Renames.pending(log))
    }

    @Test fun changedFileBlocksUndo() = runBlocking<Unit> {
        val a = folder.newFile("a").apply { writeText("one"); setLastModified(1600000000000L) }
        val log = folder.root.resolve("log")
        val done = Renames.execute(Renames.plan(mapOf(a to "b")), log)
        val b = done.moves.last().to
        b.setLastModified(1600000004000L)
        assertFalse(Renames.undo(Renames.read(log)).complete)
        b.writeText("longer")
        b.setLastModified(1600000000000L)
        assertFalse(Renames.undo(Renames.read(log)).complete)
        assertEquals("longer", b.readText())
        assertFalse(a.exists())
    }

    @Test fun cancelledUndoAndConflictKeepTheJournal() = runBlocking<Unit> {
        val a = folder.newFile("a").apply { writeText("first") }
        val log = folder.root.resolve("log")
        val done = Renames.execute(Renames.plan(mapOf(a to "b")), log)
        assertThrows(CancellationException::class.java) {
            runBlocking { Renames.undo(done) { if (it.from == a) throw CancellationException() } }
        }
        val pending = Renames.read(log)
        assertFalse(pending.complete)
        assertTrue(Renames.pending(log))
        assertEquals("first", pending.moves.single().to.readText())
        a.writeText("occupied")
        assertFalse(Renames.undo(pending).complete)
        val other = folder.newFile("other")
        val rows = Renames.plan(mapOf(other to "next"))
        val before = log.readBytes()
        assertTrue(Renames.pending(log))
        assertThrows(FileAlreadyExistsException::class.java) { runBlocking { Renames.execute(rows, log) } }
        assertArrayEquals(before, log.readBytes())
        assertTrue(other.exists())
        assertTrue(a.renameTo(folder.root.resolve("saved")))
        assertTrue(Renames.undo(Renames.read(log)).complete)
        assertEquals("first", a.readText())
        assertFalse(Renames.pending(log))
        assertTrue(Renames.execute(rows, log).complete)
        assertFalse(Renames.pending(log))
        assertFalse(log.exists())
    }

    @Test fun oldJournalCanRecoverAfterAnInodeChange() = runBlocking<Unit> {
        val a = folder.root.resolve("a")
        val temp = folder.newFile(".larchik-x.part").apply { writeText("old") }
        val log = folder.newFile("log")
        log.writeText("$a\t$temp\told-inode/3/${temp.stamp().modified}\n")
        assertTrue(Renames.undo(Renames.read(log)).complete)
        assertEquals("old", a.readText())
    }

    @Test fun oldJournalCanRecoverAFolder() = runBlocking<Unit> {
        val a = folder.root.resolve("a")
        val temp = folder.newFolder(".larchik-x.part")
        temp.resolve("file").writeText("old")
        val stamp = temp.stamp()
        val log = folder.newFile("log")
        log.writeText("$a\t$temp\told-inode/${stamp.size}/${stamp.modified}\n")
        assertTrue(Renames.undo(Renames.read(log)).complete)
        assertEquals("old", a.resolve("file").readText())
    }

    @Test fun undoUsesTheTimeConfirmedAtTheLastMove() = runBlocking<Unit> {
        val a = folder.root.resolve("a")
        val temp = folder.root.resolve(".larchik-x.part")
        val b = folder.newFile("b").apply { writeText("one"); setLastModified(1600000000000L) }
        val log = folder.newFile("log")
        val rounded = "3/${b.stamp().modified}"
        val before = "3/2020-09-13T12:26:41Z"
        log.writeText("$a\t$temp\t$before\n+$before\n$temp\t$b\t$before\n+$rounded\n=\n")
        val partial = Renames.undo(Renames.read(log)) { if (it.from == a) throw IOException() }
        assertEquals("one", temp.readText())
        assertEquals(partial.moves, Renames.read(log).moves)
        assertTrue(Renames.undo(Renames.read(log)).complete)
        assertEquals("one", a.readText())
    }

    @Test fun rulesAndConflicts() = runBlocking<Unit> {
        val a = folder.newFile("Ab.X")
        val b = folder.newFile("other")
        folder.newFile("taken")
        val rule = Renames.Rule("a", "d", true, "[", "]", Renames.Counter(2, 3, 2), Renames.Case.Upper)
        assertEquals(listOf("[DB]002.X", "[OTHER]004"), Renames.plan(listOf(a, b), rule).map { it.name })
        a.setLastModified(LocalDateTime.of(2020, 1, 2, 3, 4).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli())
        assertEquals("Ab_2020-01-02_03-04.X", Renames.plan(listOf(a), Renames.Rule(date = Renames.Date.Time)).single().name)
        assertEquals("ab.x", Renames.plan(listOf(a), Renames.Rule(case = Renames.Case.Lower, extension = true)).single().name)
        for ((name, problem) in listOf("" to Empty, "x?" to Forbidden, "я".repeat(128) to LongName, "TAKEN" to Taken))
            assertEquals(problem, Renames.plan(mapOf(a to name)).single().problem)
        val rows = Renames.plan(mapOf(a to "Other", b to "other"))
        assertTrue(rows.last().unchanged && rows.all { it.problem == Group })
    }

    @Test fun newNameWithNumber() = runBlocking<Unit> {
        val files = listOf("DSC1.jpg", "DSC2.jpg").map(folder::newFile)
        fun names(rule: Renames.Rule) = runBlocking { Renames.plan(files, rule).map { it.name } }
        val counter = Renames.Counter(digits = 3)
        assertEquals(listOf("Trip 001.jpg", "Trip 002.jpg"), names(Renames.Rule(prefix = "Trip ", fresh = true, counter = counter)))
        assertEquals(listOf("001.jpg", "002.jpg"), names(Renames.Rule(fresh = true, counter = counter)))
        assertEquals(listOf("DSC1_001.jpg", "DSC2_002.jpg"), names(Renames.Rule(counter = counter)))
    }

    @Test fun failureAtEveryMove() = runBlocking<Unit> {
        for (stop in 0..6) {
            val dir = folder.newFolder("d$stop")
            val files = listOf("a", "b", "c").map { name -> dir.resolve(name).apply { writeText(name) } }
            val rows = Renames.plan(files.zip(listOf("b", "a", "C")).toMap())
            val log = dir.resolve("journal")
            var i = 0
            val done = Renames.execute(rows, log) { if (i++ == stop) throw IOException() }
            assertEquals(stop, done.moves.size)
            assertEquals(stop == 6, done.complete)
            if (done.complete) {
                assertEquals(listOf("a", "b", "c"), rows.map { dir.resolve(it.name).readText() })
                assertTrue("C" in dir.list()!!)
            }
            val recovered = Renames.read(log)
            assertEquals(done.moves, recovered.moves)
            assertTrue(Renames.undo(recovered).complete)
            assertTrue(Renames.read(log).moves.isEmpty())
            assertEquals(listOf("a", "b", "c"), files.map { it.readText() })
        }
    }

    @Test fun interruptedUndo() = runBlocking<Unit> {
        for (stop in 0..3) {
            val dir = folder.newFolder("u$stop")
            val a = dir.resolve("a").apply { writeText("one") }
            val b = dir.resolve("b").apply { writeText("two") }
            val log = dir.resolve("log")
            val done = Renames.execute(Renames.plan(mapOf(a to "b", b to "a")), log)
            var i = 0
            val partial = Renames.undo(done) { if (i++ == stop) throw IOException() }
            assertFalse(partial.complete)
            assertEquals(4 - stop, partial.moves.size)
            // The process died after moving the next file and before finishing the journal line.
            val next = partial.moves.last()
            java.nio.file.Files.move(next.to.toPath(), next.from.toPath())
            log.appendText("-")
            val recovered = Renames.read(log)
            assertEquals(partial.moves.dropLast(1), recovered.moves)
            assertTrue(Renames.undo(recovered).complete)
            assertEquals(listOf("one", "two"), listOf(a.readText(), b.readText()))
        }
    }

    @Test fun lateConflict() = runBlocking<Unit> {
        val file = folder.newFile("original").apply { writeText("source") }
        val rows = Renames.plan(mapOf(file to "new"))
        val target = folder.newFile("new").apply { writeText("other") }
        val log = folder.root.resolve("journal")
        val done = Renames.execute(rows, log)
        assertFalse(done.complete)
        assertEquals("other", target.readText())
        assertTrue(Renames.undo(done).complete)
        assertEquals("source", file.readText())
    }

    @Test fun chainsAndOccupiedUndo() = runBlocking<Unit> {
        val a = folder.newFile("a").apply { writeText("1") }
        val b = folder.newFile("b").apply { writeText("2") }
        val log = folder.root.resolve("log")
        val done = Renames.execute(Renames.plan(mapOf(a to "b", b to "next")), log)
        assertTrue(done.complete)
        assertEquals("1", b.readText())
        assertEquals("2", folder.root.resolve("next").readText())
        a.writeText("new")
        val blocked = Renames.undo(done)
        assertFalse(blocked.complete)
        assertEquals("new", a.readText())
        assertEquals("1", blocked.moves.single().to.readText())
        assertEquals(blocked.moves, Renames.read(log).moves)
    }
}
