package icu.samoilov.archiver

import android.graphics.*
import android.net.Uri
import icu.samoilov.archiver.scan.smallPhoto
import kotlinx.coroutines.*
import java.io.File
import java.nio.file.Files

internal data class Dot(val x: Float, val y: Float, val pressure: Float)

internal fun Canvas.strokes(lines: List<List<Dot>>, colour: Int, width: Float = this.width.toFloat(), height: Float = this.height.toFloat(), check: () -> Unit = {}) {
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = colour; strokeCap = Paint.Cap.ROUND; style = Paint.Style.STROKE }
    val path = Path()
    for (line in lines) {
        val first = line.firstOrNull() ?: continue
        var x = first.x * width
        var y = first.y * height
        for ((i, p) in line.withIndex()) {
            if (i % 256 == 0) check()
            val q = line.getOrNull(i + 1) ?: p
            val endX = (p.x + q.x) * width / 2
            val endY = (p.y + q.y) * height / 2
            paint.strokeWidth = width * (.0025f + .005f * p.pressure.coerceIn(0f, 1.5f))
            if (line.size == 1) drawPoint(x, y, paint)
            else {
                path.rewind()
                path.moveTo(x, y)
                path.quadTo(p.x * width, p.y * height, endX, endY)
                drawPath(path, paint)
            }
            x = endX
            y = endY
        }
    }
}

internal fun signature(source: Bitmap?, text: String, lines: List<List<Dot>>, color: Int, check: () -> Unit): Bitmap? {
    val image = source?.copy(Bitmap.Config.ARGB_8888, true) ?: Bitmap.createBitmap(1600, 600, Bitmap.Config.ARGB_8888).also {
        val canvas = Canvas(it)
        if (text.isEmpty()) canvas.strokes(lines, color, check = check)
        else {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; textSize = 400f }
            paint.textSize *= minOf(1f, 1540 / paint.measureText(text))
            canvas.drawText(text, 24f, 300 - (paint.ascent() + paint.descent()) / 2, paint)
        }
    }
    image.setHasAlpha(true)
    val row = IntArray(image.width)
    val bounds = Rect(image.width, image.height, 0, 0)
    for (y in 0 until image.height) {
        check()
        image.getPixels(row, 0, row.size, 0, y, row.size, 1)
        for (x in row.indices) {
            val a = inkAlpha(row[x])
            row[x] = (color and 0xffffff) or (a shl 24)
            if (a > 20) {
                bounds.left = minOf(bounds.left, x)
                bounds.top = minOf(bounds.top, y)
                bounds.right = maxOf(bounds.right, x + 1)
                bounds.bottom = y + 1
            }
        }
        image.setPixels(row, 0, row.size, 0, y, row.size, 1)
    }
    if (bounds.isEmpty) return null
    return Bitmap.createBitmap(image, bounds.left, bounds.top, bounds.width(), bounds.height())
}

internal fun Bitmap.rgba(file: File, check: () -> Unit) {
    file.outputStream().buffered().use { out ->
        out.write("RGBA $width $height\n".toByteArray())
        val row = IntArray(width)
        for (y in 0 until height) {
            check()
            getPixels(row, 0, width, 0, y, width, 1)
            for (c in row) {
                out.write(c shr 16)
                out.write(c shr 8)
                out.write(c)
                out.write(c ushr 24)
            }
        }
    }
}

internal fun ArchiverModel.importInk(book: Book, uri: Uri, show: (Bitmap) -> Unit) {
    val app = getApplication<android.app.Application>()
    val still = documents.current()
    work(R.string.opening) {
        val image = withContext(Dispatchers.IO) {
            val part = scratch.temporary()
            try { smallPhoto(Storage.copyIn(app, listOf(uri), part).single(), 1600) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { throw icu.samoilov.archiver.engine.ArchiveError(words(R.string.no_picture)) }
            finally { scratch.discard(part, false) }
        }
        if (still() && documents.book === book) show(image)
    }
}

internal fun ArchiverModel.keepInk(book: Book, file: File, image: Bitmap?, done: () -> Unit) {
    val still = documents.current()
    work(R.string.saving) {
        withContext(Dispatchers.IO) {
            if (image == null) check(file.delete()) { words(R.string.doc_failed) }
            else {
                val part = scratch.temporary(file.parentFile!!, own = true)
                try {
                    part.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) { words(R.string.doc_failed) } }
                    ensureActive()
                    Files.move(part.toPath(), file.toPath())
                } finally { scratch.discard(part, true) }
            }
        }
        if (still() && documents.book === book) done()
    }
}
