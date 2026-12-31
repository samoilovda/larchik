package icu.samoilov.archiver

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** One stat per file, including the one needed to put folders first. */
internal class FileInfo(val folder: Boolean, val modified: Long, val size: Long) {
    companion object {
        fun read(file: File): FileInfo? = try {
            val info = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
            FileInfo(info.isDirectory, info.lastModifiedTime().toMillis(), info.size())
        } catch (_: IOException) { null }
    }
}

/** Null until the list, the rows and their totals can be shown together. */
internal class FolderPage(
    val files: List<File>? = null, val info: Map<File, FileInfo> = emptyMap(),
    val folders: Int = 0, val bytes: Long = 0, val free: Long? = null,
) {
    fun sorted(order: ArchiverModel.Order, weights: Map<File, Long>): FolderPage {
        val by: Comparator<File> = when (order.by) {
            ArchiverModel.By.Name -> compareBy(Storage.natural) { it.name }
            ArchiverModel.By.Date -> compareBy { info.getValue(it).modified }
            ArchiverModel.By.Size -> compareBy { file -> info.getValue(file).let { if (it.folder) weights[file] ?: 0 else it.size } }
        }
        val sorted = files?.sortedWith(compareBy<File> { !info.getValue(it).folder }.then(if (order.back) by.reversed() else by).thenBy(Storage.natural) { it.name })
        return FolderPage(sorted, info, folders, bytes, free)
    }

    companion object {
        suspend fun read(folder: File, hidden: Boolean, detailed: Boolean): FolderPage? {
            val all = folder.listFiles() ?: return null
            val job = currentCoroutineContext()
            val info = LinkedHashMap<File, FileInfo>()
            var folders = 0
            var bytes = 0L
            for (file in all) {
                job.ensureActive()
                if (!FileActions.visible(file.name, hidden)) continue
                val row = FileInfo.read(file) ?: continue
                info[file] = row
                if (row.folder) folders++ else bytes += row.size
            }
            return FolderPage(info.keys.toList(), info, folders, bytes, if (detailed) folder.usableSpace else null)
        }
    }
}

/** Before Android 12, system Back finishes even the launcher activity and clears its ViewModel. */
internal fun handleBack(inside: Boolean, busy: Boolean, sdk: Int) = inside || busy && sdk < 31

/** Only paths and search terms. A nested copy disappears at startup, but its outer archive stays. */
internal fun navigation(
    folder: File?, choosing: Boolean, search: String?, archive: ArchiverModel.OpenArchive?, cache: File, picker: File? = null,
): Map<String, String> {
    val open = generateSequence(archive) { it.outer }.lastOrNull()
    if (open?.source?.startsWith(cache) == true) return emptyMap()
    return buildMap {
        if (folder != null) {
            put("folder", folder.path)
            if (choosing) put("choose", "1")
            if (search != null) put("search", search)
        }
        if (open != null) {
            put("source", open.source.path)
            put("home", open.home.path)
            put("path", open.path)
            open.content.encoding?.let { put("encoding", it.name) }
            open.finding?.let { put("find", it) }
            if (picker != null && open === archive) put("picker", picker.path)
        }
    }.filterValues { it.length <= 4096 }
}

/** A missing card must not send us into /storage or /. */
internal fun nearest(folder: File, roots: List<File>): File {
    val storage = roots.firstOrNull { folder.startsWith(it) } ?: return roots.first()
    return generateSequence(folder) { it.parentFile }.takeWhile { it.startsWith(storage) }
        .firstOrNull { it.isDirectory && it.canRead() } ?: roots.first()
}

internal fun Panels.location(cache: File, picker: File? = null): Map<String, String> = buildMap {
    for ((index, panel) in both.withIndex()) with(panel) {
        val picking = picker.takeIf { this === active }
        val saved = navigation(folder, choosing, search?.text, archive, cache, picking)
        if (saved.isEmpty() && !start) return@with
        val prefix = if (index == 0) "" else "right."
        for ((key, value) in saved) put(prefix + key, value)
        val chips = search?.chips.orEmpty()
        if ("search" in saved && chips.isNotEmpty()) put(prefix + "chips", chips.joinToString(",") { it.name })
        val open = generateSequence(archive) { it.outer }.lastOrNull()
        val key = when {
            "picker" in saved -> "picker/$picking"
            open != null -> open.listKey
            search != null -> "search"
            else -> folder?.path.orEmpty()
        }
        lists[key]?.let { put(prefix + "scroll", "${it.firstVisibleItemIndex},${it.firstVisibleItemScrollOffset}") }
        grids[key]?.let { put(prefix + "grid", "${it.firstVisibleItemIndex},${it.firstVisibleItemScrollOffset}") }
    }
    if (active === both.last()) put("active", "right")
}

internal fun Panel.position(saved: Map<String, String>, key: String) {
    saved["grid"]?.let {
        val index = it.substringBefore(',').toIntOrNull() ?: return@let
        val offset = it.substringAfter(',').toIntOrNull() ?: return@let
        if (index >= 0 && offset >= 0) grids[key] = LazyGridState(index, offset)
    }
    val scroll = saved["scroll"] ?: return
    val index = scroll.substringBefore(',').toIntOrNull() ?: return
    val offset = scroll.substringAfter(',').toIntOrNull() ?: return
    if (index >= 0 && offset >= 0) lists[key] = LazyListState(index, offset)
}

internal fun Panels.locations(saved: Map<String, String>): Map<Panel, Map<String, String>> {
    active = if (saved["active"] == "right") both.last() else both.first()
    val left = saved.filterKeys { !it.startsWith("right.") && it != "active" }
    val right = saved.filterKeys { it.startsWith("right.") }.mapKeys { it.key.removePrefix("right.") }
    return mapOf(both.first() to left, both.last() to right).onEach { (panel, state) ->
        val path = state["folder"]
        if (path != null) {
            panel.folder = File(path)
            panel.choosing = state["choose"] == "1"
            val chips = state["chips"].orEmpty().split(',')
            panel.search = state["search"]?.let { FileActions.Search(it, Filter.entries.filterTo(mutableSetOf()) { chip -> chip.name in chips }) }
        }
        if ("source" !in state) panel.position(state, if ("search" in state) "search" else path.orEmpty())
    }
}
