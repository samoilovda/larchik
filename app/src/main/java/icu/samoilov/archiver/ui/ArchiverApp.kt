package icu.samoilov.archiver.ui

import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.R
import icu.samoilov.archiver.Reading
import icu.samoilov.archiver.Sound
import icu.samoilov.archiver.Playback
import icu.samoilov.archiver.handleBack

/** Longer than a folder usually takes to read, and too short for the finger to feel. */
internal const val HOLD = 150L

@Composable
fun ArchiverApp(model: ArchiverModel, askAccess: () -> Unit, leave: () -> Unit) {
    LarchikTheme {
        val snackbar = remember { SnackbarHostState() }
        val window = LocalWindowInfo.current.containerSize
        val wide = with(LocalDensity.current) { window.width.toDp() >= 700.dp } && model.folders.hasAccess && !model.choosing && model.inside == null
        val both = wide && model.two
        LaunchedEffect(model.message) { model.message?.let { snackbar.showSnackbar(it); model.message = null } }
        val host = @Composable { SnackbarHost(snackbar) }
        val inside = model.inside
        val archive = model.archive
        val folder = model.folder
        val picker = model.picker
        val result = model.result
        val viewing = model.viewing
        val compare = model.comparison
        val sums = model.sums
        val book = model.documents.book
        Camera(model)
        val tool = model.tools.front
        // What was on screen stays there until the next folder is read: an empty screen in between would blink.
        var home by remember(model.active) { mutableStateOf(model.active.start) }
        if (folder == null || model.page.files != null) SideEffect { home = model.active.start }
        val bottom = remember { mutableIntStateOf(0) }
        val keys = remember { Keys() }
        val screen = when {
            book != null -> Screen.Editor
            model.painting != null -> Screen.Blocked
            tool != null || model.about || picker != null || model.choosing -> Screen.Blocked
            viewing is ArchiverModel.Pictures -> Screen.Pictures
            viewing is ArchiverModel.Document -> if (viewing.searching) Screen.Blocked else Screen.Pdf
            viewing is Playback -> Screen.Player
            viewing is Reading -> Screen.Reading
            viewing is ArchiverModel.Page -> Screen.Text
            result != null || compare != null || sums != null -> Screen.Blocked
            archive != null -> Screen.Archive
            inside != null -> Screen.Hits
            model.actions.trash != null || !model.folders.hasAccess -> Screen.Blocked
            folder == null -> Screen.Recent
            else -> Screen.Files
        }
        val back = {
            when {
                model.busy == null -> {
                    val visit = model.painting == null && model.showing.visiting != null && model.showing.visiting === model.viewing && model.documents.book == null
                    model.back(both)
                    if (visit && model.viewing == null) leave()
                }
                !model.canGoBack -> leave()
                model.busy == R.string.opening -> model.cancel()
            }
        }
        val ready = folder == null || model.page.files != null || slow(folder, HOLD)
        val spot = spot(model, both, ready)
        // Dropping a choice, a search or a question stays on the same screen.
        val moves = model.busy == null && tool == null && (picker == null || picker.folder == model.root) && (viewing != null && model.painting == null && book == null || model.painting?.changed == false ||
            !both && model.painting == null && book == null && (!model.active.picking || model.choosing) && archive?.finding == null && model.active.search == null && model.active.revision == null)
        CompositionLocalProvider(LocalBottomHeight provides bottom, LocalKeys provides keys) {
            val lists = screen == Screen.Files || screen == Screen.Recent || screen == Screen.Archive || screen == Screen.Hits
            val sound = lists && (Sound.player?.view?.let { it.folder == null && !it.video } == true || screen == Screen.Recent && Sound.last != null && Sound.player == null)
            Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxWidth().then(if (sound) Modifier.consumeWindowInsets(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom)) else Modifier)
                .keyboard(model, keys, model.panels.visible(both).size == 2, screen)) {
                Stage(spot, handleBack(model.canGoBack, model.busy != null, Build.VERSION.SDK_INT), moves, back = back) {
                when {
                    book != null -> key(book) { DocumentEditor(model, book) }
                    model.painting != null -> model.painting?.let { key(it) { PaintScreen(model, it, host) } }
                    model.about -> AboutScreen(model.actions::copy) { model.about = false }
                    picker != null -> PickerScreen(model, picker, host)
                    tool != null -> ToolScreen(model, tool, host)
                    viewing is ArchiverModel.Pictures -> key(viewing) { PicturesScreen(model, viewing, host) }
                    viewing is ArchiverModel.Document -> key(viewing) { DocumentScreen(model, viewing, host) }
                    viewing is Playback -> key(viewing) { PlayerScreen(model, viewing, host) }
                    viewing is Reading -> key(viewing) { ReadingScreen(model, viewing, host) }
                    viewing is ArchiverModel.Page -> PageScreen(model, viewing, host)
                    sums != null -> SumsScreen(model, sums, host)
                    compare != null -> CompareScreen(model, compare, host)
                    // One archive needs no access to all the files: it is read from a copy and goes to Downloads.
                    !model.folders.hasAccess && result == null && archive == null && folder == null -> Access(askAccess, model.showing::openUri) { model.receive(it, compress = true) }
                    result != null -> ResultScreen(model, result, host)
                    archive == null && inside != null -> InsideScreen(model, inside, host)
                    archive == null && folder != null && model.actions.trash != null -> TrashScreen(model, host)
                    !both && archive == null && (folder == null || home && model.selected.isEmpty() && model.page.files == null && !slow(folder, HOLD)) -> HomeScreen(model, host, wide)
                    else -> Browser(model, host, wide)
                }
                }
                TurnButton()
            }
            LinkBar(model)
            if (sound) SoundBar(model, screen == Screen.Recent)
            }
            model.lighter?.let { LighterDialog(model, it) }
            model.rescue.protecting?.let { ProtectDialog(model, it) }
            SafeDialogs(model)
            LinkDialogs(model)
            Draft(model)
            Dialogs(model)
            FileDialogs(model)
        }
    }
}

