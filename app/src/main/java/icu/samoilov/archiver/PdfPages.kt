package icu.samoilov.archiver

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.StructStat
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import kotlin.math.sqrt

class PdfMatch(val page: Int, val boxes: List<RectF>)

/** A PDF drawn by Android itself, which can have only one page open at a time. */
class PdfPages private constructor(private val renderer: PdfRenderer, private val source: FileInputStream, private val stamp: StructStat) {
    val count = renderer.pageCount
    private val turn = Mutex()
    private var closed = false

    internal val size get() = stamp.st_size
    internal fun input() = source.channel.pdfInput()
    internal fun unchanged() = Os.fstat(source.fd).let { it.st_size == size && it.st_mtim == stamp.st_mtim }

    internal suspend fun read(changed: String, block: suspend (PdfRenderer) -> Unit) {
        source.readPdf(::unchanged, changed) { fd ->
            val copy = turn.withLock { check(!closed); ParcelFileDescriptor.dup(fd) }
            copy.renderer().use { block(it) }
        }
    }

    private val sizes = arrayOfNulls<Pair<Float, Float>>(count)
    private val printed = arrayOfNulls<RectF>(count)

    private inline fun <T> opened(number: Int, act: (PdfRenderer.Page) -> T): T = renderer.openPage(number).use {
        sizes[number] = it.width.toFloat() to it.height.toFloat()
        act(it)
    }

    private fun printed(number: Int): RectF = printed[number] ?: (try {
        opened(number) { page ->
            val small = page.render(paper(page.width, page.height, whole, SMALL).pixels)
            try { small.ink() } finally { small.recycle() }
        }
    } catch (_: Exception) { box(0f, 0f, 1f, 1f) }).also { printed[number] = it }

    /** The margins on both sides go as far as no page of a sample prints in them: else the text would jump from page to page. */
    private fun crop(number: Int): RectF {
        val alike = (number % 2 until count step 2).toList()
        val step = maxOf(1, alike.size / SAMPLE)
        return framed(printed(number), alike.filterIndexed { i, _ -> i % step == 0 }.take(SAMPLE).map(::printed))
    }

    /** How the pages stand on their sheet. Null when one of them cannot be read. */
    internal suspend fun sheet(numbers: List<Int?>, crop: Boolean): PdfSheet? = turn.withLock {
        if (closed) null else withContext(Dispatchers.IO) {
            try {
                val crops = numbers.map { it?.let { n -> if (crop) crop(n) else box(0f, 0f, 1f, 1f) } }
                val shown = numbers.mapIndexed { i, n ->
                    n?.let { (sizes[n] ?: opened(n) { sizes[n]!! }).let { (w, h) -> w * (crops[i]!!.right - crops[i]!!.left) to h * (crops[i]!!.bottom - crops[i]!!.top) } }
                }
                val (edges, ratio) = arrange(shown)
                PdfSheet(numbers.mapIndexedNotNull { i, n -> n?.let { PdfSlot(it, box(edges[i].first, 0f, edges[i].second, 1f), crops[i]!!) } }, ratio)
            } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }
        }
    }

    /** One page as big as fits into [width] by [height]. */
    suspend fun page(number: Int, width: Int, height: Int): ImageBitmap? =
        sheet(listOf(number), false)?.let { draw(it, minOf(width.toFloat(), height / it.ratio).toInt(), { null }, null) }

    /** The sheet [width] dots wide, or as wide as memory lets it be. */
    internal suspend fun draw(sheet: PdfSheet, width: Int, hits: (Int) -> List<PdfMatch>?, active: PdfMatch?): ImageBitmap? = turn.withLock {
        if (closed) null else withContext(Dispatchers.IO) {
            try {
                val w = minOf(width.toFloat(), sqrt(MOST / sheet.ratio))
                val bitmap = Bitmap.createBitmap(w.toInt().coerceAtLeast(1), (w * sheet.ratio).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                for (slot in sheet.slots) {
                    ensureActive()
                    val place = Rect((slot.place.left * bitmap.width).toInt(), 0, (slot.place.right * bitmap.width).toInt().coerceAtMost(bitmap.width), bitmap.height)
                    // Pages do not say they are white.
                    canvas.drawRect(place, Paint().apply { color = Color.WHITE })
                    opened(slot.page) { page ->
                        val by = place.height() / ((slot.crop.bottom - slot.crop.top) * page.height)
                        val matrix = Matrix().apply {
                            setScale(by, by)
                            postTranslate(place.left - slot.crop.left * page.width * by, -slot.crop.top * page.height * by)
                        }
                        page.render(bitmap, place, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        val found = hits(slot.page)
                        if (!found.isNullOrEmpty()) {
                            canvas.save()
                            canvas.clipRect(place)
                            canvas.concat(matrix)
                            val paint = Paint()
                            for (hit in found) {
                                paint.color = if (hit === active) 0x99ff8800.toInt() else 0x66ffda00
                                hit.boxes.forEach { canvas.drawRect(it, paint) }
                            }
                            canvas.restore()
                        }
                    }
                }
                bitmap.asImageBitmap()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }
        }
    }

    /** How far down its page something is, as a fraction. */
    internal suspend fun down(hit: PdfMatch): Float = turn.withLock {
        val top = hit.boxes.firstOrNull()?.top ?: return 0f
        if (closed) 0f else withContext(Dispatchers.IO) {
            try { top / (sizes[hit.page] ?: opened(hit.page) { sizes[hit.page]!! }).second } catch (_: Exception) { 0f }
        }
    }

    suspend fun close() = withContext(NonCancellable + Dispatchers.IO) {
        turn.withLock {
            if (!closed) {
                closed = true
                try { renderer.close() } finally { source.close() }
            }
        }
    }

    companion object {
        /** Dots in one page: 48 MB of memory. */
        private const val MOST = 12_000_000f
        /** Enough to see where the margins end. */
        private const val SMALL = 300
        private const val SAMPLE = 8

        /** A locked file raises SecurityException. */
        fun open(file: File): PdfPages? = try {
            val source = file.inputStream()
            try {
                val stamp = Os.fstat(source.fd)
                val renderer = ParcelFileDescriptor.dup(source.fd).renderer()
                try {
                    PdfPages(renderer, source, stamp).also { check(it.count > 0) }
                } catch (e: Throwable) { renderer.close(); throw e }
            } catch (e: Throwable) { source.close(); throw e }
        } catch (e: SecurityException) { throw e } catch (_: Exception) { null }
    }
}
