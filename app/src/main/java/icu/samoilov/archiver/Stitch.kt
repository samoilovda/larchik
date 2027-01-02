package icu.samoilov.archiver

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Rect
import icu.samoilov.archiver.engine.ArchiveError
import icu.samoilov.archiver.engine.Step
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.math.abs

/** A picture as rows of a few average brightnesses: enough to know a row again, and little to compare. */
internal class Rows(val height: Int, private val marks: ByteArray) {
    /** Nothing in an empty row tells it from any other. */
    val telling = BooleanArray(height) { y ->
        var low = 255; var high = 0
        for (x in 0 until COLUMNS) { val v = at(y, x); low = minOf(low, v); high = maxOf(high, v) }
        high - low > 2 * CLOSE
    }
    private fun at(y: Int, x: Int) = marks[y * COLUMNS + x].toInt() and 255

    /** A button that floats over the page spoils a few columns, so not all have to fit. */
    fun same(y: Int, other: Rows, otherY: Int): Boolean {
        var wrong = 0
        for (x in 0 until COLUMNS) if (abs(at(y, x) - other.at(otherY, x)) > CLOSE && ++wrong > SPOILT) return false
        return true
    }

    companion object { const val COLUMNS = 32; private const val CLOSE = 6; private const val SPOILT = 5 }
}

/** The first picture goes as far as row [above], the next one goes on from its row [below]. */
internal data class Seam(val above: Int, val below: Int)

private const val LEAST = 24

/** What to take from each picture, as its first row and the one after the last. */
internal fun pieces(heights: List<Int>, seams: List<Seam?>): List<Pair<Int, Int>> {
    var from = 0
    return heights.mapIndexed { i, height ->
        val seam = seams.getOrNull(i)
        // After a short scroll the next seam may lie above the last one.
        val to = maxOf(from, seam?.above ?: height)
        (from to to).also { from = if (seam == null) 0 else to - (seam.above - seam.below) }
    }
}

/**
 * Where the page in [b] goes on from the one in [a]: the same lines stand higher there. Bars at the top and at the bottom
 * stay where they are and say nothing about it.
 * @return null when nothing in common is found. The same screen twice adds nothing.
 */
internal fun seam(a: Rows, b: Rows, cancel: () -> Unit = {}): Seam? {
    val height = minOf(a.height, b.height)
    // Only the clock may differ. The cut is in the middle, so that the bar at the bottom comes from the last one.
    if (a.height == b.height && (height / 10 until height).all { a.same(it, b, it) }) return Seam(height / 2, height / 2)
    fun still(rows: IntProgression): Int {
        // The clock changes, and the bar around it does not.
        var bar = 0; var wrong = 0; var n = 0
        for (y in rows) {
            n++
            if (a.same(y, b, y)) { if (wrong * 5 <= n) bar = n } else if (++wrong > height / 40) break
        }
        return bar.coerceAtMost(height / 3)
    }
    val top = still(0 until height)
    val bottom = height - still(height - 1 downTo 0)
    var best = 0
    var shift = 0
    for (s in 1..bottom - top - LEAST) {
        if (s % 64 == 0) cancel()
        var fits = 0; var tells = 0
        for (y in top + s until bottom) if (a.telling[y] || b.telling[y - s]) {
            tells++
            if (a.same(y, b, y - s)) fits++ else if ((tells - fits) * 10 > bottom - top - s) break
        }
        if (fits > best && fits >= LEAST && fits * 10 >= tells * 9) { best = fits; shift = s }
    }
    if (best == 0) return null
    // The middle of the longest piece that fits, far from whatever floats near the edges.
    var from = 0; var length = 0; var run = 0
    for (y in top + shift until bottom) {
        run = if (a.same(y, b, y - shift)) run + 1 else 0
        if (run > length) { length = run; from = y - run + 1 }
    }
    val above = from + length / 2
    return Seam(above, above - shift)
}

internal const val STITCHED = 20
/** Four bytes for each, all in memory at once. */
private const val PIXELS = 40_000_000L

private fun read(file: File, width: Int): Bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    decoder.isMutableRequired = false
    decoder.setTargetColorSpace(android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB))
    if (info.size.width != width) decoder.setTargetSize(width, (info.size.height.toLong() * width / info.size.width).toInt().coerceAtLeast(1))
}

