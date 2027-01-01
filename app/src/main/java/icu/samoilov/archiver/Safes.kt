package icu.samoilov.archiver

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import icu.samoilov.archiver.engine.Archive
import icu.samoilov.archiver.engine.ArchiveError
import icu.samoilov.archiver.engine.PasswordNeeded
import icu.samoilov.archiver.engine.SafeCore
import icu.samoilov.archiver.engine.SafeError
import icu.samoilov.archiver.engine.SafeState
import icu.samoilov.archiver.engine.within
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import java.io.File

/** What is asked before something goes into a safe. @property snapshot of one folder, files go in as they are */
internal class SafeAsk(val files: List<File>, val snapshot: Boolean, val home: File)

/** An open safe from the inside: its snapshots, its password, the room it takes. */
internal class SafeView(val file: File, state: SafeState) : Tools.Tool() {
    var state by mutableStateOf(state)
    var info by mutableStateOf<SafeState.Info?>(null)
    var snapshots by mutableStateOf<List<SafeState.Snapshot>?>(null)
    /** What is different now from the snapshot of this name and date. */
    var changes by mutableStateOf<Pair<SafeState.Snapshot, List<SafeState.Change>>?>(null)
}

/** Work with safes. The program for it is the addon "Safe": without it a safe cannot be opened, and nothing here is offered. */
internal class Safes(private val app: Application, private val model: ArchiverModel) {
    val ready get() = Addons.engine(app) != null
    var asking by mutableStateOf<SafeAsk?>(null)
    /** The path of what gets a new name, empty for a new folder. */
    var naming by mutableStateOf<String?>(null)
    var removing by mutableStateOf<Set<String>?>(null)
    private val core get() = model.archiver.safe

    /** Safes seen before, in the order they were last used. */
    private class Seen(val file: File, val id: String, val number: Long, val mark: String)
    private var seen = parse(model.settings.getString("safes", null))
    private fun parse(text: String?): List<Seen> = try {
        val all = JSONArray(text ?: "[]")
        List(all.length()) { i -> all.getJSONArray(i).let { Seen(File(it.getString(0)), it.getString(1), it.getLong(2), it.getString(3)) } }
    } catch (_: JSONException) { emptyList() }

    fun known() = seen.map { it.file }.filter { it.isFile }

    private fun remember(file: File, state: SafeState) {
        val kept = if (file.inPrivateFolder() || file.startsWith(app.cacheDir)) return else Seen(file, state.id, state.number, state.mark)
        seen = (listOf(kept) + seen.filter { it.file != file }).take(20)
        model.settings.edit().putString("safes", JSONArray(seen.map { JSONArray(listOf(it.file.path, it.id, it.number, it.mark)) }).toString()).apply()
    }

    /** An old copy of a safe opens like any other. The file cannot tell, but the phone remembers how far it had come. */
    private fun older(file: File, state: SafeState) = seen.any { it.file == file && it.id == state.id && state.number < it.number }
    fun met(file: File, state: SafeState) {
        val before = seen.find { it.file == file && it.id == state.id }
        if (older(file, state)) model.message = app.getString(R.string.safe_older)
        else if (before != null && state.number == before.number && state.mark != before.mark) model.message = app.getString(R.string.safe_parted)
        remember(file, state)
    }

    fun describe(e: SafeError): String = when (e.code) {
        0 -> app.getString(R.string.safe_addon)
        20 -> app.getString(R.string.safe_damaged)
        21 -> app.getString(R.string.safe_busy)
        22 -> app.getString(R.string.safe_replaced)
        23 -> app.getString(R.string.safe_room)
        25 -> app.getString(R.string.safe_memory)
        26 -> app.getString(R.string.safe_back)
        else -> e.message.orEmpty()
    }

    fun ask(files: List<File>, snapshot: Boolean) {
        val home = (if (snapshot) files.single().parentFile else model.folder ?: files.first().parentFile) ?: return
        asking = SafeAsk(files, snapshot, home)
    }

    /** @param safe null for a new one */
    fun put(ask: SafeAsk, safe: File?, name: String, password: String) {
        asking = null
        val place = safe?.parentFile ?: ask.home
        model.work(R.string.safe_putting, into = place) {
            model.scratch.checkPlace(place)
            val file = safe ?: withContext(Dispatchers.IO) { model.scratch.checkDestination(place); Storage.free(place, "$name.${SafeCore.EXTENSION}") }
            val state = try { if (safe == null) core.create(file, password).also { model.media.added(file) } else core.unlock(file, password) }
            catch (e: PasswordNeeded) {
                model.askPassword = question(e.wrong, file.name) { put(ask, safe, name, it) }
                return@work
            }
            // Into an old copy nothing goes before the person has seen that it is old.
            if (safe != null && older(file, state)) { remember(file, state); throw ArchiveError(app.getString(R.string.safe_older)) }
            remember(file, state)
            val done = if (ask.snapshot) core.snapshot(file, state, Storage.safe(ask.files.single().name.ifEmpty { "phone" }), ask.files.single(), model::advance)
            else core.add(file, state, "", ask.files, model::advance)
            after(file, done)
            dropSelection()
            val missed = done.problems.size
            if (missed > 0) throw ArchiveError(app.getString(R.string.safe_missed, done.problems.take(5).joinToString("\n")))
            model.message = app.getString(if (ask.snapshot) R.string.safe_shot else R.string.safe_put, file.name)
        }
    }

