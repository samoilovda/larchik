package icu.samoilov.archiver

import android.app.Application
import android.os.Environment
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.viewModelScope
import icu.samoilov.archiver.engine.ArchiveError
import icu.samoilov.archiver.engine.Step
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** Screens for putting a folder in order: what takes room, files kept twice, names of a whole group. */
class Tools(private val app: Application, private val model: ArchiverModel) {
    sealed class Tool { internal var job: Job? = null }

    class RoomView(val top: File, val folder: File, val back: RoomView?) : Tool() {
        var found by mutableStateOf<Room.Result?>(null)
        var running by mutableStateOf(true)
    }

    class TwinsView(val folder: File) : Tool() {
        /** Null until the search is over: a group may still grow. */
        var groups by mutableStateOf<List<Twins.Group>?>(null)
        var unreadable by mutableStateOf<Set<File>>(emptySet())
        var now by mutableStateOf<String?>(null)
        var thrown by mutableStateOf<List<Trash.Thrown>>(emptyList())
        val marked get() = groups.orEmpty().sumOf { it.marked.size }
        val freed get() = groups.orEmpty().sumOf { it.marked.size * it.size }
    }

    class RenameView(val files: List<File>) : Tool() {
        var rule by mutableStateOf(Renames.Rule())
        var rows by mutableStateOf<List<Renames.Row>?>(null)
        var done by mutableStateOf<Renames.Done?>(null)
        val changes get() = rows.orEmpty().count { !it.unchanged }
        val ready get() = changes > 0 && rows.orEmpty().none { it.problem != null }
    }

    var open by mutableStateOf<Tool?>(null); private set

    private val journal by lazy { app.filesDir.resolve("renames") }
    private val lock = Mutex()

    fun close() {
        open?.job?.cancel()
        if ((open as? RenameView)?.done != null) model.viewModelScope.launch { pending() }
        open = null
        model.changed()
    }

    fun back() {
        val tool = open
        if (tool is RoomView && tool.back != null) { tool.job?.cancel(); open = tool.back; if (tool.back.found == null || tool.back.running) scan(tool.back) } else close()
    }

    fun show(file: File) { if (!file.inPrivateFolder()) { close(); model.reveal(file) } }

    // --- what takes room

    fun room(folder: File) {
        if (folder.inPrivateFolder()) return
        val tool = open as? RoomView
        tool?.job?.cancel()
        scan(RoomView(tool?.top ?: folder, folder, tool))
    }

    private fun scan(tool: RoomView) {
        open = tool
        tool.running = true
        tool.job = model.viewModelScope.launch {
            try { tool.found = Room.scan(tool.folder, BIGGEST) { tool.found = it } }
            catch (e: IOException) { model.error = model.describe(e) }
            catch (e: SecurityException) { model.error = model.describe(e) }
            tool.running = false
        }
    }
    fun stop() { (open as? RoomView)?.let { it.job?.cancel(); it.running = false } }

    // --- files kept twice

    fun twins(folder: File) {
        val tool = TwinsView(folder)
        open = tool
        tool.job = model.viewModelScope.launch {
            var shown = 0L
            try {
                val found = Twins.find(listOf(folder), setOf(Trash.FOLDER)) {
                    if (System.nanoTime() - shown > 100_000_000) { shown = System.nanoTime(); tool.now = it.name }
                }
                tool.unreadable = found.unreadable
                tool.groups = found.groups
            } catch (e: IOException) { model.error = model.describe(e); tool.groups = emptyList() }
        }
    }

    fun mark(tool: TwinsView, group: Twins.Group, file: File) {
        val on = file !in group.marked
        val new = group.mark(file, on)
        if (new === group) { model.message = app.getString(R.string.one_stays); return }
        tool.groups = tool.groups?.map { if (it === group) new else it }
    }

    /** Leaves one in every group. @param newest which of them */
    fun markAll(tool: TwinsView, newest: Boolean) {
        val groups = tool.groups ?: return
        tool.job = model.viewModelScope.launch {
            val marked = withContext(Dispatchers.IO) {
                groups.map { group ->
                    val dates = group.files.associateWith { it.lastModified() }
                    group.keep(if (newest) group.files.maxBy(dates::getValue) else group.files.minBy(dates::getValue))
                }
            }
            if (tool.groups === groups) tool.groups = marked
        }
    }
    fun unmark(tool: TwinsView) { tool.groups = tool.groups?.map { it.copy(marked = emptySet()) } }

