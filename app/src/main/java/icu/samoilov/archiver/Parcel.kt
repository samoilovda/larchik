package icu.samoilov.archiver

import icu.samoilov.archiver.engine.sweep
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import icu.samoilov.archiver.engine.ArchiveError
import icu.samoilov.archiver.engine.Step
import icu.samoilov.archiver.scan.writePhotos
import kotlinx.coroutines.*
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files

/**
 * What is done to files before they go to somebody. With a [name] it is a recipe and is kept.
 * @property limit the most all of it may take, an archive is cut into pieces of this size
 * @property locked a password is asked for each time: it is never kept with the recipe
 */
internal data class Parcel(
    val name: String = "", val clean: Boolean = true, val side: Int = 0, val mark: String = "",
    val shape: Shape = Shape.Separate, val limit: Long = 0, val locked: Boolean = false, val sums: Boolean = false, val card: Boolean = false,
) {
    enum class Shape { Separate, Pdf, Zip, Seven, Page }
    val archive get() = shape == Shape.Zip || shape == Shape.Seven
    /** A page that asks for no password would be of no use. */
    val asks get() = archive && locked || shape == Shape.Page

    fun save() = listOf(name, clean, side, mark, shape.name, limit, locked, sums, card).joinToString(FIELD) { it.toString().filterNot { c -> c < ' ' } }

    companion object {
        private const val FIELD = "\u001F"
        fun read(line: String): Parcel? {
            val parts = line.split(FIELD)
            if (parts.size < 8 || parts[0].isBlank()) return null
            return Parcel(parts[0], parts[1].toBoolean(), parts[2].toIntOrNull()?.takeIf { it in 0..20_000 } ?: return null, parts[3],
                Shape.entries.find { it.name == parts[4] } ?: return null, parts[5].toLongOrNull()?.takeIf { it >= 0 } ?: return null, parts[6].toBoolean(), parts[7].toBoolean(), parts.getOrNull(8).toBoolean())
        }

        /** Side and quality, each smaller than the last. The first is what was asked for. */
        fun ladder(side: Int) = listOf(side to 85) + listOf(2560 to 80, 2048 to 75, 1600 to 70, 1280 to 65, 1024 to 55, 800 to 45).filter { side == 0 || it.first < side }
    }
}

/** Copies a PNG without its texts, dates and places. The picture stays as it was, to the last bit. */
internal fun stripPng(input: InputStream, out: OutputStream, cancel: () -> Unit) {
    val data = DataInputStream(input)
    val mark = ByteArray(8).also(data::readFully)
    if (!mark.contentEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 13, 10, 26, 10))) throw IOException()
    out.write(mark)
    val buffer = ByteArray(65536)
    while (true) {
        cancel()
        val size = data.readInt()
        if (size < 0) throw IOException()
        val type = ByteArray(4).also(data::readFully)
        val name = String(type, Charsets.ISO_8859_1)
        val keep = name[0].isUpperCase() || name in kept
        if (keep) {
            out.write(byteArrayOf((size ushr 24).toByte(), (size ushr 16).toByte(), (size ushr 8).toByte(), size.toByte()))
            out.write(type)
        }
        var left = size.toLong() + 4
        while (left > 0) {
            val n = data.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (n < 0) throw EOFException()
            if (keep) out.write(buffer, 0, n)
            left -= n
        }
        // Whatever somebody has put after the end stays behind.
        if (name == "IEND") return
    }
}
/** Colours, transparency and animation: without them the picture looks different. */
private val kept = setOf("tRNS", "gAMA", "cHRM", "sRGB", "iCCP", "sBIT", "bKGD", "pHYs", "cICP", "acTL", "fcTL", "fdAT")

/** Parcels that are kept under a name. */
internal class Recipes(private val model: ArchiverModel) {
    fun load() = model.settings.getString("recipes", null).orEmpty().split('\n').mapNotNull(Parcel::read)
    fun store(all: List<Parcel>) {
        model.settings.edit().putString("recipes", all.joinToString("\n") { it.save() }).apply()
        val app = model.getApplication<android.app.Application>()
        val manager = app.getSystemService(ShortcutManager::class.java) ?: return
        // The icon on the home screen has room for few, and three are always there.
        runCatching {
            manager.dynamicShortcuts = all.take(2).map {
                ShortcutInfo.Builder(app, "recipe ${it.name}").setShortLabel(it.name).setIcon(Icon.createWithResource(app, R.drawable.ic_compress))
                    .setIntent(Intent(RECIPE, null, app, MainActivity::class.java).putExtra("recipe", it.name)).build()
            }
        }
    }
    companion object { const val RECIPE = "icu.samoilov.archiver.RECIPE" }
}

