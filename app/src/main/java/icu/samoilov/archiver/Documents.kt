package icu.samoilov.archiver

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.*
import androidx.lifecycle.viewModelScope
import icu.samoilov.archiver.engine.*
import icu.samoilov.archiver.scan.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.util.UUID

internal class Book(val dir: File, val home: File, val name: String, pages: List<DocPage>, val scan: Boolean, val sign: Boolean = false) {
    var list by mutableStateOf(PageList(pages))
    val info = mutableMapOf<File, Docs.Info>()
    var editing by mutableStateOf<Int?>(null)
    var shot by mutableStateOf<DocPage?>(null)
    var dropping by mutableStateOf(false)
    var placing by mutableStateOf(false)
    var hasInk = false
    var quality by mutableIntStateOf(80)

    fun page(index: Int): Docs.Page? {
        val page = list.pages.getOrNull(index) ?: return null
        return info[page.file]?.pages?.getOrNull(page.number - 1)
    }

    fun back(): Boolean {
        when {
            placing -> placing = false
            editing != null -> { editing = null; shot = null }
            list.canUndo || scan && list.pages.isNotEmpty() || hasInk -> dropping = true
            else -> return true
        }
        return false
    }

    fun commit(part: File, next: PageList, check: () -> Unit) {
        checkpoint(part, -1, next, check)
        val old = latest(dir.listFiles().orEmpty())
        val number = (old?.nameWithoutExtension?.toLong() ?: 0) + 1
        check()
        Files.move(part.toPath(), dir.resolve("$number.pages").toPath())
        old?.delete()
    }

    fun checkpoint(file: File, replace: Int, list: PageList = this.list, check: () -> Unit) {
        dir.mkdirs()
        DataOutputStream(file.outputStream().buffered()).use { out ->
            out.writeUTF(home.path)
            out.writeInt(replace)
            out.writeInt(quality)
            out.writeInt(list.look?.ordinal ?: -1)
            out.writeInt(list.pages.size)
            for (page in list.pages) {
                check()
                out.writeUTF(page.file.path)
                out.writeInt(page.turn)
                out.writeInt(page.look?.ordinal ?: -1)
                for (c in page.frame.corners) { out.writeDouble(c.x); out.writeDouble(c.y) }
            }
        }
    }

    companion object {
        private fun latest(files: Array<out File>) = files.filter { it.extension == "pages" }
            .maxByOrNull { it.nameWithoutExtension.toLong() }

        fun draft(scans: File, pending: String? = null, orphan: ((File) -> Unit)? = null, check: () -> Unit): Book? {
            var found: Book? = null
            for (dir in scans.listFiles().orEmpty()) {
                check()
                if (dir.extension == "part") continue
                val files = dir.listFiles() ?: continue
                val file = latest(files)
                if (file == null) {
                    if (dir.name != pending?.substringBefore('/')) orphan?.invoke(dir)
                    continue
                }
                val b = restore(file, check).first
                if (orphan != null) {
                    val kept = b.list.pages.mapTo(hashSetOf()) { check(); it.file }
                    // Either half of a camera request can survive an interruption.
                    for (shot in files) {
                        check()
                        val photo = when (shot.extension) {
                            "jpg" -> shot
                            "" -> File("$shot.jpg")
                            else -> continue
                        }
                        if (photo in kept || shot in kept || "${dir.name}/${shot.nameWithoutExtension}" == pending) continue
                        if (shot.isFile) orphan(shot)
                    }
                }
                if (found != null || b.list.pages.isEmpty()) continue
                if (orphan == null) return b
                found = b
            }
            return found
        }

        fun restore(file: File, check: () -> Unit) = DataInputStream(file.inputStream().buffered()).use { input ->
            val home = File(input.readUTF())
            val replace = input.readInt()
            val quality = input.readInt()
            val default = Looks.entries.getOrNull(input.readInt())
            val pages = List(input.readInt()) {
                check()
                val photo = File(input.readUTF())
                val turn = input.readInt()
                val look = Looks.entries.getOrNull(input.readInt())
                fun point() = Corner(input.readDouble(), input.readDouble())
                DocPage(photo, turn = turn, look = look, frame = Quad(point(), point(), point(), point()))
            }
            Book(file.parentFile!!, home, "", emptyList(), true).also {
                it.quality = quality
                it.list = PageList(pages, default)
            } to replace
        }
    }
}

