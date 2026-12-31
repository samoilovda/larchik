package icu.samoilov.archiver

import icu.samoilov.archiver.engine.Entry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.text.Normalizer
import java.util.zip.CRC32

internal fun String.storageKey() = Normalizer.normalize(uppercase().lowercase(), Normalizer.Form.NFC)

object Compare {
    sealed interface Side
    data class Folder(val root: File) : Side
    data class Inside(val entries: List<Entry>, val path: String = "") : Side
    enum class Verdict { OnlyLeft, OnlyRight, Different, Same, Unsure }
    data class Item(val path: String, val folder: Boolean, val size: Long?, val crc: Long? = null, val file: File? = null,
        val modified: Long? = null, val date: String? = null)
    data class Row(val left: Item?, val right: Item?, val verdict: Verdict)
    class Result(val rows: List<Row>) {
        val counts = rows.groupingBy { it.verdict }.eachCount()
        fun take(fromLeft: Boolean) = rows.mapNotNull { row ->
            val only = if (fromLeft) Verdict.OnlyLeft else Verdict.OnlyRight
            if (row.verdict != only && row.verdict != Verdict.Different) null
            else if (fromLeft) row.left else row.right
        }
    }

    private class Tree {
        val items = linkedMapOf<String, Item>()
        val uncertain = hashSetOf<String>()
        private val parents = hashMapOf<String, String>()

        fun add(item: Item, failed: Boolean = false) {
            val key = item.path.storageKey()
            if (failed || key in items || item.path.split('/').any { it == ".." || it == "." }) uncertain += key
            items[key] = item
            var path = item.path
            while ('/' in path) {
                path = path.substringBeforeLast('/')
                val parent = path.storageKey()
                val old = parents.putIfAbsent(parent, path)
                if (old == path) break
                if (old != null) uncertain += parent
            }
        }

        fun leaves() {
            for ((key, path) in parents) {
                val item = items[key] ?: continue
                if (item.path != path || !item.folder) uncertain += key
                if (key !in uncertain) items.remove(key)
            }
        }

        fun unsure(key: String): Boolean {
            var path = key
            while (path.isNotEmpty()) {
                if (path in uncertain) return true
                path = path.substringBeforeLast('/', "")
            }
            return "" in uncertain
        }
    }

    private suspend fun tree(side: Side, progress: (String) -> Unit): Tree {
        val tree = Tree()
        when (side) {
            is Folder -> {
                fun path(file: File) = file.relativeTo(side.root).invariantSeparatorsPath
                walk(side.root, { tree.add(Item(path(it), true, null, file = it), failed = true) }) { file, info ->
                    if (file != side.root) {
                        if (file.name.startsWith(".larchik-", true)) return@walk false
                        val name = path(file)
                        progress(name)
                        tree.add(Item(name, info.isDirectory, info.size(), file = file, modified = info.lastModifiedTime().toMillis()))
                    }
                    true
                }
            }
            is Inside -> {
                val prefix = side.path.trim('/').let { if (it.isEmpty()) "" else "$it/" }
                for (entry in side.entries) {
                    currentCoroutineContext().ensureActive()
                    if (!entry.path.startsWith(prefix)) continue
                    val path = entry.path.removePrefix(prefix).trimEnd('/')
                    if (path.isEmpty()) continue
                    progress(path)
                    tree.add(Item(path, entry.isFolder, entry.size, entry.crc?.takeIf { it.length == 8 }?.toLongOrNull(16), date = entry.modified))
                }
            }
        }
        tree.leaves()
        return tree
    }

    suspend fun compare(left: Side, right: Side, completed: (Row) -> Unit = {}, progress: (String) -> Unit = {}): Result = withContext(Dispatchers.IO) {
        val a = tree(left, progress)
        val b = tree(right, progress)
        val buffer = ByteArray(64 * 1024)
        suspend fun sum(item: Item): Long? {
            val file = item.file ?: return item.crc
            val crc = CRC32()
            var size = 0L
            return try {
                Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { input ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        crc.update(buffer, 0, n)
                        size += n
                        if (size % (4 shl 20) == 0L) progress(item.path)
                    }
                }
                crc.value.takeIf { size == item.size }
            } catch (_: IOException) { null }
        }
        val rows = (a.items.keys + b.items.keys).map { key ->
            currentCoroutineContext().ensureActive()
            val x = a.items[key]
            val y = b.items[key]
            val verdict = when {
                a.unsure(key) || b.unsure(key) -> Verdict.Unsure
                x == null -> Verdict.OnlyRight
                y == null -> Verdict.OnlyLeft
                x.folder != y.folder -> Verdict.Different
                x.folder -> Verdict.Same
                x.size == null || y.size == null -> Verdict.Unsure
                x.size != y.size -> Verdict.Different
                // An archive keeps no sum of nothing, and there is nothing to differ.
                x.size == 0L -> Verdict.Same
                x.file == null && x.crc == null || y.file == null && y.crc == null -> Verdict.Unsure
                else -> {
                    progress(x.path)
                    val first = sum(x)
                    val second = sum(y)
                    when {
                        first == null || second == null -> Verdict.Unsure
                        first == second -> Verdict.Same
                        else -> Verdict.Different
                    }
                }
            }
            Row(x, y, verdict).also(completed)
        }
        Result(rows)
    }
}
