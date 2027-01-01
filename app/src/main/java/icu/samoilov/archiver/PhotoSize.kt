package icu.samoilov.archiver

import icu.samoilov.archiver.scan.SheetSize
import java.io.File
import kotlin.math.roundToInt

private val photos = setOf("jpg", "jpeg", "png", "webp", "heic")
internal fun canLighten(file: File) = file.extension.lowercase() in photos

internal data class PhotoSize(val limit: Int = 1600, val quality: Int = 85, val remove: Boolean = true) {
    fun pixels(width: Int, height: Int): SheetSize {
        val side = maxOf(width, height)
        if (limit == 0 || side <= limit) return SheetSize(width, height)
        fun scale(n: Int) = (n.toDouble() * limit / side).roundToInt().coerceAtLeast(1)
        return SheetSize(scale(width), scale(height))
    }

    fun original(same: Boolean, turned: Boolean, old: Long, made: Long) = same && !turned && !remove && made > old
}

internal fun sampleSize(width: Int, height: Int, limit: Int): Int {
    var sample = 1
    if (limit > 0) while (maxOf(width, height) / sample / 2 >= limit) sample *= 2
    return sample
}

internal fun photoName(file: File, png: Boolean) = Storage.safe(file.nameWithoutExtension.ifBlank { file.name }) + if (png) ".png" else ".jpg"
