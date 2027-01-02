package icu.samoilov.archiver

import icu.samoilov.archiver.engine.sweep
import android.app.Application
import android.os.Environment
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import icu.samoilov.archiver.engine.ArchiveError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File

/** Hidden, and known by its beginning to everything that lists or cleans folders. */
internal fun temporaryName() = "${ArchiverModel.TEMPORARY}${java.util.UUID.randomUUID()}.part"

/** Unfinished work on the disk. It is remembered, so that a restart can clean it up. */
internal class Scratch(private val app: Application, private val model: ArchiverModel) {
    /** A card can be pulled out at any moment, and everything after that fails with words of no help. */
    internal suspend fun checkPlace(home: File) {
        if (!withContext(NonCancellable + Dispatchers.IO) { home.isDirectory && Environment.getExternalStorageState(home) !in ArchiverModel.GONE }) throw ArchiveError(app.getString(R.string.no_place))
    }

    internal val privateFolders by lazy { listOf(app.cacheDir, app.filesDir) }
    internal fun checkDestination(file: File) = Disk.checkDestination(file, privateFolders)

    /** Remembers unfinished work across restarts. Only what the app keeps for itself ([own]) can go into its private folders. */
    internal suspend fun temporary(home: File? = null, own: Boolean = false): File = withContext(Dispatchers.IO) {
        if (home != null && !own) checkDestination(home)
        (home ?: app.cacheDir).resolve(temporaryName()).also { remember(unfinished + it.path) }
    }

    internal val unfinished: Set<String> get() = model.settings.getStringSet(ArchiverModel.UNFINISHED, null).orEmpty().toSet()
    private fun remember(paths: Set<String>) { model.settings.edit().putStringSet(ArchiverModel.UNFINISHED, paths).commit() }

    /** Not in the thread of the screen, and to the end even after a cancel. */
    internal suspend fun discard(temporary: File, done: Boolean) {
        val gone = withContext(NonCancellable + Dispatchers.IO) { val there = temporary.exists(); temporary.sweep() && there && !temporary.exists() }
        // After a failure, what cannot be seen is on a card that was pulled out, and comes back with it.
        if (done || gone) remember(unfinished - temporary.path)
    }

    /** Removes what broken work has left, also on a card that is back. @param paths as they were before any new work, which is not to be touched */
    internal suspend fun sweep(paths: Set<String>) {
        val left = paths.map(::File)
        val swept = withContext(Dispatchers.IO) { left.filter { it.name.startsWith(ArchiverModel.TEMPORARY) && it.exists() && it.sweep() } }
        val lost = withContext(Dispatchers.IO) { left.filter { !it.exists() && it.startsWith(model.root) } }
        if (swept.isNotEmpty() || lost.isNotEmpty()) remember(unfinished - (swept + lost).map { it.path }.toSet())
        if (swept.isNotEmpty()) model.error = app.getString(R.string.interrupted)
    }
}
