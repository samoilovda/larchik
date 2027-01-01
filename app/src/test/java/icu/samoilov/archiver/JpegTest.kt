package icu.samoilov.archiver

import org.junit.Assert.*
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.IOException
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.imageio.stream.MemoryCacheImageOutputStream
import kotlin.random.Random

class JpegTest {
    private fun jpeg(progressive: Boolean = false): ByteArray {
        val image = BufferedImage(45, 32, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until image.height) for (x in 0 until image.width) image.setRGB(x, y, x * 123456 + y * 567)
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val out = ByteArrayOutputStream()
        try {
            MemoryCacheImageOutputStream(out).use {
                writer.output = it
                val params = writer.defaultWriteParam
                if (progressive) params.progressiveMode = ImageWriteParam.MODE_DEFAULT
                writer.write(null, IIOImage(image, null, null), params)
            }
        } finally { writer.dispose() }
        return out.toByteArray()
    }

    private fun ByteArray.at(i: Int) = get(i).toInt() and 255
    private fun ByteArray.marker(code: Int) = (0 until lastIndex).first { at(it) == 255 && at(it + 1) == code }
    private fun ByteArray.insert(index: Int, value: ByteArray) = copyOf(index) + value + copyOfRange(index, size)
    private fun segment(code: Int, data: String): ByteArray {
        val bytes = data.toByteArray()
        val size = bytes.size + 2
        return byteArrayOf(-1, code.toByte(), (size shr 8).toByte(), size.toByte()) + bytes
    }

    private fun clean(data: ByteArray) = ByteArrayOutputStream().also { stripJpeg(data.inputStream(), it) {} }.toByteArray()

    @Test fun keepsImageTablesColourAndAllProgressiveScans() {
        val profile = segment(0xe2, "ICC_PROFILE\u0000\u0001\u0001colour") + segment(0xee, "Adobe1234567")
        val private = segment(0xe1, "Exif\u0000\u0000location") + segment(0xe1, "http://ns.adobe.com/xap/1.0/") +
            segment(0xfe, "comment") + segment(0xe2, "other") + segment(0xed, "IPTC")
        for (progressive in listOf(false, true)) {
            val src = jpeg(progressive)
            assertArrayEquals(src, clean(src))
            val at = src.marker(0xdb)
            val original = src.insert(at, profile)
            val tagged = src.insert(src.size - 2, private).insert(at, profile + private)
            assertArrayEquals(original, clean(tagged + "trailing".toByteArray()))
            assertArrayEquals(src, clean(src.insert(at, private)))
            assertNotNull(ImageIO.read(clean(src.insert(at, private)).inputStream()))
        }
    }

    @Test fun stuffedBytesRestartAndCommentsBetweenScans() {
        val src = jpeg(true)
        val first = src.marker(0xda)
        val next = first + 2 + src.copyOfRange(first + 2, src.size).marker(0xda)
        val bytes = byteArrayOf(-1, 0, -31, -1, -48, 40, -1, -41)
        val image = src.insert(src.size - 2, bytes)
        assertArrayEquals(image, clean(image.insert(next, segment(0xfe, "private"))))
    }

    @Test fun markersAcrossBuffersAndCancellationInsideALargeScan() {
        val src = jpeg()
        val header = segment(0xe1, "x".repeat(65533))
        val data = src.insert(src.size - 2, ByteArray(300000) { 10 })
        assertArrayEquals(data, clean(data.insert(2, header)))
        val output = ByteArrayOutputStream()
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            stripJpeg(data.inputStream(), output) {
                if (output.size() > 70000) throw java.util.concurrent.CancellationException()
            }
        }
        assertTrue(output.size() in 70001 until data.size)
    }

    @Test fun rejectsTruncationAndImpossibleLengths() {
        val src = jpeg()
        for (end in listOf(0, 1, 2, 5, src.marker(0xda), src.size - 2, src.size - 1))
            assertThrows(IOException::class.java) { clean(src.copyOf(end)) }
        for (n in listOf(0, 1, 65535)) assertThrows(IOException::class.java) {
            clean(src.insert(2, byteArrayOf(-1, -31, (n shr 8).toByte(), n.toByte())))
        }
        assertThrows(IOException::class.java) { clean(byteArrayOf(-1, -40, -1, -39)) }
    }

    @Test(timeout = 10000) fun thousandMutationsPreserveImageSegmentsOrFail() {
        val src = jpeg()
        val at = src.marker(0xdb)
        val meta = segment(0xe1, "Exif\u0000\u0000private data") + segment(0xfe, "comment")
        val tagged = src.insert(at, meta)
        val random = Random(19)
        var passed = 0
        repeat(1000) { i ->
            val broken = tagged.clone()
            val index = if (i % 2 == 0) random.nextInt(at, at + meta.size) else random.nextInt(broken.size)
            broken[index] = random.nextInt(256).toByte()
            val result = try { clean(broken) } catch (_: IOException) { return@repeat }
            passed++
            val tail = broken.copyOfRange(at + meta.size, broken.size)
            if (index in at until at + meta.size) {
                assertArrayEquals(tail, result.takeLast(tail.size).toByteArray())
                assertArrayEquals(src.copyOf(at), result.copyOf(at))
            } else {
                val stripped = broken.copyOf(at) + tail
                assertArrayEquals(stripped, result)
            }
        }
        assertTrue(passed > 500)
    }
}
