package icu.samoilov.archiver

import android.media.MediaMetadataRetriever
import androidx.compose.runtime.*
import androidx.lifecycle.viewModelScope
import icu.samoilov.archiver.ArchiverModel.Shown
import icu.samoilov.archiver.engine.Entry
import icu.samoilov.archiver.engine.ArchiveError
import icu.samoilov.archiver.engine.PasswordNeeded
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

internal class Playback(val items: List<Shown>, start: Int, file: File, override val folder: File?, val video: Boolean) : ArchiverModel.Viewing {
    var at by mutableIntStateOf(start)
    val item get() = items[at]
    var source by mutableStateOf(file)
    var speed by mutableFloatStateOf(1f)
    var position: Int? = null
    var play = true
    var changing by mutableStateOf(false)
    val shared = mutableSetOf<File>()

    fun share(shown: Shown): File? {
        if (shown !== item) return null
        shared += source
        return source
    }
}

// 3GP carries both. In an archive we only find out when we take this entry out.
private fun video(file: File): Boolean {
    if (!file.extension.equals("3gp", true)) return movie(file.name)
    return try {
        MediaMetadataRetriever().use { reader ->
            file.inputStream().use { reader.setDataSource(it.fd) }
            reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
        }
    } catch (_: Exception) { true }
}

internal suspend fun playback(item: Shown, file: File, folder: File?, files: List<File> = emptyList(), entries: List<Entry> = emptyList()) =
    withContext(Dispatchers.IO) {
        val video = video(file)
        val items = if (folder == null) tracks(files, item.key, video) {
            ensureActive()
            it.path.takeIf { path -> playable(path) && it.isFile }
        }.map { ensureActive(); Shown(it) }
        else tracks(entries, item.key, video) { entry ->
            ensureActive()
            if (entry.isFolder) null else entry.path
        }.map { ensureActive(); Shown(it) }
        val start = items.indexOfFirst { ensureActive(); it.key == item.key }
        if (start < 0) Playback(listOf(item), 0, file, folder, video) else Playback(items, start, file, folder, video)
    }

internal fun ArchiverModel.skip(view: Playback, step: Int, password: String? = archive?.content?.password) {
    if (viewing !== view || view.changing || busy != null) return
    val current = documents.current()
    val open = archive
    val folder = view.folder
    val retry = { key: String -> skip(view, step, key) }
    suspend fun change() {
        var index = view.at
        while (current()) {
            index += step
            val item = view.items.getOrNull(index) ?: return
            val entry = item.entry
            val file = if (entry == null) item.file!! else {
                if (open == null || folder == null) return
                if (entry.encrypted && password == null) throw PasswordNeeded(false)
                take(open.content.copy(password = password), entry, folder) ?: throw ArchiveError(words(R.string.no_file))
            }
            val matches = withContext(Dispatchers.IO) { video(file) == view.video }
            if (!current()) return
            if (!matches) {
                if (entry != null) withContext(Dispatchers.IO) { file.delete() }
                continue
            }
            val previous = view.source
            view.position = null
            view.source = file
            view.at = index
            if (entry != null && open != null) {
                active.archive = open.copy(content = open.content.copy(password = password))
                if (previous !in view.shared) withContext(Dispatchers.IO) { previous.delete() }
            }
            return
        }
    }
    view.changing = true
    if (folder == null) viewModelScope.launch {
        try { change() } finally { view.changing = false }
    } else work(R.string.opening, retry, finish = { view.changing = false }) { change() }
}
