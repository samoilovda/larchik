package icu.samoilov.archiver

import icu.samoilov.archiver.Renames.Problem.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.time.LocalDateTime
import java.time.ZoneId

class RenamesTest {
    @get:Rule val folder = TemporaryFolder()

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
