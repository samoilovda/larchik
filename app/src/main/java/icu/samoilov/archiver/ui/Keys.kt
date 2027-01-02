package icu.samoilov.archiver.ui

import android.view.KeyEvent
import android.view.KeyEvent.*
import android.view.Window
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.ui.focus.focusTarget
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.compose.material3.MaterialTheme
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.Panel
import icu.samoilov.archiver.Transfer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal enum class Screen { Files, Recent, Archive, Hits, Pictures, Pdf, Text, Reading, Player, Editor, Blocked }
internal enum class Command {
    Left, Right, Up, Down, Home, End, PageUp, PageDown, Open, Toggle, All, Switch, Parent, CopyAcross, MoveAcross,
    Copy, Cut, Paste, Undo, Rename, Delete, Find, ComparePanels, NextMatch, PreviousMatch, NewFolder, BorderLeft, BorderRight, Escape, List, Ignore;
    val movement get() = this <= PageDown
}

/** Some layouts put a letter on the Esc key (the Russian "yo" stands there), which means nothing outside a text field. */
internal fun meant(code: Int, scan: Int, field: Boolean) = if (code == KEYCODE_GRAVE && scan == 1 && !field) KEYCODE_ESCAPE else code

internal fun command(
    code: Int, screen: Screen, ctrl: Boolean = false, shift: Boolean = false, alt: Boolean = false,
    both: Boolean = false, field: Boolean = false, button: Boolean = false, busy: Boolean = false, repeat: Boolean = false, grid: Boolean = false, revising: Boolean = false,
): Command? {
    if (screen == Screen.Blocked || code == KEYCODE_BACK) return null
    val enter = code == KEYCODE_ENTER || code == KEYCODE_NUMPAD_ENTER || code == KEYCODE_DPAD_CENTER
    val plain = !ctrl && !alt && !shift
    val text = screen == Screen.Text || screen == Screen.Reading
    val files = screen == Screen.Files
    val archive = screen == Screen.Archive
    val action = when {
        plain && code == KEYCODE_ESCAPE -> Command.Escape
        screen == Screen.Editor -> null
        screen == Screen.Player -> if (alt || shift) null else when (code) {
            KEYCODE_SPACE -> Command.Toggle.takeUnless { ctrl }
            KEYCODE_DPAD_LEFT -> if (ctrl) Command.Up else Command.Left
            KEYCODE_DPAD_RIGHT -> if (ctrl) Command.Down else Command.Right
            else -> null
        }
        text && ctrl && !shift && !alt && code == KEYCODE_F -> Command.Find
        text && field && enter && !ctrl && !alt -> if (shift) Command.PreviousMatch else Command.NextMatch
        ctrl && !shift && !alt && both && !revising && (files || archive) && code == KEYCODE_D -> Command.ComparePanels
        screen == Screen.Reading && field -> null
        field -> if (plain && (enter || code == KEYCODE_DPAD_DOWN)) Command.List else null
        button && plain && (enter || code == KEYCODE_SPACE || code in KEYCODE_DPAD_UP..KEYCODE_DPAD_RIGHT) -> null
        screen == Screen.Pictures -> when {
            plain && code == KEYCODE_DPAD_LEFT -> Command.Up
            plain && code == KEYCODE_DPAD_RIGHT -> Command.Down
            else -> null
        }
        screen == Screen.Text -> null
        screen == Screen.Pdf || screen == Screen.Reading -> if (!plain) null else when (code) {
            KEYCODE_DPAD_LEFT -> Command.Left.takeIf { screen == Screen.Reading }
            KEYCODE_DPAD_RIGHT -> Command.Right.takeIf { screen == Screen.Reading }
            KEYCODE_DPAD_UP -> Command.Up.takeIf { screen == Screen.Reading }
            KEYCODE_DPAD_DOWN -> Command.Down.takeIf { screen == Screen.Reading }
            KEYCODE_PAGE_UP -> Command.PageUp
            KEYCODE_PAGE_DOWN, KEYCODE_SPACE -> Command.PageDown
            KEYCODE_MOVE_HOME -> Command.Home
            KEYCODE_MOVE_END -> Command.End
            else -> null
        }
        ctrl && shift && !alt -> when (code) {
            KEYCODE_C -> Command.CopyAcross.takeIf { both }
            KEYCODE_M -> Command.MoveAcross.takeIf { both && !archive }
            KEYCODE_N -> Command.NewFolder.takeIf { files }
            KEYCODE_DPAD_LEFT -> Command.BorderLeft.takeIf { both }
            KEYCODE_DPAD_RIGHT -> Command.BorderRight.takeIf { both }
            else -> null
        }
        ctrl && !alt && !shift -> when (code) {
            KEYCODE_F -> Command.Find
            KEYCODE_A -> Command.All
            KEYCODE_C -> Command.Copy.takeUnless { archive }
            KEYCODE_X -> Command.Cut.takeUnless { archive }
            KEYCODE_Z -> Command.Undo.takeIf { files }
            KEYCODE_V -> Command.Paste.takeIf { files || archive && revising }
            else -> null
        }
        alt && !ctrl && !shift && code == KEYCODE_DPAD_UP -> Command.Parent
        ctrl || alt -> null
        else -> when (code) {
            KEYCODE_DPAD_LEFT -> Command.Left.takeIf { grid }
            KEYCODE_DPAD_RIGHT -> Command.Right.takeIf { grid }
            KEYCODE_DPAD_UP -> Command.Up
            KEYCODE_DPAD_DOWN -> Command.Down
            KEYCODE_MOVE_HOME -> Command.Home
            KEYCODE_MOVE_END -> Command.End
            KEYCODE_PAGE_UP -> Command.PageUp
            KEYCODE_PAGE_DOWN -> Command.PageDown
            else -> when {
                shift -> null
                enter -> Command.Open
                code == KEYCODE_TAB && both -> Command.Switch
                code == KEYCODE_SPACE -> Command.Toggle
                code == KEYCODE_DEL -> Command.Parent
                code == KEYCODE_FORWARD_DEL && !archive -> Command.Delete
                code == KEYCODE_F2 && !archive -> Command.Rename
                code == KEYCODE_F5 && both -> Command.CopyAcross
                code == KEYCODE_F6 && both && !archive -> Command.MoveAcross
                else -> null
            }
        }
    } ?: return null
    if (screen == Screen.Hits && !action.movement && action !in listOf(Command.Open, Command.Find, Command.List, Command.Escape, Command.Parent)) return null
    return if ((busy || repeat) && !action.movement) Command.Ignore else action
}

