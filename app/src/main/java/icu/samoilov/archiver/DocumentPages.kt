package icu.samoilov.archiver

import icu.samoilov.archiver.engine.ArchiveError
import icu.samoilov.archiver.scan.Corner
import icu.samoilov.archiver.scan.Looks
import icu.samoilov.archiver.scan.Quad
import icu.samoilov.archiver.scan.SheetSize
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.abs
import kotlin.math.roundToInt

internal inline fun FileInputStream.readPdf(unchanged: () -> Boolean, changed: String, read: (FileDescriptor) -> Unit) {
    if (!unchanged()) throw ArchiveError(changed)
    read(fd)
    if (!unchanged()) throw ArchiveError(changed)
}

// The renderer shares the file offset and owns the document until the viewer closes.
internal fun FileChannel.pdfInput() = object : InputStream() {
    private var at = 0L
    override fun read(bytes: ByteArray, off: Int, len: Int): Int {
        val n = this@pdfInput.read(ByteBuffer.wrap(bytes, off, len), at)
        if (n > 0) at += n
        return n
    }
    override fun read(): Int {
        val byte = ByteArray(1)
        return if (read(byte) < 0) -1 else byte[0].toInt() and 255
    }
}

internal val whole = Quad(Corner(0.0, 0.0), Corner(1.0, 0.0), Corner(1.0, 1.0), Corner(0.0, 1.0))

// Page zero is a photo. Its corners follow the displayed rotation.
internal data class DocPage(val file: File, val number: Int = 0, val turn: Int = 0, val frame: Quad = whole, val look: Looks? = null) {
    fun rotate(by: Int) = copy(turn = (turn + by).mod(360), frame = frame.rotated(by / 90))
}

// Undo the editor rotation first, then map the EXIF display coordinates back to the raw tiles.
internal fun DocPage.sourcePoints(w: Int, h: Int, orientation: Int): FloatArray {
    val src = FloatArray(8)
    frame.corners.forEachIndexed { i, p ->
        var x = p.x.toFloat()
        var y = p.y.toFloat()
        repeat(turn / 90) { val old = x; x = y; y = 1 - old }
        if (orientation in 5..8) { val old = x; x = y; y = old }
        src[i * 2] = w * if (orientation in listOf(2, 3, 7, 8)) 1 - x else x
        src[i * 2 + 1] = h * if (orientation in 3..4 || orientation in 6..7) 1 - y else y
    }
    return src
}

internal class PageList(
    val pages: List<DocPage>, val look: Looks? = null,
    private val past: List<Pair<List<DocPage>, Looks?>> = emptyList(),
) {
    val canUndo get() = past.isNotEmpty()
    fun undo() = if (canUndo) PageList(past.last().first, past.last().second, past.dropLast(1)) else this
    fun change(next: List<DocPage>, forAll: Looks? = look) = if (pages == next && forAll == look) this
        else PageList(next, forAll, past.takeLast(49) + (pages to look))

    fun edit(at: Int, photo: DocPage, all: Boolean) = change((if (at == pages.size) pages + photo else pages).mapIndexed { i, p ->
        when {
            i == at -> photo
            all && p.number == 0 -> p.copy(look = photo.look)
            else -> p
        }
    }, if (all) photo.look else look)

    fun remove(which: Set<Int>) = change(pages.filterIndexed { i, _ -> i !in which })
    fun rotate(which: Set<Int>, by: Int) = change(pages.mapIndexed { i, p -> if (i in which) p.rotate(by) else p })
    fun add(at: Int, more: List<DocPage>) = change(pages.toMutableList().apply { addAll(at, more) })

    // Position of the first moved page in the finished list.
    fun move(which: Set<Int>, to: Int): PageList {
        val picked = pages.filterIndexed { i, _ -> i in which }
        val left = pages.filterIndexedTo(mutableListOf()) { i, _ -> i !in which }
        left.addAll(to.coerceIn(0, left.size), picked)
        return change(left)
    }
}

internal data class Paper(val pixels: SheetSize, val width: Double, val height: Double)

