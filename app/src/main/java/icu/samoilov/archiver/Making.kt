package icu.samoilov.archiver

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import icu.samoilov.archiver.ArchiverModel.NewArchive
import icu.samoilov.archiver.ArchiverModel.OpenArchive
import icu.samoilov.archiver.ArchiverModel.Renewal
import icu.samoilov.archiver.ArchiverModel.Result
import icu.samoilov.archiver.engine.ArchiveError
import icu.samoilov.archiver.engine.Step
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

/** New archives: from files, with other files than before, or with names any phone reads. */
internal class Making(private val app: Application, private val model: ArchiverModel) {
    internal fun compressShared(sources: List<File>) {
        model.result = null
        model.creating = NewArchive(sources, Storage.downloads, sources.singleOrNull()?.nameWithoutExtension ?: app.getString(R.string.files))
    }

    internal fun revise() {
        val open = model.archive ?: return
        model.work(R.string.opening) {
            val next = withContext(Dispatchers.IO) {
                if (Storage.isSplit(open.source)) throw Revision.Refused(Revision.Reason.Split)
                Revision(open.content).also {
                    it.reason?.let { reason -> throw Revision.Refused(reason) }
                    it.counts
                }
            }
            if (model.archive === open) { revision = next; dropSelection() }
        }
    }

    internal fun leaveRevision() {
        if (model.active.revision?.counts?.keys?.any { it != Revision.State.Same } == true) model.dropping = true else dropRevision()
    }

    internal fun dropRevision() {
        model.dropping = false
        model.active.revision = null
        model.dropPicked()
        model.goTo("")
    }

    internal fun chooseAdd() {
        if (model.active.revision == null) return
        model.adding = Panel().apply { choosing = true; folder = model.root }.also(model.folders::refresh)
    }

    internal fun cancelAdding() {
        model.adding?.apply { endSearch(); refreshing?.cancel(); weighing?.cancel() }
        model.adding = null
    }

    internal fun addSelected() {
        val chooser = model.adding ?: return
        val target = model.panels.active
        val open = target.archive ?: return
        val before = target.revision ?: return
        val paths = chooser.selected
        if (paths.isEmpty()) return
        model.work(R.string.opening, panel = target) {
            target.applyEdit(before, open, paths.map(::File))
            if (model.adding === chooser && model.archive === open && revision !== before) cancelAdding()
        }
    }

    internal fun addShared(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val open = model.archive ?: return
        val before = model.active.revision ?: return
        model.work(R.string.opening) {
            val files = model.copyIn(this, uris, compress = true).second
            if (model.archive !== open || revision !== before) return@work
            model.incoming?.let(copies::add)
            applyEdit(before, open, files)
        }
    }

    internal fun addAcross(transfer: Transfer, target: Panel, password: String? = transfer.archive?.content?.password) {
        if (!target.accepts(transfer) || transfer.from.archive !== transfer.archive) return
        val open = target.archive ?: return
        val before = target.revision ?: return
        val source = transfer.from
        val at = source.folder
        val picked = source.selected
        model.work(R.string.opening, { addAcross(transfer, target, it) }, source) {
            val other = transfer.archive
            val files = if (other == null) transfer.files else {
                val cache = model.opened.resolve(System.nanoTime().toString())
                target.copies += cache
                model.archiver.extract(other.content.copy(password = password), cache, transfer.paths, progress = model::advance)
                withContext(Dispatchers.IO) { extractedRoots(cache, transfer.paths) }
            }
            if (target.archive !== open || target.revision !== before || model.archive !== other || model.folder != at) return@work
            if (files.isEmpty()) throw ArchiveError(model.words(R.string.no_output))
            target.applyEdit(before, open, files)
            if (target.archive === open && model.archive === other && model.folder == at && model.selected == picked) dropSelection()
        }
    }

    internal fun pasteIntoCopy() {
        val open = model.archive ?: return
        val change = model.active.revision ?: return
        val pending = model.actions.carried?.takeIf { it.copy } ?: return
        model.work(R.string.opening) {
            applyEdit(change, open, pending.files)
            if (model.archive === open && revision !== change && model.actions.carried === pending) model.actions.dropCarried()
        }
    }

    internal fun edit(restore: Boolean) {
        val open = model.archive ?: return
        val before = model.active.revision ?: return
        model.work(R.string.opening) { applyEdit(before, open, emptyList(), restore) }
    }