internal data class Cursor(val path: String, val index: Int) {
    fun refresh(paths: List<String>, check: () -> Unit = {}): Cursor? {
        if (paths.getOrNull(index) == path) return this
        val found = paths.indexOfFirst { check(); it == path }
        return cursor(paths, if (found < 0) index else found)
    }
}

internal fun cursor(paths: List<String>, index: Int): Cursor? {
    if (paths.isEmpty()) return null
    val at = index.coerceIn(paths.indices)
    return Cursor(paths[at], at)
}

internal fun Command.move(at: Int, last: Int, page: Int, columns: Int = 1) = when (this) {
    Command.Left -> at - 1
    Command.Right -> at + 1
    Command.Up -> at - columns
    Command.Down -> at + columns
    Command.Home -> 0
    Command.End -> last
    Command.PageUp -> at - maxOf(1, page)
    Command.PageDown -> at + maxOf(1, page)
    else -> at
}.coerceIn(0, last)

internal fun range(paths: List<String>, anchor: Int, to: Int) = paths.subList(minOf(anchor, to), maxOf(anchor, to) + 1)

// One heading per group. Even a large search only needs one offset per archive.
internal class Groups(sizes: List<Int>) {
    private val starts = sizes.runningFold(0, Int::plus)
    val size get() = starts.last()
    fun group(index: Int) = starts.binarySearch(index).let { if (it < 0) -it - 2 else it }
    fun offset(index: Int) = index - starts[group(index)]
    fun position(index: Int) = index + group(index) + 1
}

internal fun paths(count: Int, path: (Int) -> String) = object : AbstractList<String>() {
    override val size = count
    override fun get(index: Int) = path(index)
}

internal val LocalKeys = staticCompositionLocalOf { Keys() }

