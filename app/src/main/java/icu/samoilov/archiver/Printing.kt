package icu.samoilov.archiver

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Paint
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import android.print.pdf.PrintedPdfDocument
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/** The window of the phone itself does the printing: it knows the printers, we only give it pages. */
internal fun printPdf(context: Context, name: String, file: File, count: Int) {
    // Open from the start: a copy taken out of an archive may go while the window is still there.
    val source = file.inputStream()
    context.getSystemService(PrintManager::class.java).print(name, object : Printing(name, count) {
        override fun onFinish() { super.onFinish(); source.close() }
        override suspend fun write(out: FileOutputStream, check: () -> Unit) = source.copy(out, check)
    }, null)
}

private fun FileInputStream.copy(out: FileOutputStream, check: () -> Unit) {
    val bytes = java.nio.ByteBuffer.allocate(1 shl 18)
    var at = 0L
    while (true) {
        check()
        bytes.clear()
        val n = channel.read(bytes, at)
        if (n < 0) return
        at += n
        bytes.flip()
        while (bytes.hasRemaining()) out.channel.write(bytes)
    }
}

internal fun printPicture(context: Context, name: String, file: File) {
    context.getSystemService(PrintManager::class.java).print(name, object : Printing(name, 1) {
        private var picture: Bitmap? = null
        override fun onFinish() { super.onFinish(); picture = null }
        override suspend fun write(out: FileOutputStream, check: () -> Unit) {
            val bitmap = picture ?: decodePhoto(file, 12_000_000).also { picture = it }
            check()
            val document = PrintedPdfDocument(context, attributes!!)
            try {
                val page = document.startPage(0)
                val room = page.info.contentRect
                // The long side goes along the long side of the paper.
                val turned = (bitmap.width > bitmap.height) != (room.width() > room.height())
                val (w, h) = if (turned) bitmap.height to bitmap.width else bitmap.width to bitmap.height
                val by = minOf(room.width().toFloat() / w, room.height().toFloat() / h)
                val matrix = Matrix().apply {
                    postTranslate(-bitmap.width / 2f, -bitmap.height / 2f)
                    if (turned) postRotate(90f)
                    postScale(by, by)
                    postTranslate(room.exactCenterX(), room.exactCenterY())
                }
                page.canvas.drawBitmap(bitmap, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
                document.finishPage(page)
                document.writeTo(out)
            } finally { document.close() }
        }
    }, PrintAttributes.Builder().setColorMode(PrintAttributes.COLOR_MODE_COLOR).build())
}

private abstract class Printing(private val name: String, private val count: Int) : PrintDocumentAdapter() {
    protected var attributes: PrintAttributes? = null
    private var job: Job? = null

    abstract suspend fun write(out: FileOutputStream, check: () -> Unit)

    override fun onLayout(old: PrintAttributes?, new: PrintAttributes, signal: CancellationSignal, callback: LayoutResultCallback, extras: Bundle?) {
        if (signal.isCanceled) { callback.onLayoutCancelled(); return }
        attributes = new
        val title = if (name.endsWith(".pdf", true)) name else "$name.pdf"
        callback.onLayoutFinished(PrintDocumentInfo.Builder(title).setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT).setPageCount(count).build(), old != new)
    }

    override fun onWrite(pages: Array<out PageRange>, target: ParcelFileDescriptor, signal: CancellationSignal, callback: WriteResultCallback) {
        job = process.launch {
            try {
                withContext(Dispatchers.IO) { FileOutputStream(target.fileDescriptor).use { write(it) { ensureActive(); if (signal.isCanceled) throw CancellationException() } } }
                callback.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
            } catch (_: CancellationException) { callback.onWriteCancelled() }
            catch (_: Exception) { callback.onWriteFailed(null) }
            catch (_: OutOfMemoryError) { callback.onWriteFailed(null) }
        }
    }

    override fun onFinish() { job?.cancel() }
}
