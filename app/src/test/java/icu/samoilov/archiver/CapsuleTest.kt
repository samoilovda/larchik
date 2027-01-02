package icu.samoilov.archiver

import icu.samoilov.archiver.engine.sweep
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CapsuleTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun keyIsThatOfEverybodyElse() {
        // From RFC 7914, its first 32 bytes.
        assertEquals("55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc", Capsule.master("passwd".toByteArray(), "salt".toByteArray(), 1).joinToString("") { "%02x".format(it) })
        assertEquals("4ddcd8f60b98be21830cee5ef22701f9641a4418d04c0414aeff08876b34ab56", Capsule.master("Password".toByteArray(), "NaCl".toByteArray(), 80000).joinToString("") { "%02x".format(it) })
    }

    /** tests/capsule.mjs opens this one with the code of the page itself. */
    @Test fun pageIsMade() {
        val files = listOf("Договор, копия.txt" to "привет".toByteArray(), "empty" to ByteArray(0), "big.bin" to ByteArray(300_001) { (it * 31 ushr 3).toByte() }).map { (name, data) -> folder.newFile(name).also { it.writeBytes(data) } }
        val out = File("../build/capsule").also { it.sweep(); it.mkdirs() }
        val page = File("src/main/assets/capsule.html").readText()
        assertEquals(2, page.split(Capsule.PLACE).size)
        Capsule.write(files, "пароль й", page, out.resolve("page.html"), passes = 1000) {}
        files.forEach { it.copyTo(out.resolve("files/${it.name}")) }
        assertEquals(setOf("page.html", "files"), out.list()!!.toSet())
        val text = out.resolve("page.html").readText()
        assertFalse("Договор, копия" in text)
        assertTrue("default-src 'none'" in text)
    }

    @Test fun placesComeBack() {
        val all = listOf(Carried("a\tb.pdf", 5, "Книга", 40, 3, 10, 99, 0, 7, listOf(Bookmark(3, "x\ny"), Bookmark(5, ""))), Carried("b.epub", 6, "", 1, 0, null, 1, 77, 0, emptyList()))
        assertEquals(all, Carried.read(Carried.write(all)))
        assertNull(Carried.read("")); assertNull(Carried.read("{}"))
        val head = Carried.write(emptyList())
        assertEquals(emptyList<Carried>(), Carried.read(head + "M\t1\tx\nD\t1\nZ\tnew\n\n"))
        assertEquals(100, Carried.read(head + "D\ta\t1\tt\t900\t-4\t-1\t0\t-5\t-5")!!.single().percent)
    }

    @Test fun cardTellsAllPieces() = runBlocking {
        val files = listOf("x.7z.001", "x.7z.002").map { folder.newFile(it).also { f -> f.writeText(it) } }
        assertEquals("2 × 16\n1/2 x.7z.001 · 8\nSHA-256 s1\n2/2 x.7z.002 · 8\nSHA-256 s2", card(files, { "$it" }) { "s" + it.name.last() })
        assertEquals("8\nx.7z.001 · 8\nSHA-256 s1", card(files.take(1), { "$it" }) { "s" + it.name.last() })
    }
}
