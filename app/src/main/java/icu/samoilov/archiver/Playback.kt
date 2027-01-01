package icu.samoilov.archiver

import android.media.MediaMetadataRetriever
import androidx.compose.runtime.*
import icu.samoilov.archiver.ArchiverModel.Shown
import icu.samoilov.archiver.engine.Entry
import icu.samoilov.archiver.engine.ArchiveError
import icu.samoilov.archiver.engine.PasswordNeeded
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.random.Random

internal class Playback(items: List<Shown>, start: Int, file: File, override val folder: File?, val video: Boolean) : ArchiverModel.Viewing {
    var items by mutableStateOf(items); private set
    var at by mutableIntStateOf(start)
    val item get() = items[at]
    var source by mutableStateOf(file)
    var speed by mutableFloatStateOf(1f)
    var position: Int? = null
    var play = true
    var changing by mutableStateOf(false)
    val shared = mutableSetOf<File>()

    /** The folder being played, null for what comes from an archive or another app. */
    var top by mutableStateOf(file.parentFile.takeIf { folder == null }); private set
    var deep by mutableStateOf(false); private set
    var repeat by mutableStateOf(Sound.Repeat.Off)
    private var order by mutableStateOf<List<Int>?>(null)
    val shuffled get() = order != null
    /** This item came by itself after the one before. */
    var auto = false
    var archive: ArchiverModel.OpenArchive? = null
    var origin: String? = null
    /** Takes the next one out of the archive. False when the app is busy with something else. */
    var fromArchive: ((Int) -> Boolean)? = null

    /** What goes [step] after the one at [from], null at the end. */
    fun next(from: Int, step: Int): Int? = following(from, step, items.size, order, repeat == Sound.Repeat.All)

    fun shuffle(on: Boolean, random: Random = Random) {
        // What sounds now is the first, so that all the rest are still ahead.
        order = if (on) listOf(at) + (items.indices - at).shuffled(random) else null
    }

    /** Chosen by hand: it goes right after what sounds now, and nothing is left out because of it. */
    fun pick(index: Int) {
        val now = order ?: return
        if (index == at) return
        val rest = now - index
        val place = rest.indexOf(at) + 1
        order = rest.take(place) + index + rest.drop(place)
    }

    /** How many have sounded with this one, in the order they go. */
    val place get() = order?.indexOf(at) ?: at

    fun move(index: Int, file: File) { position = null; at = index; source = file }

    fun replace(files: List<File>, from: File, deep: Boolean) {
        val now = item
        val next = files.map { if (it == source) now else Shown(it) }
        val index = next.indexOf(now)
        if (index < 0) return
        items = next
        at = index
        top = from
        this.deep = deep
        if (shuffled) shuffle(true)
    }

    fun share(shown: Shown): File? {
        if (shown !== item) return null
        shared += source
        return source
    }
}

internal fun following(from: Int, step: Int, count: Int, order: List<Int>?, wrap: Boolean): Int? {
    if (count == 0) return null
    val place = (order?.indexOf(from) ?: from) + step
    val next = if (wrap && count > 1) place.mod(count) else place
    return if (next in 0 until count) order?.get(next) ?: next else null
}

// 3GP carries both. In an archive we only find out when we take this entry out.
internal fun video(file: File): Boolean {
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

/** A whole folder from its first track, or from [first]. */
internal suspend fun playback(top: File, deep: Boolean, first: File? = null, position: Int? = null): Playback? = withContext(Dispatchers.IO) {
    val files = if (deep) soundsBelow(top) else soundsIn(top)
    val file = first ?: files.firstOrNull() ?: return@withContext null
    val items = files.ifEmpty { listOf(file) }.map { ensureActive(); Shown(it) }
    val at = items.indexOfFirst { it.file == file }
    val view = if (at < 0) Playback(listOf(Shown(file)), 0, file, null, false) else Playback(items, at, file, null, false)
    if (at >= 0) view.replace(files, top, deep)
    view.position = position
    view
}

internal fun ArchiverModel.skip(view: Playback, step: Int, password: String? = archive?.content?.password): Boolean {
    if (viewing !== view || view.changing || busy != null) return false
    val current = documents.current()
    val open = archive ?: return false
    val folder = view.folder ?: return false
    val retry = { key: String -> skip(view, step, key); Unit }
    view.changing = true
    work(R.string.opening, retry, finish = { view.changing = false; Sound.moved(view) }) {
        var index = view.at
        var left = view.items.size
        while (current() && left-- > 0) {
            index = view.next(index, step) ?: return@work
            val entry = view.items[index].entry ?: return@work
            if (entry.encrypted && password == null) throw PasswordNeeded(false)
            val file = showing.take(open.content.copy(password = password), entry, folder) ?: throw ArchiveError(words(R.string.no_file))
            val matches = withContext(Dispatchers.IO) { video(file) == view.video }
            if (!current()) return@work
            if (!matches) {
                withContext(Dispatchers.IO) { file.delete() }
                continue
            }
            val previous = view.source
            view.move(index, file)
            active.archive = open.copy(content = open.content.copy(password = password))
            if (previous !in view.shared) withContext(Dispatchers.IO) { previous.delete() }
            return@work
        }
    }
    return true
}
