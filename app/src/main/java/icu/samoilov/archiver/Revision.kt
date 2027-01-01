package icu.samoilov.archiver

import icu.samoilov.archiver.engine.Archive
import icu.samoilov.archiver.engine.Entry
import icu.samoilov.archiver.engine.within
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

class Revision private constructor(val archive: Archive, private val edits: List<Change>) {
    constructor(archive: Archive) : this(archive, emptyList())

    enum class Reason(val code: Int) {
        Format(3), Encrypted(5), Split(6), Damaged(7), Prefix(8), Overlap(9), Duplicate(10), Changed(11), Verification(12)
    }
    class Refused(val reason: Reason, val path: String? = null) : IOException(path ?: reason.name)
    enum class State { Same, New, Replaced, Removed }
    data class Row(val entry: Entry, val state: State, val source: File? = null, val change: Int? = null)
    private class Change(val path: String, val files: List<Pair<Entry, File>>)
    val changes get() = edits.size

    fun remove(path: String) = Revision(archive, edits + Change(path.trim('/'), emptyList()))
    fun undo(index: Int) = Revision(archive, edits.toMutableList().apply { removeAt(index) })

    internal suspend fun edit(paths: Set<String>, restore: Boolean): Revision {
        val context = currentCoroutineContext()
        if (!restore) {
            val removed = rows.mapNotNullTo(hashSetOf()) { row ->
                context.ensureActive()
                row.entry.path.takeIf { row.state == State.Removed }
            }
            return Revision(archive, edits + paths.mapNotNull {
                context.ensureActive()
                if (it in removed) null else Change(it, emptyList())
            })
        }
        // A folder may only exist in the names of its children.
        val keys = paths.mapTo(hashSetOf()) { context.ensureActive(); it.storageKey() }
        val undo = rows.mapNotNullTo(hashSetOf()) { row ->
            context.ensureActive()
            row.change?.takeIf { row.entry.path.storageKey().within(keys) }
        }
        val parents = hashSetOf<String>()
        for (key in keys) {
            context.ensureActive()
            var path = key.substringBeforeLast('/', "")
            while (path.isNotEmpty() && parents.add(path)) path = path.substringBeforeLast('/', "")
        }
        // Split a folder edit at the siblings of the restored paths. Earlier additions can be hidden by a removal.
        val split = undo.associateBy { edits[it].path.storageKey() }.filterKeys { it in parents }
        val rest = mutableMapOf<Int, MutableMap<String, MutableList<Pair<Entry, File>>>>()
        fun keep(entry: Entry, file: File? = null, from: Int = -1) {
            context.ensureActive()
            var path = entry.path
            val key = path.storageKey()
            val index = last(key, split) ?: return
            if (from > index || key in parents || key.within(keys)) return
            while ('/' in path && path.substringBeforeLast('/').storageKey() !in parents) path = path.substringBeforeLast('/')
            val files = rest.getOrPut(index) { linkedMapOf() }.getOrPut(path) { mutableListOf() }
            if (from == index && file != null) files += entry to file
        }
        if (split.isNotEmpty()) {
            for (entry in archive.entries) keep(entry)
            for ((i, edit) in edits.withIndex()) for ((entry, file) in edit.files) keep(entry, file, i)
        }
        return Revision(archive, buildList {
            for ((i, edit) in edits.withIndex()) {
                context.ensureActive()
                if (i !in undo) add(edit) else for ((path, files) in rest[i].orEmpty()) add(Change(path, files))
            }
        })
    }

    internal suspend fun states(): Map<String, State> {
        val states = hashMapOf<String, State>()
        for (row in rows) {
            currentCoroutineContext().ensureActive()
            val path = row.entry.path.trimEnd('/')
            states[path] = row.state
            val index = row.change ?: continue
            if (row.state == State.Removed && edits[index].files.isEmpty()) states[edits[index].path] = State.Removed
        }
        return states
    }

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

    private fun last(key: String, roots: Map<String, Int>): Int? {
        var path = key
        var index = roots[""] ?: -1
        while (path.isNotEmpty()) {
            index = maxOf(index, roots[path] ?: -1)
            path = path.substringBeforeLast('/', "")
        }
        return index.takeIf { it >= 0 }
    }

    val rows: List<Row> by lazy {
        // Look up the last edit above each path instead of scanning the archive once per change.
        val roots = hashMapOf<String, Int>()
        for ((index, edit) in edits.withIndex()) roots[edit.path.storageKey()] = index
        val names = archive.entries.map { it.path.storageKey() }
        val original = names.toHashSet()
        val added = linkedMapOf<String, Row>()
        for ((index, edit) in edits.withIndex()) {
            for ((entry, file) in edit.files) {
                val key = entry.path.storageKey()
                if (last(key, roots) == index) added[key] = Row(entry, if (key in original) State.Replaced else State.New, file, index)
            }
        }
        archive.entries.mapIndexedNotNull { i, entry ->
            val key = names[i]
            if (key in added) return@mapIndexedNotNull null
            val change = last(key, roots)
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
