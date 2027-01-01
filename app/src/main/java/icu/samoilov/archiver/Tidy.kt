package icu.samoilov.archiver

import icu.samoilov.archiver.engine.Archive
import icu.samoilov.archiver.engine.Entry
import icu.samoilov.archiver.engine.Listing
import icu.samoilov.archiver.install.appFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.zip.CRC32

/** Finds what a folder of downloads holds for nothing. It only proposes: what goes is chosen by the person, and goes to the trash. */
internal object Tidy {
    enum class Why { Unpacked, App, Parts, Unfinished }

    /** @property files what goes together, all the parts of an archive. @property proof the files for whose sake the archive is not needed, as they were when compared */
    class Find(val why: Why, val files: List<File>, val size: Long, val about: String = "", val proof: Map<File, Any> = emptyMap(),
        /** @property stamps of [files], taken before anything was compared */
        val stamps: Map<File, Any> = files.associateWith { it.stamp() }) {
        val key get() = files.first()
    }

    /** What has not changed in a week nobody is downloading any more. */
    private const val WEEK = 7 * 24 * 3600_000L
    private val unfinished = setOf("crdownload", "part", "partial", "download", "!ut", "aria2")

    /**
     * Where [entries] lie unpacked beside the archive, or null. Every file must be there with its size.
     * The app itself may have left out the only folder at the top, and so do others.
     */
    fun place(entries: List<Entry>, beside: File, name: String): Map<Entry, File>? {
        val files = entries.filter { !it.isFolder }
        // Without a sum a file of the same size could be another one.
        if (files.isEmpty() || files.any { it.size == null || it.size > 0 && it.crc == null }) return null
        if (files.any { it.path.split('/').any { part -> part.isEmpty() || part == "." || part == ".." } }) return null
        val top = Listing.rootFolder(entries)
        val homes = listOfNotNull(beside.resolve(name) to "", beside to "", top?.let { beside.resolve(name) to "$it/" }, top?.let { beside to "$it/" }.takeIf { top == name })
        for ((home, cut) in homes) {
            val found = files.associateWith { home.resolve(it.path.removePrefix(cut)) }
            if (found.values.toSet().size == files.size && found.all { (entry, file) -> Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() == entry.size }) return found
        }
        return null
    }

    suspend fun crc(file: File): Long {
        val sum = CRC32()
        val buffer = ByteArray(256 * 1024)
        Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { input ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                sum.update(buffer, 0, count)
            }
        }
        return sum.value
    }

    /** Reads every unpacked file. @return the files as they were, null when one of them is not what the archive holds */
    suspend fun proof(place: Map<Entry, File>): Map<File, Any>? {
        val stamps = HashMap<File, Any>()
        for ((entry, file) in place) {
            val before = file.stamp()
            if (entry.size != 0L && crc(file) != entry.crc?.toLongOrNull(16)) return null
            if (file.stamp() != before) return null
            stamps[file] = before
        }
        return stamps
    }

    /**
     * @param open reads the list of an archive, @param app tells of an installed app that makes this package needless
     */
    suspend fun find(folder: File, now: Long, progress: (File) -> Unit, show: suspend (Find) -> Unit, open: suspend (File, suspend (Archive) -> Unit) -> Unit, app: (File) -> String?) = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        val files = mutableListOf<Pair<File, Long>>()
        walk(folder, {}) { file, info ->
            if (info.isDirectory) file == folder || !file.name.startsWith('.')
            else { if (!file.name.startsWith('.')) files += file to info.lastModifiedTime().toMillis(); true }
        }
        for ((file, modified) in files) {
            context.ensureActive()
            progress(file)
            try {
                when {
                    file.extension.lowercase() in unfinished -> if (now - modified > WEEK) show(Find(Why.Unfinished, listOf(file), file.length()))
                    file.appFile() -> app(file)?.let { show(Find(Why.App, listOf(file), file.length(), it)) }
                    Storage.isArchive(file.name) && !Storage.later(file.name) -> {
                        var parts = Storage.pieces(file)
                        val stamps = parts.associateWith { it.stamp() }
                        val size = parts.sumOf { it.length() }
                        val gaps = Storage.gaps(file)
                        if (gaps.isNotEmpty()) { show(Find(Why.Parts, parts, size, gaps.joinToString())); continue }
                        open(file) { archive ->
                            if (archive.damaged) return@open
                            // It opened by itself: whatever else has such a number is another file, not a part of this one.
                            if (archive.core == Archive.Core.Rust) parts = listOf(file)
                            // The other parts are of this archive only when it holds more than fits without the last of them.
                            else if (parts.size > 1 && archive.entries.sumOf { it.packed ?: 0 } <= parts.dropLast(1).sumOf { it.length() }) return@open
                            val name = bare(file.name)
                            val place = place(archive.entries, file.parentFile!!, name) ?: return@open
                            // An archive must not be the proof of itself.
                            if (place.values.any { it in parts }) return@open
                            val proof = proof(place) ?: return@open
                            show(Find(Why.Unpacked, parts, parts.sumOf { it.length() }, place.values.first().parentFile!!.let { if (it.startsWith(file.parentFile!!.resolve(name))) name else "" }, proof, stamps.filterKeys { it in parts }))
                        }
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: IOException) { /* What cannot be read is not proposed. */ }
            catch (_: SecurityException) {}
        }
    }

    /** The name of the folder an archive is unpacked into. */
    fun bare(name: String): String {
        var left = name
        while (true) {
            val kind = left.substringAfterLast('.', "").lowercase()
            if (!left.contains('.') || !(Storage.isArchive("x.$kind") || Regex("""part\d+|\d{3}""").matches(kind))) return left
            left = left.substringBeforeLast('.')
        }
    }

    /** Right before it goes: neither the archive nor anything unpacked from it has changed or gone since. */
    fun still(find: Find): Boolean = try {
        (find.why != Why.Parts || Storage.gaps(find.key).isNotEmpty()) && find.stamps.all { (file, stamp) -> file.stamp() == stamp } && find.proof.all { (file, stamp) -> file.stamp() == stamp }
    } catch (_: IOException) { false }
}
