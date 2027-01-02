package icu.samoilov.archiver

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewModelScope
import icu.samoilov.archiver.engine.ArchiveError
import icu.samoilov.archiver.engine.Step
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import icu.samoilov.archiver.read.isTable
import icu.samoilov.archiver.read.openBook
import icu.samoilov.archiver.read.reads
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.security.MessageDigest

/** What can be done to the files in "All files". The work itself is in [Disk] and [Trash]. */
class FileActions(private val app: Application, private val model: ArchiverModel) {
    private val settings = app.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Files on their way to a folder yet to be found. Meanwhile the lists work as ever. */
    data class Carried(val files: List<File>, val copy: Boolean) {
        val from = files.firstOrNull()?.parentFile?.takeIf { parent -> files.all { it.parentFile == parent } }
        fun canPut(folder: File) = Disk.ordinary(folder) && (copy || from != folder)
    }
    var carried by mutableStateOf<Carried?>(null); private set
    /** Where files were put lately, the last one first. */
    var places by mutableStateOf(settings.getString("places", null).orEmpty().lines().filter { it.isNotEmpty() }.map(::File)); private set

    data class Ask(val names: List<String>, val answer: (Boolean?) -> Unit)
    var askMerge by mutableStateOf<Ask?>(null); private set

    /** Just thrown away, and one tap brings it back. */
    var thrown by mutableStateOf<List<Trash.Thrown>>(emptyList()); internal set
    /** Just moved or renamed, and one tap takes it back. */
    internal data class Step(val moves: List<Disk.Moved>, val renamed: Boolean)
    internal var step by mutableStateOf<Step?>(null); private set
    val canUndo get() = thrown.isNotEmpty() || step != null
    /** What is in the trash, or null when it is not on screen. */
    var trash by mutableStateOf<List<Trash.Thrown>?>(null); private set

    internal var readingTrash by mutableStateOf(false); private set
    private var trashJob: Job? = null

    /** @property found null until the first ones come */
    internal data class Search(
        val text: String, val chips: Set<Filter> = emptySet(), val found: List<File>? = null,
        val running: Boolean = false, val info: Map<File, FileInfo> = emptyMap(),
    ) {
        var waiting: Set<String> = emptySet()
    }
    internal val search get() = model.active.search
    internal val more get() = model.active.more
    internal fun continueSearch() = with(model.active) { more?.complete(Unit); more = null }

    var properties by mutableStateOf<File?>(null)

    /** @return whether there was something to go back from. */
    fun back(): Boolean {
        when {
            trash != null -> { trashJob?.cancel(); trash = null; readingTrash = false }
            search != null && (model.selected.isEmpty() || model.choosing) -> endSearch()
            carried != null && model.folder == model.root -> carried = null
            else -> return false
        }
        return true
    }

    /** Called when another folder comes on screen. */
    fun leave() { endSearch(); forget() }
    private fun forget() { thrown = emptyList(); step = null }

    private fun system(file: File) = file.name == "Android" && model.folders.storage(file) == file.parentFile
    private fun picked(): List<File>? {
        val files = model.selected.map(::File).sortedWith(compareBy(Storage.natural) { it.path })
        // Apps keep their own things there, and Android would not let it go anyway.
        return if (files.any(::system)) { model.error = app.getString(R.string.system_folder); null } else files
    }

    // --- moving and copying

    fun carry(copy: Boolean) {
        val files = if (copy) model.selected.map(::File) else picked() ?: return
        forget()
        carried = Carried(files, copy)
        model.dropPicked()
    }
    fun dropCarried() { carried = null }

    fun put() {
        val folder = model.folder ?: return
        val pending = carried ?: return
        if (pending.canPut(folder)) put(pending.files, folder, pending.copy)
    }

