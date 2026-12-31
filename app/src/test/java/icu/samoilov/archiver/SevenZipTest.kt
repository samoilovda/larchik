package icu.samoilov.archiver

import icu.samoilov.archiver.engine.Archive
import icu.samoilov.archiver.engine.ArchiveError
import icu.samoilov.archiver.engine.Archiver
import icu.samoilov.archiver.engine.PasswordNeeded
import icu.samoilov.archiver.engine.TooManyFiles
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.random.Random

/** Both cores as the app uses them, built for this Mac by tests/core/run.sh. The RAR and LZH samples come from tests/make/fixtures.py. */
class SevenZipTest {
    @get:Rule val folder = TemporaryFolder()
    private val seven = File("../build/7zz-mac/7zz").absoluteFile
    private val rust = File("../build/rust/release/archiver-core").absoluteFile
    private val samples = File("../build/fixtures/rar").absoluteFile
    private lateinit var archiver: Archiver

    @Before fun programs() {
        assumeTrue("run tests/core/run.sh first", seven.exists() && rust.exists())
        val programs = folder.newFolder("programs")
        seven.copyTo(programs.resolve("lib7zz.so")).setExecutable(true)
        rust.copyTo(programs.resolve("libcore.so")).setExecutable(true)
        archiver = Archiver(programs, folder.newFolder("cache")) { listOf("ru", "en") }
    }

    private fun pack(name: String, vararg switches: String): File {
        val source = folder.root.resolve("ten")
        if (source.mkdir()) repeat(10) { source.resolve("$it.bin").writeBytes(Random(it).nextBytes(50_000)) }
        val archive = folder.root.resolve(name)
        val code = ProcessBuilder(listOf(seven.path, "a", "-bso0", "-bsp0") + switches + listOf(archive.path, "ten")).directory(folder.root).start().waitFor()
        assertEquals(0, code)
        return archive
    }

    private class Got(val files: List<ByteArray>, val trouble: String?)

    private fun extract(archive: Archive, paths: List<String> = emptyList()): Got {
        val target = folder.root.resolve("out").apply { deleteRecursively() }
        val trouble = try { runBlocking { archiver.extract(archive, target, paths) {} }; null } catch (e: ArchiveError) { e.message }
        return Got(target.walk().filter { it.isFile }.map { it.readBytes() }.toList(), trouble)
    }

    @Test fun splitWithHiddenNames() = runBlocking<Unit> {
        pack("vol.7z", "-pтайна", "-mhe=on", "-v100k")
        val first = folder.root.resolve("vol.7z.001")
        assertThrows(PasswordNeeded::class.java) { runBlocking { archiver.open(first, null) } }
        assertTrue(assertThrows(PasswordNeeded::class.java) { runBlocking { archiver.open(first, "нет") } }.wrong)
        val got = extract(archiver.open(first, "тайна"))
        assertEquals(10, got.files.size)
        assertEquals(null, got.trouble)
    }

    @Test fun sharedRarWithCopyNumbers() = runBlocking<Unit> {
        val parts = samples.listFiles().orEmpty().filter { it.name.startsWith("test_read_format_rar5_multiarchive.part") }.sortedDescending()
        assumeTrue("run tests/make/fixtures.py first", parts.isNotEmpty())
        val plan = Storage.delivery(parts.map { it.nameWithoutExtension + " (1).RAR" })
        val copies = parts.mapIndexed { i, part -> part.copyTo(plan.target(folder.root, i)) }
        val got = extract(archiver.open(copies[plan.first!!], null))
        assertEquals(null, got.trouble)
        assertEquals(2, got.files.size)
    }

