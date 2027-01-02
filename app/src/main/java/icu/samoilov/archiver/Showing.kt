package icu.samoilov.archiver

import icu.samoilov.archiver.engine.sweep
import android.os.Environment
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewModelScope
import icu.samoilov.archiver.ArchiverModel.Document
import icu.samoilov.archiver.ArchiverModel.Page
import icu.samoilov.archiver.ArchiverModel.Pictures
import icu.samoilov.archiver.ArchiverModel.Shown
import icu.samoilov.archiver.ArchiverModel.Viewing
import icu.samoilov.archiver.engine.Archive
import icu.samoilov.archiver.engine.ArchiveError
import icu.samoilov.archiver.engine.Entry
import icu.samoilov.archiver.engine.NameEncoding
import icu.samoilov.archiver.install.appFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/** What is on show over the list: pictures, texts, documents, players, and the copies made for them. */
internal class Showing(private val app: Application, private val model: ArchiverModel) {
    /** The new picture takes the place of the old one on the screen, to be looked at and sent. */
    internal fun painted(file: File) {
        model.painting = null
        if (model.viewing !is Pictures) return
        stopViewing()
        model.viewing = Pictures(listOf(Shown(file)), 0, null)
    }
    /** Texts are cut into lines as wide as the screen. */
    var wrap by mutableStateOf(model.settings.getBoolean("wrap", true)); private set

    internal val sharedTracks = mutableSetOf<File>()

    internal fun rememberShares() {
        // Remember just the folder. Track names can come from an encrypted archive.
        model.settings.edit().putStringSet("sharedTracks", sharedTracks.mapTo(mutableSetOf()) { it.name }).apply()
    }

    internal suspend fun stillShared(folder: File): Boolean = withContext(Dispatchers.IO) {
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

    internal var goal: ArchiverModel.Goal? = null

    /** Shows what sounds now, or goes on with what was listened to last. */
    internal fun openPlayer(play: Boolean = true) {
        val now = Sound.view
        if (now != null) { if (model.viewing == null && now.folder == null) model.viewing = now; return }
        val last = Sound.last ?: return
        model.viewModelScope.launch {
            val view = playback(last, app) ?: return@launch
            view.play = play
            if (model.viewing == null && Sound.view == null) model.viewing = view
        }
    }

    /**
     * By the icon for music: what sounds now, or what was listened to last, or the folder for music from its beginning.
     * It stays silent until it is asked to play. Going back leads out of the app, as from what another app has sent.
     */
    internal fun openMusic() {
        if (unfinishedEdit()) return
        val shown = model.viewing
        if (model.busy == null && shown is Playback && shown.folder == null && !shown.video && shown === Sound.view) { visiting = shown; model.about = false; model.tools.close(); return }
        model.shortcut(model.lastFolder)
        model.viewModelScope.launch {
            val now = Sound.view?.takeIf { it.folder == null && !it.video }
            val view = now ?: Sound.recalled()?.let { playback(it, app) }
                ?: playback(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), true)
            if (!model.folders.hasAccess || model.busy != null || model.viewing != null) return@launch
            if (view == null) { model.message = app.getString(R.string.no_music); return@launch }
            if (view !== Sound.view) view.play = false
            model.viewing = view
            visiting = view
        }
    }

    /** By the icon of Larchik itself: whoever has come by the other one wants the files now. The music plays on. */
    internal fun leaveMusic() { if (model.viewing is Playback && visiting === model.viewing && (model.viewing as Playback).folder == null) stopViewing() }

    /** The folder for music with all its folders, at random, from where it was left. */
    internal fun playMusic() {
        val music = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
        if (Sound.view?.let { it.top == music && it.deep } == true) { Sound.whole(); openPlayer(); return }
        val left = Sound.last?.takeIf { it.top == music && it.deep }
        model.viewModelScope.launch {
            val last = left?.takeIf { withContext(Dispatchers.IO) { it.file.isFile } }
            val view = playback(music, true, last?.file, last?.position)
            if (model.viewing != null) return@launch
            if (view == null) { model.message = app.getString(R.string.no_music); return@launch }
            if (last == null) { val at = view.items.indices.random(); view.items[at].file?.let { view.move(at, it) } }
            // Nobody has chosen this very file: a broken one is passed over.
            view.auto = true
            Sound.endless()
            model.viewing = view
        }
    }

