@file:OptIn(ExperimentalMaterial3Api::class)

package icu.samoilov.archiver.ui

import android.content.Context
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.List
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import icu.samoilov.archiver.*
import icu.samoilov.archiver.R
import icu.samoilov.archiver.engine.Docs
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** How PDFs are shown. One for all of them. */
internal data class PdfLook(val scroll: Boolean = true, val crop: Boolean = false, val night: Boolean = false, val spread: Spread = Spread.Off) {
    fun save(context: Context) = prefs(context).edit().putBoolean("scroll", scroll).putBoolean("crop", crop).putBoolean("night", night).putString("spread", spread.name).apply()

    companion object {
        private fun prefs(context: Context) = context.getSharedPreferences("pdf_look", 0)
        fun load(context: Context) = prefs(context).let { p ->
            PdfLook(p.getBoolean("scroll", true), p.getBoolean("crop", false), p.getBoolean("night", false), Spread.entries.firstOrNull { it.name == p.getString("spread", null) } ?: Spread.Off)
        }
    }
}

/** What the keys, the search and the contents need to know of the pages, whichever way they are shown. */
internal class Turner(val count: Int, val at: () -> Int, val go: (page: Int, down: Float) -> Unit, val move: (Command) -> Unit)

/** Light becomes dark, but red stays red. Neither is at its utmost: that is easier on the eyes at night. */
private val night = run {
    val (a, b) = .86f to 20f
    fun row(r: Float, g: Float, b0: Float) = floatArrayOf(-r * a, -g * a, -b0 * a, 0f, 255 * a + b)
    ColorFilter.colorMatrix(ColorMatrix(row(-.574f, 1.43f, .144f) + row(.426f, .43f, .144f) + row(.426f, 1.43f, -.856f) + floatArrayOf(0f, 0f, 0f, 1f, 0f)))
}