internal fun paper(w: Int, h: Int, frame: Quad, limit: Int = 3508): Paper {
    // A whole photo must bypass the paper-ratio hint in Quad.size.
    val size = if (frame == whole) SheetSize(w, h) else frame.size(w, h)
    val long = maxOf(size.width, size.height)
    val points = 297.0 * 72 / 25.4 / long
    val scale = minOf(1.0, limit.toDouble() / long)
    fun pixels(n: Int) = (n * scale).roundToInt().coerceAtLeast(1)
    return Paper(SheetSize(pixels(size.width), pixels(size.height)), size.width * points, size.height * points)
}

internal fun pngSize(width: Int, height: Int): SheetSize {
    fun pixels(n: Int) = (n * 200.0 / 72).roundToInt()
    return SheetSize(pixels(width), pixels(height))
}

internal fun renderIndices(count: Int) = if (count <= 62) (0 until count).toSet()
    else (0..61).mapTo(mutableSetOf()) { (it * (count - 1L) / 61).toInt() }

// Ignore small rasterisation differences. Even a little ink matters on an almost empty page.
internal fun sameRender(before: IntArray, after: IntArray, width: Int, turn: Int): Boolean {
    if (before.size != after.size || before.isEmpty()) return false
    val height = before.size / width
    var error = 0L
    var ink = 0L
    for (i in before.indices) {
        val x = i % width
        val y = i / width
        val j = when (turn.mod(360)) {
            90 -> x * height + height - 1 - y
            180 -> before.lastIndex - i
            270 -> (width - 1 - x) * height + y
            else -> i
        }
        for (shift in 0..16 step 8) {
            val a = before[i] shr shift and 255
            val b = after[j] shr shift and 255
            ink += 255 - minOf(a, b)
            error += (abs(a - b) - 12).coerceAtLeast(0)
        }
    }
    return error <= maxOf(3L * 255, minOf(before.size * 15L, ink / 4))
}

internal fun Quad.drag(handle: Int, dx: Double, dy: Double): Quad {
    val indices = if (handle < 4) listOf(handle) else listOf(handle - 4, (handle - 3) % 4)
    val edge = indices.map(corners::get)
    val x = dx.coerceIn(-edge.minOf { it.x }, 1 - edge.maxOf { it.x })
    val y = dy.coerceIn(-edge.minOf { it.y }, 1 - edge.maxOf { it.y })
    val p = corners.mapIndexed { i, c -> if (i in indices) Corner(c.x + x, c.y + y) else c }
    return Quad(p[0], p[1], p[2], p[3]).takeIf { it.valid() } ?: this
}

internal data class Mark(val x: Double, val y: Double, val width: Double, val height: Double) {
    fun move(dx: Double, dy: Double) = copy(x = (x + dx).coerceIn(0.0, 1 - width), y = (y + dy).coerceIn(0.0, 1 - height))

    fun resize(by: Double): Mark {
        val max = minOf((1 - x) / width, (1 - y) / height)
        val factor = by.coerceIn(minOf(max, .04 / maxOf(width, height)), max)
        return copy(width = width * factor, height = height * factor)
    }

    companion object {
        fun place(pageRatio: Double, inkRatio: Double): Mark {
            val h = minOf(.3, .38 * pageRatio / inkRatio)
            val w = h * inkRatio / pageRatio
            return Mark(.5 - w / 2, .65 - h / 2, w, h)
        }
    }
}

internal fun inkAlpha(pixel: Int): Int {
    val light = maxOf(0, minOf(pixel shr 16 and 255, pixel shr 8 and 255, pixel and 255) - 15)
    return (pixel ushr 24) * (220 - light).coerceAtLeast(0) / 220
}

// Stamping never turns the source. Even one changed pixel outside the mark is unexpected.
internal fun sameStamp(before: IntArray, after: IntArray, width: Int, mark: Mark, check: () -> Unit): Boolean {
    if (before.size != after.size) return false
    val height = before.size / width
    val left = (mark.x * width).toInt()
    val top = (mark.y * height).toInt()
    val right = kotlin.math.ceil((mark.x + mark.width) * width).toInt()
    val bottom = kotlin.math.ceil((mark.y + mark.height) * height).toInt()
    var changed = false
    for (y in 0 until height) {
        check()
        for (x in 0 until width) {
            val i = y * width + x
            if (before[i] == after[i]) continue
            if (x !in left until right || y !in top until bottom) return false
            changed = true
        }
    }
    return changed
}