    internal fun playFolder(folder: File) {
        val same = model.active.sameList()
        model.viewModelScope.launch {
            val view = playback(folder, true)
            if (!same() || model.viewing != null) return@launch
            if (view == null) model.message = app.getString(R.string.no_sounds) else model.viewing = view
        }
    }

    fun wrapLines(on: Boolean) { wrap = on; model.settings.edit().putBoolean("wrap", on).apply() }

    internal fun openRecent(file: File) {
        if (readable(file.name)) look(file, listOf(file)) else model.openArchive(file)
    }

    internal fun openShelf(file: File) = look(file, listOf(file))

    /** What another app sends must not sweep away a drawing or pages not saved yet. */
    internal fun unfinishedEdit(): Boolean {
        val book = model.documents.book
        val open = model.painting?.changed == true || book != null && (book.list.canUndo || book.scan && book.list.pages.isNotEmpty() || book.hasInk)
        if (open) model.error = app.getString(R.string.finish_edit)
        return open
    }

    fun openUri(uri: Uri, type: String? = null) { if (!unfinishedEdit()) openIncoming(uri, type) }

    private fun openIncoming(uri: Uri, type: String?) = model.work(R.string.opening) {
        val still = model.documents.current()
        val search = inside
        search?.finish()
        if (!still() || inside !== search) return@work
        val original = withContext(Dispatchers.IO) { Storage.original(app, uri, model.root)?.takeIf { Preview.shows(it.name) } }
        if (original != null) { showIncoming(original, null, null); return@work }
        val file = withContext(Dispatchers.IO) {
            val part = model.scratch.temporary()
            try {
                val copy = Storage.copyShared(app, listOf(uri), part, viewType = type.orEmpty()).second.single()
                // FileProvider can lend copies from opened to another reader.
                val home = if (Preview.shows(copy.name)) model.opened else model.received
                home.mkdirs()
                val dir = home.resolve(System.nanoTime().toString())
                ensureActive()
                java.nio.file.Files.move(part.toPath(), dir.toPath())
                dir.resolve(copy.name)
            } finally { model.scratch.discard(part, true) }
        }
        if (!still() || inside !== search) return@work
        if (Preview.shows(file.name)) { showIncoming(file, file.parentFile, uri.toString()); return@work }
        inside = null
        model.incoming = file.parentFile
        model.inspectFile(this, file, Storage.downloads)
    }

    /** What another app asked to show. Going back from it leads to that app. */
    internal var visiting by mutableStateOf<Viewing?>(null); private set

    /** @param folder with the copy, null when it is the file itself */
    private suspend fun showIncoming(file: File, folder: File?, uri: String?) {
        val still = model.documents.current()
        model.incoming = folder
        if (uri != null) model.documents.origins[file] = uri
        val next = try {
            val around = if (folder != null) listOf(file) else withContext(Dispatchers.IO) {
                file.parentFile?.listFiles().orEmpty().filter { ensureActive(); it.isFile && (model.folders.hidden || !it.isHidden || it == file) }.sortedWith(compareBy(Storage.natural) { it.name }).ifEmpty { listOf(file) }
            }
            viewOf(file, around, folder, uri)
        } catch (e: Throwable) {
            if (folder != null) withContext(NonCancellable + Dispatchers.IO) { folder.sweep() }
            throw e
        }
        if (!still()) {
            (next as? Document)?.pages?.close()
            throw CancellationException()
        }
        if (next == null) return
        stopViewing()
        model.inside = null
        model.cancelPicking()
        model.tools.close()
        model.about = false
        model.viewing = next
        visiting = next
    }

