package icu.samoilov.archiver

import icu.samoilov.archiver.engine.sweep
import icu.samoilov.archiver.engine.ArchiveError
import icu.samoilov.archiver.engine.Docs
import icu.samoilov.archiver.engine.Program
import icu.samoilov.archiver.scan.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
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

    @Test fun onlyAcceptedScanChangesSurviveRestart() {
        val dir = temp.newFolder()
        val b = Book(dir, File("home"), "", emptyList(), true)
        val first = DocPage(dir.resolve("first.jpg"), look = Looks.White)
        val second = DocPage(dir.resolve("second.jpg"))
        fun accept(next: PageList) {
            b.commit(dir.resolve("part"), next) {}
            b.list = next
            val saved = Book.draft(temp.root) {}!!
            assertEquals(next.pages, saved.list.pages)
            assertEquals(next.look, saved.list.look)
            assertEquals(dir, saved.dir)
        }
        accept(b.list.edit(0, first, false))
        accept(b.list.edit(1, second, false))
        accept(b.list.move(setOf(1), 0))
        accept(b.list.edit(0, second.rotate(90).copy(look = Looks.Bright), true))
        accept(b.list.remove(setOf(1)))
        accept(b.list.undo())
        b.checkpoint(dir.resolve("camera"), 1) {}
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            b.commit(dir.resolve("part"), b.list.undo()) { throw kotlinx.coroutines.CancellationException() }
        }
        assertEquals(b.list.pages, Book.draft(temp.root) {}!!.list.pages)
        assertTrue(dir.renameTo(temp.root.resolve("discarded.part")))
        assertNull(Book.draft(temp.root) {})
    }

    @Test fun startupDropsUnconfirmedShotsExceptThePendingCamera() {
        fun shot(name: String): Book {
            val dir = temp.newFolder(name)
            val b = Book(dir, temp.root, "", emptyList(), true)
            b.checkpoint(dir.resolve("camera"), -1) {}
            dir.resolve("camera.jpg").writeBytes(byteArrayOf(1))
            return b
        }
        val draft = shot("draft")
        val page = DocPage(draft.dir.resolve("camera.jpg"))
        draft.commit(draft.dir.resolve("part"), PageList(listOf(page))) {}
        val lost = shot("lost")
        val pending = shot("pending")
        val other = shot("other")
        val part = shot("discarded.part")
        val found = Book.draft(temp.root, "pending/camera", { it.sweep() }) {}
        assertEquals(listOf(page), found?.list?.pages)
        assertTrue(page.file.exists())
        assertFalse(lost.dir.exists())
        assertFalse(other.dir.exists())
        assertTrue(part.dir.exists())
        assertTrue(pending.dir.resolve("camera.jpg").exists())
        assertEquals(-1, Book.restore(pending.dir.resolve("camera")) {}.second)
    }

    @Test fun startupClearsRejectedShotsInsideADraft() {
        val dir = temp.newFolder("draft")
        val b = Book(dir, temp.root, "", emptyList(), true)
        fun shot(name: String): DocPage {
            b.checkpoint(dir.resolve(name), -1) {}
            return DocPage(dir.resolve("$name.jpg").apply { writeText(name) })
        }
        val first = shot("first")
        val imported = DocPage(temp.newFile("outside.jpg"))
        b.list = PageList(listOf(first, imported))
        b.commit(dir.resolve("part"), b.list) {}
        b.editing = 2
        b.shot = shot("rejected")
        assertFalse(b.back())
        val left = dir.resolve("left.jpg").apply { writeText("left") }
        b.checkpoint(dir.resolve("cancelled"), -1) {}
        val pending = shot("pending")
        val found = Book.draft(temp.root, "draft/pending", { it.sweep() }) {}
        assertEquals(b.list.pages, found?.list?.pages)
        assertFalse(dir.resolve("rejected.jpg").exists())
        assertFalse(dir.resolve("rejected").exists())
        assertFalse(left.exists())
        assertFalse(dir.resolve("cancelled").exists())
        assertEquals("first", first.file.readText())
        assertTrue(imported.file.exists())
        assertEquals("pending", pending.file.readText())
        assertEquals(b.list.pages, Book.restore(dir.resolve("pending")) {}.first.list.pages)
        assertEquals(b.list.pages, Book.draft(temp.root) {}!!.list.pages)
    }

    @Test fun cancellingARetakeKeepsTheAcceptedPageAndUndoHistory() {
        val b = Book(temp.root, temp.root, "", emptyList(), true)
        val first = DocPage(File("first"))
        b.list = b.list.edit(0, first, false)
        b.editing = 0
        b.shot = DocPage(File("second"))
        assertFalse(b.back())
        assertNull(b.shot)
        assertEquals(listOf(first), b.list.pages)
        assertTrue(b.list.undo().pages.isEmpty())
    }

    @Test fun backStepsThroughEditorAndGrid() {
        val b = Book(temp.root, temp.root, "", listOf(DocPage(File("a")), DocPage(File("b"))), true)
        b.editing = 0
        assertFalse(b.back())
        assertNull(b.editing)
        assertFalse(b.dropping)
        assertFalse(b.back())
        assertTrue(b.dropping)
        assertEquals(2, b.list.pages.size)
        val pdf = Book(temp.root, temp.root, "", listOf(DocPage(File("pdf"), 1)), false)
        assertTrue(pdf.back())
        pdf.list = pdf.list.rotate(setOf(0), 90)
        assertFalse(pdf.back())
        assertTrue(pdf.dropping)
    }

    @Test fun editorCopiesTheOpenPdfWithoutMovingTheViewerPosition() = runBlocking<Unit> {
        val file = temp.newFile()
        val photo = kotlin.random.Random(1).nextBytes(600_000)
        fun write(pixel: Byte) = file.outputStream().use {
            val pdf = PdfWriter(it)
            pdf.mono(byteArrayOf(pixel), 8, 1, 200.0, 300.0)
            pdf.mono(photo, 2400, 2000, 300.0, 250.0)
            pdf.finish()
        }
        write(1)
        val original = file.readBytes()
        val time = Files.getLastModifiedTime(file.toPath())
        file.inputStream().use { viewer ->
            viewer.channel.position(123)
            assertTrue(file.renameTo(temp.root.resolve("old.pdf")))
            write(2)
            Files.setLastModifiedTime(file.toPath(), time)
            assertEquals(time, Files.getLastModifiedTime(file.toPath()))
            assertEquals(viewer.channel.size(), file.length())
            val copy = Storage.copyFiles(temp.root.resolve("private"), Storage.Delivery(listOf("0.pdf"), null, emptyList())) {
                viewer.channel.pdfInput()
            }.single()
            assertArrayEquals(original, copy.readBytes())
            assertFalse(Disk.same(file, copy))
            assertEquals(123L, viewer.channel.position())
        }
    }

    @Test fun pdfReadsStayWithTheOpenFileAndRejectChangesBeforeAndDuringUse() {
        val file = temp.newFile()
        file.writeText("first")
        val stamp = file.stamp()
        file.inputStream().use { viewer ->
            val old = temp.root.resolve("old.pdf")
            assertTrue(file.renameTo(old))
            file.writeText("other")
            Files.setLastModifiedTime(file.toPath(), stamp.modified)
            assertEquals(stamp, file.stamp())
            fun unchanged() = old.stamp() == stamp
            viewer.readPdf(::unchanged, "") { fd -> assertSame(viewer.fd, fd) }
            assertThrows(ArchiveError::class.java) {
                viewer.readPdf(::unchanged, "") {
                    Files.setLastModifiedTime(old.toPath(), java.nio.file.attribute.FileTime.fromMillis(0))
                }
            }
            old.appendText("!")
            Files.setLastModifiedTime(old.toPath(), stamp.modified)
            assertThrows(ArchiveError::class.java) {
                viewer.readPdf(::unchanged, "") { fail() }
            }
        }
    }

    @Test fun replacingAPdfDoesNotChangeThePagesBeingSigned() = runBlocking<Unit> {
        val source = temp.newFile()
        fun write(count: Int, pixel: Byte) {
            source.outputStream().use {
                val pdf = PdfWriter(it)
                repeat(count) { pdf.mono(byteArrayOf(pixel), 8, 1, 200.0, 300.0) }
                pdf.finish()
            }
        }
        write(5, 1)
        val copy = Storage.copyFiles(temp.root.resolve("private"), Storage.Delivery(listOf("0.pdf"), null, emptyList())) {
            source.inputStream()
        }.single()
        val docs = Docs(Program(File("../build/rust-docs/release/larchik-docs").absoluteFile, temp.root))
        val b = Book(temp.root, temp.root, "", List(5) { DocPage(copy, it + 1) }, false, true)
        b.info[copy] = docs.info(copy)
        assertTrue(Disk.same(source, copy))
        write(5, 2)
        assertEquals(source.length(), copy.length())
        assertEquals(docs.info(source), b.info[copy])
        assertFalse(Disk.same(source, copy))
        write(1, 1)
        assertFalse(Disk.same(source, copy))
        assertNotNull(b.page(4))
        assertNull(b.page(5))
        assertNull(b.page(-1))
        b.list = PageList(listOf(DocPage(source, 1)))
        b.info[source] = docs.info(source)
        assertNull(b.page(4))
    }

    @Test fun stampMustChangeOnlyItsOwnRectangle() {
        val page = IntArray(800) { -1 }
        val stamp = Mark(.25, .25, .5, .5)
        val signed = page.clone().apply { this[5 * 40 + 10] = 0; this[14 * 40 + 29] = 0 }
        assertTrue(sameStamp(page, signed, 40, stamp) {})
        assertFalse(sameStamp(page, page, 40, stamp) {})
        for (i in listOf(9, 5 * 40 + 9, 14 * 40 + 30, 15 * 40 + 10))
            assertFalse(sameStamp(page, signed.clone().apply { this[i]-- }, 40, stamp) {})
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
