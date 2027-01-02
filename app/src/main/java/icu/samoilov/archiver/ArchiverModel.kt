package icu.samoilov.archiver

import icu.samoilov.archiver.engine.sweep
import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.LocaleList
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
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
import icu.samoilov.archiver.engine.SafeError
import icu.samoilov.archiver.engine.SourceChanged
import icu.samoilov.archiver.engine.Step
import icu.samoilov.archiver.engine.TooManyFiles
import icu.samoilov.archiver.engine.within
import icu.samoilov.archiver.install.Installations
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class ArchiverModel(private val app: Application) : AndroidViewModel(app) {
    internal val archiver = Archiver(File(app.applicationInfo.nativeLibraryDir), app.cacheDir, { Addons.engine(app) }, ::phoneLanguages)
    internal val panels = Panels()
    internal var adding by mutableStateOf<Panel?>(null); internal set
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
    internal var lighter by mutableStateOf<List<File>?>(null)
    internal var inside get() = active.inside
        internal set(value) { active.inside = value }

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
    internal val received = cache.resolve("shared")
    val root: File = Environment.getExternalStorageDirectory()
    internal val media = Media(app)
    internal val installs = Installations(app, this, ::tidy)
    val actions by lazy { FileActions(app, this) }
    val tools by lazy { Tools(app, this) }

    internal val settings = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
    internal val showing = Showing(app, this)
    internal val extracting = Extracting(app, this)
    internal val making = Making(app, this)
    internal val rescue = Rescue(app, this)
    internal val safes = Safes(app, this)
    internal val carry = Carry(app, this)
    internal val link = Link(app, this)
    internal val tray = Tray(app, this)
    internal val checking = Checking(app, this)
    internal val folders = Browsing(app, this)
    internal val scratch = Scratch(app, this)
    var about by mutableStateOf(false)
    /** Where each list was left, so that coming back does not start from the top. */
    private val lists get() = active.lists
    fun list(of: String) = active.list(of)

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
        internal set(value) { active.selected = value }
    var archive get() = active.archive
        internal set(value) { active.archive = value }
    var picker by mutableStateOf<Picker?>(null); private set
    var result by mutableStateOf<Result?>(null); internal set
    var viewing by mutableStateOf<Viewing?>(null); internal set
    var askPassword by mutableStateOf<AskPassword?>(null); internal set
    var creating by mutableStateOf<NewArchive?>(null); internal set

    @get:StringRes var busy by mutableStateOf<Int?>(null); private set
    var percent by mutableIntStateOf(0); private set
    /** Bytes of files behind, of how many. Null when nobody knows for sure. */
    var moved by mutableStateOf<Pair<Long, Long>?>(null); private set
    /** Which archive of how many, when there are several. */
    var stage by mutableStateOf<Pair<Int, Int>?>(null); internal set
    var since = 0L; private set
    var message by mutableStateOf<String?>(null)
    class Problem(val reason: String, val archive: String? = null)
    var problem by mutableStateOf<Problem?>(null); private set
    var error: String?
        get() = problem?.reason
        set(value) { problem = value?.let { Problem(it) } }
    internal var job: Job? = null
    internal var incoming: File? = null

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

    /** Where a text is to be opened: at the words looked for, and the line they are in. */
    internal class Goal(val file: File, val term: String, val line: Int?)

    /** Pieces that are not there. @property again looks once more, @property anyway goes on without them */
    data class Gaps(val names: List<String>, val again: () -> Unit, val anyway: () -> Unit)
    var gaps by mutableStateOf<Gaps?>(null)

    init {
        if (!settings.contains("hidden")) settings.edit().putBoolean("hidden", folders.hidden).apply()
        WorkService.onCancel = { if (busy != null) cancel() else link.cancel() }
        Sound.start(app)
        Shelf.start(app)
        // A receiving activity can outlive our process. Keep its folder through startup and tidy().
        val old = listOf(opened, received, app.cacheDir.resolve("tar")).flatMap { it.listFiles().orEmpty().toList() }.filterNot(installs::holds)
        val sent = settings.getStringSet("sharedTracks", null).orEmpty()
        val tracks = old.filter { it.parentFile == opened && it.name in sent }
        showing.sharedTracks += tracks
        val left = scratch.unfinished
        viewModelScope.launch {
            for (folder in tracks) if (!showing.stillShared(folder)) showing.sharedTracks -= folder
            if (sent.isNotEmpty()) showing.rememberShares()
            val unused = old - showing.sharedTracks
            withContext(Dispatchers.IO) { unused.forEach { it.sweep() } }
            scratch.sweep(left)
        }
    }

    override fun onCleared() {
        // What lies on the phone itself sounds on without the screens, the rest goes with them.
        Sound.view?.let { if (it.folder != null || it.video) Sound.stop() }
        link.close()
        media.close(); WorkService.onCancel = null; WorkService.stop(app)
    }

    internal var two by mutableStateOf(settings.getBoolean("two", true)); private set
    /** How much of the width the left one of two panels has. */
    internal var share by mutableFloatStateOf(settings.getFloat("share", .5f).coerceIn(.1f, .9f))
    /** Moves the border of the panels a step to the left with -1, to the right with 1. Set while there is one on the screen. */
    internal var pull: ((Int) -> Unit)? = null
    internal fun keepShare() = settings.edit().putFloat("share", share).apply()
    internal fun split(on: Boolean) { two = on; settings.edit().putBoolean("two", on).apply() }
    internal fun activate(panel: Panel) { if (adding == null) panels.active = panel }

    internal fun changed() {
        actions.weights.doubt()
        folders.refresh()
        panels.both.forEach { owner -> owner.search?.let { actions.find(owner, it.text) } }
    }

    // --- walking around

    internal val canGoBack get() = documents.book != null || painting != null || comparison != null || sums != null || tools.open != null || adding != null || about || inside != null || picker != null || viewing != null || result != null ||
        archive != null || folder != null || selected.isNotEmpty() && busy == null

    private var started = false
    internal var restoring: Map<String, String>? = null
    internal fun location() = (restoring ?: panels.location(app.cacheDir, picker?.folder)) +
        documents.pending?.let { mapOf("shot" to it) }.orEmpty()

    /** A configuration change keeps this model, including any work already under way. */
    internal fun start(saved: Map<String, String>) {
        if (started) return
        started = true
        documents.start(saved["shot"])
        if (!folders.hasAccess || saved.isEmpty()) return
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

    internal suspend fun passwordFor(source: File, wrong: Boolean): String? {
        val answer = CompletableDeferred<String?>()
        askPassword = AskPassword(wrong, source.name, skip = true) { answer.complete(it) }
        val asked = SystemClock.elapsedRealtime()
        try { return answer.await() } finally {
            since += SystemClock.elapsedRealtime() - asked
            askPassword = null
        }
    }

    internal val lastFolder get() = settings.getString("resultFolder", null)?.let { resultFolder(File(it), cache) } ?: root

    internal fun shortcut(at: File = root, choose: Boolean = false, trash: Boolean = false, recipe: String? = null, then: () -> Unit = {}) {
        if (busy != null) {
            val running = job
            viewModelScope.launch { running?.join(); shortcut(at, choose, trash, recipe, then) }
            return
        }
        folders.hasAccess = Environment.isExternalStorageManager()
        about = false
        if (tools.open != null) tools.close()
        comparison?.stop(); comparison = null
        sums = null; checked = null
        making.cancelAdding()
        cancelPicking()
        showing.stopViewing()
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
        if (!folders.hasAccess) {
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
        tools.recipe = tools.recipes.find { it.name == recipe }
        if (trash) actions.openTrash()
        then()
    }

    fun browse(at: File = root, choose: Boolean = false) {
        if (at != folder) { page = FolderPage(); weights = emptyMap(); counts = emptyMap(); actions.leave() }
        revealed = folder?.takeIf { folders.up(it) == at }
        // Back up, the list is where it was left. Down again, it starts from the top.
        if (folder?.startsWith(at) != true && !(at == root && folder != null)) { lists.remove(at.path); active.grids.remove(at.path) }
        folder = at
        if (!choose || !choosing) { dropPicked(); tools.recipe = null }
        choosing = choose
        val closing = archive != null
        archive = null
        active.forget(); inside?.stop(); inside = null
        result = null
        if (folders.hasAccess) folders.refresh(active) else folders.refresh()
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
        file.extension.equals("par2", true) -> rescue.check(file)
        file.extension.equals(Carried.EXTENSION, true) -> carry.take(file)
        Preview.isSum(file.name) -> checking.offerCheck(Shown(file))
        Preview.shows(file.name) -> showing.look(file, actions.search?.found ?: files)
        Storage.isArchive(file.name) -> openArchive(file)
        else -> work(R.string.opening) {
            val home = file.parentFile ?: root
            if (!installs.review(file) { open(file, home, null, null) } && !showing.show(file)) load(file, home, null, null)
        }
    }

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

    internal suspend fun inspectFile(panel: Panel, file: File, home: File) = panel.inspectFile(file, home)
    private suspend fun Panel.inspectFile(file: File, home: File) {
        if (!installs.review(file) { open(file, home, null, null) }) load(file, home, null, null)
    }

    internal fun openRestored(file: File) = active.open(file, if (file.startsWith(app.cacheDir)) Storage.downloads else file.parentFile ?: root, null, null)

    /** Files another app shared: an archive opens, the rest is to be compressed. */
    fun receive(uris: List<Uri>) = receive(uris, compress = false)

    internal fun receive(uris: List<Uri>, compress: Boolean) { if (!showing.unfinishedEdit()) takeIn(uris, compress) }

    private fun takeIn(uris: List<Uri>, compress: Boolean) = work(R.string.opening) {
        val (plan, sources) = copyIn(uris, compress)
        creating = null
        cancelPicking()
        if (!compress && sources.size == 1 && installs.review(sources.single()) { open(sources.single(), Storage.downloads, null, null) }) return@work
        if (plan.first != null) load(sources[plan.first], Storage.downloads, null, null)
        else {
            if (plan.missing.isNotEmpty()) error = app.getString(R.string.no_pieces, extracting.listed(plan.missing))
            making.compressShared(sources)
        }
    }

    /** Each delivery has its own folder, including when it arrived while another archive was open. */
    internal fun shared(source: File): List<File> {
        val folder = source.parentFile ?: return emptyList()
        return if (folder.parentFile == received) folder.listFiles().orEmpty().toList() else emptyList()
    }

    internal suspend fun copyIn(panel: Panel, uris: List<Uri>, compress: Boolean) = panel.copyIn(uris, compress)
    private suspend fun Panel.copyIn(uris: List<Uri>, compress: Boolean = false): Pair<Storage.Delivery, List<File>> {
        inside?.finish()
        inside = null
        val folder = received.resolve(System.nanoTime().toString())
        incoming = folder
        return withContext(Dispatchers.IO) { Storage.copyShared(app, uris, folder, compress) }
    }

    /** Copies of what other apps gave may be big: they go as soon as nothing on screen needs them. */
    internal fun tidy() {
        if (busy != null) return
        val archives = panels.both.flatMap { generateSequence(it.archive) { open -> open.outer }.toList() }
        val needed = (archives.map { it.source } + creating?.sources.orEmpty()).mapNotNull { it.parentFile }.toSet() + listOfNotNull(incoming, viewing?.folder, documents.book?.dir) + panels.both.flatMap { it.copies } + showing.sharedTracks + (tools.open as? Tools.ParcelView)?.files.orEmpty().mapNotNull { it.parentFile }
        val tars = archives.map { it.content.file.parentFile }.toSet()
        // Files taken out to be looked at, maybe from under a password, go with the archive they came from.
        val left = received.listFiles().orEmpty().toList() + opened.listFiles().orEmpty().toList()
        val unneeded = left.filterNot(installs::holds)
        val unused = app.cacheDir.resolve("tar").listFiles().orEmpty().filter { it.name != "search" && it !in tars }
        viewModelScope.launch(Dispatchers.IO) { (unneeded + unused).forEach { if (it !in needed) it.sweep() } }
    }

    private fun Panel.open(source: File, home: File, password: String?, encoding: NameEncoding?, outer: OpenArchive? = null): Unit =
        work(R.string.opening, panel = this) {
            if (source.parentFile?.parentFile == received) incoming = source.parentFile
            load(source, home, password, encoding, outer)
        }

    internal fun open(panel: Panel, source: File, home: File, outer: OpenArchive) = panel.open(source, home, null, null, outer)
    internal suspend fun load(panel: Panel, source: File, home: File, outer: OpenArchive) = panel.load(source, home, null, null, outer)

    internal suspend fun load(panel: Panel, source: File) = panel.load(source, source.parentFile ?: root, null, null)

    private suspend fun Panel.load(source: File, home: File, password: String?, encoding: NameEncoding?, outer: OpenArchive? = null, saved: Map<String, String>? = null) {
        val at = folder
        val previous = archive
        try {
            // With an encoding picked by hand the names come ready, and the raw one is known from before.
            val known = archive?.takeIf { it.source == source }?.content?.samples.orEmpty()
            // One password is often for both, and asking for it again would only annoy.
            val spare = outer?.let { parent ->
                innerPaths[source]?.let { nested.get(parent.source, it) } ?: parent.content.password.takeIf { parent.content.safe == null }
            }.takeIf { password == null }
            val (read, guessed) = try {
                archiver.open(source, password, encoding).let { if (spare != null && it.entries.any { entry -> entry.encrypted }) it.copy(password = spare) to true else it to false }
            } catch (e: PasswordNeeded) {
                try { archiver.open(source, spare ?: throw e, encoding) to false } catch (_: PasswordNeeded) { throw e }
            } catch (e: ArchiveError) {
                if (source.extension == "001") throw ArchiveError(app.getString(R.string.pieces_together, describe(e))) else throw e
            }
            if (folder != at || archive !== previous) return
            read.safe?.let { safes.met(source, it) }
            val content = if (read.samples.isEmpty() && read.encoding != null) read.copy(samples = known) else read
            showing.stopViewing()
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
            if (e is SafeError && e.code == 26 && password != null && !source.startsWith(app.cacheDir)) { safes.broken = Safes.Broken(source, password); return }
            if (folder == at && archive === previous) problem = Problem(describe(e), source.name)
        } catch (e: OutOfMemoryError) {
            if (folder == at && archive === previous) problem = Problem(describe(e), source.name)
        }
    }

    fun chooseEncoding(encoding: NameEncoding) {
        archive?.let { active.open(it.source, it.home, it.content.password, encoding, it.outer) }
    }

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
            adding != null && at == root && actions.search == null -> making.cancelAdding()
            tools.front != null -> tools.back()
            inside != null && open == null && result == null && viewing == null && picking == null -> { inside?.stop(); inside = null; lists.remove("inside") }
            viewing == null && result == null && picking == null && active.selecting -> dropPicked()
            viewing == null && result == null && archive == null && picker == null && folder != null && actions.back() -> {}
            picking != null -> folders.up(picking.folder)?.let(::pickIn) ?: cancelPicking()
            viewing != null -> showing.stopViewing()
            result != null -> { result = null; folders.refresh() }
            active.revision != null && selected.isEmpty() && open?.finding == null && open?.path.isNullOrEmpty() -> making.leaveRevision()
            active.revision == null && open != null && open.outer == null && inside?.hit != null && open.finding == null && open.path == inside?.hit?.substringBeforeLast('/', "") &&
                (selected.isEmpty() || selected.singleOrNull() == inside?.hit) -> { selected = emptySet(); revealed = null; active.leave(open); tidy() }
            // On the way through folders the choice is not to be lost.
            selected.isNotEmpty() && (!choosing || at == root) -> dropPicked()
            open?.finding != null -> find(null)
            open != null && open.path.isNotEmpty() -> goTo(open.path.substringBeforeLast('/', ""))
            open != null -> { active.leave(open); folders.refresh(); tidy() }
            at == root -> { panels.backFromRoot(split); folders.refresh() }
            at != null -> browse(folders.up(at) ?: root, choosing)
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
                val parent = folders.up(at)
                if (parent != null) browse(parent, choosing)
                else { dropPicked(); actions.endSearch(); back(split) }
            }
        }
    }

    internal fun across(transfer: Transfer, copy: Boolean) {
        if (transfer.from !== active || actions.carried != null) return
        if (transfer.from.revision != null) return
        if (panels.other.accepts(transfer)) {
            if (copy) making.addAcross(transfer, panels.other)
            return
        }
        val into = panels.other.destination(transfer) ?: return
        if (transfer.archive == null) actions.put(transfer.files, into, copy, active)
        else if (copy) extracting.unpackInto(transfer, into)
    }

    /** What to look for in the open archive, null to stop. */
    fun find(text: String?) { if (archive?.finding != text) dropPicked(); archive = archive?.copy(finding = text) }

    /** Back to an archive this one was found in. */
    fun goOut(to: OpenArchive) {
        if (active.revision != null) { making.leaveRevision(); return }
        generateSequence(archive) { it.outer }.takeWhile { it !== to }.forEach(active::leave)
        selected = emptySet(); folders.refresh(); tidy()
    }

    /** To a folder further up in the same archive. */
    fun goTo(path: String) {
        archive?.let { if (!it.path.startsWith("$path/") && path.isNotEmpty()) lists.remove("${it.source}/$path") }
        revealed = archive?.path?.takeIf { it.isNotEmpty() && it.substringBeforeLast('/', "") == path }?.let(::File)
        archive = archive?.copy(path = path, finding = null)
        selected = emptySet()
    }

    // --- extracting

    /** All the files into one folder, without the folders they were in. */
    var flat get() = active.flat
        set(value) { active.flat = value }

    internal var readingPicker by mutableStateOf(false); private set
    private var pickingJob: Job? = null
    fun pickIn(at: File) {
        pickingJob?.cancel()
        if (picker?.folder?.startsWith(at) != true && !(at == root && picker != null)) lists.remove("picker/$at")
        // The folder on screen stays until the next one is read.
        if (picker == null) picker = Picker(at, emptyList())
        readingPicker = true
        pickingJob = viewModelScope.launch {
            val inner = try {
                withContext(Dispatchers.IO) { at.listFiles()?.filter { ensureActive(); FileActions.visible(it.name, folders.hidden) && it.isDirectory }?.sortedBy { it.name.lowercase() } }
            } catch (_: SecurityException) { null }
            if (inner == null) { cancelPicking(); error = app.getString(R.string.no_place); return@launch }
            picker = Picker(at, (if (at == root) folders.cards.map { it.folder } else emptyList()) + inner)
            readingPicker = false
        }
    }
    internal var pending: Extraction? = null
    internal fun pickFolder(take: Extraction?) {
        pending = take
        (creating?.home ?: archive?.home)?.let { pickIn(it.takeIf(folders::ours) ?: root) }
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
        if (take != null) extracting.extract(take)
    }

    // --- what to do with the result

    internal fun documentReady(file: File) {
        showing.stopViewing()
        if (archive == null) dropPicked()
        result = Result(file, listOf(file), true, null, emptyList(), document = true)
    }

    fun openPlace() {
        val done = result ?: return
        browse(if (done.created) done.place.parentFile ?: root else done.place)
    }

    internal fun trash(file: File): Trash.Thrown {
        val gone = Trash.put(file, folders.storage(file) ?: throw java.io.IOException("${file.name}: cannot be deleted"))
        media.changed(file, gone.item)
        return gone
    }

    internal fun restore(item: Trash.Thrown) = Trash.restore(item).also(media::added)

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
                safes.lockIfDue()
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
        e is SafeError -> safes.describe(e)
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
        internal val GONE = setOf(Environment.MEDIA_EJECTING, Environment.MEDIA_UNMOUNTED, Environment.MEDIA_REMOVED, Environment.MEDIA_BAD_REMOVAL)
        /** More files do not fit into one message between apps. */
        const val SHARED = 100
        internal fun toShare(files: List<File>) = if (files.size <= SHARED) files else emptyList()
        /** Letters, two bytes each. */
        internal const val CLIP = 300_000
        internal const val KEPT = 300L shl 20
        internal const val TEMPORARY = ".larchik-"
        internal const val UNFINISHED = "parts"
    }
}
