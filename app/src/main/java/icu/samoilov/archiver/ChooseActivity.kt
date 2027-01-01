package icu.samoilov.archiver

import android.app.Activity
import android.app.Application
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import icu.samoilov.archiver.ui.ChooseScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** What kinds of files the other app takes. None named means any. */
internal class Kinds(types: List<String>) {
    private val types = types.map { it.lowercase().substringBefore(';').trim() }.filter { it.isNotEmpty() }
    val any = this.types.isEmpty() || "*/*" in this.types
    /** Only photos and videos: these are found by looks, not by names. */
    val visual = !any && this.types.all { it.startsWith("image/") || it.startsWith("video/") }

    fun takes(mime: String): Boolean = any || types.any { type ->
        if (type.endsWith("/*")) mime.lowercase().startsWith(type.dropLast(1)) else type == mime.lowercase()
    }
}

/** Another app asks for a file. It gets a way to read what is picked here, and nothing else. */
class ChooseActivity : ComponentActivity() {
    private val model: Choosing by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(Activity.RESULT_CANCELED)
        enableEdgeToEdge()
        val types = intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.filterNotNull()?.ifEmpty { null } ?: listOfNotNull(intent.type)
        model.start(Kinds(types), intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
        setContent {
            ChooseScreen(model, ::give, ::finish) {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            }
        }
    }

    override fun onResume() { super.onResume(); model.refresh() }

    private fun give(files: List<File>) {
        val uris = files.filter { it.isFile }.map { Storage.shareable(this, it) }
        if (uris.isEmpty()) { model.refresh(); return }
        val answer = Intent().addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (uris.size == 1) answer.setDataAndType(uris[0], Storage.mime(files[0].name))
        if (model.several) answer.clipData = ClipData.newUri(contentResolver, files[0].name, uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        setResult(Activity.RESULT_OK, answer)
        finish()
    }
}

internal class Choosing(private val app: Application) : AndroidViewModel(app) {
    /** @property rows null until it is read */
    class Page(val folder: File?, val rows: List<Pair<File, FileInfo>>?)

    lateinit var kinds: Kinds; private set
    var several = false; private set
    var hasAccess by mutableStateOf(false); private set
    var page by mutableStateOf(Page(null, null)); private set
    var places by mutableStateOf<List<Storage.Card>>(emptyList()); private set
    var picked by mutableStateOf<List<File>>(emptyList()); private set
    private val root = Environment.getExternalStorageDirectory()
    private var tops = listOf(root)
    private val hidden = app.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean("hidden", false)
    private var job: Job? = null
    private var started = false

    fun start(kinds: Kinds, several: Boolean) {
        if (started) return
        started = true
        this.kinds = kinds
        this.several = several
    }

    fun refresh() {
        hasAccess = Environment.isExternalStorageManager()
        if (hasAccess) read(page.folder)
    }

    fun open(folder: File?) { page = Page(folder, null); read(folder) }

    /** @return false on the first screen */
    fun back(): Boolean {
        if (picked.isNotEmpty()) { picked = emptyList(); return true }
        val folder = page.folder ?: return false
        open(folder.parentFile.takeIf { folder !in tops && places.none { it.folder == folder } })
        return true
    }

    fun toggle(file: File) { picked = if (file in picked) picked - file else picked + file }

    private fun read(folder: File?) {
        job?.cancel()
        job = viewModelScope.launch {
            val rows = withContext(Dispatchers.IO) {
                if (folder == null) {
                    val cards = Storage.cards(app)
                    val all = Storage.quick(app) + Storage.Card(root, app.getString(R.string.storage)) + cards
                    withContext(Dispatchers.Main) { places = all; tops = listOf(root) + cards.map { it.folder } }
                    latest { ensureActive() }
                } else {
                    val read = FolderPage.read(folder, hidden, false)?.sorted(ArchiverModel.Order.Name, emptyMap())
                    read?.files.orEmpty().map { it to read!!.info.getValue(it) }.filter { (file, info) -> info.folder || kinds.takes(Storage.mime(file.name)) }
                }
            }
            page = Page(folder, rows)
            picked = picked.filter { it.isFile }
        }
    }

    /** What came to the phone last, of the kinds wanted. */
    private fun latest(check: () -> Unit): List<Pair<File, FileInfo>> {
        @Suppress("DEPRECATION") val path = MediaStore.Files.FileColumns.DATA
        val added = MediaStore.Files.FileColumns.DATE_ADDED
        val found = mutableListOf<Pair<File, FileInfo>>()
        try {
            app.contentResolver.query(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL), arrayOf(path), null, null, "$added DESC")?.use {
                while (found.size < LATEST && it.moveToNext()) {
                    check()
                    val name = it.getString(0) ?: continue
                    if ("/." in name || "/${Trash.FOLDER}/" in name || !kinds.takes(Storage.mime(name))) continue
                    val file = File(name)
                    val info = FileInfo.read(file) ?: continue
                    if (!info.folder) found += file to info
                }
            }
        } catch (_: SecurityException) { /* The index is closed to us: the folders are still there. */ }
        return found
    }

    private companion object { const val LATEST = 150 }
}
