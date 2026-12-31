package icu.samoilov.archiver.read

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.Closeable
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.zip.ZipFile

enum class Reason(val description: String) {
    BROKEN("The document is damaged or incomplete."),
    LARGE("The document is too large to read. The limits are 200 MB unpacked and 100 MB per part."),
    DEPTH("Elements are nested more than 200 levels deep."),
    DRM("The book is encrypted."),
    FIXED("Fixed-layout books are not supported."),
    DOC("Save this old Word document as DOCX."),
    XLS("Save this old Excel file as XLSX."),
    UNKNOWN("This file format is not supported."),
    CLOSED("The document is closed.")
}

class ReadError(val reason: Reason, cause: Throwable? = null) : IOException(reason.description, cause)

internal fun broken(): Nothing = throw ReadError(Reason.BROKEN)
internal fun tooLarge(): Nothing = throw ReadError(Reason.LARGE)
internal fun checkRead() {
    if (Thread.currentThread().isInterrupted) throw CancellationException()
}

internal fun failure(e: Exception): Nothing = when (e) {
    is CancellationException, is ReadError -> throw e
    else -> throw ReadError(Reason.BROKEN, e)
}

internal suspend fun <T> reading(block: () -> T): T = runInterruptible(Dispatchers.IO) {
    try { block() } catch (e: Exception) { failure(e) }
}

private val books = setOf("epub","fb2","docx","odt","md","markdown","html","htm","xhtml")
fun isTable(name: String) = name.substringAfterLast('.', "").lowercase() in setOf("xlsx","ods")
fun reads(name: String) = name.endsWith(".fb2.zip", true) || isTable(name) ||
    name.substringAfterLast('.', "").lowercase() in books

private const val limit = 100L * 1024 * 1024

internal class Store(private val source: File, private val webLinks: Boolean) : Closeable {
    private var zip: ZipFile? = null
    @Volatile private var closed = false
    val names = linkedSetOf<String>()
    private val local = mutableMapOf<String, Long>()
    private var total = 0L
    val title = source.nameWithoutExtension

    // Only links a reader can tap. Resource addresses always go through resolve.
    fun webLink(href: String): String? {
        if (!webLinks || href.length > 8192 || !href.startsWith("http", true)) return null
        val uri = try { URI(href) } catch (_: java.net.URISyntaxException) { return null }
        return href.takeIf { uri.scheme?.lowercase() in setOf("http","https") && !uri.host.isNullOrBlank() }
    }

    fun unzip() {
        val archive = ZipFile(source)
        zip = archive
        for (entry in archive.entries()) {
            checkRead()
            if (entry.size !in 0..limit || entry.size + total > 2 * limit) tooLarge()
            total += entry.size
            if (!names.add(entry.name)) broken()
        }
    }

    fun alive() {
        if (closed) throw ReadError(Reason.CLOSED)
    }

    override fun close() {
        closed = true
        try { zip?.close() } catch (e: IOException) { failure(e) }
    }

    fun size(path: String) = zip?.getEntry(path)?.size ?: broken()

    @Synchronized private fun localSize(path: String, file: File): Long {
        val size = file.length()
        val next = total - (local[path] ?: 0) + size
        if (size !in 0..limit || next > 2 * limit) tooLarge()
        total = next
        local[path] = size
        return size
    }

    fun input(path: String = ""): InputStream {
        alive()
        val archive = zip
        val stream: InputStream
        val size: Long
        if (archive == null) {
            val file = if (path == "") source else {
                val root = source.canonicalFile.parentFile ?: broken()
                val child = File(root, path)
                if (child.canonicalFile != child || !child.toPath().startsWith(root.toPath()) || !child.isFile) broken()
                child
            }
            size = localSize(path, file)
            stream = Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS)
        } else {
            val entry = archive.getEntry(path) ?: broken()
            size = entry.size
            stream = archive.getInputStream(entry)
        }
        // A forged central directory may understate the size.
        return object : FilterInputStream(stream) {
            var left = size
            override fun read(): Int {
                checkRead()
                return super.read().also { if (it >= 0 && --left < 0) tooLarge() }
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                checkRead()
                return super.read(b, off, minOf(len, 65536)).also {
                    if (it > 0) { left -= it; if (left < 0) tooLarge() }
                }
            }
        }
    }

    fun bytes(path: String) = input(path).use { it.readBytes() }
    fun xml(path: String, html: Boolean = false, skip: String? = null) =
        input(path).use { Markup(it.characters(), html).tree(skip) }
    fun optional(path: String) = if (path in names) xml(path) else Node("root")

    fun resource(path: String): Pair<String, ByteArray>? {
        val mime = mime(path) ?: return null
        if (mime == "text/css" || zip != null && path !in names) return null
        if (zip == null && !mime.startsWith("image/")) return null
        return try { mime to bytes(path) } catch (e: IOException) {
            if (e is ReadError && e.reason != Reason.BROKEN) throw e
            null
        }
    }
}