internal class Keys {
    var visible by mutableStateOf(false)
    var menu by mutableStateOf<IntOffset?>(null)
    var naming by mutableStateOf<String?>(null)
    /** Tab went to the buttons. Without touch Android puts the focus on the first of them by itself, and that is not a wish to press it. */
    var tabbed = false
    var row: String? = null
    var field: FocusRequester? = null
    var search: FocusRequester? = null
    var list: KeyList? = null
    var pager: Turner? = null
    var text: ((Command) -> Unit)? = null
    var player: ((Command) -> Unit)? = null
    var findingText = false
    var mouse = false
}

internal class KeyList(val panel: Panel, val key: String, val state: ScrollableState, val paths: List<String>, val position: (Int) -> Int, val open: (Int) -> Unit) {
    var current by mutableStateOf<Cursor?>(null)
        private set
    private var anchor: Int? = null
    val matches get() = key == panel.listKey

    private val grid get() = state as? LazyGridState
    private val list get() = state as LazyListState
    val visible by derivedStateOf(structuralEqualityPolicy()) {
        grid?.layoutInfo?.visibleItemsInfo?.mapTo(HashSet()) { it.key } ?: list.layoutInfo.visibleItemsInfo.mapTo(HashSet()) { it.key }
    }
    val columns get() = grid?.layoutInfo?.maxSpan?.coerceAtLeast(1) ?: 1
    val height get() = grid?.layoutInfo?.viewportSize?.height ?: list.layoutInfo.viewportSize.height
    val page get() = grid?.layoutInfo?.visibleItemsInfo?.size ?: list.layoutInfo.visibleItemsInfo.count { it.key is String }

    private fun scroll(index: Int, offset: Int = 0) {
        grid?.requestScrollToItem(index, offset) ?: list.requestScrollToItem(index, offset)
    }

    suspend fun restore() {
        if (paths.isEmpty()) return
        val wanted = panel.revealed
        if (wanted != null) {
            val index = withContext(Dispatchers.Default) { paths.indexOfFirst { ensureActive(); it == wanted.path } }
            if (!matches || panel.revealed != wanted || current != null) return
            if (index < 0 && panel.archive == null && panel.refreshing?.isActive == true) return
            panel.revealed = null
            if (index >= 0) {
                point(index)
                scroll(if (grid == null) maxOf(0, position(index) - 2) else position(index))
                return
            }
            if (panel.cursors[key] == null) point(here())
        }
        val last = panel.cursors[key] ?: return
        val next = if (paths.getOrNull(last.index) == last.path) last else withContext(Dispatchers.Default) {
            last.refresh(paths) { ensureActive() }
        }
        if (matches && current == null && panel.cursors[key] == last && next != null) point(next.index)
    }

    fun point(at: Int, extend: ArchiverModel? = null) {
        val next = cursor(paths, at) ?: return
        if (extend != null) {
            val start = anchor ?: here()
            anchor = start
            extend.dropPicked()
            extend.pick(range(paths, start, next.index))
        } else anchor = null
        current = next
        panel.cursors[key] = next
    }

    fun scrolled() {
        current = null
        anchor = null
        panel.cursors.remove(key)
    }

    fun here() = current?.index ?: index(grid?.firstVisibleItemIndex ?: list.firstVisibleItemIndex)

    fun visibleIndex(path: String): Int? {
        val cells = grid
        val row = if (cells != null) cells.layoutInfo.visibleItemsInfo.firstOrNull { it.key == path }?.index
            else list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == path }?.index
        return index(row ?: return null).takeIf { paths.getOrNull(it) == path }
    }

    fun index(first: Int): Int {
        var low = 0
        var high = paths.lastIndex
        while (low < high) {
            val mid = (low + high) / 2
            if (position(mid) < first) low = mid + 1 else high = mid
        }
        return low
    }

    fun show(index: Int) {
        val row = position(index)
        val cells = grid
        val (top, size) = if (cells != null) {
            val item = cells.layoutInfo.visibleItemsInfo.firstOrNull { it.index == row } ?: return scroll(row)
            item.offset.y to item.size.height
        } else {
            val item = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == row } ?: return scroll(row)
            item.offset to item.size
        }
        if (top < 0) scroll(row)
        else if (top + size > height) scroll(row, minOf(0, size - height))
    }
}

