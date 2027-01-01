package icu.samoilov.archiver

import icu.samoilov.archiver.Disk.fill
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes

object Twins {
    data class Group(val files: List<File>, val size: Long, val marked: Set<File> = emptySet()) {
        init { require(files.size > 1 && marked.size < files.size && (marked.isEmpty() || files.toHashSet().containsAll(marked))) }
        val waste get() = size * (files.size - 1)
        fun mark(file: File, on: Boolean) = when {
            !on -> copy(marked = marked - file)
            file !in files || marked.size == files.size - 1 -> this
            else -> copy(marked = marked + file)
        }
        fun keep(file: File) = copy(marked = files.toSet() - file)
    }

    data class Result(val groups: List<Group>, val unreadable: Set<File>)

    suspend fun find(roots: List<File>, skip: Set<String> = emptySet(), progress: (File) -> Unit = {}): Result = withContext(Dispatchers.IO) {
        val failed = mutableSetOf<File>()
        val seen = hashSetOf<Any>()
        val sizes = hashMapOf<Long, MutableList<File>>()
        for (root in Disk.roots(roots.distinct())) {
            walk(root, { failed += it }) { file, info ->
                if (info.isDirectory) file.name !in skip && (file == root || !file.name.startsWith('.'))
                else {
                    if (info.size() > 0 && seen.add(info.fileKey() ?: file.absoluteFile)) {
                        sizes.getOrPut(info.size()) { mutableListOf() } += file
                        progress(file)
                    }
                    true
                }
            }
        }
        seen.clear()
        val buffer = ByteBuffer.allocate(64 * 1024)
        suspend fun matches(files: List<File>, ends: Boolean): List<List<File>> {
            val sums = hashMapOf<ByteBuffer, MutableList<File>>()
            for (file in files) {
                currentCoroutineContext().ensureActive()
                progress(file)
                try {
                    val key = ByteBuffer.wrap(sha256(file.toPath(), buffer, ends))
                    sums.getOrPut(key) { mutableListOf() } += file
                } catch (_: IOException) { failed += file }
            }
            return sums.values.filter { it.size > 1 }
        }
        val groups = mutableListOf<Group>()
        for ((size, files) in sizes) {
            currentCoroutineContext().ensureActive()
            if (files.size < 2) continue
            for (sample in matches(files, true)) {
                for (same in if (size <= 2 * buffer.capacity()) listOf(sample) else matches(sample, false))
                    groups += Group(same, size)
            }
        }
        Result(groups.sortedByDescending(Group::waste), failed)
    }

    suspend fun still(group: Group, file: File): Boolean = withContext(Dispatchers.IO) {
        if (file !in group.marked) return@withContext false
        val x = ByteArray(64 * 1024)
        val y = ByteArray(x.size)
        fun info(f: File) = Files.readAttributes(f.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        for (other in group.files) {
            currentCoroutineContext().ensureActive()
            if (other in group.marked) continue
            try {
                val a = info(file)
                val b = info(other)
                if (!a.isRegularFile || !b.isRegularFile || a.size() != group.size || b.size() != group.size ||
                    Files.isSameFile(file.toPath(), other.toPath())) continue
                val same = Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { first ->
                    Files.newInputStream(other.toPath(), NOFOLLOW_LINKS).use read@{ second ->
                        var left = group.size
                        while (left > 0) {
                            currentCoroutineContext().ensureActive()
                            val n = first.fill(x)
                            if (n == 0 || second.fill(y) != n) return@read false
                            for (i in 0 until n) if (x[i] != y[i]) return@read false
                            left -= n
                        }
                        left == 0L && first.read() < 0 && second.read() < 0
                    }
                }
                fun unchanged(f: File, before: BasicFileAttributes) = info(f).let {
                    it.isRegularFile && it.fileKey() == before.fileKey() && it.lastModifiedTime() == before.lastModifiedTime() && it.size() == group.size
                }
                if (same && unchanged(file, a) && unchanged(other, b)) return@withContext true
            } catch (_: IOException) { continue }
        }
        false
    }
}