    internal fun put(files: List<File>, into: File, copy: Boolean, from: Panel? = null) {
        if (files.isEmpty()) return
        if (!copy && files.any(::system)) { model.error = app.getString(R.string.system_folder); return }
        model.work(if (copy) R.string.copying else R.string.moving, panel = from ?: model.active, into = into) {
            val origin = folder
            val query = search
            forget()
            val moves = mutableListOf<Disk.Moved>()
            var merged = false
            model.scratch.checkPlace(into)
            if (withContext(Dispatchers.IO) { files.any { !it.exists() } }) throw ArchiveError(app.getString(R.string.share_missing))
            if (withContext(Dispatchers.IO) { files.any { Disk.within(into, it) } }) throw ArchiveError(app.getString(R.string.into_itself))
            val names = withContext(Dispatchers.IO) { Disk.namesakes(files.filter { it.parentFile != into }, into) }
            val merge = if (names.isEmpty()) false else {
                val answer = CompletableDeferred<Boolean?>()
                askMerge = Ask(names) { askMerge = null; answer.complete(it) }
                try { answer.await() } finally { askMerge = null } ?: throw kotlinx.coroutines.CancellationException()
            }
            // Within one storage files only change their folder, and that takes neither time nor room.
            val far = copy || files.any { model.folders.storage(it) != model.folders.storage(into) }
            val total = if (far) withContext(Dispatchers.IO) { Disk.size(files) } else 0
            val free = withContext(Dispatchers.IO) { into.usableSpace }
            if (total > free) throw ArchiveError(app.getString(R.string.no_space, Storage.size(app, total), Storage.size(app, free)))
            model.scratch.checkPlace(into)
            val part = model.scratch.temporary(into)
            var done = false
            try {
                val report = { bytes: Long -> if (total > 0) model.advance(Step((bytes * 100 / total).toInt().coerceAtMost(99), bytes, total)) }
                var pins = model.folders.pins
                val result = try {
                    withContext(Dispatchers.IO) {
                        Disk.bring(files, into, part, copy, !copy, merge, report, model.scratch.privateFolders, { old, new -> pins = pins.moved(old, new) }, model.media::changed) { if (it == null) merged = true else moves += it }
                    }
                } finally {
                    model.folders.movedPins(pins)
                    // Also what had gone before a trouble or a cancel.
                    if (moves.isNotEmpty() && !merged) step = Step(moves, false)
                }
                done = true
                if (from == null) carried = null else if (folder == origin && archive == null && search === query) {
                    selected -= files.map { it.path }.toSet()
                    if (selected.isEmpty()) selecting = false
                }
                remember(into)
                // The line with the way back says the same.
                if (step == null || model.selected.isNotEmpty() || carried != null) model.message = app.getString(if (copy) R.string.copied else if (merged) R.string.moved_merged else R.string.moved, result.files.size)
                if (result.left.isNotEmpty()) model.error = app.getString(R.string.originals_stay, result.left.take(5).joinToString("\n"))
            } catch (e: IOException) {
                // A card pulled out on the way, from either end, is the one trouble with plain words for it. Android knows of it a little later.
                delay(1000)
                (files.mapNotNull { it.parentFile } + into).distinct().forEach { model.scratch.checkPlace(it) }
                throw e
            } finally {
                model.scratch.discard(part, done)
            }
        }
    }

    internal var conflicts by mutableStateOf<Ask?>(null); private set

    internal fun importFiles(uris: List<Uri>, into: File, release: () -> Unit) {
        model.work(R.string.copying, finish = release, into = into) {
            model.scratch.checkPlace(into)
            val part = model.scratch.temporary(into)
            try {
                val files = withContext(Dispatchers.IO) {
                    Storage.copyShared(app, uris, part, into = into) { bytes, total ->
                        if (total > 0) model.advance(Step((bytes * 100 / total).toInt().coerceIn(0, 99), bytes, total))
                    }.second
                }
                val names = withContext(Dispatchers.IO) { files.map { it.name }.filter { into.resolve(it).exists() } }
                if (names.isNotEmpty()) {
                    val answer = CompletableDeferred<Boolean?>()
                    conflicts = Ask(names) { answer.complete(it) }
                    if (try { answer.await() } finally { conflicts = null } != true) throw kotlinx.coroutines.CancellationException()
                }
                model.scratch.checkPlace(into)
                withContext(Dispatchers.IO) {
                    for (file in files) {
                        ensureActive()
                        val target = Disk.free(into, file.name, false)
                        java.nio.file.Files.move(file.toPath(), target.toPath())
                        model.media.added(target)
                    }
                }
                remember(into)
                model.message = app.getString(R.string.copied, files.size)
            } finally { model.scratch.discard(part, false) }
        }
    }

    private fun remember(place: File) {
        if (place == model.root) return
        places = (listOf(place) + (places - place)).take(PLACES)
        settings.edit().putString("places", places.joinToString("\n") { it.path }).apply()
    }

    // --- names

