package icu.samoilov.archiver

import java.io.File

/** One artist or one album out of a folder with music. @property name null for what has none in its tags */
internal class Group(val kind: Kind, val key: String, val name: String?, val by: String?, val files: List<File>) {
    enum class Kind { Artist, Album }
}

private val guest = Regex("\\s+[(\\[]?(?:feat|ft|featuring)\\b.*$", RegexOption.IGNORE_CASE)

/** With whom somebody sang is no artist of its own. */
internal fun leader(artist: String) = artist.replace(guest, "").trim().ifEmpty { artist }

/**
 * The artists or the albums of [files], by name; what has no name goes last. Inside one the tracks go album by album and by their numbers,
 * and where those are not known as they lie in the folder.
 */
internal fun groups(files: List<File>, tags: Map<String, Tag>, kind: Group.Kind): List<Group> {
    fun key(file: File): String {
        val tag = tags[file.path]
        if (kind == Group.Kind.Artist) return tag?.artist?.let(::leader)?.lowercase().orEmpty()
        val album = tag?.album ?: return ""
        // There is more than one "Greatest Hits".
        return album.lowercase() + "\n" + (tag.band?.lowercase() ?: file.parent)
    }
    val place = HashMap<File, Int>(files.size * 2)
    files.forEachIndexed { at, file -> place[file] = at }
    val order = compareBy<File>({ if (kind == Group.Kind.Artist) tags[it.path]?.album?.lowercase() ?: "\uffff" else "" }, { tags[it.path]?.number?.takeIf { n -> n > 0 } ?: Int.MAX_VALUE }, { place[it] })
    return files.groupBy(::key).map { (key, all) ->
        val first = tags[all.first().path]
        val artists = all.mapNotNull { tags[it.path]?.artist?.let(::leader) }.distinctBy { it.lowercase() }
        when {
            key.isEmpty() -> Group(kind, key, null, null, all.sortedWith(order))
            kind == Group.Kind.Artist -> Group(kind, key, first?.artist?.let(::leader), null, all.sortedWith(order))
            else -> Group(kind, key, first?.album, first?.band ?: artists.singleOrNull(), all.sortedWith(order))
        }
    }.sortedWith(compareBy<Group> { it.name == null }.thenBy(Storage.natural) { it.name.orEmpty() })
}
