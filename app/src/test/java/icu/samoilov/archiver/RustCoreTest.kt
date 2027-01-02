package icu.samoilov.archiver

import icu.samoilov.archiver.engine.NameEncoding
import icu.samoilov.archiver.engine.PasswordNeeded
import icu.samoilov.archiver.engine.Program
import icu.samoilov.archiver.engine.RustCore
import icu.samoilov.archiver.engine.Step
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Runs the core built for this Mac by tests/core/run.sh. */
class RustCoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val binary = File("../build/rust/release/archiver-core").absoluteFile
    private val core by lazy {
        assumeTrue("run tests/core/run.sh first", binary.exists())
        RustCore(Program(binary, folder.root)) { listOf("ru", "en") }
    }

    private fun names(root: File) = root.walk().filter { it.isFile }.map { it.toRelativeString(root) }.sorted().toList()

    @Test fun packsAndUnpacks() = runBlocking<Unit> {
        val source = folder.newFolder("Папка").apply { resolve("tab\tи \\ черта.txt").writeText("1"); resolve("пусто").writeText("") }
        for (type in listOf("7z", "zip")) {
            val archive = folder.root.resolve("a.$type")
            core.create(archive, listOf(source), 5, "п\\а\tроль") {}
            if (type == "7z") assertThrows(PasswordNeeded::class.java) { runBlocking { core.open(archive, null, null) } }
            val open = core.open(archive, "п\\а\tроль", null)!!
            assertNull(open.encoding)
            val target = folder.root.resolve("out-$type")
            core.extract(open, target, listOf("Папка")) {}
            // Phone storage takes neither a tab nor a backslash, and archives use the latter for folders.
            assertEquals(listOf("Папка/tab_и / черта.txt", "Папка/пусто"), names(target))
            assertThrows(PasswordNeeded::class.java) { runBlocking { core.extract(open.copy(password = "no"), folder.root.resolve("no"), emptyList()) {} } }
        }
    }

    @Test fun namesInTheirEncoding() = runBlocking<Unit> {
        val archive = folder.root.resolve("866.zip")
        java.util.zip.ZipOutputStream(archive.outputStream(), charset("IBM866")).use { zip ->
            for (name in listOf("Документы/Договор аренды.txt", "Документы/Акт сверки.txt")) { zip.putNextEntry(java.util.zip.ZipEntry(name)); zip.write(1); zip.closeEntry() }
        }
        val open = core.open(archive, null, null)!!
        assertEquals(NameEncoding.CyrillicDos, open.encoding)
        val target = folder.root.resolve("out")
        core.extract(open, target, listOf("Документы/Акт сверки.txt")) {}
        assertEquals(listOf("Документы/Акт сверки.txt"), names(target))
        assertEquals(NameEncoding.CyrillicWindows, core.open(archive, null, NameEncoding.CyrillicWindows)!!.encoding)
    }

    @Test fun zipReportsEachFileInOneBatch() = runBlocking<Unit> {
        val files = listOf("z", "a", "b", "c").map { folder.newFile(it).apply { writeBytes(ByteArray(1024)) } }
        val archive = folder.root.resolve("batch.zip")
        val steps = mutableListOf<Step>()
        core.create(archive, files, 5, null, 0, steps::add)
        assertEquals(listOf(25, 50, 75, 100), steps.map { it.percent })
        assertEquals(files.map { it.name }, core.open(archive, null, null)!!.entries.map { it.path })
    }

    @Test fun tellsHowMuchIsDone() = runBlocking<Unit> {
        val source = folder.root.resolve("a.bin").apply { writeBytes(ByteArray(3_000_000) { (it * 31 / 7).toByte() }) }
        val archive = folder.root.resolve("a.zip")
        val steps = mutableListOf<Step>()
        core.create(archive, listOf(source), 5, null, 0, steps::add)
        assertEquals(Step(100, 3_000_000, 3_000_000), steps.last())
        val tar = folder.root.resolve("a.tar.gz")
        ProcessBuilder("tar", "-czf", tar.path, "-C", folder.root.path, "a.bin").apply { environment()["COPYFILE_DISABLE"] = "1" }.start().waitFor()
        for (file in listOf(archive, tar)) {
            steps.clear()
            core.extract(core.open(file, null, null)!!, folder.root.resolve("out-${file.name}"), emptyList(), progress = steps::add)
            // What a tar.gz holds is told by the sizes in its list.
            assertEquals(Step(100, 3_000_000, 3_000_000), steps.last())
        }
    }

    @Test fun withoutFolders() = runBlocking<Unit> {
        val source = folder.newFolder("s")
        for ((path, text) in listOf("a/x.txt" to "1", "b/X.txt" to "2", "b/c/x.txt" to "3", "b/x (2).txt" to "4", "d/y" to "5")) source.resolve(path).apply { parentFile!!.mkdirs(); writeText(text) }
        val archive = folder.root.resolve("s.zip").also { core.create(it, listOf(source), 5, null) {} }
        val target = folder.root.resolve("flat")
        core.extract(core.open(archive, null, null)!!, target, emptyList(), flat = true) {}
        assertEquals(setOf("a — x.txt", "b — X.txt", "c — x.txt", "x (2).txt", "y"), target.list()!!.toSet())
        assertEquals(listOf("1", "2", "3", "4", "5"), target.listFiles()!!.map { it.readText() }.sorted())
    }

    @Test fun longFolderNames() = runBlocking<Unit> {
        val source = folder.newFolder("s")
        val long = "😀".repeat(62)
        for (letter in listOf("a", "b")) source.resolve("$long$letter/счёт.pdf").apply { parentFile!!.mkdir(); writeText(letter) }
        val archive = folder.root.resolve("s.zip").also { core.create(it, listOf(source), 5, null) {} }
        val target = folder.root.resolve("flat")
        core.extract(core.open(archive, null, null)!!, target, emptyList(), flat = true) {}
        assertEquals(listOf("a", "b"), target.listFiles()!!.map { it.readText() }.sorted())
        assertTrue(target.list()!!.all { it.toByteArray().size <= 255 && it.endsWith(".pdf") })
    }

    @Test fun leavesOthersTo7Zip() = runBlocking<Unit> {
        assertNull(core.open(folder.newFile("x.rar").apply { writeText("Rar!\u001a\u0007") }, null, null))
    }
}
