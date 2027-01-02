@file:OptIn(ExperimentalMaterial3Api::class)

package icu.samoilov.archiver.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.ImageDecoder
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.net.toUri
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.Bookmark
import icu.samoilov.archiver.Marks
import icu.samoilov.archiver.Preview
import icu.samoilov.archiver.R
import icu.samoilov.archiver.Reading
import icu.samoilov.archiver.read.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import java.nio.ByteBuffer

internal fun readError(e: Throwable) = when ((e as? ReadError)?.reason) {
    Reason.DOC -> R.string.read_doc
    Reason.XLS -> R.string.read_xls
    Reason.DRM -> R.string.read_drm
    Reason.FIXED -> R.string.read_fixed
    Reason.LARGE -> R.string.read_large
    Reason.DEPTH -> R.string.read_depth
    else -> R.string.read_broken
}

internal suspend fun readSafely(fail: (Int) -> Unit, block: suspend () -> Unit) {
    try { block() }
    catch (e: CancellationException) { throw e }
    catch (e: Exception) { fail(readError(e)) }
    catch (_: OutOfMemoryError) { fail(R.string.read_large) }
}

@Composable
internal fun ReadingScreen(model: ArchiverModel, view: Reading, snackbar: @Composable () -> Unit) {
    val context = LocalContext.current
    val scale = LocalDensity.current.fontScale
    var book by remember { mutableStateOf<Book?>(null) }
    var table by remember { mutableStateOf<Table?>(null) }
    var outline by remember { mutableStateOf<Outline?>(null) }
    var look by remember { mutableStateOf<Appearance?>(null) }
    var key by remember { mutableStateOf<String?>(null) }
    var start by remember { mutableStateOf(Place()) }
    var problem by remember { mutableIntStateOf(0) }
    val fail = { error: Int -> if (model.viewing === view) problem = error }
    val prefs = remember { context.getSharedPreferences("appearance", 0) }
    if (problem == 0) LaunchedEffect(view) {
        readSafely(fail) {
            withContext(Dispatchers.IO) {
                if (isTable(view.item.name) || view.item.name.endsWith(".xls", true)) {
                    openTable(view.file).use {
                        withContext(Dispatchers.Main) { if (model.viewing === view) table = it }
                        awaitCancellation()
                    }
                } else openBook(view.file, webLinks = true).use {
                    val index = Outline(it.parts, it.chapters) { ensureActive() }
                    val mark = model.documents.bookmark(view)
                    val appearance = Appearance.load(prefs, scale)
                    withContext(Dispatchers.Main) {
                        if (model.viewing === view) {
                            look = appearance
                            key = mark.first
                            start = Place.restore(mark.second, it.parts.size)
                            outline = index
                            book = it
                        }
                    }
                    awaitCancellation()
                }
            }
        }
    }
    val opened = book
    val sheets = table
    if (problem == 0 && opened != null) {
        BookScreen(model, view, opened, outline!!, start, key, look!!, {
            look = it
            it.save(prefs)
        }, fail, snackbar)
        return
    }
    Scaffold(topBar = { Bar(view.item.name, { model.back() }) { Actions(model, view.item) } }, snackbarHost = snackbar) { padding ->
        Box(Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.Center) {
            when {
                problem != 0 -> Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
                    Arrangement.spacedBy(16.dp), Alignment.CenterHorizontally) {
                    Text(stringResource(problem))
                    Button({ model.showing.openOutside(view.item) }) { Text(stringResource(R.string.open_outside)) }
                }
                sheets != null -> Sheets(model, sheets, fail)
                else -> CircularProgressIndicator()
            }
        }
    }
}

