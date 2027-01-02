@file:OptIn(ExperimentalMaterial3Api::class)

package icu.samoilov.archiver.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import icu.samoilov.archiver.*
import icu.samoilov.archiver.R
import java.io.File

@Composable
internal fun ChooseScreen(model: Choosing, give: (List<File>) -> Unit, leave: () -> Unit, askAccess: () -> Unit) = LarchikTheme {
    if (!model.hasAccess) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp), Arrangement.spacedBy(16.dp, Alignment.CenterVertically)) {
                Mark()
                Text(stringResource(R.string.access_title), style = MaterialTheme.typography.headlineMedium)
                Text(stringResource(R.string.access_text))
                Button(askAccess, Modifier.fillMaxWidth()) { Text(stringResource(R.string.access_button)) }
                OutlinedButton(leave, Modifier.fillMaxWidth()) { Text(stringResource(R.string.cancel)) }
            }
        }
        return@LarchikTheme
    }
    val page = model.page
    val folder = page.folder
    val picked = model.picked
    BackHandler { if (!model.back()) leave() }
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(when {
                        picked.isNotEmpty() -> stringResource(R.string.picked, picked.size)
                        folder != null -> model.places.firstOrNull { it.folder == folder }?.name ?: folder.name
                        else -> stringResource(if (model.several) R.string.choose_several else R.string.choose_file)
                    }, maxLines = 1)
                },
                navigationIcon = { if (folder != null) BackButton { model.back() } },
                actions = { Tool(Icons.Outlined.Close, stringResource(R.string.cancel), act = leave) },
            )
        },
        bottomBar = {
            if (picked.isNotEmpty()) Bottom { Button({ give(picked) }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.choose_these, picked.size)) } }
        },
    ) { padding ->
        val rows = page.rows
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (folder == null) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(16.dp, 4.dp), Arrangement.spacedBy(8.dp)) {
                for (place in model.places) SuggestionChip({ model.open(place.folder) }, { Text(place.name) }, Modifier.heightIn(min = 48.dp))
            }
            if (rows == null) SlowRead(page) else key(folder) { ChooseList(model, folder, rows, give) }
        }
    }
}

@Composable
private fun ChooseList(model: Choosing, folder: File?, rows: List<Pair<File, FileInfo>>, give: (List<File>) -> Unit) {
    val context = LocalContext.current
    val picked = model.picked
    val visual = model.kinds.visual
    fun tap(file: File, info: FileInfo) = when {
        info.folder -> model.open(file)
        model.several && picked.isNotEmpty() -> model.toggle(file)
        else -> give(listOf(file))
    }
    LazyVerticalGrid(if (visual) GridCells.Adaptive(112.dp) else GridCells.Fixed(1), Modifier.fillMaxSize(), rememberLazyGridState(),
        horizontalArrangement = Arrangement.spacedBy(2.dp), verticalArrangement = Arrangement.spacedBy(if (visual) 2.dp else 0.dp)) {
        if (folder == null) item(span = { GridItemSpan(maxLineSpan) }) {
            Text(stringResource(R.string.latest_files), Modifier.padding(16.dp, 8.dp).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        }
        if (rows.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
            Text(stringResource(R.string.nothing_suits), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items(rows, key = { it.first.path }, span = { GridItemSpan(if (visual && !it.second.folder) 1 else maxLineSpan) }) { (file, info) ->
            val chosen = file in picked
            val hold = if (model.several && !info.folder) ({ model.toggle(file) }) else null
            if (visual && !info.folder) Shot(file, info, chosen, hold) { tap(file, info) }
            else {
                val media = Preview.isPicture(file.name) || movie(file.name)
                val from = listOfNotNull(file.parentFile?.name?.takeIf { folder == null }, date(context, info.modified)).joinToString(" · ")
                FileRow(file.name, info.folder, from, size = if (info.folder) "" else size(context, info.size),
                    picked = chosen.takeIf { hold != null && picked.isNotEmpty() }, onPick = hold,
                    picture = if (media && !info.folder) ({ Thumbnail(file, info.modified) }) else null) { tap(file, info) }
            }
        }
    }
}

@Composable
private fun Shot(file: File, info: FileInfo, chosen: Boolean, hold: (() -> Unit)?, tap: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(Modifier.aspectRatio(1f).background(colors.surfaceContainerLow).combinedClickable(onLongClick = hold, onClick = tap).semantics {
        contentDescription = file.name
        if (hold != null) selected = chosen
    }, Alignment.Center) {
        Thumbnail(file, info.modified, large = true)
        if (movie(file.name)) Icon(Icons.Outlined.PlayArrow, null, Modifier.align(Alignment.BottomStart).padding(5.dp).size(20.dp)
            .background(colors.scrim.copy(alpha = .65f), MaterialTheme.shapes.extraLarge), androidx.compose.ui.graphics.Color.White)
        if (chosen) {
            Box(Modifier.matchParentSize().border(3.dp, colors.primary))
            Icon(Icons.Outlined.Check, null, Modifier.align(Alignment.TopEnd).padding(5.dp).size(24.dp)
                .background(colors.primary, MaterialTheme.shapes.extraLarge).padding(2.dp), colors.onPrimary)
        }
    }
}