/** @param name of the PDF or the archive, without an extension */
internal fun ArchiverModel.pack(files: List<File>, home: File, parcel: Parcel, name: String, password: String?, share: Boolean, done: () -> Unit) {
    val photos = files.filter(::canLighten).toSet()
    if (share && parcel.shape == Parcel.Shape.Separate && files.size + (if (parcel.sums) 1 else 0) > ArchiverModel.SHARED) { showing.shareLimit(files.size); return }
    val place = if (share) opened else home
    work(R.string.saving, into = place) {
        if (!share) scratch.checkPlace(place)
        val part = scratch.temporary(place, own = share)
        try {
            val (dir, made) = withContext(Dispatchers.IO) {
                place.mkdirs()
                Files.createDirectory(part.toPath())
                val out = part.resolve("out").also { Files.createDirectory(it.toPath()) }
                val made = when (parcel.shape) {
                    Parcel.Shape.Separate -> fit(files, photos, parcel, part) { ready, _ -> ready }
                    Parcel.Shape.Pdf -> fit(files, photos, parcel, part) { ready, quality ->
                        val pdf = out.resolve("$name.pdf")
                        writePhotos(pdf, ready.map { DocPage(it) }, quality, { ensureActive() }) {}
                        listOf(pdf)
                    }
                    Parcel.Shape.Page -> fit(files, photos, parcel, part) { ready, _ ->
                        if (ready.sumOf { it.length() } > Capsule.MOST) throw ArchiveError(words(R.string.capsule_big, Storage.size(getApplication(), Capsule.MOST)))
                        val page = getApplication<android.app.Application>().assets.open("capsule.html").bufferedReader().use { it.readText() }
                        val target = out.resolve("$name.html")
                        Capsule.write(ready, checkNotNull(password), page, target) { ensureActive(); advance(Step(it)) }
                        listOf(target)
                    }
                    else -> {
                        val ready = try { prepare(files, photos, parcel, parcel.side to 85, part) { advance(Step(it / 2)) } }
                        catch (e: TooLarge) { throw ArchiveError(words(R.string.lighter_too_large, e.file.name)) }
                        archiver.create(out.resolve(name + if (parcel.shape == Parcel.Shape.Seven) ".7z" else ".zip"), ready, 5, password, parcel.limit) { advance(Step(50 + it.percent / 2)) }
                        out.listFiles().orEmpty().sortedBy { it.name }.let { pieces ->
                            // A single piece opens by itself and needs no number.
                            val only = pieces.singleOrNull()
                            if (only != null && only.name.endsWith(".001")) listOf(out.resolve(only.name.dropLast(4)).also { Files.move(only.toPath(), it.toPath()) }) else pieces
                        }
                    }
                }
                // What nothing was done to is sent as it is, but a folder of copies has to have all of it.
                val whole = made.map { file ->
                    ensureActive()
                    if (file.parentFile == out || share && file in files) file
                    else Storage.free(out, file.name).also { if (file in files) Files.copy(file.toPath(), it.toPath()) else Files.move(file.toPath(), it.toPath()) }
                }
                val sums = if (!parcel.sums) null else Storage.free(out, "$name.sha256").also { list ->
                    list.writeText(whole.map { "${actions.sum(it, "SHA-256")}  ${it.name}\n" }.joinToString(""))
                }
                val all = whole + listOfNotNull(sums)
                val new = all.filter { it.parentFile == out }
                if (new.isEmpty()) return@withContext null to all
                if (share || new.size > 1) {
                    val dir = if (share) place.resolve(System.nanoTime().toString()) else Storage.free(place, name, folder = true)
                    Files.move(out.toPath(), dir.toPath())
                    if (!share) media.added(dir)
                    dir to all.map { if (it in new) dir.resolve(it.name) else it }
                } else {
                    val target = Storage.free(place, new.single().name)
                    Files.move(new.single().toPath(), target.toPath())
                    media.added(target)
                    target to listOf(target)
                }
            }
            var copied = R.string.card_copied
            if (parcel.card) {
                val text = withContext(Dispatchers.IO) { card(made, { Storage.size(getApplication(), it) }) { file -> actions.sum(file, "SHA-256") } }
                // Android passes no more than this between apps.
                if (text.length > ArchiverModel.CLIP) copied = R.string.card_long
                else getApplication<android.app.Application>().getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText("", text))
            }
            if (share) {
                dir?.let(copies::add)
                // What another app has lent is needed until this one has passed it on.
                made.mapNotNull { it.parentFile }.filter { it.parentFile == received }.forEach(copies::add)
                done()
                showing.shareSelected(made)
            } else {
                done()
                message = words(R.string.saved, dir!!.path) + if (parcel.card) " " + words(copied) else ""
            }
        } finally { withContext(NonCancellable + Dispatchers.IO) { scratch.discard(part, false) } }
    }
}

