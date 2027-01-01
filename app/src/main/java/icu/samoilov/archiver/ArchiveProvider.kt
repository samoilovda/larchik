package icu.samoilov.archiver

import icu.samoilov.archiver.engine.sweep
import android.database.Cursor
import android.database.MatrixCursor
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import icu.samoilov.archiver.engine.Archiver
import icu.samoilov.archiver.engine.Entry
import icu.samoilov.archiver.engine.Listing
import icu.samoilov.archiver.engine.PasswordNeeded
import icu.samoilov.archiver.engine.SafeError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.util.concurrent.Executors

/**
 * Archives as folders in the window where Android has people choose a file. Only the system itself may
 * look through them; another app gets the one file that was chosen, to read. Nothing can be changed.
 */
class ArchiveProvider : DocumentsProvider() {
    private val app get() = context!!
    /** Its own folder in the cache: the app clears away what it does not know. */
    private val cache by lazy { app.cacheDir.resolve("provider").also { it.sweep(); it.mkdirs() } }
    /** One reads lists and the other takes files out, so that a big file does not keep the window waiting. */
    private val lister by lazy { archiver("lists") }
    private val taker by lazy { archiver("files") }
    private fun archiver(name: String) = Archiver(File(app.applicationInfo.nativeLibraryDir), cache.resolve(name).also { it.mkdirs() }) { app.resources.configuration.locales.let { all -> List(all.size()) { all[it].language } } }
    private val reader by lazy { Executors.newSingleThreadExecutor() }

