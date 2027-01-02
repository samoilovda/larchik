package icu.samoilov.archiver

import android.app.Application
import android.os.Environment
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewModelScope
import icu.samoilov.archiver.ArchiverModel.By
import icu.samoilov.archiver.ArchiverModel.Order
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File

/** The folders of the phone and how they are listed. */
internal class Browsing(private val app: Application, private val model: ArchiverModel) {
    private fun folders(key: String): List<File> {
        val paths = JSONArray(model.settings.getString(key, "[]"))
        return List(paths.length()) { File(paths.getString(it)) }
    }
    private fun save(key: String, files: List<File>) = model.settings.edit().putString(key, JSONArray(files.map { it.path }).toString()).apply()

    internal var views by mutableStateOf(Views(model.settings.getBoolean("detailed", false), folders("grids"))); private set
    val detailed get() = views.detailed
    var hidden by mutableStateOf(model.settings.getBoolean("hidden", detailed)); private set
    var pins by mutableStateOf(folders("pins")); private set
    var unavailable by mutableStateOf<Set<File>>(emptySet()); private set
    var order by mutableStateOf(Order.entries.firstOrNull { it.name == model.settings.getString("order", null) } ?: Order.Name); private set

    var hasAccess by mutableStateOf(Environment.isExternalStorageManager()); internal set
    var recent by mutableStateOf<List<Storage.Found>?>(null, referentialEqualityPolicy()); private set
    /** Memory cards and USB sticks. They stand in the phone's own storage, above its folders. */
    var cards by mutableStateOf<List<Storage.Card>>(emptyList(), referentialEqualityPolicy()); private set

    /** The folders people go to most, for a line of shortcuts. */
    private var defaults by mutableStateOf<List<Storage.Card>>(emptyList())
    val quick get() = pins.quickFolders(defaults, ::title)
    private var cleaned = false
    private var recovered = false

    internal val viewFolder get() = model.folder.takeIf { model.archive == null && model.actions.search == null }

    fun nextView() {
        val old = views
        views = old.next(viewFolder)
        if (old.grids != views.grids) save("grids", views.grids)
        if (old.detailed != detailed) model.settings.edit().putBoolean("detailed", detailed).apply()
        model.panels.both.forEach { it.refreshPage() }
        model.adding?.refreshPage()
    }

    fun showHidden(on: Boolean) {
        hidden = on
        model.settings.edit().putBoolean("hidden", on).apply()
        model.changed()
    }

    fun pin(folder: File) {
        val next = pins.pin(folder)
        if (next == pins) { model.message = model.words(R.string.pin_limit); return }
        pins = next
        save("pins", pins)
        refresh()
    }

    internal fun openQuick(folder: File, go: (File) -> Unit) {
        val panel = model.active
        val at = panel.folder
        val picking = model.picker
        model.viewModelScope.launch {
            val ready = withContext(Dispatchers.IO) { folder.isDirectory && folder.canRead() }
            if (model.active !== panel || panel.folder != at || model.picker !== picking || model.busy != null) return@launch
            if (picking == null && (panel.archive != null || panel.search != null || model.actions.trash != null)) return@launch
            if (ready) {
                unavailable -= folder
                go(folder)
            } else {
                unavailable += folder
                model.message = model.words(R.string.unavailable)
            }
        }
    }

    internal fun movedPins(next: List<File>) {
        if (next != pins) { pins = next; save("pins", pins) }
    }

    fun sortBy(by: Order) { order = by; model.panels.both.forEach { it.lists.keys.retainAll(setOf("")); it.grids.clear(); model.actions.sortSearch(it) }; model.settings.edit().putString("order", by.name).apply(); refresh() }

    internal fun showOther() {
        if (model.restoring != null) return
        val last = model.settings.getString(model.panels.other.folderKey, null)?.let(::File)
        model.panels.showOther(last ?: model.root)?.refreshPage(first = true)
    }

    private val Panel.folderKey get() = "folder${model.panels.both.indexOf(this)}"
    private var devices: Job? = null

