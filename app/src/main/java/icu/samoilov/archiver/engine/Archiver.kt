package icu.samoilov.archiver.engine

import icu.samoilov.archiver.Disk.fill
import icu.samoilov.archiver.Revision
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class PasswordNeeded(val wrong: Boolean) : Exception()
/** @property onlyLinks nothing is wrong but the links: phone storage cannot hold them. */
open class ArchiveError(message: String, val onlyLinks: Boolean = false) : Exception(message) { internal var more = 0 }
/** The list alone would take more memory than Android gives an app. */
class TooManyFiles : Exception()
internal class SourceChanged(val file: File) : Exception(file.name)

/** How far the work is. @property files bytes of files behind, of [total]. Null when the core does not say. */
data class Step(val percent: Int, val files: Long? = null, val total: Long? = null)

data class Entry(
    val path: String,
    val isFolder: Boolean,
    val size: Long?,
    val modified: String?,
    val encrypted: Boolean,
    /** Place in the archive for [RustCore], -1 for [SevenZip]. */
    val index: Int = -1,
    /** What the archive tells about how the file is kept, null where it does not. */
    val packed: Long? = null,
    val method: String? = null,
    val crc: String? = null,
    val zipKey: String? = null,
)

data class Archive(
    /** The file the core opens: the archive, or the tar 7zz unpacked from a tar.Z and the like. */
    val file: File,
    val entries: List<Entry>,
    /** Null when the archive leaves nothing to choose. */
    val encoding: NameEncoding?,
    val password: String?,
    /** Not all of it could be read: [entries] is what is left. */
    val damaged: Boolean,
    val core: Core,
    /** Stored names to try encodings on, see [NameDetector.isRaw]. */
    val samples: List<String> = emptyList(),
    val zipVersion: String? = null,
    val safe: SafeState? = null,
) {
    /** The files among [paths] and in the folders among them, or all when it is empty. */
    fun files(paths: Collection<String>): List<Entry> {
        val picked = paths.toHashSet()
        return entries.filter { !it.isFolder && (picked.isEmpty() || it.path.within(picked)) }
    }

    internal fun covers(paths: List<String>): Boolean {
        if (paths.isEmpty()) return true
        val selected = paths.toHashSet()
        return entries.all { it.path.within(selected) }
    }
    enum class Core { Rust, SevenZip, Safe }
}

/** Is it one of [picked], or somewhere inside one? Goes by the folders above it: there may be thousands of picked ones. */
fun String.within(picked: Set<String>): Boolean {
    var path = this
    while (path.isNotEmpty()) {
        if (path in picked) return true
        path = path.substringBeforeLast('/', "")
    }
    return false
}

/**
 * Opens anything: 7z, ZIP and tar with the Rust core, and what it cannot read with 7-Zip.
 * @param programs the folder Android put the two programs in
 * @param languages of the phone, the likeliest first
 */
class Archiver(programs: File, cache: File, safe: () -> File? = { null }, languages: () -> List<String>) {
    val safe = SafeCore(cache, safe)
    private val rust = RustCore(Program(File(programs, "libcore.so"), cache), languages)
    private val sevenZip = SevenZip(Program(File(programs, "lib7zz.so"), cache), cache, languages)

    private val inspecting = Mutex()
    private val tar = cache.resolve("tar")

    /** A compressed tar read by 7zz needs a copy. Never carry it into the next search. */
    internal suspend fun <T> inspect(file: File, password: String?, read: suspend (Archive) -> T): T = inspecting.withLock {
        val dir = tar.resolve("search")
        try { read(withContext(Dispatchers.IO) { if (SafeCore.owns(file)) safe.open(file, password) else rust.open(file, password, null) ?: sevenZip.read(file, password, null, dir) }) }
        finally { withContext(NonCancellable + Dispatchers.IO) { dir.deleteRecursively(); tar.delete() } }
    }

    /** @param encoding what the user picked, or null to detect it. */
    suspend fun open(source: File, password: String?, encoding: NameEncoding? = null): Archive =
        withContext(Dispatchers.IO) { if (SafeCore.owns(source)) safe.open(source, password) else rust.open(source, password, encoding) ?: sevenZip.open(source, password, encoding) }