    @Test fun testsWithoutWriting() = runBlocking<Unit> {
        for ((name, switches) in listOf("t.7z" to listOf("-pPass", "-ms=off"), "t.zip" to listOf("-pPass", "-mem=AES256", "-mx0"), "u.zip" to listOf("-mx0"), "t.tar" to emptyList())) {
            val archive = pack(name, *switches.toTypedArray())
            val before = folder.root.walk().count()
            val secret = "Pass".takeIf { "-pPass" in switches }
            for (core in Archive.Core.entries) {
                val open = archiver.open(archive, secret).copy(core = core)
                assertEquals("$name $core", emptyList<String>(), archiver.test(open) {})
                if (secret != null) assertTrue(assertThrows(PasswordNeeded::class.java) { runBlocking { archiver.test(open.copy(password = "no")) {} } }.wrong)
                // A tar takes what it is given at its word, and the app says so.
                assertEquals(name != "t.tar", archiver.hasSums(open))
            }
            assertEquals(before, folder.root.walk().count())
            archive.writeBytes(archive.readBytes().also { it[70_000] = (it[70_000] + 1).toByte() })
            if (name != "t.tar") for (core in Archive.Core.entries) {
                val wrong = archiver.test(archiver.open(archive, secret).copy(core = core)) {}
                assertTrue("$name $core $wrong", wrong.size == 1 && "ten/" in wrong[0])
            }
        }
    }

    @Test fun oneDamagedFileUnderAPassword() = runBlocking<Unit> {
        // Split, so that it is 7-Zip that reads it.
        for (switch in listOf("-mem=AES256", "-mem=ZipCrypto")) {
            val archive = pack("a$switch.zip", "-pPass", "-mx0", switch)
            archive.writeBytes(archive.readBytes().also { it[70_000] = (it[70_000] + 1).toByte() })
            val name = archive.name + ".001"
            archive.renameTo(folder.root.resolve(name))
            val open = archiver.open(folder.root.resolve(name), "Pass").copy(core = Archive.Core.SevenZip)
            val got = extract(open)
            assertTrue("$switch ${got.trouble}", got.trouble != null && got.files.size >= 9)
            assertTrue(assertThrows(PasswordNeeded::class.java) { extract(open.copy(password = "no")) }.wrong)
        }
    }

    @Test fun aLongChoice() = runBlocking<Unit> {
        val source = folder.root.resolve("ten").apply { mkdir() }
        repeat(150) { source.resolve("файл $it.txt").writeText("$it") }
        source.resolve("one more.txt").writeText("no")
        val open = archiver.open(pack("many.zip"), null).copy(core = Archive.Core.SevenZip)
        val got = extract(open, open.entries.map { it.path }.filter { "файл" in it })
        assertEquals(null, got.trouble)
        assertEquals((0 until 150).map { "$it" }.sorted(), got.files.map { String(it) }.sorted())
    }

    /** Whatever byte is wrong, a file that is missing or spoilt never passes without a word. */
    @Test fun damageIsNeverPassedOver() = runBlocking<Unit> {
        for (name in listOf("test_read_format_rar_unicode.rar", "test_read_format_rar.rar", "test_read_format_lha_header0.lzh")) {
            val good = samples.resolve(name)
            assumeTrue("run tests/make/fixtures.py first", good.exists())
            fun contents(got: Got) = got.files.map { it.toList().hashCode() }.sorted()
            val whole = contents(extract(archiver.open(good, null)))
            val bytes = good.readBytes()
            val silent = (7 until minOf(bytes.size, 400)).filter { at ->
                val bad = folder.root.resolve("bad.${good.extension}").apply { writeBytes(bytes.copyOf().also { it[at] = (it[at].toInt() xor 0x15).toByte() }) }
                try {
                    val open = archiver.open(bad, null)
                    val got = extract(open)
                    got.trouble == null && !open.damaged && contents(got) != whole
                } catch (_: ArchiveError) { false } catch (_: PasswordNeeded) { false }
            }
            assertEquals(name, emptyList<Int>(), silent)
        }
    }

    @Test fun aListTooLongForThePhone() {
        val tar = folder.root.resolve("many.tar")
        val head = ByteArray(512).also { h ->
            "x".toByteArray().copyInto(h); "0000644".toByteArray().copyInto(h, 100); "00000000000".toByteArray().copyInto(h, 124); "00000000000".toByteArray().copyInto(h, 136)
            h.fill(' '.code.toByte(), 148, 156); h[156] = '0'.code.toByte()
            "%06o".format(h.sumOf { it.toInt() and 0xFF }).toByteArray().copyInto(h, 148); h[154] = 0
        }
        tar.outputStream().buffered().use { out -> repeat(300_010) { out.write(head) }; out.write(ByteArray(1024)) }
        assertThrows(TooManyFiles::class.java) { runBlocking { archiver.open(tar, null) } }
    }
}
