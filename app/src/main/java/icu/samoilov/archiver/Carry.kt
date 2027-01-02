package icu.samoilov.archiver

import android.content.Context
import android.provider.MediaStore
import icu.samoilov.archiver.engine.ArchiveError
import icu.samoilov.archiver.engine.RustCore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * What is being read, in a small file to go on with on another device. It has no documents in it, only where they
 * were left: there a document is known by its name and size.
 */
internal data class Carried(val name: String, val size: Long, val title: String, val percent: Int, val page: Int, val pages: Int?, val time: Long, val book: Long, val mark: Int, val marks: List<Bookmark>) {
    companion object {
        const val EXTENSION = "larchik-places"
        private const val HEAD = "larchik-places 1"

        fun write(all: List<Carried>) = buildString {
            append(HEAD).append('\n')
            fun line(vararg parts: Any) { append(parts.joinToString("\t") { RustCore.escape(it.toString()) }).append('\n') }
            for (one in all) {
                line("D", one.name, one.size, one.title, one.percent, one.page, one.pages ?: 0, one.time, one.book, one.mark)
                for (mark in one.marks) line("M", mark.place, mark.title)
            }
        }

        /** @return null when it is no such file. A line that makes no sense is passed over: it may come from a newer Larchik. */
        fun read(text: String): List<Carried>? {
            val lines = text.lines()
            if (lines.firstOrNull() != HEAD) return null
            val all = mutableListOf<Carried>()
            for (line in lines.drop(1)) {
                val f = line.split('\t').map(RustCore::unescape)
                try {
                    if (f[0] == "D" && all.size < 200) all += Carried(f[1], f[2].toLong(), f[3].take(300), f[4].toInt().coerceIn(0, 100), f[5].toInt().coerceAtLeast(0), f[6].toInt().takeIf { it > 0 }, f[7].toLong(), f[8].toLong().coerceAtLeast(0), f[9].toInt().coerceAtLeast(0), emptyList())
                    else if (f[0] == "M" && all.last().marks.size < 500) all += all.removeAt(all.lastIndex).let { it.copy(marks = it.marks + Bookmark(f[1].toLong().coerceAtLeast(0), f[2].take(300))) }
                } catch (_: NumberFormatException) {} catch (_: IndexOutOfBoundsException) {} catch (_: NoSuchElementException) {}
            }
            return all
        }
    }
}

/** Takes the places of what is being read to another device and back. */
internal class Carry(private val context: Context, private val model: ArchiverModel) {
    private fun books() = context.getSharedPreferences("books", 0)
    private fun pages() = context.getSharedPreferences("pdf", 0)
    private fun key(file: File) = checkNotNull(Places.key(ArchiverModel.Shown(file), file, null, null))

    fun send() = model.work(R.string.saving) {
        val out = withContext(Dispatchers.IO) {
            val all = Shelf.items.filter { it.file.isFile }.map {
                val key = key(it.file)
                Carried(it.file.name, it.file.length(), it.title, it.percent, it.page, it.pages, it.time, books().getLong(key, 0), pages().getInt(key, 0), Marks(context, key).all)
            }
            val dir = model.opened.resolve(System.nanoTime().toString()).also { it.mkdirs() }
            copies.add(dir)
            dir.resolve("${context.getString(R.string.shelf)}.${Carried.EXTENSION}").also { it.writeText(Carried.write(all)) }
        }
        model.showing.shareSelected(listOf(out))
    }

    fun take(file: File) = model.work(R.string.opening) {
        val (found, missing) = withContext(Dispatchers.IO) {
            val all = (if (file.length() > 4_000_000) null else Carried.read(file.readText())) ?: throw ArchiveError(context.getString(R.string.carry_bad))
            all.map { it to look(it) }.partition { it.second != null }
        }
        var moved = 0
        for ((one, here) in found.sortedBy { it.first.time }) {
            val known = Shelf.items.find { it.file == here }
            // Here it has been read since: the newer place stays, and only the bookmarks are added.
            val newer = known == null || known.time < one.time
            val key = key(here!!)
            val marks = Marks(context, key)
            (one.marks - marks.all.toSet()).forEach(marks::add)
            if (!newer) continue
            moved++
            if (one.book > 0) Places.save(books(), key) { putLong(key, one.book) }
            if (one.mark > 0) Places.save(pages(), key) { putInt(key, one.mark) }
            Shelf.put(Shelf.Item(here, one.title, one.percent, one.page, one.pages, one.time))
        }
        if (missing.isEmpty()) model.message = context.getString(R.string.carry_done, moved) + if (moved < found.size) " " + context.getString(R.string.carry_newer, found.size - moved) else ""
        else throw ArchiveError(context.getString(R.string.carry_missing, moved, model.extracting.listed(missing.map { it.first.name })))
    }

    /** Of two copies the one that is being read here. */
    private fun look(one: Carried): File? = Shelf.items.map { it.file }.find { it.name == one.name && it.isFile && it.length() == one.size } ?: context.contentResolver.query(
        MediaStore.Files.getContentUri("external"), arrayOf(MediaStore.MediaColumns.DATA), "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.SIZE} = ?", arrayOf(one.name, one.size.toString()), null,
    )?.use { rows -> generateSequence { if (rows.moveToNext()) rows.getString(0) else null }.filterNotNull().map(::File).firstOrNull { it.isFile && it.length() == one.size && "/${Trash.FOLDER}/" !in it.path } }
}
