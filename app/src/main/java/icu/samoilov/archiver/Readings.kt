package icu.samoilov.archiver

import icu.samoilov.archiver.engine.Entry
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal suspend fun Table.cells(): Pair<List<List<String>>, IntArray> {
    val context = currentCoroutineContext()
    val rows = rows { context.ensureActive() }.toList()
    val columns = rows.maxOfOrNull { context.ensureActive(); it.size } ?: 0
    val widths = IntArray(columns) { 5 }
    for (row in rows.take(80)) row.forEachIndexed { i, cell ->
        context.ensureActive()
        widths[i] = maxOf(widths[i], cell.length.coerceAtMost(24))
    }
    return rows to widths
}

internal fun String.numeric() = length <= 128 && trim().replace(',', '.').toDoubleOrNull() != null

internal suspend fun columnEdges(sample: IntArray, pixels: (Int) -> Int): IntArray {
    val context = currentCoroutineContext()
    val edges = IntArray(sample.size + 1)
    for (i in sample.indices) {
        context.ensureActive()
        edges[i + 1] = edges[i] + pixels(sample[i])
    }
    return edges
}

internal fun visibleColumns(edges: IntArray, left: Int, room: Int): IntRange {
    if (room == 0) return 0 until 0
    fun at(x: Int) = edges.binarySearch(x).let { if (it >= 0) it else -it - 2 }
    return at(left)..minOf(edges.size - 2, at(left + room - 1))
}

internal suspend fun List<Sums.Line>.problemsFirst(): List<Sums.Line> {
    val context = currentCoroutineContext()
    val (good, bad) = partition { context.ensureActive(); it.state == Sums.State.Ok }
    return bad + good
}

internal suspend fun checksumEntries(entries: List<Entry>, path: String, lines: List<Sums.Line>): List<Entry> {
    val context = currentCoroutineContext()
    val prefix = path.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
    val names = lines.mapNotNullTo(hashSetOf()) {
        context.ensureActive()
        if (it.state != Sums.State.Missing) return@mapNotNullTo null
        val parts = it.name.split('/').filter { part -> part.isNotEmpty() && part != "." }
        if (parts.any { part -> !Disk.allowed(part) }) null else prefix + parts.joinToString("/")
    }
    return entries.filter { context.ensureActive(); !it.isFolder && it.path != path && it.path in names }
}
