package icu.samoilov.archiver

import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.zip.Inflater
import java.util.zip.ZipFile
import kotlin.math.ln

/** What a file really is and what it carries inside, told by its bytes and not by its name. */
internal object Xray {
    enum class Kind(val label: String, vararg val names: String) {
        Jpeg("JPEG", "jpg", "jpeg", "jpe", "jfif"), Png("PNG", "png"), Gif("GIF", "gif"), Webp("WebP", "webp"), Bmp("BMP", "bmp"), Heif("HEIF / AVIF", "heic", "heif", "avif"),
        Pdf("PDF", "pdf", "ai"), Apk("APK", "apk"), Apps("APK set", "apks", "xapk", "apkm"), Word("Word", "docx", "docm", "dotx", "dotm"), Excel("Excel", "xlsx", "xlsm", "xltx", "xlsb", "xltm"), Slides("PowerPoint", "pptx", "pptm", "ppsx", "potx"),
        Open("OpenDocument", "odt", "ods", "odp", "odg"), Epub("EPUB", "epub"), Jar("Java", "jar", "war", "aar"),
        Zip("ZIP", "zip", "cbz", "fb2.zip", "kmz", "whl", "mcpack", "pages", "numbers", "sketch", "vsdx", "apkg", "3mf", "oxps", "xps", "ipa", "crx", "xpi"),
        Seven("7z", "7z", "cb7"), Rar("RAR", "rar", "cbr"), Gzip("gzip", "gz", "tgz", "svgz"), Bzip("bzip2", "bz2", "tbz", "tbz2"), Xz("xz", "xz", "txz"), Zstd("Zstandard", "zst", "tzst"), Tar("tar", "tar"), Cab("CAB", "cab"), Iso("ISO", "iso"),
        Raw("Canon RAW", "cr3"),
        Ole("Office 97–2003", "doc", "xls", "ppt", "msi", "msg", "pub", "vsd", "thm", "db"), Sqlite("SQLite", "db", "sqlite", "sqlite3", "db3"),
        Elf("Linux / Android program", "so", "elf", "bin", "o", ""), Exe("Windows program", "exe", "dll", "sys", "scr", "com", "ocx", "cpl", "mui"), Dex("Android code", "dex"), Script("Script", "sh", "py", "pl", "rb", "js", "bash", ""),
        Mp4("MP4", "mp4", "m4a", "m4v", "mov", "3gp", "m4b", "f4v"), Matroska("Matroska / WebM", "mkv", "webm", "mka"), Mp3("MP3", "mp3"), Flac("FLAC", "flac"), Ogg("Ogg", "ogg", "oga", "opus", "ogv"), Wave("WAV", "wav"), Avi("AVI", "avi"),
        Rtf("RTF", "rtf", "doc"), Html("HTML", "html", "htm", "xhtml", "xml"), Xml("XML", "xml", "fb2", "svg", "html", "xhtml", "kml", "gpx", "plist", "opf", "ncx", "xsl", "rss"), Ttf("Font", "ttf", "otf", "ttc", "woff", "woff2"),
        Text("Text"), Unknown("?");

        /** Opening it runs something. */
        val runs get() = this == Apk || this == Apps || this == Elf || this == Exe || this == Dex || this == Script || this == Jar
    }

    private fun ByteArray.at(from: Int, text: String) = size >= from + text.length && text.indices.all { this[from + it] == text[it].code.toByte() }
    private fun ByteArray.starts(vararg mark: Int) = size >= mark.size && mark.indices.all { this[it].toInt() and 0xFF == mark[it] }

