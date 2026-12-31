package icu.samoilov.archiver

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.time.Instant
import java.time.ZoneId

/** What the phone holds and what other apps hand over. */
object Storage {
    data class Found(val file: File, val added: Long)
    /** A folder with a name of its own: a memory card, or one people go to often. */
    data class Card(val folder: File, val name: String)

    private const val RECENT = 40

    enum class Age { Today, Week, Earlier }
    /** For the headings over the recent archives. The week is the last seven days: on a Monday the calendar one is empty. */
    fun age(time: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): Age {
        fun day(at: Long) = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
        val today = day(now)
        return if (day(time) >= today) Age.Today else if (day(time) > today.minusDays(7)) Age.Week else Age.Earlier
    }
    private val archives = setOf(
        "zip", "7z", "rar", "tar", "gz", "tgz", "bz2", "tbz", "tbz2", "xz", "txz", "zst", "tzst", "lzma", "z", "lzh", "lha", "arj", "cab", "iso", "001",
    )
    /** The second and later pieces of a split archive: only the first one opens. */
    private val laterPart = Regex("""\.(part0*([2-9]|1\d|[2-9]\d+|1\d\d+)\.rar|part0*[2-9]\d*\.rar|[rz]\d\d)$""", RegexOption.IGNORE_CASE)
    private val split = Regex("""\.(part\d+\.rar|001)$""", RegexOption.IGNORE_CASE)

    fun isArchive(name: String) = name.substringAfterLast('.', "").lowercase() in archives
    fun isSplit(file: File) = split.containsMatchIn(file.name) || file.resolveSibling(file.nameWithoutExtension + ".r00").exists() || file.resolveSibling(file.nameWithoutExtension + ".z01").exists()

    /** Pieces of a cut file are of one size, all but the last: when the last one here is as big as the first, there may be more. */
    fun mayMissPieces(first: File): Boolean {
        if (first.extension != "001") return false
        val pieces = generateSequence(1) { it + 1 }.map { first.resolveSibling("${first.nameWithoutExtension}.%03d".format(it)) }.takeWhile { it.exists() }.toList()
        return pieces.isNotEmpty() && pieces.last().length() == pieces.first().length()
    }

    /** How the pieces of one archive are called: Photo.7z.001 and Photo.7z.002, book.part1.rar and book.part2.rar. */
    private val numbered = Regex("""^(.+\.)(\d{3})()$|^(.+\.part)(\d+)(\.rar)$""", RegexOption.IGNORE_CASE)

    /** The pieces known to be missing: there are later ones. Whether the last one here is the last nobody can tell. */
    fun gaps(first: File): List<String> {
        val (head, number, tail) = numbered.find(first.name)?.groupValues?.drop(1)?.chunked(3)?.first { it[0].isNotEmpty() } ?: return emptyList()
        val all = first.parentFile?.list().orEmpty().mapNotNull { name ->
            if (name.length < head.length + tail.length || !name.startsWith(head, ignoreCase = true) || !name.endsWith(tail, ignoreCase = true)) null
            else name.substring(head.length, name.length - tail.length).takeIf { it.length in 1..4 && (tail.isNotEmpty() || it.length == 3) && it.all(Char::isDigit) }?.toInt()
        }.toSet()
        val last = (all + number.toInt()).max()
        return (1..last).filter { it !in all && it != number.toInt() }.map { head + it.toString().padStart(number.length, '0') + tail }
    }

    /** The archive with all the pieces that lie beside it: one of them alone is of no use to anybody. */
    fun pieces(first: File): List<File> {
        if (!isSplit(first)) return listOf(first)
        val name = first.name
        val base = Regex.escape(name.replace(split, "").let { if (it == name) first.nameWithoutExtension else it })
        val own = when {
            name.endsWith(".001") -> Regex("""$base\.\d{3}""", RegexOption.IGNORE_CASE)
            split.containsMatchIn(name) -> Regex("""$base\.part\d+\.rar""", RegexOption.IGNORE_CASE)
            else -> Regex("""$base\.[rsz]\d\d""", RegexOption.IGNORE_CASE)
        }
        return listOf(first) + first.parentFile?.listFiles().orEmpty().filter { it != first && it.isFile && own.matches(it.name) }.sortedWith(compareBy(natural) { it.name })
    }

    /** Names of files from different folders for one folder: report.pdf, report (2).pdf. The phone takes Report.pdf for the same name. */
    fun apart(names: List<String>): List<String> {
        val taken = HashSet<String>()
        val next = HashMap<String, Int>()
        return names.map { name ->
            val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
            val key = name.lowercase()
            // Counting on from the last number: a thousand files of one name would try them all over again.
            generateSequence(next[key] ?: 1) { it + 1 }.map { next[key] = it + 1; if (it == 1) name else "${name.take(dot)} ($it)${name.drop(dot)}" }.first { taken.add(it.lowercase()) }
        }
    }

    /** Moves all the files below [from] into [into], which has no folders. Files of one name all stay. */
    fun flatten(from: File, into: File) {
        val files = from.walk().onEnter { it != into }.filter { it.isFile }.sortedWith(compareBy(natural) { it.path }).toList()
        files.zip(apart(files.map { it.name })).forEach { (file, name) -> if (!file.renameTo(free(into, name))) throw java.io.IOException("${file.name}: cannot be moved") }
    }

