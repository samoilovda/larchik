package icu.samoilov.archiver

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

// The chooser gets the same addresses in both the stream list and ClipData.
internal fun fitsShare(uris: List<String>) = uris.sumOf { it.length.toLong() } <= 64 * 1024

internal class Transfer(val from: Panel, paths: Collection<String>) {
    val archive = from.archive
    val paths = paths.toList()
    val files = if (archive == null) paths.map(::File) else emptyList()
    private val parents = files.mapTo(HashSet()) { it.parentFile }
    private val sources = files.toHashSet()

    fun exportable() = ArchiverModel.toShare(files).takeIf { items ->
        items.all { Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
    }.orEmpty()

    fun allows(into: File) = paths.isNotEmpty() && into !in parents &&
        generateSequence(into) { it.parentFile }.none { it in sources }
}

internal fun Panel.drag(path: String) = Transfer(this, if (path in selected) selected else listOf(path))

internal fun Panel.accepts(transfer: Transfer?) = revision != null && archive != null &&
    transfer != null && transfer.from !== this && transfer.from.revision == null && transfer.paths.isNotEmpty()

/** A folder row takes the drop itself. A file row stands for the folder it lies in: a full list leaves no other place to aim at. */
internal fun Panel.destination(transfer: Transfer?, row: File? = null, directory: Boolean = false): File? {
    if (transfer?.from?.revision != null || archive != null || choosing || folder == null) return null
    val into = if (directory) row else folder.takeIf { transfer == null || transfer.from !== this }
    if (into == null || !Disk.ordinary(into)) return null
    return into.takeIf { transfer == null || transfer.allows(it) }
}

/** Follow the names the core actually wrote. Archive paths are never resolved against the destination. */
internal fun extractedRoots(parts: File, picked: List<String>): List<File> {
    require(picked.isNotEmpty())
    val parents = HashSet<String>()
    for (path in picked) {
        var parent = path.substringBeforeLast('/', "")
        while (parent.isNotEmpty() && parents.add(parent)) {
            parents += Storage.safe(parent)
            parent = parent.substringBeforeLast('/', "")
        }
    }
    val roots = mutableListOf<File>()
    fun collect(folder: File) {
        for (file in folder.listFiles() ?: throw IOException(folder.name)) {
            if (Files.isSymbolicLink(file.toPath())) continue
            if (file.isDirectory && file.toRelativeString(parts) in parents) collect(file)
            else roots += file
        }
    }
    collect(parts)
    return roots
}