@Composable
internal fun keyList(
    model: ArchiverModel, panel: Panel, key: String, state: ScrollableState, paths: List<String>,
    position: (Int) -> Int = { it }, open: (Int) -> Unit,
): KeyList {
    val keys = LocalKeys.current
    val onOpen by rememberUpdatedState(open)
    val item by rememberUpdatedState(position)
    val list = remember(panel, key, state, paths) { KeyList(panel, key, state, paths, { item(it) }) { onOpen(it) } }
    LaunchedEffect(list, list.matches) {
        if (!list.matches) return@LaunchedEffect
        list.restore()
        // After a swipe or a wheel turn, Delete must not act on an invisible row.
        snapshotFlow { state.isScrollInProgress }.collect { if (it && !keys.visible) list.scrolled() }
    }
    if (model.active === panel && list.matches) {
        DisposableEffect(list) {
            keys.list = list
            onDispose { if (keys.list === list) keys.list = null }
        }
        if (keys.visible && paths.isNotEmpty()) {
            val index = list.current?.index
            val height by remember(state) { derivedStateOf { list.height } }
            LaunchedEffect(list, index, height, position(index ?: 0)) {
                if (index == null && panel.cursors[key] == null && panel.revealed == null) list.point(list.here())
                else if (index != null) list.show(index)
            }
        }
    }
    return list
}

@Composable
internal fun Modifier.row(list: KeyList, model: ArchiverModel, path: String): Modifier = with(list) {
    val keys = LocalKeys.current
    val marked = keys.visible && model.active === panel && current?.path == path
    val outline = if (marked) Modifier.border(3.dp, MaterialTheme.colorScheme.tertiary) else Modifier
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    this@row.then(outline).onFocusChanged {
        if (it.isFocused && matches && !panel.choosing) {
            keys.row = path
            model.activate(panel)
            visibleIndex(path)?.let { at -> point(at) }
        } else if (keys.row == path) keys.row = null
    }.onGloballyPositioned { coordinates = it }.pointerInput(list, path) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type == PointerEventType.Scroll) scrolled()
                if (event.type != PointerEventType.Press || model.busy != null || panel.choosing) continue
                val down = event.changes.first()
                if (!matches) { down.consume(); continue }
                val index = visibleIndex(path) ?: continue
                val right = event.buttons.isSecondaryPressed
                val ctrl = event.keyboardModifiers.isCtrlPressed
                val shift = event.keyboardModifiers.isShiftPressed
                model.activate(panel)
                val select = down.type == PointerType.Mouse && model.actions.carried == null && (panel.inside == null || panel.archive != null)
                point(index, model.takeIf { select && shift && !right })
                if (!select || !right && !ctrl && !shift) continue
                down.consume()
                if (right) {
                    if (!panel.isPicked(path)) panel.selected = setOf(path)
                    keys.menu = coordinates?.localToRoot(down.position)?.round()
                } else if (ctrl && !shift) model.toggle(path)
            }
        }
    }
}