    /** Archives anywhere on the phone, the newest first. */
    fun recent(context: Context): List<Found> {
        val found = LinkedHashMap<String, Found>()
        fun add(file: File, added: Long) {
            if (isArchive(file.name) && !laterPart.containsMatchIn(file.name) && !file.name.startsWith(".") && "/${Trash.FOLDER}/" !in file.path) found.putIfAbsent(file.path, Found(file, added))
        }
        val name = MediaStore.Files.FileColumns.DISPLAY_NAME
        @Suppress("DEPRECATION") val path = MediaStore.Files.FileColumns.DATA
        val added = MediaStore.Files.FileColumns.DATE_ADDED
        context.contentResolver.query(
            MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL), arrayOf(path, added),
            archives.joinToString(" OR ") { "$name LIKE ?" }, archives.map { "%.$it" }.toTypedArray(), "$added DESC",
        )?.use { while (it.moveToNext()) it.getString(0)?.let { p -> add(File(p), it.getLong(1) * 1000) } }
        // The index can lag behind, and a new download is what people come for.
        downloads.listFiles()?.forEach { if (it.isFile) add(it, it.lastModified()) }
        return found.values.sortedByDescending { it.added }.asSequence().filter { it.file.isFile }.take(RECENT).toList()
    }

    /** What is in the phone besides its own storage. */
    fun cards(context: Context): List<Card> = context.getSystemService(StorageManager::class.java).storageVolumes
        .filter { !it.isPrimary && it.state in setOf(Environment.MEDIA_MOUNTED, Environment.MEDIA_MOUNTED_READ_ONLY) }
        .mapNotNull { volume -> volume.directory?.let { Card(it, volume.getDescription(context)) } }

    /** Folders people come for, those that are there. Messengers keep theirs deep, and not all in one place. */
    fun quick(context: Context): List<Card> {
        val root = Environment.getExternalStorageDirectory()
        return listOf(
            context.getString(R.string.downloads) to listOf("Download"),
            context.getString(R.string.documents) to listOf("Documents"),
            context.getString(R.string.pictures) to listOf("Pictures"),
            "Telegram" to listOf("Download/Telegram", "Android/media/org.telegram.messenger/Telegram", "Telegram"),
            "WhatsApp" to listOf("Android/media/com.whatsapp/WhatsApp/Media", "WhatsApp/Media"),
        ).mapNotNull { (name, places) -> places.map(root::resolve).firstOrNull { it.isDirectory }?.let { Card(it, name) } }
    }

    /** Where it is, in the words of the screens. */
    fun place(context: Context, folder: File): String {
        val root = Environment.getExternalStorageDirectory()
        if (folder == root) return context.getString(R.string.storage)
        val card = if (folder.startsWith(root)) null else cards(context).firstOrNull { folder.startsWith(it.folder) }
        return if (card != null) (card.name + "/" + folder.toRelativeString(card.folder)).trimEnd('/') else folder.toRelativeString(root)
    }

    val downloads: File get() = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)

    fun mime(name: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"

    fun shareable(context: Context, file: File): Uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)

    /** Copies what [uris] hold into [folder], which is new. The names come from other apps, so nothing in them may lead elsewhere. */
    suspend fun copyIn(context: Context, uris: List<Uri>, folder: File): List<File> {
        folder.mkdirs()
        return uris.map { uri ->
            // Our own provider would hand out any file on the phone, on behalf of whoever sent the link.
            require(uri.scheme == "content" && uri.authority?.substringAfterLast('@') != context.packageName + ".files") { "bad link" }
            val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
                ?.substringAfterLast('/')?.takeUnless { it.isBlank() || it == "." || it == ".." } ?: "file"
            free(folder, name).also { target ->
                context.contentResolver.openInputStream(uri)!!.use { input -> target.outputStream().use { output ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                } }
            }
        }
    }

    /** IMG_2 before IMG_10, as people count. */
    val natural = Comparator<String> { a, b ->
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            if (a[i].isDigit() && b[j].isDigit()) {
                val x = a.drop(i).takeWhile(Char::isDigit)
                val y = b.drop(j).takeWhile(Char::isDigit)
                val (m, n) = x.trimStart('0') to y.trimStart('0')
                val order = compareValuesBy(m, n, { it.length }, { it })
                if (order != 0) return@Comparator order
                i += x.length
                j += y.length
            } else {
                val order = a[i].lowercaseChar().compareTo(b[j].lowercaseChar())
                if (order != 0) return@Comparator order
                i++
                j++
            }
        }
        (a.length - i).compareTo(b.length - j)
    }

    /** [done] in the unit Android shows [total] in, without its name: 1.2 of 3.4 GB. */
    fun inUnitOf(done: Long, total: Long): String {
        var unit = 1.0
        while (total / unit > 900) unit *= 1000
        val value = done / unit
        return (if (unit > 1 && value < 10) "%.1f" else "%.0f").format(value)
    }

    /** What a core makes of a name that phone storage does not take, see `safe_path` in out.rs. */
    fun safe(name: String) = name.map { if (it.isISOControl() || it in "\"*:<>?\\|") '_' else it }.joinToString("")

    /** A name nobody has taken yet: photo.jpg, photo (2).jpg. */
    fun free(parent: File, name: String, folder: Boolean = false): File {
        val dot = if (folder) -1 else name.lastIndexOf('.')
        val tail = if (dot > 0) name.drop(dot) else ""
        // Android takes 255 bytes, and a letter may be four of them.
        var stem = name.dropLast(tail.length)
        while ((stem + tail).toByteArray().size > 240 && stem.length > 1) stem = stem.dropLast(if (stem.length > 2 && stem.last().isLowSurrogate()) 2 else 1)
        return generateSequence(1) { it + 1 }.map { parent.resolve(if (it == 1) stem + tail else "$stem ($it)$tail") }.first { !it.exists() }
    }
}
