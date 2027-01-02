package icu.samoilov.archiver

import icu.samoilov.archiver.engine.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** With the engine of the addon built for this Mac. What it does to the file itself is checked by tests/core/safe.py. */
class SafeCoreTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var archiver: Archiver
    private lateinit var safe: File
    private val word = "пароль й\\t"

    @Before fun start() {
        val engine = File("../build/rust-safe/release/archiver-core").canonicalFile
        assertTrue("run tests/core/run.sh", engine.exists())
        archiver = Archiver(folder.newFolder("programs"), folder.newFolder("cache"), { engine }) { listOf("ru") }
        safe = folder.root.resolve("Мой.larchik")
    }
    private fun file(path: String, text: String) = folder.root.resolve(path).also { it.parentFile!!.mkdirs(); it.writeText(text) }
    private fun names(archive: Archive) = archive.entries.map { it.path }.toSet()
    private fun error(act: suspend () -> Unit) = try { runBlocking { act() }; fail("no error"); throw Error() } catch (e: SafeError) { e.code }

    @Test fun lifeOfASafe() = runBlocking {
        val core = archiver.safe
        val a = file("in/a б.txt", "one")
        val dir = file("in/Папка/sub/b.txt", "two").parentFile!!.parentFile!!
        file("in/Папка/c.txt", "three")
        val state = core.create(safe, word)
        assertTrue(SafeCore.owns(safe)); assertFalse(SafeCore.owns(a))
        val put = core.add(safe, state, "", listOf(a, dir)) {}
        assertEquals(2, put.added); assertTrue(put.problems.isEmpty()); assertTrue(put.state.number > state.number)

        // The same letter typed in two characters. A wrong word, and none.
        val open = archiver.open(safe, "пароль и\u0306\\t")
        assertEquals(Archive.Core.Safe, open.core)
        assertEquals(setOf("a б.txt", "Папка", "Папка/sub", "Папка/sub/b.txt", "Папка/c.txt"), names(open))
        for (bad in listOf("x", null, "")) try { archiver.open(safe, bad); fail() } catch (e: PasswordNeeded) { assertEquals(bad == "x", e.wrong) }

        val all = folder.root.resolve("all"); archiver.extract(open, all) {}
        assertEquals("two", all.resolve("Папка/sub/b.txt").readText()); assertEquals(3, all.walk().count { it.isFile })
        // A folder and what is in it, both picked: once is enough.
        val some = folder.root.resolve("some"); archiver.extract(open, some, listOf("Папка", "Папка/c.txt")) {}
        assertEquals(2, some.walk().count { it.isFile })
        val flat = folder.root.resolve("flat"); archiver.extract(open, flat, listOf("Папка"), flat = true) {}
        assertEquals(setOf("b.txt", "c.txt"), flat.list()!!.toSet())
        assertEquals(emptyList<String>(), archiver.test(open) {})

        var now = core.makeFolder(safe, put.state, "Новая").state
        now = core.move(safe, now, "a б.txt", "Новая/a.txt").state
        now = core.remove(safe, now, listOf("Папка/sub")).state
        assertEquals(setOf("Новая", "Новая/a.txt", "Папка", "Папка/c.txt"), names(core.list(safe, now)))
        assertEquals(24, error { core.move(safe, now, "Новая/a.txt", "папка") })

        val first = core.snapshot(safe, now, "Папка", dir) {}
        dir.resolve("c.txt").writeText("changed"); dir.resolve("d.txt").writeText("new"); dir.resolve("sub/b.txt").delete()
        val second = core.snapshot(safe, first.state, "Папка", dir) {}
        now = second.state
        val shots = core.snapshots(safe, now)
        assertEquals(listOf(second.snapshot, first.snapshot), shots)
        assertEquals(setOf("*c.txt", "+d.txt", "-sub/b.txt"), core.changes(safe, now, shots[1].number, shots[0].number).filter { !it.folder }.map { "${it.sign}${it.path}" }.toSet())
        val old = core.list(safe, now.copy(snapshot = shots[1]))
        assertEquals(setOf("c.txt", "sub", "sub/b.txt"), names(old))
        val back = folder.root.resolve("back"); archiver.extract(old, back) {}
        assertEquals("three", back.resolve("c.txt").readText())

        now = core.forget(safe, now, shots[1].number).state
        now = core.compact(safe, now) {}.state
        assertEquals(2L, core.info(safe, now).files)
        val renewed = core.password(safe, word, "другой", true) {}.state
        assertNotEquals(now.key, renewed.key)
        try { archiver.open(safe, word); fail() } catch (e: PasswordNeeded) { assertTrue(e.wrong) }
        assertEquals(4, archiver.open(safe, "другой").entries.size)
    }

    @Test fun olderFileIsRefused() = runBlocking {
        val core = archiver.safe
        val state = core.create(safe, "x")
        val old = safe.readBytes()
        val now = core.makeFolder(safe, state, "a").state
        safe.writeBytes(old)
        assertEquals(22, error { core.makeFolder(safe, now, "b") })
        safe.writeBytes(old.copyOf(40_000).also { it.fill(7, 20, 32768) })
        assertNotEquals(0, error { core.open(safe, "x") })
        assertEquals(0, error { Archiver(folder.root, folder.root) { emptyList() }.open(safe, "x") })
    }
}
