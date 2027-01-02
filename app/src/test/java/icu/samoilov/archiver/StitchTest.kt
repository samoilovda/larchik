package icu.samoilov.archiver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.random.Random

class StitchTest {
    private val wide = Rows.COLUMNS
    private val height = 800
    private val top = 70
    private val bottom = 50

    /** A page of text lines: some rows written on, the rest empty. */
    private fun page(seed: Int, rows: Int = 4000) = Random(seed).let { random ->
        Array(rows) { y -> ByteArray(wide) { if (y % 20 < 12) random.nextInt(256).toByte() else 240.toByte() } }
    }

    /** What the screen shows [at] this place of the page, between bars that stay. */
    private fun screen(page: Array<ByteArray>, at: Int, clock: Int = 0, button: Boolean = false): Rows {
        val bars = page(99, height)
        val marks = ByteArray(height * wide)
        for (y in 0 until height) {
            val row = if (y < top || y >= height - bottom) bars[y] else page[at + y - top]
            row.copyInto(marks, y * wide)
            if (y in 10..24) for (x in 1..3) marks[y * wide + x] = (clock * 50 + x).toByte()
            if (button && y in 620..700) for (x in 27..30) marks[y * wide + x] = 90
        }
        return Rows(height, marks)
    }

    private fun check(from: Int, to: Int, page: Array<ByteArray> = page(1), button: Boolean = false) {
        val seam = seam(screen(page, from, 1, button), screen(page, to, 2, button))
        assertNotNull(seam)
        assertEquals(to - from, seam!!.above - seam.below)
        assert(seam.above in top + to - from until height - bottom) { seam }
    }

    @Test fun findsHowFarThePageWent() { for (step in listOf(3, 40, 333, 600)) check(100, 100 + step) }
    @Test fun aFloatingButtonIsNoHindrance() = check(0, 300, button = true)

    @Test fun nothingInCommon() {
        assertNull(seam(screen(page(1), 0), screen(page(2), 0)))
        assertNull(seam(screen(page(1), 0), screen(page(1), 2000)))
        val empty = Rows(height, ByteArray(height * wide))
        assertNull(seam(empty, screen(page(1), 0)))
    }

    @Test fun theSameScreenTwiceAddsNothing() {
        val seam = seam(screen(page(1), 0, 1), screen(page(1), 0, 2))
        assertEquals(listOf(0 to height / 2, height / 2 to height), pieces(listOf(height, height), listOf(seam)))
        // And the bar at the bottom does not get into the middle when the page goes on after that.
        val next = seam(screen(page(1), 0), screen(page(1), 300))
        val pieces = pieces(List(3) { height }, listOf(seam, next))
        assertEquals(height + 300, pieces.sumOf { it.second - it.first })
        assert(pieces.dropLast(1).all { it.second <= height - bottom }) { pieces }
    }

    @Test fun piecesMakeThePageAgain() {
        val page = page(5)
        for (places in listOf(listOf(0, 400, 900, 1300), listOf(0, 30, 60, 90), listOf(0, 600, 620, 1200))) {
            val screens = places.map { screen(page, it) }
            val pieces = pieces(screens.map { it.height }, screens.zipWithNext { a, b -> seam(a, b) })
            assertEquals(places.last() + height, pieces.sumOf { it.second - it.first })
            // Row by row it is the page, without a gap or a repeat.
            var y = 0
            pieces.forEachIndexed { i, (from, to) -> for (row in from until to) { if (row in top until height - bottom) assertEquals(y - top, places[i] + row - top); y++ } }
        }
    }

    @Test fun oneNewLineIsNoRepeat() {
        fun screen(text: Boolean) = Rows(height, ByteArray(height * wide) { if (text && it / wide in 400..410) (it * 7).toByte() else 0 })
        assertNull(seam(screen(false), screen(true)))
    }

    @Test fun withoutASeamAllOfItStays() = assertEquals(listOf(0 to 10, 0 to 20), pieces(listOf(10, 20), listOf(null)))
}
