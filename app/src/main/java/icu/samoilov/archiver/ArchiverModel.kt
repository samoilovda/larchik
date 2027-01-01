package icu.samoilov.archiver

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.os.LocaleList
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import icu.samoilov.archiver.engine.Archive
import icu.samoilov.archiver.engine.ArchiveError
import icu.samoilov.archiver.engine.Archiver
import icu.samoilov.archiver.engine.Entry
import icu.samoilov.archiver.engine.Listing
import icu.samoilov.archiver.engine.NameEncoding
import icu.samoilov.archiver.engine.PasswordNeeded
import icu.samoilov.archiver.engine.SourceChanged
import icu.samoilov.archiver.engine.Step
import icu.samoilov.archiver.engine.TooManyFiles
import icu.samoilov.archiver.engine.within
import icu.samoilov.archiver.install.Installations
import icu.samoilov.archiver.install.appFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File

class ArchiverModel(private val app: Application) : AndroidViewModel(app) {
    internal val archiver = Archiver(File(app.applicationInfo.nativeLibraryDir), app.cacheDir, ::phoneLanguages)
    internal val panels = Panels()
    internal var adding by mutableStateOf<Panel?>(null); private set
    internal val active get() = adding ?: panels.active
    internal var comparison by mutableStateOf<Comparison?>(null)
    internal fun compare() {
        if (panels.canCompare && adding == null && comparison == null)
            comparison = Comparison(this)
    }

    internal var dropping by mutableStateOf(false)
    internal var sums by mutableStateOf<Shown?>(null)
    internal var checked by mutableStateOf<List<Sums.Line>?>(null)
    internal val documents = Documents(app, this)
    internal var painting by mutableStateOf<Painting?>(null)
    internal fun app(): Application = app
    internal fun dropPainting() { painting = null }
    /** The new picture takes the place of the old one on the screen, to be looked at and sent. */
    internal fun painted(file: File) {
        painting = null
        if (viewing !is Pictures) return
        stopViewing()
        viewing = Pictures(listOf(Shown(file)), 0, null)
    }
    internal var lighter by mutableStateOf<List<File>?>(null)
    internal var inside get() = active.inside
        private set(value) { active.inside = value }

    internal fun searchInside() {
        if (selected.isNotEmpty()) inside = Inside(this, selected.map(::File))
    }

    internal fun unlockGroup(group: Inside.Group) {
        val search = inside ?: return
        askPassword = active.question(false, group.file.name) { search.retry(group, it) }
    }

    internal fun openHit(group: Inside.Group, path: String) {
        val search = inside ?: return
        work(R.string.opening) {
            search.finish()
            load(group.file, group.file.parentFile ?: root, group.password, null)
            if (archive?.source == group.file) { search.hit = path; reveal(path) }
        }
    }

    internal fun words(@StringRes id: Int, vararg args: Any) = app.getString(id, *args)

    private val cache = app.cacheDir
    internal val opened = cache.resolve("opened")
    private val received = cache.resolve("shared")
    val root: File = Environment.getExternalStorageDirectory()
    internal val media = Media(app)
    internal val installs = Installations(app, this, ::tidy)
    val actions by lazy { FileActions(app, this) }
    val tools by lazy { Tools(app, this) }

    private val settings = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private fun folders(key: String): List<File> {
        val paths = JSONArray(settings.getString(key, "[]"))
        return List(paths.length()) { File(paths.getString(it)) }
    }
    private fun save(key: String, files: List<File>) = settings.edit().putString(key, JSONArray(files.map { it.path }).toString()).apply()

    internal var views by mutableStateOf(Views(settings.getBoolean("detailed", false), folders("grids"))); private set
    val detailed get() = views.detailed
    var hidden by mutableStateOf(settings.getBoolean("hidden", detailed)); private set
    var pins by mutableStateOf(folders("pins")); private set
    var unavailable by mutableStateOf<Set<File>>(emptySet()); private set
    var order by mutableStateOf(Order.entries.firstOrNull { it.name == settings.getString("order", null) } ?: Order.Name); private set
    /** Texts are cut into lines as wide as the screen. */
    var wrap by mutableStateOf(settings.getBoolean("wrap", true)); private set
    var about by mutableStateOf(false)
    /** Where each list was left, so that coming back does not start from the top. */
    private val lists get() = active.lists
    fun list(of: String) = active.list(of)

    var hasAccess by mutableStateOf(Environment.isExternalStorageManager()); private set
    var recent by mutableStateOf<List<Storage.Found>?>(null, referentialEqualityPolicy()); private set
    /** Memory cards and USB sticks. They stand in the phone's own storage, above its folders. */
    var cards by mutableStateOf<List<Storage.Card>>(emptyList(), referentialEqualityPolicy()); private set

    /** The folders people go to most, for a line of shortcuts. */
    private var defaults by mutableStateOf<List<Storage.Card>>(emptyList())
    val quick get() = pins.quickFolders(defaults, ::title)

    /** The folder on screen, or null on the first screen. */
    var folder get() = active.folder
        private set(value) { active.folder = value }
    internal var page get() = active.page
        private set(value) { active.page = value }
    val files get() = page.files.orEmpty()
    var counts get() = active.counts
        private set(value) { active.counts = value }
    var weights get() = active.weights
        private set(value) { active.weights = value }
    var revealed get() = active.revealed
        set(value) { active.revealed = value }
    var choosing get() = active.choosing
        private set(value) { active.choosing = value }
    var selected get() = active.selected
        private set(value) { active.selected = value }
    var archive get() = active.archive
        private set(value) { active.archive = value }
    var picker by mutableStateOf<Picker?>(null); private set
    var result by mutableStateOf<Result?>(null); private set
    var viewing by mutableStateOf<Viewing?>(null); private set
    var askPassword by mutableStateOf<AskPassword?>(null); private set
    var creating by mutableStateOf<NewArchive?>(null); private set

    @get:StringRes var busy by mutableStateOf<Int?>(null); private set
    var percent by mutableIntStateOf(0); private set
    /** Bytes of files behind, of how many. Null when nobody knows for sure. */
    var moved by mutableStateOf<Pair<Long, Long>?>(null); private set
    /** Which archive of how many, when there are several. */
    var stage by mutableStateOf<Pair<Int, Int>?>(null); private set
    var since = 0L; private set
    var message by mutableStateOf<String?>(null)
    class Problem(val reason: String, val archive: String? = null)
    var problem by mutableStateOf<Problem?>(null); private set
    var error: String?
        get() = problem?.reason
        set(value) { problem = value?.let { Problem(it) } }
    private var job: Job? = null
    private var incoming: File? = null
    private var cleaned = false
    private var recovered = false

    /**
     * @property home where extracted files go: next to the archive, or Downloads for one from another app.
     * @property outer the archive this one was found in
     * @property finding what is typed into the search, null while there is none. It is here to outlive a look at one of the finds.
     * @property guessed the password is the one of [outer], and nobody has said it fits
     */
    data class OpenArchive(
        val source: File, val home: File, val content: Archive, val path: String = "", val outer: OpenArchive? = null, val finding: String? = null, val guessed: Boolean = false,
    ) {
        internal val listKey get() = if (finding.isNullOrBlank()) "$source/$path" else "$source/?${finding.trim()}"

        fun shown(order: Order): List<Entry> {
            val inside = if (order.by == By.Size) Listing.totals(content.entries, path) else emptyMap()
            return sorted(Listing.unsorted(content.entries, path), order) { if (it.isFolder) inside[it.path]?.size ?: 0 else it.size ?: 0 }
        }
        fun found(order: Order): List<Entry> = sorted(Listing.find(content.entries, FileActions.matcher(finding.orEmpty().trim())), order) { it.size ?: 0 }

        internal fun extraction(selected: Set<String>, found: List<Entry>?, flat: Boolean): Extraction? {
            // Empty means the whole archive to both cores. No matches must never get that far.
            val paths = when {
                selected.isNotEmpty() -> selected.toList()
                finding != null -> if (finding.isBlank() || found.isNullOrEmpty()) return null else found.map { it.path }
                path.isNotEmpty() -> listOf(path)
                else -> emptyList()
            }
            // Files in different folders, or a folder with files below it.
            val spread = selected.isNotEmpty() && (selected.map { it.substringBeforeLast('/', "") }.distinct().size > 1 ||
                content.entries.any { !it.isFolder && it.path !in selected && it.path.within(selected) })
            return Extraction(paths, spread, flat && spread)
        }

        private fun sorted(entries: List<Entry>, order: Order, size: (Entry) -> Long): List<Entry> {
            val by: Comparator<Entry> = when (order.by) {
                By.Name -> compareBy(Storage.natural) { it.path }
                By.Date -> compareBy { it.modified.orEmpty() }
                By.Size -> compareBy(size)
            }
            return entries.sortedWith(compareBy<Entry> { !it.isFolder }.then(if (order.back) by.reversed() else by).thenBy(Storage.natural) { it.path })
        }
    }
    internal class Extraction(val paths: List<String>, val spread: Boolean, val flat: Boolean)

    enum class By { Name, Date, Size }
    /** The names are kept in the settings. @property back from the end of the alphabet, the newest, the biggest */
    enum class Order(val by: By, val back: Boolean) { Name(By.Name, false), NameBack(By.Name, true), Date(By.Date, true), DateBack(By.Date, false), Size(By.Size, true), SizeBack(By.Size, false) }

    data class AskPassword(val wrong: Boolean, val archive: String, val skip: Boolean = false, val answer: (String?) -> Unit)

    /** One thing on show: an entry of the archive, or a file that lies in a folder and is only looked at. */
    class Shown private constructor(val name: String, val key: String, val entry: Entry?, val file: File?) {
        constructor(entry: Entry) : this(entry.path.substringAfterLast('/'), entry.path, entry, null)
        constructor(file: File) : this(file.name, file.path, null, file)
    }
    /** What the app shows itself. @property folder with the copies that go when it is closed, null when these are the files themselves */
    sealed interface Viewing { val folder: File? }
    class Pictures(val items: List<Shown>, val start: Int, override val folder: File?) : Viewing
    /** @property end not the beginning of [file] but the end. It only matters when [size] is more than fits. */
    class Page(val item: Shown, val file: File, val size: Long, val end: Boolean, val bytes: ByteArray, val text: Preview.Text, override val folder: File?) : Viewing {
        val whole get() = size <= bytes.size
    }
    class Document internal constructor(val item: Shown, val pages: PdfPages, override val folder: File?, val file: File, val key: String?, var page: Int, var down: Float, internal val marks: Marks) : Viewing {
        var top = page
        val matches = mutableStateMapOf<Int, List<PdfMatch>>()
        var highlight by mutableStateOf<PdfMatch?>(null)
        var searching by mutableStateOf(false)
        val home get() = item.file?.parentFile.takeIf { folder == null } ?: Storage.downloads
    }

    /** @property problems a line for each, none when all is well. @property unsure the archive has no sums to tell a spoilt file by */
    data class Tested(val name: String, val problems: List<String>, val unsure: Boolean)
    var tested by mutableStateOf<Tested?>(null)
    /** A new ZIP with names that any phone reads, not made yet. */
    data class Renewal(val target: File, val names: List<String>, val more: Int, val locked: Boolean)
    var renewal by mutableStateOf<Renewal?>(null)
    data class Picker(val folder: File, val folders: List<File>)
    /** What the new archive will be, kept here while the user is away choosing a folder for it. */
    data class NewArchive(
        val sources: List<File>, val home: File, val name: String,
        val sevenZ: Boolean = false, val level: Int = 5, val password: String = "", val piece: Long = 0, val share: Boolean = false,
        val shown: Boolean = false, val again: String = "", val revising: Boolean = false,
    ) {
        val suffix get() = if (sevenZ) ".7z" else ".zip"
        val stem = if (name.trimEnd().endsWith(".zip", true) || name.trimEnd().endsWith(".7z", true)) name.substringBeforeLast('.') else name
        val title get() = stem.trim() + suffix
        val ready get() = Storage.goodName(stem) && (shown || password == again)
    }

