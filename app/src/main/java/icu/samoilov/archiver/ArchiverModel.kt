package icu.samoilov.archiver

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.LocaleList
import android.os.SystemClock
import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import icu.samoilov.archiver.engine.Step
import icu.samoilov.archiver.engine.TooManyFiles
import icu.samoilov.archiver.engine.within
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

class ArchiverModel(private val app: Application) : AndroidViewModel(app) {
    internal val archiver = Archiver(File(app.applicationInfo.nativeLibraryDir), app.cacheDir, ::phoneLanguages)
    private val opened = app.cacheDir.resolve("opened")
    private val received = app.cacheDir.resolve("shared")
    val root: File = Environment.getExternalStorageDirectory()
    val actions by lazy { FileActions(app, this) }

    private val settings = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
    /** Lists show all there is to know about a file, in small type. */
    var detailed by mutableStateOf(settings.getBoolean("detailed", false)); private set
    var order by mutableStateOf(Order.entries.firstOrNull { it.name == settings.getString("order", null) } ?: Order.Name); private set
    var about by mutableStateOf(false)
    /** Where each list was left, so that coming back does not start from the top. */
    private val lists = HashMap<String, LazyListState>()
    fun list(of: String) = lists.getOrPut(of, ::LazyListState)

    var hasAccess by mutableStateOf(Environment.isExternalStorageManager()); private set
    var recent by mutableStateOf<List<Storage.Found>?>(null); private set
    /** Memory cards and USB sticks. They stand in the phone's own storage, above its folders. */
    var cards by mutableStateOf<List<Storage.Card>>(emptyList()); private set

    /** The folders people go to most, for a line of shortcuts. */
    var quick by mutableStateOf<List<Storage.Card>>(emptyList()); private set

    /** The folder on screen, or null on the first screen. */
    var folder by mutableStateOf<File?>(null); private set
    var files by mutableStateOf<List<File>>(emptyList()); private set
    /** How much is in the folders on screen, for the detailed list. */
    var counts by mutableStateOf<Map<File, Int>>(emptyMap()); private set
    /** Came here to pick files to compress: a tap picks a file and opens a folder, and what is picked stays on the way. */
    var choosing by mutableStateOf(false); private set
    var selected by mutableStateOf<Set<String>>(emptySet()); private set

    var archive by mutableStateOf<OpenArchive?>(null); private set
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
    var error by mutableStateOf<String?>(null)
    private var job: Job? = null
    private var incoming: File? = null
    private var cleaned = false

    /**
     * @property home where extracted files go: next to the archive, or Downloads for one from another app.
     * @property outer the archive this one was found in
     */
    data class OpenArchive(val source: File, val home: File, val content: Archive, val path: String = "", val outer: OpenArchive? = null) {
        fun shown(order: Order): List<Entry> = Listing.children(content.entries, path).sortedWith(compareBy<Entry> { !it.isFolder }.then(when (order) {
            Order.Name -> compareBy(Storage.natural) { it.path }
            Order.Date -> compareByDescending<Entry> { it.modified.orEmpty() }.thenBy(Storage.natural) { it.path }
            Order.Size -> compareByDescending<Entry> { it.size ?: 0 }.thenBy(Storage.natural) { it.path }
        }))
    }
    enum class Order { Name, Date, Size }

    /** @property archive its name, when it is one of several */
    data class AskPassword(val wrong: Boolean, val archive: String? = null, val answer: (String?) -> Unit)
    private fun askPassword(wrong: Boolean, retry: (String) -> Unit) { askPassword = AskPassword(wrong) { if (it != null) retry(it) } }

