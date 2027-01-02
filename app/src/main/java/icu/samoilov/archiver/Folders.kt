package icu.samoilov.archiver

import icu.samoilov.archiver.install.appFile
import java.io.File

internal enum class Layout { List, Details, Grid }

internal data class Views(val detailed: Boolean, val grids: List<File>) {
    fun at(folder: File?) = when {
        folder in grids -> Layout.Grid
        detailed -> Layout.Details
        else -> Layout.List
    }

    fun next(folder: File?) = when (at(folder)) {
        Layout.List -> copy(detailed = true)
        Layout.Details -> if (folder == null) copy(detailed = false) else copy(grids = (grids + folder).takeLast(200))
        Layout.Grid -> Views(false, grids - folder!!)
    }
}

internal fun List<File>.pin(folder: File) = when {
    folder in this -> this - folder
    size >= 20 -> this
    else -> listOf(folder) + this
}

internal fun List<File>.moved(from: File, to: File) = map {
    if (it.startsWith(from)) to.resolve(it.relativeTo(from)) else it
}.distinct()

internal fun List<File>.quickFolders(others: List<Storage.Card>, title: (File) -> String): List<Storage.Card> {
    val names = groupingBy(title).eachCount()
    return map {
        val name = title(it)
        val parent = it.parentFile
        Storage.Card(it, if (names[name] == 1 || parent == null) name else "${title(parent)}/$name")
    } + others.filter { it.folder !in this }
}

internal enum class Filter { Photos, Documents, Archives, Apk, Large, Week }

private val documents = setOf("txt", "pdf", "ppt", "pptx", "odp", "rtf", "csv")

internal fun filter(text: String, chips: Set<Filter>, now: Long): (File, FileInfo) -> Boolean {
    val matches = FileActions.matcher(text.trim())
    val kinds = chips - Filter.Large - Filter.Week
    return { file, row ->
        matches(file.name) &&
            (Filter.Large !in chips || !row.folder && row.size > 100L * 1024 * 1024) &&
            (Filter.Week !in chips || row.modified in (now - 7 * 86400000L)..now) &&
            (kinds.isEmpty() || !row.folder && when {
                file.appFile() -> Filter.Apk in kinds
                Filter.Documents in kinds && readable(file.name) -> true
                Storage.isArchive(file.name) -> Filter.Archives in kinds
                Preview.isPicture(file.name) -> Filter.Photos in kinds
                else -> Filter.Documents in kinds && file.extension.lowercase() in documents
            })
    }
}

internal fun visibleSelection(picked: Set<String>, visible: Map<File, FileInfo>, choosing: Boolean) =
    if (choosing) picked else picked.filterTo(mutableSetOf()) { File(it) in visible }

internal fun notifyAfter(elapsed: Long, foreground: Boolean, cancelled: Boolean) = elapsed > 10_000 && !foreground && !cancelled

internal fun resultFolder(place: File, cache: File) = place.takeUnless { it.startsWith(cache) }
