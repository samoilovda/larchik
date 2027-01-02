package icu.samoilov.archiver

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import java.io.File

/** A bookmark. @property place a page of a PDF, or a saved place in a book */
internal data class Bookmark(val place: Long, val title: String)

/** Bookmarks of one document, in the order of its pages. */
internal class Marks(context: Context, private val key: String?) {
    private val store: SharedPreferences = context.getSharedPreferences("marks", 0)
    /** What came from a locked archive leaves no traces. */
    val allowed get() = key != null
    var all by mutableStateOf(key?.let { parse(store.getString(it, null)) }.orEmpty()); private set

    fun add(mark: Bookmark) = write((all + mark).sortedBy { it.place })
    fun remove(mark: Bookmark) = write(all - mark)

    private fun write(next: List<Bookmark>) {
        val key = key ?: return
        all = next
        val text = JSONArray(next.map { JSONArray(listOf(it.place, it.title)) }).toString()
        if (next.isEmpty()) store.edit().remove(key).apply() else Places.save(store, key, 500) { putString(key, text) }
    }

    private fun parse(text: String?): List<Bookmark> = try {
        val list = JSONArray(text ?: "[]")
        List(list.length()) { i -> list.getJSONArray(i).let { Bookmark(it.getLong(0), it.getString(1)) } }
    } catch (_: JSONException) { emptyList() }
}

/** What is being read now: books and documents one goes back to. */
internal object Shelf {
    /** @property pages null for a book, which has only per cent */
    data class Item(val file: File, val title: String, val percent: Int, val page: Int, val pages: Int?, val time: Long)

    var items by mutableStateOf<List<Item>>(emptyList()); private set
    private var store: SharedPreferences? = null

    fun start(context: Context) {
        if (store != null) return
        val prefs = context.applicationContext.getSharedPreferences("shelf", 0)
        store = prefs
        items = parse(prefs.getString("items", null))
        refresh()
    }

    /** What has been deleted or taken away on its card leaves the shelf only from the screen: the card may come back. */
    var missing by mutableStateOf<Set<File>>(emptySet()); private set
    fun refresh() {
        val now = items
        process.launch { missing = withContext(Dispatchers.IO) { now.map { it.file }.filterNot { it.isFile }.toSet() } }
    }

    /** One look at the first page is not reading yet. */
    fun put(item: Item) {
        val known = items.any { it.file == item.file }
        if (!known && (if (item.pages == null) item.percent == 0 else item.page == 0 || item.pages < SHORT)) return
        write((listOf(item) + items.filter { it.file != item.file }).take(MOST))
    }

    fun remove(item: Item) = write(items.filter { it.file != item.file })

    private fun write(next: List<Item>) {
        items = next
        store?.edit()?.putString("items", JSONArray(next.map { JSONArray(listOf(it.file.path, it.title, it.percent, it.page, it.pages ?: 0, it.time)) }).toString())?.apply()
    }

    private fun parse(text: String?): List<Item> = try {
        val list = JSONArray(text ?: "[]")
        List(list.length()) { i -> list.getJSONArray(i).let { Item(File(it.getString(0)), it.getString(1), it.getInt(2), it.getInt(3), it.getInt(4).takeIf { n -> n > 0 }, it.getLong(5)) } }
    } catch (_: JSONException) { emptyList() }

    private const val MOST = 20
    private const val SHORT = 5
}
