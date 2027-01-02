package icu.samoilov.archiver

import android.app.Application
import android.os.Build
import android.os.Environment
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.viewModelScope
import icu.samoilov.archiver.engine.ArchiveError
import icu.samoilov.archiver.engine.Step
import icu.samoilov.archiver.install.Device
import icu.samoilov.archiver.read.Spot
import icu.samoilov.archiver.install.Invalid
import icu.samoilov.archiver.install.inspect
import icu.samoilov.archiver.install.installed
import icu.samoilov.archiver.engine.LogSummary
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
    sealed class Tool { internal var job: Job? = null; internal open val under get() = false }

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

    internal class LookView(val file: File) : Tool() {
        val size = file.length()
        var report by mutableStateOf<Look.Report?>(null)
        var sums by mutableStateOf<List<Pair<String, String>>?>(null)
        /** How much of the file has been read for [sums], null before it has begun. */
        var counted by mutableStateOf<Float?>(null)
    }

    internal class TidyView(val folder: File) : Tool() {
        var finds by mutableStateOf<List<Tidy.Find>>(emptyList())
        var marked by mutableStateOf<Set<Tidy.Find>>(emptySet())
        var running by mutableStateOf(true)
        var now by mutableStateOf<String?>(null)
        var thrown by mutableStateOf<List<Trash.Thrown>>(emptyList())
        val freed get() = marked.sumOf { it.size }
    }

    /** @property home where the copies go when they are not sent */
    internal class ParcelView(val files: List<File>, val home: File, val size: Long, parcel: Parcel, name: String) : Tool() {
        var parcel by mutableStateOf(parcel)
        var name by mutableStateOf(name)
        var password by mutableStateOf("")
        val photos = files.count(::canLighten)
        val allPhotos = photos == files.size
        val ready get() = (parcel.shape != Parcel.Shape.Pdf || allPhotos) && (parcel.shape == Parcel.Shape.Separate && !parcel.sums || Storage.goodName(name.trim())) && (!parcel.asks || password.isNotEmpty())
    }

    /** @property folder null when it is for the files picked */
    internal class Toolbox(val folder: File?) : Tool()
    internal fun toolbox(folder: File?) { open = Toolbox(folder) }

    /** @property old an earlier log to compare with */
    internal class LogView(val file: File, val old: File?) : Tool() {
        override val under get() = true
        var percent by mutableStateOf(0)
        var found by mutableStateOf<LogSummary?>(null)
    }

    /** Two texts beside each other. */
    internal class DiffView(val old: File, val new: File) : Tool() {
        override val under get() = true
        var rows by mutableStateOf<List<Diff.Row>?>(null)
        var texts by mutableStateOf<Pair<Texts.Found, Texts.Found>?>(null)
    }

    var open by mutableStateOf<Tool?>(null); private set
    /** A file opened out of a tool lies over it. */
    val front get() = open?.takeIf { model.viewing == null || !it.under }
    /** The search an archive was opened from: the results are still good. */
    private var aside: SeekView? = null

    private val journal by lazy { app.filesDir.resolve("renames") }
    private val lock = Mutex()

    fun close() {
        open?.job?.cancel()
        if ((open as? RenameView)?.done != null) model.viewModelScope.launch { pending() }
        open = null
        model.link.settle()
        model.changed()
    }

    fun back() {
        val tool = open
        if (tool is RoomView && tool.back != null) { tool.job?.cancel(); open = tool.back; if (tool.back.found == null || tool.back.running) scan(tool.back) } else close()
    }

    internal fun show(tool: Tool) { open = tool }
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

    // --- words inside files

    /** @param files to look through when it is not all of [folder] */
    internal fun seek(folder: File?, files: List<File> = emptyList(), text: String = "") {
        val last = aside?.takeIf { folder != null && it.folder == folder && (text.isBlank() || it.asked == text.trim()) }
        aside = null
        open = last ?: SeekView(model, folder, files.ifEmpty { listOf(folder ?: return) }, text).also { if (text.trim().length > 1) it.seek() }
    }

    internal fun openFound(tool: SeekView, group: SeekView.Group) {
        model.work(R.string.opening) {
            model.load(this, group.file)
            val content = archive?.takeIf { it.source == group.file }?.content ?: return@work
            tool.stop()
            aside = tool
            open = null
            // The list leaves out what means nothing in a path, the search tells it as it is written.
            val entry = group.entry.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }.joinToString("/")
            if (content.entries.any { it.path == entry }) reveal(entry)
        }
    }

    /** @param files one log, or two: the one changed last is compared with the other */
    internal fun log(files: List<File>) {
        model.viewModelScope.launch {
            val order = withContext(Dispatchers.IO) { files.sortedByDescending { it.lastModified() } }
            val tool = LogView(order.first(), order.getOrNull(1))
            open = tool
            tool.job = launch {
                try {
                    val found = model.archiver.log(tool.file, tool.old) { percent -> launch { tool.percent = percent } }
                    if (found == null) { model.error = app.getString(R.string.log_no_text); if (open === tool) close() } else tool.found = found
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { model.error = model.describe(e); if (open === tool) close() }
            }
        }
    }

    // --- two documents

    /** @param files two of them, the one changed last is the new one */
    internal fun diff(files: List<File>) {
        model.viewModelScope.launch {
            val order = withContext(Dispatchers.IO) { files.sortedBy { it.lastModified() } }
            val tool = DiffView(order.first(), order.last())
            open = tool
            tool.job = launch {
                try {
                    val languages = model.phoneLanguages()
                    val exact = Texts.plain(tool.old.name) && Texts.plain(tool.new.name)
                    val words = { spot: Spot -> when (spot) { Spot.Body -> ""; Spot.Edge -> app.getString(R.string.diff_edge); Spot.Note -> app.getString(R.string.diff_note); Spot.Comment -> app.getString(R.string.diff_comment) } }
                    val old = Texts.read(tool.old, languages, exact, words)
                    val new = Texts.read(tool.new, languages, exact, words)
                    val rows = withContext(Dispatchers.Default) { Diff.lines(old.lines, new.lines) { ensureActive() } }
                    tool.texts = old to new
                    tool.rows = rows
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { model.error = model.describe(e); if (open === tool) close() }
                catch (e: OutOfMemoryError) { model.error = model.describe(e); if (open === tool) close() }
            }
        }
    }

    internal fun turn(tool: DiffView) {
        val rows = tool.rows ?: return
        val (old, new) = tool.texts ?: return
        tool.job = model.viewModelScope.launch {
            val turned = withContext(Dispatchers.Default) { Diff.turned(rows) { ensureActive() } }
            if (open === tool) open = DiffView(tool.new, tool.old).also { it.texts = new to old; it.rows = turned }
        }
    }

    // --- a parcel

    private val shelf = Recipes(model)
    internal var recipes by mutableStateOf(shelf.load()); private set
    /** Chosen by its shortcut before the files were. */
    internal var recipe by mutableStateOf<Parcel?>(null)

    /** @param recipe is done at once, when there is nothing to ask */
    internal fun parcel(files: List<File>, recipe: Parcel? = null, home: File? = null, then: () -> Unit = {}) {
        val list = files.sortedWith(compareBy(Storage.natural) { it.path })
        val at = home ?: model.folder ?: list.firstOrNull()?.parentFile ?: return
        if (list.isEmpty()) return
        model.viewModelScope.launch {
            val size = withContext(Dispatchers.IO) { if (list.all { it.isFile }) list.sumOf { it.length() } else null }
            if (size == null) { model.error = app.getString(R.string.parcel_files); then(); return@launch }
            val name = Storage.safe(list.singleOrNull()?.nameWithoutExtension?.ifBlank { null } ?: app.getString(R.string.parcel_name))
            val tool = ParcelView(list, at, size, recipe ?: Parcel(), name)
            // Something the place cannot be taken out of is not to slip by: the screen says so.
            if (recipe != null && tool.ready && (!recipe.clean || tool.allPhotos)) { this@Tools.recipe = null; model.pack(list, at, recipe, name, null, share = true) {} } else open = tool
            then()
        }
    }

    internal fun send(tool: ParcelView, share: Boolean) {
        if (!tool.ready) return
        model.pack(tool.files, tool.home, tool.parcel, tool.name.trim(), tool.password.takeIf { tool.parcel.asks }, share) { if (open === tool) close() }
    }

    internal fun keep(tool: ParcelView, name: String) {
        val made = tool.parcel.copy(name = name)
        tool.parcel = made
        recipes = (recipes.filter { it.name != name } + made).also(shelf::store)
    }
    internal fun forget(recipe: Parcel) { recipes = (recipes - recipe).also(shelf::store) }

    // --- what a file really is

    fun look(file: File) {
        val tool = LookView(file)
        open = tool
        tool.job = model.viewModelScope.launch {
            try { tool.report = Look(app, model.documents.docs) { it, read -> model.archiver.inspect(it, null) { open -> read(open) } }.at(file) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { model.error = model.describe(e); if (open === tool) close() }
            catch (e: OutOfMemoryError) { model.error = model.describe(e); if (open === tool) close() }
        }
    }

    internal fun count(tool: LookView) {
        if (tool.counted != null) return
        tool.counted = 0f
        val before = tool.job
        tool.job = model.viewModelScope.launch {
            before?.join()
            try { tool.sums = Look.sums(tool.file) { tool.counted = it } } catch (e: IOException) { tool.counted = null; model.error = model.describe(e) }
        }
    }

    internal fun copy(text: String) { model.actions.copy(text); model.message = app.getString(R.string.copied) }

    // --- what a folder holds for nothing

    fun tidy(folder: File) {
        if (folder.inPrivateFolder()) return
        val tool = TidyView(folder)
        open = tool
        tool.job = model.viewModelScope.launch {
            var shown = 0L
            try {
                Tidy.find(folder, System.currentTimeMillis(), {
                    if (System.nanoTime() - shown > 100_000_000) { shown = System.nanoTime(); tool.now = it.name }
                }, { find ->
                    withContext(Dispatchers.Main) {
                        tool.finds += find
                        // Parts may still be waiting for the missing one: these are for the person to choose.
                        if (find.why == Tidy.Why.Unpacked || find.why == Tidy.Why.App) tool.marked += find
                    }
                }, { file, read ->
                    try { model.archiver.inspect(file, null) { read(it) } }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { /* A password or damage: nobody can tell what is inside. */ }
                }, ::needless)
            } catch (e: IOException) { model.error = model.describe(e) }
            tool.running = false
        }
    }

    /** The version of the installed app, when it is this one or a newer one. */
    private fun needless(file: File): String? {
        val device = Device(Build.SUPPORTED_ABIS.toList(), app.resources.displayMetrics.densityDpi, model.phoneLanguages(), Build.VERSION.SDK_INT)
        val data = try { inspect(file, device) } catch (_: Invalid) { null } ?: return null
        // The big files of a game are not in the app, and the package may be the only copy.
        if (data.obb.isNotEmpty()) return null
        val old = app.installed(data.app.packageName)?.takeIf { it.longVersionCode >= data.app.code } ?: return null
        // A package of the same name by somebody else is another app. A set of packages cannot be asked, and stays.
        val flags = android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
        val own = signers(app.packageManager.getPackageArchiveInfo(file.path, flags))
        val theirs = signers(runCatching { app.packageManager.getPackageInfo(data.app.packageName, flags) }.getOrNull())
        if (own.isEmpty() || own.none { it in theirs }) return null
        return old.versionName ?: old.longVersionCode.toString()
    }

    internal fun stopTidy(tool: TidyView) { tool.job?.cancel(); tool.running = false }
    internal fun markTidy(tool: TidyView, find: Tidy.Find) { tool.marked = if (find in tool.marked) tool.marked - find else tool.marked + find }

    internal fun throwTidy(tool: TidyView) {
        val marked = tool.marked
        model.work(R.string.deleting) {
            val gone = mutableListOf<Trash.Thrown>()
            val out = mutableSetOf<Tidy.Find>()
            val kept = mutableListOf<String>()
            try {
                withContext(Dispatchers.IO) {
                    for ((i, find) in marked.withIndex()) {
                        currentCoroutineContext().ensureActive()
                        if (!Tidy.still(find) || find.why == Tidy.Why.App && needless(find.key) == null) { kept += find.key.name; continue }
                        // Either all the parts go or none: one without the others is of no use to anybody.
                        val parts = mutableListOf<Trash.Thrown>()
                        try { for (file in find.files) parts += model.trash(file) } catch (_: IOException) { kept += find.key.name; parts.forEach(model::restore); continue }
                        gone += parts
                        out += find
                        model.advance(Step((i + 1) * 100 / marked.size))
                    }
                }
            } finally {
                tool.thrown = gone
                tool.finds -= out
                tool.marked = emptySet()
            }
            if (kept.isNotEmpty()) model.error = app.getString(R.string.tidy_changed, model.extracting.listed(kept))
        }
    }

    internal fun undoTidy(tool: TidyView) {
        if (open !== tool) return
        model.actions.bringBack(tool.thrown) {
            tool.thrown = emptyList()
            if (open === tool) tidy(tool.folder)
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
