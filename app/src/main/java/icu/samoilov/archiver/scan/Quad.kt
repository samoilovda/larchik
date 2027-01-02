package icu.samoilov.archiver.scan

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class Corner(val x: Double, val y: Double)
data class SheetSize(val width: Int, val height: Int)

/** Clockwise from the top left, as fractions of the picture. */
data class Quad(val tl: Corner, val tr: Corner, val br: Corner, val bl: Corner) {
    val corners = listOf(tl, tr, br, bl)

    fun valid(): Boolean {
        for (i in 0..3) {
            val a = corners[i]
            val b = corners[(i + 1) % 4]
            val c = corners[(i + 2) % 4]
            if (a.x !in 0.0..1.0 || a.y !in 0.0..1.0) return false
            if ((b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x) < 0.001) return false
        }
        return true
    }

    fun size(width: Int, height: Int): SheetSize {
        require(valid() && width > 0 && height > 0)
        fun side(a: Corner, b: Corner) = hypot((a.x - b.x) * width, (a.y - b.y) * height)
        val w = max(side(tl, tr), side(bl, br))
        val h = max(side(tl, bl), side(tr, br))
        val ratio = max(w, h) / min(w, h)
        val paper = listOf(297.0 / 210, 11.0 / 8.5).firstOrNull { abs(ratio / it - 1) <= .04 }
        val short = if (paper == null) min(w, h) else max(w, h) / paper
        val x = if (w >= h) w else short
        val y = if (w >= h) short else h
        return SheetSize(max(1, x.roundToInt()), max(1, y.roundToInt()))
    }

    fun rotated(turns: Int): Quad {
        fun turn(p: Corner) = Corner(1 - p.y, p.x)
        var q = this
        repeat(turns.mod(4)) { q = Quad(turn(q.bl), turn(q.tl), turn(q.tr), turn(q.br)) }
        return q
    }

    /** Finger position, radius and displayed image size are all in pixels. */
    fun hit(x: Double, y: Double, radius: Double, width: Int, height: Int): Int? {
        var nearest: Int? = null
        var distance = radius
        for ((i, p) in corners.withIndex()) {
            val d = hypot(p.x * width - x, p.y * height - y)
            if (d <= distance) { nearest = i; distance = d }
        }
        return nearest
    }
}

/** A small preview. Reject incomplete sheets and require contrast along all four edges. */
fun findSheet(luma: ByteArray, width: Int, height: Int, check: () -> Unit = {}): Quad? {
    require(width > 0 && height > 0 && width.toLong() * height == luma.size.toLong())
    if (min(width, height) < 32) return null
    val step = (max(width, height) + 199) / 200
    val w = width / step
    val h = height / step
    if (min(w, h) < 24) return null
    val n = w * h
    val sums = IntArray((width + 1) * (height + 1))
    val stride = width + 1
    for (y in 0 until height) {
        check()
        var sum = 0
        for (x in 0 until width) {
            sum += luma[y * width + x].toInt() and 255
            sums[(y + 1) * stride + x + 1] = sum + sums[y * stride + x + 1]
        }
    }
    fun average(x: Int, y: Int): Int {
        val l = max(x - 2 * step, 0)
        val r = min(x + 2 * step + 1, width)
        val t = max(y - 2 * step, 0)
        val b = min(y + 2 * step + 1, height)
        return (sums[b * stride + r] - sums[b * stride + l] - sums[t * stride + r] + sums[t * stride + l]) / ((b - t) * (r - l))
    }
    val hist = IntArray(256)
    val grey = IntArray(n) {
        average((it % w) * step + step / 2, (it / w) * step + step / 2).also { value -> hist[value]++ }
    }
    fun level(count: Int): Int {
        var total = 0
        for (v in hist.indices) {
            total += hist[v]
            if (total >= count) return v
        }
        return 255
    }
    val low = level(n / 12)
    val high = level(n - n / 12)
    if (high - low < 35) return null
    val queue = IntArray(n)
    val seen = BooleanArray(n)
    val moves = intArrayOf(-1, 1, -w, w)

    fun candidate(count: Int, light: Boolean): Quad? {
        // Opposite extremes give one diagonal. The farthest points on either side give the other.
        fun farthest(from: Int): Int {
            var best = -1
            var point = from
            for (i in 0 until count) {
                val p = queue[i]
                val x = p % w - from % w
                val y = p / w - from / w
                val d = x * x + y * y
                if (d > best) { best = d; point = p }
            }
            return point
        }
        val a = farthest(queue[0])
        val c = farthest(a)
        var b = a
        var d = a
        var positive = 0
        var negative = 0
        for (i in 0 until count) {
            val p = queue[i]
            val cross = (c % w - a % w) * (p / w - a / w) - (c / w - a / w) * (p % w - a % w)
            if (cross > positive) { positive = cross; d = p }
            if (cross < negative) { negative = cross; b = p }
        }
        val area = (positive - negative) * .5
        if (area < n * .14 || count / area !in .70..1.16) return null
        val points = intArrayOf(a, b, c, d)
        val first = points.indices.minBy { points[it] % w + points[it] / w }
        fun corner(i: Int): Corner {
            val p = points[(i + first) % 4]
            return Corner((p % w + .5) * step / width, (p / w + .5) * step / height)
        }
        val quad = Quad(corner(0), corner(1), corner(2), corner(3))
        if (!quad.valid()) return null
        for (i in 0..3) {
            val p = quad.corners[i]
            val q = quad.corners[(i + 1) % 4]
            val dx = (q.x - p.x) * width
            val dy = (q.y - p.y) * height
            val distance = sqrt(dx * dx + dy * dy)
            if (distance < min(width, height) * .2) return null
            val nx = -dy * 3 * step / distance
            val ny = dx * 3 * step / distance
            var matches = 0
            for (k in 2..22) {
                val x = p.x * width + dx * k / 24
                val y = p.y * height + dy * k / 24
                if (x < abs(nx) || y < abs(ny) || x + abs(nx) >= width || y + abs(ny) >= height) return null
                val inside = average((x + nx).toInt(), (y + ny).toInt())
                val outside = average((x - nx).toInt(), (y - ny).toInt())
                if ((if (light) inside - outside else outside - inside) >= max(18, (high - low) / 5)) matches++
            }
            if (matches < 16) return null
        }
        return quad
    }

    for (part in intArrayOf(50, 32, 68)) {
        val cut = low + (high - low) * part / 100
        seen.fill(false)
        for (start in grey.indices) {
            if (seen[start]) continue
            check()
            val light = grey[start] >= cut
            seen[start] = true
            queue[0] = start
            var head = 0
            var tail = 1
            var border = false
            while (head < tail) {
                if (head and 4095 == 0) check()
                val p = queue[head++]
                if (p % w == 0 || p % w == w - 1 || p < w || p >= n - w) border = true
                for (move in moves) {
                    val next = p + move
                    if (next !in 0 until n || seen[next] || (grey[next] >= cut) != light) continue
                    if (move == 1 && next % w == 0 || move == -1 && p % w == 0) continue
                    seen[next] = true
                    queue[tail++] = next
                }
            }
            if (!border && tail >= n / 8) candidate(tail, light)?.let { return it }
        }
    }
    return null
}
