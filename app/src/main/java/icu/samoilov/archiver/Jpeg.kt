package icu.samoilov.archiver

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

private val jfif = "JFIF\u0000".toByteArray()
private val adobe = "Adobe".toByteArray()

/** Remove metadata between scans too. Stuffed FFs and restart markers belong to the scan. */
internal fun stripJpeg(input: InputStream, out: OutputStream, cancel: () -> Unit) {
    val buffer = ByteArray(65536)
    var at = 0
    var end = 0
    fun fill() {
        if (at < end) return
        cancel()
        at = 0
        end = input.read(buffer)
        if (end <= 0) throw IOException()
    }
    fun read(): Int { fill(); return buffer[at++].toInt() and 255 }
    fun word() = read() * 256 + read()
    fun valid(ok: Boolean) { if (!ok) throw IOException() }
    valid(word() == 0xffd8)
    out.write(0xff)
    out.write(0xd8)
    val segment = ByteArray(65533)
    val profile = JpegProfile()
    var density = false
    var scan = false
    var image = false
    var components = 0
    while (true) {
        cancel()
        if (scan) {
            do {
                fill()
                val start = at
                while (at < end && buffer[at] != (-1).toByte()) at++
                out.write(buffer, start, at - start)
            } while (at == end)
        }
        valid(read() == 0xff)
        var mark = read()
        while (mark == 0xff) { out.write(mark); mark = read() }
        if (mark == 0 || mark in 0xd0..0xd7 || mark == 1) {
            valid(scan)
            out.write(0xff)
            out.write(mark)
            continue
        }
        if (mark == 0xd9) {
            valid(image)
            out.write(0xff)
            out.write(mark)
            return
        }
        valid(mark in 0xc0..0xfe && mark != 0xd8)
        val length = word()
        valid(length >= 2)
        val n = length - 2
        var offset = 0
        while (offset < n) {
            fill()
            val count = minOf(end - at, n - offset)
            buffer.copyInto(segment, offset, at, at + count)
            offset += count
            at += count
        }
        if (mark in 0xc0..0xcf && mark != 0xc4 && mark != 0xc8 && mark != 0xcc) {
            valid(components == 0 && n >= 9)
            components = segment[5].toInt() and 255
            valid(n == 6 + 3 * components)
        }
        scan = mark == 0xda || scan && mark == 0xdc
        if (mark == 0xda) {
            profile.checkComplete()
            val channels = segment[0].toInt() and 255
            valid(channels in 1..components && n == 4 + 2 * channels)
            image = true
        }
        when (mark) {
            0xe0 -> {
                if (density || image || n < 14 || !jfif.indices.all { segment[it] == jfif[it] }) continue
                density = true
                out.write(byteArrayOf(-1, -32, 0, 16))
                out.write(jfif)
                out.write(byteArrayOf(1, 2))
                out.write(segment[7].toInt().takeIf { it in 0..2 } ?: 0)
                out.write(segment, 8, 4)
                out.write(0)
                out.write(0)
                continue
            }
            0xe2 -> { profile.add(segment, n, image, out, cancel); continue }
            0xee -> if (n != 12 || !adobe.indices.all { segment[it] == adobe[it] }) continue
            0xfe, in 0xe1..0xef -> continue
        }
        out.write(0xff)
        out.write(mark)
        out.write(length shr 8)
        out.write(length)
        out.write(segment, 0, n)
    }
}
