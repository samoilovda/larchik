package icu.samoilov.archiver

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.PriorityQueue

internal fun File.inPrivateFolder() = generateSequence(absoluteFile) { it.parentFile }.any { it.name.startsWith(".larchik-", true) }

object Room {
    data class Item(val file: File, val size: Long)
    /** Children have the known part of their size, or null when the folder itself could not be opened. */
    data class Result(val children: Map<File, Long?>, val biggest: List<Item>, val unreadable: Set<File>, val folders: Set<File> = emptySet())

    suspend fun scan(root: File, limit: Int, partial: (Result) -> Unit = {}): Result = withContext(Dispatchers.IO) {
        require(limit >= 0)
        val sizes = linkedMapOf<File, Long?>()
        val biggest = PriorityQueue(compareBy(Item::size))
        val failed = mutableSetOf<File>()
        val folders = mutableSetOf<File>()
        val seen = hashSetOf<Any>()
        fun result() = Result(sizes.toMap(), biggest.sortedByDescending(Item::size), failed.toSet(), folders.toSet())
        if (root.inPrivateFolder()) return@withContext result().also(partial)
        var count = 0
        var next = 0L
        walk(root, { file ->
            if (!file.name.startsWith(".larchik-", true)) {
                failed += file
                if (file.parentFile == root) sizes[file] = null
            }
        }) { file, info ->
            if (file.name.startsWith(".larchik-", true)) return@walk false
            if (file != root) {
                val child = root.resolve(file.relativeTo(root).path.substringBefore(File.separatorChar))
                if (info.isDirectory) { sizes.putIfAbsent(child, 0L); if (file.parentFile == root) folders += child }
                else if (info.fileKey()?.let(seen::add) != false) {
                    sizes[child] = (sizes[child] ?: 0L) + info.size()
                    if (limit > 0 && (biggest.size < limit || info.size() > biggest.peek()!!.size)) {
                        if (biggest.size == limit) biggest.remove()
                        biggest.add(Item(file, info.size()))
                    }
                }
                if (++count == 1 || count % 128 == 0 && System.nanoTime() >= next) {
                    partial(result())
                    next = System.nanoTime() + 150_000_000
                }
            }
            true
        }
        result().also(partial)
    }
}