    private suspend fun Panel.applyEdit(before: Revision, open: OpenArchive, files: List<File>, restore: Boolean = false) {
        val picked = selected
        val next = withContext(Dispatchers.Default) {
            val change = if (files.isEmpty()) before.edit(picked, restore) else before.add(open.path, files)
            change.counts
            change
        }
        if (archive === open && revision === before) {
            revision = next
            if (picked == selected) dropSelection()
        }
    }

    internal fun nameCopy() {
        val open = model.archive ?: return
        model.creating = NewArchive(emptyList(), open.home, model.words(R.string.changed_name, open.source.nameWithoutExtension), revising = true)
    }

    private fun saveCopy(new: NewArchive) {
        val open = model.archive ?: return
        val change = model.active.revision ?: return
        val target = new.home.resolve(new.title)
        model.work(R.string.saving, into = new.home) {
            model.scratch.checkPlace(new.home)
            withContext(Dispatchers.IO) {
                if (target.exists()) throw ArchiveError(model.words(R.string.exists))
                val need = change.rows.sumOf {
                    ensureActive()
                    when (it.state) {
                        Revision.State.Same -> it.entry.packed ?: it.entry.size ?: 0L
                        Revision.State.Removed -> 0L
                        else -> it.entry.size ?: 0L
                    }
                }
                val free = new.home.usableSpace
                if (need > free) throw ArchiveError(model.words(R.string.no_space, Storage.size(app, need), Storage.size(app, free)))
                val part = model.scratch.temporary(new.home)
                try {
                    if (!part.mkdir()) throw ArchiveError(model.words(R.string.no_place))
                    val copy = part.resolve("copy.zip")
                    model.archiver.revise(change, copy, model::advance)
                    ensureActive()
                    if (model.archive !== open || revision !== change || model.creating !== new) return@withContext
                    java.nio.file.Files.move(copy.toPath(), target.toPath())
                    model.media.added(target)
                } finally { model.scratch.discard(part, false) }
            }
            if (model.archive !== open || revision !== change || model.creating !== new) return@work
            model.creating = null
            revision = null
            model.archive = open.copy(path = "", finding = null)
            dropSelection()
            model.result = Result(target, listOf(target), true, null, emptyList())
        }
    }

    /** Old archives do not say what their names are written in, and other phones and computers show nonsense. */
    fun askRenew() {
        val open = model.archive ?: return
        val files = open.content.files(emptyList())
        val telling = files.map { it.path }.filter { path -> path.any { it.code > 127 } }.ifEmpty { files.map { it.path } }
        model.renewal = Renewal(renewed(open), telling.take(5), files.size - minOf(5, telling.size), files.any { it.encrypted })
    }

    fun renew(password: String? = model.archive?.content?.password) = model.active.renewHere(password)

    private fun Panel.renewHere(password: String?) {
        model.renewal = null
        val open = archive ?: return
        val files = open.content.files(emptyList())
        val locked = files.any { it.encrypted }
        if (locked && password == null) { model.askPassword = question(false) { renewHere(it) }; return }
        model.work(R.string.renewing, { renewHere(it) }, panel = this) {
            val content = open.content.copy(password = password)
            if (content.damaged || files.isEmpty()) throw ArchiveError(app.getString(R.string.not_renewed, app.getString(R.string.list_damaged)))
            if (withContext(Dispatchers.IO) { Storage.mayMissPieces(open.source) }) throw ArchiveError(app.getString(R.string.not_renewed, app.getString(R.string.pieces)))
            model.scratch.checkPlace(open.home)
            // The files and the archive are there side by side, and the archive may come out no smaller than they are.
            val need = files.sumOf { it.size ?: 0 } * 2
            val free = withContext(Dispatchers.IO) { open.home.usableSpace }
            if (need > free) throw ArchiveError(app.getString(R.string.no_space, Storage.size(app, need), Storage.size(app, free)))
            val part = model.scratch.temporary(open.home)
            try {
                val inside = part.resolve("files")
                withContext(Dispatchers.IO) { inside.mkdirs() }
                try {
                    model.archiver.extract(content, inside, emptyList()) { model.advance(Step(it.percent / 2)) }
                } catch (e: ArchiveError) {
                    model.scratch.checkPlace(open.home)
                    // Half an archive under a good name would pass for the whole one.
                    throw ArchiveError(app.getString(R.string.not_renewed, if (e.onlyLinks) app.getString(R.string.no_links) else model.describe(e)))
                }
                val made = part.resolve("new.zip")
                val target = withContext(Dispatchers.IO) {
                    val missing = files.size - inside.walk().count { it.isFile }
                    if (missing != 0) throw ArchiveError(app.getString(R.string.not_renewed, app.getString(R.string.missing, missing)))
                    model.archiver.create(made, inside.listFiles().orEmpty().sortedWith(compareBy(Storage.natural) { it.name }), 5, password.takeIf { locked }) { model.advance(Step(50 + it.percent / 2)) }
                    renewed(open).also { model.scratch.checkDestination(it); check(made.renameTo(it)) { app.getString(R.string.no_place) } }
                }
                archive = open.copy(content = content)
                model.media.added(target)
                model.result = Result(target, listOf(target), created = true, note = app.getString(R.string.renewed), archives = emptyList()).also { it.password = password.takeIf { locked } }
            } finally {
                // The files taken out are left in any case.
                model.scratch.discard(part, false)
            }
        }
    }