    /** @property problem why there is no list */
    private class Known(val stamp: FileStamp, val entries: List<Entry>, val locked: Boolean, val problem: Exception? = null)
    private val reading = HashSet<File>()
    private val known = object : LinkedHashMap<File, Known>(4, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<File, Known>?) = size > 3
    }

    override fun onCreate() = true

    override fun queryRoots(projection: Array<out String>?): Cursor = MatrixCursor(projection ?: ROOT).apply {
        if (!Environment.isExternalStorageManager()) return@apply
        newRow().add(Root.COLUMN_ROOT_ID, "archives").add(Root.COLUMN_DOCUMENT_ID, TOP).add(Root.COLUMN_TITLE, app.getString(R.string.app_name))
            .add(Root.COLUMN_SUMMARY, app.getString(R.string.provider_about)).add(Root.COLUMN_ICON, R.mipmap.ic_launcher).add(Root.COLUMN_FLAGS, Root.FLAG_LOCAL_ONLY)
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor = MatrixCursor(projection ?: DOCUMENT).apply {
        val id = Id.read(documentId)
        when {
            id == null -> folder(TOP, app.getString(R.string.app_name))
            id.path.isEmpty() -> archive(checked(id.archive))
            else -> {
                val entry = listing(checked(id.archive)).entries.find { it.path == id.path }
                if (entry != null) entry(id.archive, entry) else folder(documentId, id.path.substringAfterLast('/'))
            }
        }
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor = MatrixCursor(projection ?: DOCUMENT).apply {
        val id = Id.read(parentDocumentId)
        if (id == null) { Storage.recent(app).forEach { archive(it.file) }; return@apply }
        val file = checked(id.archive)
        val uri = DocumentsContract.buildChildDocumentsUri(app.packageName + ".documents", parentDocumentId)
        setNotificationUri(app.contentResolver, uri)
        val open = ready(file)
        if (open == null) {
            // Android gives up on whoever keeps this window waiting, and a big tar has to be read to its end.
            extras = Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) }
            if (synchronized(known) { reading.add(file) }) reader.execute {
                try { listing(file) } catch (_: Exception) {}
                synchronized(known) { reading.remove(file) }
                app.contentResolver.notifyChange(uri, null)
            }
            return@apply
        }
        if (open.problem != null) {
            // The window has no place to ask for a password, but it can say why it is empty.
            extras = Bundle().apply { putString(DocumentsContract.EXTRA_INFO, app.getString(if (open.problem is PasswordNeeded || (open.problem as? SafeError)?.code == 0) R.string.provider_locked else R.string.provider_damaged)) }
            return@apply
        }
        for (entry in Listing.children(open.entries, id.path)) if (!entry.encrypted) entry(file, entry)
        if (open.locked) extras = Bundle().apply { putString(DocumentsContract.EXTRA_INFO, app.getString(R.string.provider_locked)) }
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("read only")
        val id = Id.read(documentId) ?: throw FileNotFoundException()
        val file = checked(id.archive)
        if (id.path.isEmpty()) return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val folder = cache.resolve("open ${System.nanoTime()}")
        try {
            return block(signal) {
                taker.inspect(file, null) { open ->
                    val entry = open.entries.find { it.path == id.path && !it.isFolder } ?: throw FileNotFoundException()
                    if ((entry.size ?: 0) > cache.usableSpace) throw FileNotFoundException(app.getString(R.string.no_space, Storage.size(app, entry.size ?: 0), Storage.size(app, cache.usableSpace)))
                    taker.extract(open, folder, listOf(entry.path)) {}
                    val made = folder.walk().firstOrNull { Files.isRegularFile(it.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) } ?: throw FileNotFoundException()
                    ParcelFileDescriptor.open(made, ParcelFileDescriptor.MODE_READ_ONLY)
                }
            }
        } catch (e: FileNotFoundException) { throw e }
        catch (e: CancellationException) { throw android.os.OperationCanceledException() }
        catch (e: Exception) { throw FileNotFoundException(e.message) }
        // An open file can be read to its end also when it is gone, and so nothing is ever left behind.
        finally { folder.sweep() }
    }

    private fun <T> block(signal: CancellationSignal?, work: suspend () -> T): T = runBlocking {
        val job = coroutineContext[Job]!!
        signal?.setOnCancelListener { job.cancel() }
        try { work() } finally { signal?.setOnCancelListener(null) }
    }

    private fun ready(file: File): Known? { val stamp = file.stamp(); return synchronized(known) { known[file]?.takeIf { it.stamp == stamp } } }

    private fun listing(file: File): Known = ready(file) ?: run {
        val stamp = file.stamp()
        val made = try { block(null) { lister.inspect(file, null) { open -> Known(stamp, open.entries, open.entries.any { it.encrypted }) } } }
        catch (e: Exception) { Known(stamp, emptyList(), false, e) }
        synchronized(known) { known[file] = made }
        made
    }

    /** What comes as an id is not to be trusted: it may only name an archive in the storage all apps share. */
    private fun checked(file: File): File {
        val real = file.canonicalFile
        val volumes = listOf(Environment.getExternalStorageDirectory()) + Storage.cards(app).map { it.folder }
        if (!Environment.isExternalStorageManager() || volumes.none { real.startsWith(it.canonicalFile) } || !Storage.isArchive(real.name) || real.inPrivateFolder() || !real.isFile) throw FileNotFoundException()
        return real
    }

    private fun MatrixCursor.folder(id: String, name: String) = newRow().add(Document.COLUMN_DOCUMENT_ID, id).add(Document.COLUMN_DISPLAY_NAME, name)
        .add(Document.COLUMN_MIME_TYPE, Document.MIME_TYPE_DIR).add(Document.COLUMN_FLAGS, 0)

    private fun MatrixCursor.archive(file: File) = folder(Id(file, "").text(), file.name).add(Document.COLUMN_LAST_MODIFIED, file.lastModified()).add(Document.COLUMN_SUMMARY, file.parentFile?.name)

    private fun MatrixCursor.entry(archive: File, entry: Entry) {
        val name = entry.path.substringAfterLast('/')
        val id = Id(archive, entry.path).text()
        if (entry.isFolder) folder(id, name)
        else newRow().add(Document.COLUMN_DOCUMENT_ID, id).add(Document.COLUMN_DISPLAY_NAME, name).add(Document.COLUMN_MIME_TYPE, Storage.mime(name)).add(Document.COLUMN_SIZE, entry.size).add(Document.COLUMN_FLAGS, 0)
    }

    /** An archive, and a path in it. Neither can have a line end in its name here: such a one is not shown. */
    internal data class Id(val archive: File, val path: String) {
        fun text() = archive.path + "\n" + path
        companion object {
            fun read(text: String): Id? = if (text == TOP) null else Id(File(text.substringBefore('\n')), text.substringAfter('\n', ""))
        }
    }

    companion object {
        /** Whether there is anything to show depends on the access to files. */
        internal fun changed(context: android.content.Context) = context.contentResolver.notifyChange(DocumentsContract.buildRootsUri(context.packageName + ".documents"), null)
        private const val TOP = "archives"
        private val ROOT = arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_SUMMARY, Root.COLUMN_ICON, Root.COLUMN_FLAGS)
        private val DOCUMENT = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_SUMMARY, Document.COLUMN_FLAGS)
    }
}
