package icu.samoilov.archiver

import android.content.Context
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * @property number of the track, with the disc in the thousands; 0 when it is not known
 * @property id by which the phone keeps the cover
 */
internal class Tag(val title: String?, val artist: String?, val album: String?, val duration: Int, val band: String? = null, val number: Int = 0, val id: Long = 0)

/** What the phone knows about the music already. Reading thousands of files anew would take minutes. */
internal suspend fun tags(context: Context): Map<String, Tag> = withContext(Dispatchers.IO) {
    val found = HashMap<String, Tag>()
    try {
        @Suppress("DEPRECATION")
        val columns = arrayOf(MediaStore.Audio.Media.DATA, MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.ALBUM, MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.ALBUM_ARTIST, MediaStore.Audio.Media.TRACK, MediaStore.Audio.Media._ID)
        context.contentResolver.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, columns, null, null, null)?.use {
            fun text(column: Int) = it.getString(column)?.trim()?.takeIf { text -> text.isNotEmpty() && text != MediaStore.UNKNOWN_STRING }
            while (it.moveToNext()) {
                val path = it.getString(0) ?: continue
                // Without a tag the phone puts the name of the folder in the place of the album.
                val album = text(3)?.takeIf { album -> text(2) != null || album != path.substringBeforeLast('/').substringAfterLast('/') }
                found[path] = named(path.substringAfterLast('/'), Tag(text(1), text(2), album, it.getInt(4), text(5), it.getInt(6), it.getLong(7)))
            }
        }
    } catch (_: RuntimeException) { /* The names of the files are enough. */ }
    found
}

private val dash = Regex("\\s+[-\u2013\u2014]\\s+")
private val count = Regex("^\\d{1,3}(?:\\s*[.)]\\s*|\\s+[-\u2013\u2014]\\s+)|^0\\d\\s+")

/** Much music has no artist in its tag, and "Artist - Title" for a name. A guess, for the screen only: the file stays as it is. */
internal fun named(file: String, tag: Tag): Tag {
    if (tag.artist != null) return tag
    val parts = (tag.title ?: file.substringBeforeLast('.')).replace(count, "").split(dash, 2)
    if (parts.size < 2 || parts.any { it.isBlank() } || parts[0].none { it.isLetter() }) return tag
    return Tag(parts[1].trim(), parts[0].trim(), tag.album, tag.duration, tag.band, tag.number, tag.id)
}

/** Artist and title, as far as they are known. */
internal fun heading(file: String, tag: Tag?): String {
    val name = tag?.title ?: file.substringBeforeLast('.')
    return if (tag?.artist == null) name else "${tag.artist} \u2014 $name"
}

/** Every word is somewhere in the name, the artist or the album. */
internal fun matches(query: String, file: String, tag: Tag?): Boolean =
    query.split(' ').all { word -> listOf(file, tag?.title, tag?.artist, tag?.album).any { it?.contains(word, true) == true } }
