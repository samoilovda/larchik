package icu.samoilov.archiver

import icu.samoilov.archiver.engine.ArchiveError
import icu.samoilov.archiver.engine.Docs
import icu.samoilov.archiver.engine.PasswordNeeded
import icu.samoilov.archiver.engine.Program
import icu.samoilov.archiver.engine.Step
import icu.samoilov.archiver.scan.PdfWriter
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO
import java.util.zip.InflaterInputStream

class DocsTest {
    @get:Rule val folder = TemporaryFolder()
    private val docs by lazy { Docs(Program(File("../build/rust-docs/release/larchik-docs").absoluteFile, folder.root)) }
    private val book = File("../tests/docs/samples/book.pdf")

    @Test fun pickRepeatTurnAndStamp() = runBlocking<Unit> {
        val source = book.copyTo(folder.root.resolve("Книга\tи \\ тетрадь\n.pdf"))
        val info = docs.info(source)
        assertTrue(info.outline)
        assertFalse(info.signed || info.attachments || info.form)
        val first = info.pages.first()
        val target = folder.root.resolve("result.pdf")
        val steps = mutableListOf<Step>()
        docs.build(target, listOf(Docs.Pick(source, 7), Docs.Pick(source, 1, 90), Docs.Pick(source, 7)), steps::add)
        assertEquals(Step(100, 3, 3), steps.last())
        assertTrue(target.length() < source.length())
        val pages = docs.info(target).pages
        assertEquals(listOf(first, Docs.Page(first.height, first.width, 90), first), pages)
        val ink = folder.newFile("штамп\t\\").apply { writeBytes("RGBA 1 1\n".toByteArray() + byteArrayOf(-1, 0, 0, -128)) }
        val stamped = folder.root.resolve("stamped.pdf")
        docs.stamp(target, stamped, listOf(Docs.Stamp(2, .1, .2, .2, .3, ink)))
        assertEquals(pages, docs.info(stamped).pages)
        assertTrue(stamped.readText(Charsets.ISO_8859_1).contains("/SMask"))
    }

