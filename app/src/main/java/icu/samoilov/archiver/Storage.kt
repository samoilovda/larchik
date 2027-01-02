package icu.samoilov.archiver

import icu.samoilov.archiver.engine.sweep
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.format.Formatter
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import icu.samoilov.archiver.install.appExtensions
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId

/** What the phone holds and what other apps hand over. */
object Storage {
    data class Found(val file: File, val added: Long) { internal var size = 0L }
    /** A folder with a name of its own: a memory card, or one people go to often. */
    data class Card(val folder: File, val name: String) { internal var free = 0L }

    internal const val RECENT = 40

    enum class Age { Today, Week, Earlier }
    /** For the headings over the recent archives. The week is the last seven days: on a Monday the calendar one is empty. */
    fun age(time: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): Age {
        fun day(at: Long) = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
        val today = day(now)
        return if (day(time) >= today) Age.Today else if (day(time) > today.minusDays(7)) Age.Week else Age.Earlier
    }
    private val archives = setOf(
        "zip", "7z", "rar", "tar", "gz", "tgz", "bz2", "tbz", "tbz2", "xz", "txz", "zst", "tzst", "lzma", "z", "lzh", "lha", "arj", "cab", "iso", "001", "larchik",
    ) + appExtensions
    /** The second and later pieces of a split archive: only the first one opens. */
    private val laterPart = Regex("""\.(part0*([2-9]|1\d|[2-9]\d+|1\d\d+)\.rar|part0*[2-9]\d*\.rar|[rz]\d\d)$""", RegexOption.IGNORE_CASE)
    private val split = Regex("""\.(part\d+\.rar|001)$""", RegexOption.IGNORE_CASE)