private fun Bitmap.rows(cancel: () -> Unit): Rows {
    val marks = ByteArray(height * Rows.COLUMNS)
    val line = IntArray(width)
    // The scroll bar runs along the edge.
    val from = width / 25
    val span = (width - 2 * from).coerceAtLeast(1)
    for (y in 0 until height) {
        if (y % 128 == 0) cancel()
        getPixels(line, 0, width, 0, y, width, 1)
        for (x in 0 until Rows.COLUMNS) {
            val start = from + span * x / Rows.COLUMNS
            val end = (from + span * (x + 1) / Rows.COLUMNS).coerceIn(start + 1, width)
            var sum = 0L
            for (i in start until end) { val c = line[i]; sum += Color.red(c) * 3 + Color.green(c) * 6 + Color.blue(c) }
            marks[y * Rows.COLUMNS + x] = (sum / (10L * (end - start))).toInt().toByte()
        }
    }
    return Rows(height, marks)
}

/** Long pages are kept as several screenshots: puts them into one, without what is there twice. */
internal fun ArchiverModel.stitch(files: List<File>) {
    val home = folder ?: return
    val still = documents.current()
    work(R.string.saving, into = home) {
        scratch.checkPlace(home)
        val part = scratch.temporary(home)
        try {
            val (target, apart) = withContext(Dispatchers.IO) {
                val cancel = { ensureActive() }
                Files.createDirectory(part.toPath())
                val sizes = files.map { file -> android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { android.graphics.BitmapFactory.decodeFile(file.path, it) } }
                sizes.forEachIndexed { i, it -> if (it.outWidth <= 0 || it.outHeight <= 0) throw ArchiveError(words(R.string.lighter_failed, files[i].name)) }
                // Two screens in one picture at once, and each has to fit by itself.
                val width = sizes.minOf { it.outWidth }.coerceAtMost(1600)
                fun <T> take(i: Int, use: (Bitmap) -> T): T {
                    cancel()
                    val bitmap = try { read(files[i], width) } catch (_: IOException) { throw ArchiveError(words(R.string.lighter_failed, files[i].name)) }
                    try { return use(bitmap) } finally { bitmap.recycle() }
                }
                var order = files.indices.toList()
                val rows = files.indices.map { i -> take(i) { it.rows(cancel) }.also { advance(Step((i + 1) * 40 / files.size)) } }
                var seams = order.zipWithNext { a, b -> seam(rows[a], rows[b], cancel) }
                // Somebody may have gone from the end of the page to its beginning.
                if (seams.all { it == null }) {
                    val other = order.reversed()
                    val back = other.zipWithNext { a, b -> seam(rows[a], rows[b], cancel) }
                    if (back.any { it != null }) { order = other; seams = back }
                }
                advance(Step(60))
                val pieces = pieces(order.map { rows[it].height }, seams)
                val height = pieces.sumOf { (it.second - it.first).toLong() }
                if (height * width > PIXELS || height > 65_000) throw ArchiveError(words(R.string.stitch_long))
                val png = sizes.all { it.outMimeType == "image/png" }
                val made = part.resolve("picture")
                val page = Bitmap.createBitmap(width, height.toInt(), Bitmap.Config.ARGB_8888)
                try {
                    page.eraseColor(Color.WHITE)
                    val canvas = Canvas(page)
                    var y = 0
                    order.forEachIndexed { i, n ->
                        val (from, to) = pieces[i]
                        if (to > from) take(n) { canvas.drawBitmap(it, Rect(0, from, width, to), Rect(0, y, width, y + to - from), null) }
                        y += to - from
                        advance(Step(60 + (i + 1) * 20 / files.size))
                    }
                    cancel()
                    made.outputStream().use { if (!page.compress(if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 92, it)) throw IOException() }
                } finally { page.recycle() }
                if (!withContext(Dispatchers.Main) { still() }) throw CancellationException()
                val name = Storage.safe(words(R.string.stitched_name, files[order.first()].nameWithoutExtension)) + if (png) ".png" else ".jpg"
                val target = Storage.free(home, name)
                Files.move(made.toPath(), target.toPath())
                media.added(target)
                target to seams.count { it == null }
            }
            if (!still()) return@work
            dropSelection()
            message = if (apart == 0) words(R.string.saved, Storage.place(app(), target))
                else app().resources.getQuantityString(R.plurals.stitched_apart, apart, apart)
            viewing = ArchiverModel.Pictures(listOf(ArchiverModel.Shown(target)), 0, null)
        } finally { scratch.discard(part, false) }
    }
}