/** @param ready the folder is read: until then the one before it is still on the screen */
@Composable
private fun spot(model: ArchiverModel, both: Boolean, ready: Boolean): Spot {
    val viewing = model.viewing
    val archive = model.archive
    val folder = model.folder
    val next = when {
        model.documents.book != null -> Spot(model.documents.book!!, 2000)
        model.painting != null -> Spot(model.painting!!, 2000)
        model.about -> Spot("about", 1500)
        model.picker != null -> Spot("picker", 1500)
        model.tools.front != null -> Spot("tool", 1500)
        // Back from what another app has sent leads to that app.
        viewing != null -> Spot(viewing, 1000, if (viewing === model.showing.visiting) Unit else null, web = viewing is Reading, still = viewing is Playback && viewing.video)
        model.sums != null -> Spot("sums", 900)
        model.comparison != null -> Spot("compare", 900)
        model.result != null -> Spot("result", 800)
        archive != null && !both -> {
            val outer = generateSequence(archive) { it.outer }.count()
            val path = archive.path
            Spot("${archive.source}|$path", 100 * outer + if (path.isEmpty()) 0 else 1 + path.count { it == '/' },
                if (path.isEmpty()) null else "${archive.source}|${path.substringBeforeLast('/', "")}", frame = true)
        }
        model.inside != null -> Spot("inside", 90)
        model.actions.trash != null -> Spot("trash", 90)
        both -> Spot("both", 0, frame = true)
        folder == null -> Spot("home", 0)
        else -> Spot(folder, 1 + folder.path.count { it == '/' }, model.folders.up(folder) ?: "home", frame = true)
    }
    val last = remember { arrayOf(next) }
    if (ready || next.key != folder) last[0] = next
    return last[0]
}

@Composable
private fun Access(ask: () -> Unit, open: (Uri) -> Unit, compress: (List<Uri>) -> Unit) = Surface(Modifier.fillMaxSize()) {
    val choose = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) open(it) }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { if (it.isNotEmpty()) compress(it) }
    Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically)) {
        Mark()
        Text(stringResource(R.string.access_title), style = MaterialTheme.typography.headlineMedium)
        Text(stringResource(R.string.access_text))
        Button(ask, Modifier.fillMaxWidth()) { Text(stringResource(R.string.access_button)) }
        OutlinedButton({ choose.launch(arrayOf("*/*")) }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.open_one)) }
        OutlinedButton({ files.launch(arrayOf("*/*")) }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.choose_compress)) }
        Text(stringResource(R.string.open_one_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
