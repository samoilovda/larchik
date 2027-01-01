package icu.samoilov.archiver

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import icu.samoilov.archiver.engine.Docs
import icu.samoilov.archiver.scan.SheetSize
import java.io.File
import kotlin.math.roundToInt

internal fun File.renderer() = ParcelFileDescriptor.open(this, ParcelFileDescriptor.MODE_READ_ONLY).renderer()

internal fun ParcelFileDescriptor.renderer() = try { PdfRenderer(this) } catch (e: Throwable) { close(); throw e }

internal fun PdfRenderer.Page.render(size: SheetSize): Bitmap {
    val bitmap = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
    bitmap.eraseColor(Color.WHITE)
    render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
    return bitmap
}

private fun PdfRenderer.Page.sample(size: SheetSize): IntArray {
    val bitmap = render(size)
    val pixels = IntArray(size.width * size.height)
    bitmap.getPixels(pixels, 0, size.width, 0, 0, size.width, size.height)
    bitmap.recycle()
    return pixels
}

internal fun verifyPdf(file: File, count: Int, picks: List<Docs.Pick>, marks: Map<Int, Mark>, check: () -> Unit, progress: (Int) -> Unit) {
    file.renderer().use { output ->
        check(output.pageCount == count)
        val sample = renderIndices(count)
        var source: PdfRenderer? = null
        var last: File? = null
        try {
            for ((i, pick) in picks.withIndex()) {
                check()
                if (pick.source != last) {
                    source?.close()
                    source = null
                    source = pick.source.renderer()
                    last = pick.source
                }
                checkNotNull(source).openPage(pick.page - 1).use { old ->
                    output.openPage(i).use { new ->
                        val swap = pick.turn % 180 != 0
                        check(old.width == (if (swap) new.height else new.width) && old.height == (if (swap) new.width else new.height))
                        val mark = marks[i + 1]
                        if (mark != null || i in sample) {
                            val ratio = (if (mark == null) 64.0 else 1536.0) / maxOf(old.width, old.height)
                            fun side(n: Int) = (n * ratio).roundToInt().coerceAtLeast(1)
                            val w = side(old.width)
                            val h = side(old.height)
                            val before = old.sample(SheetSize(w, h))
                            val after = new.sample(if (swap) SheetSize(h, w) else SheetSize(w, h))
                            if (mark == null) check(sameRender(before, after, w, pick.turn))
                            else check(sameStamp(before, after, w, mark, check))
                        }
                    }
                }
                progress(i + 1)
            }
        } finally { source?.close() }
    }
}

internal fun savePicture(file: File, number: Int, target: File) {
    file.renderer().use { pdf ->
        pdf.openPage(number).use { page ->
            val size = pngSize(page.width, page.height)
            val image = page.render(size)
            try { target.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
            finally { image.recycle() }
        }
    }
}
