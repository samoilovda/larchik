package icu.samoilov.archiver.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.R

@Composable
fun ArchiverApp(model: ArchiverModel, askAccess: () -> Unit, leave: () -> Unit) {
    LarchikTheme {
        val snackbar = remember { SnackbarHostState() }
        LaunchedEffect(model.message) { model.message?.let { snackbar.showSnackbar(it); model.message = null } }
        BackHandler { if (!model.back()) leave() }

        val host = @Composable { SnackbarHost(snackbar) }
        val inside = model.inside
        val archive = model.archive
        val folder = model.folder
        val picker = model.picker
        val result = model.result
        val viewing = model.viewing
        when {
            model.about -> AboutScreen { model.about = false }
            picker != null -> PickerScreen(model, picker, host)
            viewing is ArchiverModel.Pictures -> PicturesScreen(model, viewing, host)
            viewing is ArchiverModel.Document -> DocumentScreen(model, viewing, host)
            viewing is ArchiverModel.Page -> PageScreen(model, viewing, host)
            // One archive needs no access to all the files: it is read from a copy and goes to Downloads.
            !model.hasAccess && result == null && archive == null && folder == null -> Access(askAccess, model::openUri)
            result != null -> ResultScreen(model, result, host)
            archive != null -> ArchiveScreen(model, archive, host)
            inside != null -> InsideScreen(model, inside, host)
            folder != null && model.actions.trash != null -> TrashScreen(model, host)
            folder != null -> FilesScreen(model, folder, host)
            else -> HomeScreen(model, host)
        }
        Dialogs(model)
        FileDialogs(model)
    }
}

@Composable
private fun Access(ask: () -> Unit, open: (Uri) -> Unit) = Surface(Modifier.fillMaxSize()) {
    val choose = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) open(it) }
    Column(Modifier.safeDrawingPadding().padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically)) {
        Mark()
        Text(stringResource(R.string.access_title), style = MaterialTheme.typography.headlineMedium)
        Text(stringResource(R.string.access_text))
        Button(ask, Modifier.fillMaxWidth()) { Text(stringResource(R.string.access_button)) }
        OutlinedButton({ choose.launch(arrayOf("*/*")) }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.open_one)) }
        Text(stringResource(R.string.open_one_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
