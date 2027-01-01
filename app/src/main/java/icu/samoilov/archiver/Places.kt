package icu.samoilov.archiver

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.io.File

/** Where books, documents and recordings were left. */
internal object Places {
    private val queue = Dispatchers.IO.limitedParallelism(1)

    /** @param origin the link of a copy another app gave */
    fun key(item: ArchiverModel.Shown, file: File, open: ArchiverModel.OpenArchive?, origin: String?): String? {
        val chain = generateSequence(open) { it.outer }.toList()
        return when {
            origin != null -> JSONArray(listOf(origin, file.length())).toString()
            item.file != null -> JSONArray(listOf(file.path, file.length(), file.lastModified())).toString()
            item.entry?.encrypted == true || chain.any { it.content.password != null || it.content.entries.any { entry -> entry.encrypted } } -> null
            else -> chain.lastOrNull()?.source?.let {
                val path = chain.dropLast(1).asReversed().map { nested -> nested.source.name }
                JSONArray(listOf(it.path, it.length(), it.lastModified(), path, item.key, item.entry?.size, item.entry?.modified)).toString()
            }
        }
    }

    private fun playback(context: Context) = context.getSharedPreferences("playback", 0)

    fun track(context: Context, item: ArchiverModel.Shown, file: File, open: ArchiverModel.OpenArchive?, origin: String?): Pair<String?, Int> {
        val key = key(item, file, open, origin)
        return key to (key?.let { playback(context).getInt(it, 0) } ?: 0)
    }

    fun rememberTrack(context: Context, key: String?, duration: Int, position: Int) {
        val value = playbackPlace(duration, position) ?: return
        if (key != null) save(playback(context), key) { putInt(key, value) }
    }

    fun save(store: SharedPreferences, key: String, write: SharedPreferences.Editor.() -> Unit) {
        process.launch(queue) {
            val old = JSONArray(store.getString("order", "[]"))
            val keys = List(old.length()) { old.getString(it) } - key + key
            val edit = store.edit().apply(write)
            keys.dropLast(100).forEach { edit.remove(it) }
            edit.putString("order", JSONArray(keys.takeLast(100)).toString()).apply()
        }
    }
}
