package icu.samoilov.archiver

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import icu.samoilov.archiver.engine.ArchiveError
import icu.samoilov.archiver.engine.Mending
import icu.samoilov.archiver.engine.Step
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files

/** Files protected by a PAR2 beside them: what has happened to them, and what can be done. */
internal class MendView(val file: File) : Tools.Tool() {
    override val under get() = true
    var state by mutableStateOf<Mending.State?>(null)
    /** Where the mended files are. */
    var saved by mutableStateOf<File?>(null)
}

/** What was pulled out of a broken file. */
internal class CarveView(val file: File, val folder: File, val found: List<Mending.Piece>, val problems: List<String>) : Tools.Tool() {
    override val under get() = true
}

internal class Rescue(private val app: android.app.Application, private val model: ArchiverModel) {
    var protecting by mutableStateOf<List<File>?>(null)

    /** All the parts of an archive are protected together: any of them may be the one that suffers. */
    fun askProtect(files: List<File>) {
        val all = files.flatMap { if (Storage.isSplit(it)) Storage.pieces(it) else listOf(it) }.distinct()
        if (all.map { it.parentFile }.distinct().size > 1) { model.error = app.getString(R.string.mend_one_folder); return }
        protecting = all.sortedWith(compareBy(Storage.natural) { it.name })
    }

    fun protect(files: List<File>, percent: Int) {
        protecting = null
        val home = files.firstOrNull()?.parentFile ?: return
        model.work(R.string.mend_protecting, into = home) {
            model.scratch.checkPlace(home)
            val part = model.scratch.temporary(home)
            var done = false
            try {
                withContext(Dispatchers.IO) {
                    Files.createDirectory(part.toPath())
                    val stamps = files.associateWith { it.stamp() }
                    val name = (if (files.size == 1) files[0].name else Tidy.bare(files[0].name)) + ".par2"
                    val made = part.resolve(name)
                    model.archiver.protect(made, files, percent) { model.advance(Step(it)) }
                    // Data made of a file that was being written would tell lies about it later.
                    files.firstOrNull { it.stamp() != stamps[it] }?.let { throw ArchiveError(app.getString(R.string.mend_changed, it.name)) }
                    val target = Storage.free(home, name)
                    Files.move(made.toPath(), target.toPath())
                    model.media.added(target)
                    done = true
                    target
                }.let { dropSelection(); model.message = app.getString(R.string.mend_protected, it.name, Storage.size(app, it.length())) }
            } finally { model.scratch.discard(part, done) }
        }
    }

    fun check(file: File) {
        val tool = MendView(file)
        model.work(R.string.mend_checking) {
            tool.state = model.archiver.mending(file, null) { model.advance(Step(it)) }
            model.tools.show(tool)
        }
    }

    fun mend(tool: MendView) {
        val home = tool.file.parentFile ?: return
        model.work(R.string.mend_mending, into = home) {
            val dir = withContext(Dispatchers.IO) { Storage.free(home, app.getString(R.string.mend_folder), folder = true) }
            val state = filled(dir) { part -> model.archiver.mending(tool.file, part) { model.advance(Step(it)) } }
            tool.state = state
            if (state.written.isNotEmpty()) tool.saved = dir
            if (state.problems.isNotEmpty()) model.error = app.getString(R.string.mend_not_all)
        }
    }

    fun carve(file: File) {
        val home = file.parentFile ?: return
        model.work(R.string.carving, into = home) {
            val dir = withContext(Dispatchers.IO) { Storage.free(home, app.getString(R.string.carve_folder, Tidy.bare(file.name)), folder = true) }
            val (found, problems) = filled(dir) { part ->
                val (pieces, problems) = model.archiver.carve(file, part) { model.advance(Step(it)) }
                // A cut picture in a broken ZIP is found twice: as an entry and by itself.
                val sums = HashSet<Triple<String, Long, Long>>()
                val unique = pieces.sortedBy { it.name.isEmpty() }.filter { piece ->
                    val copy = part.resolve(piece.file)
                    (piece.whole || sums.add(Triple(piece.type, piece.size, Tidy.crc(copy)))).also { if (!it) copy.delete() }
                }.toSet()
                pieces.filter { it in unique } to problems
            }
            if (found.isEmpty()) model.message = app.getString(R.string.carve_none)
            else { dropSelection(); model.tools.show(CarveView(file, dir, found, problems)) }
        }
    }

    /** The folder appears under its name only when the work is over, and not at all when nothing came out. */
    private suspend fun <T> filled(target: File, fill: suspend (File) -> T): T {
        val home = target.parentFile!!
        model.scratch.checkPlace(home)
        val part = model.scratch.temporary(home)
        try {
            return withContext(Dispatchers.IO) {
                val result = fill(part)
                // Names from a damaged file are not to be trusted to be harmless, and a hidden leftover is of no use.
                part.listFiles().orEmpty().filter { it.name.startsWith(".larchik-") }.forEach { it.delete() }
                if (!part.list().isNullOrEmpty()) { Files.move(part.toPath(), target.toPath()); model.media.added(target) }
                result
            }
        } finally { withContext(NonCancellable) { model.scratch.discard(part, false) } }
    }
}
