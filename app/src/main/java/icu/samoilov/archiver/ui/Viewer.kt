@file:OptIn(ExperimentalMaterial3Api::class)

package icu.samoilov.archiver.ui

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.CheckBox
import androidx.compose.material.icons.outlined.CheckBoxOutlineBlank
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Numbers
import androidx.compose.material.icons.outlined.Rotate90DegreesCw
import androidx.compose.material.icons.outlined.SaveAlt
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.Preview
import icu.samoilov.archiver.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What can be done with the thing on show. */
@Composable
private fun Actions(model: ArchiverModel, item: ArchiverModel.Shown, more: @Composable MoreScope.() -> Unit = {}) {
    Tool(Icons.Outlined.Share, stringResource(R.string.share)) { model.shareShown(item) }
    // A file of the phone is where it should be already.
    item.entry?.let { entry -> Tool(Icons.Outlined.SaveAlt, stringResource(R.string.extract_shown)) { model.extractShown(entry) } }
    More {
        more()
        item(R.string.open_outside, Icons.AutoMirrored.Outlined.OpenInNew) { model.openOutside(item) }
    }
}

/** Light icons in the bars of the phone: what is behind them is dark in either theme. */
@Composable
private fun LightIcons() {
    val window = LocalActivity.current?.window ?: return
    val usual = !isSystemInDarkTheme()
    DisposableEffect(window, usual) {
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        fun dark(icons: Boolean) { bars.isAppearanceLightStatusBars = icons; bars.isAppearanceLightNavigationBars = icons }
        dark(false)
        onDispose { dark(usual) }
    }
}

/**
 * Things leafed through on black.
 * @param pages these are pages of one document: they are turned all together, and people go to one by its number
 * @param page draws one: its number, how many quarters it is turned by, what a tap does, and whom to tell that it is brought closer
 */
@Composable
private fun Leaves(
    model: ArchiverModel, count: Int, start: Int, item: (Int) -> ArchiverModel.Shown, snackbar: @Composable () -> Unit, pdf: ArchiverModel.Document? = null,
    page: @Composable (number: Int, turns: Int, current: Boolean, tapped: () -> Unit, zoomed: (Boolean) -> Unit) -> Unit,
) {
    val pages = pdf != null
    val pager = rememberPagerState(start) { count }
    val keys = LocalKeys.current
    DisposableEffect(pager) {
        keys.pager = pager
        onDispose { keys.pager = null }
    }
    var zoomed by remember { mutableStateOf(false) }
    var bar by remember { mutableStateOf(true) }
    val toggle = { bar = !bar }
    val turns = remember { mutableStateMapOf<Int, Int>() }
    fun turned(number: Int) = turns[if (pages) 0 else number] ?: 0
    var going by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val shown = item(pager.currentPage)
    LightIcons()
    // The bar lies over the picture: were it beside, the picture would jump each time it comes and goes.
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(pager, Modifier.fillMaxSize(), userScrollEnabled = !zoomed) { number ->
            Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { toggle() } }, Alignment.Center) { page(number, turned(number), number == pager.currentPage, toggle) { zoomed = it } }
        }
        if (bar) TopAppBar(
            title = {
                Column {
                    Text(shown.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    if (count > 1) Text(stringResource(R.string.one_of, pager.currentPage + 1, count), style = MaterialTheme.typography.bodySmall)
                }
            },
            navigationIcon = { BackButton { model.back() } },
            actions = {
                if (!pages) ArchiverModel.photoKey(shown, model.result)?.let { key ->
                    val picked = model.isPicked(key)
                    Tool(if (picked) Icons.Outlined.CheckBox else Icons.Outlined.CheckBoxOutlineBlank, stringResource(R.string.pick_photo), checked = picked) { model.toggle(key) }
                }
                Tool(Icons.Outlined.Rotate90DegreesCw, stringResource(R.string.turn)) { turns[if (pages) 0 else pager.currentPage] = (turned(pager.currentPage) + 1) % 4 }
                Actions(model, shown) {
                    if (pdf != null) item(R.string.doc_picture, Icons.Outlined.SaveAlt) { model.documents.picture(pdf) }
                    if (pages && count > 1) item(R.string.go_to_page, Icons.Outlined.Numbers) { going = true }
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(Color.Black.copy(alpha = 0.7f), titleContentColor = Color.White, navigationIconContentColor = Color.White, actionIconContentColor = Color.White),
        )
        Column(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().imePadding()) {
            snackbar()
            if (pdf != null) PdfTools(model, pdf, pager, bar)
        }
    }
    if (going) PageDialog(count, { going = false }) { scope.launch { pager.scrollToPage(it) } }
}

@Composable
private fun PageDialog(count: Int, close: () -> Unit, go: (Int) -> Unit) {
    var text by remember { mutableStateOf("") }
    val number = text.toIntOrNull()?.takeIf { it in 1..count }
    val focus = remember { FocusRequester() }
    val done = { if (number != null) { close(); go(number - 1) } }
    LaunchedEffect(Unit) { focus.requestFocus() }
    AlertDialog(
        onDismissRequest = close, title = { Text(stringResource(R.string.go_to_page)) },
        text = {
            OutlinedTextField(text, { text = it.filter(Char::isDigit).take(6) }, Modifier.focusRequester(focus), label = { Text(stringResource(R.string.page_number, count)) }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Go), keyboardActions = KeyboardActions(onGo = { done() }))
        },
        confirmButton = { TextButton(done, enabled = number != null) { Text(stringResource(R.string.ok)) } },
        dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } },
    )
}