@Composable
internal fun Modifier.keyboard(model: ArchiverModel, keys: Keys, both: Boolean, screen: Screen): Modifier {
    val window = LocalActivity.current?.window ?: return this
    val still = remember { FocusRequester() }
    val handler by rememberUpdatedState<(KeyEvent) -> Boolean> { event ->
        val field = keys.field != null || keys.findingText
        val code = meant(event.keyCode, event.scanCode, field)
        val busy = model.busy != null
        val action = if (event.action != ACTION_DOWN || event.isMetaPressed || keys.menu != null) null else command(
            code, screen, event.isCtrlPressed, event.isShiftPressed, event.isAltPressed, both, field,
            keys.tabbed && keys.row == null, busy, event.repeatCount != 0, keys.list?.state is LazyGridState, model.active.revision != null,
        )
        if (action == null && event.action == ACTION_DOWN && code == KEYCODE_TAB) keys.tabbed = true
        if (action != null && action != Command.Ignore) {
            keys.mouse = false
            if (action.movement || action == Command.List || action == Command.Switch) keys.tabbed = false
            if (action == Command.List || action == Command.Switch || action.movement || keys.row != null) still.requestFocus()
            keys.execute(model, action, event.isShiftPressed && !busy, both, screen)
        }
        action != null
    }
    // The list need not own focus. Dialogs and focusable menus receive keys in their own windows.
    DisposableEffect(window) {
        val previous = window.callback
        val pressed = mutableSetOf<Int>()
        val callback = object : Window.Callback by previous {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                val code = event.keyCode
                if (event.action == ACTION_UP && pressed.remove(code)) return true
                if (event.action == ACTION_DOWN && event.repeatCount == 0) pressed.remove(code)
                if (!handler(event)) return previous.dispatchKeyEvent(event)
                pressed.add(code)
                return true
            }
        }
        window.callback = callback
        onDispose { if (window.callback === callback) window.callback = previous }
    }
    // With nothing in focus Android would light up the first button.
    return focusRequester(still).focusTarget().pointerInput(keys) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type == PointerEventType.Press || event.type == PointerEventType.Scroll) {
                    keys.visible = false
                    keys.tabbed = false
                    keys.mouse = event.changes.first().type == PointerType.Mouse
                }
            }
        }
    }
}

private fun Keys.execute(model: ArchiverModel, action: Command, shift: Boolean, both: Boolean, screen: Screen) = with(model) {
    if (screen == Screen.Editor) { back(); return }
    if (viewing != null) {
        if (screen == Screen.Text || screen == Screen.Reading && text != null) text?.invoke(action)
        else if (action == Command.Escape) back()
        else if (screen == Screen.Player) player?.invoke(action)
        else pager?.move?.invoke(action)
        return
    }
    val open = archive
    val rows = list?.takeIf { it.panel === active && it.matches && it.paths.isNotEmpty() }
    val carrying = actions.carried != null
    visible = true
    when (action) {
        Command.ComparePanels -> compare()
        Command.Switch -> activate(panels.other)
        Command.BorderLeft -> pull?.invoke(-1)
        Command.BorderRight -> pull?.invoke(1)
        Command.Escape -> when {
            screen == Screen.Hits -> back()
            active.selecting -> dropPicked()
            open?.finding != null -> find(null)
            open == null && actions.search != null -> actions.endSearch()
            selected.isNotEmpty() -> dropPicked()
            carrying -> actions.dropCarried()
            active.revision != null -> model.making.leaveRevision()
        }
        Command.Parent -> if (screen == Screen.Hits) back() else upLevel(both)
        Command.Find -> when {
            search != null -> search?.requestFocus()
            open != null -> { dropPicked(); find("") }
            active.start -> {
                if (selected.isEmpty()) pick(model.folders.recent.orEmpty().map { it.file.path })
                searchInside()
            }
            else -> actions.startSearch()
        }
        Command.NewFolder -> naming = ""
        Command.Undo -> actions.undo()
        Command.Paste -> if (active.revision != null) model.making.pasteIntoCopy() else actions.put()
        else -> {
            if (rows == null || rows.current == null && (rows.key in active.cursors || revealed != null)) return
            val at = rows.here()
            val path = rows.paths[at]
            val select = !carrying && screen != Screen.Hits
            when {
                action.movement -> {
                    rows.point(action.move(at, rows.paths.lastIndex, rows.page, rows.columns), model.takeIf { shift && select })
                }
                action == Command.List -> rows.point(at)
                action == Command.Open -> { rows.point(at); rows.open(at) }
                !select -> return
                action == Command.Toggle -> { toggle(path); rows.point(at + 1) }
                action == Command.All -> pick(rows.paths)
                action == Command.CopyAcross || action == Command.MoveAcross ->
                    across(Transfer(active, selected.ifEmpty { setOf(path) }), action == Command.CopyAcross)
                else -> {
                    if (selected.isEmpty()) pick(listOf(path))
                    when (action) {
                        Command.Rename -> naming = selected.singleOrNull()
                        Command.Delete -> if (active.start) actions.checkRecent(false) else actions.throwAway()
                        Command.Copy, Command.Cut -> actions.carry(action == Command.Copy)
                        else -> Unit
                    }
                }
            }
        }
    }
    Unit
}
