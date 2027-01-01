package icu.samoilov.archiver

import android.graphics.*
import android.media.ExifInterface
import android.media.ExifInterface.*
import icu.samoilov.archiver.engine.ArchiveError
import icu.samoilov.archiver.engine.Step
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files

private val tags = listOf(TAG_DATETIME, TAG_DATETIME_ORIGINAL, TAG_DATETIME_DIGITIZED, TAG_SUBSEC_TIME_ORIGINAL,
    TAG_MAKE, TAG_MODEL, TAG_F_NUMBER, TAG_FOCAL_LENGTH, TAG_EXPOSURE_TIME, TAG_ISO_SPEED_RATINGS, TAG_FLASH,
    TAG_WHITE_BALANCE, TAG_GPS_LATITUDE, TAG_GPS_LATITUDE_REF, TAG_GPS_LONGITUDE, TAG_GPS_LONGITUDE_REF,
    TAG_GPS_ALTITUDE, TAG_GPS_ALTITUDE_REF, TAG_GPS_DATESTAMP, TAG_GPS_TIMESTAMP)

private fun ExifInterface.copyTags(file: File) {
    val values = tags.mapNotNull { tag -> getAttribute(tag)?.let { tag to it } }
    if (values.isEmpty()) return
    val target = ExifInterface(file)
    for ((tag, value) in values) target.setAttribute(tag, value)
    target.setAttribute(TAG_ORIENTATION, null)
    target.saveAttributes()
}

private fun Bitmap.transparent(cancel: () -> Unit): Boolean {
    if (!hasAlpha()) return false
    val row = IntArray(width)
    for (y in 0 until height) {
        cancel()
        getPixels(row, 0, width, 0, y, width, 1)
        if (transparent(row)) return true
    }
    return false
}

internal class LargePhoto : IOException()

private fun PhotoSize.encode(file: File, options: BitmapFactory.Options, orientation: Int, out: OutputStream, cancel: () -> Unit): Boolean {
    val size = pixels(options.outWidth, options.outHeight)
    if (!fitsPhoto(options.outWidth, options.outHeight, options.inSampleSize, Runtime.getRuntime().maxMemory())) throw LargePhoto()
    options.inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
    val source = BitmapFactory.decodeFile(file.path, options) ?: throw IOException()
    try {
        cancel()
        val png = source.transparent(cancel)
        val matrix = Matrix().apply {
            setScale(size.width.toFloat() / source.width, size.height.toFloat() / source.height)
            when (orientation) {
                2 -> postScale(-1f, 1f)
                3 -> postRotate(180f)
                4 -> postScale(1f, -1f)
                5 -> { postRotate(90f); postScale(-1f, 1f) }
                6 -> postRotate(90f)
                7 -> { postRotate(90f); postScale(1f, -1f) }
                8 -> postRotate(-90f)
            }
        }
        var bitmap = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
        if (mark.isNotEmpty()) {
            if (!bitmap.isMutable) {
                if (bitmap !== source) source.recycle()
                val copy = bitmap.copy(Bitmap.Config.ARGB_8888, true) ?: throw IOException()
                bitmap.recycle()
                bitmap = copy
            }
            bitmap.stamp(mark, cancel)
        }
        try {
            cancel()
            if (!bitmap.compress(if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, quality, out)) throw IOException()
        } finally { if (bitmap !== source) bitmap.recycle() }
        return png
    } finally { source.recycle() }
}

/** Across the whole picture: a mark in the corner is cut off in a moment. */
private fun Bitmap.stamp(text: String, cancel: () -> Unit) {
    val canvas = Canvas(this)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = maxOf(width, height) / 28f; typeface = Typeface.DEFAULT_BOLD }
    val reach = kotlin.math.hypot(width.toFloat(), height.toFloat()) / 2
    val step = paint.measureText(text) + paint.textSize * 2
    val line = paint.textSize * 4
    canvas.translate(width / 2f, height / 2f)
    canvas.rotate(-30f)
    var y = -reach
    var row = 0
    while (y < reach + line) {
        cancel()
        var x = -reach - if (row++ % 2 == 0) 0f else step / 2
        while (x < reach) {
            // Seen on white and on black.
            paint.style = Paint.Style.STROKE; paint.strokeWidth = paint.textSize / 14; paint.color = Color.argb(70, 0, 0, 0)
            canvas.drawText(text, x, y, paint)
            paint.style = Paint.Style.FILL; paint.color = Color.argb(95, 255, 255, 255)
            canvas.drawText(text, x, y, paint)
            x += step
        }
        y += line
    }
}

