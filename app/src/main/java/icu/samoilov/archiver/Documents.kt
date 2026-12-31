package icu.samoilov.archiver

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.*
import androidx.lifecycle.viewModelScope
import icu.samoilov.archiver.engine.*
import icu.samoilov.archiver.scan.*
import kotlinx.coroutines.*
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
    var shot by mutableStateOf(false)
    var quality by mutableIntStateOf(80)

    fun checkpoint(file: File, replace: Int, check: () -> Unit) {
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
    private val docs = Docs(File(app.applicationInfo.nativeLibraryDir), app.cacheDir)
    private val scans = app.cacheDir.resolve("scan")
    private fun session() = scans.resolve(UUID.randomUUID().toString())
    var book by mutableStateOf<Book?>(null)
        private set
    var camera by mutableStateOf<Uri?>(null)
    var pending: String? = null
        private set

    fun start(saved: String?) {
        pending = saved
        model.viewModelScope.launch(Dispatchers.IO) {
            for (dir in scans.listFiles().orEmpty()) {
                ensureActive()
                if (dir.name != saved?.substringBefore('/') && dir != book?.dir) dir.deleteRecursively()
            }
        }
    }

    fun drop() {
        val old = book ?: return
        book = null
        pending = null
        model.viewModelScope.launch(Dispatchers.IO) { old.dir.deleteRecursively() }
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
        book = Book(session(), home, "", files.map { DocPage(it) }, true)
        if (files.isEmpty()) capture()
    }

    fun capture(replace: Int = -1) {
        val b = book ?: return
        val still = current()
        val shot = b.dir.resolve(UUID.randomUUID().toString())
        model.work(R.string.opening) {
            val uri = withContext(Dispatchers.IO) {
                val part = model.temporary(b.dir)
                try {
                    b.checkpoint(part, replace) { ensureActive() }
                    ensureActive()
                    Files.move(part.toPath(), shot.toPath())
                } finally { model.discard(part, true) }
                Storage.shareable(app, File("$shot.jpg"))
            }
            if (still()) {
                pending = "${b.dir.name}/${shot.name}"
                camera = uri
            }
        }
    }

    fun captured(ok: Boolean) {
        val file = scans.resolve(pending ?: return)
        val still = current()
        model.viewModelScope.launch {
            val (restored, index) = try {
                withContext(Dispatchers.IO) { Book.restore(file) { ensureActive() } }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (still()) { pending = null; model.error = model.words(R.string.no_picture) }
                return@launch
            }
            if (!still() || restored.home != model.folder || model.archive != null) return@launch
            pending = null
            val b = book ?: restored.also { book = it }
            if (!ok) {
                if (b.list.pages.isEmpty()) drop()
                return@launch
            }
            val page = DocPage(File("$file.jpg"), look = b.list.look)
            val at = if (index < 0) b.list.pages.size else index
            b.list = if (index < 0) b.list.add(at, listOf(page)) else b.list.change(b.list.pages.toMutableList().apply { set(at, page) })
            b.shot = true
            b.editing = at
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

    fun open(files: List<File>, sign: Boolean = false) {
        val view = model.viewing as? ArchiverModel.Document
        val home = if (view != null) view.home else model.folder ?: return
        val name = view?.item?.name ?: files.first().name
        val b = Book(session(), home, name.substringBeforeLast('.'), emptyList(), false, sign)
        val still = current()
        model.work(R.string.opening) {
            val pages = withContext(Dispatchers.IO) { load(b, files) }
            if (still()) { b.list = PageList(pages); book = b }
        }
    }

    fun add(uris: List<Uri>, pdf: Boolean, at: Int) {
        val b = book ?: return
        val still = current()
        model.work(R.string.opening) {
            val pages = withContext(Dispatchers.IO) {
                val part = model.temporary(b.dir)
                try {
                    val files = Storage.copyIn(app, uris, part)
                    val dir = b.dir.resolve(UUID.randomUUID().toString())
                    ensureActive()
                    Files.move(part.toPath(), dir.toPath())
                    val ready = files.map { dir.resolve(it.name) }
                    val look = b.list.look
                    if (pdf) load(b, ready) else ready.map { ensureActive(); DocPage(it, look = look) }
                } finally { model.discard(part, true) }
            }
            if (still()) b.list = b.list.add(at, pages)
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
        val page = key?.let { positions.getInt(it, 0) } ?: 0
        return ArchiverModel.Document(item, pages, folder, file, key, page.coerceIn(0, pages.count - 1))
    }

    private fun positionKey(item: ArchiverModel.Shown, file: File, open: ArchiverModel.OpenArchive?): String? {
        val chain = generateSequence(open) { it.outer }.toList()
        return when {
            item.file != null -> JSONArray(listOf(file.path, file.length(), file.lastModified())).toString()
            item.entry?.encrypted == true || chain.any { it.content.password != null || it.content.entries.any { entry -> entry.encrypted } } -> null
            else -> chain.lastOrNull()?.source?.let {
                val path = chain.dropLast(1).asReversed().map { nested -> nested.source.name }
                JSONArray(listOf(it.path, it.length(), it.lastModified(), path, item.key, item.entry?.size, item.entry?.modified)).toString()
            }
        }
    }

    private val queue = Dispatchers.IO.limitedParallelism(1)
    private val books = app.getSharedPreferences("books", 0)

    fun bookmark(view: Reading): Pair<String?, Long> {
        val key = view.uri?.let { JSONArray(listOf(it, view.file.length())).toString() }
            ?: positionKey(view.item, view.file, view.archive)
        return key to (key?.let { books.getLong(it, 0) } ?: 0L)
    }

    fun rememberBook(key: String?, value: Long) {
        if (key != null) savePosition(books, key) { putLong(key, value) }
    }

    fun rememberPage(view: ArchiverModel.Document, page: Int) {
        view.page = page
        val key = view.key ?: return
        savePosition(positions, key) { putInt(key, page) }
    }

    private fun savePosition(store: android.content.SharedPreferences, key: String, write: android.content.SharedPreferences.Editor.() -> Unit) {
        model.viewModelScope.launch(queue) {
            val old = JSONArray(store.getString("order", "[]"))
            val keys = List(old.length()) { old.getString(it) } - key + key
            val edit = store.edit().apply(write)
            keys.dropLast(100).forEach { edit.remove(it) }
            edit.putString("order", JSONArray(keys.takeLast(100)).toString()).apply()
        }
    }

    fun picture(view: ArchiverModel.Document) {
        val page = view.page
        val name = view.item.name.substringBeforeLast('.') + " (${page + 1}).png"
        save(view.home, name, { 1024L * 1024 }) { _, target -> savePicture(view.file, page, target) }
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
                    val stamp = model.temporary(app.cacheDir)
                    try {
                        ink.rgba(stamp) { ensureActive() }
                        docs.stamp(pages.first().file, target, marks.map { (n, m) ->
                            Docs.Stamp(n, m.x, m.y, m.width, m.height, stamp)
                        }, progress)
                    } finally { model.discard(stamp, false) }
                } else if (!b.scan) docs.build(target, picks, progress)
            } catch (e: CancellationException) { throw e }
            catch (_: PasswordNeeded) { throw ArchiveError(model.words(R.string.doc_locked)) }
            catch (_: Exception) { throw ArchiveError(model.words(R.string.doc_bad)) }
            try {
                verifyPdf(target, pages.size, picks, marks.keys, { ensureActive() }) {
                    model.advance(Step(80 + it * 20 / pages.size))
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { throw ArchiveError(model.words(R.string.doc_changed)) }
        }
    }

    private fun save(home: File, name: String, estimate: CoroutineScope.() -> Long, write: suspend CoroutineScope.(File, File) -> Unit) {
        val still = current()
        model.work(R.string.saving, into = home) {
            model.checkPlace(home)
            withContext(Dispatchers.IO) {
                val need = estimate()
                val free = home.usableSpace
                if (free < need) throw ArchiveError(model.words(R.string.no_space, Storage.size(app, need), Storage.size(app, free)))
                val part = model.temporary(home)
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
                        if (still()) model.documentReady(made)
                    }
                } finally { model.discard(part, false) }
            }
        }
    }
}
