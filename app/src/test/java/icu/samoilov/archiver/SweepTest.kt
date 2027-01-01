package icu.samoilov.archiver

import icu.samoilov.archiver.engine.sweep
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class SweepTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `a link goes and what it leads to stays`() {
        val kept = folder.newFolder("kept").also { it.resolve("a/b").mkdirs(); it.resolve("a/b/1.txt").writeText("one") }
        val top = folder.newFolder("top").also { it.resolve("in").mkdir(); it.resolve("in/2.txt").writeText("two") }
        Files.createSymbolicLink(top.resolve("in/link").toPath(), kept.toPath())
        Files.createSymbolicLink(top.resolve("nowhere").toPath(), folder.root.resolve("none").toPath())
        assertTrue(top.sweep())
        assertFalse(top.exists())
        val alias = Files.createSymbolicLink(folder.root.resolve("alias").toPath(), kept.toPath()).toFile()
        assertTrue(alias.sweep())
        assertEquals("one", kept.resolve("a/b/1.txt").readText())
        assertTrue("nothing to delete is no failure", top.sweep())
    }
}
