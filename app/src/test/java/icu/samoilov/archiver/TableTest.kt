package icu.samoilov.archiver

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class TableTest {
    @Test fun quotedAndUneven() {
        val table = Table("\uFEFFname;count\r\n\"a,b,c,d;\"\"test\"\"\r\nx\";2\r\nb;3;\rc")
        assertEquals(';', table.separator)
        assertTrue(table.head)
        assertEquals(listOf(listOf("name", "count"), listOf("a,b,c,d;\"test\"\r\nx", "2"), listOf("b", "3", ""), listOf("c")), table.rows().toList())
        assertEquals('|', Table("x|\"a,b,c\"\ny|\"e,f,g\"").separator)
        for (mark in ",;\t|") {
            val plain = Table(listOf("1", "2", "3").joinToString(mark.toString()))
            assertEquals(mark, plain.separator)
            assertFalse(plain.head)
        }
    }

    @Test fun lazyAndUnicode() = runBlocking<Unit> {
        val text = "A\tB\n".repeat(500_000)
        var checks = 0
        assertEquals(2, Table(text).rows { checks++ }.take(2).count())
        assertTrue(checks < 10)
        assertEquals(listOf(0..1, 1..2), Table.find("АаА", "аа"))
        assertEquals(listOf(1..2), Table.find("a𐐀", "𐐨"))
        assertEquals(10_000, Table.find(text, "a").size)
        assertTrue(Table.find(text, "").isEmpty())
    }
}