    /** @return what is wrong with the name, or null. */
    fun rename(file: File, name: String): String? = when {
        system(file) -> app.getString(R.string.system_folder)
        !Disk.allowed(name) -> app.getString(R.string.bad_name)
        else -> {
            model.work(R.string.rename, into = file.parentFile) {
                val at = folder
                val query = search
                val renamed = try { withContext(Dispatchers.IO) { Disk.rename(file, name, model.scratch.privateFolders) } }
                catch (_: IOException) { throw ArchiveError(app.getString(R.string.not_renamed)) }
                if (!renamed) throw ArchiveError(app.getString(R.string.exists))
                val target = file.resolveSibling(name)
                forget()
                if (name != file.name) step = Step(listOf(withContext(Dispatchers.IO) { Disk.Moved(file, target) }), true)
                model.media.changed(file, target)
                model.folders.movedPins(model.folders.pins.moved(file, target))
                if (folder == at && search === query && archive == null) {
                    dropSelection()
                    if (at != null) revealed = target
                }
            }
            null
        }
    }

    internal fun make(name: String, directory: Boolean, picker: ArchiverModel.Picker? = null): String? {
        val at = picker?.folder ?: model.folder ?: return null
        if (!Disk.allowed(name)) return app.getString(R.string.bad_name)
        val made = at.resolve(name)
        val query = search
        model.work(if (directory) R.string.new_folder else R.string.new_file, into = at) {
            withContext(Dispatchers.IO) {
                val part = model.scratch.temporary(at)
                try {
                    if (directory) Files.createDirectory(part.toPath()) else Files.createFile(part.toPath())
                    ensureActive()
                    Files.move(part.toPath(), made.toPath())
                } catch (_: FileAlreadyExistsException) { throw ArchiveError(app.getString(R.string.exists)) }
                catch (_: IOException) { throw ArchiveError(app.getString(if (directory) R.string.no_folder else R.string.no_new_file)) }
                finally { model.scratch.discard(part, true) }
            }
            if (!directory) model.media.added(made)
            if (model.active !== this || model.picker !== picker) return@work
            if (picker != null) model.pickIn(made)
            else if (folder == at && search === query && archive == null) {
                if (directory) model.browse(made, choosing) else {
                    if (!visible(name, model.folders.hidden)) model.folders.showHidden(true)
                    model.reveal(made)
                }
            }
        }
        return null
    }

    // One piece of an archive alone is of no use: they go together.
    internal var confirmRecent by mutableStateOf<Pair<Boolean, List<File>>?>(null)

    internal fun checkRecent(share: Boolean) {
        val panel = model.active
        val picked = panel.selected
        model.viewModelScope.launch {
            val files = withContext(Dispatchers.IO) { Storage.pieces(picked.map(::File)) }
            if (model.active !== panel || !panel.start || panel.selected != picked || panel.inside != null || model.busy != null) return@launch
            if (files.size > picked.size) confirmRecent = share to files else recent(share, files)
        }
    }

    internal fun recent(share: Boolean, files: List<File>) {
        confirmRecent = null
        if (share) model.showing.shareSelected(files) else throwAway(files)
    }

    // --- the trash

    /** @param chosen when it is more than what is picked: an archive goes with all its pieces */
    fun throwAway(chosen: List<File>? = null) {
        if (picked() == null) return
        val files = chosen ?: picked() ?: return
        model.work(R.string.deleting) {
            val gone = mutableListOf<Trash.Thrown>()
            try {
                withContext(Dispatchers.IO) { files.forEach { currentCoroutineContext().ensureActive(); gone += model.trash(it) } }
            } finally {
                // Also what went before a trouble in the middle.
                step = null
                thrown = gone
                dropSelection()
            }
        }
    }

    fun undo() { if (thrown.isNotEmpty()) bringBack(thrown) else step?.let(::stepBack) }

    private fun stepBack(was: Step) {
        val home = was.moves.first().from.parentFile
        model.work(R.string.restoring, into = home) {
            val left = was.moves.toMutableList()
            var pins = model.folders.pins
            try {
                was.moves.mapNotNull { it.from.parentFile }.distinct().forEach { model.scratch.checkPlace(it) }
                withContext(Dispatchers.IO) {
                    Disk.back(was.moves, model.scratch.privateFolders, part = { folder, use ->
                        val part = model.scratch.temporary(folder)
                        var done = false
                        try { use(part); done = true } finally { model.scratch.discard(part, done) }
                    }) {
                        left -= it
                        pins = pins.moved(it.to, it.from)
                        model.media.changed(it.to, it.from)
                    }
                }
                model.message = app.getString(R.string.restored, was.moves.size)
            } catch (e: Disk.NoWayBack) {
                throw ArchiveError(app.getString(when (e.why) {
                    Disk.NoWayBack.Why.Changed -> R.string.undo_changed
                    Disk.NoWayBack.Why.Taken -> R.string.undo_taken
                    Disk.NoWayBack.Why.NoFolder -> R.string.undo_no_folder
                }, e.message))
            } finally {
                model.folders.movedPins(pins)
                // What is not back yet still can go, once the reason is out of the way.
                step = if (left.isEmpty()) null else was.copy(moves = left)
            }
        }
    }