    fun refresh() {
        val access = Environment.isExternalStorageManager()
        if (access != hasAccess) ArchiveProvider.changed(app)
        hasAccess = access
        Shelf.refresh()
        devices?.cancel()
        devices = model.viewModelScope.launch {
            try {
                val found = if (hasAccess) withContext(Dispatchers.IO) { Storage.cards(app).onEach { it.free = it.folder.usableSpace } } else emptyList()
                val back = found.any { it !in cards }
                if (back) recovered = false
                cards = found
                val pinned = pins
                unavailable = withContext(Dispatchers.IO) { pinned.filterTo(mutableSetOf()) { !it.isDirectory || !it.canRead() } }
                defaults = if (hasAccess) withContext(Dispatchers.IO) { Storage.quick(app) } else emptyList()
                if (back && model.job?.isCompleted != false) model.scratch.sweep(model.scratch.unfinished)
                if (hasAccess && (back || !cleaned)) {
                    cleaned = true
                    val roots = storages()
                    model.viewModelScope.launch { model.actions.cleanTrash(roots) }
                }
                if (hasAccess && model.panels.both.any { it.start }) {
                    val archives = withContext(Dispatchers.IO) { Storage.recent(app) }
                    recent = archives
                    // A file picked here may have been moved in the other pane.
                    for (panel in model.panels.both) if (panel.start && panel.selected.isNotEmpty() && panel.inside == null)
                        panel.selected = panel.selected.intersect(archives.map { it.file.path }.toSet())
                }
                // The last: it may wait for work and for an answer.
                if (hasAccess && !recovered) {
                    model.tools.recover { model.job }
                    recovered = true
                }
            } catch (_: SecurityException) { ensureActive(); model.error = app.getString(R.string.no_place) }
        }
        model.panels.both.forEach { it.refreshPage() }
        model.adding?.refreshPage()
    }

    internal fun refresh(panel: Panel) = panel.refreshPage()
    private fun Panel.refreshPage(first: Boolean = false) {
        refreshing?.cancel()
        weighing?.cancel()
        val shown = folder
        val by = order
        val details = views.at(shown) == Layout.Details
        val hidden = this@Browsing.hidden
        val sizes = weights
        val open = generateSequence(archive) { it.outer }.lastOrNull()
        refreshing = model.viewModelScope.launch {
            if (open != null && !withContext(Dispatchers.IO) { open.source.isFile } && model.busy == null && model.askPassword == null &&
                generateSequence(archive) { it.outer }.lastOrNull() === open) {
                archive = null
                selected = emptySet()
                forget()
                model.tidy()
            }
            if (shown == null) return@launch
            val read = try {
                withContext(Dispatchers.IO) { FolderPage.read(shown, hidden, details)?.sorted(by, sizes) }
            } catch (_: SecurityException) { null }
            ensureActive()
            if (folder != shown) return@launch
            if (read == null) {
                // Dropping the second pane back to Start would immediately try the same folder again.
                if (first && shown == model.root && hasAccess) {
                    page = FolderPage(emptyList())
                    model.error = app.getString(R.string.no_place)
                    return@launch
                }
                val parent = try {
                    withContext(Dispatchers.IO) {
                        if (first || !hasAccess) model.root else nearest(shown.parentFile ?: model.root, listOf(model.root) + Storage.cards(app).map { it.folder })
                    }
                } catch (_: SecurityException) { model.root }
                if (folder != shown) return@launch
                endSearch()
                if (archive == null) dropSelection()
                folder = parent.takeUnless { shown == model.root || !hasAccess }
                if (folder == null) { choosing = false; model.error = app.getString(R.string.no_place) }
                page = FolderPage()
                counts = emptyMap()
                weights = emptyMap()
                if (folder != null) refreshPage() else if (this@refreshPage === model.active) refresh()
                return@launch
            }
            page = read
            if (archive == null && search == null && !choosing && inside == null && model.viewing == null)
                selected = selected.filterTo(mutableSetOf()) { File(it) in read.info }
            if (!choosing) model.settings.edit().putString(folderKey, shown.path).apply()
            if (by.by == By.Size) weigh(read, by)
            if (details) counts = withContext(Dispatchers.IO) { read.info.filterValues { it.folder }.keys.associateWith { ensureActive(); it.list()?.size ?: 0 } }
        }
    }

    /** Adds up the folders, which takes a while, and then puts them in order all at once: rows that jump one by one cannot be tapped. */
    private fun Panel.weigh(read: FolderPage, by: Order) {
        weighing = model.viewModelScope.launch {
            val found = HashMap<File, Long>()
            val again = withContext(Dispatchers.IO) {
                for ((file, row) in read.info) if (row.folder) found[file] = model.actions.weights.of(file, row.modified).size
                read.sorted(by, found)
            }
            if (page !== read) return@launch
            weights = found
            page = again
        }
    }

    fun storages(): List<File> = listOf(model.root) + cards.map { it.folder }
    fun storage(of: File): File? = storages().firstOrNull { of.startsWith(it) }

    fun title(at: File): String = if (at == model.root) app.getString(R.string.on_phone) else cards.firstOrNull { it.folder == at }?.name ?: at.name
    fun up(at: File): File? = if (at == model.root) null else if (cards.any { it.folder == at }) model.root else at.parentFile?.takeIf(::ours)
    /** On storage people see, not in the app's own cache. */
    internal fun ours(file: File) = file.startsWith(model.root) || cards.any { file.startsWith(it.folder) }
}
