package icu.samoilov.archiver

import icu.samoilov.archiver.engine.Docs
import icu.samoilov.archiver.engine.Program
import icu.samoilov.archiver.scan.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Locale

class DocumentPagesTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun moveRotateDeleteAddAndUndo() {
        val first = PageList((1..6).map { DocPage(File("a"), it) })
        val moved = first.move(setOf(4, 1), 3)
        assertEquals(listOf(1, 3, 4, 2, 5, 6), moved.pages.map { it.number })
        val turned = moved.rotate(setOf(0, 3), -90)
        assertEquals(listOf(270, 0, 0, 270, 0, 0), turned.pages.map { it.turn })
        val fewer = turned.remove(setOf(1, 2))
        val more = fewer.add(2, listOf(DocPage(File("b"), 1)))
        assertEquals(listOf(1, 2, 1, 5, 6), more.pages.map { it.number })
        assertEquals(fewer.pages, more.undo().pages)
        assertEquals(turned.pages, more.undo().undo().pages)
        assertEquals(first.pages, more.undo().undo().undo().undo().pages)
        assertFalse(first.move(setOf(0), 0).canUndo)
        assertEquals(first.pages, first.remove(first.pages.indices.toSet()).undo().pages)
    }

    @Test fun lookAppliesOnlyToPhotosAndOnlyWhenAsked() {
        val photo = DocPage(File("photo"))
        val pdf = DocPage(File("book"), 1)
        val list = PageList(listOf(photo, pdf, photo))
        val bright = photo.copy(look = Looks.Bright)
        val one = list.edit(0, bright, false)
        assertNull(one.look)
        assertEquals(photo, one.pages.last())
        val all = one.edit(0, bright, true)
        assertEquals(Looks.Bright, all.look)
        assertEquals(listOf(bright, pdf, bright), all.pages)
        assertNull(all.undo().look)
        assertEquals(one.pages, all.undo().pages)
    }

    @Test fun edgesStayTogetherAndCannotCross() {
        val top = whole.drag(4, .1, .25)
        assertEquals(Corner(0.0, .25), top.tl)
        assertEquals(Corner(1.0, .25), top.tr)
        assertEquals(top, top.drag(4, 0.0, 1.0))
        assertEquals(top, top.rotated(1).rotated(-1))
        assertEquals(whole, top.drag(4, -.1, -2.0))
    }

    @Test fun exifAndEditorTurnsMapCornersBackToTheSource() {
        val p = DocPage(File("photo"))
        val upright = p.sourcePoints(80, 60, 1)
        assertArrayEquals(floatArrayOf(0f, 0f, 80f, 0f, 80f, 60f, 0f, 60f), upright, 0f)
        assertArrayEquals(floatArrayOf(0f, 60f, 0f, 0f, 80f, 0f, 80f, 60f), p.sourcePoints(80, 60, 6), 0f)
        assertArrayEquals(upright, p.rotate(90).sourcePoints(80, 60, 8), 0f)
        assertArrayEquals(floatArrayOf(80f, 0f, 0f, 0f, 0f, 60f, 80f, 60f), p.sourcePoints(80, 60, 2), 0f)
        val cropped = p.copy(frame = whole.drag(4, 0.0, .25))
        assertArrayEquals(floatArrayOf(20f, 0f, 20f, 60f, 80f, 60f, 80f, 0f), cropped.sourcePoints(80, 60, 5), 0f)
    }

    @Test fun outputPreservesPhotosAndCapsResolution() {
        val landscape = paper(8000, 6000, whole)
        assertEquals(SheetSize(3508, 2631), landscape.pixels)
        assertEquals(297 * 72 / 25.4, landscape.width, .001)
        assertEquals(4.0 / 3, landscape.width / landscape.height, .00001)
        assertEquals(SheetSize(600, 840), paper(600, 840, whole).pixels)
        assertEquals(SheetSize(2000, 1000), paper(2000, 2000, whole.drag(4, 0.0, .5)).pixels)
        assertEquals(SheetSize(1700, 2200), pngSize(612, 792))
    }

    @Test fun rememberThePagesBeforeOpeningTheCamera() {
        val file = temp.newFile()
        val page = DocPage(File("фото.jpg"), turn = 90, frame = whole.drag(4, 0.0, .15), look = Looks.White)
        val book = Book(temp.root, File("home"), "", listOf(page), true)
        book.list = book.list.edit(0, page, true)
        book.quality = 92
        book.checkpoint(file, 0) {}
        val (restored, replace) = Book.restore(file) {}
        assertEquals(0, replace)
        assertEquals(book.home, restored.home)
        assertEquals(book.list.pages, restored.list.pages)
        assertEquals(92, restored.quality)
        assertEquals(Looks.White, restored.list.look)
    }

    @Test fun stampsKeepTheirShapeInsideThePage() {
        val initial = Mark.place(.75, 4.0)
        val bigger = initial.resize(2.0)
        val moved = bigger.move(1.0, 2.0).resize(100.0)
        assertEquals(1.0, moved.x + moved.width, .0001)
        assertEquals(1.0, moved.y + moved.height, .0001)
        assertEquals(4.0, moved.width * .75 / moved.height, .0001)
        assertEquals(0, inkAlpha(-1))
        assertEquals(0, inkAlpha(0))
        assertEquals(128, inkAlpha(0x80000000.toInt()))
        assertEquals(255, inkAlpha(0xff001199.toInt()))
    }

    @Test fun turnedPagesAndNoise() {
        val colors = IntArray(6) { it * 0x303030 }
        for ((turn, order) in listOf(90 to listOf(4, 2, 0, 5, 3, 1), 180 to listOf(5, 4, 3, 2, 1, 0), 270 to listOf(1, 3, 5, 0, 2, 4))) {
            val rotated = order.map { colors[it] + 0x030303 }.toIntArray()
            assertTrue(sameRender(colors, rotated, 2, turn))
            assertFalse(sameRender(colors, rotated, 2, 0))
        }
        assertEquals((0 until 60).toSet(), renderIndices(60))
        val sample = renderIndices(620)
        assertEquals(62, sample.size)
        assertTrue(0 in sample && 619 in sample)
        assertTrue(sample.zipWithNext().all { (a, b) -> b - a in 10..11 })
    }

    @Test fun badObjectCanLeaveTheRightNumberOfBlankPages() = runBlocking<Unit> {
        val docs = Docs(Program(File("../build/rust-docs/release/larchik-docs").absoluteFile, temp.root))
        val paint = "0 0 48 48 re f"
        // A negative stream length leaves the square visible in CoreGraphics, but the rebuilt page is blank.
        fun render(file: File): IntArray {
            val pixels = IntArray(64 * 64) { -1 }
            val fill = Regex("""(\d+) (\d+) (\d+) (\d+) re f""")
            for (rect in fill.findAll(file.readText(Charsets.ISO_8859_1))) {
                val (x, y, w, h) = rect.groupValues.drop(1).map(String::toInt)
                for (row in y until y + h) pixels.fill(0, (63 - row) * 64 + x, (63 - row) * 64 + x + w)
            }
            return pixels
        }
        for (streamLength in listOf(paint.length, -1)) {
            val objects = listOf(
                "<< /Type /Catalog /Pages 2 0 R >>",
                "<< /Type /Pages /Count 1 /Kids [3 0 R] >>",
                "<< /Type /Page /Parent 2 0 R /Resources << >> /MediaBox [0 0 64 64] /Contents 4 0 R >>",
                "<< /Length $streamLength >>\nstream\n$paint\nendstream",
            )
            val source = temp.newFile()
            source.writeText(buildString {
                append("%PDF-1.4\n")
                val table = StringBuilder("xref\n0 5\n0000000000 65535 f \n")
                objects.forEachIndexed { i, obj ->
                    table.append("%010d 00000 n \n".format(Locale.ROOT, length))
                    append("${i + 1} 0 obj\n$obj\nendobj\n")
                }
                val start = length
                append(table).append("trailer\n<< /Size 5 /Root 1 0 R >>\nstartxref\n$start\n%%EOF\n")
            })
            val target = temp.root.resolve(source.name + ".pdf")
            docs.build(target, listOf(Docs.Pick(source, 1)))
            assertEquals(docs.info(source).pages, docs.info(target).pages)
            assertEquals(streamLength > 0, sameRender(render(source), render(target), 64, 0))
        }
    }
}