    fun bringBack(items: List<Trash.Thrown>, after: () -> Unit = {}) {
        val home = items.firstOrNull()?.let { it.storage.resolve(it.from).parentFile }
        model.work(R.string.restoring, into = home) {
            try { withContext(Dispatchers.IO) { items.forEach { ensureActive(); model.restore(it) } } }
            finally { thrown = emptyList(); after(); reload() }
            model.message = app.getString(R.string.restored, items.size)
        }
    }

    /** For good, past the trash. The screen has asked already. */
    fun eraseSelected() {
        val files = picked() ?: return
        model.work(R.string.deleting) {
            val left = withContext(Dispatchers.IO) { files.filter {
                currentCoroutineContext().ensureActive()
                val paths = Media.paths(null, it).toList()
                !Disk.erase(it).also { model.media.removed(paths) }
            } }
            dropSelection()
            if (left.isNotEmpty()) throw IOException(app.getString(R.string.not_erased, left.take(5).joinToString("\n") { it.name }))
        }
    }

    fun erase(items: List<Trash.Thrown>) = model.work(R.string.deleting) {
        val left = withContext(Dispatchers.IO) { items.filter { currentCoroutineContext().ensureActive(); !Trash.erase(it) } }
        thrown = emptyList()
        reload()
        if (left.isNotEmpty()) throw IOException(app.getString(R.string.not_erased, left.take(5).joinToString("\n") { it.item.name }))
    }

    fun openTrash() {
        forget()
        trash = emptyList()
        readingTrash = true
        trashJob = model.viewModelScope.launch { reload() }
    }
    private suspend fun reload() {
        if (trash == null) return
        val items = withContext(Dispatchers.IO) { model.folders.storages().flatMap(Trash::list).sortedByDescending { it.time } }
        if (trash != null) { trash = items; readingTrash = false }
    }

    /** What has waited its month goes, also on a card that has just come. */
    suspend fun cleanTrash(storages: List<File>) = withContext(Dispatchers.IO) { storages.forEach { Trash.clean(it) { ensureActive() } } }

    // --- looking for files

    fun startSearch() { if (!model.choosing) model.dropPicked(); model.active.search = Search("") }
    fun endSearch() = model.active.endSearch()

    /** In the folder on screen and below. Finds stay while one of them is being looked at. */
    internal fun find(panel: Panel, text: String, chips: Set<Filter> = panel.search?.chips.orEmpty()): Unit = with(panel) {
        val top = folder ?: return
        searching?.cancel()
        sorting?.cancel()
        more = null
        val changed = search?.text != text || search?.chips != chips
        if (changed) list("search").requestScrollToItem(0)
        val running = text.isNotBlank() || chips.isNotEmpty()
        val hidden = model.folders.hidden
        val query = Search(text, chips, running = running)
        // Nothing waiting for the next batch may be acted on.
        val previous = selected.ifEmpty { search?.waiting.orEmpty() }
        if (running && archive == null && !choosing) query.waiting = previous
        if (changed || search?.found == null || !running) {
            search = query
            if (archive == null && !choosing) selected = emptySet()
        }
        if (!running) return
        var last = selected
        var restore = archive == null && !choosing
        fun publish(files: List<File>, rows: Map<File, FileInfo>, running: Boolean) {
            if (folder != top || search?.text != text || search?.chips != chips) return
            search = query.copy(found = files, running = running, info = rows)
            if (archive == null) {
                if (selected != last) restore = false
                selected = visibleSelection(if (restore) previous else selected, rows, choosing)
                last = selected
            }
            if (!running) sortSearch(panel)
        }
        searching = model.viewModelScope.launch {
            // Not at every letter.
            delay(250)
            val info = HashMap<File, FileInfo>()
            val found = withContext(Dispatchers.IO) {
                val fits = filter(text, chips, System.currentTimeMillis())
                val job = currentCoroutineContext()
                val walk = sequence {
                    val folders = ArrayDeque(listOf(top))
                    while (folders.isNotEmpty()) {
                        job.ensureActive()
                        for (file in folders.removeFirst().listFiles().orEmpty().sortedWith(compareBy(Storage.natural) { it.name })) {
                            job.ensureActive()
                            if (!visible(file.name, hidden)) continue
                            val row = FileInfo.read(file) ?: continue
                            if (row.folder) folders += file
                            if (fits(file, row)) info[file] = row
                            yield(file)
                        }
                    }
                }
                var prefix = emptyList<File>()
                val matches = pages(walk, info::containsKey) { now, pause ->
                    // hasNext may already have read one file beyond this page.
                    val rows = now.associateWith { job.ensureActive(); info.getValue(it) }
                    val wait = if (pause) CompletableDeferred<Unit>() else null
                    val shown = appendMatches(prefix, now)
                    withContext(Dispatchers.Main) { publish(shown, rows, !pause); more = wait }
                    if (wait != null) {
                        wait.await()
                        prefix = withContext(Dispatchers.Main) {
                            val sorted = search?.found ?: shown
                            publish(sorted, rows, true)
                            sorted
                        }
                    }
                }
                appendMatches(prefix, matches)
            }
            publish(found, info, false)
        }
    }

