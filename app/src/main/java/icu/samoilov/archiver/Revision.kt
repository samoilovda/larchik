package icu.samoilov.archiver

import icu.samoilov.archiver.engine.Archive
import icu.samoilov.archiver.engine.Entry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

class Revision private constructor(val archive: Archive, private val edits: List<Change>) {
    constructor(archive: Archive) : this(archive, emptyList())

    enum class Reason(val code: Int) {
        Format(3), Encrypted(5), Split(6), Damaged(7), Prefix(8), Overlap(9), Duplicate(10), Changed(11), Verification(12)
    }
    class Refused(val reason: Reason) : IOException(reason.name)
    enum class State { Same, New, Replaced, Removed }
    data class Row(val entry: Entry, val state: State, val source: File? = null, val change: Int? = null)
    private class Change(val path: String, val files: List<Pair<Entry, File>>)
    val changes get() = edits.size

    fun remove(path: String) = Revision(archive, edits + Change(path.trim('/'), emptyList()))
    fun undo(index: Int) = Revision(archive, edits.toMutableList().apply { removeAt(index) })

    private suspend fun change(path: String, root: File): Change {
        require(path.split('/').none { it == ".." || it == "." || it.isEmpty() })
        val files = mutableListOf<Pair<Entry, File>>()
        val names = hashSetOf<String>()
        walk(root, { throw IOException(it.path) }) { file, info ->
            val name = if (file == root) path else path + "/" + file.relativeTo(root).invariantSeparatorsPath
            if (!names.add(name.storageKey())) throw Refused(Reason.Duplicate)
            val size = if (info.isDirectory) null else info.size()
            files += Entry(name, info.isDirectory, size, null, false) to file
            true
        }
        require(files.isNotEmpty())
        return Change(path, files)
    }

    /** One change per source, including its folders and their contents. */
    suspend fun add(path: String, sources: List<File>): Revision = withContext(Dispatchers.IO) {
        val prefix = path.trim('/').let { if (it.isEmpty()) "" else "$it/" }
        if (sources.distinctBy { it.name.storageKey() }.size != sources.size) throw Refused(Reason.Duplicate)
        Revision(archive, edits + sources.map { change(prefix + it.name, it.absoluteFile) })
    }

    suspend fun replace(path: String, source: File): Revision = withContext(Dispatchers.IO) {
        Revision(archive, edits + change(path.trim('/'), source.absoluteFile))
    }

    val rows: List<Row> by lazy {
        // Look up the last edit above each path instead of scanning the archive once per change.
        val roots = hashMapOf<String, Int>()
        for ((index, edit) in edits.withIndex()) roots[edit.path.storageKey()] = index
        fun last(key: String): Int? {
            var path = key
            var index = roots[""] ?: -1
            while (path.isNotEmpty()) {
                index = maxOf(index, roots[path] ?: -1)
                path = path.substringBeforeLast('/', "")
            }
            return index.takeIf { it >= 0 }
        }
        val names = archive.entries.map { it.path.storageKey() }
        val original = names.toHashSet()
        val added = linkedMapOf<String, Row>()
        for ((index, edit) in edits.withIndex()) {
            for ((entry, file) in edit.files) {
                val key = entry.path.storageKey()
                if (last(key) == index) added[key] = Row(entry, if (key in original) State.Replaced else State.New, file, index)
            }
        }
        archive.entries.mapIndexedNotNull { i, entry ->
            val key = names[i]
            if (key in added) return@mapIndexedNotNull null
            val change = last(key)
            Row(entry, if (change == null) State.Same else State.Removed, change = change)
        } + added.values
    }

    val counts by lazy { rows.groupingBy { it.state }.eachCount() }
    val reason: Reason? by lazy {
        val names = hashSetOf<String>()
        when {
            archive.damaged -> Reason.Damaged
            archive.entries.any { it.encrypted } -> Reason.Encrypted
            archive.file.extension.matches(Regex("(?i)z[0-9]+|[0-9]{3,}")) -> Reason.Split
            archive.core != Archive.Core.Rust || archive.file.extension.lowercase() !in
                setOf("zip", "apk", "apks", "xapk", "apkm", "jar", "cbz", "epub", "docx", "xlsx", "pptx", "odt", "ods", "odp") -> Reason.Format
            rows.any { it.state != State.Removed && !names.add(it.entry.path.storageKey()) } -> Reason.Duplicate
            else -> null
        }
    }
}