/** A few words on what is being sent, to paste beside it: whoever gets it can tell if all of it has come. */
internal suspend fun card(files: List<File>, size: (Long) -> String, sum: suspend (File) -> String): String {
    val head = (if (files.size > 1) "${files.size} × " else "") + size(files.sumOf { it.length() })
    return (listOf(head) + files.mapIndexed { i, file -> (if (files.size > 1) "${i + 1}/${files.size} " else "") + "${file.name} · ${size(file.length())}\nSHA-256 ${sum(file)}" }).joinToString("\n")
}

/** A photo that does not fit into memory as it is. Made smaller, it may. */
private class TooLarge(val file: File, cause: Throwable) : IOException(cause)

/** @return [files] with the photos replaced by their new copies, where anything is to be done to them */
private suspend fun ArchiverModel.prepare(files: List<File>, photos: Set<File>, parcel: Parcel, rung: Pair<Int, Int>, part: File, progress: (Int) -> Unit): List<File> = coroutineScope {
    val size = PhotoSize(rung.first, rung.second, parcel.clean, parcel.mark)
    if (!parcel.clean && parcel.mark.isEmpty() && rung.first == 0) return@coroutineScope files
    val ready = part.resolve("ready")
    ready.sweep()
    Files.createDirectory(ready.toPath())
    val next = part.resolve("photo")
    files.mapIndexed { i, file ->
        ensureActive()
        progress(i * 100 / files.size)
        if (file !in photos) return@mapIndexed file
        val name = try { size.produce(file, next) { this@coroutineScope.ensureActive() } }
        catch (e: CancellationException) { throw e }
        catch (e: LargePhoto) { throw TooLarge(file, e) }
        catch (_: Exception) { throw ArchiveError(words(R.string.lighter_failed, file.name)) }
        Storage.free(ready, name).also { Files.move(next.toPath(), it.toPath()) }
    }
}

/** Makes the photos smaller step by step until what [make] gives is no more than the limit. */
private suspend fun ArchiverModel.fit(files: List<File>, photos: Set<File>, parcel: Parcel, part: File, make: suspend (List<File>, Int) -> List<File>): List<File> {
    val rungs = Parcel.ladder(parcel.side).let { if (parcel.limit == 0L) it.take(1) else it }
    val fixed = files.filter { it !in photos }.sumOf { it.length() }
    if (parcel.limit in 1..<fixed) throw ArchiveError(words(R.string.parcel_big, Storage.size(getApplication(), fixed)))
    // Three photos tell about where to begin: making all of them over and over takes long.
    var first = 0
    val some = photos.toList().let { all -> if (all.size <= 3) all else listOf(all.first(), all[all.size / 2], all.last()) }
    if (parcel.limit > 0 && photos.size > 3) {
        val share = (parcel.limit - fixed).toDouble() / photos.sumOf { it.length() }.coerceAtLeast(1)
        val old = some.sumOf { it.length() }
        while (first < rungs.lastIndex) {
            val made = try { prepare(some, photos, parcel, rungs[first], part) {}.sumOf { it.length() } } catch (_: TooLarge) { Long.MAX_VALUE }
            if (made <= old * share * 1.1) break
            first++
        }
    }
    var least = 0L
    for (i in first..rungs.lastIndex) {
        val ready = try { prepare(files, photos, parcel, rungs[i], part) { advance(Step(it)) } } catch (e: TooLarge) {
            if (parcel.limit > 0 && i < rungs.lastIndex) continue
            throw ArchiveError(words(R.string.lighter_too_large, e.file.name))
        }
        val made = make(ready, rungs[i].second)
        least = made.sumOf { it.length() }
        if (parcel.limit == 0L || least <= parcel.limit) return made
        if (photos.isEmpty()) break
    }
    throw ArchiveError(words(R.string.parcel_big, Storage.size(getApplication(), least)))
}
