package icu.samoilov.archiver

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File

/**
 * Folders added up already. The numbers are shown at once, and added up again when they may have changed.
 * A change deep below does not show on the folder itself, so nothing is believed for long, and longer what took long.
 */
internal class Weights(private val now: () -> Long = { System.nanoTime() / 1_000_000 }, private val count: suspend (File) -> FileActions.Facts) {
    private class Known(val facts: FileActions.Facts, val modified: Long, val until: Long)

    private val known = object : LinkedHashMap<File, Known>(64, .75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<File, Known>) = size > 5000
    }
    private val turn = Semaphore(2)
    private var doubts = 0

    fun last(folder: File) = synchronized(known) { known[folder]?.facts }
    private fun fresh(folder: File, modified: Long) = synchronized(known) { known[folder]?.takeIf { it.modified == modified && now() < it.until }?.facts }

    suspend fun of(folder: File, modified: Long): FileActions.Facts = fresh(folder, modified) ?: turn.withPermit {
        fresh(folder, modified)?.let { return@withPermit it }
        val doubted = synchronized(known) { doubts }
        val start = now()
        val facts = count(folder)
        val end = now()
        // Files may have been changed while they were counted.
        synchronized(known) { known[folder] = Known(facts, modified, if (doubts == doubted) end + maxOf(60_000, (end - start) * 20) else end) }
        facts
    }

    /** Files were changed: the numbers stay until there are better ones. */
    fun doubt() = synchronized(known) { doubts++; known.entries.forEach { it.setValue(Known(it.value.facts, it.value.modified, now())) } }
}