    private suspend fun viewOf(file: File, around: List<File>, folder: File?, uri: String? = null): Viewing? = when {
        readable(file.name) -> Reading(Shown(file), file, folder, uri = uri)
        playable(file.name) -> playback(Shown(file), file, folder, files = around)
        Preview.isViewable(file.name) -> {
            val pictures = around.filter { Preview.isViewable(it.name) && !it.isDirectory }.ifEmpty { listOf(file) }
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
        model.work(R.string.saving, into = home) {
            model.scratch.checkPlace(home)
            val part = model.scratch.temporary(home)
            try {
                val target = withContext(Dispatchers.IO) {
                    model.documents.checkSpace(home, file.length())
                    part.mkdirs()
                    val made = part.resolve("file")
                    file.inputStream().use { input -> made.outputStream().use { output ->
                        val bytes = ByteArray(1 shl 18)
                        while (true) { ensureActive(); val n = input.read(bytes); if (n < 0) break; output.write(bytes, 0, n) }
                    } }
                    Storage.free(home, Storage.safe(file.name)).also { java.nio.file.Files.move(made.toPath(), it.toPath()) }
                }
                model.media.added(target)
                model.message = app.getString(R.string.saved, Storage.place(app, target))
            } finally { model.scratch.discard(part, false) }
        }
    }

    /** @param around what is on screen with it: pictures can be leafed through */
    fun openEntry(entry: Entry, around: List<Entry> = emptyList()) = when {
        entry.isFolder -> model.goTo(entry.path)
        model.active.revision != null -> model.toggle(entry.path)
        Preview.isSum(entry.path) -> model.checking.offerCheck(Shown(entry))
        Preview.isViewable(entry.path) -> look(entry) { folder ->
            val pictures = around.filter { !it.isFolder && Preview.isViewable(it.path) }.ifEmpty { listOf(entry) }
            Pictures(pictures.map(::Shown), pictures.indexOfFirst { it.path == entry.path }.coerceAtLeast(0), folder)
        }
        playable(entry.path) -> look(entry) { folder -> playback(Shown(entry), taken.getValue(entry.path), folder, entries = around) }
        readable(entry.path) -> look(entry) { folder -> Reading(Shown(entry), taken.getValue(entry.path), folder, model.archive) }
        Preview.isPdf(entry.path) -> look(entry) { folder -> document(Shown(entry), taken.getValue(entry.path), folder) }
        Preview.isText(entry.path) -> textEntry(entry)
        else -> openOutside(entry)
    }

    internal fun textEntry(entry: Entry) = look(entry) { folder -> page(Shown(entry), taken.getValue(entry.path), folder) }

    private suspend fun page(item: Shown, file: File, folder: File?, end: Boolean = false, encoding: NameEncoding? = null): Page {
        val (size, bytes) = withContext(Dispatchers.IO) { file.length() to Preview.bytes(file, end, if (Preview.isTable(item.name)) 16 shl 20 else Preview.TEXT.toInt()) }
        return Page(item, file, size, end, bytes, withContext(Dispatchers.Default) { Preview.text(bytes, model.phoneLanguages(), encoding) }, folder)
    }

    /** The other end of a text too long to show whole, in the encoding it is being read in. */
    fun readFrom(end: Boolean) {
        val page = model.viewing as? Page ?: return
        model.viewModelScope.launch {
            val other = try { page(page.item, page.file, page.folder, end, page.text.encoding) } catch (e: java.io.IOException) { model.error = model.describe(e); return@launch }
            if (model.viewing === page) model.viewing = other
        }
    }

    fun copyText(cell: String? = null) {
        val view = model.viewing
        val text = cell ?: (view as? Page)?.text?.whole ?: return
        val name = when (view) {
            is Reading -> view.item.name
            is Page -> view.item.name
            else -> return
        }
        // What goes between apps has to fit into a megabyte, all together.
        if (text.length > ArchiverModel.CLIP) { model.message = app.getString(R.string.too_long); return }
        app.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(name, text))
        model.message = app.getString(R.string.text_copied)
    }

    /** A new file beside the old one, or beside the archive. */
    fun saveUtf8() {
        val page = model.viewing as? Page ?: return
        if (page.text.broken) { model.message = app.getString(R.string.text_broken); return }
        val home = if (page.item.entry != null) model.archive?.home else if (borrowed(page.item)) Storage.downloads else page.file.parentFile
        if (home == null) return
        model.work(R.string.saving, into = home) {
            model.scratch.checkPlace(home)
            val part = model.scratch.temporary(home)
            try {
                val target = withContext(Dispatchers.IO) {
                    part.mkdirs()
                    val name = Storage.safe(page.item.name)
                    val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
                    val made = part.resolve("text").apply { writeBytes(Preview.toUtf8(name, page.text.whole)) }
                    Storage.free(home, name.take(dot) + " (UTF-8)" + name.drop(dot)).also { model.scratch.checkDestination(it); check(made.renameTo(it)) { app.getString(R.string.no_place) } }
                }
                model.media.added(target)
                model.message = app.getString(R.string.saved, Storage.place(app, target))
            } finally { model.scratch.discard(part, false) }
        }
    }

