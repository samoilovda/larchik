package icu.samoilov.archiver.scan

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

enum class Looks {
    White, BlackWhite, Bright;

    fun apply(pixels: IntArray, width: Int, height: Int, check: () -> Unit = {}) {
        require(pixels.size.toLong() == width.toLong() * height)
        rows(width, height, { y, row -> check(); pixels.copyInto(row, 0, y * width, (y + 1) * width) },
            { y, row -> row.copyInto(pixels, y * width) })
    }

    /** Each row is read and written once, in order. Both callbacks borrow their buffers. */
    fun rows(width: Int, height: Int, read: (Int, IntArray) -> Unit, write: (Int, IntArray) -> Unit) {
        require(width > 0 && height > 0)
        val result = IntArray(width)
        if (this == Bright) {
            for (y in 0 until height) {
                read(y, result)
                for (x in result.indices) {
                    val pixel = result[x]
                    val grey = luma(pixel)
                    fun colour(v: Int) = ((v * 13 - grey * 2) / 10 + 5).coerceIn(0, 255)
                    result[x] = rgb(pixel, colour(pixel shr 16 and 255), colour(pixel shr 8 and 255), colour(pixel and 255))
                }
                write(y, result)
            }
            return
        }
        // Only the last window of the integral image is needed. Differences fit in Int even
        // when the cumulative sums wrap around.
        val radius = (min(width, height) / 64).coerceIn(6, 48)
        val depth = 2 * radius + 2
        val raw = Array(radius + 2) { IntArray(width) }
        val sum = Array(depth) { IntArray(width + 1) }
        val square = if (this == White) Array(depth) { IntArray(width + 1) } else null
        var bottom = 0
        for (y in 0 until height) {
            while (bottom < min(height, y + radius + 1)) {
                val row = raw[bottom % raw.size]
                read(bottom, row)
                val prev = bottom % depth
                val next = ++bottom % depth
                var s = 0
                var sq = 0
                for (x in row.indices) {
                    val v = luma(row[x])
                    s += v
                    sum[next][x + 1] = sum[prev][x + 1] + s
                    if (square != null) {
                        sq += v * v
                        square[next][x + 1] = square[prev][x + 1] + sq
                    }
                }
            }
            val top = max(y - radius, 0)
            val row = raw[y % raw.size]
            for (x in row.indices) {
                val l = max(0, x - radius)
                val r = min(width, x + radius + 1)
                val area = (bottom - top) * (r - l)
                fun mean(table: Array<IntArray>): Int {
                    val a = table[top % depth]
                    val b = table[bottom % depth]
                    return (b[r] - b[l] - a[r] + a[l]) / area
                }
                val pixel = row[x]
                val avg = mean(sum)
                if (square != null) {
                    // Ink pulls the mean down. Estimate the paper from the lighter part of the window.
                    val spread = sqrt(max(0, mean(square) - avg * avg).toDouble()).toInt()
                    val paper = max(80, avg + spread / 2 - 5)
                    fun white(v: Int) = min(255, v * 255 / paper)
                    result[x] = rgb(pixel, white(pixel shr 16 and 255), white(pixel shr 8 and 255), white(pixel and 255))
                } else {
                    val cut = max(45, avg - max(14, avg / 9))
                    var dark = false
                    if (luma(pixel) < cut) {
                        // A lone dark pixel is sensor noise.
                        for (j in max(0, y - 1)..min(height - 1, y + 1)) {
                            val near = raw[j % raw.size]
                            for (i in max(0, x - 1)..min(width - 1, x + 1)) {
                                if ((i != x || j != y) && luma(near[i]) < cut) dark = true
                            }
                        }
                    }
                    result[x] = (pixel and -0x1000000) or if (dark) 0 else 0xffffff
                }
            }
            write(y, result)
        }
    }

    private fun luma(c: Int) = ((c shr 16 and 255) * 77 + (c shr 8 and 255) * 150 + (c and 255) * 29) shr 8
    private fun rgb(c: Int, r: Int, g: Int, b: Int) = (c and -0x1000000) or (r shl 16) or (g shl 8) or b
}
