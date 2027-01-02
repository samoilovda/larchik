package icu.samoilov.archiver

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import icu.samoilov.archiver.ArchiverModel.Extraction
import icu.samoilov.archiver.ArchiverModel.OpenArchive
import icu.samoilov.archiver.ArchiverModel.Result
import icu.samoilov.archiver.engine.Archive
import icu.samoilov.archiver.engine.ArchiveError
import icu.samoilov.archiver.engine.Entry
import icu.samoilov.archiver.engine.Listing
import icu.samoilov.archiver.engine.PasswordNeeded
import icu.samoilov.archiver.engine.Step
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

/** Takes files out of archives, one or many, and puts the archives away after that. */
internal class Extracting(private val app: Application, private val model: ArchiverModel) {
    /** Puts what is on show next to the archive, and stays where it is: there may be more to take. */
    fun extractShown(entry: Entry) {
        val open = model.archive ?: return
        model.work(R.string.extracting, into = open.home) {
            val out = unpack(open, listOf(entry.path), model::advance)
            if (out.note != null) model.error = out.note else model.message = app.getString(R.string.saved, Storage.place(app, out.files.single()))
        }
    }

    /** @property unknown the archive does not tell all the sizes, so it is this much or more */
    class Need(val files: Int, val size: Long, val unknown: Boolean, val free: Long)

    suspend fun need(open: OpenArchive, paths: List<String>): Need {
        val free = withContext(Dispatchers.IO) { open.home.usableSpace }
        return withContext(Dispatchers.Default) { open.content.files(paths).let { files -> Need(files.size, files.sumOf { it.size ?: 0 }, files.any { it.size == null }, free) } }
    }

    /** Where the files will be. One folder at the top is folder enough: it does not go into another one. */
    fun destination(open: OpenArchive, picked: Collection<String> = emptySet(), flat: Boolean = false): File {
        lone(open.content, picked)?.let { return Storage.free(open.home, Storage.safe(it.path.substringAfterLast('/'))) }
        if (!flat) loneFolder(open.content, picked)?.let { return Storage.free(open.home, Storage.safe(it.substringAfterLast('/')), folder = true) }
        val single = if (flat) null else Listing.rootFolder(open.content.entries)
        val title = open.source.name.replace(Regex("""(\.tar)?\.([^.]{1,5}|larchik)$"""), "").ifEmpty { "archive" }
        return Storage.free(open.home, single ?: title, folder = true)
    }

    /** The only folder picked goes by itself, without the ones it is in. */
    private fun loneFolder(content: Archive, picked: Collection<String>): String? =
        picked.singleOrNull()?.takeIf { path -> content.entries.none { it.path == path && !it.isFolder } }

    /** One file needs no folder around it: договор.pdf.zip, dump.sql.gz, or the only one picked. */
    private fun lone(content: Archive, picked: Collection<String>): Entry? =
        if (picked.isEmpty()) content.entries.singleOrNull()?.takeIf { !it.isFolder && '/' !in it.path }
        else picked.singleOrNull()?.let { path -> content.entries.filter { it.path == path }.singleOrNull()?.takeIf { !it.isFolder } }
    internal val extractHere get() = model.pending != null

    /** @param paths null for what is picked or on screen, empty for everything */
    fun extract(password: String? = model.archive?.content?.password, paths: List<String>? = null) {
        val open = model.archive ?: return
        val take = if (paths == null) open.extraction(model.selected, null, model.flat) ?: return else Extraction(paths, false, false)
        extract(take, password)
    }

    internal fun extract(take: Extraction, password: String? = model.archive?.content?.password) = model.active.extractHere(take, password)

    internal fun unpackInto(transfer: Transfer, into: File) {
        val open = transfer.archive ?: return
        if (transfer.from.archive !== open || transfer.paths.isEmpty()) return
        transfer.from.extractHere(Extraction(transfer.paths, false, false), open.content.password, into)
    }

    private fun Panel.extractHere(take: Extraction, password: String?, into: File? = null) {
        val open = archive ?: return
        model.work(R.string.extracting, { extractHere(take, it, into) }, panel = this, into = into ?: open.home) {
            if (password == null && withContext(Dispatchers.Default) { open.content.files(take.paths).any { it.encrypted } }) throw PasswordNeeded(false)
            val done = open.copy(content = open.content.copy(password = password))
            val out = unpack(if (into == null) done else done.copy(home = into), take.paths, model::advance, take.flat, direct = into != null)
            archive = done.copy(guessed = false)
            if (into != null) {
                selected -= take.paths.toSet()
                if (out.note != null) model.error = out.note else model.message = app.resources.getQuantityString(R.plurals.extracted, out.files.size, out.files.size)
                return@work
            }
            selected = emptySet()
            this.flat = false
            model.result = Result(out.place, out.files, created = false, note = out.note, archives = listOfNotNull(open.source.takeIf { out.whole }))
        }
    }

