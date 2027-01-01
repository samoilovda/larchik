package icu.samoilov.archiver

import icu.samoilov.archiver.engine.within
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Locale

class StorageTest {
    private val usual = Locale.getDefault()
    @Before fun russian() = Locale.setDefault(Locale.forLanguageTag("ru"))
    @After fun back() = Locale.setDefault(usual)

    @Test fun partOfTheWhole() {
        assertEquals("1,2", Storage.inUnitOf(1_234_000_000, 3_400_000_000))
        assertEquals("0,0", Storage.inUnitOf(10_000_000, 3_400_000_000))
        assertEquals("45", Storage.inUnitOf(45_400_000, 120_000_000))
        assertEquals("0,5", Storage.inUnitOf(500, 950)) // Android calls 950 bytes 0.95 kB
        assertEquals("500", Storage.inUnitOf(500, 900))
    }

    @Test fun agesOfArchives() {
        val zone = java.time.ZoneId.of("Asia/Almaty")
        fun at(day: String) = java.time.LocalDateTime.parse(day).atZone(zone).toInstant().toEpochMilli()
        val now = at("2026-12-31T00:20:00")
        for ((time, age) in listOf("2026-12-31T00:01:00" to Storage.Age.Today, "2027-01-02T00:00:00" to Storage.Age.Today, "2026-12-30T23:59:00" to Storage.Age.Week, "2026-12-25T00:00:00" to Storage.Age.Week, "2026-12-24T23:59:00" to Storage.Age.Earlier))
            assertEquals(time, age, Storage.age(at(time), now, zone))
    }

    @get:Rule val folder = TemporaryFolder()

    @Test fun piecesOfOneArchive() {
        fun put(vararg names: String) = folder.newFolder().also { home -> names.forEach { home.resolve(it).writeText("1") } }
        val home = put("Фото.7z.001", "Фото.7z.003", "Фото.7z.005", "Фото.7z.0100", "Фото.zip.002", "Фото.7z.txt")
        assertEquals(listOf("Фото.7z.002", "Фото.7z.004"), Storage.gaps(home.resolve("Фото.7z.001")))
        assertEquals(listOf("Фото.7z.001", "Фото.7z.003", "Фото.7z.005"), Storage.pieces(home.resolve("Фото.7z.001")).map { it.name })
        val rar = put("a.part01.rar", "a.part04.rar", "a.part2.rar.txt", "ab.part09.rar")
        assertEquals(listOf("a.part02.rar", "a.part03.rar"), Storage.gaps(rar.resolve("a.part01.rar")))
        assertEquals(listOf("a.part01.rar", "a.part04.rar"), Storage.pieces(rar.resolve("a.part01.rar")).map { it.name })
        val old = put("b.rar", "b.r00", "b.r01", "c.rar", "c.zip", "d.zip", "d.z01")
        assertEquals(listOf("b.rar", "b.r00", "b.r01"), Storage.pieces(old.resolve("b.rar")).map { it.name })
        assertEquals(listOf("c.rar"), Storage.pieces(old.resolve("c.rar")).map { it.name })
        assertEquals(listOf("d.zip", "d.z01"), Storage.pieces(old.resolve("d.zip")).map { it.name })
        for (name in listOf("b.rar", "d.zip")) assertEquals(emptyList<String>(), Storage.gaps(old.resolve(name)))
    }

    @Test fun onlyOwnPieces() {
        val home = folder.newFolder()
        val names = listOf("work.zip", "work.RAR", "work.7z", "work.r00", "work.R01", "work.s00", "work.z01", "work.Z02")
        val files = names.map { home.resolve(it).apply { writeText("1") } }
        assertEquals(listOf("work.zip", "work.z01", "work.Z02"), Storage.pieces(files[0]).map { it.name })
        assertEquals(listOf("work.RAR", "work.r00", "work.R01", "work.s00"), Storage.pieces(files[1]).map { it.name })
        assertFalse(Storage.isSplit(files[2]))
        assertEquals(listOf(files[2]), Storage.pieces(files[2]))
        for ((first, next) in listOf("a.ZIP" to "a.Z01", "b.rar" to "b.R00")) {
            home.resolve(next).writeText("1")
            assertTrue(Storage.isSplit(home.resolve(first)))
        }
    }

    @Test fun piecesOnce() {
        val first = folder.newFile("a.part1.rar")
        val next = folder.newFile("a.part2.rar")
        assertEquals(listOf(first, next), Storage.pieces(listOf(first, next)))
    }

    @Test fun sharedTogetherOrNotAtAll() {
        val files = (1..101).map { folder.root.resolve("$it") }
        assertEquals(files.take(100), ArchiverModel.toShare(files.take(100)))
        assertTrue(ArchiverModel.toShare(files).isEmpty())
    }

    @Test fun theEncodedAddressesMustFitTogether() {
        val half = "a".repeat(32 * 1024)
        assertTrue(fitsShare(listOf(half, half)))
        assertFalse(fitsShare(listOf(half, half + "b")))
        assertFalse(fitsShare(List(100) { "content://app/" + "%D0%B0".repeat(1000) + it }))
    }

