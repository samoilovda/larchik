package icu.samoilov.archiver

import icu.samoilov.archiver.engine.within
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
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

    @Test fun namesForThePhone() = assertEquals("Счёт_ №5 _копия_.txt", Storage.safe("Счёт: №5 \"копия\".txt"))

    @Test fun whatAFolderHolds() {
        val picked = setOf("a/b", "c.txt")
        for (path in listOf("a/b", "a/b/x/y.txt", "c.txt")) assertTrue(path, path.within(picked))
        for (path in listOf("a", "a/bc", "c.txt2", "")) assertFalse(path, path.within(picked))
    }
}