    /** @param head the first bytes, 600 are enough for all but a tar with a long tail and an ISO */
    fun kind(head: ByteArray): Kind {
        val text = String(head, 0, minOf(head.size, 512), Charsets.ISO_8859_1).trimStart('\u00EF', '\u00BB', '\u00BF', ' ', '\r', '\n', '\t')
        return when {
            head.starts(0xFF, 0xD8, 0xFF) -> Kind.Jpeg
            head.starts(0x89, 0x50, 0x4E, 0x47) -> Kind.Png
            head.at(0, "GIF8") -> Kind.Gif
            head.at(0, "RIFF") -> when { head.at(8, "WEBP") -> Kind.Webp; head.at(8, "WAVE") -> Kind.Wave; head.at(8, "AVI ") -> Kind.Avi; else -> Kind.Unknown }
            head.at(0, "BM") && head.size > 18 && head[14].toInt() in listOf(12, 40, 52, 56, 64, 108, 124) -> Kind.Bmp
            head.at(4, "ftypcrx ") -> Kind.Raw
            head.at(4, "ftyp") -> if (listOf("heic", "heix", "hevc", "mif1", "msf1", "avif", "avis").any { head.at(8, it) }) Kind.Heif else Kind.Mp4
            // Readers forgive some rubbish before the mark, and so a PDF may begin with something else.
            text.startsWith("%PDF-") || text.contains("%PDF-1.") -> Kind.Pdf
            head.at(0, "PK\u0003\u0004") || head.at(0, "PK\u0005\u0006") || head.at(0, "PK\u0007\u0008") -> Kind.Zip
            head.starts(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C) -> Kind.Seven
            head.at(0, "Rar!\u001A\u0007") -> Kind.Rar
            head.starts(0x1F, 0x8B) -> Kind.Gzip
            head.at(0, "BZh") -> Kind.Bzip
            head.starts(0xFD, 0x37, 0x7A, 0x58, 0x5A) -> Kind.Xz
            head.starts(0x28, 0xB5, 0x2F, 0xFD) -> Kind.Zstd
            head.at(0, "MSCF") -> Kind.Cab
            head.at(257, "ustar") -> Kind.Tar
            head.starts(0xD0, 0xCF, 0x11, 0xE0) -> Kind.Ole
            head.at(0, "SQLite format 3") -> Kind.Sqlite
            head.starts(0x7F, 0x45, 0x4C, 0x46) -> Kind.Elf
            head.at(0, "MZ") -> Kind.Exe
            head.at(0, "dex\n") -> Kind.Dex
            head.starts(0x1A, 0x45, 0xDF, 0xA3) -> Kind.Matroska
            head.at(0, "ID3") || head.size > 1 && head[0] == 0xFF.toByte() && head[1].toInt() and 0xE6 == 0xE2 -> Kind.Mp3
            head.at(0, "fLaC") -> Kind.Flac
            head.at(0, "OggS") -> Kind.Ogg
            head.at(0, "{\\rtf") -> Kind.Rtf
            head.starts(0, 1, 0, 0, 0) || head.at(0, "OTTO") || head.at(0, "ttcf") || head.at(0, "wOF") -> Kind.Ttf
            text.startsWith("#!") -> Kind.Script
            text.startsWith("<!doctype html", true) || text.startsWith("<html", true) -> Kind.Html
            text.startsWith("<?xml") || text.startsWith("<svg") -> Kind.Xml
            head.isEmpty() -> Kind.Unknown
            plain(head) -> Kind.Text
            else -> Kind.Unknown
        }
    }

    /** Control characters do not occur in a text in any encoding, save for the zeros of UTF-16. */
    private fun plain(head: ByteArray): Boolean {
        if (head.starts(0xFF, 0xFE) || head.starts(0xFE, 0xFF)) return true
        return head.none { it in 0..8 || it in 14..26 || it in 28..31 }
    }

    /** ZIP is the wrapping of many kinds: the names inside tell which. */
    fun zipKind(names: Collection<String>, mime: String?): Kind = when {
        "AndroidManifest.xml" in names && names.any { it == "classes.dex" || it == "resources.arsc" || it.startsWith("lib/") || it.startsWith("META-INF/") } -> Kind.Apk
        names.any { it.endsWith(".apk") && '/' !in it } && names.any { it == "base.apk" || it == "manifest.json" || it == "info.json" || it == "toc.pb" } -> Kind.Apps
        "[Content_Types].xml" in names && names.any { it.startsWith("word/") } -> Kind.Word
        "[Content_Types].xml" in names && names.any { it.startsWith("xl/") } -> Kind.Excel
        "[Content_Types].xml" in names && names.any { it.startsWith("ppt/") } -> Kind.Slides
        mime?.startsWith("application/epub") == true -> Kind.Epub
        mime?.startsWith("application/vnd.oasis.opendocument") == true -> Kind.Open
        "META-INF/MANIFEST.MF" in names -> Kind.Jar
        else -> Kind.Zip
    }

    /** Does the name promise something else than what is inside? */
    fun lies(name: String, kind: Kind): Boolean {
        // A part of an archive is called by its number after the real name.
        val extension = name.replace(number, "").substringAfterLast('.', "").lowercase()
        return when {
            kind == Kind.Unknown || extension.isEmpty() && !kind.runs || extension in kind.names -> false
            // A word has an end, but a text may be called anything.
            kind == Kind.Text || kind == Kind.Xml || kind == Kind.Html || kind == Kind.Script -> Kind.entries.any { extension in it.names && it !in setOf(Kind.Text, Kind.Xml, Kind.Html, Kind.Script, Kind.Elf, Kind.Ole, Kind.Sqlite, Kind.Seven) }
            // An extension nobody here has heard of promises nothing.
            else -> Kind.entries.any { it != kind && extension in it.names }
        }
    }

