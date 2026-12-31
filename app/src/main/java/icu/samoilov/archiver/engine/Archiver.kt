package icu.samoilov.archiver.engine

import icu.samoilov.archiver.Disk.fill
import java.io.File

class PasswordNeeded(val wrong: Boolean) : Exception()
/** @property onlyLinks nothing is wrong but the links: phone storage cannot hold them. */
class ArchiveError(message: String, val onlyLinks: Boolean = false) : Exception(message)
/** The list alone would take more memory than Android gives an app. */
class TooManyFiles : Exception()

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
) {
    /** The files among [paths] and in the folders among them, or all when it is empty. */
    fun files(paths: Collection<String>): List<Entry> {
        val picked = paths.toHashSet()
        return entries.filter { !it.isFolder && (picked.isEmpty() || it.path.within(picked)) }
    }

    enum class Core { Rust, SevenZip }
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
class Archiver(programs: File, cache: File, languages: () -> List<String>) {
    private val rust = RustCore(Program(File(programs, "libcore.so"), cache), languages)
    private val sevenZip = SevenZip(Program(File(programs, "lib7zz.so"), cache), cache, languages)

    /** @param encoding what the user picked, or null to detect it. */
    suspend fun open(source: File, password: String?, encoding: NameEncoding? = null): Archive =
        rust.open(source, password, encoding) ?: sevenZip.open(source, password, encoding)

    /**
     * Extracts [paths] with all that is inside them, or everything when it is empty, into [target].
     * @param flat without folders where the core can do so. 7-Zip leaves them, and the files are to be moved.
     */
    suspend fun extract(archive: Archive, target: File, paths: List<String> = emptyList(), flat: Boolean = false, progress: (Step) -> Unit) =
        when (archive.core) {
            Archive.Core.Rust -> rust.extract(archive, target, paths, flat, progress)
            Archive.Core.SevenZip -> sevenZip.extract(archive, target, paths, progress)
        }

    /** Reads everything and writes nothing. @return what is wrong, a line for each file */
    suspend fun test(archive: Archive, progress: (Step) -> Unit): List<String> =
        when (archive.core) {
            Archive.Core.Rust -> rust.test(archive, progress)
            Archive.Core.SevenZip -> sevenZip.test(archive, progress)
        }

    /** Is there something to tell a spoilt file by? A tar has nothing, unless what it is packed with does. */
    fun hasSums(archive: Archive): Boolean {
        if (archive.entries.none { !it.isFolder && it.size != 0L && it.crc == null && !it.encrypted }) return true
        val head = archive.file.inputStream().use { input -> ByteArray(6).let { it.copyOf(input.fill(it)) } }
        fun starts(vararg mark: Int) = head.size >= mark.size && mark.indices.all { head[it].toInt() and 0xFF == mark[it] }
        return archive.core == Archive.Core.Rust && (starts(0x1F, 0x8B) || starts(0x42, 0x5A, 0x68) || starts(0xFD, 0x37, 0x7A, 0x58, 0x5A))
    }

    /**
     * @param level 0 only stores, 1 to 9 compress
     * @param piece size of the files to cut the archive into, name.001 and so on, or 0 for one file
     */
    suspend fun create(target: File, sources: List<File>, level: Int, password: String?, piece: Long = 0, progress: (Step) -> Unit) =
        rust.create(target, sources, level, password, piece, progress)
}
