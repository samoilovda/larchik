package icu.samoilov.archiver

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/**
 * What people delete waits here for a month. Every storage has a trash of its own, so that
 * throwing away a film on a memory card takes no time and no room.
 *
 * `.larchik-trash/TIME-NUMBER/from` says where the file was, `.larchik-trash/TIME-NUMBER/item/` holds it.
 */
object Trash {
    const val FOLDER = ".larchik-trash"
    const val DAYS = 30
    private const val DAY = 24 * 60 * 60 * 1000L

    /** @property from where it was, from the top of its storage: a card may come back under another name */
    class Thrown(val item: File, val storage: File, val from: String, val time: Long) {
        internal val directory = item.isDirectory
        internal val entry: File get() = item.parentFile!!.parentFile!!
        fun daysLeft(now: Long): Int = (DAYS - (now - time) / DAY).toInt().coerceIn(0, DAYS)
    }

    /** @param storage the one [file] is on */
    fun put(file: File, storage: File, now: Long = System.currentTimeMillis()): Thrown {
        require(file != storage && file.startsWith(storage) && !file.startsWith(storage.resolve(FOLDER))) { "place" }
        val trash = storage.resolve(FOLDER)
        if (!trash.isDirectory && !trash.mkdir()) throw IOException("$FOLDER: cannot be written")
        // Photos thrown away are not to stay in the gallery.
        trash.resolve(".nomedia").let { if (!it.exists()) it.createNewFile() }
        val entry = generateSequence(0) { it + 1 }.map { trash.resolve("$now-$it") }.first { !it.exists() }
        val holder = entry.resolve("item")
        if (!holder.mkdirs()) throw IOException("$FOLDER: cannot be written")
        val from = file.toRelativeString(storage)
        try {
            // Before the file itself: one that nobody knows where to put back is as good as lost.
            entry.resolve("from").outputStream().use { it.write(from.toByteArray()); it.fd.sync() }
            val item = holder.resolve(file.name)
            if (!file.renameTo(item)) throw IOException("${file.name}: cannot be deleted")
            return Thrown(item, storage, from, now)
        } catch (e: IOException) {
            // Never what has got inside.
            if (holder.list()?.isEmpty() == true) Disk.erase(entry)
            throw e
        }
    }

    /** The last thrown away come first. */
    fun list(storage: File): List<Thrown> = storage.resolve(FOLDER).listFiles().orEmpty().mapNotNull { entry ->
        val time = entry.name.substringBefore('-').toLongOrNull() ?: return@mapNotNull null
        val item = entry.resolve("item").listFiles()?.singleOrNull() ?: return@mapNotNull null
        val from = try { entry.resolve("from").readText() } catch (_: IOException) { "" }
        // The note may be damaged, or written by somebody else: it must not lead out of the storage.
        val safe = from.takeIf(::safe) ?: item.name
        Thrown(item, storage, safe, time)
    }.sortedByDescending { it.time }

    private fun safe(path: String) = path.split('/').none { it.isEmpty() || it == ".." || it == "." || it.startsWith(".larchik-", true) }

    /** Back where it was, next to whatever has taken its name meanwhile. */
    fun restore(thrown: Thrown): File {
        if (!safe(thrown.from)) throw IOException(thrown.item.name)
        var home = thrown.storage
        for (part in thrown.from.split('/').dropLast(1)) {
            home = home.resolve(part)
            if (Files.notExists(home.toPath(), NOFOLLOW_LINKS)) Files.createDirectory(home.toPath())
            if (!Files.isDirectory(home.toPath(), NOFOLLOW_LINKS)) throw IOException(home.name)
        }
        val target = Disk.free(home, thrown.from.substringAfterLast('/'), thrown.item.isDirectory)
        val trash = thrown.storage.resolve(FOLDER)
        if (Disk.within(home, trash)) throw IOException(target.name)
        Files.move(thrown.item.toPath(), target.toPath())
        if (!Files.exists(target.toPath(), NOFOLLOW_LINKS) || Disk.within(home, trash)) throw IOException(target.name)
        // A damaged entry may hold more than the note and the empty holder.
        thrown.entry.resolve("from").delete()
        thrown.item.parentFile!!.delete()
        thrown.entry.delete()
        return target
    }

    /** For good. */
    fun erase(thrown: Thrown): Boolean = Disk.erase(thrown.entry)

    /** Removes what has waited its month. A date from the future, off a phone with a wrong clock, waits on. */
    fun clean(storage: File, now: Long = System.currentTimeMillis()) = list(storage).filter { now - it.time > DAYS * DAY }.forEach(::erase)
}
