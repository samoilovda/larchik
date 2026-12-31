package icu.samoilov.archiver.scan

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.math.BigDecimal
import java.util.zip.DeflaterOutputStream
import kotlin.math.min

/** Writes one page at a time. Sizes are in points. [finish] leaves the caller's stream open. */
class PdfWriter(private val out: OutputStream, private val check: () -> Unit = {}) {
    private var position = 0L
    private val offsets = mutableListOf(0L, 0L, 0L)
    private val pages = mutableListOf<Int>()
    private var finished = false

    init { text("%PDF-1.4\n%âãÏÓ\n") }

    private fun bytes(data: ByteArray, start: Int = 0, size: Int = data.size) {
        out.write(data, start, size)
        position += size
    }

    private fun text(value: String) = bytes(value.toByteArray(Charsets.ISO_8859_1))

    private fun begin(id: Int = offsets.size) {
        if (id == offsets.size) offsets.add(position) else offsets[id] = position
        text("$id 0 obj\n")
    }

    private fun page(width: Double, height: Double, w: Int, h: Int, format: String, length: Int, write: () -> Unit) {
        check(!finished)
        require(width.isFinite() && height.isFinite() && width > 0 && height > 0)
        val x = BigDecimal.valueOf(width).stripTrailingZeros().toPlainString()
        val y = BigDecimal.valueOf(height).stripTrailingZeros().toPlainString()
        val image = offsets.size
        begin()
        text("<< /Type /XObject /Subtype /Image /Width $w /Height $h $format /Length $length >>\nstream\n")
        write()
        text("\nendstream\nendobj\n")
        val content = offsets.size
        val draw = "q $x 0 0 $y 0 0 cm /Im Do Q\n"
        begin()
        text("<< /Length ${draw.length} >>\nstream\n${draw}endstream\nendobj\n")
        pages += offsets.size
        begin()
        text("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 $x $y] /Resources << /XObject << /Im $image 0 R >> >> /Contents $content 0 R >>\nendobj\n")
    }

    fun jpeg(data: ByteArray, width: Double, height: Double) {
        fun byte(i: Int) = data[i].toInt() and 255
        fun word(i: Int) = byte(i) * 256 + byte(i + 1)
        require(data.size >= 4 && word(0) == 0xffd8)
        var w = 0
        var h = 0
        var components = 0
        var scan = false
        var scanned = false
        var at = 2
        var start = 0
        val ranges = mutableListOf<IntRange>()
        // Metadata can occur between progressive scans too. Keep the coded scans byte for byte.
        while (true) {
            check()
            if (scan) {
                while (at < data.size && byte(at) != 255) {
                    if (at and 65535 == 0) check()
                    at++
                }
            }
            val marker = at
            require(at < data.size && byte(at) == 255)
            while (at < data.size && byte(at) == 255) at++
            require(at < data.size)
            val code = byte(at++)
            if (scan && (code == 0 || code in 0xd0..0xd7)) continue
            if (code == 0xd9) {
                require(scanned && w > 0 && h > 0)
                ranges += start until at
                break
            }
            require(at <= data.size - 2)
            val length = word(at)
            require(length >= 2 && length <= data.size - at)
            val end = at + length
            if (code in 0xc0..0xc2) {
                require(components == 0 && length >= 8 && byte(at + 2) == 8)
                h = word(at + 3)
                w = word(at + 5)
                components = byte(at + 7)
                require((components == 1 || components == 3) && length == 8 + components * 3)
            }
            val icc = code == 0xe2 && length >= 16 && String(data, at + 2, 12, Charsets.US_ASCII) == "ICC_PROFILE\u0000"
            if (code == 0xfe || code in 0xe1..0xef && code != 0xee && !icc) {
                if (start < marker) ranges += start until marker
                start = end
            }
            scan = code == 0xda
            if (scan) {
                require(components > 0 && length >= 8 && byte(at + 2) in 1..components && length == 6 + 2 * byte(at + 2))
                scanned = true
            }
            at = end
        }
        val colour = if (components == 1) "DeviceGray" else "DeviceRGB"
        val format = "/ColorSpace /$colour /BitsPerComponent 8 /Filter /DCTDecode"
        page(width, height, w, h, format, ranges.sumOf { it.last - it.first + 1 }) {
            for (range in ranges) {
                var i = range.first
                while (i <= range.last) {
                    check()
                    val n = min(65536, range.last - i + 1)
                    bytes(data, i, n)
                    i += n
                }
            }
        }
    }

    /** Rows start on byte boundaries, most significant bit first, 1 is white. */
    fun mono(rows: ByteArray, w: Int, h: Int, width: Double, height: Double) {
        val stride = ((w.toLong() + 7) / 8).toInt()
        require(w > 0 && h > 0 && stride.toLong() * h == rows.size.toLong())
        fun deflate(up: Boolean): ByteArray {
            val buffer = ByteArrayOutputStream()
            val row = ByteArray(stride)
            DeflaterOutputStream(buffer).use { zip ->
                for (y in 0 until h) {
                    check()
                    val at = y * stride
                    if (up) {
                        zip.write(2)
                        for (i in row.indices) row[i] = (rows[at + i] - if (y == 0) 0 else rows[at + i - stride].toInt()).toByte()
                        zip.write(row)
                    } else zip.write(rows, at, stride)
                }
            }
            return buffer.toByteArray()
        }
        val plain = deflate(false)
        val up = deflate(true)
        val params = " /DecodeParms << /Predictor 12 /Colors 1 /BitsPerComponent 1 /Columns $w >>"
        val predict = up.size + params.length < plain.size
        val data = if (predict) up else plain
        val format = "/ColorSpace /DeviceGray /BitsPerComponent 1 /Filter /FlateDecode" + if (predict) params else ""
        page(width, height, w, h, format, data.size) { bytes(data) }
    }

    fun finish() {
        check(!finished && pages.isNotEmpty())
        finished = true
        begin(1)
        text("<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")
        begin(2)
        text("<< /Type /Pages /Count ${pages.size} /Kids [")
        for (id in pages) { check(); text("$id 0 R ") }
        text("] >>\nendobj\n")
        val info = offsets.size
        begin()
        text("<< /Producer (Larchik) >>\nendobj\n")
        val xref = position
        text("xref\n0 ${offsets.size}\n0000000000 65535 f \n")
        for (id in 1 until offsets.size) {
            check()
            require(offsets[id] < 10_000_000_000)
            text("${offsets[id].toString().padStart(10, '0')} 00000 n \n")
        }
        text("trailer\n<< /Size ${offsets.size} /Root 1 0 R /Info $info 0 R >>\nstartxref\n$xref\n%%EOF\n")
        out.flush()
    }
}