    fun throwTwins(tool: TwinsView) {
        val groups = tool.groups ?: return
        val total = tool.marked
        model.work(R.string.deleting) {
            val gone = mutableListOf<Trash.Thrown>()
            val out = hashSetOf<File>()
            val kept = mutableListOf<String>()
            try {
                withContext(Dispatchers.IO) {
                    for (group in groups) for (file in group.marked) {
                        currentCoroutineContext().ensureActive()
                        // Hours may have passed since the search, and the copy that was to stay may be gone.
                        // Another file may take the name right after the comparison: what went is looked at once more.
                        val before = try { file.stamp() } catch (_: IOException) { null }
                        val thrown = if (before != null && Twins.still(group, file)) model.trash(file) else null
                        if (thrown == null) kept += file.name
                        else if (thrown.item.stamp() != before) { gone += thrown; model.restore(thrown); gone -= thrown; kept += file.name }
                        else { gone += thrown; out += file }
                        model.advance(Step((gone.size + kept.size) * 100 / total))
                    }
                }
            } finally {
                tool.thrown = gone
                tool.groups = groups.mapNotNull { group ->
                    val files = group.files - out
                    if (files.size > 1) Twins.Group(files, group.size) else null
                }
            }
            if (kept.isNotEmpty()) model.error = app.getString(R.string.twins_changed, model.extracting.listed(kept))
        }
    }

    fun undoTwins(tool: TwinsView) {
        if (open !== tool) return
        val panel = model.active
        val same = panel.sameList()
        model.actions.bringBack(tool.thrown) {
            tool.thrown = emptyList()
            if (open === tool && model.active === panel && same()) twins(tool.folder)
        }
    }

    // --- names of a group

    fun rename(files: List<File>) {
        if (files.any { it.name == "Android" && it.parentFile == model.folders.storage(it) }) { model.error = app.getString(R.string.system_folder); return }
        val tool = RenameView(files)
        open = tool
        change(tool, tool.rule)
    }

    fun change(tool: RenameView, rule: Renames.Rule) {
        tool.rule = rule
        tool.job?.cancel()
        tool.job = model.viewModelScope.launch {
            if (tool.rows != null) delay(150)
            tool.rows = try { Renames.plan(tool.files, rule) } catch (e: IOException) { model.error = model.describe(e); null }
        }
    }

    fun apply(tool: RenameView) {
        val rule = tool.rule
        model.work(R.string.renaming) {
            val same = sameList()
            if (pending()) throw ArchiveError(app.getString(R.string.names_stuck, ""))
            // The folder may have changed since the table was drawn.
            val rows = Renames.plan(tool.files, rule)
            if (open !== tool || model.active !== this || !same() || tool.rule != rule) return@work
            tool.rows = rows
            if (!tool.ready) throw ArchiveError(app.getString(R.string.names_changed))
            val done = try { Renames.execute(rows, journal) } catch (e: CancellationException) {
                withContext(NonCancellable) { putBack() }
                throw e
            }
            if (!done.complete) {
                val whole = putBack()
                throw ArchiveError(app.getString(if (whole) R.string.names_back else R.string.names_stuck, done.error?.message.orEmpty()))
            }
            rows.forEach { if (!it.unchanged) model.media.changed(it.file, it.file.resolveSibling(it.name)) }
            if (same()) selected = emptySet()
            if (open === tool) tool.done = done
        }
    }

    fun undoNames(tool: RenameView) = model.work(R.string.renaming) {
        val done = tool.done ?: return@work
        tool.done = null
        val whole = putBack()
        tool.rows?.forEach { if (!it.unchanged) model.media.changed(it.file.resolveSibling(it.name), it.file) }
        if (!whole) throw ArchiveError(app.getString(R.string.names_stuck, done.error?.message.orEmpty()))
        if (open === tool) change(tool, tool.rule)
    }

    // Closing the screen and checking a newly mounted card can overlap the next rename.
    private suspend fun pending() = lock.withLock {
        try { withContext(Dispatchers.IO) { Renames.pending(journal) } } catch (_: IOException) { true }
    }

    /** @return whether all the files have their old names again. The journal stays until they do. */
    private suspend fun putBack(): Boolean = withContext(Dispatchers.IO) {
        try {
            val done = Renames.undo(Renames.read(journal), mounted = { Environment.getExternalStorageState(it) == Environment.MEDIA_MOUNTED })
            if (done.complete) journal.delete()
            done.complete
        } catch (_: IOException) { false }
    }

    /** The app was killed halfway: files under names of nobody's choosing are as good as lost. */
    suspend fun recover(work: () -> Job?) {
        // Work of our own would take away an unanswered question about a password, and the archive with it.
        do {
            snapshotFlow { model.askPassword }.first { it == null }
            if (!Renames.needsRecovery(work) { (open as? RenameView)?.done == null && pending() }) return
        } while (model.askPassword != null)
        model.work(R.string.renaming) {
            model.error = app.getString(if (putBack()) R.string.names_interrupted else R.string.names_stuck, "")
        }
    }

    private companion object { const val BIGGEST = 100 }
}