    /** All the archives picked in a list, each into a folder of its own. */
    fun extractSelected() = extractAll(model.selected.map(::File).sortedWith(compareBy(Storage.natural) { it.path }), null)

    /** Only those nothing came out of. What is out already is not touched. */
    fun extractFailed() { model.result?.let { extractAll(it.failed.map { (file, _) -> file }, it) } }

    /** @param before what came out the last time, when these are the ones that did not */
    private fun extractAll(sources: List<File>, before: Result?) {
        model.work(R.string.extracting) {
            val out = mutableListOf<Pair<File, Unpacked>>()
            val failed = mutableListOf<Pair<File, String>>()
            val notes = mutableListOf<String>()
            val passwords = mutableListOf<String>()
            for ((i, source) in sources.withIndex()) {
                model.stage = if (sources.size > 1) i + 1 to sources.size else null
                try {
                    withContext(Dispatchers.IO) { Storage.gaps(source) }.let { if (it.isNotEmpty()) throw ArchiveError(app.getString(R.string.no_pieces, listed(it))) }
                    val done = unlock(source, passwords) {
                        // The sizes of the archives still to come are not known, so there is no whole to show a part of.
                        if (sources.size == 1) model.advance(it) else model.advance(Step((i * 100 + it.percent) / sources.size))
                    }
                    out += source to done
                    done.note?.let { notes += "${source.name}: $it" }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failed += source to model.describe(e)
                } catch (e: OutOfMemoryError) {
                    failed += source to model.describe(e)
                }
            }
            if (out.isEmpty() && before == null) throw ArchiveError(failed.joinToString("\n\n") { (file, why) -> "${file.name}: $why" })
            dropSelection()
            val total = before?.done?.second ?: sources.size
            val homes = out.map { it.first.parentFile ?: model.root } + listOfNotNull(before?.place)
            model.result = Result(
                if (total == 1) out[0].second.place else homes.distinct().singleOrNull() ?: model.root, before?.files.orEmpty() + out.flatMap { it.second.files }, created = false,
                note = (listOfNotNull(before?.note) + notes).joinToString("\n\n").ifEmpty { null },
                archives = before?.archives.orEmpty() + out.filter { it.second.whole }.map { it.first },
                done = if (total > 1) total - failed.size to total else null, failed = failed, thrown = before?.thrown.orEmpty(),
            )
        }
    }

    fun listed(names: List<String>) = names.take(5).joinToString(", ") + if (names.size > 5) " " + app.getString(R.string.more, names.size - 5) else ""

    /** Tries the passwords that fitted the archives before, then asks. */
    private suspend fun unlock(source: File, passwords: MutableList<String>, progress: (Step) -> Unit): Unpacked {
        suspend fun attempt(password: String?): Unpacked {
            return model.archiver.inspect(source, password) { content ->
                if (password == null && content.entries.any { it.encrypted }) throw PasswordNeeded(false)
                unpack(OpenArchive(source, source.parentFile ?: model.root, content), emptyList(), progress)
            }
        }
        for (password in listOf(null) + passwords) try { return attempt(password) } catch (_: PasswordNeeded) {}
        var wrong = false
        while (true) {
            val password = model.passwordFor(source, wrong) ?: throw ArchiveError(app.getString(R.string.password_skipped))
            try { return attempt(password).also { passwords += password } } catch (_: PasswordNeeded) { wrong = true }
        }
    }

    /** @property whole nothing is missing, so the archive is not needed any more */
    private class Unpacked(val place: File, val files: List<File>, val note: String?, val whole: Boolean)

