package icu.samoilov.archiver.scan

import android.graphics.*
import android.media.ExifInterface
import icu.samoilov.archiver.DocPage
import icu.samoilov.archiver.Paper
import icu.samoilov.archiver.paper
import icu.samoilov.archiver.sourcePoints
import icu.samoilov.archiver.whole
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

private fun DocPage.matrix(w: Int, h: Int, orientation: Int, size: SheetSize): Matrix {
    val src = sourcePoints(w, h, orientation)
    val right = size.width.toFloat()
    val bottom = size.height.toFloat()
    val dst = floatArrayOf(0f, 0f, right, 0f, right, bottom, 0f, bottom)
    return Matrix().apply { check(setPolyToPoly(src, 0, dst, 0, 4)) }
}

private fun DocPage.draw(w: Int, h: Int, exif: Int, limit: Int, check: () -> Unit, paint: (Canvas, Paint, Paper) -> Unit): Pair<Bitmap, Paper> {
    val swapped = (exif in 5..8) != (turn % 180 != 0)
    val page = if (swapped) paper(h, w, frame, limit) else paper(w, h, frame, limit)
    val size = page.pixels
    val image = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
    image.eraseColor(Color.WHITE)
    val canvas = Canvas(image)
    canvas.concat(matrix(w, h, exif, size))
    paint(canvas, Paint(Paint.FILTER_BITMAP_FLAG), page)
    look?.rows(size.width, size.height, { y, row ->
        check()
        image.getPixels(row, 0, size.width, 0, y, size.width, 1)
    }, { y, row -> image.setPixels(row, 0, size.width, 0, y, size.width, 1) })
    return image to page
}

internal fun smallPhoto(file: File, limit: Int): Bitmap =
    ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
        val size = paper(info.size.width, info.size.height, whole, limit).pixels
        decoder.setTargetSize(size.width, size.height)
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }

internal fun DocPage.preview(source: Bitmap, check: () -> Unit): Bitmap =
    draw(source.width, source.height, 1, 1200, check) { canvas, paint, _ -> canvas.drawBitmap(source, 0f, 0f, paint) }.first

internal fun Bitmap.sheet(check: () -> Unit): Quad {
    val luma = ByteArray(width * height)
    val row = IntArray(width)
    for (y in 0 until height) {
        check()
        getPixels(row, 0, width, 0, y, width, 1)
        row.forEachIndexed { x, c -> luma[y * width + x] = ((Color.red(c) * 77 + Color.green(c) * 150 + Color.blue(c) * 29) shr 8).toByte() }
    }
    return findSheet(luma, width, height, check) ?: whole
}

@Suppress("DEPRECATION")
private fun DocPage.full(check: () -> Unit): Pair<Bitmap, Paper> {
    val decoder = try { BitmapRegionDecoder.newInstance(file.path, false) } catch (_: IOException) { null }
    if (decoder == null) {
        // Some formats only have a whole-image decoder. Ask it for the final resolution.
        val source = smallPhoto(file, 3508)
        return try {
            draw(source.width, source.height, 1, 3508, check) { canvas, paint, _ -> canvas.drawBitmap(source, 0f, 0f, paint) }
        } finally { source.recycle() }
    }
    try {
        val exif = try { ExifInterface(file).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) } catch (_: IOException) { 1 }
        val w = decoder.width
        val h = decoder.height
        return draw(w, h, exif, 3508, check) { canvas, paint, _ ->
            val options = BitmapFactory.Options().apply { inSampleSize = 1 }
            while (maxOf(w, h) / options.inSampleSize > 7016 && frame == whole) options.inSampleSize *= 2
            val step = 1024 * options.inSampleSize
            // Keep just one tile alongside the output. Overlap for bilinear sampling.
            for (y in 0 until h step step) for (x in 0 until w step step) {
                check()
                val r = Rect(x, y, minOf(w, x + step), minOf(h, y + step))
                if (canvas.quickReject(RectF(r))) continue
                val area = Rect(r).apply { inset(-options.inSampleSize, -options.inSampleSize); check(intersect(0, 0, w, h)) }
                val tile = checkNotNull(decoder.decodeRegion(area, options))
                canvas.save()
                canvas.clipRect(r)
                canvas.drawBitmap(tile, null, area, paint)
                canvas.restore()
                tile.recycle()
            }
        }
    } finally { decoder.recycle() }
}

internal fun writePhotos(file: File, photos: List<DocPage>, quality: Int, check: () -> Unit, progress: (Int) -> Unit) {
    file.outputStream().buffered().use { out ->
        val pdf = PdfWriter(out, check)
        for ((i, photo) in photos.withIndex()) {
            check()
            val (bitmap, page) = photo.full(check)
            try {
                if (photo.look == Looks.BlackWhite) {
                    val w = bitmap.width
                    val stride = (w + 7) / 8
                    val bits = ByteArray(stride * bitmap.height)
                    val row = IntArray(w)
                    for (y in 0 until bitmap.height) {
                        check()
                        bitmap.getPixels(row, 0, w, 0, y, w, 1)
                        for (x in row.indices) if (row[x] and 1 != 0) {
                            val at = y * stride + x / 8
                            bits[at] = (bits[at].toInt() or (128 shr (x % 8))).toByte()
                        }
                    }
                    pdf.mono(bits, w, bitmap.height, page.width, page.height)
                } else {
                    val data = ByteArrayOutputStream()
                    check(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, data))
                    pdf.jpeg(data.toByteArray(), page.width, page.height)
                }
            } finally { bitmap.recycle() }
            progress(i + 1)
        }
        pdf.finish()
    }
}
