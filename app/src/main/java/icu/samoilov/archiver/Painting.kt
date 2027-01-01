package icu.samoilov.archiver

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Path
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import icu.samoilov.archiver.engine.ArchiveError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

/** What is put over a picture. All places are fractions of it. */
internal sealed interface Cover { val color: Int }
internal class Patch(val area: Rect, override val color: Int) : Cover
/** @property width as a fraction of the width of the picture */
internal class Stroke(val points: List<Offset>, val width: Float, override val color: Int) : Cover

/** A picture being cropped and painted over. The file itself is only read. */
internal class Painting(val item: ArchiverModel.Shown, val file: File, val home: File) {
    class State(val covers: List<Cover> = emptyList(), val crop: Rect = Rect(0f, 0f, 1f, 1f))
    var now by mutableStateOf(State()); private set
    private var past by mutableStateOf<List<State>>(emptyList())
    val changed get() = past.isNotEmpty()
    var leaving by mutableStateOf(false)

    fun add(cover: Cover) = put(State(now.covers + cover, now.crop))
    fun crop(area: Rect) { if (area != now.crop) put(State(now.covers, area)) }
    fun undo() { now = past.lastOrNull() ?: return; past = past.dropLast(1) }
    private fun put(next: State) { past = past + now; now = next }
}

/** Whole dots, none of them covered by half. Left, top, right, bottom. */
internal fun dots(area: Rect, width: Int, height: Int): IntArray {
    val left = floor(area.left * width).toInt().coerceIn(0, width - 1)
    val top = floor(area.top * height).toInt().coerceIn(0, height - 1)
    return intArrayOf(left, top, ceil(area.right * width).toInt().coerceIn(left + 1, width), ceil(area.bottom * height).toInt().coerceIn(top + 1, height))
}

private const val MOST = 32_000_000L

internal fun decodePhoto(file: File, most: Long = MOST): Bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    decoder.isMutableRequired = true
    val (w, h) = info.size.width to info.size.height
    val all = w.toLong() * h
    if (all > most) sqrt(most.toDouble() / all).let { decoder.setTargetSize((w * it).toInt().coerceAtLeast(1), (h * it).toInt().coerceAtLeast(1)) }
}

/** An HDR photo carries a second, smaller picture of how bright it is: what is painted over would still be seen in it. */
private fun Bitmap.plain() { if (Build.VERSION.SDK_INT >= 34) gainmap = null }

/** The dots below the paint are replaced, not hidden: there is nothing to uncover in the new file. */
private fun Bitmap.cover(covers: List<Cover>) {
    val canvas = Canvas(this)
    for (cover in covers) {
        // Soft edges would leave a trace of what is below them.
        val paint = Paint().apply { color = cover.color; isAntiAlias = false }
        when (cover) {
            is Patch -> dots(cover.area, width, height).let { (l, t, r, b) -> canvas.drawRect(l.toFloat(), t.toFloat(), r.toFloat(), b.toFloat(), paint) }
            is Stroke -> {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = cover.width * width
                paint.strokeCap = Paint.Cap.ROUND
                paint.strokeJoin = Paint.Join.ROUND
                val path = Path()
                cover.points.forEachIndexed { i, p -> if (i == 0) path.moveTo(p.x * width, p.y * height) else path.lineTo(p.x * width, p.y * height) }
                if (cover.points.size == 1) path.lineTo(cover.points[0].x * width + .1f, cover.points[0].y * height)
                canvas.drawPath(path, paint)
            }
        }
    }
}

internal suspend fun ArchiverModel.startPainting(item: ArchiverModel.Shown, view: ArchiverModel.Pictures) {
    val file = showing.picture(item, view.folder) ?: run { message = words(R.string.no_picture); return }
    val home = when {
        item.entry != null -> archive?.home ?: Storage.downloads
        showing.borrowed(item) -> Storage.downloads
        else -> file.parentFile ?: Storage.downloads
    }
    if (viewing === view) painting = Painting(item, file, home)
}

internal fun ArchiverModel.savePainting(p: Painting) {
    val state = p.now
    work(R.string.saving, into = p.home) {
        scratch.checkPlace(p.home)
        val part = scratch.temporary(p.home)
        try {
            val target = withContext(Dispatchers.IO) {
                part.mkdirs()
                val made = part.resolve("picture")
                val whole = try { decodePhoto(p.file) } catch (_: IOException) { throw ArchiveError(words(R.string.no_picture)) }
                // Nothing of the old file goes along: neither its small preview, nor the place it was taken at.
                val lossless = whole.hasAlpha() || !p.file.name.substringAfterLast('.').lowercase().let { it == "jpg" || it == "jpeg" || it == "heic" || it == "heif" }
                try {
                    ensureActive()
                    whole.plain()
                    whole.cover(state.covers)
                    val (l, t, r, b) = dots(state.crop, whole.width, whole.height)
                    val out = Bitmap.createBitmap(whole, l, t, r - l, b - t)
                    try {
                        ensureActive()
                        out.plain()
                        val done = made.outputStream().use { out.compress(if (lossless) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 95, it) }
                        if (!done) throw IOException()
                    } finally { if (out !== whole) out.recycle() }
                } finally { whole.recycle() }
                val name = Storage.safe(p.item.name.substringBeforeLast('.')) + " " + words(R.string.paint_suffix) + if (lossless) ".png" else ".jpg"
                Storage.free(p.home, name).also { Files.move(made.toPath(), it.toPath()) }
            }
            media.added(target)
            message = words(R.string.saved, Storage.place(app(), target))
            if (painting === p) showing.painted(target)
        } finally { scratch.discard(part, false) }
    }
}
