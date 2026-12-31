package icu.samoilov.archiver

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.PriorityQueue

internal suspend fun walk(root: File, failed: (File) -> Unit, visit: (File, BasicFileAttributes) -> Boolean) {
    val context = currentCoroutineContext()
    Files.walkFileTree(root.toPath(), object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
            context.ensureActive()
            return if (visit(dir.toFile(), attrs)) FileVisitResult.CONTINUE else FileVisitResult.SKIP_SUBTREE
        }

        override fun visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult {
            context.ensureActive()
            if (attrs.isRegularFile) visit(path.toFile(), attrs)
            return FileVisitResult.CONTINUE
        }

        override fun visitFileFailed(path: Path, error: IOException): FileVisitResult {
            context.ensureActive()
            failed(path.toFile())
            return FileVisitResult.CONTINUE
        }

        override fun postVisitDirectory(dir: Path, error: IOException?): FileVisitResult {
            if (error != null) failed(dir.toFile())
            return FileVisitResult.CONTINUE
        }
    })
}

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
        var count = 0
        var next = 0L
        walk(root, { file ->
            failed += file
            if (file.parentFile == root) sizes[file] = null
        }) { file, info ->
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