    @Test fun cancelDuringBuild() = runBlocking<Unit> {
        val target = folder.root.resolve("unfinished.pdf")
        val source = File("../tests/docs/samples/long.pdf")
        val job = launch {
            docs.build(target, (1..620).map { Docs.Pick(source, it) }) { cancel() }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertFalse(target.exists())
    }

    @Test fun noPartialOrOverwrite() {
        val target = folder.root.resolve("result.pdf")
        assertThrows(ArchiveError::class.java) { runBlocking { docs.build(target, listOf(Docs.Pick(book, 0))) } }
        assertFalse(target.exists())
        target.writeBytes(byteArrayOf(5))
        assertThrows(ArchiveError::class.java) { runBlocking { docs.build(target, listOf(Docs.Pick(book, 1))) } }
        assertArrayEquals(byteArrayOf(5), target.readBytes())
        for (name in listOf("rc4", "aes")) {
            val file = File("../build/docs-formats/$name.pdf")
            assertThrows(PasswordNeeded::class.java) { runBlocking { docs.info(file) } }
        }
    }

    private fun jpeg(type: Int) = ByteArrayOutputStream().also {
        assertTrue(ImageIO.write(BufferedImage(7, 11, type), "jpeg", it))
    }.toByteArray()

    @Test fun stripsPrivateSegmentsWithoutReencoding() = runBlocking<Unit> {
        val original = jpeg(BufferedImage.TYPE_INT_RGB)
        fun segment(code: Int, value: String) = byteArrayOf(-1, code.toByte(), 0, (value.length + 2).toByte()) + value.toByteArray()
        val keep = segment(0xe2, "ICC_PROFILE\u0000\u0001\u0001icc") + segment(0xee, "Adobe\u0000\u0000\u0000\u0000\u0000\u0000\u0001")
        val drop = listOf(0xe1, 0xe2, 0xe3, 0xed, 0xfe).fold(byteArrayOf()) { all, code -> all + segment(code, "private") }
        val start = original.copyOf(2)
        val end = original.copyOfRange(2, original.size)
        val file = folder.newFile()
        file.outputStream().use {
            val pdf = PdfWriter(it)
            pdf.jpeg(start + keep + drop + end.copyOf(end.size - 2) + drop + end.takeLast(2).toByteArray() + drop, 140.5, 220.0)
            assertTrue(file.length() > original.size)
            pdf.jpeg(jpeg(BufferedImage.TYPE_BYTE_GRAY), 80.0, 90.0)
            pdf.mono(byteArrayOf(-1, 0, -86, 0), 9, 2, 45.0, 10.0)
            pdf.finish()
        }
        val text = file.readText(Charsets.ISO_8859_1)
        assertFalse("private" in text)
        assertTrue(String(start + keep + end, Charsets.ISO_8859_1) in text)
        assertTrue("/Width 7 /Height 11 /ColorSpace /DeviceRGB" in text)
        assertTrue("/Width 7 /Height 11 /ColorSpace /DeviceGray" in text)
        assertEquals(listOf(Docs.Page(140.5, 220.0, 0), Docs.Page(80.0, 90.0, 0), Docs.Page(45.0, 10.0, 0)), docs.info(file).pages)
    }

    @Test fun rejectsCmykAndBrokenJpeg() {
        val data = jpeg(BufferedImage.TYPE_INT_RGB)
        val sof = data.indices.first { data[it].toInt() == -1 && data[it + 1] == 0xc0.toByte() }
        val cmyk = data.copyOfRange(0, sof + 19) + byteArrayOf(4, 17, 0) + data.copyOfRange(sof + 19, data.size)
        cmyk[sof + 3] = 20
        cmyk[sof + 9] = 4
        for (bad in listOf(cmyk, data.copyOf(16), data.copyOf(data.size - 1))) {
            assertThrows(IllegalArgumentException::class.java) { PdfWriter(ByteArrayOutputStream()).jpeg(bad, 1.0, 1.0) }
        }
    }

    @Test fun monoKeepsPackedPixels() {
        for (pattern in listOf(false, true)) {
            val rows = ByteArray(200 * 128) { if (pattern) ((it % 128 * 97) + it / 128).toByte() else -1 }
            val buffer = ByteArrayOutputStream()
            val pdf = PdfWriter(buffer)
            pdf.mono(rows, 1024, 200, 512.0, 100.0)
            pdf.finish()
            val text = buffer.toString("ISO-8859-1")
            val start = text.indexOf("stream\n") + 7
            val decoded = InflaterInputStream(buffer.toByteArray().inputStream(start, buffer.size() - start)).readBytes()
            if ("/Predictor 12" in text) {
                val pixels = ByteArray(rows.size)
                for (y in 0 until 200) {
                    assertEquals(2, decoded[y * 129].toInt())
                    for (x in 0 until 128) {
                        val i = y * 128 + x
                        pixels[i] = (decoded[y * 129 + 1 + x] + if (y == 0) 0 else pixels[i - 128].toInt()).toByte()
                    }
                }
                assertArrayEquals(rows, pixels)
            } else assertArrayEquals(rows, decoded)
        }
    }

    private fun drawing(name: String, body: String, size: String = """width="40" height="20"""") =
        folder.root.resolve(name).apply { writeText("""<svg xmlns="http://www.w3.org/2000/svg" $size>$body</svg>""") }

    @Test fun svgAndSvgzBecomePictures() = runBlocking<Unit> {
        val plain = drawing("Рисунок 1.svg", """<rect width="40" height="20" fill="red"/>""")
        val packed = folder.root.resolve("a.SVGZ")
        java.util.zip.GZIPOutputStream(packed.outputStream()).use { it.write(plain.readBytes()) }
        for (source in listOf(plain, packed)) {
            assertTrue(Preview.isDrawing(source.name) && Preview.isViewable(source.name) && !Preview.isPicture(source.name) && Preview.shows(source.name))
            val target = folder.root.resolve(source.name + ".png")
            docs.svg(source, target, 200)
            val picture = ImageIO.read(target)
            assertEquals(200 to 100, picture.width to picture.height)
            assertEquals(0xFFFF0000.toInt(), picture.getRGB(100, 50))
        }
    }

    @Test fun damagedSvgLeavesNothing() {
        val target = folder.root.resolve("no.png")
        val error = assertThrows(ArchiveError::class.java) { runBlocking { docs.svg(drawing("bad.svg", "<rect"), target, 100) } }
        assertEquals("The SVG is damaged or unsupported.", error.message)
        assertFalse(target.exists())
    }

    @Test fun cancelStopsDrawing() = runBlocking<Unit> {
        // Every filter of this size takes seconds.
        val slow = drawing("slow.svg", """<filter id="f" x="0" y="0" width="1" height="1"><feTurbulence numOctaves="9" baseFrequency="1"/></filter>""" +
            """<rect width="100" height="100" filter="url(#f)"/>""".repeat(200), """width="100" height="100"""")
        val target = folder.root.resolve("slow.png")
        val started = System.nanoTime()
        assertNull(kotlinx.coroutines.withTimeoutOrNull(1000) { docs.svg(slow, target, 4096) })
        assertTrue(System.nanoTime() - started < 10_000_000_000)
        assertFalse(target.exists())
    }
}
