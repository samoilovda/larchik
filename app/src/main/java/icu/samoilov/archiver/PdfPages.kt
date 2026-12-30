package icu.samoilov.archiver

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.sqrt

/** A PDF drawn by Android itself, which can have only one page open at a time. */
class PdfPages private constructor(private val renderer: PdfRenderer) {
    val count = renderer.pageCount
    private val turn = Mutex()
    private var closed = false

    /** The page as big as fits into [width] by [height], times [scale]: letters stay sharp when it is brought closer. Null when it cannot be drawn. */
    suspend fun page(number: Int, width: Int, height: Int, scale: Float): ImageBitmap? = turn.withLock {
        if (closed) null else withContext(Dispatchers.IO) {
            try {
                renderer.openPage(number).use { page ->
                    val by = minOf(width / page.width.toFloat() * scale, height / page.height.toFloat() * scale, sqrt(MOST / (page.width.toFloat() * page.height)))
                    val bitmap = Bitmap.createBitmap((page.width * by).toInt().coerceAtLeast(1), (page.height * by).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                    // Pages do not say they are white.
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bitmap.asImageBitmap()
                }
            } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }
        }
    }

    suspend fun close() = withContext(NonCancellable) { turn.withLock { if (!closed) { closed = true; withContext(Dispatchers.IO) { renderer.close() } } } }

    companion object {
        /** Dots in one page: 48 MB of memory. */
        private const val MOST = 12_000_000f

        /** @return null when it is locked with a password or damaged */
        fun open(file: File): PdfPages? {
            val source = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            val renderer = try { PdfRenderer(source) } catch (_: Exception) { source.close(); return null }
            return PdfPages(renderer).takeIf { it.count > 0 } ?: run { renderer.close(); null }
        }
    }
}