// The estimate uses the same encoder and counts its bytes without saving a file.
private fun PhotoSize.make(file: File, target: File?, cancel: () -> Unit): Pair<String, Long> {
    val old = file.length()
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, options)
    val side = maxOf(options.outWidth, options.outHeight)
    if (options.outWidth <= 0 || options.outHeight <= 0) throw IOException()
    options.inJustDecodeBounds = false
    options.inSampleSize = sampleSize(options.outWidth, options.outHeight, limit)
    val exif = ExifInterface(file)
    val orientation = exif.getAttributeInt(TAG_ORIENTATION, 1)
    val turned = orientation in 2..8
    val same = limit == 0 || side <= limit
    val jpeg = options.outMimeType == "image/jpeg"
    val whole = !turned && remove && limit == 0 && mark.isEmpty()
    var count = 0L
    val counter = object : OutputStream() {
        override fun write(b: Int) { count++ }
        override fun write(b: ByteArray, off: Int, len: Int) { count += len }
    }
    fun write(strip: Boolean) = (target?.outputStream() ?: counter).buffered(65536).use { out ->
        if (strip) {
            file.inputStream().buffered(65536).use { if (jpeg) stripJpeg(it, out, cancel) else stripPng(it, out, cancel) }
            false
        } else encode(file, options, orientation, out, cancel)
    }
    fun stripped() = try { write(true) } catch (_: BadProfile) {
        cancel()
        count = 0
        write(false)
    }
    val lossless = whole && (jpeg || options.outMimeType == "image/png")
    val png = if (lossless) { stripped(); !jpeg } else write(false)
    cancel()
    if (!remove && target != null) exif.copyTags(target)
    val made = target?.length() ?: count
    if (original(same, turned, old, made)) {
        if (target != null) file.inputStream().use { input ->
            target.outputStream().use { out ->
                val bytes = ByteArray(65536)
                while (true) {
                    cancel()
                    val n = input.read(bytes)
                    if (n < 0) break
                    out.write(bytes, 0, n)
                }
            }
        }
        return Storage.safe(file.name) to old
    }
    if (same && !turned && jpeg && remove && mark.isEmpty() && !lossless && made > old) {
        count = 0
        stripped()
    }
    return photoName(file, png) to (target?.length() ?: count)
}

// Changing the options while a decode finishes must not hold two photos in memory.
private val processing = Mutex()

/** @return the name for the copy */
internal suspend fun PhotoSize.produce(file: File, target: File, cancel: () -> Unit) = processing.withLock { make(file, target, cancel).first }

internal suspend fun estimate(files: List<File>, size: PhotoSize) = withContext(Dispatchers.IO) {
    processing.withLock {
        val total = files.sumOf { ensureActive(); it.length() }
        val sample = files.first()
        val length = sample.length().coerceAtLeast(1)
        val made = size.make(sample, null) { ensureActive() }.second
        total to (total.toDouble() * made / length).toLong()
    }
}

internal fun ArchiverModel.lighten(files: List<File>, size: PhotoSize, share: Boolean) {
    if (share && files.size > ArchiverModel.SHARED) { showing.shareLimit(files.size); return }
    val home = if (share) opened else folder ?: return
    val still = documents.current()
    work(R.string.saving, into = home) {
        if (!share) scratch.checkPlace(home)
        if (!still()) return@work
        val part = withContext(NonCancellable + Dispatchers.IO) { scratch.temporary(home, own = share) }
        try {
            val (dir, made) = withContext(Dispatchers.IO) {
                if (share) home.mkdirs()
                Files.createDirectory(part.toPath())
                val dir = if (share) home.resolve(System.nanoTime().toString()) else home.resolve(words(R.string.lighter_folder))
                val output = part.resolve("copies").also { Files.createDirectory(it.toPath()) }
                val next = part.resolve("photo")
                val made = files.mapIndexed { i, file ->
                    ensureActive()
                    val name = try {
                        processing.withLock { size.make(file, next) { ensureActive() }.first }
                    } catch (e: CancellationException) { throw e }
                    catch (_: LargePhoto) { throw ArchiveError(words(R.string.lighter_too_large, file.name)) }
                    catch (_: Exception) { throw ArchiveError(words(R.string.lighter_failed, file.name)) }
                    ensureActive()
                    val target = Storage.free(output, name)
                    Files.move(next.toPath(), target.toPath())
                    advance(Step(((i + 1L) * 100 / files.size).toInt()))
                    target
                }
                if (!withContext(Dispatchers.Main) { still() }) throw CancellationException()
                if (share || !dir.exists()) {
                    Files.move(output.toPath(), dir.toPath())
                    if (!share) media.added(dir)
                } else {
                    if (!dir.isDirectory || Files.isSymbolicLink(dir.toPath())) throw ArchiveError(words(R.string.no_place))
                    for (file in made) {
                        ensureActive()
                        val target = Storage.free(dir, file.name)
                        Files.move(file.toPath(), target.toPath())
                        media.added(target)
                    }
                }
                dir to made
            }
            if (!still()) return@work
            if (share) {
                copies += dir
                showing.shareSelected(made.map { dir.resolve(it.name) })
            } else {
                dropSelection()
                message = words(R.string.saved, dir.path)
            }
        } finally { withContext(NonCancellable + Dispatchers.IO) { scratch.discard(part, false) } }
    }
}