    /** The open lists of this safe show what is in it now. */
    private suspend fun after(file: File, done: SafeState.Outcome) {
        remember(file, done.state)
        (model.tools.open as? SafeView)?.takeIf { it.file == file }?.let { it.state = done.state; load(it) }
        for (panel in model.panels.both) {
            val open = panel.archive?.takeIf { it.source == file } ?: continue
            val content = core.list(file, done.state.copy(snapshot = open.content.safe?.snapshot))
            if (panel.archive !== open) continue
            val there = open.path.isEmpty() || content.entries.any { it.isFolder && it.path == open.path }
            panel.archive = open.copy(content = content, path = if (there) open.path else "")
            panel.dropSelection()
        }
    }

    /** The newest state cannot be read, the one before can. @property password it was opened with */
    class Broken(val file: File, val password: String)
    var broken by mutableStateOf<Broken?>(null)
    fun goBack(ask: Broken) {
        broken = null
        model.work(R.string.safe_writing, into = ask.file.parentFile) {
            val place = checkNotNull(ask.file.parentFile)
            // What is damaged now may still be of use to somebody who knows more.
            withContext(Dispatchers.IO) {
                if (ask.file.length() > place.usableSpace) throw ArchiveError(app.getString(R.string.safe_room))
                val copy = Storage.free(place, ask.file.nameWithoutExtension + " " + app.getString(R.string.safe_copy) + "." + SafeCore.EXTENSION)
                try { ask.file.copyTo(copy) } catch (e: java.io.IOException) { copy.delete(); throw e }
                model.media.added(copy)
            }
            remember(ask.file, core.back(ask.file, ask.password).state)
            model.message = app.getString(R.string.safe_back_done)
        }
    }

    /** Safes do not stay open for whoever picks up the phone later. */
    fun lock() {
        if (model.tools.open is SafeView) model.tools.close()
        for (panel in model.panels.both) if (generateSequence(panel.archive) { it.outer }.any { it.content.safe != null }) { panel.archive = null; panel.dropSelection() }
        naming = null; removing = null
    }

    // --- in an open safe. What is in a snapshot is never changed.

    fun changeable(open: ArchiverModel.OpenArchive) = open.content.safe?.let { it.snapshot == null } == true && open.outer == null && !open.source.startsWith(app.cacheDir)

    private fun change(title: Int, what: suspend (File, SafeState) -> SafeState.Outcome) {
        val open = model.archive ?: return
        val state = open.content.safe ?: return
        if (!changeable(open)) return
        model.work(title) { after(open.source, what(open.source, state)) }
    }

    fun makeFolder(name: String): String? {
        val open = model.archive ?: return null
        if (!Storage.goodName(name)) return app.getString(R.string.bad_name)
        change(R.string.saving) { file, state -> core.makeFolder(file, state, join(open.path, name)) }
        return null
    }

    fun rename(path: String, name: String): String? {
        if (!Storage.goodName(name)) return app.getString(R.string.bad_name)
        if (name != path.substringAfterLast('/')) change(R.string.saving) { file, state -> core.move(file, state, path, join(path.substringBeforeLast('/', ""), name)) }
        return null
    }

    fun remove(paths: Set<String>) = change(R.string.deleting) { file, state -> core.remove(file, state, paths.filter { '/' !in it || !it.substringBeforeLast('/').within(paths) }) }

    private fun join(folder: String, name: String) = if (folder.isEmpty()) name else "$folder/$name"

    // --- the safe as a whole

    fun show() {
        val open = model.archive ?: return
        val state = open.content.safe ?: return
        model.work(R.string.opening) { SafeView(open.source, state.copy(snapshot = null)).let { load(it); model.tools.show(it) } }
    }

    private suspend fun load(tool: SafeView) {
        // Without the numbers the screen still has all that helps a damaged safe.
        tool.info = try { core.info(tool.file, tool.state) } catch (_: SafeError) { null }
        tool.snapshots = core.snapshots(tool.file, tool.state)
    }

    /** @param snapshot null for what is in it now */
    fun visit(tool: SafeView, snapshot: SafeState.Snapshot?) = model.work(R.string.opening) {
        val open = archive?.takeIf { it.source == tool.file } ?: return@work
        val content: Archive = core.list(tool.file, tool.state.copy(snapshot = snapshot))
        archive = open.copy(content = content, path = "", finding = null)
        dropSelection()
        if (model.tools.open === tool) model.tools.close()
    }

    fun compare(tool: SafeView, old: SafeState.Snapshot, new: SafeState.Snapshot) = model.work(R.string.opening) { tool.changes = new to core.changes(tool.file, tool.state, old.number, new.number) }
    fun forget(tool: SafeView, snapshot: SafeState.Snapshot) = model.work(R.string.deleting) { after(tool.file, core.forget(tool.file, tool.state, snapshot.number)) }

    fun verify(tool: SafeView) = model.work(R.string.testing) {
        val done = core.verify(tool.file, tool.state, model::advance)
        model.tested = ArchiverModel.Tested(tool.file.name, done.problems + done.warnings.map { app.getString(R.string.safe_worn, it) }, false)
    }

    fun compact(tool: SafeView) = whole(tool) { core.compact(tool.file, tool.state, model::advance) }
    fun password(tool: SafeView, old: String, new: String, all: Boolean) = whole(tool) {
        try { core.password(tool.file, old, new, all, model::advance) } catch (_: PasswordNeeded) { throw ArchiveError(app.getString(R.string.password_wrong)) }.also { model.message = app.getString(R.string.safe_password_done) }
    }

    /** Both may write a second file beside, and a program that was stopped cannot take it away. */
    private fun whole(tool: SafeView, act: suspend () -> SafeState.Outcome) = model.work(R.string.safe_writing, into = tool.file.parentFile) {
        var done = false
        try { after(tool.file, act()); done = true }
        finally { if (!done) withContext(NonCancellable) { runCatching { core.trim(tool.file, tool.state) } } }
    }
}