    internal fun sortSearch(panel: Panel) {
        val query = panel.search ?: return
        if (query.running || query.found == null) return
        panel.sorting?.cancel()
        val order = model.folders.order
        panel.sorting = model.viewModelScope.launch {
            val sorted = withContext(Dispatchers.Default) {
                val weights = HashMap<File, Long>()
                if (order.by == ArchiverModel.By.Size) for ((file, row) in query.info) {
                    ensureActive()
                    if (row.folder) weights[file] = this@FileActions.weights.of(file, row.modified).size
                }
                FolderPage(query.found, query.info).sorted(order, weights).files
            }
            if (panel.search === query) panel.search = query.copy(found = sorted)
        }
    }

    // --- all there is to know

    /** @property dimensions of a picture, @property files in a folder with all below, @property packed files in an archive,
     * @property whole false when something inside a folder could not be looked at, so there is more */
    class Facts(val size: Long, val files: Int? = null, val dimensions: String? = null, val encoding: String? = null, val packed: Int? = null, val locked: Boolean = false,
        val title: String = "", val author: String = "", val whole: Boolean = true)

    internal val weights = Weights(count = ::brief)

    /** What the list shows at once, without waiting for a whole folder of photos to be opened. */
    suspend fun brief(file: File): Facts = withContext(Dispatchers.IO) {
        if (file.isDirectory) {
            var (size, count) = 0L to 0
            var whole = true
            walk(file, { whole = false }) { inner, info ->
                if (!info.isDirectory) { size += info.size(); count++; true }
                else inner == file || !inner.name.startsWith(".larchik-", true)
            }
            Facts(size, count, whole = whole)
        } else Facts(file.length(), dimensions = if (Preview.isPicture(file.name)) dimensions(file) else null)
    }

