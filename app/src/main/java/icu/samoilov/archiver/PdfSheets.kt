package icu.samoilov.archiver

import android.graphics.Bitmap
import android.graphics.RectF
import kotlin.math.max
import kotlin.math.min

/** One page on a sheet, in fractions of the sheet. @property crop what is shown of the page, in fractions of it */
internal class PdfSlot(val page: Int, val place: RectF, val crop: RectF)
/** One or two pages that stand side by side. @property ratio height to width */
internal class PdfSheet(val slots: List<PdfSlot>, val ratio: Float)

internal enum class Spread { Off, Pairs, Cover }

/** Which pages stand together. Null is an empty place beside the cover or the last page. */
internal fun sheets(count: Int, spread: Spread): List<List<Int?>> = when (spread) {
    Spread.Off -> List(count) { listOf(it) }
    Spread.Pairs -> (0 until count step 2).map { listOf(it, (it + 1).takeIf { next -> next < count }) }
    Spread.Cover -> listOf(listOf(null, 0)) + (1 until count step 2).map { listOf(it, (it + 1).takeIf { next -> next < count }) }
}

internal fun sheetOf(page: Int, spread: Spread) = when (spread) {
    Spread.Off -> page
    Spread.Pairs -> page / 2
    Spread.Cover -> (page + 1) / 2
}

/**
 * Pages of one sheet get one height, whatever their own sizes are.
 * @param sizes of what is shown, in any unit, null for an empty place
 * @return left and right edges in fractions of the width, and the ratio of the sheet
 */
internal fun arrange(sizes: List<Pair<Float, Float>?>): Pair<List<Pair<Float, Float>>, Float> {
    val shapes = sizes.map { it?.let { (w, h) -> w / h } }
    val known = shapes.filterNotNull()
    val widths = shapes.map { it ?: known.max() }
    val total = widths.sum()
    var x = 0f
    return widths.map { w -> (x / total to (x + w) / total).also { x += w } } to 1 / total
}

/** Where something is printed on a page, in fractions of it. All of it when the page is blank. */
internal fun inked(pixels: IntArray, width: Int, height: Int): RectF {
    var left = width; var right = -1; var top = height; var bottom = -1
    for (y in 0 until height) for (x in 0 until width) {
        val p = pixels[y * width + x]
        // Paper is rarely quite white in scans.
        if ((p shr 16 and 255) + (p shr 8 and 255) + (p and 255) > 3 * 225) continue
        left = min(left, x); right = max(right, x); top = min(top, y); bottom = max(bottom, y)
    }
    if (right < 0) return box(0f, 0f, 1f, 1f)
    return box(left.toFloat() / width, top.toFloat() / height, (right + 1f) / width, (bottom + 1f) / height)
}

/** android.graphics.RectF has no code in unit tests, its fields do work. */
internal fun box(left: Float, top: Float, right: Float, bottom: Float) = RectF().apply { this.left = left; this.top = top; this.right = right; this.bottom = bottom }

/** All of [a] and [b], with a little paper around. */
internal fun framed(a: RectF, others: List<RectF>, air: Float = 0.02f): RectF {
    val left = min(a.left, others.minOfOrNull { it.left } ?: 1f)
    val right = max(a.right, others.maxOfOrNull { it.right } ?: 0f)
    return box((left - air).coerceAtLeast(0f), (a.top - air).coerceAtLeast(0f), (right + air).coerceAtMost(1f), (a.bottom + air).coerceAtMost(1f))
}

internal fun Bitmap.ink(): RectF {
    val pixels = IntArray(width * height)
    getPixels(pixels, 0, width, 0, 0, width, height)
    return inked(pixels, width, height)
}