    /**
     * Extracts [paths] with all that is inside them, or everything when it is empty, into [target].
     * @param flat without folders where the core can do so. 7-Zip leaves them, and the files are to be moved.
     */
    suspend fun extract(archive: Archive, target: File, paths: List<String> = emptyList(), flat: Boolean = false, progress: (Step) -> Unit) =
        withContext(Dispatchers.Default) {
            when (archive.core) {
                Archive.Core.Rust -> rust.extract(archive, target, paths, flat, progress)
                Archive.Core.SevenZip -> sevenZip.extract(archive, target, paths, progress)
                Archive.Core.Safe -> safe.extract(archive, target, paths, flat, progress)
            }
        }

    /** Reads everything and writes nothing. @return what is wrong, a line for each file */
    suspend fun test(archive: Archive, progress: (Step) -> Unit): List<String> =
        withContext(Dispatchers.Default) {
            when (archive.core) {
                Archive.Core.Rust -> rust.test(archive, progress)
                Archive.Core.SevenZip -> sevenZip.test(archive, progress)
                Archive.Core.Safe -> safe.verify(archive.file, checkNotNull(archive.safe), progress).problems
            }
        }

    /** Is there something to tell a spoilt file by? A tar has nothing, unless what it is packed with does. */
    fun hasSums(archive: Archive): Boolean {
        if (archive.entries.none { !it.isFolder && it.size != 0L && it.crc == null && !it.encrypted }) return true
        val head = archive.file.inputStream().use { input -> ByteArray(6).let { it.copyOf(input.fill(it)) } }
        fun starts(vararg mark: Int) = head.size >= mark.size && mark.indices.all { head[it].toInt() and 0xFF == mark[it] }
        return archive.core == Archive.Core.Rust && (starts(0x1F, 0x8B) || starts(0x42, 0x5A, 0x68) || starts(0xFD, 0x37, 0x7A, 0x58, 0x5A))
    }

    suspend fun grep(query: String, files: List<File>, limit: Int, onLine: (Grep.Line) -> Unit) = rust.grep(query, files, limit, onLine)
    suspend fun log(file: File, old: File?, progress: (Int) -> Unit) = rust.log(file, old, progress)

    suspend fun protect(target: File, files: List<File>, percent: Int, progress: (Int) -> Unit) = rust.protect(target, files, percent, progress)
    suspend fun mending(file: File, into: File?, progress: (Int) -> Unit) = rust.mending(file, into, progress)
    suspend fun carve(file: File, into: File, progress: (Int) -> Unit) = rust.carve(file, into, progress)

    suspend fun revise(revision: Revision, target: File, progress: (Step) -> Unit) = rust.revise(revision, target, progress)

    /**
     * @param level 0 only stores, 1 to 9 compress
     * @param piece size of the files to cut the archive into, name.001 and so on, or 0 for one file
     */
    suspend fun create(target: File, sources: List<File>, level: Int, password: String?, piece: Long = 0, progress: (Step) -> Unit) =
        withContext(Dispatchers.IO) {
            // A writer may read only the original length even when the source grew.
            val sizes = HashMap<File, Long>()
            for (source in sources) {
                val files = source.walkTopDown().onEnter { !Files.isSymbolicLink(it.toPath()) }.onFail { file, e -> throw ArchiveError("${file.name}: ${e.message}") }
                for (file in files) {
                    currentCoroutineContext().ensureActive()
                    val info = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                    if (info.isRegularFile) {
                        if (!file.canRead()) throw SourceChanged(file)
                        sizes[file] = info.size()
                    }
                }
                if (!source.exists()) throw SourceChanged(source)
            }
            val before = target.parentFile?.list().orEmpty().toSet()
            if (target.name in before) throw java.nio.file.FileAlreadyExistsException(target.path)
            var done = false
            try {
                rust.create(target, sources, level, password, piece, progress)
                for ((file, size) in sizes) {
                    currentCoroutineContext().ensureActive()
                    if (!file.isFile || !file.canRead() || file.length() != size) throw SourceChanged(file)
                }
                done = true
            } catch (e: ArchiveError) {
                throw ArchiveError("${target.name}: ${e.message}")
            } finally {
                if (!done) target.parentFile?.listFiles()?.filter { it.name !in before && (it == target ||
                    piece > 0 && it.name.startsWith("${target.name}.") && it.extension.all(Char::isDigit)) }?.forEach { it.delete() }
            }
        }
}
