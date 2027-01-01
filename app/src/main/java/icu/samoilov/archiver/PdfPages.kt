package icu.samoilov.archiver

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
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

    /** The page as big as fits into [width] by [height], times [scale]: letters stay sharp when it is brought closer. Null when it cannot be drawn. */
    suspend fun page(number: Int, width: Int, height: Int, scale: Float, hits: List<PdfMatch>? = null, active: PdfMatch? = null): ImageBitmap? = turn.withLock {
        if (closed) null else withContext(Dispatchers.IO) {
            try {
                renderer.openPage(number).use { page ->
                    val by = minOf(width / page.width.toFloat() * scale, height / page.height.toFloat() * scale, sqrt(MOST / (page.width.toFloat() * page.height)))
                    val bitmap = Bitmap.createBitmap((page.width * by).toInt().coerceAtLeast(1), (page.height * by).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                    // Pages do not say they are white.
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    if (!hits.isNullOrEmpty()) {
                        val canvas = Canvas(bitmap)
                        canvas.scale(bitmap.width.toFloat() / page.width, bitmap.height.toFloat() / page.height)
                        val paint = Paint()
                        for (hit in hits) {
                            ensureActive()
                            paint.color = if (hit === active) 0x99ff8800.toInt() else 0x66ffda00
                            hit.boxes.forEach { canvas.drawRect(it, paint) }
                        }
                    }
                    bitmap.asImageBitmap()
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }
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
