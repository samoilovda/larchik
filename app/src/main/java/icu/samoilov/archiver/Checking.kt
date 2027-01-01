package icu.samoilov.archiver

import android.app.Application
import icu.samoilov.archiver.ArchiverModel.Shown
import icu.samoilov.archiver.ArchiverModel.Tested
import icu.samoilov.archiver.engine.Archive
import icu.samoilov.archiver.engine.ArchiveError
import icu.samoilov.archiver.engine.Step
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

/** Checksums and the test of an archive. */
internal class Checking(private val app: Application, private val model: ArchiverModel) {
    internal fun makeSums() {
        val at = model.folder ?: return
        val picked = model.selected
        val files = picked.map(::File)
        val home = files.firstOrNull()?.parentFile?.takeIf { parent -> files.all { it.parentFile == parent } } ?: at
        val name = files.singleOrNull()?.name ?: model.folders.title(home)
        model.work(R.string.saving, into = home) {
            val target = withContext(Dispatchers.IO) {
                val total = files.sumOf { ensureActive(); it.length() }
                val part = model.scratch.temporary(home)
                var done = false
                try {
                    Sums.write(part, files, home) {
                        if (total > 0) model.advance(Step((it * 100 / total).toInt(), it, total))
                    }
                    ensureActive()
                    val out = Storage.free(home, "$name.sha256").also(model.scratch::checkDestination)
                    java.nio.file.Files.move(part.toPath(), out.toPath())
                    done = true
                    model.media.added(out)
                    out
                } finally { model.scratch.discard(part, done) }
            }
            if (model.folder == at && model.archive == null && model.selected == picked) {
                dropSelection()
                model.message = model.words(R.string.saved, Storage.place(app, target))
            }
        }
    }

    internal fun offerCheck(item: Shown) { model.checked = null; model.sums = item }

    internal fun checkFiles(item: Shown, password: String? = model.archive?.content?.password) {
        if (model.sums !== item) return
        val at = model.folder
        val open = model.archive
        model.work(R.string.testing, if (item.entry == null) null else ({ checkFiles(item, it) })) {
            val lines = withContext(Dispatchers.IO) {
                val disk = item.file
                if (disk != null) Sums.check(disk).problemsFirst()
                else {
                    val content = checkNotNull(open).content.copy(password = password)
                    val part = model.scratch.temporary()
                    try {
                        if (!part.mkdir()) throw ArchiveError(model.words(R.string.no_place))
                        val path = item.key
                        model.archiver.extract(content, part, listOf(path), progress = model::advance)
                        val file = child(part, path)
                        if (!java.nio.file.Files.isRegularFile(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) throw ArchiveError(model.words(R.string.no_file))
                        // In the empty folder, missing files are exactly the safe names to look for.
                        val first = Sums.check(file)
                        val wanted = checksumEntries(content.entries, path, first)
                        if (wanted.isEmpty()) first.problemsFirst() else {
                            val need = wanted.sumOf { ensureActive(); it.size ?: 0L }
                            val free = part.usableSpace
                            if (need > free) throw ArchiveError(model.words(R.string.no_space, Storage.size(app, need), Storage.size(app, free)))
                            model.archiver.extract(content, part, wanted.map { ensureActive(); it.path }, progress = model::advance)
                            Sums.check(file).problemsFirst()
                        }
                    } finally { model.scratch.discard(part, false) }
                }
            }
            if (at == model.folder && model.archive === open && model.sums === item) model.checked = lines
        }
    }

    internal fun asText(item: Shown) {
        if (model.checked == null) model.sums = null
        if (item.entry != null) model.showing.textEntry(item.entry)
        else item.file?.let { model.showing.look(it, listOf(it)) }
    }

    /** Reads all of the archive and writes nothing. */
    fun test(password: String? = model.archive?.content?.password) = model.active.testHere(password)

    private fun Panel.testHere(password: String?) {
        val open = archive ?: return
        if (password == null && open.content.entries.any { it.encrypted }) { model.askPassword = question(false) { testHere(it) }; return }
        model.work(R.string.testing, { testHere(it) }, panel = this) {
            val content = open.content.copy(password = password)
            checkArchive(open.source, content)
            archive = open.copy(content = content)
        }
    }

    internal fun checkCreated() {
        val done = model.result ?: return
        val file = ArchiverModel.checkSource(done) ?: return
        model.work(R.string.testing, into = file.parentFile) { checkArchive(file, model.archiver.open(file, done.password)) }
    }

    private suspend fun checkArchive(source: File, content: Archive) {
        val problems = (if (content.damaged) listOf(app.getString(R.string.list_damaged)) else emptyList()) + model.archiver.test(content, model::advance) +
            if (withContext(Dispatchers.IO) { Storage.mayMissPieces(source) }) listOf(app.getString(R.string.pieces)) else emptyList()
        model.tested = Tested(source.name, problems, problems.isEmpty() && !withContext(Dispatchers.IO) { model.archiver.hasSums(content) })
    }
}