    fun isArchive(name: String) = name.substringAfterLast('.', "").lowercase() in archives
    internal fun later(name: String) = laterPart.containsMatchIn(name)
    fun isSplit(file: File) = split.containsMatchIn(file.name) || pieces(file).size > 1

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
        val fields = numbered.find(first.name)
        if (fields == null) {
            if (first.extension.lowercase() !in setOf("zip", "rar")) return emptyList()
            val kind = first.extension.lowercase()
            val others = first.parentFile?.list().orEmpty().filter { name ->
                name.length == first.name.length && name.substringBeforeLast('.').equals(first.nameWithoutExtension, true) &&
                    volume(name)?.let { it.kind == kind && it.number > 0 } == true
            }
            return delivery(listOf(first.name) + others).missing
        }
        val (head, number, tail) = fields.groupValues.drop(1).chunked(3).first { it[0].isNotEmpty() }
        val all = first.parentFile?.list().orEmpty().mapNotNull { name ->
            if (name.length < head.length + tail.length || !name.startsWith(head, ignoreCase = true) || !name.endsWith(tail, ignoreCase = true)) null
            else name.substring(head.length, name.length - tail.length).takeIf { it.length in 1..4 && (tail.isNotEmpty() || it.length == 3) && it.all(Char::isDigit) }?.toInt()
        }.toSet()
        val last = (all + number.toInt()).max()
        return (1..last).filter { it !in all && it != number.toInt() }.map { head + it.toString().padStart(number.length, '0') + tail }
    }

    /** The archive with all the pieces that lie beside it: one of them alone is of no use to anybody. */
    fun pieces(first: File): List<File> {
        val name = first.name
        val base = Regex.escape(name.replace(split, "").let { if (it == name) first.nameWithoutExtension else it })
        val start = when (first.extension.lowercase()) {
            "rar" -> "r00"
            "zip" -> "z01"
            else -> null
        }
        val own = when {
            name.endsWith(".001") -> Regex("""$base\.\d{3}""", RegexOption.IGNORE_CASE)
            split.containsMatchIn(name) -> Regex("""$base\.part\d+\.rar""", RegexOption.IGNORE_CASE)
            start == "r00" -> Regex("""$base\.[rs]\d\d""", RegexOption.IGNORE_CASE)
            start == "z01" -> Regex("""$base\.z\d\d""", RegexOption.IGNORE_CASE)
            else -> return listOf(first)
        }
        val others = first.parentFile?.listFiles().orEmpty().filter { it != first && own.matches(it.name) && it.isFile }
        if (!split.containsMatchIn(name) && others.none { it.extension.equals(start, true) }) return listOf(first)
        return listOf(first) + others.sortedWith(compareBy(natural) { it.name })
    }

    internal fun pieces(archives: List<File>) = archives.flatMap { pieces(it) }.distinct()

    internal class Delivery(val names: List<String>, val first: Int?, val missing: List<String>) {
        /** A set already has distinct names and a common prefix, even at the length limit. */
        fun target(folder: File, index: Int) = if (first != null && names.size > 1) folder.resolve(names[index]) else free(folder, names[index])
    }

    private val volume = Regex("""(.+?)\.(?:([0-9]{3})|part([0-9]+)\.rar|(rar|zip)|([rsz])([0-9]{2}))""", RegexOption.IGNORE_CASE)
    private val copyNumber = Regex(""" *\([0-9]+\)(?=$|\.[^.]+$)""")
    private class Volume(val base: String, val kind: String, val number: Int, val width: Int = 0)

    private fun volume(name: String): Volume? {
        val (base, cut, part, main, letter, digits) = volume.matchEntire(name)?.destructured ?: return null
        return when {
            cut.isNotEmpty() -> Volume(base, "001", cut.toInt())
            part.isNotEmpty() -> Volume(base, "part", part.toIntOrNull() ?: return null, part.length)
            main.isNotEmpty() -> Volume(base, main.lowercase(), 0)
            letter.equals("z", true) -> Volume(base, "zip", digits.toInt().takeIf { it > 0 } ?: return null)
            else -> Volume(base, "rar", digits.toInt() + if (letter.equals("r", true)) 1 else 101)
        }
    }

    /** A provider may not know all the sizes. The ones it does know must fit. */
    internal fun copySize(sizes: List<Long?>) = sizes.fold(0L) { total, size ->
        total + (size ?: 0).coerceIn(0, Long.MAX_VALUE - total)
    }

    /** Decide before making copies: two files called a.001 are not a.001 and a.002. */
    internal fun delivery(names: List<String>, compress: Boolean = false): Delivery {
        if (compress) return Delivery(names, null, emptyList())
        val ordinary = Delivery(names, 0.takeIf { names.singleOrNull()?.let(::isArchive) == true }, emptyList())
        if (names.size < 2) return ordinary
        val parts = names.map { name ->
            // A messenger may put (1) between part01 and .rar.
            val clean = name.replace(copyNumber, "")
            val part = volume(clean) ?: return ordinary
            if (part.kind == "part") part else volume(name) ?: part
        }
        val start = parts.minBy { it.number }
        val numbers = parts.map { it.number }.toSet()
        if (numbers.size != parts.size || parts.any { it.kind != start.kind }) return ordinary
        if (parts.any { it.width != 0 && it.width != maxOf(start.width, it.number.toString().length) }) return ordinary
        // Keep a common (1). Different additions without a plain name might be different archives.
        val common = parts.minBy { it.base.length }.base
        if (parts.any { !it.base.equals(common, true) && !it.base.replace(copyNumber, "").equals(common, true) }) return ordinary
        val first = if (start.kind == "001" || start.kind == "part") 1 else 0
        if (start.number < first) return ordinary
        fun suffix(n: Int) = when (start.kind) {
            "001" -> n.toString().padStart(3, '0')
            "part" -> "part" + n.toString().padStart(start.width, '0') + ".rar"
            "zip" -> if (n == 0) "zip" else "z" + n.toString().padStart(2, '0')
            else -> when {
                n == 0 -> "rar"
                n <= 100 -> "r" + (n - 1).toString().padStart(2, '0')
                else -> "s" + (n - 101).toString().padStart(2, '0')
            }
        }
        val last = numbers.max()
        val base = shortened(common, 254 - suffix(last).length)
        if (base.isBlank()) return ordinary
        fun name(n: Int) = "$base.${suffix(n)}"
        // A number supplied by another app may be very large. Only five names fit in the message.
        val gaps = (first..last).asSequence().filter { it !in numbers }.take(5).map(::name).toList()
        if (gaps.isNotEmpty()) return Delivery(names, null, gaps)
        return Delivery(parts.map { name(it.number) }, parts.indexOf(start), emptyList())
    }

    /** Keep the last letter whole, even when it takes four bytes. */
    private fun shortened(name: String, bytes: Int): String {
        if (bytes <= 0) return ""
        val utf8 = name.toByteArray()
        if (utf8.size <= bytes) return name
        var end = bytes
        while (utf8[end].toInt() and 0xc0 == 0x80) end--
        return utf8.decodeToString(0, end)
    }

    /** Try the nearest folder first. Only the names still alike need the folder above it. */
    fun apart(names: List<String>): List<String> {
        val files = names.map { it.substringAfterLast('/') }
        val groups = files.indices.groupBy { files[it].lowercase() }
        val folders = arrayOfNulls<String>(files.size)
        val taken = HashSet<String>()
        for ((key, group) in groups) {
            if (group.size == 1 && files[group.single()].toByteArray().size <= 255) { taken += key; continue }
            var parents = group.associateWith { names[it].substringBeforeLast('/', "") }
            while (parents.isNotEmpty()) {
                val counts = parents.values.groupingBy { it.substringAfterLast('/').lowercase() }.eachCount()
                val higher = mutableMapOf<Int, String>()
                for ((i, path) in parents) {
                    val folder = path.substringAfterLast('/')
                    if (folder.isEmpty()) continue
                    if (counts[folder.lowercase()] == 1) folders[i] = folder
                    else higher[i] = path.substringBeforeLast('/', "")
                }
                parents = higher
            }
        }
        val next = HashMap<String, Int>()
        return files.mapIndexed { i, name ->
            if (groups.getValue(name.lowercase()).size == 1 && name.toByteArray().size <= 255) return@mapIndexed name
            val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
            fun candidate(n: Int): String {
                val number = if (n == 1) "" else " ($n)"
                val tail = number + shortened(name.drop(dot), 254 - number.length)
                val file = shortened(name.take(dot), 255 - tail.toByteArray().size) + tail
                val folder = folders[i]?.let { shortened(it, 255 - " — $file".toByteArray().size) }.orEmpty()
                return if (folder.isEmpty()) file else "$folder — $file"
            }
            val key = candidate(1).lowercase()
            // Counting on from the last number: a thousand files of one name would try them all over again.
            generateSequence(next[key] ?: 1) { it + 1 }.map { next[key] = it + 1; candidate(it) }.first { taken.add(it.lowercase()) }
        }
    }

    /** Moves all the files below [from] into [into], which has no folders. Files of one name all stay. */
    fun flatten(from: File, into: File) {
        val files = from.walk().onEnter { it != into }.filter { it.isFile }.sortedWith(compareBy(natural) { it.path }).toList()
        files.zip(apart(files.map { it.toRelativeString(from) })).forEach { (file, name) ->
            val target = into.resolve(name)
            if (!file.renameTo(if (target.exists()) free(into, name) else target)) throw java.io.IOException("${file.name}: cannot be moved")
        }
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
        return found.values.sortedByDescending { it.added }.asSequence().filter { it.file.isFile }.take(RECENT).onEach { it.size = it.file.length() }.toList()
    }

    /** Files of all kinds that have come in the last two days, the newest first. Their own dates may be years old. */
    internal fun fresh(context: Context, now: Long = System.currentTimeMillis()): List<Found> {
        val since = now - FRESH
        val found = LinkedHashMap<String, Found>()
        fun add(file: File, added: Long) { if (fresh(file.path, added, now)) found.putIfAbsent(file.path, Found(file, added)) }
        @Suppress("DEPRECATION") val path = MediaStore.Files.FileColumns.DATA
        val added = MediaStore.Files.FileColumns.DATE_ADDED
        context.contentResolver.query(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL), arrayOf(path, added), "$added >= ?", arrayOf((since / 1000).toString()), "$added DESC")
            ?.use { while (it.moveToNext()) it.getString(0)?.let { p -> add(File(p), it.getLong(1) * 1000) } }
        downloads.listFiles()?.forEach { add(it, it.lastModified()) }
        return found.values.sortedByDescending { it.added }.asSequence().filter { it.file.isFile }.take(FRESH_MOST).onEach { it.size = it.file.length() }.toList()
    }
    internal fun fresh(path: String, added: Long, now: Long) = added in now - FRESH..now + 60_000 && "/." !in path && "/Android/" !in path
    private const val FRESH = 48 * 3600_000L
    private const val FRESH_MOST = 500

    /** The folders in the same folder, this one among them. */
    internal fun beside(folder: File, hidden: Boolean): List<File> = folder.parentFile?.listFiles { it -> it == folder || FileActions.visible(it.name, hidden) && it.isDirectory }.orEmpty().sortedWith(compareBy(natural) { it.name })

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
        readingMime(name) ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"

    fun shareable(context: Context, file: File): Uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)

    /** Copies what [uris] hold into [folder], which is new. The names come from other apps, so nothing in them may lead elsewhere. */
    suspend fun copyIn(context: Context, uris: List<Uri>, folder: File): List<File> = copyShared(context, uris, folder).second

    internal fun foreign(scheme: String?, authority: String?, own: String) =
        scheme == "content" && !authority.isNullOrBlank() && !authority.substringAfterLast('@').equals(own, true)

    internal fun incomingName(raw: String?): String {
        val leaf = raw.orEmpty().substringAfterLast('/').substringAfterLast('\\')
        val name = shortened(safe(leaf), 230).trim { it.isWhitespace() || it == '.' }
        return name.ifBlank { "file" }
    }

    internal suspend fun copyShared(
        context: Context, uris: List<Uri>, folder: File, compress: Boolean = false, into: File? = null, viewType: String? = null, progress: (Long, Long) -> Unit = { _, _ -> },
    ): Pair<Delivery, List<File>> {
        val sizes = mutableListOf<Long?>()
        val names = uris.map { uri ->
            currentCoroutineContext().ensureActive()
            // Our own provider would hand out any file on the phone, on behalf of whoever sent the link.
            require(foreign(uri.scheme, uri.authority, context.packageName + ".files")) { "bad link" }
            var bytes: Long? = null
            val raw = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (!cursor.moveToFirst()) return@use null
                    val size = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (size >= 0 && !cursor.isNull(size)) bytes = cursor.getLong(size).takeIf { it >= 0 }
                    cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let(cursor::getString)
                }
            sizes += bytes
            if (viewType != null) (viewType.ifBlank { context.contentResolver.getType(uri) }).let { viewName(readingName(incomingName(raw), it), it, ::extensionOf) }
            else if (into != null) incomingName(raw) else raw?.substringAfterLast('/')?.takeUnless { it.isBlank() || it == "." || it == ".." } ?: "file"
        }
        val free = (into ?: context.cacheDir).usableSpace
        val plan = delivery(names, compress || into != null)
        return plan to copyFiles(folder, plan, sizes, free, into != null, progress, { need ->
            context.getString(R.string.no_space, size(context, need), size(context, free))
        }, { context.getString(R.string.not_whole, it) }) { context.contentResolver.openInputStream(uris[it]) ?: throw IOException(names[it]) }
    }

    /** A failed delivery must not leave earlier files or half of the last one in the cache. */
    internal suspend fun copyFiles(
        folder: File, plan: Delivery, sizes: List<Long?> = emptyList(), free: Long = Long.MAX_VALUE, dropped: Boolean = false,
        progress: (Long, Long) -> Unit = { _, _ -> }, noSpace: (Long) -> String = { "no space" }, notWhole: (String) -> String = { it }, open: (Int) -> InputStream,
    ): List<File> {
        val need = copySize(sizes)
        if (need > free) throw IOException(noSpace(need))
        var copied = 0L
        check(if (dropped) folder.mkdir() else folder.mkdirs()) { folder.path }
        try {
            val buffer = ByteArray(256 * 1024)
            return plan.names.indices.map { i ->
                currentCoroutineContext().ensureActive()
                plan.target(folder, i).also { target ->
                    open(i).use { input -> target.outputStream().use { output ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (count > free - copied) throw IOException(noSpace(copied + count))
                            output.write(buffer, 0, count)
                            copied += count
                            progress(copied, need)
                        }
                    } }
                    if (dropped && target.length() < (sizes.getOrNull(i) ?: 0)) throw IOException(notWhole(target.name))
                }
            }
        } catch (e: Throwable) {
            folder.sweep()
            throw e
        }
    }

    /** IMG_2 before IMG_10, as people count. */
    val natural = Comparator<String> { a, b ->
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            if (a[i].isDigit() && b[j].isDigit()) {
                while (i < a.length && a[i] == '0') i++
                while (j < b.length && b[j] == '0') j++
                val x = i
                val y = j
                while (i < a.length && a[i].isDigit()) i++
                while (j < b.length && b[j].isDigit()) j++
                if (i - x != j - y) return@Comparator (i - x) - (j - y)
                for (k in 0 until i - x) if (a[x + k] != b[y + k]) return@Comparator a[x + k] - b[y + k]
            } else {
                val order = a[i].lowercaseChar().compareTo(b[j].lowercaseChar())
                if (order != 0) return@Comparator order
                i++
                j++
            }
        }
        (a.length - i).compareTo(b.length - j)
    }

    fun goodName(name: String) = Disk.allowed(name.trim())

    fun size(context: Context, bytes: Long, exact: Boolean = false): String {
        val text = if (exact || bytes <= 900) context.getString(R.string.byte_size, NumberFormat.getIntegerInstance().format(bytes))
            else Formatter.formatShortFileSize(context, bytes)
        return text.replace(' ', '\u00a0')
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
