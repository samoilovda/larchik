package icu.samoilov.archiver

import android.app.Application
import android.content.ClipDescription
import android.webkit.MimeTypeMap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** What is on the tray, over everything else. */
internal class TrayView : Tools.Tool() { override val under get() = true }

/** The files of the last two days. A file opened from here lies over the list. */
internal class FreshView : Tools.Tool() {
    override val under get() = true
    var files by mutableStateOf<List<Storage.Found>?>(null)
    var picked by mutableStateOf<Set<String>>(emptySet())
}

/** Files from different folders kept together until they are sent or compressed. Only their paths are kept: nothing is moved. */
internal class Tray(private val app: Application, private val model: ArchiverModel) {
    var files by mutableStateOf(JSONArray(model.settings.getString("tray", "[]")).let { paths -> List(paths.length()) { File(paths.getString(it)) } }); private set
    /** Those that were thrown away or renamed meanwhile, or lie on a card that is out. */
    var missing by mutableStateOf<Set<File>>(emptySet()); private set
    val there get() = files.filter { it !in missing }

    private fun set(next: List<File>) {
        files = next
        model.settings.edit().putString("tray", JSONArray(next.map { it.path }).toString()).apply()
    }

    fun add(more: List<File>) {
        set((files + more).distinct().take(MOST))
        model.dropPicked()
        model.message = app.getString(R.string.tray_count, files.size)
    }
    fun remove(file: File) { set(files - file); if (files.isEmpty() && model.tools.open is TrayView) model.tools.close() }
    fun clear() { set(emptyList()); if (model.tools.open is TrayView) model.tools.close() }

    fun show() { model.tools.show(TrayView()); look() }
    private fun look(then: () -> Unit = {}) {
        val now = files
        model.viewModelScope.launch {
            missing = withContext(Dispatchers.IO) { now.filterTo(mutableSetOf()) { !it.exists() } }
            then()
        }
    }

    /** Looked at once more right before: the tray may have been open for an hour. */
    private fun use(act: (List<File>) -> Unit) = look {
        if (there.isEmpty()) return@look
        if (missing.isNotEmpty()) model.message = app.getString(R.string.tray_gone, missing.size)
        act(there)
    }
    fun send() = use { model.link.show(it) }
    fun share() = use(model.showing::shareSelected)
    fun compress() = use { model.tools.close(); model.making.compressShared(it) }
    fun pdf() = use { files ->
        model.tools.close()
        // The new document goes where new things are looked for.
        model.browse(Storage.downloads)
        if (files.all { Preview.isPdf(it.name) }) model.documents.open(files) else model.documents.scan(files)
    }

    fun fresh() {
        val view = FreshView()
        model.tools.show(view)
        view.job = model.viewModelScope.launch { view.files = withContext(Dispatchers.IO) { try { Storage.fresh(app) } catch (_: SecurityException) { emptyList() } } }
    }
    fun open(file: File) = when {
        Preview.shows(file.name) -> model.showing.look(file, listOf(file))
        Storage.isArchive(file.name) -> { model.tools.close(); model.openArchive(file) }
        else -> model.tools.show(file)
    }

    private companion object { const val MOST = 1000 }
}

/** What is in the clipboard, as a file. */
internal object Clip {
    /** Managers of passwords mark what is not to be kept anywhere. The name of the mark is the same on systems older than it. */
    fun fits(about: ClipDescription) = about.extras?.getBoolean("android.content.extra.IS_SENSITIVE") != true &&
        (0 until about.mimeTypeCount).any { about.getMimeType(it).let { type -> type.startsWith("text/") && type != "text/uri-list" || type.startsWith("image/") } }

    /** @param type of the picture, null for a text */
    fun name(word: String, type: String?, now: LocalDateTime = LocalDateTime.now(), ending: (String) -> String? = { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }) =
        "$word ${DateTimeFormatter.ofPattern("yyyy-MM-dd HH-mm").format(now)}.${if (type == null) "txt" else ending(type) ?: "png"}"
}