    private fun renewed(open: OpenArchive) = Storage.free(open.home, open.source.name.replace(Regex("""(\.tar)?\.[^.]{1,5}$"""), "").ifEmpty { "archive" } + " (UTF-8).zip")

    /** @param share the new archive goes to another app at once */
    fun compressSelected(share: Boolean = false) {
        val at = model.folder ?: return
        val sources = model.selected.map(::File).sortedWith(compareBy(Storage.natural) { it.path })
        if (sources.isEmpty()) { model.selected = emptySet(); model.folders.refresh(); return }
        // The storage itself has a number for a name, and files from all over share no folder.
        val home = at.name.takeIf { model.folders.up(at) != null && model.folders.cards.none { it.folder == at } && sources.all { it.parentFile == at } } ?: app.getString(R.string.files)
        val name = sources.singleOrNull()?.let { if ((model.actions.search?.info ?: model.page.info)[it]?.folder == true) it.name else it.nameWithoutExtension } ?: home
        model.creating = NewArchive(sources, at, name.trimStart('.'), share = share)
    }

    fun change(new: NewArchive) { model.creating = new }
    fun dropNew() { model.creating = null; model.tidy() }

    fun create() {
        val new = model.creating?.takeIf { it.ready } ?: return
        if (new.revising) { saveCopy(new); return }
        val title = new.title
        val origin = model.folder
        val before = model.archive
        model.work(R.string.compressing) {
            // Pieces of another archive would mix with the new ones.
            val taken = withContext(Dispatchers.IO) {
                new.home.list().orEmpty().any { ensureActive(); it == title || it.startsWith("$title.") && it.drop(title.length + 1).all(Char::isDigit) }
            }
            if (model.creating !== new || model.folder != origin || model.archive !== before) return@work
            if (taken) throw ArchiveError(app.getString(R.string.exists))
            model.creating = null
            val part = model.scratch.temporary(new.home)
            var done = false
            try {
                withContext(Dispatchers.IO) { part.mkdirs() }
                try {
                    model.archiver.create(part.resolve(title), new.sources, new.level, new.password.ifEmpty { null }, new.piece, model::advance)
                } finally {
                    model.scratch.checkPlace(new.home)
                }
                val files = withContext(Dispatchers.IO) {
                    val made = part.listFiles().orEmpty().sortedBy { it.name }
                    // It turned out small enough for one.
                    val single = made.singleOrNull()
                    val targets = made.map { new.home.resolve(if (single != null) title else it.name) }
                    // All or none: half of an archive is of no use.
                    check(targets.none { it.exists() }) { app.getString(R.string.exists) }
                    check(made.isNotEmpty()) { "$title: " + app.getString(R.string.no_place) }
                    for ((i, file) in made.withIndex()) if (!file.renameTo(targets[i])) {
                        targets.take(i).forEach { it.delete() }
                        throw ArchiveError("${file.name}: " + app.getString(R.string.no_place))
                    }
                    targets.forEach(model.media::added)
                    targets
                }
                done = true
                if (model.folder != origin || model.archive !== before) return@work
                dropSelection()
                model.result = Result(files.first(), files, created = true, note = if (files.size > 1) app.getString(R.string.in_pieces, files.size) else null, archives = emptyList()).also { it.password = new.password.ifEmpty { null } }
                // Turned down there, it stays where the result says.
                if (new.share) model.showing.send(files)
            } finally {
                model.scratch.discard(part, done)
            }
        }
    }
}