    /** One thing on show: an entry of the archive, or a file that lies in a folder and is only looked at. */
    class Shown private constructor(val name: String, val key: String, val entry: Entry?, val file: File?) {
        constructor(entry: Entry) : this(entry.path.substringAfterLast('/'), entry.path, entry, null)
        constructor(file: File) : this(file.name, file.path, null, file)
    }
    /** What the app shows itself. @property folder with the copies that go when it is closed, null when these are the files themselves */
    sealed interface Viewing { val folder: File? }
    class Pictures(val items: List<Shown>, val start: Int, override val folder: File?) : Viewing
    class Page(val item: Shown, val bytes: ByteArray, val text: Preview.Text, override val folder: File?) : Viewing
    class Document(val item: Shown, val pages: PdfPages, override val folder: File?) : Viewing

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
        val sevenZ: Boolean = false, val level: Int = 5, val password: String = "", val piece: Long = 0,
    ) {
        /** The core gives such files numbers. */
        val sameNames = sources.distinctBy { it.name.lowercase() }.size < sources.size
    }

    /**
     * @property place the folder with the files, or the new archive itself
     * @property archives what may go now that its files are out, empty when it is better kept
     * @property done how many archives of how many, when there were several
     */
    data class Result(val place: File, val files: List<File>, val created: Boolean, val note: String?, val archives: List<File>, val done: Pair<Int, Int>? = null)

    init {
        WorkService.onCancel = ::cancel
        // Copies are of no use to a new start. What is there now goes, what comes meanwhile stays.
        val old = listOf(opened, received, app.cacheDir.resolve("tar")).flatMap { it.listFiles().orEmpty().toList() }
        val left = unfinished
        viewModelScope.launch {
            withContext(Dispatchers.IO) { old.forEach { it.deleteRecursively() } }
            sweep(left)
        }
    }
    override fun onCleared() { WorkService.onCancel = null; WorkService.stop(app) }

    fun showDetails(on: Boolean) { detailed = on; settings.edit().putBoolean("detailed", on).apply(); refresh() }

    fun sortBy(by: Order) { order = by; lists.clear(); settings.edit().putString("order", by.name).apply(); refresh() }

    fun refresh() {
        hasAccess = Environment.isExternalStorageManager()
        val shown = folder
        // Without the access the app still sees what it has put into Downloads itself.
        if (!hasAccess && shown == null) return
        val by = order
        viewModelScope.launch {
            val found = if (hasAccess) withContext(Dispatchers.IO) { Storage.cards(app) } else emptyList()
            val back = found.any { it !in cards }
            cards = found
            quick = if (hasAccess) withContext(Dispatchers.IO) { Storage.quick(app) } else emptyList()
            if (back && job?.isCompleted != false) sweep(unfinished)
            if (hasAccess && (back || !cleaned)) { cleaned = true; storages().let { viewModelScope.launch { actions.cleanTrash(it) } } }
            if (shown == null) recent = withContext(Dispatchers.IO) { Storage.recent(app) }
            else {
                val list = withContext(Dispatchers.IO) { shown.listFiles().orEmpty().filter { FileActions.visible(it.name, detailed && !choosing) }.let { sorted(it, by) } }
                if (folder == shown) files = list
                if (detailed) counts = withContext(Dispatchers.IO) { list.filter { it.isDirectory }.associateWith { it.list()?.size ?: 0 } }
            }
        }
    }

    /** Dates and sizes are read once: they may change in the middle of sorting. */
    private fun sorted(files: List<File>, by: Order): List<File> {
        val keys = if (by == Order.Name) emptyMap() else files.associateWith { if (by == Order.Date) it.lastModified() else if (it.isDirectory) 0 else it.length() }
        val folders = files.filterTo(HashSet()) { it.isDirectory }
        return files.sortedWith(compareBy<File> { it !in folders }.thenByDescending { keys[it] ?: 0 }.thenBy(Storage.natural) { it.name })
    }

    // --- walking around

    fun storages(): List<File> = listOf(root) + cards.map { it.folder }
    fun storage(of: File): File? = storages().firstOrNull { of.startsWith(it) }

    fun title(at: File): String = if (at == root) app.getString(R.string.storage) else cards.firstOrNull { it.folder == at }?.name ?: at.name
    fun up(at: File): File? = if (at == root) null else if (cards.any { it.folder == at }) root else at.parentFile?.takeIf(::ours)
    /** On storage people see, not in the app's own cache. */
    private fun ours(file: File) = file.startsWith(root) || cards.any { file.startsWith(it.folder) }

    fun browse(at: File = root, choose: Boolean = false) {
        if (at != folder) { files = emptyList(); actions.leave() }
        // Back up, the list is where it was left. Down again, it starts from the top.
        if (folder?.startsWith(at) != true) lists.remove(at.path)
        folder = at
        if (!choose || !choosing) selected = emptySet()
        choosing = choose
        archive = null
        result = null
        refresh()
        tidy()
    }

    /** An archive opens here, anything else in the app that knows it. */
    fun openFile(file: File) = when {
        file.isDirectory -> browse(file, choosing)
        choosing -> toggle(file.path)
        Storage.isArchive(file.name) -> openArchive(file)
        Preview.shows(file.name, file.length()) -> look(file, actions.search?.found ?: files)
        !show(file) -> openArchive(file)
        else -> {}
    }

    fun openArchive(file: File) = open(file, file.parentFile ?: root, null, null)

    /** An archive another app handed over. The cores need a real file, so it is copied first. */
    fun openUri(uri: Uri) = work(R.string.opening) {
        load(copyIn(listOf(uri)).single(), Storage.downloads, null, null)
    }

    /** Files another app shared: an archive opens, the rest is to be compressed. */
    fun receive(uris: List<Uri>) = work(R.string.opening) {
        val sources = copyIn(uris)
        val single = sources.singleOrNull()
        if (single != null && Storage.isArchive(single.name)) load(single, Storage.downloads, null, null)
        else { result = null; picker = null; creating = NewArchive(sources, Storage.downloads, single?.nameWithoutExtension ?: app.getString(R.string.files)) }
    }

    private suspend fun copyIn(uris: List<Uri>): List<File> {
        val folder = received.resolve(System.nanoTime().toString())
        incoming = folder
        return withContext(Dispatchers.IO) { Storage.copyIn(app, uris, folder) }
    }

    /** Copies of what other apps gave may be big: they go as soon as nothing on screen needs them. */
    private fun tidy() {
        val needed = (generateSequence(archive) { it.outer }.map { it.source } + creating?.sources.orEmpty()).mapNotNull { it.parentFile }.toSet() + listOfNotNull(incoming)
        // Files taken out to be looked at, maybe from under a password, go with the archive they came from.
        val left = received.listFiles().orEmpty().toList() + if (archive == null && viewing == null) opened.listFiles().orEmpty().toList() else emptyList()
        viewModelScope.launch(Dispatchers.IO) { left.forEach { if (it !in needed) it.deleteRecursively() } }
    }

    private fun open(source: File, home: File, password: String?, encoding: NameEncoding?, outer: OpenArchive? = null): Unit =
        work(R.string.opening, { open(source, home, it, encoding, outer) }) { load(source, home, password, encoding, outer) }

    private suspend fun load(source: File, home: File, password: String?, encoding: NameEncoding?, outer: OpenArchive? = null) {
        try {
            // With an encoding picked by hand the names come ready, and the raw one is known from before.
            val known = archive?.takeIf { it.source == source }?.content?.sample
            val content = archiver.open(source, password, encoding).let { if (it.sample == null && it.encoding != null) it.copy(sample = known) else it }
            stopViewing()
            // Files taken out of the archive before go with it.
            val old = if (outer == null && archive?.source != source) opened.listFiles().orEmpty().toList() else emptyList()
            viewModelScope.launch(Dispatchers.IO) { old.forEach { it.deleteRecursively() } }
            lists.keys.removeAll { it.startsWith("$source/") }
            archive = OpenArchive(source, home, content, outer = outer)
            result = null
            picker = null
            selected = emptySet()
            if (content.damaged) message = app.getString(R.string.damaged)
        } catch (e: PasswordNeeded) {
            askPassword(e.wrong) { open(source, home, it, encoding, outer) }
        }
    }

    fun chooseEncoding(encoding: NameEncoding) = archive!!.let { open(it.source, it.home, it.content.password, encoding, it.outer) }

    /** @param around what is on screen with it: pictures can be leafed through */
    fun openEntry(entry: Entry, around: List<Entry> = emptyList()) = when {
        entry.isFolder -> goTo(entry.path)
        Preview.isPicture(entry.path) -> look(entry) { folder ->
            val pictures = around.filter { !it.isFolder && Preview.isPicture(it.path) }.ifEmpty { listOf(entry) }
            Pictures(pictures.map(::Shown), pictures.indexOfFirst { it.path == entry.path }.coerceAtLeast(0), folder)
        }
        Preview.isPdf(entry.path) -> look(entry) { folder -> document(Shown(entry), taken.getValue(entry.path), folder) }
        Preview.isText(entry.path) && (entry.size ?: 0) <= Preview.TEXT -> look(entry) { folder ->
            val file = taken.getValue(entry.path)
            // Some archives do not say how big a file is.
            if (file.length() > Preview.TEXT) { if (!show(file)) message = app.getString(R.string.no_app); return@look null }
            page(Shown(entry), file, folder)
        }
        else -> openOutside(entry)
    }

    private suspend fun page(item: Shown, file: File, folder: File?): Page {
        val bytes = withContext(Dispatchers.IO) { file.readBytes() }
        return Page(item, bytes, withContext(Dispatchers.Default) { Preview.text(bytes, phoneLanguages()) }, folder)
    }

    /** One with a password, or one Android cannot draw, is for an app made for them. */
    private suspend fun document(item: Shown, file: File, folder: File?): Document? {
        withContext(Dispatchers.IO) { PdfPages.open(file) }?.let { return Document(item, it, folder) }
        if (!show(file)) message = app.getString(R.string.no_app)
        return null
    }

    /** A file of the phone. It is shown from where it lies and is never touched. */
    private fun look(file: File, around: List<File>) {
        if (Preview.isPicture(file.name)) {
            val pictures = around.filter { Preview.isPicture(it.name) && !it.isDirectory }.ifEmpty { listOf(file) }
            viewing = Pictures(pictures.map(::Shown), pictures.indexOf(file).coerceAtLeast(0), null)
        } else work(R.string.opening) { viewing = if (Preview.isPdf(file.name)) document(Shown(file), file, null) else page(Shown(file), file, null) }
    }

    /** Files taken out for [viewing], by their place in the archive. */
    private var taken = LinkedHashMap<String, File>()
    private val taking = Mutex()

    private fun look(entry: Entry, password: String? = archive?.content?.password, show: suspend (File) -> Viewing?) {
        val open = archive ?: return
        if (entry.encrypted && password == null) { askPassword(false) { look(entry, it, show) }; return }
        work(R.string.opening, { look(entry, it, show) }) {
            val content = open.content.copy(password = password)
            val folder = opened.resolve(System.nanoTime().toString())
            try {
                taken = linkedMapOf(entry.path to (take(content, entry, folder) ?: throw ArchiveError(app.getString(R.string.no_file))))
                archive = open.copy(content = content)
                viewing = show(folder)
            } catch (e: Throwable) {
                withContext(NonCancellable + Dispatchers.IO) { folder.deleteRecursively() }
                throw e
            }
        }
    }

    private suspend fun take(content: Archive, entry: Entry, folder: File): File? {
        val target = folder.resolve(System.nanoTime().toString())
        try {
            archiver.extract(content, target, listOf(entry.path), ::advance)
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
        work(R.string.extracting) {
            val out = unpack(open, listOf(entry.path), ::advance)
            if (out.note != null) error = out.note else message = app.getString(R.string.saved, Storage.place(app, out.files.single()))
        }
    }

    /** As with [openOutside], the copy stays until the archive is closed: the other app may take its time. */
    fun shareShown(item: Shown) {
        item.file?.let { send(listOf(it)); return }
        val (open, entry) = (archive ?: return) to (item.entry ?: return)
        work(R.string.opening) { send(listOf(take(open.content, entry, opened.resolve(System.nanoTime().toString())) ?: throw ArchiveError(app.getString(R.string.no_file)))) }
    }

    fun readAs(encoding: NameEncoding) {
        val page = viewing as? Page ?: return
        viewing = Page(page.item, page.bytes, Preview.text(page.bytes, emptyList(), encoding), page.folder)
    }

    private fun stopViewing() {
        val closed = viewing ?: return
        viewing = null
        if (closed is Document) viewModelScope.launch { closed.pages.close() }
        val folder = closed.folder ?: return
        // After the picture on its way, or it would come out into a folder already deleted.
        viewModelScope.launch { taking.withLock { withContext(Dispatchers.IO) { folder.deleteRecursively() } } }
    }

    fun openOutside(item: Shown) {
        item.entry?.let { openOutside(it); return }
        if (item.file?.let(::show) == false) message = app.getString(R.string.no_app)
    }

    /** Takes one file out into the cache and lets the app that knows it show it. */
    fun openOutside(entry: Entry, password: String? = archive?.content?.password) {
        val open = archive ?: return
        if (entry.encrypted && password == null) { askPassword(false) { openOutside(entry, it) }; return }
        work(R.string.opening, { openOutside(entry, it) }) {
            val content = open.content.copy(password = password)
            val file = take(content, entry, opened.resolve(System.nanoTime().toString()))
            archive = open.copy(content = content)
            when {
                file == null -> error = app.getString(R.string.no_file)
                Storage.isArchive(file.name) -> load(file, open.home, null, null, archive)
                !show(file) -> message = app.getString(R.string.no_app)
            }
        }
    }

    /** @return false when no app on the phone knows such files. */
    private fun show(file: File): Boolean = if (file.extension.equals("apk", ignoreCase = true)) false else try {
        // Android installs apps only for those with a permission to, and this app does not want it.
        app.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(Storage.shareable(app, file), Storage.mime(file.name))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: ActivityNotFoundException) { false }

    /** Everything between this one and the nearest picked above it, or below. */
    fun pickUpTo(path: String, shown: List<String>) {
        val at = shown.indexOf(path)
        val from = (at downTo 0).firstOrNull { shown[it] in selected } ?: (at until shown.size).firstOrNull { shown[it] in selected } ?: at
        pick(shown.subList(minOf(at, from), maxOf(at, from) + 1))
    }

    fun isPicked(path: String) = path.within(selected)
    /** A folder is picked with all that is inside, so nothing in it is ever picked twice. */
    fun toggle(path: String) = when {
        path in selected -> selected -= path
        isPicked(path) -> message = app.getString(R.string.picked_inside)
        else -> pick(listOf(path))
    }
    fun pick(paths: List<String>) {
        val new = paths.filterNot(::isPicked).toSet()
        selected = selected.filterNot { it.within(new) }.toSet() + new
    }
    fun dropPicked() { selected = emptySet() }

    /** @return false when there is nothing left to go back from. */
    fun back(): Boolean {
        val open = archive
        val at = folder
        val picking = picker
        when {
            about -> about = false
            viewing == null && result == null && archive == null && picker == null && folder != null && actions.back() -> {}
            picking != null -> up(picking.folder)?.let(::pickIn) ?: run { picker = null }
            viewing != null -> stopViewing()
            result != null -> { result = null; refresh() }
            // On the way through folders the choice is not to be lost.
            selected.isNotEmpty() && (!choosing || at == root) -> selected = emptySet()
            open != null && open.path.isNotEmpty() -> archive = open.copy(path = open.path.substringBeforeLast('/', ""))
            open != null -> { archive = open.outer; refresh(); tidy() }
            at == root -> { folder = null; choosing = false; refresh() }
            at != null -> browse(up(at) ?: root, choosing)
            else -> return false
        }
        return true
    }

    /** To a folder further up in the same archive. */
    fun goTo(path: String) {
        archive?.let { if (!it.path.startsWith("$path/") && path.isNotEmpty()) lists.remove("${it.source}/$path") }
        archive = archive?.copy(path = path)
        selected = emptySet()
    }

    // --- testing and renewing

    /** Reads all of the archive and writes nothing. */
    fun test(password: String? = archive?.content?.password) {
        val open = archive ?: return
        if (password == null && open.content.entries.any { it.encrypted }) { askPassword(false) { test(it) }; return }
        work(R.string.testing, { test(it) }) {
            val content = open.content.copy(password = password)
            val problems = (if (content.damaged) listOf(app.getString(R.string.list_damaged)) else emptyList()) + archiver.test(content, ::advance) +
                if (withContext(Dispatchers.IO) { Storage.mayMissPieces(open.source) }) listOf(app.getString(R.string.pieces)) else emptyList()
            archive = open.copy(content = content)
            tested = Tested(open.source.name, problems, problems.isEmpty() && !withContext(Dispatchers.IO) { archiver.hasSums(content) })
        }
    }

    /** Old archives do not say what their names are written in, and other phones and computers show nonsense. */
    fun askRenew() {
        val open = archive ?: return
        val files = open.content.files(emptyList())
        val telling = files.map { it.path }.filter { path -> path.any { it.code > 127 } }.ifEmpty { files.map { it.path } }
        renewal = Renewal(renewed(open), telling.take(5), files.size - minOf(5, telling.size), files.any { it.encrypted })
    }

    fun renew(password: String? = archive?.content?.password) {
        renewal = null
        val open = archive ?: return
        val files = open.content.files(emptyList())
        val locked = files.any { it.encrypted }
        if (locked && password == null) { askPassword(false) { renew(it) }; return }
        work(R.string.renewing, { renew(it) }) {
            val content = open.content.copy(password = password)
            if (content.damaged || files.isEmpty()) throw ArchiveError(app.getString(R.string.not_renewed, app.getString(R.string.list_damaged)))
            if (withContext(Dispatchers.IO) { Storage.mayMissPieces(open.source) }) throw ArchiveError(app.getString(R.string.not_renewed, app.getString(R.string.pieces)))
            checkPlace(open.home)
            // The files and the archive are there side by side, and the archive may come out no smaller than they are.
            val need = files.sumOf { it.size ?: 0 } * 2
            val free = withContext(Dispatchers.IO) { open.home.usableSpace }
            if (need > free) throw ArchiveError(app.getString(R.string.no_space, Formatter.formatShortFileSize(app, need), Formatter.formatShortFileSize(app, free)))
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
                    renewed(open).also { check(made.renameTo(it)) { app.getString(R.string.no_place) } }
                }
                archive = open.copy(content = content)
                result = Result(target, listOf(target), created = true, note = app.getString(R.string.renewed), archives = emptyList())
            } finally {
                // The files taken out are left in any case.
                discard(part, false)
            }
        }
    }

    private fun renewed(open: OpenArchive) = Storage.free(open.home, open.source.name.replace(Regex("""(\.tar)?\.[^.]{1,5}$"""), "").ifEmpty { "archive" } + " (UTF-8).zip")

    // --- extracting

    /** Where the files will be. One folder at the top is folder enough: it does not go into another one. */
    fun destination(open: OpenArchive, picked: Set<String> = emptySet()): File {
        lone(open.content, picked)?.let { return Storage.free(open.home, Storage.safe(it.path.substringAfterLast('/'))) }
        val single = Listing.children(open.content.entries, "").singleOrNull()?.takeIf { it.isFolder }?.path
        val title = open.source.name.replace(Regex("""(\.tar)?\.[^.]{1,5}$"""), "").ifEmpty { "archive" }
        return Storage.free(open.home, single ?: title, folder = true)
    }

    /** One file needs no folder around it: договор.pdf.zip, dump.sql.gz, or the only one picked. */
    private fun lone(content: Archive, picked: Collection<String>): Entry? =
        if (picked.isEmpty()) content.entries.singleOrNull()?.takeIf { !it.isFolder && '/' !in it.path }
        else picked.singleOrNull()?.let { path -> content.entries.filter { it.path == path }.singleOrNull()?.takeIf { !it.isFolder } }

    fun pickIn(at: File) {
        viewModelScope.launch {
            picker = Picker(at, (if (at == root) cards.map { it.folder } else emptyList()) + withContext(Dispatchers.IO) { at.listFiles().orEmpty().filter { it.isDirectory && !it.name.startsWith(".") }.sortedBy { it.name.lowercase() } })
        }
    }
    fun pickFolder() { (creating?.home ?: archive?.home)?.let { pickIn(it.takeIf(::ours) ?: root) } }
    fun cancelPicking() { picker = null }
    fun newFolder(name: String) {
        val made = picker?.folder?.resolve(name) ?: return
        if (made.mkdir() || made.isDirectory) pickIn(made) else error = app.getString(R.string.no_folder)
    }
    /** The folder is chosen: for the new archive, or for the files of the open one. */
    fun placeHere() {
        val home = picker?.folder ?: return
        picker = null
        creating?.let { creating = it.copy(home = home); return }
        archive = archive?.copy(home = home)
        extract()
    }

    fun extract(password: String? = archive?.content?.password) {
        val open = archive ?: return
        // Everything picked is the same as nothing picked.
        val picked = selected.toList().takeUnless { _ -> open.content.entries.all { it.path.within(selected) } }.orEmpty()
        val locked = password == null && open.content.files(picked).any { it.encrypted }
        if (locked) { askPassword(false) { extract(it) }; return }
        work(R.string.extracting, { extract(it) }) {
            val done = open.copy(content = open.content.copy(password = password))
            val out = unpack(done, picked, ::advance)
            archive = done
            selected = emptySet()
            result = Result(out.place, out.files, created = false, note = out.note, archives = listOfNotNull(open.source.takeIf { out.whole }))
        }
    }

    /** All the archives picked in a list, each into a folder of its own. */
    fun extractSelected() {
        val sources = selected.map(::File).sortedWith(compareBy(Storage.natural) { it.path })
        work(R.string.extracting) {
            val out = mutableListOf<Pair<File, Unpacked>>()
            val troubles = mutableListOf<String>()
            val passwords = mutableListOf<String>()
            for ((i, source) in sources.withIndex()) {
                stage = if (sources.size > 1) i + 1 to sources.size else null
                try {
                    val done = unlock(source, passwords) {
                        // The sizes of the archives still to come are not known, so there is no whole to show a part of.
                        if (sources.size == 1) advance(it) else advance(Step((i * 100 + it.percent) / sources.size))
                    }
                    out += source to done
                    done.note?.let { troubles += "${source.name}: $it" }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    troubles += "${source.name}: ${describe(e)}"
                } catch (e: OutOfMemoryError) {
                    troubles += "${source.name}: ${describe(e)}"
                }
            }
            val note = troubles.joinToString("\n\n").ifEmpty { null }
            if (out.isEmpty()) throw ArchiveError(note.orEmpty())
            selected = emptySet()
            val home = out.map { it.first.parentFile ?: root }.distinct().singleOrNull() ?: root
            result = Result(
                if (out.size == 1) out[0].second.place else home, out.flatMap { it.second.files }, created = false, note = note,
                archives = out.filter { it.second.whole }.map { it.first }, done = if (sources.size > 1) out.size to sources.size else null,
            )
        }
    }

    /** Tries the passwords that fitted the archives before, then asks. */
    private suspend fun unlock(source: File, passwords: MutableList<String>, progress: (Step) -> Unit): Unpacked {
        suspend fun attempt(password: String?): Unpacked {
            val content = archiver.open(source, password)
            if (password == null && content.entries.any { it.encrypted }) throw PasswordNeeded(false)
            return unpack(OpenArchive(source, source.parentFile ?: root, content), emptyList(), progress)
        }
        for (password in listOf(null) + passwords) try { return attempt(password) } catch (_: PasswordNeeded) {}
        var wrong = false
        while (true) {
            val answer = CompletableDeferred<String?>()
            askPassword = AskPassword(wrong, source.name) { answer.complete(it) }
            val asked = SystemClock.elapsedRealtime()
            val password = answer.await() ?: throw ArchiveError(app.getString(R.string.password_skipped))
            // The time left is counted from the work, not from the typing.
            since += SystemClock.elapsedRealtime() - asked
            try { return attempt(password).also { passwords += password } } catch (_: PasswordNeeded) { wrong = true }
        }
    }

    /** @property whole nothing is missing, so the archive is not needed any more */
    private class Unpacked(val place: File, val files: List<File>, val note: String?, val whole: Boolean)

    private suspend fun unpack(open: OpenArchive, picked: List<String>, progress: (Step) -> Unit): Unpacked {
        val content = open.content
        val wanted = content.files(picked)
        val need = wanted.sumOf { it.size ?: 0 }
        checkPlace(open.home)
        val free = withContext(Dispatchers.IO) { open.home.usableSpace }
        if (need > free) throw ArchiveError(app.getString(R.string.no_space, Formatter.formatShortFileSize(app, need), Formatter.formatShortFileSize(app, free)))
        val single = Listing.children(content.entries, "").singleOrNull()?.isFolder == true
        val target = destination(open)
        val parts = temporary(open.home)
        var done = false
        try {
            withContext(Dispatchers.IO) { parts.mkdirs() }
            // One bad file is no reason to throw away the good ones.
            val problem = try {
                archiver.extract(content, parts, picked, progress)
                null
            } catch (e: ArchiveError) {
                checkPlace(open.home)
                if (withContext(Dispatchers.IO) { parts.walk().none { it.isFile } }) throw e
                e
            }
            checkPlace(open.home)
            val (place, files) = withContext(Dispatchers.IO) {
                val out = parts.walk().filter { it.isFile }.toList()
                if (wanted.isNotEmpty() && out.isEmpty()) throw ArchiveError(app.getString(R.string.no_file))
                // Names on the phone may differ from those in the archive.
                val alone = if (lone(content, picked) != null) out.singleOrNull() else null
                if (alone != null) {
                    val to = Storage.free(open.home, alone.name)
                    check(alone.renameTo(to)) { app.getString(R.string.no_place) }
                    return@withContext open.home to listOf(to)
                }
                val inner = if (single) parts.listFiles()?.singleOrNull()?.takeIf { it.isDirectory } else null
                val to = if (inner != null) Storage.free(open.home, inner.name, folder = true) else target
                check((inner ?: parts).renameTo(to)) { app.getString(R.string.no_place) }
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
            return Unpacked(place, files, note, whole = problem == null && missing <= 0 && picked.isEmpty() && !content.damaged && ours(open.source) && !Storage.isSplit(open.source))
        } finally {
            discard(parts, done)
        }
    }

    /** A card can be pulled out at any moment, and everything after that fails with words of no help. */
    internal suspend fun checkPlace(home: File) {
        if (!withContext(NonCancellable + Dispatchers.IO) { home.isDirectory && Environment.getExternalStorageState(home) !in GONE }) throw ArchiveError(app.getString(R.string.no_place))
    }

    /** Work goes on under a name of its own, so what is half done never looks done. It is written down for the case the app is killed. */
    internal fun temporary(home: File): File = home.resolve("$TEMPORARY${System.currentTimeMillis()}.part").also { remember(unfinished + it.path) }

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

    fun openPlace() {
        val done = result ?: return
        browse(if (done.created) done.place.parentFile ?: root else done.place)
    }

    fun openResult(file: File) = when {
        Storage.isArchive(file.name) -> openArchive(file)
        Preview.shows(file.name, file.length()) -> look(file, result?.files.orEmpty())
        !show(file) -> message = app.getString(R.string.no_app)
        else -> {}
    }

    fun share() { result?.let { send(it.files) } }

    /** Folders do not travel between apps, so the button is there for files only. */
    fun shareSelected() { send(selected.map(::File).filter { it.isFile }.ifEmpty { return }) }

    private fun send(files: List<File>) {
        val uris = ArrayList(files.take(SHARED).map { Storage.shareable(app, it) })
        val send = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0]).setType(Storage.mime(files[0].name))
        else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris).setType("*/*")
        send.clipData = ClipData.newRawUri("", uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        app.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    fun deleteArchives() {
        val done = result ?: return
        val left = done.archives.filter { !it.delete() }
        result = done.copy(archives = left)
        archive = null
        tidy()
        if (left.isEmpty()) message = done.archives.singleOrNull()?.let { app.getString(R.string.deleted, it.name) } ?: app.getString(R.string.deleted_all, done.archives.size)
        else error = app.getString(R.string.not_deleted)
    }

    // --- compressing

    fun compressSelected() {
        val at = folder ?: return
        val sources = selected.map(::File).filter { it.exists() }.sortedWith(compareBy(Storage.natural) { it.path })
        // Deleted behind our back.
        if (sources.isEmpty()) { selected = emptySet(); refresh(); return }
        // The storage itself has a number for a name, and files from all over share no folder.
        val home = at.name.takeIf { up(at) != null && cards.none { it.folder == at } && sources.all { it.parentFile == at } } ?: app.getString(R.string.files)
        val name = sources.singleOrNull()?.let { if (it.isDirectory) it.name else it.nameWithoutExtension } ?: home
        creating = NewArchive(sources, at, name.trimStart('.'))
    }

    fun change(new: NewArchive) { creating = new }
    fun dropNew() { creating = null; tidy() }

    fun create() {
        val new = creating ?: return
        val title = new.name.trim() + if (new.sevenZ) ".7z" else ".zip"
        // Pieces of another archive would mix with the new ones.
        val taken = new.home.list().orEmpty().any { it == title || it.startsWith("$title.") && it.drop(title.length + 1).all(Char::isDigit) }
        if (taken) { error = app.getString(R.string.exists); return }
        creating = null
        work(R.string.compressing) {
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
                    made.zip(targets).forEach { (file, target) -> check(file.renameTo(target)) { app.getString(R.string.no_place) } }
                    targets
                }
                done = true
                selected = emptySet()
                result = Result(files.first(), files, created = true, note = if (files.size > 1) app.getString(R.string.in_pieces, files.size) else null, archives = emptyList())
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
    }

    /** Comes from the threads that do the work. */
    internal fun advance(step: Step) {
        percent = step.percent
        moved = if (step.files != null && step.total != null && step.total > 0) step.files.coerceAtMost(step.total) to step.total else null
        WorkService.progress(app, step.percent)
    }

    internal fun work(@StringRes title: Int, retry: ((String) -> Unit)? = null, block: suspend () -> Unit) {
        if (job?.isActive == true) { error = app.getString(R.string.busy); return }
        // Another app may hand over an archive while a question about the last one is still on screen.
        askPassword = null
        percent = 0
        moved = null
        stage = null
        since = SystemClock.elapsedRealtime()
        busy = title
        WorkService.start(app, app.getString(title))
        job = viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: PasswordNeeded) {
                if (retry != null) askPassword(e.wrong, retry) else error = e.toString()
            } catch (e: Exception) {
                error = describe(e)
            } catch (e: OutOfMemoryError) {
                error = describe(e)
            } finally {
                busy = null
                incoming = null
                // A question from the middle of cancelled work has nobody to answer to.
                if (askPassword?.archive != null) askPassword = null
                tidy()
                WorkService.stop(app)
                refresh()
            }
        }
    }

    private fun describe(e: Throwable): String = when {
        e is TooManyFiles || e is OutOfMemoryError -> app.getString(R.string.too_many)
        e is ArchiveError && e.onlyLinks -> app.getString(R.string.no_links)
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
        /** The folders of a card are still seen for a while after nothing can be written there. */
        private val GONE = setOf(Environment.MEDIA_EJECTING, Environment.MEDIA_UNMOUNTED, Environment.MEDIA_REMOVED, Environment.MEDIA_BAD_REMOVAL)
        /** More files do not fit into one message between apps. */
        const val SHARED = 100
        private const val KEPT = 300L shl 20
        private const val TEMPORARY = ".larchik-"
        private const val UNFINISHED = "parts"
    }
}
