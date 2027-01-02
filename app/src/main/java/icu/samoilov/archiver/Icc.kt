package icu.samoilov.archiver

import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer

internal class BadProfile : IOException()

private fun valid(ok: Boolean) { if (!ok) throw BadProfile() }
private val icc = "ICC_PROFILE\u0000".toByteArray()
private const val CHUNK = 65533 - 14

internal class JpegProfile {
    private var parts = emptyArray<ByteArray?>()
    private var received = 0

    fun checkComplete() = valid(received == parts.size)

    fun add(segment: ByteArray, n: Int, image: Boolean, out: OutputStream, cancel: () -> Unit) {
        if (n < icc.size || !icc.indices.all { segment[it] == icc[it] }) return
        valid(!image && n > 14)
        val index = segment[12].toInt() and 255
        val total = segment[13].toInt() and 255
        if (parts.isEmpty()) parts = arrayOfNulls(total)
        valid(index in 1..total && total == parts.size && received < total && parts[index - 1] == null)
        parts[index - 1] = segment.copyOfRange(14, n)
        if (++received < total) return
        val bytes = ByteBuffer.allocate(parts.sumOf { it!!.size })
        for (i in parts.indices) {
            cancel()
            bytes.put(parts[i]!!)
            parts[i] = null
        }
        val size = cleanProfile(bytes, cancel)
        val count = (size + CHUNK - 1) / CHUNK
        for (i in 0 until count) {
            cancel()
            val length = minOf(CHUNK, size - i * CHUNK)
            out.write(byteArrayOf(-1, -30, ((length + 16) shr 8).toByte(), (length + 16).toByte()))
            out.write(icc)
            out.write(i + 1)
            out.write(count)
            out.write(bytes.array(), i * CHUNK, length)
        }
    }
}

private val rgb = setOf("rXYZ", "gXYZ", "bXYZ", "rTRC", "gTRC", "bTRC")

