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

    @Test fun oneFolderForAll() {
        val from = folder.newFolder()
        for ((path, text) in listOf("a/отчёт.pdf" to "1", "b/отчёт.pdf" to "2", "b/c/ОТЧЁТ.pdf" to "3", "b/отчёт (2).pdf" to "4", "d/x" to "5")) from.resolve(path).apply { parentFile!!.mkdirs(); writeText(text) }
        val into = from.resolve("files").apply { mkdir() }
        Storage.flatten(from, into)
        assertEquals(listOf("1", "2", "3", "4", "5"), into.listFiles()!!.map { it.readText() }.sorted())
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