    private suspend fun document(item: Shown, file: File, folder: File?): Document? {
        val panel = model.active
        val key = panel.listKey
        val open = model.archive
        val view = withContext(Dispatchers.IO) { model.documents.read(item, file, folder, open) }
        if (model.active !== panel || key != panel.listKey || open !== model.archive) { view?.pages?.close(); throw CancellationException() }
        if (view != null) return view
        if (!show(file)) model.message = app.getString(R.string.no_app)
        return null
    }

    /** A file of the phone. It is shown from where it lies and is never touched. */
    internal fun look(file: File, around: List<File>) {
        if (readable(file.name)) { model.viewing = Reading(Shown(file), file, null); return }
        val panel = model.active
        val same = panel.sameList()
        val done = model.result
        val compare = model.comparison
        fun current() = model.active === panel && same() && model.result === done && model.comparison === compare
        if (playable(file.name)) {
            model.viewModelScope.launch {
                val next = playback(Shown(file), file, null, files = around)
                if (current() && model.viewing == null) model.viewing = next
            }
        } else if (Preview.isViewable(file.name)) {
            model.viewModelScope.launch {
                val pictures = withContext(Dispatchers.IO) {
                    around.filter { ensureActive(); Preview.isViewable(it.name) && !it.isDirectory }.ifEmpty { listOf(file) }
                }
                if (current() && (model.archive == null || done != null || compare != null))
                    model.viewing = Pictures(pictures.map(::Shown), pictures.indexOf(file).coerceAtLeast(0), null)
            }
        } else {
            model.work(R.string.opening) {
                val next = if (Preview.isPdf(file.name)) document(Shown(file), file, null) else page(Shown(file), file, null)
                if (current()) model.viewing = next
                else if (next is Document) next.pages.close()
            }
        }
    }

    /** Files taken out for [viewing], by their place in the archive. */
    private var taken = LinkedHashMap<String, File>()
    private val taking = Mutex()

    internal fun look(entry: Entry, show: suspend (File) -> Viewing?) = model.active.look(entry, model.archive?.content?.password, show)

    internal fun Panel.look(entry: Entry, password: String?, show: suspend (File) -> Viewing?) {
        val open = archive ?: return
        if (entry.encrypted && password == null) { model.askPassword = question(false) { look(entry, it, show) }; return }
        model.work(R.string.opening, { look(entry, it, show) }, panel = this) {
            val still = model.documents.current()
            val content = open.content.copy(password = password)
            val folder = model.opened.resolve(System.nanoTime().toString()).also { copies += it }
            try {
                val file = take(content, entry, folder) ?: throw ArchiveError(app.getString(R.string.no_file))
                if (!still()) throw CancellationException()
                taken = linkedMapOf(entry.path to file)
                archive = open.copy(content = content)
                val current = model.documents.current()
                val next = show(folder)
                if (!current()) { if (next is Document) next.pages.close(); throw CancellationException() }
                model.viewing = next
            } catch (e: Throwable) {
                withContext(NonCancellable + Dispatchers.IO) { folder.sweep() }
                throw e
            }
        }
    }

    internal suspend fun take(content: Archive, entry: Entry, folder: File): File? {
        val target = folder.resolve(System.nanoTime().toString())
        if (entry.size != null && playable(entry.path)) {
            val free = withContext(Dispatchers.IO) { app.cacheDir.usableSpace }
            if (entry.size > free) throw ArchiveError(model.words(R.string.no_space, Storage.size(app, entry.size), Storage.size(app, free)))
        }
        try {
            model.archiver.extract(content, target, listOf(entry.path), progress = model::advance)
        } catch (e: ArchiveError) {
            if (withContext(Dispatchers.IO) { target.walk().none { it.isFile } }) throw e
            model.message = app.getString(R.string.extracted_partly, e.message)
        }
        return withContext(Dispatchers.IO) { target.walk().firstOrNull { it.isFile } }
    }