@Composable
private fun BookScreen(model: ArchiverModel, view: Reading, book: Book, outline: Outline, start: Place, key: String?,
    look: Appearance, apply: (Appearance) -> Unit, fail: (Int) -> Unit, snackbar: @Composable () -> Unit) {
    var web by remember { mutableStateOf<BookView?>(null) }
    var bars by remember { mutableStateOf(true) }
    var contents by remember { mutableStateOf(false) }
    var appearance by remember { mutableStateOf(false) }
    var outside by remember { mutableStateOf<String?>(null) }
    var image by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf<String?>(null) }
    var index by remember { mutableIntStateOf(0) }
    val focus = remember { FocusRequester() }
    val matches by key(query) { produceState<Matches?>(null) {
        val term = query?.takeUnless { it.isBlank() } ?: return@produceState
        delay(250)
        readSafely(fail) {
            value = withContext(Dispatchers.Default) { Matches(book.find(term)) { ensureActive() } }
        }
    } }
    val total = matches?.count ?: 0
    fun move(by: Int) { if (total > 0) index = (index + by).mod(total) }
    fun find() {
        bars = true
        if (query == null) query = "" else focus.requestFocus()
    }
    fun close() { query = null; index = 0 }
    val keys = LocalKeys.current
    SideEffect {
        keys.findingText = query != null
        keys.text = {
            when (it) {
                Command.Find -> find()
                Command.Escape -> if (query != null) close() else model.back()
                Command.NextMatch -> move(1)
                Command.PreviousMatch -> move(-1)
                else -> web?.move(it)
            }
        }
    }
    DisposableEffect(keys) { onDispose { keys.text = null; keys.findingText = false } }
    BackHandler(query != null) { close() }
    val page = web
    if (page != null) {
        LaunchedEffect(page, matches, index) {
            val hit = matches?.at(index) ?: return@LaunchedEffect
            if (outline.part(hit.first) != page.place.part) page.go(hit.first)
        }
        LaunchedEffect(page, page.ready, matches, index) {
            val hit = matches?.at(index)
            if (hit != null && outline.part(hit.first) == page.place.part) page.highlight(query, hit.second)
            else page.highlight(null, 0)
        }
        LaunchedEffect(page) {
            snapshotFlow { page.place }.collectLatest {
                delay(400)
                model.documents.rememberBook(key, it.saved)
                model.documents.shelve(view.item, book.title.ifBlank { view.item.name }, outline.percent(it))
            }
        }
        DisposableEffect(page) { onDispose { model.documents.rememberBook(key, page.place.saved) } }
    }
    val css = look.style()
    val title = book.title.ifBlank { view.item.name }
    val context = LocalContext.current
    val marks = remember(key) { Marks(context, key) }
    val progress = stringResource(R.string.read_progress)
    Scaffold(Modifier.imePadding(), topBar = {
        if (query != null) {
            LaunchedEffect(Unit) { focus.requestFocus() }
            Column(Modifier.statusBarsPadding().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Tool(Icons.Outlined.Close, stringResource(R.string.stop_finding)) { close() }
                    OutlinedTextField(query.orEmpty(), { query = it; index = 0 }, Modifier.weight(1f).focusRequester(focus),
                        singleLine = true, placeholder = { Text(stringResource(R.string.text_find), maxLines = 1) },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { move(1) }))
                    Tool(Icons.Outlined.KeyboardArrowUp, stringResource(R.string.prev_match)) { move(-1) }
                    Tool(Icons.Outlined.KeyboardArrowDown, stringResource(R.string.next_match)) { move(1) }
                }
                if (matches == null && !query.isNullOrBlank()) LinearProgressIndicator(Modifier.fillMaxWidth())
                else Text(stringResource(R.string.one_of, if (total == 0) 0 else index + 1, total),
                    Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall)
            }
        } else if (bars) {
            Row(Modifier.windowInsetsPadding(TopAppBarDefaults.windowInsets).fillMaxWidth().heightIn(min = 56.dp),
                verticalAlignment = Alignment.CenterVertically) {
                BackButton { model.back() }
                Column(Modifier.weight(1f)) {
                    Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.read_progress, outline.percent(page?.place ?: start)), style = MaterialTheme.typography.bodySmall)
                }
                if (marks.allowed && page != null) {
                    val place = page.place
                    // Nearly the same place is the same bookmark.
                    val mark = marks.all.firstOrNull { Place.restore(it.place, book.parts.size).near(place) }
                    Tool(if (mark == null) Icons.Outlined.BookmarkBorder else Icons.Outlined.Bookmark,
                        stringResource(if (mark == null) R.string.mark_add else R.string.mark_remove), checked = mark != null) {
                        if (mark != null) marks.remove(mark) else {
                            val chapter = book.chapters.getOrNull(outline.chapter(page.address))?.title.orEmpty()
                            marks.add(Bookmark(place.saved, listOf(progress.format(outline.percent(place)), chapter).filter { it.isNotBlank() }.joinToString(" · ")))
                        }
                    }
                }
                Tool(Icons.AutoMirrored.Outlined.List, stringResource(R.string.contents_marks)) { contents = true }
                Tool(Icons.Outlined.Search, stringResource(R.string.text_find)) { find() }
                More {
                    item(R.string.read_look, Icons.Outlined.TextFields) { appearance = true }
                    item(R.string.share, Icons.Outlined.Share) { model.showing.shareShown(view.item) }
                    if (model.showing.borrowed(view.item)) item(R.string.keep_file, Icons.Outlined.SaveAlt) { model.showing.keep(view.item) }
                    view.item.entry?.let { entry -> item(R.string.extract_shown, Icons.Outlined.SaveAlt) { model.extracting.extractShown(entry) } }
                    item(R.string.open_outside, Icons.AutoMirrored.Outlined.OpenInNew) { model.showing.openOutside(view.item) }
                }
            }
        }
    }, snackbarHost = snackbar) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            AndroidView(factory = { context ->
                FrameLayout(context).apply {
                    try {
                        val reader = BookView(context, book, outline, start, fail, { bars = !bars }, { outside = it }, { image = it })
                        addView(reader)
                        web = reader
                    } catch (_: Exception) { fail(R.string.read_webview) }
                    catch (_: LinkageError) { fail(R.string.read_webview) }
                }
            }, modifier = Modifier.fillMaxSize(), onRelease = {
                val reader = it.getChildAt(0) as? BookView
                it.removeAllViews()
                reader?.release()
            }, update = { (it.getChildAt(0) as? BookView)?.appearance(css, look.size) })
            if (page?.ready != true) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (page?.end == true && book.parts.size > 1) {
                Surface(Modifier.align(Alignment.BottomCenter).padding(8.dp), shape = MaterialTheme.shapes.extraLarge, tonalElevation = 4.dp) {
                    Row {
                        if (page.place.part > 0) Tool(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.read_previous)) { page.turn(-1) }
                        if (page.place.part < book.parts.lastIndex) Tool(Icons.AutoMirrored.Outlined.ArrowForward, stringResource(R.string.read_next)) { page.turn(1) }
                    }
                }
            }
        }
    }
    if (contents && page != null) ContentsSheet(
        marks.all.map { mark ->
            val to = Place.restore(mark.place, book.parts.size)
            Line(mark.title, 0, null) { page.go(book.parts[to.part].address, to.fraction) } to { marks.remove(mark) }
        },
        book.chapters.map { Line(it.title, it.depth, null) { page.go(it.address) } }, outline.chapter(page.address)) { contents = false }
    if (appearance) AppearanceSheet(look, { appearance = false }) { appearance = false; apply(it) }
    outside?.let { BrowserQuestion(model, it) { outside = null } }
    image?.let { Picture(book, title, it) { image = null } }
}

