package icu.samoilov.archiver

import android.graphics.ImageDecoder
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import icu.samoilov.archiver.engine.NameDetector
import icu.samoilov.archiver.engine.NameEncoding
import java.io.File
import java.io.RandomAccessFile

/** What the app shows itself, so that nothing from an archive has to go to another app. */
object Preview {
    const val SIDE = 2400
    /** Of longer texts the beginning or the end is shown. */
    const val TEXT = 2L shl 20
    /** Longer lines are shown in several: one of a megabyte would stop the screen. */
    private const val LINE = 2000

    private val pictures = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "avif")
    /** Drawn by [icu.samoilov.archiver.engine.Docs]: Android itself does not read them. */
    private val drawings = setOf("svg", "svgz")
    private val texts = setOf("txt", "md", "log", "csv", "tsv", "json", "xml", "ini", "cfg", "conf", "nfo", "diz", "srt", "yml", "yaml", "lrc", "cue", "m3u", "m3u8",
        "css", "js", "py", "kt", "kts", "java", "c", "h", "cpp", "hpp", "cs", "go", "rs", "rb", "php", "sh", "bat", "cmd", "ps1", "sql", "toml", "properties", "gradle", "diff", "patch", "vtt", "ass")

    /** Columns and indents only show in letters of one width. */
    private val columns = setOf("log", "json", "csv", "tsv", "xml", "ini", "cfg", "conf", "yml", "yaml", "nfo", "diz",
        "css", "js", "py", "kt", "kts", "java", "c", "h", "cpp", "hpp", "cs", "go", "rs", "rb", "php", "sh", "bat", "cmd", "ps1", "sql", "toml", "properties", "gradle", "diff", "patch")

    private fun kind(name: String) = name.substringAfterLast('.', "").lowercase()
    /** One that Android decodes: it can be painted over, printed and made into a PDF. */
    fun isPicture(name: String) = kind(name) in pictures
    fun isDrawing(name: String) = kind(name) in drawings
    /** Everything the viewer of pictures opens. */
    fun isViewable(name: String) = isPicture(name) || isDrawing(name)
    fun isTable(name: String) = kind(name) in setOf("csv", "tsv")
    fun isSum(name: String) = kind(name) in setOf("sha256", "sha256sum") || name.substringAfterLast('/').equals("sha256sum.txt", true)
    fun isText(name: String) = isSum(name) || kind(name) in texts || name.substringAfterLast('/').lowercase() in setOf("readme", "license", "changelog")

    fun hasColumns(name: String) = kind(name) in columns

    fun isPdf(name: String) = kind(name) == "pdf"
    /** Whether it is worth trying: what is inside may still turn out to be something else. */
    fun shows(name: String) = playable(name) || readable(name) || isViewable(name) || isPdf(name) || isText(name)

    /** @return null for a file that only looks like a picture. */
    fun picture(file: File): ImageBitmap? = picture(ImageDecoder.createSource(file))

    internal fun picture(source: ImageDecoder.Source): ImageBitmap? = try {
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            // A photo of 200 megapixels is far more than the screen shows and the memory holds.
            var sample = 1
            while (maxOf(info.size.width, info.size.height) / sample > SIDE) sample *= 2
            decoder.setTargetSampleSize(sample)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }.asImageBitmap()
    } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }

    /**
     * The whole file, or [most] bytes from its beginning or [end], cut between lines.
     * What is left out would only be half a letter or half a line.
     */
    fun bytes(file: File, end: Boolean = false, most: Int = TEXT.toInt()): ByteArray = RandomAccessFile(file, "r").use { input ->
        val size = input.length()
        if (size <= most) return ByteArray(size.toInt()).also(input::readFully)
        val mark = ByteArray(2).also(input::readFully)
        // Two bytes to a letter: a line does not end at just any byte 10.
        val wide = mark[0] == 0xFF.toByte() && mark[1] == 0xFE.toByte() || mark[0] == 0xFE.toByte() && mark[1] == 0xFF.toByte()
        val from = if (!end) 0 else (size - most).let { if (wide) it + it % 2 else it }
        input.seek(from)
        val part = ByteArray(minOf(most.toLong(), size - from).toInt()).also(input::readFully)
        when {
            wide -> if (end) mark + part else part.copyOf(part.size - part.size % 2)
            end -> {
                val line = part.indexOf('\n'.code.toByte())
                // A line without an end is cut at the first byte that begins a letter.
                part.copyOfRange(if (line in 0 until part.lastIndex) line + 1 else part.indices.first { it > 3 || part[it].toInt() and 0xC0 != 0x80 }, part.size)
            }
            else -> {
                val line = part.lastIndexOf('\n'.code.toByte())
                part.copyOf(if (line > 0) line else (part.lastIndex downTo part.size - 4).firstOrNull { part[it].toInt() and 0xC0 != 0x80 } ?: part.size)
            }
        }
    }

    /** @property whole the text as it is. @property samples lines to try encodings on, none when the text says itself what it is in. @property old not in UTF-8 */
    class Text(val whole: String, val encoding: NameEncoding?, val samples: List<String>, val old: Boolean, val charset: String = encoding?.charsetName ?: "UTF-8") {
        val lines: List<String> = whole.lines()
        /** For the screen. */
        val rows: List<String> = if (lines.none { it.length > LINE }) lines else lines.flatMap { if (it.length > LINE) it.chunked(LINE) else listOf(it) }
        val offsets = IntArray(rows.size).also { starts ->
            var at = 0
            rows.forEachIndexed { i, row ->
                starts[i] = at
                at += row.length
                if (whole.getOrNull(at) == '\r') at++
                if (whole.getOrNull(at) == '\n') at++
            }
        }

        fun rowAt(offset: Int) = offsets.binarySearch(offset).let { if (it >= 0) it else -it - 2 }

        /** Read in a wrong encoding it has holes, and saving it would lose what was there. */
        val broken = '\uFFFD' in whole
    }

    /** What to write for a new file in UTF-8. Excel only believes a table with a mark, and an XML says itself what it is in. */
    fun toUtf8(name: String, text: String): ByteArray = when (kind(name)) {
        "csv", "tsv" -> byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + text.toByteArray()
        "xml" -> text.replaceFirst(Regex("""^(\s*<\?xml[^>]*?encoding\s*=\s*["'])[^"']*"""), "$1UTF-8").toByteArray()
        else -> text.toByteArray()
    }

    private val frames = Regex("""([\u2880-\u28FF]{1,4}?)\1{2,}""")
    private val alone = Regex("""(?<![\u2880-\u28FF])[\u2880-\u28FF](?![\u2880-\u28FF])""")
    /** Frames of old tables say nothing of the language, and in another encoding they are letters. No word has the same letters three times over, so that is how they are known. */
    private fun unframed(raw: String): String = frames.replace(raw, " ").let { if (it.length == raw.length) raw else alone.replace(it, " ") }

    /** @param chosen what the user picked, or null to detect it */
    fun text(bytes: ByteArray, languages: List<String>, chosen: NameEncoding? = null): Text {
        fun starts(vararg mark: Int) = bytes.size >= mark.size && mark.indices.all { bytes[it].toInt() and 0xFF == mark[it] }
        val declared = when {
            starts(0xEF, 0xBB, 0xBF) -> String(bytes, 3, bytes.size - 3)
            starts(0xFF, 0xFE) -> return Text(String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE), null, emptyList(), true, "UTF-16 LE")
            starts(0xFE, 0xFF) -> return Text(String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE), null, emptyList(), true, "UTF-16 BE")
            else -> NameEncoding.Utf8.decode(bytes).takeIf { chosen == null }
        }
        if (declared != null) return Text(declared, null, emptyList(), false)
        // To the detector a line is a name like any other.
        val raw = unframed(NameDetector.raw(bytes)).lines().map { it.trim() }.filter(NameDetector::isRaw)
        val encoding = chosen ?: NameDetector.detect(raw.take(400), languages) ?: NameEncoding.Utf8
        return Text(encoding.decode(bytes).orEmpty().ifEmpty { String(bytes) }, encoding, NameDetector.samples(raw.take(400).map { it.replace('/', ' ').take(80) }), encoding != NameEncoding.Utf8)
    }
}
