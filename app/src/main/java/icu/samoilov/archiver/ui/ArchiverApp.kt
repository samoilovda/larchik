package icu.samoilov.archiver.ui

import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.R
import icu.samoilov.archiver.handleBack

/** Longer than a folder usually takes to read, and too short for the finger to feel. */
internal const val HOLD = 150L

@Composable
fun ArchiverApp(model: ArchiverModel, askAccess: () -> Unit, leave: () -> Unit) {
    LarchikTheme {
        val snackbar = remember { SnackbarHostState() }
        LaunchedEffect(model.message) { model.message?.let { snackbar.showSnackbar(it); model.message = null } }
        BackHandler(enabled = handleBack(model.canGoBack, model.busy != null, Build.VERSION.SDK_INT)) {
            when {
                model.busy == null -> model.back()
                !model.canGoBack -> leave()
                model.busy == R.string.opening -> model.cancel()
            }
        }

        val host = @Composable { SnackbarHost(snackbar) }
        val inside = model.inside
        val archive = model.archive
        val folder = model.folder
        val picker = model.picker
        val result = model.result
        val viewing = model.viewing
        val tool = model.tools.open
        // What was on screen stays there until the next folder is read: an empty screen in between would blink.
        var home by remember { mutableStateOf(folder == null) }
        if (folder == null || model.page.files != null) SideEffect { home = folder == null }
        val bottom = remember { mutableIntStateOf(0) }
        CompositionLocalProvider(LocalBottomHeight provides bottom) { Box(Modifier.fillMaxSize()) {
            when {
                model.about -> AboutScreen { model.about = false }
                picker != null -> PickerScreen(model, picker, host)
                tool != null -> ToolScreen(model, tool, host)
                viewing is ArchiverModel.Pictures -> PicturesScreen(model, viewing, host)
                viewing is ArchiverModel.Document -> DocumentScreen(model, viewing, host)
                viewing is ArchiverModel.Page -> PageScreen(model, viewing, host)
                // One archive needs no access to all the files: it is read from a copy and goes to Downloads.
                !model.hasAccess && result == null && archive == null && folder == null -> Access(askAccess, model::openUri) { model.receive(it, compress = true) }
                result != null -> ResultScreen(model, result, host)
                archive == null && inside != null -> InsideScreen(model, inside, host)
                archive == null && folder != null && model.actions.trash != null -> TrashScreen(model, host)
                archive == null && folder != null && home && model.page.files == null && !slow(folder, HOLD) -> HomeScreen(model, host)
                folder != null || archive != null -> Browser(model, host, archive)
                else -> HomeScreen(model, host)
            }
            TurnButton()
        } }
        Dialogs(model)
        FileDialogs(model)
    }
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