    private suspend fun unpack(open: OpenArchive, picked: List<String>, progress: (Step) -> Unit, flat: Boolean = false, direct: Boolean = false): Unpacked {
        val content = open.content
        val wanted = withContext(Dispatchers.Default) { content.files(picked) }
        val need = wanted.sumOf { it.size ?: 0 }
        model.scratch.checkPlace(open.home)
        val free = withContext(Dispatchers.IO) { open.home.usableSpace }
        if (need > free) throw ArchiveError(app.getString(R.string.no_space, Storage.size(app, need), Storage.size(app, free)))
        val single = withContext(Dispatchers.Default) { Listing.rootFolder(content.entries) != null }
        val target = withContext(Dispatchers.IO) { destination(open, picked, flat) }
        val parts = model.scratch.temporary(open.home)
        var done = false
        try {
            withContext(Dispatchers.IO) { check(parts.mkdir()) { app.getString(R.string.no_place) } }
            // One bad file is no reason to throw away the good ones.
            val problem = try {
                model.archiver.extract(content, parts, picked, flat, progress)
                null
            } catch (e: ArchiveError) {
                model.scratch.checkPlace(open.home)
                if (withContext(Dispatchers.IO) { parts.walk().none { it.isFile } }) throw e
                e
            }
            model.scratch.checkPlace(open.home)
            val (place, files) = withContext(Dispatchers.IO) {
                val out = mutableListOf<File>()
                walk(parts, { throw ArchiveError(model.words(R.string.no_place)) }) { file, info ->
                    if (file != parts && Disk.reserved(file.name)) throw Disk.Reserved()
                    if (!direct && info.isRegularFile) out += file
                    true
                }
                if (direct) {
                    val roots = extractedRoots(parts, picked)
                    if (roots.isEmpty()) throw ArchiveError(app.getString(R.string.no_output))
                    val files = mutableListOf<File>()
                    for (item in roots) {
                        ensureActive()
                        val to = Disk.free(open.home, item.name, item.isDirectory)
                        java.nio.file.Files.move(item.toPath(), to.toPath())
                        model.media.added(to)
                        files += to.walk().filter { it.isFile }
                    }
                    return@withContext open.home to files
                }
                if (out.isEmpty()) throw ArchiveError(app.getString(R.string.no_output))
                // Names on the phone may differ from those in the archive.
                val alone = if (lone(content, picked) != null) out.singleOrNull() else null
                if (alone != null) {
                    val to = Storage.free(open.home, alone.name)
                    check(alone.renameTo(to)) { app.getString(R.string.no_place) }
                    model.media.added(to)
                    return@withContext open.home to listOf(to)
                }
                val inner = when {
                    flat -> if (parts.listFiles().orEmpty().none { it.isDirectory }) null else Storage.free(parts, "files", folder = true).also { check(it.mkdir()) { app.getString(R.string.no_place) }; Storage.flatten(parts, it) }
                    // Down to the folder itself.
                    loneFolder(content, picked) != null -> picked.single().split('/').fold(parts as File?) { at, _ -> at?.listFiles()?.singleOrNull()?.takeIf { it.isDirectory } }
                    single -> parts.listFiles()?.singleOrNull()?.takeIf { it.isDirectory }
                    else -> null
                }
                val to = if (inner != null && !flat) Storage.free(open.home, inner.name, folder = true) else target
                model.scratch.checkDestination(to)
                check((inner ?: parts).renameTo(to)) { app.getString(R.string.no_place) }
                model.media.added(to)
                to to to.walk().filter { it.isFile }.sortedWith(compareBy<File> { it.toRelativeString(to).count { c -> c == '/' } }.thenBy(Storage.natural) { it.path }).toList()
            }
            done = true
            val missing = wanted.size - files.size
            val note = when {
                problem == null -> when {
                    content.damaged -> app.getString(R.string.damaged)
                    missing > 0 -> app.getString(R.string.missing, missing)
                    withContext(Dispatchers.IO) { Storage.mayMissPieces(open.source) } -> app.getString(R.string.pieces)
                    else -> null
                }
                problem.onlyLinks -> app.getString(R.string.no_links)
                else -> app.getString(R.string.extracted_partly, model.describe(problem))
            }
            return Unpacked(place, files, note, whole = problem == null && missing <= 0 && !content.damaged && content.safe == null && model.folders.ours(open.source) && withContext(Dispatchers.IO) { content.covers(picked) && !Storage.isSplit(open.source) })
        } finally {
            model.scratch.discard(parts, done)
        }
    }

    /** The files are out, and the archives may go. For a month they can be brought back. */
    fun throwArchives() {
        val done = model.result ?: return
        model.work(R.string.deleting) {
            val gone = mutableListOf<Trash.Thrown>()
            try {
                withContext(Dispatchers.IO) { done.archives.forEach { gone += model.trash(it) } }
            } catch (e: java.io.IOException) {
                throw ArchiveError(app.getString(R.string.not_thrown, e.message))
            } finally {
                model.result = done.copy(archives = done.archives.drop(gone.size), thrown = done.thrown + gone)
                // There is nothing to go back to.
                if (gone.isNotEmpty()) { archive = null; forget() }
            }
        }
    }

    fun returnArchives() {
        val done = model.result ?: return
        model.work(R.string.restoring) {
            val back = mutableListOf<File>()
            try {
                withContext(Dispatchers.IO) { done.thrown.forEach { back += model.restore(it) } }
                model.message = app.getString(R.string.restored, back.size)
            } finally {
                model.result = done.copy(archives = done.archives + back, thrown = done.thrown.drop(back.size))
            }
        }
    }
}