    /**
     * @property place the folder with the files, or the new archive itself
     * @property archives what may go now that its files are out, empty when it is better kept
     * @property done how many archives of how many, when there were several
     * @property failed the archives nothing came out of, and why
     * @property thrown the archives in the trash, one tap brings them back
     */
    data class Result(
        val place: File, val files: List<File>, val created: Boolean, val note: String?, val archives: List<File>, val done: Pair<Int, Int>? = null,
        val failed: List<Pair<File, String>> = emptyList(), val thrown: List<Trash.Thrown> = emptyList(), val document: Boolean = false,
    ) { internal var password: String? = null }

    /** Pieces that are not there. @property again looks once more, @property anyway goes on without them */
    data class Gaps(val names: List<String>, val again: () -> Unit, val anyway: () -> Unit)
    var gaps by mutableStateOf<Gaps?>(null)

    private val sharedTracks = mutableSetOf<File>()

    private fun rememberShares() {
        // Remember just the folder. Track names can come from an encrypted archive.
        settings.edit().putStringSet("sharedTracks", sharedTracks.mapTo(mutableSetOf()) { it.name }).apply()
    }

    private suspend fun stillShared(folder: File): Boolean = withContext(Dispatchers.IO) {
        folder.walk().any { file ->
            ensureActive()
            if (!file.isFile) return@any false
            try {
                val uri = Storage.shareable(app, file)
                val send = Intent(Intent.ACTION_SEND).setType(Storage.mime(file.name))
                app.packageManager.queryIntentActivities(send, 0).any { receiver ->
                    ensureActive()
                    val uid = receiver.activityInfo.applicationInfo.uid
                    app.checkUriPermission(uri, -1, uid, Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { true }
        }
    }

    init {
        if (!settings.contains("hidden")) settings.edit().putBoolean("hidden", hidden).apply()
        WorkService.onCancel = ::cancel
        Sound.start(app)
        Shelf.start(app)
        // A receiving activity can outlive our process. Keep its folder through startup and tidy().
        val old = listOf(opened, received, app.cacheDir.resolve("tar")).flatMap { it.listFiles().orEmpty().toList() }.filterNot(installs::holds)
        val sent = settings.getStringSet("sharedTracks", null).orEmpty()
        val tracks = old.filter { it.parentFile == opened && it.name in sent }
        sharedTracks += tracks
        val left = unfinished
        viewModelScope.launch {
            for (folder in tracks) if (!stillShared(folder)) sharedTracks -= folder
            if (sent.isNotEmpty()) rememberShares()
            val unused = old - sharedTracks
            withContext(Dispatchers.IO) { unused.forEach { it.deleteRecursively() } }
            sweep(left)
        }
    }
    /** Shows what sounds now, or goes on with what was listened to last. */
    internal fun openPlayer(play: Boolean = true) {
        val now = Sound.view
        if (now != null) { if (viewing == null && now.folder == null) viewing = now; return }
        val last = Sound.last ?: return
        viewModelScope.launch {
            val view = playback(last.top, last.deep, last.file, last.position) ?: return@launch
            view.play = play
            if (viewing == null && Sound.view == null) viewing = view
        }
    }

    internal fun playFolder(folder: File) {
        val same = active.sameList()
        viewModelScope.launch {
            val view = playback(folder, true)
            if (!same() || viewing != null) return@launch
            if (view == null) message = app.getString(R.string.no_sounds) else viewing = view
        }
    }

    override fun onCleared() {
        // What lies on the phone itself sounds on without the screens, the rest goes with them.
        Sound.view?.let { if (it.folder != null || it.video) Sound.stop() }
        media.close(); WorkService.onCancel = null; WorkService.stop(app)
    }

    internal val viewFolder get() = folder.takeIf { archive == null && actions.search == null }
    fun nextView() {
        val old = views
        views = old.next(viewFolder)
        if (old.grids != views.grids) save("grids", views.grids)
        if (old.detailed != detailed) settings.edit().putBoolean("detailed", detailed).apply()
        panels.both.forEach { it.refreshPage() }
        adding?.refreshPage()
    }

    fun showHidden(on: Boolean) {
        hidden = on
        settings.edit().putBoolean("hidden", on).apply()
        changed()
    }

    fun pin(folder: File) {
        val next = pins.pin(folder)
        if (next == pins) { message = words(R.string.pin_limit); return }
        pins = next
        save("pins", pins)
        refresh()
    }

    internal fun openQuick(folder: File, go: (File) -> Unit) {
        val panel = active
        val at = panel.folder
        val picking = picker
        viewModelScope.launch {
            val ready = withContext(Dispatchers.IO) { folder.isDirectory && folder.canRead() }
            if (active !== panel || panel.folder != at || picker !== picking || busy != null) return@launch
            if (picking == null && (panel.archive != null || panel.search != null || actions.trash != null)) return@launch
            if (ready) {
                unavailable -= folder
                go(folder)
            } else {
                unavailable += folder
                message = words(R.string.unavailable)
            }
        }
    }

    internal fun movedPins(next: List<File>) {
        if (next != pins) { pins = next; save("pins", pins) }
    }

    fun wrapLines(on: Boolean) { wrap = on; settings.edit().putBoolean("wrap", on).apply() }

    fun sortBy(by: Order) { order = by; panels.both.forEach { it.lists.keys.retainAll(setOf("")); it.grids.clear(); actions.sortSearch(it) }; settings.edit().putString("order", by.name).apply(); refresh() }

    internal var two by mutableStateOf(settings.getBoolean("two", true)); private set
    internal fun split(on: Boolean) { two = on; settings.edit().putBoolean("two", on).apply() }
    internal fun activate(panel: Panel) { if (adding == null) panels.active = panel }

    internal fun showOther() {
        if (restoring != null) return
        val last = settings.getString(panels.other.folderKey, null)?.let(::File)
        panels.showOther(last ?: root)?.refreshPage(first = true)
    }

    private val Panel.folderKey get() = "folder${panels.both.indexOf(this)}"
    private var devices: Job? = null

    internal fun changed() {
        refresh()
        panels.both.forEach { owner -> owner.search?.let { actions.find(owner, it.text) } }
    }

    fun refresh() {
        hasAccess = Environment.isExternalStorageManager()
        Shelf.refresh()
        devices?.cancel()
        devices = viewModelScope.launch {
            try {
                val found = if (hasAccess) withContext(Dispatchers.IO) { Storage.cards(app).onEach { it.free = it.folder.usableSpace } } else emptyList()
                val back = found.any { it !in cards }
                if (back) recovered = false
                cards = found
                val pinned = pins
                unavailable = withContext(Dispatchers.IO) { pinned.filterTo(mutableSetOf()) { !it.isDirectory || !it.canRead() } }
                defaults = if (hasAccess) withContext(Dispatchers.IO) { Storage.quick(app) } else emptyList()
                if (back && job?.isCompleted != false) sweep(unfinished)
                if (hasAccess && (back || !cleaned)) {
                    cleaned = true
                    val roots = storages()
                    viewModelScope.launch { actions.cleanTrash(roots) }
                }
                if (hasAccess && panels.both.any { it.start }) {
                    val archives = withContext(Dispatchers.IO) { Storage.recent(app) }
                    recent = archives
                    // A file picked here may have been moved in the other pane.
                    for (panel in panels.both) if (panel.start && panel.selected.isNotEmpty() && panel.inside == null)
                        panel.selected = panel.selected.intersect(archives.map { it.file.path }.toSet())
                }
                // The last: it may wait for work and for an answer.
                if (hasAccess && !recovered) {
                    tools.recover { job }
                    recovered = true
                }
            } catch (_: SecurityException) { ensureActive(); error = app.getString(R.string.no_place) }
        }
        panels.both.forEach { it.refreshPage() }
        adding?.refreshPage()
    }

    private fun Panel.refreshPage(first: Boolean = false) {
        refreshing?.cancel()
        weighing?.cancel()
        val shown = folder
        val by = order
        val details = views.at(shown) == Layout.Details
        val hidden = this@ArchiverModel.hidden
        val sizes = weights
        val open = generateSequence(archive) { it.outer }.lastOrNull()
        refreshing = viewModelScope.launch {
            if (open != null && !withContext(Dispatchers.IO) { open.source.isFile } && busy == null && askPassword == null &&
                generateSequence(archive) { it.outer }.lastOrNull() === open) {
                archive = null
                selected = emptySet()
                forget()
                tidy()
            }
            if (shown == null) return@launch
            val read = try {
                withContext(Dispatchers.IO) { FolderPage.read(shown, hidden, details)?.sorted(by, sizes) }
            } catch (_: SecurityException) { null }
            ensureActive()
            if (folder != shown) return@launch
            if (read == null) {
                // Dropping the second pane back to Start would immediately try the same folder again.
                if (first && shown == root && hasAccess) {
                    page = FolderPage(emptyList())
                    error = app.getString(R.string.no_place)
                    return@launch
                }
                val parent = try {
                    withContext(Dispatchers.IO) {
                        if (first || !hasAccess) root else nearest(shown.parentFile ?: root, listOf(root) + Storage.cards(app).map { it.folder })
                    }
                } catch (_: SecurityException) { root }
                if (folder != shown) return@launch
                endSearch()
                if (archive == null) dropSelection()
                folder = parent.takeUnless { shown == root || !hasAccess }
                if (folder == null) { choosing = false; error = app.getString(R.string.no_place) }
                page = FolderPage()
                counts = emptyMap()
                weights = emptyMap()
                if (folder != null) refreshPage() else if (this@refreshPage === active) refresh()
                return@launch
            }
            page = read
            if (archive == null && search == null && !choosing && inside == null && viewing == null)
                selected = selected.filterTo(mutableSetOf()) { File(it) in read.info }
            if (!choosing) settings.edit().putString(folderKey, shown.path).apply()
            if (by.by == By.Size) weigh(read, by)
            if (details) counts = withContext(Dispatchers.IO) { read.info.filterValues { it.folder }.keys.associateWith { ensureActive(); it.list()?.size ?: 0 } }
        }
    }

    /** Adds up the folders, which takes a while, and then puts them in order all at once: rows that jump one by one cannot be tapped. */
    private fun Panel.weigh(read: FolderPage, by: Order) {
        weighing = viewModelScope.launch {
            val found = HashMap<File, Long>()
            val again = withContext(Dispatchers.IO) {
                for ((file, row) in read.info) if (row.folder) found[file] = actions.brief(file).size
                read.sorted(by, found)
            }
            if (page !== read) return@launch
            weights = found
            page = again
        }
    }

    // --- walking around

    internal val canGoBack get() = documents.book != null || painting != null || comparison != null || sums != null || tools.open != null || adding != null || about || inside != null || picker != null || viewing != null || result != null ||
        archive != null || folder != null || selected.isNotEmpty() && busy == null

    private var started = false
    private var restoring: Map<String, String>? = null
    internal fun location() = (restoring ?: panels.location(app.cacheDir, picker?.folder)) +
        documents.pending?.let { mapOf("shot" to it) }.orEmpty()

    /** A configuration change keeps this model, including any work already under way. */
    internal fun start(saved: Map<String, String>) {
        if (started) return
        started = true
        documents.start(saved["shot"])
        if (!hasAccess || saved.isEmpty()) return
        val locations = panels.locations(saved)
        for (panel in panels.both) panel.search?.let { actions.find(panel, it.text) }
        if (locations.values.none { "source" in it }) return
        restoring = saved
        work(R.string.opening) {
            // Restore the active picker last, after opening both archives.
            try {
                for (panel in listOf(panels.other, active)) {
                    try { panel.reopen(locations.getValue(panel)) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { problem = Problem(describe(e), locations.getValue(panel)["source"]?.let { File(it).name }) }
                }
            } finally { restoring = null }
        }
    }

    private suspend fun Panel.reopen(saved: Map<String, String>) {
        val source = saved["source"]?.let(::File) ?: return
        val home = saved["home"]?.let(::File) ?: source.parentFile ?: root
        val encoding = NameEncoding.available.firstOrNull { it.name == saved["encoding"] }
        if (!withContext(Dispatchers.IO) { source.isFile && source.canRead() && home.isDirectory })
            throw ArchiveError(app.getString(R.string.no_place))
        var password: String? = null
        while (true) {
            try { load(source, home, password, encoding, saved = saved); return }
            catch (e: PasswordNeeded) { password = passwordFor(source, e.wrong) ?: return }
        }
    }

    private suspend fun passwordFor(source: File, wrong: Boolean): String? {
        val answer = CompletableDeferred<String?>()
        askPassword = AskPassword(wrong, source.name, skip = true) { answer.complete(it) }
        val asked = SystemClock.elapsedRealtime()
        try { return answer.await() } finally {
            since += SystemClock.elapsedRealtime() - asked
            askPassword = null
        }
    }

    fun storages(): List<File> = listOf(root) + cards.map { it.folder }
    fun storage(of: File): File? = storages().firstOrNull { of.startsWith(it) }

    fun title(at: File): String = if (at == root) app.getString(R.string.on_phone) else cards.firstOrNull { it.folder == at }?.name ?: at.name
    fun up(at: File): File? = if (at == root) null else if (cards.any { it.folder == at }) root else at.parentFile?.takeIf(::ours)
    /** On storage people see, not in the app's own cache. */
    private fun ours(file: File) = file.startsWith(root) || cards.any { file.startsWith(it.folder) }

    internal val lastFolder get() = settings.getString("resultFolder", null)?.let { resultFolder(File(it), cache) } ?: root

    internal fun shortcut(at: File = root, choose: Boolean = false, trash: Boolean = false) {
        if (busy != null) {
            val running = job
            viewModelScope.launch { running?.join(); shortcut(at, choose, trash) }
            return
        }
        hasAccess = Environment.isExternalStorageManager()
        about = false
        comparison?.stop(); comparison = null
        sums = null; checked = null
        cancelAdding()
        cancelPicking()
        stopViewing()
        creating = null
        askPassword = null
        renewal = null
        gaps = null
        tested = null
        error = null
        actions.properties = null
        actions.confirmRecent = null
        actions.dropCarried()
        actions.leave()
        if (actions.trash != null) actions.back()
        if (installs.review != null) installs.close()
        dropPicked()
        if (!hasAccess) {
            active.refreshing?.cancel()
            active.weighing?.cancel()
            folder = null
            archive = null
            active.forget()
            inside?.stop(); inside = null
            result = null
            choosing = false
            page = FolderPage()
            return
        }
        browse(at, choose)
        if (trash) actions.openTrash()
    }

    fun browse(at: File = root, choose: Boolean = false) {
        if (at != folder) { page = FolderPage(); weights = emptyMap(); counts = emptyMap(); actions.leave() }
        revealed = folder?.takeIf { up(it) == at }
        // Back up, the list is where it was left. Down again, it starts from the top.
        if (folder?.startsWith(at) != true && !(at == root && folder != null)) { lists.remove(at.path); active.grids.remove(at.path) }
        folder = at
        if (!choose || !choosing) dropPicked()
        choosing = choose
        val closing = archive != null
        archive = null
        active.forget(); inside?.stop(); inside = null
        result = null
        if (hasAccess) active.refreshPage() else refresh()
        if (closing) tidy()
    }

    /** Goes to the folder the file lies in, and picks it there: so it is seen at once, and there is something to do with it. */
    fun reveal(file: File, split: Boolean = false) {
        if (split && active.start) { selected = emptySet(); activate(panels.both.last()) }
        actions.endSearch()
        browse(file.parentFile ?: root)
        selected = setOf(file.path)
        revealed = file
    }

    /** The same inside the archive. */
    fun reveal(entry: String) = active.reveal(entry)

    /** An archive opens here, anything else in the app that knows it. */
    fun openFile(file: File) = when {
        file !in (actions.search?.info ?: page.info) -> Unit
        (actions.search?.info ?: page.info).getValue(file).folder -> browse(file, choosing)
        choosing -> toggle(file.path)
        Preview.isSum(file.name) -> offerCheck(Shown(file))
        Preview.shows(file.name) -> look(file, actions.search?.found ?: files)
        Storage.isArchive(file.name) -> openArchive(file)
        else -> work(R.string.opening) {
            val home = file.parentFile ?: root
            if (!installs.review(file) { open(file, home, null, null) } && !show(file)) load(file, home, null, null)
        }
    }

    internal fun openRecent(file: File) {
        if (readable(file.name)) look(file, listOf(file)) else openArchive(file)
    }

    internal fun openShelf(file: File) = look(file, listOf(file))

    fun openArchive(file: File) = active.openArchiveHere(file)

    private fun Panel.openArchiveHere(file: File) {
        val at = folder
        val previous = archive
        viewModelScope.launch {
            val missing = withContext(Dispatchers.IO) { Storage.gaps(file) }
            if (folder != at || archive !== previous) return@launch
            val go = { work(R.string.opening, panel = this@openArchiveHere) { inspectFile(file, file.parentFile ?: root) } }
            if (missing.isEmpty()) go() else gaps = Gaps(missing, { openArchiveHere(file) }, go)
        }
    }

    private suspend fun Panel.inspectFile(file: File, home: File) {
        if (!installs.review(file) { open(file, home, null, null) }) load(file, home, null, null)
    }

    internal fun openRestored(file: File) = active.open(file, if (file.startsWith(app.cacheDir)) Storage.downloads else file.parentFile ?: root, null, null)

    /** What another app sends must not sweep away a drawing or pages not saved yet. */
    private fun unfinishedEdit(): Boolean {
        val book = documents.book
        val open = painting?.changed == true || book != null && (book.list.canUndo || book.scan && book.list.pages.isNotEmpty() || book.hasInk)
        if (open) error = app.getString(R.string.finish_edit)
        return open
    }

    fun openUri(uri: Uri, type: String? = null) { if (!unfinishedEdit()) openIncoming(uri, type) }

    private fun openIncoming(uri: Uri, type: String?) = work(R.string.opening) {
        val still = documents.current()
        val search = inside
        search?.finish()
        if (!still() || inside !== search) return@work
        val original = withContext(Dispatchers.IO) { Storage.original(app, uri, root)?.takeIf { Preview.shows(it.name) } }
        if (original != null) { showIncoming(original, null, null); return@work }
        val file = withContext(Dispatchers.IO) {
            val part = temporary()
            try {
                val copy = Storage.copyShared(app, listOf(uri), part, viewType = type.orEmpty()).second.single()
                // FileProvider can lend copies from opened to another reader.
                val home = if (Preview.shows(copy.name)) opened else received
                home.mkdirs()
                val dir = home.resolve(System.nanoTime().toString())
                ensureActive()
                java.nio.file.Files.move(part.toPath(), dir.toPath())
                dir.resolve(copy.name)
            } finally { discard(part, true) }
        }
        if (!still() || inside !== search) return@work
        if (Preview.shows(file.name)) { showIncoming(file, file.parentFile, uri.toString()); return@work }
        inside = null
        incoming = file.parentFile
        inspectFile(file, Storage.downloads)
    }

    /** What another app asked to show. Going back from it leads to that app. */
    internal var visiting by mutableStateOf<Viewing?>(null); private set

    /** @param folder with the copy, null when it is the file itself */
    private suspend fun showIncoming(file: File, folder: File?, uri: String?) {
        val still = documents.current()
        incoming = folder
        if (uri != null) documents.origins[file] = uri
        val next = try {
            val around = if (folder != null) listOf(file) else withContext(Dispatchers.IO) {
                file.parentFile?.listFiles().orEmpty().filter { ensureActive(); it.isFile && (hidden || !it.isHidden || it == file) }.sortedWith(compareBy(Storage.natural) { it.name }).ifEmpty { listOf(file) }
            }
            viewOf(file, around, folder, uri)
        } catch (e: Throwable) {
            if (folder != null) withContext(NonCancellable + Dispatchers.IO) { folder.deleteRecursively() }
            throw e
        }
        if (!still()) {
            (next as? Document)?.pages?.close()
            throw CancellationException()
        }
        if (next == null) return
        stopViewing()
        inside = null
        cancelPicking()
        tools.close()
        about = false
        viewing = next
        visiting = next
    }

    private suspend fun viewOf(file: File, around: List<File>, folder: File?, uri: String? = null): Viewing? = when {
        readable(file.name) -> Reading(Shown(file), file, folder, uri = uri)
        playable(file.name) -> playback(Shown(file), file, folder, files = around)
        Preview.isPicture(file.name) -> {
            val pictures = around.filter { Preview.isPicture(it.name) && !it.isDirectory }.ifEmpty { listOf(file) }
            Pictures(pictures.map(::Shown), pictures.indexOf(file).coerceAtLeast(0), folder)
        }
        Preview.isPdf(file.name) -> document(Shown(file), file, folder)
        else -> page(Shown(file), file, folder)
    }

    /** A copy from another app goes away with its page, unless it is kept. */
    internal fun borrowed(item: Shown) = item.file?.startsWith(app.cacheDir) == true
    internal fun keep(item: Shown) {
        val file = item.file ?: return
        val home = Storage.downloads
        work(R.string.saving, into = home) {
            checkPlace(home)
            val part = temporary(home)
            try {
                val target = withContext(Dispatchers.IO) {
                    documents.checkSpace(home, file.length())
                    part.mkdirs()
                    val made = part.resolve("file")
                    file.inputStream().use { input -> made.outputStream().use { output ->
                        val bytes = ByteArray(1 shl 18)
                        while (true) { ensureActive(); val n = input.read(bytes); if (n < 0) break; output.write(bytes, 0, n) }
                    } }
                    Storage.free(home, Storage.safe(file.name)).also { java.nio.file.Files.move(made.toPath(), it.toPath()) }
                }
                media.added(target)
                message = app.getString(R.string.saved, Storage.place(app, target))
            } finally { discard(part, false) }
        }
    }

    /** Files another app shared: an archive opens, the rest is to be compressed. */
    fun receive(uris: List<Uri>) = receive(uris, compress = false)

    internal fun receive(uris: List<Uri>, compress: Boolean) { if (!unfinishedEdit()) takeIn(uris, compress) }

    private fun takeIn(uris: List<Uri>, compress: Boolean) = work(R.string.opening) {
        val (plan, sources) = copyIn(uris, compress)
        creating = null
        cancelPicking()
        if (!compress && sources.size == 1 && installs.review(sources.single()) { open(sources.single(), Storage.downloads, null, null) }) return@work
        if (plan.first != null) load(sources[plan.first], Storage.downloads, null, null)
        else {
            if (plan.missing.isNotEmpty()) error = app.getString(R.string.no_pieces, listed(plan.missing))
            compressShared(sources)
        }
    }

    internal fun compressShared(sources: List<File>) {
        result = null
        creating = NewArchive(sources, Storage.downloads, sources.singleOrNull()?.nameWithoutExtension ?: app.getString(R.string.files))
    }

    /** Each delivery has its own folder, including when it arrived while another archive was open. */
    internal fun shared(source: File): List<File> {
        val folder = source.parentFile ?: return emptyList()
        return if (folder.parentFile == received) folder.listFiles().orEmpty().toList() else emptyList()
    }

    private suspend fun Panel.copyIn(uris: List<Uri>, compress: Boolean = false): Pair<Storage.Delivery, List<File>> {
        inside?.finish()
        inside = null
        val folder = received.resolve(System.nanoTime().toString())
        incoming = folder
        return withContext(Dispatchers.IO) { Storage.copyShared(app, uris, folder, compress) }
    }

    /** Copies of what other apps gave may be big: they go as soon as nothing on screen needs them. */
    private fun tidy() {
        if (busy != null) return
        val archives = panels.both.flatMap { generateSequence(it.archive) { open -> open.outer }.toList() }
        val needed = (archives.map { it.source } + creating?.sources.orEmpty()).mapNotNull { it.parentFile }.toSet() + listOfNotNull(incoming, viewing?.folder, documents.book?.dir) + panels.both.flatMap { it.copies } + sharedTracks
        val tars = archives.map { it.content.file.parentFile }.toSet()
        // Files taken out to be looked at, maybe from under a password, go with the archive they came from.
        val left = received.listFiles().orEmpty().toList() + opened.listFiles().orEmpty().toList()
        val unneeded = left.filterNot(installs::holds)
        val unused = app.cacheDir.resolve("tar").listFiles().orEmpty().filter { it.name != "search" && it !in tars }
        viewModelScope.launch(Dispatchers.IO) { (unneeded + unused).forEach { if (it !in needed) it.deleteRecursively() } }
    }

    private fun Panel.open(source: File, home: File, password: String?, encoding: NameEncoding?, outer: OpenArchive? = null): Unit =
        work(R.string.opening, panel = this) {
            if (source.parentFile?.parentFile == received) incoming = source.parentFile
            load(source, home, password, encoding, outer)
        }

    private suspend fun Panel.load(source: File, home: File, password: String?, encoding: NameEncoding?, outer: OpenArchive? = null, saved: Map<String, String>? = null) {
        val at = folder
        val previous = archive
        try {
            // With an encoding picked by hand the names come ready, and the raw one is known from before.
            val known = archive?.takeIf { it.source == source }?.content?.samples.orEmpty()
            // One password is often for both, and asking for it again would only annoy.
            val spare = outer?.let { parent ->
                innerPaths[source]?.let { nested.get(parent.source, it) } ?: parent.content.password
            }.takeIf { password == null }
            val (read, guessed) = try {
                archiver.open(source, password, encoding).let { if (spare != null && it.entries.any { entry -> entry.encrypted }) it.copy(password = spare) to true else it to false }
            } catch (e: PasswordNeeded) {
                try { archiver.open(source, spare ?: throw e, encoding) to false } catch (_: PasswordNeeded) { throw e }
            } catch (e: ArchiveError) {
                if (source.extension == "001") throw ArchiveError(app.getString(R.string.pieces_together, describe(e))) else throw e
            }
            if (folder != at || archive !== previous) return
            val content = if (read.samples.isEmpty() && read.encoding != null) read.copy(samples = known) else read
            stopViewing()
            lists.keys.removeAll { it.startsWith("$source/") }
            flat = false
            if (outer == null && archive?.source != source) { forget() }
            revision = null
            archive = OpenArchive(source, home, content, path = saved?.get("path").orEmpty(), outer = outer, finding = saved?.get("find"), guessed = guessed)
            result = null
            cancelPicking()
            dropSelection()
            // The destination can be revisited, but a pending extraction must never run.
            if (saved != null) {
                val at = saved["picker"]
                if (at != null) pickIn(File(at))
                position(saved, if (at == null) archive!!.listKey else "picker/$at")
            }
            if (content.damaged) message = app.getString(R.string.damaged)
        } catch (e: PasswordNeeded) {
            if (saved != null) throw e
            if (folder != at || archive !== previous) return
            askPassword = question(e.wrong, source.name) { open(source, home, it, encoding, outer) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (folder == at && archive === previous) problem = Problem(describe(e), source.name)
        } catch (e: OutOfMemoryError) {
            if (folder == at && archive === previous) problem = Problem(describe(e), source.name)
        }
    }

    fun chooseEncoding(encoding: NameEncoding) {
        archive?.let { active.open(it.source, it.home, it.content.password, encoding, it.outer) }
    }

    /** @param around what is on screen with it: pictures can be leafed through */
    fun openEntry(entry: Entry, around: List<Entry> = emptyList()) = when {
        entry.isFolder -> goTo(entry.path)
        active.revision != null -> toggle(entry.path)
        Preview.isSum(entry.path) -> offerCheck(Shown(entry))
        Preview.isPicture(entry.path) -> look(entry) { folder ->
            val pictures = around.filter { !it.isFolder && Preview.isPicture(it.path) }.ifEmpty { listOf(entry) }
            Pictures(pictures.map(::Shown), pictures.indexOfFirst { it.path == entry.path }.coerceAtLeast(0), folder)
        }
        playable(entry.path) -> look(entry) { folder -> playback(Shown(entry), taken.getValue(entry.path), folder, entries = around) }
        readable(entry.path) -> look(entry) { folder -> Reading(Shown(entry), taken.getValue(entry.path), folder, archive) }
        Preview.isPdf(entry.path) -> look(entry) { folder -> document(Shown(entry), taken.getValue(entry.path), folder) }
        Preview.isText(entry.path) -> textEntry(entry)
        else -> openOutside(entry)
    }

    private fun textEntry(entry: Entry) = look(entry) { folder -> page(Shown(entry), taken.getValue(entry.path), folder) }

    private suspend fun page(item: Shown, file: File, folder: File?, end: Boolean = false, encoding: NameEncoding? = null): Page {
        val (size, bytes) = withContext(Dispatchers.IO) { file.length() to Preview.bytes(file, end, if (Preview.isTable(item.name)) 16 shl 20 else Preview.TEXT.toInt()) }
        return Page(item, file, size, end, bytes, withContext(Dispatchers.Default) { Preview.text(bytes, phoneLanguages(), encoding) }, folder)
    }

    /** The other end of a text too long to show whole, in the encoding it is being read in. */
    fun readFrom(end: Boolean) {
        val page = viewing as? Page ?: return
        viewModelScope.launch {
            val other = try { page(page.item, page.file, page.folder, end, page.text.encoding) } catch (e: java.io.IOException) { error = describe(e); return@launch }
            if (viewing === page) viewing = other
        }
    }

    fun copyText(cell: String? = null) {
        val view = viewing
        val text = cell ?: (view as? Page)?.text?.whole ?: return
        val name = when (view) {
            is Reading -> view.item.name
            is Page -> view.item.name
            else -> return
        }
        // What goes between apps has to fit into a megabyte, all together.
        if (text.length > CLIP) { message = app.getString(R.string.too_long); return }
        app.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(name, text))
        message = app.getString(R.string.text_copied)
    }

    /** A new file beside the old one, or beside the archive. */
    fun saveUtf8() {
        val page = viewing as? Page ?: return
        if (page.text.broken) { message = app.getString(R.string.text_broken); return }
        val home = if (page.item.entry != null) archive?.home else if (borrowed(page.item)) Storage.downloads else page.file.parentFile
        if (home == null) return
        work(R.string.saving, into = home) {
            checkPlace(home)
            val part = temporary(home)
            try {
                val target = withContext(Dispatchers.IO) {
                    part.mkdirs()
                    val name = Storage.safe(page.item.name)
                    val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
                    val made = part.resolve("text").apply { writeBytes(Preview.toUtf8(name, page.text.whole)) }
                    Storage.free(home, name.take(dot) + " (UTF-8)" + name.drop(dot)).also { checkDestination(it); check(made.renameTo(it)) { app.getString(R.string.no_place) } }
                }
                media.added(target)
                message = app.getString(R.string.saved, Storage.place(app, target))
            } finally { discard(part, false) }
        }
    }

    private suspend fun document(item: Shown, file: File, folder: File?): Document? {
        val panel = active
        val key = panel.listKey
        val open = archive
        val view = withContext(Dispatchers.IO) { documents.read(item, file, folder, open) }
        if (active !== panel || key != panel.listKey || open !== archive) { view?.pages?.close(); throw CancellationException() }
        if (view != null) return view
        if (!show(file)) message = app.getString(R.string.no_app)
        return null
    }

    /** A file of the phone. It is shown from where it lies and is never touched. */
    private fun look(file: File, around: List<File>) {
        if (readable(file.name)) { viewing = Reading(Shown(file), file, null); return }
        val panel = active
        val same = panel.sameList()
        val done = result
        val compare = comparison
        fun current() = active === panel && same() && result === done && comparison === compare
        if (playable(file.name)) {
            viewModelScope.launch {
                val next = playback(Shown(file), file, null, files = around)
                if (current() && viewing == null) viewing = next
            }
        } else if (Preview.isPicture(file.name)) {
            viewModelScope.launch {
                val pictures = withContext(Dispatchers.IO) {
                    around.filter { ensureActive(); Preview.isPicture(it.name) && !it.isDirectory }.ifEmpty { listOf(file) }
                }
                if (current() && (archive == null || done != null || compare != null))
                    viewing = Pictures(pictures.map(::Shown), pictures.indexOf(file).coerceAtLeast(0), null)
            }
        } else {
            work(R.string.opening) {
                val next = if (Preview.isPdf(file.name)) document(Shown(file), file, null) else page(Shown(file), file, null)
                if (current()) viewing = next
                else if (next is Document) next.pages.close()
            }
        }
    }

    /** Files taken out for [viewing], by their place in the archive. */
    private var taken = LinkedHashMap<String, File>()
    private val taking = Mutex()

    private fun look(entry: Entry, show: suspend (File) -> Viewing?) = active.look(entry, archive?.content?.password, show)

    private fun Panel.look(entry: Entry, password: String?, show: suspend (File) -> Viewing?) {
        val open = archive ?: return
        if (entry.encrypted && password == null) { askPassword = question(false) { look(entry, it, show) }; return }
        work(R.string.opening, { look(entry, it, show) }, panel = this) {
            val still = documents.current()
            val content = open.content.copy(password = password)
            val folder = opened.resolve(System.nanoTime().toString()).also { copies += it }
            try {
                val file = take(content, entry, folder) ?: throw ArchiveError(app.getString(R.string.no_file))
                if (!still()) throw CancellationException()
                taken = linkedMapOf(entry.path to file)
                archive = open.copy(content = content)
                val current = documents.current()
                val next = show(folder)
                if (!current()) { if (next is Document) next.pages.close(); throw CancellationException() }
                viewing = next
            } catch (e: Throwable) {
                withContext(NonCancellable + Dispatchers.IO) { folder.deleteRecursively() }
                throw e
            }
        }
    }

    internal suspend fun take(content: Archive, entry: Entry, folder: File): File? {
        val target = folder.resolve(System.nanoTime().toString())
        if (entry.size != null && playable(entry.path)) {
            val free = withContext(Dispatchers.IO) { app.cacheDir.usableSpace }
            if (entry.size > free) throw ArchiveError(words(R.string.no_space, Storage.size(app, entry.size), Storage.size(app, free)))
        }
        try {
            archiver.extract(content, target, listOf(entry.path), progress = ::advance)
        } catch (e: ArchiveError) {
            if (withContext(Dispatchers.IO) { target.walk().none { it.isFile } }) throw e
            message = app.getString(R.string.extracted_partly, e.message)
        }
        return withContext(Dispatchers.IO) { target.walk().firstOrNull { it.isFile } }
    }

    /** The next picture. One at a time: leafing fast must not start ten programs. */
    suspend fun picture(item: Shown, folder: File?): File? = item.file ?: taking.withLock {
        val entry = item.entry ?: return null
        if (folder == null) return null
        val open = archive ?: return null
        // Closed while this one waited for its turn.
        if (viewing?.folder != folder) return null
        taken[entry.path] ?: try {
            // A few hundred photos are not to fill the phone.
            while (taken.size > 1 && withContext(Dispatchers.IO) { taken.values.sumOf { it.length() } } > KEPT) taken.remove(taken.keys.first())?.delete()
            take(open.content, entry, folder)?.also { taken[entry.path] = it }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
    }

    /** Puts what is on show next to the archive, and stays where it is: there may be more to take. */
    fun extractShown(entry: Entry) {
        val open = archive ?: return
        work(R.string.extracting, into = open.home) {
            val out = unpack(open, listOf(entry.path), ::advance)
            if (out.note != null) error = out.note else message = app.getString(R.string.saved, Storage.place(app, out.files.single()))
        }
    }

    /** The copy stays after its page is closed, for as long as the other app may read it. */
    private fun lend(item: Shown) {
        val folder = viewing?.folder ?: return
        if (borrowed(item) && sharedTracks.add(folder)) rememberShares()
    }

    fun shareShown(item: Shown) {
        item.file?.takeUnless { borrowed(item) && playable(item.name) }?.let { lend(item); shareSelected(listOf(it)); return }
        if (playable(item.name)) {
            // The archive at this path may no longer be the one we played.
            val view = viewing as? Playback ?: return
            val file = view.share(item) ?: return
            if (view.folder != null && sharedTracks.add(view.folder)) rememberShares()
            shareSelected(listOf(file))
            return
        }
        val (open, entry) = (archive ?: return) to (item.entry ?: return)
        val shown = viewing
        work(R.string.opening) {
            val file = take(open.content, entry, opened.resolve(System.nanoTime().toString()).also { copies += it })
            if (active === this && archive === open && viewing === shown) send(listOf(file ?: throw ArchiveError(words(R.string.no_file))))
        }
    }

    fun readAs(encoding: NameEncoding) {
        val page = viewing as? Page ?: return
        viewModelScope.launch {
            val text = withContext(Dispatchers.Default) { Preview.text(page.bytes, emptyList(), encoding) }
            if (viewing === page) viewing = Page(page.item, page.file, page.size, page.end, page.bytes, text, page.folder)
        }
    }

    private fun stopViewing() {
        documents.leave()
        val closed = viewing ?: return
        viewing = null
        visiting = null
        painting = null
        if (closed is Playback && (closed.folder != null || closed.video || !Sound.playing)) Sound.stop(closed)
        if (closed is Pictures && archive == null && result == null && comparison == null)
            selected = visibleSelection(selected, active.search?.info ?: active.page.info, choosing)
        if (closed is Document) viewModelScope.launch { closed.pages.close() }
        val folder = closed.folder ?: return
        // A recipient may still be reading after the player and the archive close.
        if (folder in sharedTracks) {
            val last = (closed as? Playback)?.source
            viewModelScope.launch {
                if (last != null && last !in closed.shared) withContext(Dispatchers.IO) { last.delete() }
                // Nobody was chosen, or the one who was has finished.
                if (!stillShared(folder)) {
                    sharedTracks -= folder
                    rememberShares()
                    withContext(Dispatchers.IO) { folder.deleteRecursively() }
                }
            }
            return
        }
        // After the picture on its way, or it would come out into a folder already deleted.
        viewModelScope.launch { taking.withLock { withContext(Dispatchers.IO) { folder.deleteRecursively() } } }
    }

    fun openOutside(item: Shown) {
        item.entry?.let { openOutside(it); return }
        lend(item)
        if (item.file?.let(::show) == false) message = app.getString(R.string.no_app)
    }

    /** Takes one file out into the cache and lets the app that knows it show it. */
    fun openOutside(entry: Entry, password: String? = archive?.content?.password) = active.openOutsideHere(entry, password)

    private fun Panel.openOutsideHere(entry: Entry, password: String?) {
        val open = archive ?: return
        if (entry.encrypted && password == null) { askPassword = question(false) { openOutsideHere(entry, it) }; return }
        work(R.string.opening, { openOutsideHere(entry, it) }, panel = this) {
            val content = open.content.copy(password = password)
            val file = take(content, entry, opened.resolve(System.nanoTime().toString()).also { copies += it })
            archive = open.copy(content = content)
            when {
                file == null -> error = app.getString(R.string.no_file)
                installs.review(file) { innerPaths[file] = entry.path; open(file, open.home, null, null, archive) } -> {}
                Storage.isArchive(file.name) && !readable(file.name) -> { innerPaths[file] = entry.path; load(file, open.home, null, null, archive) }
                !show(file) -> message = app.getString(R.string.no_app)
            }
        }
    }

    /** @return false when no app on the phone knows such files. */
    private fun show(file: File): Boolean = if (file.appFile()) false else try {
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(Storage.shareable(app, file), Storage.mime(file.name))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val target = if (Preview.shows(file.name)) Intent.createChooser(intent, null).putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS,
            arrayOf(android.content.ComponentName(app, MainActivity::class.java))) else intent
        app.startActivity(target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: ActivityNotFoundException) { false }

    /** Everything between this one and the nearest picked above it, or below. */
    fun pickUpTo(path: String, shown: List<String>) {
        val at = shown.indexOf(path)
        val from = (at downTo 0).firstOrNull { shown[it] in selected } ?: (at until shown.size).firstOrNull { shown[it] in selected } ?: at
        pick(shown.subList(minOf(at, from), maxOf(at, from) + 1))
    }

    /** A long press: the first one picks, the next ones pick all that is between. A tap on what is picked lets it go. */
    fun hold(path: String, shown: List<String>) = if (selected.isEmpty() || path in selected) toggle(path) else pickUpTo(path, shown)

    /** All that is on screen and was not picked. What is picked elsewhere stays. */
    fun invert(shown: List<String>) {
        val rest = shown.filterNot(::isPicked)
        selected -= shown.toSet()
        pick(rest)
    }

    fun isPicked(path: String) = active.isPicked(path)
    /** A folder is picked with all that is inside, so nothing in it is ever picked twice. */
    fun toggle(path: String) = when {
        path in selected -> selected -= path
        isPicked(path) -> message = app.getString(R.string.picked_inside)
        else -> pick(listOf(path))
    }
    fun pick(paths: List<String>) {
        val new = paths.filterNot(::isPicked).toSet()
        selected = selected.filterNot { it.within(new) }.toSet() + new.filterNot { it.substringBeforeLast('/', "").within(new) }
    }
    fun dropPicked() = active.dropSelection()

    /** @return false when there is nothing left to go back from. */
    fun back(split: Boolean = false): Boolean {
        val open = archive
        val at = folder
        val picking = picker
        when {
            documents.book != null -> documents.back()
            painting != null -> painting?.let { if (it.changed) it.leaving = true else dropPainting() }
            about -> about = false
            viewing == null && sums != null -> { sums = null; checked = null }
            viewing == null && comparison != null -> { val old = comparison; comparison = null; old?.stop() }
            adding != null && at == root && actions.search == null -> cancelAdding()
            tools.open != null -> tools.back()
            inside != null && open == null && result == null && viewing == null && picking == null -> { inside?.stop(); inside = null; lists.remove("inside") }
            viewing == null && result == null && picking == null && active.selecting -> dropPicked()
            viewing == null && result == null && archive == null && picker == null && folder != null && actions.back() -> {}
            picking != null -> up(picking.folder)?.let(::pickIn) ?: cancelPicking()
            viewing != null -> stopViewing()
            result != null -> { result = null; refresh() }
            active.revision != null && selected.isEmpty() && open?.finding == null && open?.path.isNullOrEmpty() -> leaveRevision()
            active.revision == null && open != null && open.outer == null && inside?.hit != null && open.finding == null && open.path == inside?.hit?.substringBeforeLast('/', "") &&
                (selected.isEmpty() || selected.singleOrNull() == inside?.hit) -> { selected = emptySet(); revealed = null; active.leave(open); tidy() }
            // On the way through folders the choice is not to be lost.
            selected.isNotEmpty() && (!choosing || at == root) -> dropPicked()
            open?.finding != null -> find(null)
            open != null && open.path.isNotEmpty() -> goTo(open.path.substringBeforeLast('/', ""))
            open != null -> { active.leave(open); refresh(); tidy() }
            at == root -> { panels.backFromRoot(split); refresh() }
            at != null -> browse(up(at) ?: root, choosing)
            else -> return false
        }
        return true
    }

    internal fun upLevel(split: Boolean) {
        val open = archive
        val at = folder
        when {
            open != null && open.path.isNotEmpty() -> goTo(open.path.substringBeforeLast('/', ""))
            active.revision != null -> back(split)
            open?.outer != null -> goOut(open.outer)
            open != null -> { dropPicked(); find(null); back(split) }
            at != null -> {
                val parent = up(at)
                if (parent != null) browse(parent, choosing)
                else { dropPicked(); actions.endSearch(); back(split) }
            }
        }
    }

    internal fun across(transfer: Transfer, copy: Boolean) {
        if (transfer.from !== active || actions.carried != null) return
        if (transfer.from.revision != null) return
        if (panels.other.accepts(transfer)) {
            if (copy) addAcross(transfer, panels.other)
            return
        }
        val into = panels.other.destination(transfer) ?: return
        if (transfer.archive == null) actions.put(transfer.files, into, copy, active)
        else if (copy) unpackInto(transfer, into)
    }

    /** What to look for in the open archive, null to stop. */
    fun find(text: String?) { if (archive?.finding != text) dropPicked(); archive = archive?.copy(finding = text) }

    /** Back to an archive this one was found in. */
    fun goOut(to: OpenArchive) {
        if (active.revision != null) { leaveRevision(); return }
        generateSequence(archive) { it.outer }.takeWhile { it !== to }.forEach(active::leave)
        selected = emptySet(); refresh(); tidy()
    }

    /** To a folder further up in the same archive. */
    fun goTo(path: String) {
        archive?.let { if (!it.path.startsWith("$path/") && path.isNotEmpty()) lists.remove("${it.source}/$path") }
        revealed = archive?.path?.takeIf { it.isNotEmpty() && it.substringBeforeLast('/', "") == path }?.let(::File)
        archive = archive?.copy(path = path, finding = null)
        selected = emptySet()
    }

    // --- changed copies

    internal fun revise() {
        val open = archive ?: return
        work(R.string.opening) {
            val next = withContext(Dispatchers.IO) {
                if (Storage.isSplit(open.source)) throw Revision.Refused(Revision.Reason.Split)
                Revision(open.content).also {
                    it.reason?.let { reason -> throw Revision.Refused(reason) }
                    it.counts
                }
            }
            if (archive === open) { revision = next; dropSelection() }
        }
    }

    internal fun leaveRevision() {
        if (active.revision?.counts?.keys?.any { it != Revision.State.Same } == true) dropping = true else dropRevision()
    }

    internal fun dropRevision() {
        dropping = false
        active.revision = null
        dropPicked()
        goTo("")
    }

    internal fun chooseAdd() {
        if (active.revision == null) return
        adding = Panel().apply { choosing = true; folder = root; refreshPage() }
    }

    internal fun cancelAdding() {
        adding?.apply { endSearch(); refreshing?.cancel(); weighing?.cancel() }
        adding = null
    }

    internal fun addSelected() {
        val chooser = adding ?: return
        val target = panels.active
        val open = target.archive ?: return
        val before = target.revision ?: return
        val paths = chooser.selected
        if (paths.isEmpty()) return
        work(R.string.opening, panel = target) {
            target.applyEdit(before, open, paths.map(::File))
            if (adding === chooser && archive === open && revision !== before) cancelAdding()
        }
    }

    internal fun addShared(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val open = archive ?: return
        val before = active.revision ?: return
        work(R.string.opening) {
            val files = copyIn(uris, compress = true).second
            if (archive !== open || revision !== before) return@work
            incoming?.let(copies::add)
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
        work(R.string.opening, { addAcross(transfer, target, it) }, source) {
            val other = transfer.archive
            val files = if (other == null) transfer.files else {
                val cache = opened.resolve(System.nanoTime().toString())
                target.copies += cache
                archiver.extract(other.content.copy(password = password), cache, transfer.paths, progress = ::advance)
                withContext(Dispatchers.IO) { extractedRoots(cache, transfer.paths) }
            }
            if (target.archive !== open || target.revision !== before || archive !== other || folder != at) return@work
            if (files.isEmpty()) throw ArchiveError(words(R.string.no_output))
            target.applyEdit(before, open, files)
            if (target.archive === open && archive === other && folder == at && selected == picked) dropSelection()
        }
    }

    internal fun pasteIntoCopy() {
        val open = archive ?: return
        val change = active.revision ?: return
        val pending = actions.carried?.takeIf { it.copy } ?: return
        work(R.string.opening) {
            applyEdit(change, open, pending.files)
            if (archive === open && revision !== change && actions.carried === pending) actions.dropCarried()
        }
    }

    internal fun edit(restore: Boolean) {
        val open = archive ?: return
        val before = active.revision ?: return
        work(R.string.opening) { applyEdit(before, open, emptyList(), restore) }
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
        val open = archive ?: return
        creating = NewArchive(emptyList(), open.home, words(R.string.changed_name, open.source.nameWithoutExtension), revising = true)
    }

    private fun saveCopy(new: NewArchive) {
        val open = archive ?: return
        val change = active.revision ?: return
        val target = new.home.resolve(new.title)
        work(R.string.saving, into = new.home) {
            checkPlace(new.home)
            withContext(Dispatchers.IO) {
                if (target.exists()) throw ArchiveError(words(R.string.exists))
                val need = change.rows.sumOf {
                    ensureActive()
                    when (it.state) {
                        Revision.State.Same -> it.entry.packed ?: it.entry.size ?: 0L
                        Revision.State.Removed -> 0L
                        else -> it.entry.size ?: 0L
                    }
                }
                val free = new.home.usableSpace
                if (need > free) throw ArchiveError(words(R.string.no_space, Storage.size(app, need), Storage.size(app, free)))
                val part = temporary(new.home)
                try {
                    if (!part.mkdir()) throw ArchiveError(words(R.string.no_place))
                    val copy = part.resolve("copy.zip")
                    archiver.revise(change, copy, ::advance)
                    ensureActive()
                    if (archive !== open || revision !== change || creating !== new) return@withContext
                    java.nio.file.Files.move(copy.toPath(), target.toPath())
                    media.added(target)
                } finally { discard(part, false) }
            }
            if (archive !== open || revision !== change || creating !== new) return@work
            creating = null
            revision = null
            archive = open.copy(path = "", finding = null)
            dropSelection()
            result = Result(target, listOf(target), true, null, emptyList())
        }
    }

    // --- checksums

    internal fun makeSums() {
        val at = folder ?: return
        val picked = selected
        val files = picked.map(::File)
        val home = files.firstOrNull()?.parentFile?.takeIf { parent -> files.all { it.parentFile == parent } } ?: at
        val name = files.singleOrNull()?.name ?: title(home)
        work(R.string.saving, into = home) {
            val target = withContext(Dispatchers.IO) {
                val total = files.sumOf { ensureActive(); it.length() }
                val part = temporary(home)
                var done = false
                try {
                    Sums.write(part, files, home) {
                        if (total > 0) advance(Step((it * 100 / total).toInt(), it, total))
                    }
                    ensureActive()
                    val out = Storage.free(home, "$name.sha256").also(::checkDestination)
                    java.nio.file.Files.move(part.toPath(), out.toPath())
                    done = true
                    media.added(out)
                    out
                } finally { discard(part, done) }
            }
            if (folder == at && archive == null && selected == picked) {
                dropSelection()
                message = words(R.string.saved, Storage.place(app, target))
            }
        }
    }

    private fun offerCheck(item: Shown) { checked = null; sums = item }

    internal fun checkFiles(item: Shown, password: String? = archive?.content?.password) {
        if (sums !== item) return
        val at = folder
        val open = archive
        work(R.string.testing, if (item.entry == null) null else ({ checkFiles(item, it) })) {
            val lines = withContext(Dispatchers.IO) {
                val disk = item.file
                if (disk != null) Sums.check(disk).problemsFirst()
                else {
                    val content = checkNotNull(open).content.copy(password = password)
                    val part = temporary()
                    try {
                        if (!part.mkdir()) throw ArchiveError(words(R.string.no_place))
                        val path = item.key
                        archiver.extract(content, part, listOf(path), progress = ::advance)
                        val file = child(part, path)
                        if (!java.nio.file.Files.isRegularFile(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) throw ArchiveError(words(R.string.no_file))
                        // In the empty folder, missing files are exactly the safe names to look for.
                        val first = Sums.check(file)
                        val wanted = checksumEntries(content.entries, path, first)
                        if (wanted.isEmpty()) first.problemsFirst() else {
                            val need = wanted.sumOf { ensureActive(); it.size ?: 0L }
                            val free = part.usableSpace
                            if (need > free) throw ArchiveError(words(R.string.no_space, Storage.size(app, need), Storage.size(app, free)))
                            archiver.extract(content, part, wanted.map { ensureActive(); it.path }, progress = ::advance)
                            Sums.check(file).problemsFirst()
                        }
                    } finally { discard(part, false) }
                }
            }
            if (at == folder && archive === open && sums === item) checked = lines
        }
    }

    internal fun openCompared(file: File) {
        if (Preview.isSum(file.name)) offerCheck(Shown(file))
        else if (Preview.shows(file.name)) look(file, listOf(file))
        else if (!show(file)) message = words(R.string.no_app)
    }

    internal fun asText(item: Shown) {
        if (checked == null) sums = null
        if (item.entry != null) textEntry(item.entry)
        else item.file?.let { look(it, listOf(it)) }
    }

    // --- testing and renewing

    /** Reads all of the archive and writes nothing. */
    fun test(password: String? = archive?.content?.password) = active.testHere(password)

    private fun Panel.testHere(password: String?) {
        val open = archive ?: return
        if (password == null && open.content.entries.any { it.encrypted }) { askPassword = question(false) { testHere(it) }; return }
        work(R.string.testing, { testHere(it) }, panel = this) {
            val content = open.content.copy(password = password)
            checkArchive(open.source, content)
            archive = open.copy(content = content)
        }
    }

    internal fun checkCreated() {
        val done = result ?: return
        val file = checkSource(done) ?: return
        work(R.string.testing, into = file.parentFile) { checkArchive(file, archiver.open(file, done.password)) }
    }

    private suspend fun checkArchive(source: File, content: Archive) {
        val problems = (if (content.damaged) listOf(app.getString(R.string.list_damaged)) else emptyList()) + archiver.test(content, ::advance) +
            if (withContext(Dispatchers.IO) { Storage.mayMissPieces(source) }) listOf(app.getString(R.string.pieces)) else emptyList()
        tested = Tested(source.name, problems, problems.isEmpty() && !withContext(Dispatchers.IO) { archiver.hasSums(content) })
    }

    /** Old archives do not say what their names are written in, and other phones and computers show nonsense. */
    fun askRenew() {
        val open = archive ?: return
        val files = open.content.files(emptyList())
        val telling = files.map { it.path }.filter { path -> path.any { it.code > 127 } }.ifEmpty { files.map { it.path } }
        renewal = Renewal(renewed(open), telling.take(5), files.size - minOf(5, telling.size), files.any { it.encrypted })
    }

    fun renew(password: String? = archive?.content?.password) = active.renewHere(password)

    private fun Panel.renewHere(password: String?) {
        renewal = null
        val open = archive ?: return
        val files = open.content.files(emptyList())
        val locked = files.any { it.encrypted }
        if (locked && password == null) { askPassword = question(false) { renewHere(it) }; return }
        work(R.string.renewing, { renewHere(it) }, panel = this) {
            val content = open.content.copy(password = password)
            if (content.damaged || files.isEmpty()) throw ArchiveError(app.getString(R.string.not_renewed, app.getString(R.string.list_damaged)))
            if (withContext(Dispatchers.IO) { Storage.mayMissPieces(open.source) }) throw ArchiveError(app.getString(R.string.not_renewed, app.getString(R.string.pieces)))
            checkPlace(open.home)
            // The files and the archive are there side by side, and the archive may come out no smaller than they are.
            val need = files.sumOf { it.size ?: 0 } * 2
            val free = withContext(Dispatchers.IO) { open.home.usableSpace }
            if (need > free) throw ArchiveError(app.getString(R.string.no_space, Storage.size(app, need), Storage.size(app, free)))
            val part = temporary(open.home)
            try {
                val inside = part.resolve("files")
                withContext(Dispatchers.IO) { inside.mkdirs() }
                try {
                    archiver.extract(content, inside, emptyList()) { advance(Step(it.percent / 2)) }
                } catch (e: ArchiveError) {
                    checkPlace(open.home)
                    // Half an archive under a good name would pass for the whole one.
                    throw ArchiveError(app.getString(R.string.not_renewed, if (e.onlyLinks) app.getString(R.string.no_links) else describe(e)))
                }
                val made = part.resolve("new.zip")
                val target = withContext(Dispatchers.IO) {
                    val missing = files.size - inside.walk().count { it.isFile }
                    if (missing != 0) throw ArchiveError(app.getString(R.string.not_renewed, app.getString(R.string.missing, missing)))
                    archiver.create(made, inside.listFiles().orEmpty().sortedWith(compareBy(Storage.natural) { it.name }), 5, password.takeIf { locked }) { advance(Step(50 + it.percent / 2)) }
                    renewed(open).also { checkDestination(it); check(made.renameTo(it)) { app.getString(R.string.no_place) } }
                }
                archive = open.copy(content = content)
                media.added(target)
                result = Result(target, listOf(target), created = true, note = app.getString(R.string.renewed), archives = emptyList()).also { it.password = password.takeIf { locked } }
            } finally {
                // The files taken out are left in any case.
                discard(part, false)
            }
        }
    }

    private fun renewed(open: OpenArchive) = Storage.free(open.home, open.source.name.replace(Regex("""(\.tar)?\.[^.]{1,5}$"""), "").ifEmpty { "archive" } + " (UTF-8).zip")

    // --- extracting

    /** All the files into one folder, without the folders they were in. */
    var flat get() = active.flat
        set(value) { active.flat = value }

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
        val title = open.source.name.replace(Regex("""(\.tar)?\.[^.]{1,5}$"""), "").ifEmpty { "archive" }
        return Storage.free(open.home, single ?: title, folder = true)
    }

    /** The only folder picked goes by itself, without the ones it is in. */
    private fun loneFolder(content: Archive, picked: Collection<String>): String? =
        picked.singleOrNull()?.takeIf { path -> content.entries.none { it.path == path && !it.isFolder } }

    /** One file needs no folder around it: договор.pdf.zip, dump.sql.gz, or the only one picked. */
    private fun lone(content: Archive, picked: Collection<String>): Entry? =
        if (picked.isEmpty()) content.entries.singleOrNull()?.takeIf { !it.isFolder && '/' !in it.path }
        else picked.singleOrNull()?.let { path -> content.entries.filter { it.path == path }.singleOrNull()?.takeIf { !it.isFolder } }

    internal var readingPicker by mutableStateOf(false); private set
    private var pickingJob: Job? = null
    fun pickIn(at: File) {
        pickingJob?.cancel()
        if (picker?.folder?.startsWith(at) != true && !(at == root && picker != null)) lists.remove("picker/$at")
        // The folder on screen stays until the next one is read.
        if (picker == null) picker = Picker(at, emptyList())
        readingPicker = true
        pickingJob = viewModelScope.launch {
            val folders = try {
                withContext(Dispatchers.IO) { at.listFiles()?.filter { ensureActive(); FileActions.visible(it.name, hidden) && it.isDirectory }?.sortedBy { it.name.lowercase() } }
            } catch (_: SecurityException) { null }
            if (folders == null) { cancelPicking(); error = app.getString(R.string.no_place); return@launch }
            picker = Picker(at, (if (at == root) cards.map { it.folder } else emptyList()) + folders)
            readingPicker = false
        }
    }
    private var pending: Extraction? = null
    internal val extractHere get() = pending != null
    internal fun pickFolder(take: Extraction?) {
        pending = take
        (creating?.home ?: archive?.home)?.let { pickIn(it.takeIf(::ours) ?: root) }
    }
    fun cancelPicking() { pickingJob?.cancel(); readingPicker = false; picker = null; pending = null }
    fun newFolder(name: String) {
        actions.make(name, directory = true, picker = picker ?: return)?.let { error = it }
    }
    /** The folder is chosen: for the new archive, or for the files of the open one. */
    fun placeHere() {
        val home = picker?.folder ?: return
        val take = pending
        cancelPicking()
        creating?.let { creating = it.copy(home = home); return }
        archive = archive?.copy(home = home)
        if (take != null) extract(take)
    }

    /** @param paths null for what is picked or on screen, empty for everything */
    fun extract(password: String? = archive?.content?.password, paths: List<String>? = null) {
        val open = archive ?: return
        val take = if (paths == null) open.extraction(selected, null, flat) ?: return else Extraction(paths, false, false)
        extract(take, password)
    }

    internal fun extract(take: Extraction, password: String? = archive?.content?.password) = active.extractHere(take, password)

    internal fun unpackInto(transfer: Transfer, into: File) {
        val open = transfer.archive ?: return
        if (transfer.from.archive !== open || transfer.paths.isEmpty()) return
        transfer.from.extractHere(Extraction(transfer.paths, false, false), open.content.password, into)
    }

    private fun Panel.extractHere(take: Extraction, password: String?, into: File? = null) {
        val open = archive ?: return
        work(R.string.extracting, { extractHere(take, it, into) }, panel = this, into = into ?: open.home) {
            if (password == null && withContext(Dispatchers.Default) { open.content.files(take.paths).any { it.encrypted } }) throw PasswordNeeded(false)
            val done = open.copy(content = open.content.copy(password = password))
            val out = unpack(if (into == null) done else done.copy(home = into), take.paths, ::advance, take.flat, direct = into != null)
            archive = done.copy(guessed = false)
            if (into != null) {
                selected -= take.paths.toSet()
                if (out.note != null) error = out.note else message = app.resources.getQuantityString(R.plurals.extracted, out.files.size, out.files.size)
                return@work
            }
            selected = emptySet()
            this.flat = false
            result = Result(out.place, out.files, created = false, note = out.note, archives = listOfNotNull(open.source.takeIf { out.whole }))
        }
    }

    /** All the archives picked in a list, each into a folder of its own. */
    fun extractSelected() = extractAll(selected.map(::File).sortedWith(compareBy(Storage.natural) { it.path }), null)

    /** Only those nothing came out of. What is out already is not touched. */
    fun extractFailed() { result?.let { extractAll(it.failed.map { (file, _) -> file }, it) } }

    /** @param before what came out the last time, when these are the ones that did not */
    private fun extractAll(sources: List<File>, before: Result?) {
        work(R.string.extracting) {
            val out = mutableListOf<Pair<File, Unpacked>>()
            val failed = mutableListOf<Pair<File, String>>()
            val notes = mutableListOf<String>()
            val passwords = mutableListOf<String>()
            for ((i, source) in sources.withIndex()) {
                stage = if (sources.size > 1) i + 1 to sources.size else null
                try {
                    withContext(Dispatchers.IO) { Storage.gaps(source) }.let { if (it.isNotEmpty()) throw ArchiveError(app.getString(R.string.no_pieces, listed(it))) }
                    val done = unlock(source, passwords) {
                        // The sizes of the archives still to come are not known, so there is no whole to show a part of.
                        if (sources.size == 1) advance(it) else advance(Step((i * 100 + it.percent) / sources.size))
                    }
                    out += source to done
                    done.note?.let { notes += "${source.name}: $it" }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failed += source to describe(e)
                } catch (e: OutOfMemoryError) {
                    failed += source to describe(e)
                }
            }
            if (out.isEmpty() && before == null) throw ArchiveError(failed.joinToString("\n\n") { (file, why) -> "${file.name}: $why" })
            dropSelection()
            val total = before?.done?.second ?: sources.size
            val homes = out.map { it.first.parentFile ?: root } + listOfNotNull(before?.place)
            result = Result(
                if (total == 1) out[0].second.place else homes.distinct().singleOrNull() ?: root, before?.files.orEmpty() + out.flatMap { it.second.files }, created = false,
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
            return archiver.inspect(source, password) { content ->
                if (password == null && content.entries.any { it.encrypted }) throw PasswordNeeded(false)
                unpack(OpenArchive(source, source.parentFile ?: root, content), emptyList(), progress)
            }
        }
        for (password in listOf(null) + passwords) try { return attempt(password) } catch (_: PasswordNeeded) {}
        var wrong = false
        while (true) {
            val password = passwordFor(source, wrong) ?: throw ArchiveError(app.getString(R.string.password_skipped))
            try { return attempt(password).also { passwords += password } } catch (_: PasswordNeeded) { wrong = true }
        }
    }

    /** @property whole nothing is missing, so the archive is not needed any more */
    private class Unpacked(val place: File, val files: List<File>, val note: String?, val whole: Boolean)

    private suspend fun unpack(open: OpenArchive, picked: List<String>, progress: (Step) -> Unit, flat: Boolean = false, direct: Boolean = false): Unpacked {
        val content = open.content
        val wanted = withContext(Dispatchers.Default) { content.files(picked) }
        val need = wanted.sumOf { it.size ?: 0 }
        checkPlace(open.home)
        val free = withContext(Dispatchers.IO) { open.home.usableSpace }
        if (need > free) throw ArchiveError(app.getString(R.string.no_space, Storage.size(app, need), Storage.size(app, free)))
        val single = withContext(Dispatchers.Default) { Listing.rootFolder(content.entries) != null }
        val target = withContext(Dispatchers.IO) { destination(open, picked, flat) }
        val parts = temporary(open.home)
        var done = false
        try {
            withContext(Dispatchers.IO) { check(parts.mkdir()) { app.getString(R.string.no_place) } }
            // One bad file is no reason to throw away the good ones.
            val problem = try {
                archiver.extract(content, parts, picked, flat, progress)
                null
            } catch (e: ArchiveError) {
                checkPlace(open.home)
                if (withContext(Dispatchers.IO) { parts.walk().none { it.isFile } }) throw e
                e
            }
            checkPlace(open.home)
            val (place, files) = withContext(Dispatchers.IO) {
                val out = mutableListOf<File>()
                walk(parts, { throw ArchiveError(words(R.string.no_place)) }) { file, info ->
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
                        media.added(to)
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
                    media.added(to)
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
                checkDestination(to)
                check((inner ?: parts).renameTo(to)) { app.getString(R.string.no_place) }
                media.added(to)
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
                else -> app.getString(R.string.extracted_partly, describe(problem))
            }
            return Unpacked(place, files, note, whole = problem == null && missing <= 0 && !content.damaged && ours(open.source) && withContext(Dispatchers.IO) { content.covers(picked) && !Storage.isSplit(open.source) })
        } finally {
            discard(parts, done)
        }
    }

    /** A card can be pulled out at any moment, and everything after that fails with words of no help. */
    internal suspend fun checkPlace(home: File) {
        if (!withContext(NonCancellable + Dispatchers.IO) { home.isDirectory && Environment.getExternalStorageState(home) !in GONE }) throw ArchiveError(app.getString(R.string.no_place))
    }

    internal val privateFolders by lazy { listOf(app.cacheDir, app.filesDir) }
    private fun checkDestination(file: File) = Disk.checkDestination(file, privateFolders)

    /** Remembers unfinished work across restarts. Only what the app keeps for itself ([own]) can go into its private folders. */
    internal suspend fun temporary(home: File? = null, own: Boolean = false): File = withContext(Dispatchers.IO) {
        if (home != null && !own) checkDestination(home)
        (home ?: app.cacheDir).resolve("$TEMPORARY${java.util.UUID.randomUUID()}.part").also { remember(unfinished + it.path) }
    }

    private val unfinished: Set<String> get() = settings.getStringSet(UNFINISHED, null).orEmpty().toSet()
    private fun remember(paths: Set<String>) { settings.edit().putStringSet(UNFINISHED, paths).commit() }

    /** Not in the thread of the screen, and to the end even after a cancel. */
    internal suspend fun discard(temporary: File, done: Boolean) {
        val gone = withContext(NonCancellable + Dispatchers.IO) { val there = temporary.exists(); temporary.deleteRecursively() && there && !temporary.exists() }
        // After a failure, what cannot be seen is on a card that was pulled out, and comes back with it.
        if (done || gone) remember(unfinished - temporary.path)
    }

    /** Removes what broken work has left, also on a card that is back. @param paths as they were before any new work, which is not to be touched */
    private suspend fun sweep(paths: Set<String>) {
        val left = paths.map(::File)
        val swept = withContext(Dispatchers.IO) { left.filter { it.name.startsWith(TEMPORARY) && it.exists() && it.deleteRecursively() } }
        val lost = withContext(Dispatchers.IO) { left.filter { !it.exists() && it.startsWith(root) } }
        if (swept.isNotEmpty() || lost.isNotEmpty()) remember(unfinished - (swept + lost).map { it.path }.toSet())
        if (swept.isNotEmpty()) error = app.getString(R.string.interrupted)
    }

    // --- what to do with the result

    internal fun documentReady(file: File) {
        stopViewing()
        if (archive == null) dropPicked()
        result = Result(file, listOf(file), true, null, emptyList(), document = true)
    }

    fun openPlace() {
        val done = result ?: return
        browse(if (done.created) done.place.parentFile ?: root else done.place)
    }

    fun openResult(file: File) = when {
        Preview.isSum(file.name) -> offerCheck(Shown(file))
        Preview.isSum(file.name) -> offerCheck(Shown(file))
        Preview.shows(file.name) -> look(file, result?.files.orEmpty())
        Storage.isArchive(file.name) -> openArchive(file)
        !show(file) -> message = app.getString(R.string.no_app)
        else -> {}
    }

    fun share() { result?.let { shareSelected(it.files) } }

    /** Folders do not travel between apps, so the button is there for files only. */
    fun shareSelected(files: List<File> = selected.map(::File)) { viewModelScope.launch { send(files) } }

    internal fun shareLimit(count: Int) {
        error = words(R.string.share_limit, app.resources.getQuantityString(R.plurals.files, count, count), SHARED)
    }

    private suspend fun send(files: List<File>) {
        val all = toShare(files)
        if (all.isEmpty()) {
            if (files.isNotEmpty()) shareLimit(files.size)
            return
        }
        val panel = active
        val same = panel.sameList()
        val picked = selected
        val done = result
        val shown = viewing
        val uris = withContext(Dispatchers.IO) {
            all.mapTo(ArrayList()) {
                ensureActive()
                try {
                    if (!it.isFile) return@withContext null
                    Storage.shareable(app, it)
                } catch (_: RuntimeException) { return@withContext null }
            }
        }
        if (active !== panel || !same() || selected != picked || result !== done || viewing !== shown) return
        if (uris == null) { error = words(R.string.share_missing); return }
        if (!fitsShare(uris.map { it.toString() })) { error = words(R.string.share_long); return }
        try {
            val send = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0]).setType(Storage.mime(files[0].name))
            else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris).setType("*/*")
            send.clipData = ClipData.newRawUri("", uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            app.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: Exception) { error = words(R.string.share_failed) }
    }

    internal fun trash(file: File): Trash.Thrown {
        val gone = Trash.put(file, storage(file) ?: throw java.io.IOException("${file.name}: cannot be deleted"))
        media.changed(file, gone.item)
        return gone
    }

    internal fun restore(item: Trash.Thrown) = Trash.restore(item).also(media::added)

    /** The files are out, and the archives may go. For a month they can be brought back. */
    fun throwArchives() {
        val done = result ?: return
        work(R.string.deleting) {
            val gone = mutableListOf<Trash.Thrown>()
            try {
                withContext(Dispatchers.IO) { done.archives.forEach { gone += trash(it) } }
            } catch (e: java.io.IOException) {
                throw ArchiveError(app.getString(R.string.not_thrown, e.message))
            } finally {
                result = done.copy(archives = done.archives.drop(gone.size), thrown = done.thrown + gone)
                // There is nothing to go back to.
                if (gone.isNotEmpty()) { archive = null; forget() }
            }
        }
    }

    fun returnArchives() {
        val done = result ?: return
        work(R.string.restoring) {
            val back = mutableListOf<File>()
            try {
                withContext(Dispatchers.IO) { done.thrown.forEach { back += restore(it) } }
                message = app.getString(R.string.restored, back.size)
            } finally {
                result = done.copy(archives = done.archives + back, thrown = done.thrown.drop(back.size))
            }
        }
    }

    // --- compressing

    /** @param share the new archive goes to another app at once */
    fun compressSelected(share: Boolean = false) {
        val at = folder ?: return
        val sources = selected.map(::File).sortedWith(compareBy(Storage.natural) { it.path })
        if (sources.isEmpty()) { selected = emptySet(); refresh(); return }
        // The storage itself has a number for a name, and files from all over share no folder.
        val home = at.name.takeIf { up(at) != null && cards.none { it.folder == at } && sources.all { it.parentFile == at } } ?: app.getString(R.string.files)
        val name = sources.singleOrNull()?.let { if ((actions.search?.info ?: page.info)[it]?.folder == true) it.name else it.nameWithoutExtension } ?: home
        creating = NewArchive(sources, at, name.trimStart('.'), share = share)
    }

    fun change(new: NewArchive) { creating = new }
    fun dropNew() { creating = null; tidy() }

    fun create() {
        val new = creating?.takeIf { it.ready } ?: return
        if (new.revising) { saveCopy(new); return }
        val title = new.title
        val origin = folder
        val before = archive
        work(R.string.compressing) {
            // Pieces of another archive would mix with the new ones.
            val taken = withContext(Dispatchers.IO) {
                new.home.list().orEmpty().any { ensureActive(); it == title || it.startsWith("$title.") && it.drop(title.length + 1).all(Char::isDigit) }
            }
            if (creating !== new || folder != origin || archive !== before) return@work
            if (taken) throw ArchiveError(app.getString(R.string.exists))
            creating = null
            val part = temporary(new.home)
            var done = false
            try {
                withContext(Dispatchers.IO) { part.mkdirs() }
                try {
                    archiver.create(part.resolve(title), new.sources, new.level, new.password.ifEmpty { null }, new.piece, ::advance)
                } finally {
                    checkPlace(new.home)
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
                    targets.forEach(media::added)
                    targets
                }
                done = true
                if (folder != origin || archive !== before) return@work
                dropSelection()
                result = Result(files.first(), files, created = true, note = if (files.size > 1) app.getString(R.string.in_pieces, files.size) else null, archives = emptyList()).also { it.password = new.password.ifEmpty { null } }
                // Turned down there, it stays where the result says.
                if (new.share) send(files)
            } finally {
                discard(part, done)
            }
        }
    }

    fun cancel() { job?.cancel() }
    fun answerPassword(password: String?) {
        val ask = askPassword ?: return
        askPassword = null
        ask.answer(password?.ifEmpty { null })
        if (password.isNullOrEmpty() && incoming != null) { incoming = null; tidy() }
    }

    /** Comes from the threads that do the work. */
    internal fun advance(step: Step) {
        percent = step.percent
        moved = if (step.files != null && step.total != null && step.total > 0) step.files.coerceAtMost(step.total) to step.total else null
        WorkService.progress(app, step.percent)
    }

    internal fun work(@StringRes title: Int, retry: ((String) -> Unit)? = null, panel: Panel = active, finish: (() -> Unit)? = null, into: File? = null, block: suspend Panel.() -> Unit) {
        if (job?.isCompleted == false) { finish?.invoke(); error = app.getString(R.string.busy); return }
        // Another app may hand over an archive while a question about the last one is still on screen.
        askPassword = null
        percent = 0
        moved = null
        stage = null
        since = SystemClock.elapsedRealtime()
        busy = title
        WorkService.start(app, app.getString(title))
        val before = result
        val home = into ?: panel.archive?.home ?: panel.folder ?: root
        val priorError = problem
        job = viewModelScope.launch {
            var failed = true
            var cancelled = false
            try {
                panel.block()
                failed = problem != null && problem !== priorError || title == R.string.testing && tested?.problems?.isNotEmpty() == true
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            } catch (e: PasswordNeeded) {
                if (retry != null) askPassword = panel.question(e.wrong, retry = retry) else error = e.toString()
            } catch (e: Exception) {
                error = describe(e)
            } catch (e: OutOfMemoryError) {
                error = describe(e)
            } finally {
                val notify = notifyAfter(SystemClock.elapsedRealtime() - since, WorkService.foreground,
                    cancelled || askPassword != null)
                busy = null
                if (askPassword == null) incoming = null
                // A question from the middle of cancelled work has nobody to answer to.
                if (askPassword?.skip == true) askPassword = null
                tidy()
                WorkService.stop(app)
                if (notify) {
                    val done = result?.takeUnless { it === before }
                    val place = if (done?.created == true) done.place.parentFile else done?.place
                    if (done != null && (done.failed.isNotEmpty() || !done.created && done.note != null)) failed = true
                    val folder = if (failed) null else resultFolder(place ?: home, cache)
                    if (!failed) settings.edit().putString("resultFolder", folder?.path).apply()
                    WorkService.finished(app, title, failed, folder != null)
                }
                changed()
            }
        }
        if (finish != null) job!!.invokeOnCompletion { finish() }
    }

    internal fun describe(e: Throwable): String = when {
        e is Revision.Refused && e.reason == Revision.Reason.Changed && e.path != null -> words(R.string.source_changed, e.path)
        e is Revision.Refused && e.path != null -> words(R.string.zip_bad_entry, e.path)
        e is Revision.Refused -> words(when (e.reason) {
            Revision.Reason.Encrypted -> R.string.zip_locked
            Revision.Reason.Split -> R.string.zip_split
            Revision.Reason.Format -> R.string.zip_only
            Revision.Reason.Duplicate -> R.string.zip_duplicate
            Revision.Reason.Changed -> R.string.zip_changed
            Revision.Reason.Prefix, Revision.Reason.Overlap -> R.string.zip_layout
            Revision.Reason.Damaged, Revision.Reason.Verification -> R.string.list_damaged
        })
        e is Disk.Reserved -> e.message?.let { words(R.string.zip_reserved, it) } ?: words(R.string.reserved_folder)
        e is java.nio.file.FileAlreadyExistsException -> words(R.string.exists)
        e is SourceChanged && busy != R.string.compressing -> words(R.string.copy_failed, e.file.name)
        e is SourceChanged -> app.getString(R.string.source_changed, e.file.name)
        e is ArchiveError && e.more > 0 -> e.message + "\n" + app.getString(R.string.more, e.more)
        e is TooManyFiles || e is OutOfMemoryError -> app.getString(R.string.too_many)
        e is ArchiveError && e.onlyLinks -> app.getString(R.string.no_links)
        // 7-Zip names the file twice in four lines to say this.
        e is ArchiveError && ("Is not archive" in e.message.orEmpty() || "Cannot open the file as" in e.message.orEmpty()) -> app.getString(R.string.not_archive)
        // FAT32, as most memory cards come.
        "File too large" in e.message.orEmpty() -> app.getString(R.string.card_limit)
        else -> e.message ?: e.toString()
    }

    internal fun phoneLanguages(): List<String> {
        val locales = LocaleList.getDefault()
        return (0 until locales.size()).map(locales::get).map {
            if (it.language == "zh" && (it.script == "Hant" || it.script.isEmpty() && it.country in setOf("TW", "HK", "MO"))) "zh-Hant"
            else if (it.language == "iw") "he" else it.language
        }
    }

    companion object {
        internal fun photoKey(item: Shown, result: Result?) = item.key.takeIf { result == null }
        internal fun checkSource(result: Result) = result.files.firstOrNull()?.takeIf { result.created }
        /** The folders of a card are still seen for a while after nothing can be written there. */
        private val GONE = setOf(Environment.MEDIA_EJECTING, Environment.MEDIA_UNMOUNTED, Environment.MEDIA_REMOVED, Environment.MEDIA_BAD_REMOVAL)
        /** More files do not fit into one message between apps. */
        const val SHARED = 100
        internal fun toShare(files: List<File>) = if (files.size <= SHARED) files else emptyList()
        /** Letters, two bytes each. */
        private const val CLIP = 300_000
        private const val KEPT = 300L shl 20
        private const val TEMPORARY = ".larchik-"
        private const val UNFINISHED = "parts"
    }
}
