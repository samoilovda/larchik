package icu.samoilov.archiver.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlin.math.roundToInt

/** Where a long list stands. @property first counted in items, with the part that has gone over the edge */
internal class Stand(val first: Float, val seen: Int, val total: Int) {
    val long get() = seen > 0 && total > seen * LONG
    val share get() = if (total <= seen) 0f else (first / (total - seen)).coerceIn(0f, 1f)
    fun item(share: Float) = (share.coerceIn(0f, 1f) * (total - seen)).roundToInt().coerceIn(0, maxOf(0, total - 1))
    companion object { const val LONG = 3 }
}

private fun place(state: ScrollableState): Stand = when (state) {
    is LazyListState -> state.layoutInfo.let { info ->
        val size = info.visibleItemsInfo.firstOrNull()?.size ?: 0
        Stand(state.firstVisibleItemIndex + if (size > 0) state.firstVisibleItemScrollOffset / size.toFloat() else 0f, info.visibleItemsInfo.size, info.totalItemsCount)
    }
    is LazyGridState -> state.layoutInfo.let { info -> Stand(state.firstVisibleItemIndex.toFloat(), info.visibleItemsInfo.size, info.totalItemsCount) }
    else -> Stand(0f, 0, 0)
}

/**
 * A long list with a handle at its edge: pulled, it goes through thousands of rows at once. Short lists have none.
 * Whoever does not see it loses nothing: for a screen reader the list itself scrolls.
 * @param name what to show beside the finger for the item that comes up first
 */
@Composable
internal fun Runner(state: ScrollableState, modifier: Modifier = Modifier, name: (Int) -> String? = { null }, list: @Composable () -> Unit) = Box(modifier) {
    list()
    val long by remember(state) { derivedStateOf { place(state).long } }
    var held by remember(state) { mutableStateOf<Float?>(null) }
    if (!long && held == null) return@Box
    var height by remember { mutableIntStateOf(0) }
    val handle = with(LocalDensity.current) { HANDLE.toPx() }
    LaunchedEffect(state) {
        // The last place wanted counts, and not each one on the way.
        snapshotFlow { held?.let { place(state).item(it) } }.filterNotNull().collectLatest {
            if (state is LazyListState) state.scrollToItem(it) else if (state is LazyGridState) state.scrollToItem(it)
        }
    }
    Box(Modifier.matchParentSize().onSizeChanged { height = it.height }.clearAndSetSemantics {}) {
        fun top() = ((held ?: place(state).share) * (height - handle)).roundToInt()
        val colors = MaterialTheme.colorScheme
        Box(Modifier.align(Alignment.TopEnd).offset { IntOffset(0, top()) }.size(24.dp, HANDLE).systemGestureExclusion().pointerInput(state) {
            detectVerticalDragGestures({ held = place(state).share }, { held = null }, { held = null }) { change, by ->
                change.consume()
                val room = height - handle
                if (room > 0) held = ((held ?: 0f) + by / room).coerceIn(0f, 1f)
            }
        }, Alignment.CenterEnd) {
            Box(Modifier.padding(end = 2.dp).size(if (held == null) 6.dp else 10.dp, HANDLE).background(if (held == null) colors.outline else colors.primary, CircleShape))
        }
        if (held != null) name(place(state).first.toInt())?.let {
            Surface(Modifier.align(Alignment.TopEnd).offset { IntOffset(-32.dp.roundToPx(), top()) }.widthIn(max = 280.dp), MaterialTheme.shapes.medium, colors.primary, shadowElevation = 4.dp) {
                Text(it, Modifier.padding(16.dp, 12.dp), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

private val HANDLE = 56.dp