    /** The next picture. One at a time: leafing fast must not start ten programs. */
    suspend fun picture(item: Shown, folder: File?): File? = item.file ?: taking.withLock {
        val entry = item.entry ?: return null
        if (folder == null) return null
        val open = model.archive ?: return null
        // Closed while this one waited for its turn.
        if (model.viewing?.folder != folder) return null
        taken[entry.path] ?: try {
            // A few hundred photos are not to fill the phone.
            while (taken.size > 1 && withContext(Dispatchers.IO) { taken.values.sumOf { it.length() } } > ArchiverModel.KEPT) taken.remove(taken.keys.first())?.delete()
            take(open.content, entry, folder)?.also { taken[entry.path] = it }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
    }

    /** What is on the screen for [file]: a drawing is first made into a PNG by a program of its own. */
    suspend fun decode(file: File): ImageBitmap? {
        if (!Preview.isDrawing(file.name)) return withContext(Dispatchers.IO) { Preview.picture(file) }
        val made = model.opened.resolve("drawn-${System.nanoTime()}.png")
        return try {
            withContext(Dispatchers.IO) {
                model.opened.mkdirs()
                model.documents.docs.svg(file, made, Preview.SIDE)
                Preview.picture(made)
            }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        finally { withContext(NonCancellable + Dispatchers.IO) { made.delete() } }
    }

    /** The copy stays after its page is closed, for as long as the other app may read it. */
    private fun lend(item: Shown) {
        val folder = model.viewing?.folder ?: return
        if (borrowed(item) && sharedTracks.add(folder)) rememberShares()
    }

    fun shareShown(item: Shown) {
        item.file?.takeUnless { borrowed(item) && playable(item.name) }?.let { lend(item); shareSelected(listOf(it)); return }
        if (playable(item.name)) {
            // The archive at this path may no longer be the one we played.
            val view = model.viewing as? Playback ?: return
            val file = view.share(item) ?: return
            if (view.folder != null && sharedTracks.add(view.folder)) rememberShares()
            shareSelected(listOf(file))
            return
        }
        val (open, entry) = (model.archive ?: return) to (item.entry ?: return)
        val shown = model.viewing
        model.work(R.string.opening) {
            val file = take(open.content, entry, model.opened.resolve(System.nanoTime().toString()).also { copies += it })
            if (model.active === this && archive === open && model.viewing === shown) send(listOf(file ?: throw ArchiveError(model.words(R.string.no_file))))
        }
    }

    fun readAs(encoding: NameEncoding) {
        val page = model.viewing as? Page ?: return
        model.viewModelScope.launch {
            val text = withContext(Dispatchers.Default) { Preview.text(page.bytes, emptyList(), encoding) }
            if (model.viewing === page) model.viewing = Page(page.item, page.file, page.size, page.end, page.bytes, text, page.folder)
        }
    }

    internal fun stopViewing() {
        model.documents.leave()
        val closed = model.viewing ?: return
        model.viewing = null
        visiting = null
        model.painting = null
        if (closed is Playback && (closed.folder != null || closed.video || !Sound.playing)) Sound.stop(closed)
        if (closed is Pictures && model.archive == null && model.result == null && model.comparison == null)
            model.selected = visibleSelection(model.selected, model.active.search?.info ?: model.active.page.info, model.choosing)
        if (closed is Document) model.viewModelScope.launch { closed.pages.close() }
        val folder = closed.folder ?: return
        // A recipient may still be reading after the player and the archive close.
        if (folder in sharedTracks) {
            val last = (closed as? Playback)?.source
            model.viewModelScope.launch {
                if (last != null && last !in closed.shared) withContext(Dispatchers.IO) { last.delete() }
                // Nobody was chosen, or the one who was has finished.
                if (!stillShared(folder)) {
                    sharedTracks -= folder
                    rememberShares()
                    withContext(Dispatchers.IO) { folder.sweep() }
                }
            }
            return
        }
        // After the picture on its way, or it would come out into a folder already deleted.
        model.viewModelScope.launch { taking.withLock { withContext(Dispatchers.IO) { folder.sweep() } } }
    }

    fun openOutside(item: Shown) {
        item.entry?.let { openOutside(it); return }
        lend(item)
        if (item.file?.let(::show) == false) model.message = app.getString(R.string.no_app)
    }

    /** Takes one file out into the cache and lets the app that knows it show it. */
    fun openOutside(entry: Entry, password: String? = model.archive?.content?.password) = model.active.openOutsideHere(entry, password)

    private fun Panel.openOutsideHere(entry: Entry, password: String?) {
        val open = archive ?: return
        if (entry.encrypted && password == null) { model.askPassword = question(false) { openOutsideHere(entry, it) }; return }
        model.work(R.string.opening, { openOutsideHere(entry, it) }, panel = this) {
            val content = open.content.copy(password = password)
            val file = take(content, entry, model.opened.resolve(System.nanoTime().toString()).also { copies += it })
            archive = open.copy(content = content)
            when {
                file == null -> model.error = app.getString(R.string.no_file)
                model.installs.review(file) { innerPaths[file] = entry.path; model.open(this, file, open.home, checkNotNull(archive)) } -> {}
                Storage.isArchive(file.name) && !readable(file.name) -> { innerPaths[file] = entry.path; model.load(this, file, open.home, checkNotNull(archive)) }
                !show(file) -> model.message = app.getString(R.string.no_app)
            }
        }
    }

    /** @return false when no app on the phone knows such files. */
    internal fun show(file: File): Boolean = if (file.appFile()) false else try {
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(Storage.shareable(app, file), Storage.mime(file.name))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val target = if (Preview.shows(file.name)) Intent.createChooser(intent, null).putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS,
            arrayOf(android.content.ComponentName(app, MainActivity::class.java))) else intent
        app.startActivity(target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: ActivityNotFoundException) { false }

    internal fun openCompared(file: File) {
        if (Preview.isSum(file.name)) model.checking.offerCheck(Shown(file))
        else if (Preview.shows(file.name)) look(file, listOf(file))
        else if (!show(file)) model.message = model.words(R.string.no_app)
    }

    fun openResult(file: File) = when {
        Preview.isSum(file.name) -> model.checking.offerCheck(Shown(file))
        Preview.shows(file.name) -> look(file, model.result?.files.orEmpty())
        Storage.isArchive(file.name) -> model.openArchive(file)
        !show(file) -> model.message = app.getString(R.string.no_app)
        else -> {}
    }

    fun share() { model.result?.let { shareSelected(it.files) } }

    /** Folders do not travel between apps, so the button is there for files only. */
    fun shareSelected(files: List<File> = model.selected.map(::File)) { model.viewModelScope.launch { send(files) } }

    internal fun shareLimit(count: Int) {
        model.error = model.words(R.string.share_limit, app.resources.getQuantityString(R.plurals.files, count, count), ArchiverModel.SHARED)
    }

    internal suspend fun send(files: List<File>) {
        val all = ArchiverModel.toShare(files)
        if (all.isEmpty()) {
            if (files.isNotEmpty()) shareLimit(files.size)
            return
        }
        val panel = model.active
        val same = panel.sameList()
        val picked = model.selected
        val done = model.result
        val shown = model.viewing
        val uris = withContext(Dispatchers.IO) {
            all.mapTo(ArrayList()) {
                ensureActive()
                try {
                    if (!it.isFile) return@withContext null
                    Storage.shareable(app, it)
                } catch (_: RuntimeException) { return@withContext null }
            }
        }
        if (model.active !== panel || !same() || model.selected != picked || model.result !== done || model.viewing !== shown) return
        if (uris == null) { model.error = model.words(R.string.share_missing); return }
        if (!fitsShare(uris.map { it.toString() })) { model.error = model.words(R.string.share_long); return }
        try {
            val send = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0]).setType(Storage.mime(files[0].name))
            else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris).setType("*/*")
            send.clipData = ClipData.newRawUri("", uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            app.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: Exception) { model.error = model.words(R.string.share_failed) }
    }
}
