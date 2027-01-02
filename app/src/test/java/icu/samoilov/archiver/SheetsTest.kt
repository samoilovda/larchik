package icu.samoilov.archiver

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import icu.samoilov.archiver.ui.moved
import org.junit.Assert.*
import org.junit.Test

class SheetsTest {
    @Test fun everyPageStandsOnItsSheet() {
        assertEquals(listOf(listOf(0, 1), listOf(2, null)), sheets(3, Spread.Pairs))
        assertEquals(listOf(listOf(null, 0), listOf(1, 2), listOf(3, null)), sheets(4, Spread.Cover))
        for (spread in Spread.entries) for (count in 1..9) {
            val all = sheets(count, spread)
            assertEquals((0 until count).toList(), all.flatten().filterNotNull())
            for (page in 0 until count) assertTrue("$spread $count $page", page in all[sheetOf(page, spread)])
        }
    }

    @Test fun pagesOfASheetHaveOneHeight() {
        val (one, ratio) = arrange(listOf(100f to 200f))
        assertEquals(listOf(0f to 1f), one)
        assertEquals(2f, ratio, .001f)
        // A small page beside a large one of the same shape takes as much room.
        val (two, both) = arrange(listOf(100f to 200f, 300f to 600f))
        assertEquals(.5f, two[0].second, .001f)
        assertEquals(1f, both, .001f)
        val (cover, alone) = arrange(listOf(null, 100f to 200f))
        assertEquals(.5f, cover[1].first, .001f)
        assertEquals(1f, alone, .001f)
    }

    @Test fun marginsNeverCutWhatIsPrinted() {
        val white = -1
        val page = IntArray(100 * 50) { white }
        fun box(pixels: IntArray) = inked(pixels, 100, 50).let { listOf(it.left, it.top, it.right, it.bottom) }
        assertEquals(listOf(0f, 0f, 1f, 1f), box(page))
        page[10 * 100 + 20] = 0xff000000.toInt()
        page[40 * 100 + 79] = 0xff808080.toInt()
        assertEquals(listOf(.2f, .2f, .8f, .82f), box(page))
        val wide = framed(box(.3f, .3f, .7f, .7f), listOf(box(.1f, 0f, .5f, 1f), box(.5f, 0f, .99f, 1f)))
        assertEquals(listOf(.08f, .28f, 1f, .72f), listOf(wide.left, wide.top, wide.right, wide.bottom).map { Math.round(it * 100) / 100f })
    }

    @Test fun placeOnAPage() {
        for (page in listOf(0, 7, 999_999)) for (down in listOf(0f, .25f, 1f)) {
            val mark = Places.pageMark(page, down)
            assertTrue(mark >= 0)
            assertEquals(page, Places.markPage(mark))
            assertEquals(down, Places.markDown(mark), .001f)
        }
        // What older versions have saved is a page alone.
        assertEquals(42, Places.markPage(42))
        assertEquals(0f, Places.markDown(42), 0f)
    }

    @Test fun paintCoversWholeDots() {
        assertArrayEquals(intArrayOf(1, 2, 4, 5), dots(Rect(.15f, .25f, .31f, .41f), 10, 10))
        assertArrayEquals(intArrayOf(0, 0, 10, 10), dots(Rect(0f, 0f, 1f, 1f), 10, 10))
        assertArrayEquals(intArrayOf(9, 9, 10, 10), dots(Rect(1f, 1f, 1f, 1f), 10, 10))
    }

    @Test fun frameStaysOnThePicture() {
        val old = Rect(.2f, .2f, .8f, .8f)
        val none = BooleanArray(4)
        assertEquals(Rect(.4f, 0f, 1f, .6f), moved(old, none, true, Offset(.9f, -.9f), Offset.Zero).let { r -> Rect(Math.round(r.left * 10) / 10f, r.top, r.right, Math.round(r.bottom * 10) / 10f) })
        assertEquals(.1f, moved(old, booleanArrayOf(true, false, false, false), false, Offset(-.1f, 0f), Offset(.1f, .5f)).left, 0f)
        assertEquals(.77f, moved(old, booleanArrayOf(true, false, false, false), false, Offset(.7f, 0f), Offset(.9f, .5f)).left, .001f)
        val corner = moved(old, booleanArrayOf(false, false, true, true), false, Offset(.1f, .1f), Offset(.9f, .95f))
        assertEquals(Rect(.2f, .2f, .9f, .95f), corner)
    }
}
