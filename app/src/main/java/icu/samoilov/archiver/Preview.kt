package icu.samoilov.archiver

import android.graphics.ImageDecoder
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import icu.samoilov.archiver.engine.NameDetector
import icu.samoilov.archiver.engine.NameEncoding
import java.io.File

/** What the app shows itself, so that nothing from an archive has to go to another app. */
object Preview {
    private const val SIDE = 2400
    /** Longer texts are for an app made for them. */
    const val TEXT = 2L shl 20

    private val pictures = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "avif")
    private val texts = setOf("txt", "md", "log", "csv", "tsv", "json", "xml", "ini", "cfg", "conf", "nfo", "diz", "srt", "yml", "yaml", "lrc", "cue", "m3u", "m3u8")

    /** Columns and indents only show in letters of one width. */
    private val columns = setOf("log", "json", "csv", "tsv", "xml", "ini", "cfg", "conf", "yml", "yaml", "nfo", "diz")

    private fun kind(name: String) = name.substringAfterLast('.', "").lowercase()
    fun isPicture(name: String) = kind(name) in pictures
    fun isText(name: String) = kind(name) in texts || name.substringAfterLast('/').lowercase() in setOf("readme", "license", "changelog")

    fun hasColumns(name: String) = kind(name) in columns

    fun isPdf(name: String) = kind(name) == "pdf"
    /** Whether it is worth trying: what is inside may still turn out to be something else. */
    fun shows(name: String, size: Long) = isPicture(name) || isPdf(name) || isText(name) && size <= TEXT

    /** @return null for a file that only looks like a picture. */
    fun picture(file: File): ImageBitmap? = try {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
            // A photo of 200 megapixels is far more than the screen shows and the memory holds.
            var sample = 1
            while (maxOf(info.size.width, info.size.height) / sample > SIDE) sample *= 2
            decoder.setTargetSampleSize(sample)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }.asImageBitmap()
    } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }

    /** @property sample a line to try encodings on, null when the text says itself what it is in */
    class Text(val lines: List<String>, val encoding: NameEncoding?, val sample: String?)

    /** @param chosen what the user picked, or null to detect it */
    fun text(bytes: ByteArray, languages: List<String>, chosen: NameEncoding? = null): Text {
        fun starts(vararg mark: Int) = bytes.size >= mark.size && mark.indices.all { bytes[it].toInt() and 0xFF == mark[it] }
        val declared = when {
            starts(0xEF, 0xBB, 0xBF) -> String(bytes, 3, bytes.size - 3)
            starts(0xFF, 0xFE) -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
            starts(0xFE, 0xFF) -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            else -> NameEncoding.Utf8.decode(bytes).takeIf { chosen == null }
        }
        if (declared != null) return Text(declared.lines(), null, null)
        // To the detector a line is a name like any other.
        val raw = NameDetector.raw(bytes).lines().map { it.trim() }.filter(NameDetector::isRaw)
        val encoding = chosen ?: NameDetector.detect(raw.take(400), languages) ?: NameEncoding.Utf8
        return Text(encoding.decode(bytes).orEmpty().ifEmpty { String(bytes) }.lines(), encoding, NameDetector.sample(raw.take(400).map { it.replace('/', ' ').take(80) }))
    }
}
