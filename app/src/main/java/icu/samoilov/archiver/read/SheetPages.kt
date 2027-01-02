package icu.samoilov.archiver.read

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal const val pageRows = 128
private typealias Rows = List<List<String>>

internal class SheetPage(val count: Int, val widths: IntArray, private val head: List<String>?,
    private val pages: Map<Int, Rows>) {
    operator fun get(row: Int) = if (row == 0) head else pages[row / pageRows]?.getOrNull(row % pageRows)
}

// Keep the stream open going forward. Only a jump behind the cache needs another pass.
@OptIn(ExperimentalCoroutinesApi::class)
internal fun sheetPages(rows: Flow<List<String>>, first: Flow<Int>): Flow<SheetPage> = flow {
    coroutineScope {
        val pages = mutableMapOf<Int, Rows>()
        val chunks = rows.chunked(pageRows).buffer(1)
        var stream = chunks.produceIn(this)
        var next = 0
        var count = 0
        var end = Int.MAX_VALUE
        var head: List<String>? = null
        var widths = IntArray(0)
        try {
            first.map { it / pageRows }.distinctUntilChanged().collect { at ->
                for (page in maxOf(0, at - 1)..at + 1) {
                    ensureActive()
                    if (page in pages || page >= end) continue
                    if (page < next) {
                        stream.cancel()
                        stream = chunks.produceIn(this)
                        next = 0
                    }
                    var batch: Rows? = null
                    while (next <= page) {
                        ensureActive()
                        val result = stream.receiveCatching()
                        result.exceptionOrNull()?.let { throw it }
                        batch = result.getOrNull()
                        if (batch == null) { end = next; break }
                        if (next == 0) head = batch.first()
                        next++
                    }
                    if (batch == null) {
                        if (count == 0) emit(SheetPage(0, widths, null, emptyMap()))
                        break
                    }
                    val columns = batch.maxOf { it.size }
                    if (columns > widths.size || page == 0) {
                        val old = widths
                        widths = IntArray(maxOf(columns, old.size)) { old.getOrNull(it) ?: 5 }
                        if (page == 0) for (row in batch.take(80)) row.forEachIndexed { i, text ->
                            ensureActive()
                            widths[i] = maxOf(widths[i], text.length.coerceAtMost(24))
                        }
                    }
                    pages[page] = batch
                    pages.keys.removeAll { it !in at - 2..at + 2 }
                    count = maxOf(count, page * pageRows + batch.size)
                    if (batch.size < pageRows) end = page + 1
                    emit(SheetPage(count, widths, head, pages.toMap()))
                }
            }
        } finally { stream.cancel() }
    }
}.flowOn(Dispatchers.IO)
