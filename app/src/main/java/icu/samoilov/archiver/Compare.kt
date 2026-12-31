package icu.samoilov.archiver

import icu.samoilov.archiver.engine.Entry
import icu.samoilov.archiver.engine.TooManyFiles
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
        val modified: Long? = null, val date: String? = null, val stamp: FileStamp? = null)
    data class Row(val left: Item?, val right: Item?, val verdict: Verdict)
    class Result(val rows: List<Row>) {
        val counts = rows.groupingBy { it.verdict }.eachCount()
        fun take(fromLeft: Boolean) = rows.mapNotNull { row ->
            val only = if (fromLeft) Verdict.OnlyLeft else Verdict.OnlyRight
            if (row.verdict != only && row.verdict != Verdict.Different) null
            else if (fromLeft) row.left else row.right
        }
    }

    private class Node(val name: String) {
        var children: MutableMap<String, Node>? = null
        var item: Item? = null
        var uncertain = false
    }

    private class Tree {
        val items = linkedMapOf<String, Node>()
        private val root = Node("")
        private var count = 0

        fun add(item: Item, failed: Boolean = false) {
            var node = root
            val key = item.path.storageKey()
            if (key.isNotEmpty()) {
                val parts = key.split('/')
                for ((i, name) in item.path.split('/').withIndex()) {
                    val children = node.children ?: hashMapOf<String, Node>().also { node.children = it }
                    node = children.getOrPut(parts[i]) {
                        if (++count > 300_000) throw TooManyFiles()
                        Node(name)
                    }
                    if (node.name != name || name == ".." || name == ".") node.uncertain = true
                }
            }
            if (failed || node.item != null) node.uncertain = true
            node.item = item
            items[key] = node
        }

        suspend fun leaves() {
            val iterator = items.values.iterator()
            while (iterator.hasNext()) {
                currentCoroutineContext().ensureActive()
                val node = iterator.next()
                if (node.children == null) continue
                if (!node.item!!.folder) node.uncertain = true
                if (!node.uncertain) iterator.remove()
            }
        }

        fun unsure(key: String): Boolean {
            var node = root
            if (node.uncertain) return true
            for (name in key.split('/')) {
                node = node.children?.get(name) ?: return false
                if (node.uncertain) return true
            }
            return false
        }
    }

    private suspend fun Inside.checkPaths() {
        var left = 8 shl 20
        for (entry in entries) {
            currentCoroutineContext().ensureActive()
            left -= entry.path.length
            if (left < 0 || entry.path.count { it == '/' } >= 256) throw TooManyFiles()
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
                        tree.add(Item(name, info.isDirectory, info.size(), file = file, modified = info.lastModifiedTime().toMillis(), stamp = file.stamp(info)))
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
        if (left is Inside) left.checkPaths()
        if (right is Inside) right.checkPaths()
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
                crc.value.takeIf { size == item.size && file.stamp() == item.stamp }
            } catch (_: IOException) { null }
        }
        val rows = (a.items.keys + b.items.keys).map { key ->
            currentCoroutineContext().ensureActive()
            var x = a.items[key]?.item
            var y = b.items[key]?.item
            val verdict = when {
                a.unsure(key) || b.unsure(key) -> Verdict.Unsure
                x == null -> Verdict.OnlyRight
                y == null -> Verdict.OnlyLeft
                x.path != y.path && (left !is Folder && right !is Folder ||
                    left is Folder && !sameName(left.root, y.path, x.file!!) ||
                    right is Folder && !sameName(right.root, x.path, y.file!!)) -> Verdict.Unsure
                x.folder != y.folder -> Verdict.Different
                x.folder -> Verdict.Same
                x.size == null || y.size == null -> Verdict.Unsure
                x.size != y.size -> Verdict.Different
                // An archive keeps no sum of nothing, and there is nothing to differ.
                x.size == 0L -> Verdict.Same
                x.file == null && x.crc == null || y.file == null && y.crc == null -> Verdict.Unsure
                else -> {
                    progress(x.path)
                    if (x.file != null) x = x.copy(crc = sum(x))
                    if (y.file != null) y = y.copy(crc = sum(y))
                    when {
                        x.crc == null || y.crc == null -> Verdict.Unsure
                        x.crc == y.crc -> Verdict.Same
                        else -> Verdict.Different
                    }
                }
            }
            Row(x, y, verdict).also(completed)
        }
        Result(rows)
    }
}