    @Test fun sharedPiecesInAnyOrder() {
        for ((first, next) in listOf("a.7z.001" to "a.7z.002", "a.part01.rar" to "a.part02.rar", "a.rar" to "a.r00", "a.zip" to "a.z01")) {
            val set = Storage.delivery(listOf(next, first))
            assertEquals(first, 1, set.first)
            assertTrue(set.missing.isEmpty())
        }
        val renamed = Storage.delivery(listOf("a.part02 (1).RAR", "a.part01.rar (2)"))
        assertEquals(listOf("a.part02.rar", "a.part01.rar"), renamed.names)
        assertEquals(1, renamed.first)
        assertEquals(listOf("a.7z.002", "a.7z.001"), Storage.delivery(listOf("a.7z (1).002", "a.7z.001")).names)
        assertEquals(listOf("a (1).001", "a (1).002"), Storage.delivery(listOf("a (1).001", "a (1).002")).names)
        for (names in listOf(
            listOf("a.001", "b.002"), listOf("a.zip", "a.r00"), listOf("a.001", "a.001", "a.002"), listOf("a.001", "a (1).001"),
            listOf("a.zip", "a.z01", "b"), listOf("a (1).001", "a (2).002"), listOf("a.part1.rar", "a.part02.rar"),
        )) {
            val other = Storage.delivery(names)
            assertEquals(null, other.first)
            assertEquals(names, other.names)
            assertTrue(other.missing.isEmpty())
        }
    }

    @Test fun copiesKeepBothFiles() {
        val home = folder.newFolder()
        val same = Storage.delivery(listOf("a.001", "a.001"))
        for (i in same.names.indices) same.target(home, i).writeText("$i")
        assertEquals(listOf("0", "1"), home.listFiles()!!.map { it.readText() }.sorted())
        val base = "я".repeat(125)
        val parts = Storage.delivery(listOf("$base.part1.rar", "$base.part2.rar"))
        assertEquals(0, parts.first)
        for (i in parts.names.indices) {
            val file = parts.target(home, i)
            assertTrue(file.name.toByteArray().size <= 255)
            assertTrue(file.name.endsWith(".part${i + 1}.rar"))
        }
    }

    @Test fun missingSharedPieces() {
        fun missing(vararg names: String) = Storage.delivery(names.toList()).missing
        assertEquals(listOf("a.001", "a.003"), missing("a.004", "a.002"))
        assertEquals(listOf("a.part01.rar"), missing("a.part02.rar", "a.part03.rar"))
        assertEquals(listOf("a.rar"), missing("a.r01", "a.r00"))
        assertEquals(listOf("a.zip"), missing("a.Z01", "a.z02"))
        assertEquals(listOf("a.r00"), missing("a.rar", "a.r01"))
        assertEquals(listOf("a.z02"), missing("a.z03", "a.zip", "a.z01"))
    }

    @Test fun namesWithoutFolders() {
        assertEquals(listOf("Январь — счёт.pdf", "Февраль — СЧЁТ.pdf", "x"), Storage.apart(listOf("Январь/счёт.pdf", "Февраль/СЧЁТ.pdf", "Февраль/x")))
        assertEquals(listOf("a — x", "b — X", "c — x"), Storage.apart(listOf("a/s/x", "b/S/X", "c/x")))
        assertEquals(listOf("x", "X (2)"), Storage.apart(listOf("s/x", "S/X")))
        assertEquals(listOf("s — x (2)", "t — x", "S — x"), Storage.apart(listOf("s/x", "t/x", "S — x")))
        val long = "😀".repeat(62)
        val names = Storage.apart(listOf("$long-a/счёт.pdf", "$long-b/счёт.pdf"))
        assertEquals(2, names.toSet().size)
        assertTrue(names.all { it.toByteArray().size <= 255 && it.endsWith(".pdf") && it.toByteArray().decodeToString() == it })
    }

    @Test fun oneFolderForAll() {
        val from = folder.newFolder()
        for ((path, text) in listOf("a/отчёт.pdf" to "1", "b/отчёт.pdf" to "2", "b/c/ОТЧЁТ.pdf" to "3", "b/отчёт (2).pdf" to "4", "d/x" to "5")) from.resolve(path).apply { parentFile!!.mkdirs(); writeText(text) }
        val into = from.resolve("files").apply { mkdir() }
        Storage.flatten(from, into)
        assertEquals(listOf("1", "2", "3", "4", "5"), into.listFiles()!!.map { it.readText() }.sorted())
        assertEquals(setOf("a — отчёт.pdf", "b — отчёт.pdf", "c — ОТЧЁТ.pdf", "отчёт (2).pdf", "x"), into.list()!!.toSet())
        assertEquals(5, into.listFiles()!!.map { it.name.lowercase() }.distinct().size)
        assertTrue(from.walk().filter { it.isFile }.all { it.parentFile == into })
    }

    @Test fun namesForThePhone() = assertEquals("Счёт_ №5 _копия_.txt", Storage.safe("Счёт: №5 \"копия\".txt"))

    @Test fun whatAFolderHolds() {
        val picked = setOf("a/b", "c.txt")
        for (path in listOf("a/b", "a/b/x/y.txt", "c.txt")) assertTrue(path, path.within(picked))
        for (path in listOf("a", "a/bc", "c.txt2", "")) assertFalse(path, path.within(picked))
    }
}