@Composable
internal fun DocumentScreen(model: ArchiverModel, view: ArchiverModel.Document, snackbar: @Composable () -> Unit) {
    val context = LocalContext.current
    val keys = LocalKeys.current
    var look by remember { mutableStateOf(PdfLook.load(context)) }
    var bars by remember { mutableStateOf(true) }
    var turns by remember { mutableIntStateOf(0) }
    var going by remember { mutableStateOf(false) }
    var contents by remember { mutableStateOf(false) }
    var looks by remember { mutableStateOf(false) }
    var page by remember { mutableIntStateOf(view.page) }
    var turner by remember { mutableStateOf<Turner?>(null) }
    val count = view.pages.count
    val scope = rememberCoroutineScope()
    DisposableEffect(turner) {
        keys.pager = turner
        onDispose { keys.pager = null }
    }
    LightIcons()
    Column(Modifier.fillMaxSize().background(Color.Black).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))) {
        // The bar stands above the page, not over it.
        if (bars) TopAppBar(
            windowInsets = WindowInsets(0),
            title = {
                Column {
                    Text(view.item.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    if (count > 1) Text(stringResource(R.string.one_of, page + 1, count), style = MaterialTheme.typography.bodySmall)
                }
            },
            navigationIcon = { BackButton { model.back() } },
            actions = {
                if (view.marks.allowed) {
                    val mark = view.marks.all.firstOrNull { it.place == page.toLong() }
                    val name = stringResource(R.string.page, page + 1)
                    Tool(if (mark == null) Icons.Outlined.BookmarkBorder else Icons.Outlined.Bookmark,
                        stringResource(if (mark == null) R.string.mark_add else R.string.mark_remove), checked = mark != null) {
                        if (mark == null) view.marks.add(Bookmark(page.toLong(), name)) else view.marks.remove(mark)
                    }
                }
                Actions(model, view.item) {
                    item(R.string.turn, Icons.Outlined.Rotate90DegreesCw) { turns = (turns + 1) % 4 }
                    item(R.string.print, Icons.Outlined.Print) { try { printPdf(context, view.item.name, view.file, count) } catch (_: java.io.IOException) { model.message = model.words(R.string.doc_bad) } }
                    item(R.string.doc_picture, Icons.Outlined.SaveAlt) { model.documents.picture(view) }
                    if (count > 1) item(R.string.go_to_page, Icons.Outlined.Numbers) { going = true }
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(Color.Black, titleContentColor = Color.White, navigationIconContentColor = Color.White, actionIconContentColor = Color.White),
        )
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().clipToBounds(), Alignment.Center) {
            val spread = if (maxWidth > maxHeight) look.spread else Spread.Off
            val sheets = remember(spread) { sheets(count, spread) }
            val arrive = { now: Int -> page = now }
            // Another width or other margins make other heights: the place is found anew.
            key(look.scroll, spread, turns, look.crop, constraints.maxWidth) {
                if (look.scroll) Scroll(model, view, look, sheets, spread, turns, { bars = !bars }, bars, arrive) { turner = it }
                else Leafing(model, view, look, sheets, spread, turns, { bars = !bars }, arrive) { turner = it }
            }
            Box(Modifier.align(Alignment.BottomCenter)) { snackbar() }
        }
        if (bars || view.searching) LarchikTheme(isSystemInDarkTheme() || look.night) { Surface {
            Box(Modifier.navigationBarsPadding().imePadding()) {
                if (Build.VERSION.SDK_INT >= 35 && view.searching) PdfSearch(model, view) { scope.launch { turner?.go(it.page, view.pages.down(it)) } }
                else Strip {
                    Tool(Icons.AutoMirrored.Outlined.List, stringResource(R.string.contents_marks)) { contents = true }
                    Tool(Icons.Outlined.ChromeReaderMode, stringResource(R.string.pdf_look)) { looks = true }
                    Tool(Icons.Outlined.DarkMode, stringResource(R.string.pdf_night), checked = look.night) { look = look.copy(night = !look.night).also { it.save(context) } }
                    if (Build.VERSION.SDK_INT >= 35) Tool(Icons.Outlined.Search, stringResource(R.string.doc_find)) { view.searching = true }
                    Action(R.string.doc_pages) { model.documents.open(listOf(view.file)) }
                    Action(R.string.doc_sign) { model.documents.open(listOf(view.file), true) }
                }
            }
        } }
    }
    if (going) PageDialog(count, { going = false }) { turner?.go(it, 0f) }
    if (looks) LookSheet(look, { looks = false }) { look = it; it.save(context) }
    if (contents) {
        val headings by produceState<List<Docs.Heading>?>(null, view) { value = model.documents.outline(view) }
        val current = headings?.indexOfLast { it.page in 1..page + 1 } ?: -1
        ContentsSheet(
            view.marks.all.map { Line(it.title, 0, null) { turner?.go(it.place.toInt(), 0f) } to { view.marks.remove(it) } },
            headings?.map { h -> Line(h.title, h.depth, h.page.takeIf { it > 0 }?.toString(), if (h.page > 0) ({ turner?.go(h.page - 1, h.down) }) else null) },
            current, { contents = false })
    }
}

/** @property go null for a heading that leads nowhere */
internal class Line(val title: String, val depth: Int, val note: String?, val go: (() -> Unit)?)

/** @param headings null while they are being read */
@Composable
internal fun ContentsSheet(marks: List<Pair<Line, () -> Unit>>, headings: List<Line>?, current: Int, close: () -> Unit) {
    ModalBottomSheet(close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        val state = rememberLazyListState()
        LaunchedEffect(headings != null) {
            if (current > 0) state.scrollToItem((marks.size + (if (marks.isEmpty()) 0 else 1) + current - 2).coerceAtLeast(0))
        }
        LazyColumn(state = state) {
            if (marks.isNotEmpty()) item { Head(R.string.marks) }
            items(marks) { (mark, remove) ->
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Bookmark, null, tint = MaterialTheme.colorScheme.primary)
                    TextButton({ close(); mark.go?.invoke() }, Modifier.weight(1f).heightIn(min = 48.dp)) {
                        Text(mark.title, Modifier.fillMaxWidth(), textAlign = TextAlign.Start, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    Tool(Icons.Outlined.DeleteOutline, stringResource(R.string.mark_remove), act = remove)
                }
            }
            item { Head(R.string.read_contents) }
            if (headings == null) item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(16.dp)) }
            else if (headings.isEmpty()) item { Text(stringResource(R.string.no_contents), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            itemsIndexed(headings.orEmpty()) { i, line ->
                val go = line.go
                Row(Modifier.fillMaxWidth().then(if (go == null) Modifier else Modifier.selectable(i == current, role = Role.Button) { close(); go() })
                    .heightIn(min = 48.dp).padding(start = (16 + line.depth.coerceAtMost(8) * 12).dp, end = 16.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (i == current) Icon(Icons.Outlined.Check, null, Modifier.padding(end = 8.dp))
                    Text(line.title.ifBlank { (i + 1).toString() }, Modifier.weight(1f))
                    line.note?.let { Text(it, Modifier.padding(start = 12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
    }
}

@Composable
private fun Head(label: Int) = Text(stringResource(label), Modifier.padding(16.dp, 8.dp).semantics { heading() }, style = MaterialTheme.typography.titleLarge)

@Composable
private fun LookSheet(look: PdfLook, close: () -> Unit, change: (PdfLook) -> Unit) = ModalBottomSheet(close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
    @Composable fun choice(label: Int, chosen: Boolean, act: () -> Unit) = Row(Modifier.fillMaxWidth().selectable(chosen, role = Role.RadioButton, onClick = act).heightIn(min = 48.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(chosen, null)
        Text(stringResource(label), Modifier.padding(start = 12.dp))
    }
    @Composable fun switch(label: Int, on: Boolean, act: (Boolean) -> Unit) = Row(Modifier.fillMaxWidth().toggleable(on, role = Role.Switch, onValueChange = act).heightIn(min = 48.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label), Modifier.weight(1f))
        Switch(on, null)
    }
    LazyColumn {
        item { Head(R.string.pdf_look) }
        item { choice(R.string.pdf_scroll, look.scroll) { change(look.copy(scroll = true)) } }
        item { choice(R.string.pdf_leaf, !look.scroll) { change(look.copy(scroll = false)) } }
        item { HorizontalDivider(Modifier.padding(vertical = 4.dp)) }
        item { switch(R.string.pdf_crop, look.crop) { change(look.copy(crop = it)) } }
        item { switch(R.string.pdf_night, look.night) { change(look.copy(night = it)) } }
        item { HorizontalDivider(Modifier.padding(vertical = 4.dp)) }
        item { Text(stringResource(R.string.pdf_wide), Modifier.padding(16.dp, 8.dp), style = MaterialTheme.typography.titleSmall) }
        item { choice(R.string.pdf_single, look.spread == Spread.Off) { change(look.copy(spread = Spread.Off)) } }
        item { choice(R.string.pdf_pairs, look.spread == Spread.Pairs) { change(look.copy(spread = Spread.Pairs)) } }
        item { choice(R.string.pdf_cover, look.spread == Spread.Cover) { change(look.copy(spread = Spread.Cover)) } }
    }
}

private val GAP = 8.dp

/** All the pages one under another, as wide as the screen. */
@Composable
private fun Scroll(model: ArchiverModel, view: ArchiverModel.Document, look: PdfLook, sheets: List<List<Int?>>, spread: Spread, turns: Int,
    tapped: () -> Unit, bars: Boolean, arrive: (Int) -> Unit, ready: (Turner?) -> Unit) = BoxWithConstraints(Modifier.fillMaxSize()) {
    val width = constraints.maxWidth
    val height = constraints.maxHeight
    val side = turns % 2 == 1
    fun PdfSheet.shape() = if (side) 1 / ratio else ratio
    // Every height comes after it is known where to start: a list of guessed heights would open in a wrong place.
    val first by produceState<Result<PdfSheet?>?>(null, look.crop) { value = Result.success(view.pages.sheet(sheets[sheetOf(view.top, spread)], look.crop)) }
    val known = first ?: return@BoxWithConstraints
    val usual = known.getOrNull()?.shape() ?: 1.414f
    val list = remember { LazyListState(sheetOf(view.top, spread), (view.down * width * usual).roundToInt()) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var settled by remember { mutableFloatStateOf(1f) }
    var left by remember { mutableFloatStateOf(0f) }
    var tallest by remember { mutableFloatStateOf(usual) }
    LaunchedEffect(zoom) { delay(250); settled = zoom }
    val scope = rememberCoroutineScope()

    fun bring(by: Float, at: Offset, pan: Offset = Offset.Zero) {
        // Compose cannot hold a page that is both very wide and very tall.
        val most = if (tallest > 7f) (8000f / width).coerceIn(1f, 6f) else 6f
        val next = (zoom * by).coerceIn(1f, most)
        val ratio = next / zoom
        zoom = next
        // What is between the fingers stays between them.
        left = ((left + at.x) * ratio - at.x - pan.x).coerceIn(0f, width * (next - 1))
        list.requestScrollToItem(list.firstVisibleItemIndex, ((list.firstVisibleItemScrollOffset + at.y) * ratio - at.y - pan.y).roundToInt())
    }
    fun reading(): Int {
        val info = list.layoutInfo
        // The first one that is half in sight, or takes half of the screen.
        return (info.visibleItemsInfo.firstOrNull {
            val seen = minOf(it.offset + it.size, info.viewportEndOffset) - maxOf(it.offset, info.viewportStartOffset)
            seen * 2 >= minOf(it.size, info.viewportSize.height)
        } ?: info.visibleItemsInfo.firstOrNull())?.index ?: list.firstVisibleItemIndex
    }
    val page = { index: Int -> sheets[index].firstNotNullOf { it } }

    LaunchedEffect(list) {
        snapshotFlow { Triple(reading(), list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset) }.collectLatest { (at, top, offset) ->
            arrive(page(at))
            val size = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == top }?.size ?: return@collectLatest
            view.page = page(at)
            view.top = page(top)
            view.down = offset.toFloat() / size.coerceAtLeast(1)
            delay(300)
            model.documents.rememberPage(view, view.page, view.top, view.down)
        }
    }
    DisposableEffect(list) {
        ready(Turner(view.pages.count, { page(reading()) }, { to, down ->
            scope.launch {
                val index = sheetOf(to, spread)
                // What has been found may stand aside of a page brought closer.
                if (view.searching) { zoom = 1f; left = 0f }
                list.scrollToItem(index)
                val slot = if (turns == 0 && down > 0) view.pages.sheet(sheets[index], look.crop)?.slots?.firstOrNull { it.page == to } else null
                if (slot != null) {
                    val part = ((down - slot.crop.top) / (slot.crop.bottom - slot.crop.top)).coerceIn(0f, 1f)
                    val size = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.size ?: 0
                    // A little of what stands before is left in sight.
                    list.scrollToItem(index, (part * size - height * .12f).roundToInt().coerceAtLeast(0))
                }
            }
        }) { command ->
            when (command) {
                Command.Home -> list.requestScrollToItem(0)
                Command.End -> list.requestScrollToItem(sheets.lastIndex)
                Command.Left -> list.requestScrollToItem((list.firstVisibleItemIndex - if (list.firstVisibleItemScrollOffset > 0) 0 else 1).coerceAtLeast(0))
                Command.Right -> list.requestScrollToItem((list.firstVisibleItemIndex + 1).coerceAtMost(sheets.lastIndex))
                Command.Up -> list.dispatchRawDelta(-height * .15f)
                Command.Down -> list.dispatchRawDelta(height * .15f)
                Command.PageUp -> list.dispatchRawDelta(-height * .9f)
                Command.PageDown -> list.dispatchRawDelta(height * .9f)
                else -> Unit
            }
        })
        onDispose { ready(null) }
    }
    // The text stays where it was when the bar above it comes or goes.
    val bar = with(LocalDensity.current) { TopAppBarDefaults.TopAppBarExpandedHeight.roundToPx() }
    val shown = remember { booleanArrayOf(bars) }
    SideEffect {
        if (shown[0] == bars) return@SideEffect
        shown[0] = bars
        val offset = list.firstVisibleItemScrollOffset + if (bars) bar else -bar
        list.requestScrollToItem(list.firstVisibleItemIndex, if (list.firstVisibleItemIndex == 0) offset.coerceAtLeast(0) else offset)
    }
    val label = stringResource(R.string.show_buttons)
    Box(Modifier.fillMaxSize().clipToBounds().semantics { onClick(label) { tapped(); true } }
        .pointerInput(Unit) { detectTapGestures(onDoubleTap = { if (zoom > 1f) bring(1 / zoom, it) else bring(2f, it) }, onTap = { tapped() }) }
        .pointerInput(Unit) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val two = event.changes.count { it.pressed } > 1
                    if (two) {
                        val centre = event.calculateCentroid(useCurrent = false)
                        if (centre != Offset.Unspecified) bring(event.calculateZoom(), centre, event.calculatePan())
                        event.changes.forEach { it.consume() }
                    }
                } while (event.changes.any { it.pressed })
            }
        }
        .scrollable(rememberScrollableState { by ->
            val next = (left - by).coerceIn(0f, width * (zoom - 1))
            (left - next).also { left = next }
        }, Orientation.Horizontal, enabled = zoom > 1f)) {
        LazyColumn(Modifier.layout { inner, room ->
            val placed = inner.measure(Constraints.fixed((room.maxWidth * zoom).roundToInt(), room.maxHeight))
            layout(room.maxWidth, room.maxHeight) { placed.place(-left.roundToInt(), 0) }
        }, list, verticalArrangement = Arrangement.spacedBy(GAP)) {
            items(sheets.size) { index ->
                val sheet by produceState(if (index == sheetOf(view.top, spread)) known else null, look.crop) { value = Result.success(view.pages.sheet(sheets[index], look.crop)) }
                val shape = sheet?.getOrNull()?.shape() ?: usual
                LaunchedEffect(shape) { if (shape > tallest) tallest = shape }
                Box(Modifier.layout { inner, room ->
                    val high = (room.maxWidth * shape).roundToInt().coerceIn(1, if (room.maxWidth > 8000) 60_000 else 250_000)
                    val placed = inner.measure(Constraints.fixed(room.maxWidth, high))
                    layout(room.maxWidth, high) { placed.place(0, 0) }
                }.background(if (look.night) Color(0xff141414) else Color(0xffe6e6e6)), Alignment.Center) {
                    sheet?.let { Sheet(view, it.getOrNull(), ((if (side) width * shape else width.toFloat()) * settled).roundToInt(), look.night, turns, page(index)) }
                }
            }
        }
    }
}

@Composable
private fun Sheet(view: ArchiverModel.Document, sheet: PdfSheet?, width: Int, dark: Boolean, turns: Int, page: Int) {
    if (sheet == null) { Text(stringResource(R.string.no_page), Modifier.padding(32.dp), Color.Gray, textAlign = TextAlign.Center); return }
    val hits = sheet.slots.map { view.matches[it.page] }
    val active = view.highlight?.takeIf { hit -> sheet.slots.any { it.page == hit.page } }
    // While a sharper one is being drawn the one before stays on.
    val picture by produceState<Result<ImageBitmap>?>(null, sheet, width, hits, active) {
        val drawn = view.pages.draw(sheet, width, { view.matches[it] }, active)
        if (drawn != null || value == null) value = drawn?.let { Result.success(it) } ?: Result.failure(Exception())
    }
    val image = picture?.getOrNull()
    if (image != null) Image(image, stringResource(R.string.page, page + 1), Modifier.fillMaxSize().turned(turns), contentScale = ContentScale.FillBounds, colorFilter = night.takeIf { dark })
    else if (picture != null) Text(stringResource(R.string.no_page), Modifier.padding(32.dp), Color.Gray, textAlign = TextAlign.Center)
}

/** One sheet at a time, whole. */
@Composable
private fun Leafing(model: ArchiverModel, view: ArchiverModel.Document, look: PdfLook, sheets: List<List<Int?>>, spread: Spread, turns: Int,
    tapped: () -> Unit, arrive: (Int) -> Unit, ready: (Turner?) -> Unit) {
    val pager = rememberPagerState(sheetOf(view.page, spread)) { sheets.size }
    var zoomed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val page = { index: Int -> sheets[index].firstNotNullOf { it } }
    LaunchedEffect(pager) { snapshotFlow { pager.currentPage }.collect { arrive(page(it)); model.documents.rememberPage(view, page(it)) } }
    DisposableEffect(pager) {
        ready(Turner(view.pages.count, { page(pager.currentPage) }, { to, _ -> scope.launch { pager.scrollToPage(sheetOf(to, spread)) } }) {
            pager.requestScrollToPage(it.move(pager.currentPage, pager.pageCount - 1, 1))
        })
        onDispose { ready(null) }
    }
    HorizontalPager(pager, Modifier.fillMaxSize(), userScrollEnabled = !zoomed) { index ->
        BoxWithConstraints(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { tapped() } }, Alignment.Center) {
            var scale by remember { mutableFloatStateOf(1f) }
            val (width, height) = if (turns % 2 == 0) constraints.maxWidth to constraints.maxHeight else constraints.maxHeight to constraints.maxWidth
            val hits = sheets[index].map { it?.let(view.matches::get) }
            val active = view.highlight?.takeIf { it.page in sheets[index] }
            val picture by produceState<Result<ImageBitmap>?>(null, index, scale, width, height, hits, active, look.crop) {
                val sheet = view.pages.sheet(sheets[index], look.crop)
                val drawn = sheet?.let { view.pages.draw(it, (minOf(width.toFloat(), height / it.ratio) * scale).roundToInt(), { n -> view.matches[n] }, active) }
                if (drawn != null || value == null) value = drawn?.let { Result.success(it) } ?: Result.failure(Exception())
            }
            Leaf(picture, stringResource(R.string.page, page(index) + 1), R.string.no_page, turns, index == pager.currentPage, tapped, { scale = it }, night.takeIf { look.night }) { zoomed = it }
        }
    }
}