    private val number = Regex("""\.\d{3}$""")

    enum class Trick { Double, Turned }
    private val harmless = setOf("pdf", "doc", "docx", "xls", "xlsx", "jpg", "jpeg", "png", "txt", "mp3", "mp4", "zip", "rtf", "ppt", "pptx", "gif", "html", "csv")
    private val running = setOf("exe", "scr", "com", "bat", "cmd", "js", "jse", "vbs", "vbe", "wsf", "ps1", "lnk", "msi", "apk", "hta", "pif", "jar", "cpl", "reg")

    /** Names made to look like those of documents. */
    fun trick(name: String): Trick? {
        val parts = name.substringAfterLast('/').lowercase().split('.').map { it.trim() }
        return when {
            // Marks that turn the direction of writing show "gpj.exe" as "exe.jpg".
            name.any { it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' } -> Trick.Turned
            parts.size > 2 && parts.last() in running && parts[parts.size - 2] in harmless -> Trick.Double
            else -> null
        }
    }
    fun runs(name: String) = name.substringAfterLast('.', "").lowercase() in running

    /** Bits of surprise in a byte, 0 to 8, in [parts] places of the file from its beginning to its end. */
    fun entropy(file: RandomAccessFile, parts: Int = 64, check: () -> Unit = {}): FloatArray {
        val size = file.length()
        if (size == 0L) return FloatArray(0)
        val piece = 16 * 1024
        val count = minOf(parts.toLong(), (size + piece - 1) / piece).toInt()
        val buffer = ByteArray(piece)
        return FloatArray(count) { i ->
            check()
            file.seek(if (count == 1) 0 else (size - piece).coerceAtLeast(0) * i / (count - 1))
            var got = 0
            while (got < piece) { val n = file.read(buffer, got, piece - got); if (n < 0) break; got += n }
            entropy(buffer, got)
        }
    }

    fun entropy(bytes: ByteArray, size: Int = bytes.size): Float {
        if (size == 0) return 0f
        val counts = IntArray(256)
        for (i in 0 until size) counts[bytes[i].toInt() and 0xFF]++
        var sum = 0.0
        for (n in counts) if (n > 0) { val p = n.toDouble() / size; sum -= p * ln(p) / ln(2.0) }
        return sum.toFloat()
    }

    enum class Inside { Script, Opens, Launch, Attached, Form, Encrypted, Macros, Remote, Embedded }

    /** Words of a PDF that do something by themselves. What is packed into object streams is looked through too. */
    fun pdf(input: InputStream, check: () -> Unit = {}): Set<Inside> {
        val found = mutableSetOf<Inside>()
        val buffer = ByteArray(1 shl 20)
        // A word must not be cut in two by the edge of a piece.
        val overlap = 64
        var kept = 0
        var packed = false
        while (true) {
            check()
            val got = input.read(buffer, kept, buffer.size - kept)
            if (got < 0) break
            val size = kept + got
            val text = String(buffer, 0, size, Charsets.ISO_8859_1)
            // What is packed is as good as random, and in random bytes any short word turns up sooner or later.
            var at = 0
            while (true) {
                if (packed) {
                    val end = text.indexOf("endstream", at)
                    if (end < 0) break
                    packed = false
                    at = end + 9
                }
                val begin = stream.find(text, at)
                words(text.substring(at, begin?.range?.first ?: size), found)
                if (begin == null) break
                packed = true
                at = begin.range.last + 1
            }
            kept = minOf(overlap, size - at)
            System.arraycopy(buffer, size - kept, buffer, 0, kept)
        }
        return found
    }

    private val stream = Regex(">>\\s{0,8}stream\r?\n")
    /** Any letter may be written as its number. */
    private val objects = Regex("/" + "ObjStm".map { "(?:$it|#%02X|#%02x)".format(it.code, it.code) }.joinToString(""))

    /**
     * Looks through the object streams of [file] too, as many as fit into [most] bytes.
     * @return whether all of them have been read: only then can it be said that something is not there
     */
    fun packedPdf(file: RandomAccessFile, found: MutableSet<Inside>, most: Long = 32L shl 20, check: () -> Unit = {}): Boolean {
        if (file.length() > most) return false
        var all = true
        val bytes = ByteArray(file.length().toInt()).also { file.seek(0); file.readFully(it) }
        val text = String(bytes, Charsets.ISO_8859_1)
        var at = 0
        var left = most
        val out = ByteArray(1 shl 16)
        while (left > 0) {
            check()
            at = objects.find(text, at)?.range?.first ?: return all
            val start = stream.find(text, at)?.let { it.range.last + 1 } ?: return false
            at = start
            if (start >= bytes.size) return false
            val inflater = Inflater()
            try {
                inflater.setInput(bytes, start, bytes.size - start)
                val whole = StringBuilder()
                while (!inflater.finished() && left > 0 && whole.length < 8 shl 20) {
                    val n = inflater.inflate(out)
                    if (n == 0) break
                    left -= n
                    whole.append(String(out, 0, n, Charsets.ISO_8859_1))
                }
                if (!inflater.finished()) all = false
                words(whole.toString(), found)
            } catch (_: java.util.zip.DataFormatException) {
                // Not packed at all, or packed in another way, or locked.
                words(text.substring(start, text.indexOf("endstream", start).let { if (it < 0) text.length else it }), found)
                all = false
            } finally { inflater.end() }
        }
        return false
    }

    private val escape = Regex("#([0-9A-Fa-f]{2})")
    private val name = Regex("""/(JavaScript|JS|OpenAction|AA|Launch|EmbeddedFiles?|Filespec|AcroForm|XFA|Encrypt|SubmitForm|ImportData)(?![A-Za-z0-9])""")
    private fun words(text: String, found: MutableSet<Inside>) {
        // Any letter of a name may be written as its number, and that is how scripts are hidden.
        val plain = if ('#' in text) escape.replace(text) { it.groupValues[1].toInt(16).toChar().toString().let(Regex::escapeReplacement) } else text
        for (match in name.findAll(plain)) found += when (match.groupValues[1]) {
            "JavaScript", "JS" -> Inside.Script
            "OpenAction", "AA" -> Inside.Opens
            "Launch", "SubmitForm", "ImportData" -> Inside.Launch
            "EmbeddedFile", "EmbeddedFiles", "Filespec" -> Inside.Attached
            "Encrypt" -> Inside.Encrypted
            else -> Inside.Form
        }
    }

    /** What a document of an office carries besides its text. */
    fun office(zip: ZipFile): Set<Inside> {
        val found = mutableSetOf<Inside>()
        for (entry in zip.entries()) {
            val path = entry.name.lowercase()
            when {
                path.endsWith("vbaproject.bin") || path.startsWith("basic/") && path.endsWith(".xml") || "/macrosheets/" in path -> found += Inside.Macros
                "/embeddings/" in path || path.startsWith("object ") && path.endsWith(".bin") || "/activex/" in path -> found += Inside.Embedded
                path.endsWith(".rels") -> zip.getInputStream(entry).use { input ->
                    val text = String(input.readNBytesAtMost(1 shl 20))
                    // A link in the text is not loaded by itself, a template or an object is.
                    if (relation.findAll(text).any { it.value.contains("TargetMode=\"External\"") && !it.value.contains("/hyperlink\"") }) found += Inside.Remote
                }
            }
        }
        return found
    }
    private val relation = Regex("<Relationship [^>]*>")

    /** Old documents keep their macros in a stream with this name, in UTF-16. */
    fun ole(input: InputStream, check: () -> Unit = {}): Set<Inside> {
        val marks = listOf("_VBA_PROJECT", "VBA_PROJECT_CUR").map { it.map { c -> "$c\u0000" }.joinToString("") }
        val buffer = ByteArray(1 shl 20)
        var kept = 0
        while (true) {
            check()
            val got = input.read(buffer, kept, buffer.size - kept)
            if (got < 0) return emptySet()
            val size = kept + got
            val text = String(buffer, 0, size, Charsets.ISO_8859_1)
            if (marks.any { it in text }) return setOf(Inside.Macros)
            kept = minOf(64, size)
            System.arraycopy(buffer, size - kept, buffer, 0, kept)
        }
    }

    private fun InputStream.readNBytesAtMost(most: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (out.size() < most) { val n = read(buffer, 0, minOf(buffer.size, most - out.size())); if (n < 0) break; out.write(buffer, 0, n) }
        return out.toByteArray()
    }

    /** For which machine a program is. */
    fun machine(head: ByteArray): String? {
        fun short(at: Int) = if (head.size > at + 1) (head[at].toInt() and 0xFF) or (head[at + 1].toInt() and 0xFF shl 8) else -1
        if (head.starts(0x7F, 0x45, 0x4C, 0x46)) return when (short(18)) { 0xB7 -> "ARM64"; 0x28 -> "ARM"; 0x3E -> "x86-64"; 3 -> "x86"; 0xF3 -> "RISC-V"; else -> null }
        if (!head.at(0, "MZ") || head.size < 64) return null
        val at = short(60)
        return if (at !in 64..head.size - 6 || !head.at(at, "PE")) null else when (short(at + 4)) { 0x8664 -> "x86-64"; 0x14C -> "x86"; 0xAA64 -> "ARM64"; else -> null }
    }
}
