package icu.samoilov.archiver

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.zip.CRC32

/** Neither the number of a file nor its ctime: on shared storage Android hands out new ones when memory runs low. */
data class FileStamp(val size: Long, val modified: FileTime)

internal fun File.stamp(info: BasicFileAttributes = Files.readAttributes(toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)) =
    FileStamp(info.size(), info.lastModifiedTime())

/**
 * Moves, copies and renames what people keep on the phone. An archive can be made again, these
 * files often cannot, so: nothing is ever written over, and an original goes only after its copy
 * has been read back.
 */
object Disk {
    /** @property left names of the originals that stayed although they were to be moved: they changed on the way */
    class Done(val files: List<File>, val left: List<String>)

    private const val FORBIDDEN = "\"*:<>?|\\/"

    internal class Reserved(folder: String? = null) : IllegalArgumentException(folder)
    internal fun reserved(name: String) = name.startsWith(".larchik-", true)
    internal fun ordinary(file: File) = generateSequence(file) { it.parentFile }.none { reserved(it.name) }

    internal fun checkDestination(file: File, privateFolders: List<File> = emptyList()) {
        val real = file.canonicalFile
        if (!ordinary(file) || !ordinary(real) || privateFolders.any { file.startsWith(it) || real.startsWith(it.canonicalFile) }) throw Reserved()
    }

    /** What phone storage and memory cards take. The dot and the space at the end are lost on cards. */
    fun allowed(name: String) = !reserved(name) && name.isNotBlank() && name != "." && name != ".." && name.none { it in FORBIDDEN || it.isISOControl() } &&
        !name.endsWith('.') && name == name.trim() && name.toByteArray().size <= 255

    /** Its own name if nobody has it, else with a number. */
    fun free(parent: File, name: String, folder: Boolean): File = parent.resolve(name).takeIf { !there(it) } ?: Storage.free(parent, name, folder)