internal class Documents(private val app: Application, private val model: ArchiverModel) {
    internal val docs = Docs(File(app.applicationInfo.nativeLibraryDir), app.cacheDir)
    private val scans = app.filesDir.resolve("scans")
    private fun session(root: File) = root.resolve(UUID.randomUUID().toString())
    var draft by mutableStateOf<Book?>(null)
    var book by mutableStateOf<Book?>(null)
        private set
    var camera by mutableStateOf<Uri?>(null)
    var pending: String? = null
        private set

    fun start(saved: String?) {
        pending = saved
        model.viewModelScope.launch {
            try {
                val old = mutableListOf<File>()
                val found = withContext(Dispatchers.IO) { Book.draft(scans, saved, old::add) { ensureActive() } }
                if (book == null) draft = found
                if (old.isEmpty()) return@launch
                snapshotFlow { model.busy }.first { it == null }
                model.work(R.string.deleting) {
                    for (file in old) {
                        currentCoroutineContext().ensureActive()
                        val parent = file.parentFile ?: continue
                        if (parent == scans) {
                            if (file != book?.dir && file.name != pending?.substringBefore('/')) erase(file, unconfirmed = true)
                        } else if (parent != book?.dir && "${parent.name}/${file.nameWithoutExtension}" != pending) erase(file)
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { model.error = model.words(R.string.no_picture) }
        }
    }

    fun resume(b: Book) {
        if (draft !== b || book != null) return
        draft = null
        pending = null
        book = b
    }

    fun leave() {
        val old = book
        book = null
        pending = null
        camera = null
        if (old != null && !old.scan) model.viewModelScope.launch(Dispatchers.IO) { old.dir.deleteRecursively() }
    }

    fun back() {
        val b = book ?: return
        if (model.busy == null && b.back()) {
            if (b.scan) drop(b) else leave()
        }
    }

    private suspend fun erase(dir: File, unconfirmed: Boolean = false) = withContext(Dispatchers.IO) {
        if (!dir.exists()) return@withContext
        // A page may have been accepted while startup waited for other work.
        if (unconfirmed && dir.listFiles()?.none { it.extension == "pages" } != true) return@withContext
        val part = model.scratch.temporary(scans, own = true)
        try { Files.move(dir.toPath(), part.toPath()) }
        finally { model.scratch.discard(part, true) }
    }

    fun drop(b: Book) {
        if (!b.scan) { leave(); return }
        model.work(R.string.deleting) {
            withContext(NonCancellable) {
                erase(b.dir)
                if (book === b) leave()
                if (draft === b) { draft = null; pending = null }
            }
        }
    }

    fun current(): () -> Boolean {
        val panel = model.active
        val key = panel.listKey
        val open = panel.archive
        val view = model.viewing
        val result = model.result
        val before = book
        return { panel === model.active && key == panel.listKey && open === panel.archive &&
            view === model.viewing && result === model.result && book === before }
    }

    fun scan(files: List<File>) {
        val home = model.folder ?: return
        val still = current()
        model.work(R.string.opening) {
            val found = withContext(Dispatchers.IO) { Book.draft(scans) { ensureActive() } }
            if (!still()) return@work
            if (found != null) { draft = found; return@work }
            val b = Book(session(scans), home, "", emptyList(), true)
            if (files.isNotEmpty()) {
                val pages = withContext(Dispatchers.Default) { files.map { ensureActive(); DocPage(it) } }
                if (!still()) return@work
                accept(b, PageList(pages))
            }
            if (!still()) return@work
            book = b
            if (files.isEmpty()) prepare(b, -1)
        }
    }

    private suspend fun accept(b: Book, next: PageList) {
        if (!b.scan) { b.list = next; return }
        val still = current()
        withContext(Dispatchers.IO) {
            val part = model.scratch.temporary(b.dir, own = true)
            try {
                b.commit(part, next) { ensureActive() }
                // A cancellation after the rename must not leave the grid one change behind.
                withContext(NonCancellable + Dispatchers.Main) {
                    if (still()) { b.list = next; b.editing = null; b.shot = null }
                }
            } finally { model.scratch.discard(part, true) }
        }
    }

    fun change(next: PageList, another: Boolean = false) {
        val b = book ?: return
        if (!b.scan) { b.list = next; b.editing = null; return }
        if (next.pages.isEmpty() && b.list.pages.isNotEmpty()) { b.dropping = true; return }
        val still = current()
        model.work(R.string.opening) {
            accept(b, next)
            if (another && still()) prepare(b, -1)
        }
    }

    fun capture(replace: Int = -1) {
        val b = book ?: return
        model.work(R.string.opening) { prepare(b, replace) }
    }

    private suspend fun prepare(b: Book, replace: Int) {
        val still = current()
        val shot = session(b.dir)
        val uri = withContext(Dispatchers.IO) {
            val part = model.scratch.temporary(b.dir, own = true)
            try {
                b.checkpoint(part, replace) { ensureActive() }
                ensureActive()
                Files.move(part.toPath(), shot.toPath())
            } finally { model.scratch.discard(part, true) }
            Storage.shareable(app, File("$shot.jpg"))
        }
        if (still()) {
            pending = "${b.dir.name}/${shot.name}"
            camera = uri
        }
    }

    fun captured(ok: Boolean) {
        val request = pending ?: return
        val file = scans.resolve(request)
        val still = current()
        model.viewModelScope.launch {
            val (restored, index) = try {
                withContext(Dispatchers.IO) { Book.restore(file) { ensureActive() } }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (still()) { pending = null; model.error = model.words(R.string.no_picture) }
                return@launch
            }
            if (!still() || pending != request) return@launch
            pending = null
            if (!ok && book == null) return@launch
            draft = null
            val b = book ?: restored.also { book = it }
            if (!ok) {
                if (b.list.pages.isEmpty()) drop(b)
                return@launch
            }
            if (index != -1 && index !in b.list.pages.indices) return@launch
            b.shot = DocPage(File("$file.jpg"), look = b.list.look)
            b.editing = if (index < 0) b.list.pages.size else index
        }
    }

    private suspend fun load(b: Book, files: List<File>): List<DocPage> {
        val pages = mutableListOf<DocPage>()
        val context = currentCoroutineContext()
        for (file in files) {
            val info = try { docs.info(file) }
            catch (e: CancellationException) { throw e }
            catch (_: PasswordNeeded) { throw ArchiveError(model.words(R.string.doc_locked)) }
            catch (_: Exception) { throw ArchiveError(model.words(R.string.doc_bad)) }
            val count = try { file.renderer().use { it.pageCount } }
            catch (_: SecurityException) { throw ArchiveError(model.words(R.string.doc_locked)) }
            catch (_: Exception) { throw ArchiveError(model.words(R.string.doc_bad)) }
            if (count != info.pages.size) throw ArchiveError(model.words(R.string.doc_changed))
            b.info[file] = info
            for (i in info.pages.indices) { context.ensureActive(); pages += DocPage(file, i + 1) }
        }
        return pages
    }

    internal fun checkSpace(home: File, need: Long) {
        val free = home.usableSpace
        if (free < need) throw ArchiveError(model.words(R.string.no_space, Storage.size(app, need), Storage.size(app, free)))
    }

    private suspend fun copies(files: List<File>, dir: File, view: PdfPages?): List<File> {
        val part = model.scratch.temporary(model.opened, own = true)
        try {
            val context = currentCoroutineContext()
            val plan = Storage.Delivery(files.indices.map { context.ensureActive(); "$it.pdf" }, null, emptyList())
            if (view != null && !view.unchanged()) throw ArchiveError(model.words(R.string.doc_changed))
            val sizes = files.map { context.ensureActive(); view?.size ?: it.length() }
            val need = Storage.copySize(sizes)
            checkSpace(app.cacheDir, need)
            val copies = Storage.copyFiles(part, plan, sizes, need, noSpace = { model.words(R.string.doc_changed) }) {
                view?.input() ?: files[it].inputStream()
            }
            if (view != null && !view.unchanged()) throw ArchiveError(model.words(R.string.doc_changed))
            for ((i, file) in copies.withIndex()) {
                context.ensureActive()
                if (file.length() != sizes[i]) throw ArchiveError(model.words(R.string.doc_changed))
            }
            context.ensureActive()
            Files.move(part.toPath(), dir.toPath())
            return copies.map { context.ensureActive(); dir.resolve(it.name) }
        } finally { model.scratch.discard(part, true) }
    }

    fun open(files: List<File>, sign: Boolean = false) {
        val view = model.viewing as? ArchiverModel.Document
        val home = if (view != null) view.home else model.folder ?: return
        val name = view?.item?.name ?: files.first().name
        val b = Book(session(model.opened), home, name.substringBeforeLast('.'), emptyList(), false, sign)
        val still = current()
        model.work(R.string.opening) {
            val pages = withContext(Dispatchers.IO) {
                load(b, copies(files, b.dir, view?.pages))
            }
            if (!still()) return@work
            b.list = PageList(pages)
            if (view != null && (pages.size != view.pages.count || b.page(view.page) == null))
                throw ArchiveError(model.words(R.string.doc_changed))
            book = b
        }
    }

    fun add(uris: List<Uri>, pdf: Boolean, at: Int) {
        val b = book ?: return
        val still = current()
        model.work(R.string.opening) {
            val pages = withContext(Dispatchers.IO) {
                val part = model.scratch.temporary(b.dir, own = true)
                try {
                    val files = Storage.copyIn(app, uris, part)
                    val dir = b.dir.resolve(UUID.randomUUID().toString())
                    ensureActive()
                    Files.move(part.toPath(), dir.toPath())
                    val ready = files.map { dir.resolve(it.name) }
                    val look = b.list.look
                    if (pdf) load(b, ready) else ready.map { ensureActive(); DocPage(it, look = look) }
                } finally { model.scratch.discard(part, true) }
            }
            if (still() && at in 0..b.list.pages.size) accept(b, b.list.add(at, pages))
        }
    }

    private val positions = app.getSharedPreferences("pdf", 0)

    suspend fun read(item: ArchiverModel.Shown, file: File, folder: File?, open: ArchiverModel.OpenArchive?): ArchiverModel.Document? {
        val pages = try { PdfPages.open(file) }
        catch (_: SecurityException) { throw ArchiveError(model.words(R.string.doc_locked)) }
        if (pages == null) {
            try { docs.info(file) }
            catch (e: CancellationException) { throw e }
            catch (_: PasswordNeeded) { throw ArchiveError(model.words(R.string.doc_locked)) }
            catch (_: Exception) { return null }
            return null
        }
        val key = positionKey(item, file, open)
        val mark = key?.let { positions.getInt(it, 0) } ?: 0
        val page = Places.markPage(mark)
        return ArchiverModel.Document(item, pages, folder, file, key, page.coerceIn(0, pages.count - 1),
            if (page < pages.count) Places.markDown(mark) else 0f, withContext(Dispatchers.Main) { Marks(app, key) })
    }

    /** Copies from other apps, and the links they came by: the same file comes again under another name in the cache. */
    val origins = java.util.concurrent.ConcurrentHashMap<File, String>()
    private fun positionKey(item: ArchiverModel.Shown, file: File, open: ArchiverModel.OpenArchive?) = Places.key(item, file, open, origins[file])

    private val books = app.getSharedPreferences("books", 0)

    fun bookmark(view: Reading): Pair<String?, Long> {
        val key = view.uri?.let { JSONArray(listOf(it, view.file.length())).toString() }
            ?: positionKey(view.item, view.file, view.archive)
        return key to (key?.let { books.getLong(it, 0) } ?: 0L)
    }

    fun rememberBook(key: String?, value: Long) {
        if (key != null) Places.save(books, key) { putLong(key, value) }
    }

    /** @param top the page at the top of the screen, and how much of it has gone up. @param page the one being read */
    fun rememberPage(view: ArchiverModel.Document, page: Int, top: Int = page, down: Float = 0f) {
        view.page = page
        view.top = top
        view.down = down
        val key = view.key ?: return
        Places.save(positions, key) { putInt(key, Places.pageMark(top, down)) }
        val count = view.pages.count
        shelve(view.item, view.item.name, (page + 1) * 100 / count, page, count)
    }

    /** Only what lies on the phone itself can be opened again with one tap. */
    fun shelve(item: ArchiverModel.Shown, title: String, percent: Int, page: Int = 0, pages: Int? = null) {
        val file = item.file?.takeUnless { model.showing.borrowed(item) } ?: return
        Shelf.put(Shelf.Item(file, title, percent, page, pages, System.currentTimeMillis()))
    }

    /** Nothing when there is none, or the file is too much for the program that reads it. */
    suspend fun outline(view: ArchiverModel.Document): List<Docs.Heading> = try { withContext(Dispatchers.IO) { docs.outline(view.file) } }
        catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }

    fun picture(view: ArchiverModel.Document) {
        val page = view.page
        val name = view.item.name.substringBeforeLast('.') + " (${page + 1}).png"
        save(view.home, name, { 1024L * 1024 }) { _, target ->
            view.pages.read(model.words(R.string.doc_changed)) { it.savePicture(page, target) }
        }
    }

    fun write(name: String, pages: List<DocPage>, marks: Map<Int, Mark> = emptyMap(), ink: Bitmap? = null) {
        val b = book ?: return
        val photos = pages.filter { it.number == 0 }
        save(b.home, name, {
            val sources = pages.asSequence().filter { ensureActive(); it.number != 0 }.map { it.file }.distinct()
            sources.sumOf { it.length() } + photos.size * 256L * 1024
        }) { dir, target ->
            val extracted = if (b.scan) target else dir.resolve("photos")
            if (photos.isNotEmpty()) writePhotos(extracted, photos, b.quality, { ensureActive() }) {
                model.advance(Step(it * (if (b.scan) 95 else 30) / photos.size))
            }
            var photo = 0
            val picks = if (b.scan) emptyList() else pages.map {
                ensureActive()
                if (it.number == 0) Docs.Pick(extracted, ++photo) else Docs.Pick(it.file, it.number, it.turn)
            }
            val base = if (photos.isEmpty()) 0 else 30
            val progress = { s: Step -> model.advance(Step(base + s.percent * (80 - base) / 100)) }
            try {
                if (ink != null) {
                    val stamp = model.scratch.temporary()
                    try {
                        ink.rgba(stamp) { ensureActive() }
                        docs.stamp(pages.first().file, target, marks.map { (n, m) ->
                            Docs.Stamp(n, m.x, m.y, m.width, m.height, stamp)
                        }, progress)
                    } finally { model.scratch.discard(stamp, false) }
                } else if (!b.scan) docs.build(target, picks, progress)
            } catch (e: CancellationException) { throw e }
            catch (_: PasswordNeeded) { throw ArchiveError(model.words(R.string.doc_locked)) }
            catch (_: Exception) { throw ArchiveError(model.words(R.string.doc_bad)) }
            try {
                verifyPdf(target, pages.size, picks, marks, { ensureActive() }) {
                    model.advance(Step(80 + it * 20 / pages.size))
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { throw ArchiveError(model.words(R.string.doc_changed)) }
        }
    }

    private fun save(home: File, name: String, estimate: CoroutineScope.() -> Long, write: suspend CoroutineScope.(File, File) -> Unit) {
        val still = current()
        model.work(R.string.saving, into = home) {
            model.scratch.checkPlace(home)
            withContext(Dispatchers.IO) {
                checkSpace(home, estimate())
                val part = model.scratch.temporary(home)
                try {
                    check(part.mkdir()) { model.words(R.string.no_place) }
                    val target = part.resolve("new")
                    try { write(part, target) }
                    catch (e: CancellationException) { throw e }
                    catch (e: ArchiveError) { throw e }
                    catch (_: Exception) { throw ArchiveError(model.words(R.string.doc_failed)) }
                    ensureActive()
                    if (!still()) return@withContext
                    val made = Storage.free(home, Storage.safe(name))
                    Files.move(target.toPath(), made.toPath())
                    model.media.added(made)
                    withContext(NonCancellable + Dispatchers.Main) {
                        book?.takeIf { it.scan }?.let { erase(it.dir) }
                        if (still()) model.documentReady(made)
                    }
                } finally { model.scratch.discard(part, false) }
            }
        }
    }
}
