@file:OptIn(ExperimentalMaterial3Api::class)

package icu.samoilov.archiver.ui

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.SaveAlt
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.Preview
import icu.samoilov.archiver.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** What can be done with the thing on show. */
@Composable
private fun Actions(model: ArchiverModel, item: ArchiverModel.Shown) {
    IconButton({ model.shareShown(item) }) { Icon(Icons.Outlined.Share, stringResource(R.string.share)) }
    // A file of the phone is where it should be already.
    item.entry?.let { entry -> IconButton({ model.extractShown(entry) }) { Icon(Icons.Outlined.SaveAlt, stringResource(R.string.extract_shown)) } }
    IconButton({ model.openOutside(item) }) { Icon(Icons.AutoMirrored.Outlined.OpenInNew, stringResource(R.string.open_outside)) }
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

/** Things leafed through on black. @param page draws one: its number, what a tap does, and whom to tell that it is brought closer */
@Composable
private fun Leaves(
    model: ArchiverModel, count: Int, start: Int, item: (Int) -> ArchiverModel.Shown, snackbar: @Composable () -> Unit,
    page: @Composable (number: Int, current: Boolean, tapped: () -> Unit, zoomed: (Boolean) -> Unit) -> Unit,
) {
    val pager = rememberPagerState(start) { count }
    var zoomed by remember { mutableStateOf(false) }
    var bar by remember { mutableStateOf(true) }
    val toggle = { bar = !bar }
    val shown = item(pager.currentPage)
    LightIcons()
    // The bar lies over the picture: were it beside, the picture would jump each time it comes and goes.
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(pager, Modifier.fillMaxSize(), userScrollEnabled = !zoomed) { number ->
            Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { toggle() } }, Alignment.Center) { page(number, number == pager.currentPage, toggle) { zoomed = it } }
        }
        if (bar) TopAppBar(
            title = {
                Column {
                    Text(shown.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    if (count > 1) Text(stringResource(R.string.one_of, pager.currentPage + 1, count), style = MaterialTheme.typography.bodySmall)
                }
            },
            navigationIcon = { BackButton { model.back() } },
            actions = { Actions(model, shown) },
            colors = TopAppBarDefaults.topAppBarColors(Color.Black.copy(alpha = 0.7f), titleContentColor = Color.White, navigationIconContentColor = Color.White, actionIconContentColor = Color.White),
        )
        Box(Modifier.align(Alignment.BottomCenter).navigationBarsPadding()) { snackbar() }
    }
}

/** @param picture null while it is on its way, then a picture or the lack of one */
@Composable
private fun Leaf(picture: Result<ImageBitmap>?, name: String, failed: Int, current: Boolean, tapped: () -> Unit, settled: (Float) -> Unit = {}, zoomed: (Boolean) -> Unit) = when {
    picture == null -> CircularProgressIndicator(color = Color.White)
    picture.isFailure -> Text(stringResource(failed), Modifier.padding(32.dp), Color.White, textAlign = TextAlign.Center)
    else -> Zoomable(picture.getOrThrow(), name, current, tapped, settled, zoomed)
}

private fun result(picture: ImageBitmap?): Result<ImageBitmap> = if (picture != null) Result.success(picture) else Result.failure(Exception())

/** Pictures of one folder. Those from an archive are taken out one by one as they are leafed through. */
@Composable
fun PicturesScreen(model: ArchiverModel, view: ArchiverModel.Pictures, snackbar: @Composable () -> Unit) =
    Leaves(model, view.items.size, view.start, { view.items[it] }, snackbar) { number, current, tapped, zoomed ->
        val item = view.items[number]
        val picture by produceState<Result<ImageBitmap>?>(null, item) { value = result(model.picture(item, view.folder)?.let { withContext(Dispatchers.IO) { Preview.picture(it) } }) }
        Leaf(picture, item.name, R.string.no_picture, current, tapped, zoomed = zoomed)
    }

@Composable
fun DocumentScreen(model: ArchiverModel, view: ArchiverModel.Document, snackbar: @Composable () -> Unit) =
    Leaves(model, view.pages.count, 0, { view.item }, snackbar) { number, current, tapped, zoomed ->
        BoxWithConstraints(Modifier.fillMaxSize(), Alignment.Center) {
            var scale by remember { mutableFloatStateOf(1f) }
            // While a sharper one is being drawn the one before stays on.
            val picture by produceState<Result<ImageBitmap>?>(null, number, scale, constraints) {
                val drawn = view.pages.page(number, constraints.maxWidth, constraints.maxHeight, scale)
                if (drawn != null || value == null) value = result(drawn)
            }
            Leaf(picture, stringResource(R.string.page, number + 1), R.string.no_page, current, tapped, { scale = it }, zoomed)
        }
    }

@Composable
private fun Zoomable(picture: ImageBitmap, name: String, current: Boolean, tapped: () -> Unit, settled: (Float) -> Unit, changed: (Boolean) -> Unit) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    fun reset() { scale = 1f; offset = Offset.Zero }
    LaunchedEffect(current) { if (!current) reset() }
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
                .pointerInput(Unit) { detectTapGestures(onDoubleTap = { if (scale > 1f) reset() else scale = 3f }, onTap = { tapped() }) }
                .transformable(state, canPan = { scale > 1f })
                .graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y },
        )
    }
}

/** A text in whatever encoding it was written. */
@Composable
fun PageScreen(model: ArchiverModel, page: ArchiverModel.Page, snackbar: @Composable () -> Unit) = Scaffold(
    topBar = { Bar(page.item.name, { model.back() }) { Actions(model, page.item) } },
    snackbarHost = snackbar,
) { padding ->
    Column(Modifier.padding(padding).fillMaxSize()) {
        page.text.encoding?.let { Encodings(it, page.text.sample, R.string.text_in, R.string.text_title, model::readAs) }
        val letters = if (Preview.hasColumns(page.item.name)) FontFamily.Monospace else null
        SelectionContainer {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp, 8.dp)) {
                items(page.text.lines) { Text(it, fontFamily = letters) }
            }
        }
    }
}