    private fun there(file: File) = Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)
    internal fun attributes(file: File) = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

    /** @return false when the name is taken. */
    fun rename(file: File, name: String, privateFolders: List<File> = emptyList()): Boolean {
        require(allowed(name)) { "name" }
        checkDestination(file.absoluteFile.parentFile!!, privateFolders)
        if (name == file.name) return true
        val target = file.resolveSibling(name)
        // Phone storage takes note.txt and Note.txt for one file, and that one is free to change its own letters.
        if (there(target) && !Files.isSameFile(file.toPath(), target.toPath())) return false
        Files.move(file.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        return true
    }

    /** A folder cannot go into itself. */
    fun within(folder: File, source: File): Boolean = generateSequence(folder) { it.parentFile }.any { there(it) && Files.isSameFile(it.toPath(), source.toPath()) }

    /** @return false when they are on different storages, and only a copy can get there. */
    private fun moveAtOnce(source: File, target: File): Boolean = try {
        // It would write over a file, and the caller has just made sure there is none.
        Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        true
    } catch (_: AtomicMoveNotSupportedException) { false }

    private class Item(val source: File, val path: String, info: BasicFileAttributes) {
        val folder = info.isDirectory
        val stamp = source.stamp(info)
        val modified get() = stamp.modified.toMillis()
        var copied = 0L
    }

    /** Folders before what is in them. A folder that cannot be read is an error: taken for an empty one, it would be lost. */
    private suspend fun scan(file: File, items: MutableList<Item>? = null, path: String = ""): Long {
        currentCoroutineContext().ensureActive()
        if (items != null && reserved(file.name)) throw Reserved()
        val about = attributes(file)
        if (!about.isDirectory && !about.isRegularFile) throw IOException("${file.name}: not a file")
        items?.add(Item(file, path, about))
        if (!about.isDirectory) return about.size()
        val inside = file.listFiles() ?: throw IOException("${file.name}: cannot be read")
        return inside.sorted().sumOf { scan(it, items, if (path.isEmpty()) it.name else "$path/${it.name}") }
    }

    suspend fun size(sources: List<File>): Long = sources.sumOf { scan(it) }

    /** Folders of [sources] that have a namesake in [into]: they can become one, or stay two. */
    fun namesakes(sources: List<File>, into: File): List<String> = sources.filter { merges(it, into.resolve(it.name)) }.map { it.name }

    private fun merges(source: File, target: File, info: BasicFileAttributes = attributes(source)) = there(target) && info.isDirectory && attributes(target).isDirectory && !Files.isSameFile(source.toPath(), target.toPath())

    /** What goes where when folders become one. Nothing gives way: of two different files with one name both stay. */
    private class Plan(val privateFolders: List<File>) {
        val moves = mutableListOf<Pair<File, File>>()
        /** Files that are there already, to the last byte. */
        val same = mutableListOf<Pair<Item, File>>()
        /** Folders whose contents went on their own, the outer ones first. */
        val folders = mutableListOf<Pair<Item, File>>()
    }

    private suspend fun plan(source: File, into: File, merge: Boolean, plan: Plan) {
        currentCoroutineContext().ensureActive()
        if (reserved(source.name)) throw Reserved()
        val target = into.resolve(source.name)
        val info = if (merge) attributes(source) else null
        when {
            info != null && merges(source, target, info) -> {
                checkDestination(target, plan.privateFolders)
                plan.folders += Item(source, "", info) to target
                (source.listFiles() ?: throw IOException("${source.name}: cannot be read")).sorted().forEach { plan(it, target, true, plan) }
            }
            else -> {
                // Looked at before the comparison: a change after it shows.
                val item = if (info?.isRegularFile == true && there(target)) Item(source, "", info) else null
                if (item != null && same(source, target)) plan.same += item to target else plan.moves += source to into
            }
        }
    }

    /** As much as there is, up to all of [buffer]. Java's own readNBytes is only in Android 13. */
    fun InputStream.fill(buffer: ByteArray): Int {
        var at = 0
        while (at < buffer.size) { val count = read(buffer, at, buffer.size - at); if (count < 0) break; at += count }
        return at
    }

    internal suspend fun same(a: File, b: File): Boolean {
        val (one, two) = attributes(a) to attributes(b)
        if (!one.isRegularFile || !two.isRegularFile || one.size() != two.size() || Files.isSameFile(a.toPath(), b.toPath())) return false
        a.inputStream().use { first -> b.inputStream().use { second ->
            val (x, y) = ByteArray(1 shl 18) to ByteArray(1 shl 18)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = first.fill(x)
                if (second.fill(y) != count || !x.contentEquals(y)) return false
                if (count < x.size) return true
            }
        } }
    }

    /**
     * @param merge whether folders of one name become one
     * @param part a new folder in [into] for what is half done. The caller removes it afterwards, whatever happens.
     * @param progress bytes copied so far
     */
    suspend fun copy(sources: List<File>, into: File, part: File, merge: Boolean = false, progress: (Long) -> Unit = {}): Done = bring(sources, into, part, keep = true, atOnce = false, merge, progress)

    /** @param atOnce false only in tests: this computer has no second storage to move to */
    suspend fun move(sources: List<File>, into: File, part: File, merge: Boolean = false, atOnce: Boolean = true, progress: (Long) -> Unit = {}): Done = bring(sources, into, part, keep = false, atOnce, merge, progress)

    internal fun roots(files: List<File>): List<File> {
        val all = files.toHashSet()
        return files.filter { file -> generateSequence(file.parentFile) { it.parentFile }.none { it in all } }
    }

    internal suspend fun bring(
        sources: List<File>, into: File, part: File, keep: Boolean, atOnce: Boolean, merge: Boolean, progress: (Long) -> Unit,
        privateFolders: List<File> = emptyList(), movedFolder: (File, File) -> Unit = { _, _ -> }, changed: (File?, File) -> Unit = { _, _ -> },
    ): Done {
        checkDestination(into, privateFolders)
        sources.forEach { require(!within(into, it)) { "into itself" } }
        // What goes with its folder does not go once more.
        @Suppress("NAME_SHADOWING") val sources = roots(sources).toSet()
        val done = mutableListOf<File>()
        val left = mutableListOf<String>()
        var copied = 0L
        val plan = Plan(privateFolders)
        for (source in sources) {
            if (!keep && Files.isSameFile(source.parentFile!!.toPath(), into.toPath())) { done += source; continue }
            val folders = plan.folders.size
            val same = plan.same.size
            plan(source, into, merge, plan)
            if (plan.folders.size > folders || plan.same.size > same) done += into.resolve(source.name)
        }
        for ((number, move) in plan.moves.withIndex()) {
            val (source, into) = move
            currentCoroutineContext().ensureActive()
            val folder = attributes(source).isDirectory
            if (atOnce) {
                val target = free(into, source.name, folder)
                if (moveAtOnce(source, target)) { if (folder) movedFolder(source, target); changed(source, target); if (source in sources) done += target; continue }
            }
            // One by one: after a cancel each is either here or there, whole.
            val items = mutableListOf<Item>()
            scan(source, items)
            val place = part.resolve("$number")
            if (!place.mkdirs()) throw IOException("${into.name}: cannot be written")
            val made = place.resolve(source.name)
            fun staged(item: Item) = if (item.path.isEmpty()) made else made.resolve(item.path)
            for (item in items) {
                currentCoroutineContext().ensureActive()
                val target = staged(item)
                if (item.folder) { if (!target.mkdir()) throw IOException("${item.source.name}: cannot be written") }
                else copyFile(item, target, check = !keep) { copied += it; progress(copied) }
            }
            // A folder changes its date with every file put into it.
            for (item in items.asReversed()) {
                currentCoroutineContext().ensureActive()
                val file = staged(item)
                if (item.folder) {
                    if (!attributes(file).isDirectory) throw IOException(item.path)
                    file.setLastModified(item.modified)
                } else if (!keep && (!attributes(file).isRegularFile || file.length() != item.copied)) throw IOException(item.path)
            }
            val target = free(into, source.name, folder)
            if (!moveAtOnce(made, target)) throw IOException("${into.name}: cannot be written")
            if (source in sources) done += target
            val moved = !keep && remove(items)
            if (!keep && !moved) left += source.name
            if (folder && moved) movedFolder(source, target)
            changed(source.takeUnless { keep }, target)
        }
        if (!keep) {
            plan.same.forEach { (item, target) ->
                // The other copy may have vanished while the rest of the folder was moving.
                val stillThere = try { same(item.source, target) } catch (_: IOException) { false }
                if (!stillThere || !remove(listOf(item))) left += item.source.name else changed(item.source, target)
            }
            // Only empty ones go: whatever came meanwhile keeps its folder.
            for ((item, target) in plan.folders.asReversed()) {
                val source = item.source
                currentCoroutineContext().ensureActive()
                if (removeFolder(item)) movedFolder(source, target) else if (source.name !in left) left += source.name
            }
        }
        return Done(done, left)
    }

    private suspend fun copyFile(item: Item, target: File, check: Boolean, progress: (Long) -> Unit) {
        val buffer = ByteArray(1 shl 20)
        val sum = CRC32()
        var size = 0L
        Files.newInputStream(item.source.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
            FileChannel.open(target.toPath(), CREATE_NEW, WRITE).use { output ->
                val block = ByteBuffer.wrap(buffer)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    block.clear().limit(count)
                    while (block.hasRemaining()) { currentCoroutineContext().ensureActive(); output.write(block) }
                    sum.update(buffer, 0, count)
                    size += count
                    progress(count.toLong())
                }
                // The original goes next, so the copy has to be on the card and not on its way there.
                if (check) output.force(true)
            }
        }
        target.setLastModified(item.modified)
        if (check) {
            item.copied = target.length()
            val copy = CRC32()
            target.inputStream().use { input ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    copy.update(buffer, 0, count)
                }
            }
            if (item.copied != size || copy.value != sum.value) throw IOException("${item.source.name}: the copy differs")
        }
    }

    // deleteDirectory refuses a file even if it appeared after the last stat.
    private fun removeFolder(item: Item): Boolean = try {
        val path = item.source.toPath()
        Files.newDirectoryStream(path.parent).use { parent ->
            if (parent !is SecureDirectoryStream<Path> || !item.folder) return@use false
            parent.deleteDirectory(path.fileName)
            true
        }
    } catch (_: IOException) { false }

    /** Only what has been copied, and only if it is still the same: files that came meanwhile stay, and so do their folders. */
    private suspend fun remove(items: List<Item>): Boolean {
        var all = true
        for (item in items.asReversed()) {
            currentCoroutineContext().ensureActive()
            val gone = if (item.folder) removeFolder(item) else try {
                val now = attributes(item.source)
                now.isRegularFile && item.source.stamp(now) == item.stamp && item.source.delete()
            } catch (_: IOException) { false }
            if (!gone) all = false
        }
        return all
    }

    /** For good. Does not go through links: what they lead to belongs to somebody else. @return whether nothing is left */
    fun erase(file: File): Boolean {
        if (!there(file)) return true
        try {
            Files.walkFileTree(file.toPath(), object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult { Files.deleteIfExists(file); return FileVisitResult.CONTINUE }
                override fun visitFileFailed(file: Path, error: IOException) = FileVisitResult.CONTINUE
                override fun postVisitDirectory(folder: Path, error: IOException?): FileVisitResult { try { Files.deleteIfExists(folder) } catch (_: IOException) {}; return FileVisitResult.CONTINUE }
            })
        } catch (_: IOException) {}
        return !there(file)
    }
}