    suspend fun facts(file: File): Facts {
        val brief = brief(file)
        return when {
            file.isDirectory -> brief
            reads(file.name) && !isTable(file.name) -> try {
                openBook(file).use { Facts(brief.size, title = it.title, author = it.author) }
            } catch (_: IOException) { brief } catch (_: OutOfMemoryError) { brief }
            Preview.isText(file.name) -> withContext(Dispatchers.IO) {
                try { Facts(brief.size, encoding = Preview.text(Preview.bytes(file), model.phoneLanguages()).charset) } catch (_: IOException) { brief }
            }
            Storage.isArchive(file.name) -> try { model.archiver.inspect(file, null) { open -> Facts(brief.size, packed = open.entries.count { !it.isFolder }, locked = open.entries.any { it.encrypted }, encoding = open.encoding?.charsetName) } }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: icu.samoilov.archiver.engine.PasswordNeeded) { Facts(brief.size, locked = true) }
                catch (_: Exception) { brief }
            else -> brief
        }
    }

    private fun dimensions(file: File): String? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, options)
        return if (options.outWidth > 0) "${options.outWidth}×${options.outHeight}" else null
    }

    /** A sum among other words: sites and sha256sum put a name beside it. */
    class Sum(val algorithm: String, val value: String)
    fun copiedSum(): Sum? = app.getSystemService(ClipboardManager::class.java).primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.let { sumIn(it.toString()) }

    internal fun copyPaths(files: List<File>) {
        copy(files.joinToString("\n") { it.path })
        // Newer systems say it themselves.
        if (android.os.Build.VERSION.SDK_INT < 33) model.message = app.getString(R.string.copied, files.size)
    }

    /** Whether there is a text or a picture that could become a file. It asks only for the kind: a look at the thing itself is announced to the person. */
    internal fun pastes() = app.getSystemService(ClipboardManager::class.java).primaryClipDescription?.let(Clip::fits) == true

    internal fun pasteFile() {
        val at = model.folder ?: return
        val clip = app.getSystemService(ClipboardManager::class.java).primaryClip?.takeIf { it.itemCount > 0 && Clip.fits(it.description) }
        val item = clip?.getItemAt(0)
        val picture = item?.uri?.let { uri -> (app.contentResolver.getType(uri) ?: clip.description.getMimeType(0)).takeIf { it.startsWith("image/") }?.let { uri to it } }
        val text = item?.text?.toString()?.takeIf { it.isNotBlank() }
        if (picture == null && text == null) { model.message = app.getString(R.string.paste_nothing); return }
        val name = Clip.name(app.getString(if (picture != null) R.string.pasted_picture else R.string.pasted_text), picture?.second)
        val query = search
        model.work(R.string.new_file, into = at) {
            val made = withContext(Dispatchers.IO) {
                model.scratch.checkPlace(at)
                val part = model.scratch.temporary(at)
                try {
                    part.outputStream().use { out ->
                        if (picture == null) out.write(text!!.toByteArray())
                        else try { (app.contentResolver.openInputStream(picture.first) ?: throw IOException()).use { from ->
                            val buffer = ByteArray(1 shl 16)
                            while (true) { ensureActive(); val n = from.read(buffer); if (n < 0) break; out.write(buffer, 0, n) }
                        } } catch (_: SecurityException) { throw ArchiveError(app.getString(R.string.paste_failed)) }
                        catch (_: java.io.FileNotFoundException) { throw ArchiveError(app.getString(R.string.paste_failed)) }
                    }
                    ensureActive()
                    Storage.free(at, name).also { Files.move(part.toPath(), it.toPath()) }
                } finally { model.scratch.discard(part, true) }
            }
            model.media.added(made)
            if (model.active === this && folder == at && search === query && archive == null) model.reveal(made)
        }
    }

    fun copy(text: String) = app.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("", text))

    suspend fun sum(file: File, algorithm: String): String = withContext(Dispatchers.IO) {
        val digest = MessageDigest.getInstance(algorithm)
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        private val sums = mapOf(32 to "MD5", 40 to "SHA-1", 64 to "SHA-256", 128 to "SHA-512")
        /** What it was counted with is told by its length. The strongest one when there are several. */
        fun sumIn(text: String): Sum? = Regex("""(?<![0-9a-zA-Z])[0-9a-fA-F]{32,128}(?![0-9a-zA-Z])""").findAll(text.take(10_000))
            .mapNotNull { found -> sums[found.value.length]?.let { Sum(it, found.value.lowercase()) } }.maxByOrNull { it.value.length }

        private const val PLACES = 6
        const val FOUND = 500
        // Continue below the page already sorted while the walk was paused.
        internal fun appendMatches(sorted: List<File>, walked: List<File>) =
            if (sorted.isEmpty()) walked else sorted + walked.subList(sorted.size, walked.size)

        /** Pause in the middle of a folder without losing the rest or walking it again. */
        internal suspend fun pages(files: Sequence<File>, fits: (File) -> Boolean, show: suspend (List<File>, Boolean) -> Unit): List<File> {
            val found = mutableListOf<File>()
            val walk = files.iterator()
            var shown = System.nanoTime()
            var count = 0
            while (walk.hasNext()) {
                val file = walk.next()
                if (fits(file)) found += file
                if (found.size == count) continue
                val pause = found.size % FOUND == 0 && walk.hasNext()
                if (pause || System.nanoTime() - shown > 300_000_000) {
                    show(found.toList(), pause)
                    shown = System.nanoTime()
                    count = found.size
                }
            }
            return found
        }

        /** What this app has put aside is for nobody. */
        fun visible(name: String, hidden: Boolean) = !name.startsWith(".") || hidden && !Disk.reserved(name)

        /** Part of a name, or all of it when there are stars in it: *.pdf, IMG_2026*. */
        fun matcher(wanted: String): (String) -> Boolean {
            if (wanted.none { it == '*' || it == '?' }) return { it.contains(wanted, ignoreCase = true) }
            val pattern = Regex(wanted.map { when (it) { '*' -> ".*"; '?' -> "."; else -> Regex.escape(it.toString()) } }.joinToString(""), setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            return pattern::matches
        }
    }
}