// Compact in offset order. Tags may share a curve, and gaps can hold old tag data.
private fun cleanProfile(data: ByteBuffer, cancel: () -> Unit): Int {
    val bytes = data.array()
    fun code(at: Int) = String(bytes, at, 4, Charsets.ISO_8859_1)
    valid(bytes.size >= 132 && data.getInt(0) == bytes.size && code(36) == "acsp")
    valid(bytes[8].toInt() in listOf(2, 4) && code(12) in listOf("mntr", "scnr", "prtr") && code(20) in listOf("XYZ ", "Lab "))
    val count = data.getInt(128)
    valid(count in 1..4096 && 132 + count * 12 <= bytes.size)
    val names = mutableSetOf<String>()
    val keep = mutableListOf<Int>()
    val offsets = (0 until count).map { 132 + it * 12 }.sortedBy { data.getInt(it + 4) }
    var last = 0
    var end = 132 + count * 12
    for (i in offsets) {
        cancel()
        val tag = code(i)
        val at = data.getInt(i + 4)
        val size = data.getInt(i + 8)
        valid(names.add(tag) && at > 0 && at % 4 == 0 && size >= 8 && at <= bytes.size - size)
        valid(at >= end || at == last && at + size == end)
        last = at
        end = at + size
        val type = code(at)
        when (tag) {
            "rXYZ", "gXYZ", "bXYZ", "wtpt", "bkpt", "lumi" -> valid(type == "XYZ " && size == 20)
            "rTRC", "gTRC", "bTRC", "kTRC" -> {
                valid(size >= 12)
                when (type) {
                    "curv" -> {
                        val points = data.getInt(at + 8)
                        val used = 12L + 2L * points
                        valid(points >= 0 && (used == size.toLong() || used + 2 == size.toLong() && size % 4 == 0))
                        bytes.fill(0, at + used.toInt(), end)
                    }
                    "para" -> valid(size == listOf(16, 24, 28, 32, 40).getOrNull(data.getShort(at + 8).toInt()))
                    else -> throw BadProfile()
                }
            }
            "chad" -> valid(type == "sf32" && size == 44)
            "chrm" -> valid(type == "chrm" && size == 36)
            "desc", "cprt" -> when (type) {
                // Any of these may name the camera or its owner. The colours do not need the words.
                "text" -> {
                    valid(tag == "cprt" && size > 8 && bytes[end - 1].toInt() == 0)
                    bytes.fill(32, at + 8, end - 1)
                }
                "desc" -> {
                    valid(size >= 90 && tag == "desc")
                    val length = data.getInt(at + 8)
                    valid(length in 1..size - 90 && bytes[at + 11 + length].toInt() == 0)
                    valid(data.getInt(at + 16 + length) in 0..(size - 90 - length) / 2)
                    bytes.fill(32, at + 12, at + 11 + length)
                    bytes.fill(0, at + 12 + length, end)
                }
                "mluc" -> {
                    valid(size >= 16 && data.getInt(at + 12) == 12)
                    val entries = data.getInt(at + 8)
                    valid(entries in 1..(size - 16) / 12)
                    bytes.fill(0, at + 16 + 12 * entries, end)
                    for (j in 0 until entries) {
                        cancel()
                        val length = data.getInt(at + 20 + 12 * j)
                        val offset = data.getInt(at + 24 + 12 * j)
                        valid(length >= 0 && length % 2 == 0 && offset in 16 + 12 * entries..size - length)
                        for (k in 1 until length step 2) bytes[at + offset + k] = 32
                    }
                }
                else -> throw BadProfile()
            }
            "A2B0", "A2B1", "A2B2", "B2A0", "B2A1", "B2A2" -> {
                valid(size >= 32)
                val input = bytes[at + 8].toInt()
                val output = bytes[at + 9].toInt()
                valid(input in 1..4 && output in 1..4)
                when (type) {
                    "mft1", "mft2" -> {
                        valid(size >= 52)
                        val grid = bytes[at + 10].toInt() and 255
                        valid(grid > 1)
                        var cells = output.toLong()
                        repeat(input) { cells *= grid }
                        if (type == "mft1") valid(48 + 256 * (input + output) + cells == size.toLong())
                        else {
                            val first = data.getShort(at + 48).toInt()
                            val lastTable = data.getShort(at + 50).toInt()
                            valid(first in 2..4096 && lastTable in 2..4096 && 52 + 2 * (first * input + cells + lastTable * output) == size.toLong())
                        }
                    }
                    "mAB ", "mBA " -> for (field in 12..28 step 4) {
                        val offset = data.getInt(at + field)
                        valid(field > 12 && offset == 0 || offset % 4 == 0 && offset in 32..size - 12)
                    }
                    else -> throw BadProfile()
                }
            }
            else -> continue
        }
        valid(data.getInt(at + 4) == 0)
        keep += i
    }
    valid("wtpt" in names && "desc" in names)
    valid(when (code(16)) {
        "RGB " -> names.containsAll(rgb) || "A2B0" in names
        "GRAY" -> "kTRC" in names
        "CMYK" -> "A2B0" in names
        else -> false
    })

    bytes.fill(0, 4, 8)
    bytes.fill(0, 40, 64)
    bytes.fill(0, 80, 128)
    data.putInt(128, keep.size)
    val table = ByteBuffer.allocate(12 * keep.size)
    for (i in keep) table.put(bytes, i, 12)
    var next = 132 + table.capacity()
    var target = 0
    last = 0
    for (i in 0 until table.capacity() step 12) {
        cancel()
        val at = table.getInt(i + 4)
        val size = table.getInt(i + 8)
        if (at != last) {
            target = next
            next += (size + 3) and -4
            valid(next <= bytes.size)
            bytes.copyInto(bytes, target, at, at + size)
            bytes.fill(0, target + size, next)
            last = at
        }
        table.putInt(i + 4, target)
    }
    table.array().copyInto(bytes, 132)
    data.putInt(0, next)
    return next
}