/** @param picture null while it is on its way, then a picture or the lack of one */
@Composable
private fun Leaf(picture: Result<ImageBitmap>?, name: String, failed: Int, turns: Int, current: Boolean, tapped: () -> Unit, settled: (Float) -> Unit = {}, zoomed: (Boolean) -> Unit) = when {
    picture == null -> CircularProgressIndicator(color = Color.White)
    picture.isFailure -> Text(stringResource(failed), Modifier.padding(32.dp), Color.White, textAlign = TextAlign.Center)
    else -> Zoomable(picture.getOrThrow(), name, turns, current, tapped, settled, zoomed)
}

private fun result(picture: ImageBitmap?): Result<ImageBitmap> = if (picture != null) Result.success(picture) else Result.failure(Exception())

/** Pictures of one folder. Those from an archive are taken out one by one as they are leafed through. */
@Composable
fun PicturesScreen(model: ArchiverModel, view: ArchiverModel.Pictures, snackbar: @Composable () -> Unit) =
    Leaves(model, view.items.size, view.start, { view.items[it] }, snackbar) { number, turns, current, tapped, zoomed ->
        val item = view.items[number]
        val picture by produceState<Result<ImageBitmap>?>(null, item) { value = result(model.picture(item, view.folder)?.let { withContext(Dispatchers.IO) { Preview.picture(it) } }) }
        Leaf(picture, item.name, R.string.no_picture, turns, current, tapped, zoomed = zoomed)
    }

@Composable
fun DocumentScreen(model: ArchiverModel, view: ArchiverModel.Document, snackbar: @Composable () -> Unit) =
    Leaves(model, view.pages.count, view.page, { view.item }, snackbar, pdf = view) { number, turns, current, tapped, zoomed ->
        BoxWithConstraints(Modifier.fillMaxSize(), Alignment.Center) {
            var scale by remember { mutableFloatStateOf(1f) }
            // While a sharper one is being drawn the one before stays on.
            val (width, height) = if (turns % 2 == 0) constraints.maxWidth to constraints.maxHeight else constraints.maxHeight to constraints.maxWidth
            val hits = view.matches[number]
            val picture by produceState<Result<ImageBitmap>?>(null, number, scale, width, height, hits, view.highlight) {
                val drawn = view.pages.page(number, width, height, scale, hits, view.highlight)
                if (drawn != null || value == null) value = result(drawn)
            }
            Leaf(picture, stringResource(R.string.page, number + 1), R.string.no_page, turns, current, tapped, { scale = it }, zoomed)
        }
    }

