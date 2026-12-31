package icu.samoilov.archiver

import icu.samoilov.archiver.Compare.Item
import icu.samoilov.archiver.Compare.Row
import icu.samoilov.archiver.Compare.Verdict
import icu.samoilov.archiver.engine.SourceChanged
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.CRC32

internal fun Row.reversed() = Row(right, left, when (verdict) {
    Verdict.OnlyLeft -> Verdict.OnlyRight
    Verdict.OnlyRight -> Verdict.OnlyLeft
    else -> verdict
})

internal val Row.canTake get() = verdict == Verdict.OnlyLeft || verdict == Verdict.Different

/** Never follow a link or turn an archive name into an absolute path. */
internal fun child(root: File, path: String, create: Boolean = false): File {
    val parts = path.split('/')
    if (parts.any { !Disk.allowed(it) || it.startsWith(".larchik-", true) }) throw SourceChanged(File(path))
    var at = root
    for (name in parts) {
        if (create && at != root && Files.notExists(at.toPath(), NOFOLLOW_LINKS)) Files.createDirectory(at.toPath())
        if (!Files.isDirectory(at.toPath(), NOFOLLOW_LINKS)) throw SourceChanged(at)
        at = at.resolve(name)
    }
    return at
}

internal fun sameName(root: File, path: String, file: File): Boolean = try {
    val alias = child(root, path).toPath()
    !Files.isSymbolicLink(alias) && Files.isSameFile(alias, file.toPath())
} catch (_: IOException) { false } catch (_: SourceChanged) { false }

private fun Item.check(file: File) {
    val info = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    if (folder && (!info.isDirectory || file.list()?.isEmpty() != true) ||
        !folder && (!info.isRegularFile || size != null && info.size() != size) ||
        stamp != null && file.stamp(info) != stamp ||
        modified != null && info.lastModifiedTime().toMillis() != modified) throw SourceChanged(file)
}

internal suspend fun takeRow(
    row: Row, source: File, into: File, part: File, buffer: ByteArray,
    trash: (File) -> Trash.Thrown, restore: (Trash.Thrown) -> File, progress: (Int) -> Unit,
): Trash.Thrown? {
    val context = currentCoroutineContext()
    require(row.canTake)
    val item = checkNotNull(row.left)
    val old = row.right
    val path = old?.path ?: item.path
    item.check(source)
    val crc = CRC32()
    fun read(file: File, write: (Int) -> Unit) {
        Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { input ->
            while (true) {
                context.ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                crc.update(buffer, 0, n)
                write(n)
            }
        }
    }
    if (item.folder) Files.createDirectory(part.toPath())
    else {
        FileChannel.open(part.toPath(), CREATE_NEW, WRITE).use { output ->
            val block = ByteBuffer.wrap(buffer)
            read(source) { n ->
                block.clear().limit(n)
                while (block.hasRemaining()) { context.ensureActive(); output.write(block) }
                progress(n)
            }
            output.force(true)
        }
        val sum = crc.value
        crc.reset()
        read(part) {}
        if (sum != crc.value || item.crc != null && item.crc != sum || source.length() != part.length()) throw SourceChanged(source)
        part.setLastModified(source.lastModified())
    }
    val target = child(into, path, create = true)
    if (old?.file != null && item.path != path && !sameName(into, item.path, target)) throw SourceChanged(target)
    item.check(source)
    old?.check(target)
    // A sync may keep both the size and the time of a file it has replaced.
    if (old?.crc != null) {
        crc.reset()
        read(target) {}
        if (crc.value != old.crc) throw SourceChanged(target)
        old.check(target)
    }
    context.ensureActive()
    // No suspension between putting the old version away and giving the new one its name.
    val gone = old?.let { trash(target) }
    try {
        Files.move(part.toPath(), target.toPath())
    } catch (e: Exception) {
        if (gone != null) restore(gone)
        throw e
    }
    return gone
}