@Composable
private fun BrowserQuestion(model: ArchiverModel, url: String, close: () -> Unit) {
    val context = LocalContext.current
    val noBrowser = stringResource(R.string.read_no_browser)
    AlertDialog(onDismissRequest = close,
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.read_browser), style = MaterialTheme.typography.titleLarge)
                SelectionContainer { Text(url) }
            }
        },
        confirmButton = { TextButton({
            close()
            try { context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()).addCategory(Intent.CATEGORY_BROWSABLE)) }
            catch (_: ActivityNotFoundException) { model.message = noBrowser }
        }) { Text(stringResource(R.string.open)) } },
        dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun Picture(book: Book, title: String, path: String, close: () -> Unit) {
    val picture by produceState<Result<ImageBitmap>?>(null, path) {
        readSafely({ value = Result.failure(Exception()) }) {
            val data = book.file(path)?.takeIf { it.first.startsWith("image/") }?.second
            val bitmap = data?.let { withContext(Dispatchers.IO) { Preview.picture(ImageDecoder.createSource(ByteBuffer.wrap(it))) } }
            value = if (bitmap == null) Result.failure(Exception()) else Result.success(bitmap)
        }
    }
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding(), Alignment.Center) {
            val bitmap = picture?.getOrNull()
            when {
                bitmap != null -> Zoomable(bitmap, title, 0, true, close, {}) {}
                picture != null -> Text(stringResource(R.string.no_picture), color = Color.White)
                else -> CircularProgressIndicator()
            }
            IconButton(close, Modifier.align(Alignment.TopStart)) { Icon(Icons.Outlined.Close, stringResource(R.string.back), tint = Color.White) }
        }
    }
}
