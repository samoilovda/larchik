package icu.samoilov.archiver

import android.content.Context
import android.media.MediaScannerConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/** One scanner at a time. The next batch waits for Android, the screen does not. */
internal class Media(private val context: Context) {
    private val queue = Channel<Sequence<File>>(Channel.UNLIMITED)

    init {
        CoroutineScope(Dispatchers.IO).launch {
            for (first in queue) {
                val files = generateSequence(first) { queue.tryReceive().getOrNull() }.flatten()
                try {
                    for (batch in batches(files)) {
                        val left = AtomicInteger(batch.size)
                        val done = CompletableDeferred<Unit>()
                        try {
                            MediaScannerConnection.scanFile(context, batch.map { it.path }.toTypedArray(), null) { _, _ ->
                                if (left.decrementAndGet() == 0) done.complete(Unit)
                            }
                            withTimeoutOrNull(30000) { done.await() }
                        } catch (_: RuntimeException) { /* The provider may refuse a volume. */ }
                    }
                } catch (_: SecurityException) { /* Access may be gone by now. */ }
            }
        }
    }

    fun close() { queue.close() }
    fun changed(old: File?, file: File) { queue.trySend(paths(old, file)) }
    fun added(file: File) = changed(null, file)
    fun removed(files: List<File>) { queue.trySend(files.asSequence()) }

    companion object {
        fun batches(files: Sequence<File>) = files.chunked(128)

        /** After a rename only the new tree can be walked. Reconstruct the old paths from it. */
        fun paths(old: File?, file: File): Sequence<File> = sequence {
            fun visible(path: File) = generateSequence(path) { it.parentFile }.none { it.name.startsWith('.') }
            val before = old?.takeIf(::visible)
            val after = visible(file) && generateSequence(file.parentFile) { it.parentFile }.none { it.resolve(".nomedia").exists() }
            if (before == null && !after) return@sequence
            if (!file.isDirectory) {
                if (before != null) yield(before)
                if (after) yield(file)
                return@sequence
            }
            val tree = file.walk().onEnter { (it == file || !it.name.startsWith('.')) && !Files.isSymbolicLink(it.toPath()) && !it.resolve(".nomedia").exists() }
            for (child in tree) if (!child.name.startsWith('.') && child.isFile && !Files.isSymbolicLink(child.toPath())) {
                if (before != null) yield(before.resolve(child.toRelativeString(file)))
                if (after) yield(child)
            }
        }
    }
}
