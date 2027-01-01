package icu.samoilov.archiver

import android.content.Context
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class Tag(val title: String?, val artist: String?, val album: String?, val duration: Int)

/** What the phone knows about the music already. Reading thousands of files anew would take minutes. */
internal suspend fun tags(context: Context): Map<String, Tag> = withContext(Dispatchers.IO) {
    val found = HashMap<String, Tag>()
    try {
        @Suppress("DEPRECATION")
        val columns = arrayOf(MediaStore.Audio.Media.DATA, MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.ALBUM, MediaStore.Audio.Media.DURATION)
        context.contentResolver.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, columns, null, null, null)?.use {
            fun text(column: Int) = it.getString(column)?.takeIf { text -> text.isNotBlank() && text != MediaStore.UNKNOWN_STRING }
            while (it.moveToNext()) found[it.getString(0) ?: continue] = Tag(text(1), text(2), text(3), it.getInt(4))
        }
    } catch (_: RuntimeException) { /* The names of the files are enough. */ }
    found
}

/** Artist and title, as far as they are known. */
internal fun heading(file: String, tag: Tag?): String {
    val name = tag?.title ?: file.substringBeforeLast('.')
    return if (tag?.artist == null) name else "${tag.artist} — $name"
}

/** Every word is somewhere in the name, the artist or the album. */
internal fun matches(query: String, file: String, tag: Tag?): Boolean =
    query.split(' ').all { word -> listOf(file, tag?.title, tag?.artist, tag?.album).any { it?.contains(word, true) == true } }
