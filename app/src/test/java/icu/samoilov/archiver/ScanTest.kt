package icu.samoilov.archiver

import icu.samoilov.archiver.scan.Corner
import icu.samoilov.archiver.scan.Looks
import icu.samoilov.archiver.scan.Quad
import icu.samoilov.archiver.scan.SheetSize
import icu.samoilov.archiver.scan.findSheet
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class ScanTest {
    private val sheet = Quad(Corner(.18, .08), Corner(.86, .16), Corner(.78, .93), Corner(.09, .81))

    @Test fun convexClockwiseAndInside() {
        assertTrue(sheet.valid())
        assertFalse(sheet.copy(tr = sheet.bl, bl = sheet.tr).valid())
        assertFalse(sheet.copy(tr = sheet.tl).valid())
        assertFalse(sheet.copy(tl = Corner(.7, .7)).valid())
        assertFalse(sheet.copy(tl = Corner(-.1, .4)).valid())
        assertFalse(sheet.copy(tl = Corner(Double.NaN, .3)).valid())
        assertEquals(1, sheet.hit(260.0, 62.0, 6.0, 300, 400))
        assertNull(sheet.hit(260.0, 62.0, 1.0, 300, 400))
        val rotated = sheet.rotated(1)
        assertEquals(1 - sheet.bl.y, rotated.tl.x, 1e-8)
        assertEquals(sheet.bl.x, rotated.tl.y, 1e-8)
        assertEquals(sheet, sheet.rotated(4))
        assertTrue(sheet.rotated(-1).valid())
    }

    @Test fun paperUsesPixelsAndBothOrientations() {
        val page = Quad(Corner(.0, .0), Corner(1.0, .0), Corner(1.0, 1.0), Corner(.0, 1.0))
        assertEquals(SheetSize(210, 297), page.size(215, 297))
        assertEquals(SheetSize(297, 210), page.size(297, 206))
        assertEquals(SheetSize(850, 1100), page.size(865, 1100))
        assertEquals(SheetSize(1100, 850), page.size(1100, 845))
        assertEquals(SheetSize(100, 170), page.size(100, 170))
        val tilted = sheet.size(300, 400)
        assertTrue(tilted.height > 305 && tilted.width > 200)
    }

    private fun picture(dark: Boolean = false, pattern: Boolean = false, shadow: Boolean = false, shift: Double = 0.0) =
        ByteArray(300 * 400) {
            val x = it % 300
            val y = it / 300
            val inside = (0..3).all { i ->
                val a = sheet.corners[i]
                val b = sheet.corners[(i + 1) % 4]
                (b.x - a.x) * (y / 400.0 - a.y) > (b.y - a.y) * (x / 300.0 - a.x + shift)
            }
            val table = if (pattern && (x / 11 + y / 9) % 2 == 0) 126 else 42
            val paper = if (x in 92..180 && y in 100..270 && y % 20 < 3) 20 else 239
            val value = (if (inside) paper else table) - if (shadow) x * 100 / 300 else 0
            (if (dark) 255 - value else value).coerceIn(0, 255).toByte()
        }

    @Test fun tiltShadowPatternAndDarkPaper() {
        for (image in listOf(picture(), picture(shadow = true), picture(pattern = true), picture(dark = true), picture(pattern = true, shadow = true))) {
            val found = findSheet(image, 300, 400)
            assertNotNull(found)
            for ((a, b) in sheet.corners.zip(found!!.corners)) {
                assertEquals(a.x, b.x, .04)
                assertEquals(a.y, b.y, .04)
            }
        }
    }

    @Test fun incompleteOrUncertain() {
        assertNull(findSheet(picture(shift = .2), 300, 400))
        assertNull(findSheet(ByteArray(120000) { 120 }, 300, 400))
        assertNull(findSheet(ByteArray(120000) { (it % 300 / 2).toByte() }, 300, 400))
        assertNull(findSheet(ByteArray(120000) { if ((it % 300 / 20 + it / 6000) % 2 == 1) -1 else 0 }, 300, 400))
    }

    @Test fun shadowAndInk() {
        val source = IntArray(200 * 100) { i -> -0x1000000 or ((110 + i % 200 / 2) * 0x10101) }
        for (x in 30..160) source[50 * 200 + x] = 0xff800a10.toInt()
        source[2005] = 0xff000000.toInt()
        val white = source.clone().also { Looks.White.apply(it, 200, 100) }
        assertTrue(abs((white[20] and 255) - (white[190] and 255)) < 5)
        assertTrue((white[20] and 255) > 245)
        assertTrue((white[10100] shr 16 and 255) > 170 && (white[10100] and 255) < 50)
        val mono = source.clone().also { Looks.BlackWhite.apply(it, 200, 100) }
        assertEquals(131, mono.count { it == 0xff000000.toInt() })
        assertEquals(-1, mono[2005])
        val bright = source.clone().also { Looks.Bright.apply(it, 200, 100) }
        assertTrue((bright[10100] shr 16 and 255) > 128)
        for (look in Looks.entries) {
            val expected = source.clone().also { look.apply(it, 200, 100) }
            val result = IntArray(source.size)
            look.rows(200, 100, { y, row -> source.copyInto(row, 0, y * 200, y * 200 + 200) },
                { y, row -> row.copyInto(result, y * 200) })
            assertArrayEquals(expected, result)
        }
    }

    @Test fun fullSizeRows() {
        for (look in Looks.entries) {
            var rows = 0
            look.rows(2480, 3508, { _, row -> row.fill(0xffaaaaaa.toInt()) }, { y, row ->
                assertEquals(rows++, y)
                assertTrue((row[1200] and 255) > 170)
            })
            assertEquals(3508, rows)
        }
    }
}