internal suspend fun <T> open(source: File, webLinks: Boolean = false, block: (Store) -> T): T {
    val store = Store(source, webLinks)
    try { return reading { block(store) } }
    catch (e: Throwable) { store.close(); throw e }
}

internal fun mime(path: String) = when (path.substringAfterLast('.').lowercase()) {
    "bmp" -> "image/bmp"
    "png" -> "image/png"
    "jpg", "jpeg" -> "image/jpeg"
    "gif" -> "image/gif"
    "webp" -> "image/webp"
    "avif" -> "image/avif"
    "ttf" -> "font/ttf"
    "otf" -> "font/otf"
    "woff" -> "font/woff"
    "woff2" -> "font/woff2"
    "css" -> "text/css"
    else -> null
}

private fun decode(s: String) = try {
    URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
} catch (_: IllegalArgumentException) { null }

// Internal keys are decoded once. Public addresses are URL paths rooted at the book.
internal fun address(path: String, fragment: String? = null): String =
    URI(null, null, "/$path", fragment).toASCIIString()

internal fun resolve(base: String, href: String, rooted: Boolean = false): String? {
    val path = decode(href.substringBefore('#').substringBefore('?').trim()) ?: return null
    if (path.isEmpty()) return base
    if (rooted && path == "/") return ""
    if (path.length > 8192 || path.startsWith("//") || path.startsWith('/') && !rooted ||
        path.any { it.isISOControl() || it in "\\:" }) return null
    val parts = ArrayList<String>()
    if (!path.startsWith('/') && '/' in base) parts.addAll(base.substringBeforeLast('/').split('/'))
    for (part in path.split('/')) when (part) {
        "", "." -> {}
        ".." -> if (parts.isEmpty()) return null else parts.removeAt(parts.lastIndex)
        else -> parts.add(part)
    }
    return parts.joinToString("/").takeIf { it.isNotEmpty() && it.length <= 8192 }
}

internal fun link(base: String, href: String): String? {
    if (href.isBlank()) return null
    val path = resolve(base, href) ?: return null
    val id = if ('#' in href) decode(href.substringAfter('#')) ?: return null else null
    return if (path.isEmpty() && id != null) address("", id).drop(1) else address(path, id)
}

data class Chapter(val title: String, val depth: Int, val address: String)
data class Part(val address: String, val size: Long)
data class Hit(val address: String, val count: Int)

class Book internal constructor(
    private val store: Store, val title: String, val author: String,
    val chapters: List<Chapter>, val parts: List<Part>, val cover: String?,
    private val resource: (String) -> Pair<String, ByteArray>? = store::resource,
    private val render: (String) -> String
) : Closeable {
    override fun close() = store.close()

    suspend fun page(address: String): String = reading {
        store.alive()
        render(resolve("", address, true) ?: broken())
    }

    suspend fun file(address: String): Pair<String, ByteArray>? = reading {
        store.alive()
        resolve("", address, true)?.takeIf { it.isNotEmpty() }?.let(resource)
    }

    suspend fun text(address: String): String {
        val body = page(address)
        return reading { visible(body) }
    }

    suspend fun find(query: String): List<Hit> {
        if (query.isBlank()) return emptyList()
        val hits = mutableListOf<Hit>()
        for (part in parts) {
            val text = text(part.address)
            val count = reading {
                var count = 0
                var i = 0
                while (i <= text.length - query.length) {
                    checkRead()
                    if (text.regionMatches(i, query, 0, query.length, true)) {
                        count++
                        i += query.length
                    } else i++
                }
                count
            }
            if (count > 0) hits.add(Hit(part.address, count))
        }
        return hits
    }
}

internal fun Store.single(html: String, chapters: List<Chapter>, title: String = this.title,
                          author: String = "") =
    Book(this, title, author, chapters.ifEmpty { listOf(Chapter(title, 0, "/")) },
        listOf(Part("/", html.length.toLong())), null) { if (it != "") broken() else html }

suspend fun openBook(source: File, webLinks: Boolean = false): Book = open(source, webLinks) { store ->
    when (source.extension.lowercase()) {
        "doc" -> throw ReadError(Reason.DOC)
        "epub" -> { store.unzip(); store.epub() }
        "fb2" -> store.fb2("")
        "zip" -> {
            if (!source.name.endsWith(".fb2.zip", true)) throw ReadError(Reason.UNKNOWN)
            store.unzip()
            store.fb2(store.names.firstOrNull { it.endsWith(".fb2", true) } ?: broken())
        }
        "docx", "odt" -> { store.unzip(); store.office(source.extension.equals("odt", true)) }
        "md", "markdown", "html", "htm", "xhtml" -> store.document(source.extension.startsWith("m", true))
        else -> throw ReadError(Reason.UNKNOWN)
    }
}
