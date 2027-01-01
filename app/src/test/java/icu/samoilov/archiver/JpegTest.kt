package icu.samoilov.archiver

import org.junit.Assert.*
import org.junit.Test
import java.awt.color.ColorSpace
import java.awt.color.ICC_Profile
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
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
    private fun segment(code: Int, data: String) = segment(code, data.toByteArray())
    private fun segment(code: Int, bytes: ByteArray): ByteArray {
        val size = bytes.size + 2
        return byteArrayOf(-1, code.toByte(), (size shr 8).toByte(), size.toByte()) + bytes
    }

    private fun clean(data: ByteArray) = ByteArrayOutputStream().also { stripJpeg(data.inputStream(), it) {} }.toByteArray()

    private fun profile() = ICC_Profile.getInstance(ColorSpace.CS_LINEAR_RGB).data.apply {
        fill(0, 4, 8)
        fill(0, 40, 64)
        fill(0, 80, 128)
    }
    private fun part(bytes: ByteArray, index: Int = 1, total: Int = 1) =
        segment(0xe2, "ICC_PROFILE\u0000".toByteArray() + byteArrayOf(index.toByte(), total.toByte()) + bytes)

    @Test fun keepsDensityWithoutEitherKindOfThumbnail() {
        val src = jpeg()
        val jfif = src.marker(0xe0)
        val plain = src.clone().apply {
            this[jfif + 11] = 1
            this[jfif + 12] = 1
            this[jfif + 13] = 44
            this[jfif + 15] = 72
        }
        val thumb = plain.copyOfRange(jfif + 4, jfif + 18).apply { this[12] = 1; this[13] = 1 } + byteArrayOf(1, 2, 3)
        val extra = segment(0xe0, "JFXX\u0000\u0010Exif") + segment(0xe0, "private")
        val data = src.copyOf(jfif) + segment(0xe0, thumb) + extra + src.copyOfRange(jfif + 18, src.size)
        assertArrayEquals(plain, clean(data))
        assertArrayEquals(src, clean(src.insert(src.size - 2, extra)))
    }

    @Test fun rebuildsSplitProfilesWithoutDeviceTagsHeaderIdsOrUnreferencedBytes() {
        val bytes = profile()
        val old = ByteBuffer.wrap(bytes)
        val count = old.getInt(128)
        val extra = listOf("dmnd", "dmdd", "meta", "vcgt", "calt", "targ", "priv", "test")
        val start = 132 + count * 12
        val shift = 12 * extra.size
        val secret = "text\u0000\u0000\u0000\u0000private\u0000".toByteArray()
        val data = ByteBuffer.allocate(bytes.size + shift + secret.size + 4)
        data.put(bytes, 0, 128).putInt(count + extra.size)
        data.putInt(0, data.capacity())
        for (i in 0 until count) {
            val at = 132 + i * 12
            data.putInt(old.getInt(at)).putInt(old.getInt(at + 4) + shift).putInt(old.getInt(at + 8))
        }
        for (tag in extra) data.put(tag.toByteArray()).putInt(bytes.size + shift).putInt(secret.size)
        data.put(bytes, start, bytes.size - start).put(secret).putInt(123456)
        for (range in listOf(48..63, 80..99)) for (i in range) data.put(i, 42)
        val src = jpeg(true)
        val split = part(data.array().copyOfRange(100, data.capacity()), 2, 2) + part(data.array().copyOf(100), 1, 2)
        val result = clean(src.insert(src.marker(0xdb), split))
        val at = result.marker(0xe2) + 18
        assertEquals(1, result.at(at - 2))
        assertEquals(1, result.at(at - 1))
        val size = ByteBuffer.wrap(result).getInt(at)
        val safe = result.copyOfRange(at, at + size)
        for (range in listOf(48..63, 80..99)) for (i in range) assertEquals(0, safe.at(i))
        assertFalse(safe.decodeToString().contains("private"))
        assertTrue(size <= bytes.size)
        for (tag in extra) assertFalse(safe.decodeToString().contains(tag))
        val kept = ICC_Profile.getInstance(safe)
        for (tag in listOf(ICC_Profile.icSigRedColorantTag, ICC_Profile.icSigGreenTRCTag, ICC_Profile.icSigMediaWhitePointTag))
            assertArrayEquals(ICC_Profile.getInstance(bytes).getData(tag), kept.getData(tag))
        assertNotNull(ImageIO.read(result.inputStream()))
        assertArrayEquals(result, clean(result))
    }

    @Test fun stripsActualDeviceDescriptionsAndKeepsSharedCurves() {
        val src = jpeg()
        val bytes = ICC_Profile.getInstance(ColorSpace.CS_sRGB).data
        val old = ByteBuffer.wrap(bytes)
        val tags = (0 until old.getInt(128)).associate { i ->
            val at = 132 + i * 12
            String(bytes, at, 4) to at
        }
        val red = old.getInt(tags.getValue("rTRC") + 4)
        for (name in listOf("gTRC", "bTRC")) old.putInt(tags.getValue(name) + 4, red)
        val result = clean(src.insert(src.marker(0xdb), part(bytes)))
        val at = result.marker(0xe2) + 18
        val size = ByteBuffer.wrap(result).getInt(at)
        assertTrue(size < bytes.size)
        val kept = ICC_Profile.getInstance(result.copyOfRange(at, at + size))
        assertNull(kept.getData(ICC_Profile.icSigDeviceMfgDescTag))
        assertNull(kept.getData(ICC_Profile.icSigDeviceModelDescTag))
        assertArrayEquals(kept.getData(ICC_Profile.icSigRedTRCTag), kept.getData(ICC_Profile.icSigBlueTRCTag))
    }

    @Test fun largeColourTableStillSpansTwoNumberedSegments() {
        val bytes = profile()
        val curve = ByteBuffer.allocate(12 + 24000).put("curv".toByteArray()).putInt(0).putInt(12000)
        repeat(12000) { curve.putShort((it * 65535 / 11999).toShort()) }
        val table = ByteBuffer.allocate(bytes.size + 3 * curve.capacity()).put(bytes)
        table.putInt(0, table.capacity())
        for (i in 0 until table.getInt(128)) {
            val at = 132 + 12 * i
            if (String(bytes, at + 1, 3) == "TRC") {
                table.putInt(at + 4, table.position()).putInt(at + 8, curve.capacity())
                table.put(curve.array())
            }
        }
        val data = table.array()
        val parts = part(data.copyOf(40000), 1, 2) + part(data.copyOfRange(40000, data.size), 2, 2)
        val src = jpeg()
        val result = clean(src.insert(src.marker(0xdb), parts))
        val first = result.marker(0xe2)
        val second = first + 2 + 256 * result.at(first + 2) + result.at(first + 3)
        assertEquals(1, result.at(first + 16))
        assertEquals(2, result.at(first + 17))
        assertEquals(2, result.at(second + 16))
        assertEquals(2, result.at(second + 17))
        assertArrayEquals(result, clean(result))
        assertNotNull(ImageIO.read(result.inputStream()))
    }

    @Test fun unparseableColourNeedsRecompression() {
        val src = jpeg()
        val bytes = profile()
        for (invalid in listOf(part("colour".toByteArray()), part(bytes, 1, 2), part(bytes) + part(bytes),
            part(bytes.clone().apply { this[36] = 0 }),
            part(bytes.clone().apply { ByteBuffer.wrap(this).run { putInt(getInt(136) + 8, Int.MAX_VALUE) } }), part(bytes.clone().apply { ByteBuffer.wrap(this).putInt(136, Int.MAX_VALUE) }))) {
            assertThrows(BadProfile::class.java) { clean(src.insert(src.marker(0xdb), invalid)) }
        }
    }

    @Test fun keepsImageTablesColourAndAllProgressiveScans() {
        val profile = part(profile()) + segment(0xee, "Adobe1234567")
        val private = segment(0xe1, "Exif\u0000\u0000location") + segment(0xe1, "http://ns.adobe.com/xap/1.0/") +
            segment(0xfe, "comment") + segment(0xe2, "other") + segment(0xed, "IPTC")
        for (progressive in listOf(false, true)) {
            val src = jpeg(progressive)
            assertArrayEquals(src, clean(src))
            val at = src.marker(0xdb)
            val original = clean(src.insert(at, profile))
            assertArrayEquals(original, clean(original))
            val tagged = src.insert(src.size - 2, private).insert(at, profile + private)
            assertArrayEquals(original, clean(tagged + "trailing".toByteArray()))
            assertArrayEquals(src, clean(src.insert(at, private)))
            assertNotNull(ImageIO.read(clean(src.insert(at, private)).inputStream()))
        }
    }

    @Test fun wordsOfAProfileGoAndItsColoursStay() {
        val src = jpeg()
        val before = ICC_Profile.getInstance(profile())
        fun words(data: ByteArray) = data.count { it in 97..122 }
        assertTrue(words(before.getData(ICC_Profile.icSigProfileDescriptionTag).drop(12).toByteArray()) > 2)
        val result = clean(src.insert(src.marker(0xdb), part(profile())))
        val at = result.marker(0xe2)
        val size = (result[at + 2].toInt() and 255 shl 8) + (result[at + 3].toInt() and 255)
        val after = ICC_Profile.getInstance(result.copyOfRange(at + 18, at + 2 + size))
        assertEquals(0, words(after.getData(ICC_Profile.icSigProfileDescriptionTag).drop(28).toByteArray()))
        for (tag in listOf(ICC_Profile.icSigRedColorantTag, ICC_Profile.icSigGreenTRCTag)) assertArrayEquals(before.getData(tag), after.getData(tag))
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
                val jfif = src.marker(0xe0)
                val header = when {
                    index in jfif + 4..jfif + 8 && broken[index] != src[index] -> src.copyOf(jfif)
                    index in jfif + 9..jfif + 10 || index in jfif + 16..jfif + 17 -> src.copyOf(at)
                    index == jfif + 11 && broken.at(index) > 2 -> src.copyOf(at)
                    else -> broken.copyOf(at)
                }
                val mark = index - at - meta.size
                val image = if (mark > 0 && tail.at(mark - 1) == 255 && tail.at(mark) == 0xe0) {
                    val length = tail.at(mark + 1) * 256 + tail.at(mark + 2)
                    tail.copyOf(mark - 1) + tail.copyOfRange(mark + 1 + length, tail.size)
                } else tail
                assertArrayEquals(header + image, result)
            }
        }
        assertTrue(passed > 500)
    }
}