@Composable
private fun Zoomable(picture: ImageBitmap, name: String, turns: Int, current: Boolean, tapped: () -> Unit, settled: (Float) -> Unit, changed: (Boolean) -> Unit) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    fun reset() { scale = 1f; offset = Offset.Zero }
    LaunchedEffect(current, turns) { reset() }
    LaunchedEffect(scale > 1f, current) { if (current) changed(scale > 1f) }
    // Not at every move of the fingers.
    LaunchedEffect(scale) { delay(200); settled(scale) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val (width, height) = constraints.maxWidth.toFloat() to constraints.maxHeight.toFloat()
        val state = rememberTransformableState { zoom, pan, _ ->
            scale = (scale * zoom).coerceIn(1f, 8f)
            // Half of what sticks out on each side: the picture never leaves the screen.
            val (x, y) = width * (scale - 1) / 2 to height * (scale - 1) / 2
            offset = if (scale == 1f) Offset.Zero else Offset((offset.x + pan.x).coerceIn(-x, x), (offset.y + pan.y).coerceIn(-y, y))
        }
        val label = stringResource(R.string.show_buttons)
        Image(
            picture, name,
            Modifier.fillMaxSize()
                .semantics { onClick(label) { tapped(); true } }
                .pointerInput(Unit) { detectTapGestures(onDoubleTap = {
                    // What is under the finger stays under it.
                    if (scale > 1f) reset() else { scale = CLOSER; offset = Offset(size.width / 2f - it.x, size.height / 2f - it.y) * (CLOSER - 1) }
                }, onTap = { tapped() }) }
                .transformable(state, canPan = { scale > 1f })
                .graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y }
                .turned(turns),
        )
    }
}
private const val CLOSER = 3f

/** By quarters. What lies on its side is measured on its side, so that it still fills the screen. */
private fun Modifier.turned(quarters: Int) = layout { inner, room ->
    val it = inner.measure(if (quarters % 2 == 0) room else Constraints.fixed(room.maxHeight, room.maxWidth))
    layout(room.maxWidth, room.maxHeight) { it.placeWithLayer((room.maxWidth - it.width) / 2, (room.maxHeight - it.height) / 2) { rotationZ = 90f * quarters } }
}

/** A text in whatever encoding it was written. */
@Composable
fun PageScreen(model: ArchiverModel, page: ArchiverModel.Page, snackbar: @Composable () -> Unit) = Scaffold(
    topBar = { Bar(page.item.name, { model.back() }) { Actions(model, page.item) {
        DropdownMenuItem({ Text(stringResource(R.string.wrap)) }, { model.wrapLines(!model.wrap) }, Modifier.semantics { selected = model.wrap }, leadingIcon = { Checkbox(model.wrap, null) })
        if (page.whole) {
            item(R.string.copy_text, Icons.Outlined.ContentCopy, model::copyText)
            if (page.text.old) item(R.string.save_utf8, Icons.Outlined.Translate, model::saveUtf8)
        }
    } } },
    snackbarHost = snackbar,
) { padding ->
    val context = LocalContext.current
    Column(Modifier.padding(padding).fillMaxSize()) {
        page.text.encoding?.let { Encodings(it, page.text.samples, R.string.text_in, R.string.text_title, model::readAs) }
        if (!page.whole) Row(Modifier.padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            FilterChip(!page.end, { if (page.end) model.readFrom(false) }, { Text(stringResource(R.string.text_start)) })
            FilterChip(page.end, { if (!page.end) model.readFrom(true) }, { Text(stringResource(R.string.text_end)) })
            Text(stringResource(R.string.text_part, size(context, page.bytes.size.toLong()), size(context, page.size)), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val wrap = model.wrap
        // Columns only stand under each other in letters of one width.
        val style = LocalTextStyle.current.let { if (!wrap || Preview.hasColumns(page.item.name)) it.copy(fontFamily = FontFamily.Monospace) else it }
        val rows = page.text.rows
        val list = key(page.file, page.end) { rememberLazyListState() }
        SelectionContainer {
            if (wrap) LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(16.dp, 8.dp)) { items(rows) { Text(it, style = style) } }
            else {
                val measurer = rememberTextMeasurer()
                // A list does not know how wide the rows out of sight are.
                val width = remember(rows, style) { rows.sortedByDescending { it.length }.take(3).maxOf { measurer.measure(it, style, softWrap = false, maxLines = 1).size.width } }
                Box(Modifier.fillMaxSize().horizontalScroll(rememberScrollState())) {
                    LazyColumn(Modifier.fillMaxHeight().width(with(LocalDensity.current) { width.toDp() } + 40.dp), list, contentPadding = PaddingValues(16.dp, 8.dp)) { items(rows) { Text(it, style = style, softWrap = false, maxLines = 1) } }
                }
            }
        }
    }
}
