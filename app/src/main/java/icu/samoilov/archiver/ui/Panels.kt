package icu.samoilov.archiver.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.Panel
import icu.samoilov.archiver.R
import icu.samoilov.archiver.Transfer
import icu.samoilov.archiver.destination

internal val LocalCompact = compositionLocalOf { false }

@Composable
internal fun Browser(model: ArchiverModel, snackbar: @Composable () -> Unit, wide: Boolean) {
    val window = LocalWindowInfo.current.containerSize
    val both = wide && model.two
    val compact = wide && with(LocalDensity.current) { window.height.toDp() < 500.dp }
    val active = model.active
    val open = active.archive
    val panels = model.panels.visible(both)
    if (both && panels.size == 1) {
        if (model.busy == null) LaunchedEffect(active) { model.showOther() }
        HomeScreen(model, snackbar, wide)
        return
    }

    val rows = panels.associateWith { panel ->
        key(panel) { panel.archive?.let { archiveRows(model, it) } }
    }
    val switch = @Composable {
        if (both && active.selected.isNotEmpty() && model.actions.carried == null) {
            val transfer = remember(active, active.selected, active.archive) { Transfer(active, active.selected) }
            model.panels.other.destination(transfer)?.let { into ->
                val right = active === model.panels.both.first()
                if (open != null) Across(R.string.extract_all, R.string.extract_other, right) { model.unpackInto(transfer, into) }
                else {
                    Across(R.string.copy, R.string.copy_other, right) { model.actions.put(transfer.files, into, true, active) }
                    Across(R.string.move, R.string.move_other, right) { model.actions.put(transfer.files, into, false, active) }
                }
            }
        }
        if (wide && !(both && compact && active.selected.isEmpty())) PanelButton(model)
    }
    // Two panes need no title: their paths say it, and the buttons stand next to the one they are for.
    val frame: Frame = { title, above, tools -> if (both) Heads(model, tools) else Bar(title, { model.back() }, if (wide) above else emptyList(), tools) }
    CompositionLocalProvider(LocalCompact provides compact, LocalBarHeight provides if (both || compact) 48.dp else 56.dp) {
        Scaffold(
            modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
            topBar = { key(active) {
                when {
                    open != null -> ArchiveTop(model, open, rows.getValue(active)!!, both && compact, switch, frame)
                    active.start -> RecentTop(model, wide, both)
                    else -> FilesTop(model, both && compact, switch, frame)
                }
            } },
            bottomBar = { key(active) {
                when {
                    open != null -> ArchiveBottom(model, open, rows.getValue(active)!!)
                    active.start -> RecentBottom(model, wide, both)
                    else -> FilesBottom(model, wide)
                }
            } },
            snackbarHost = snackbar,
        ) { padding ->
            Row(Modifier.padding(padding).fillMaxSize()) {
                panels.forEachIndexed { index, panel ->
                    if (index > 0) VerticalDivider()
                    key(panel) {
                        val area = Modifier.weight(1f).fillMaxHeight().pointerInput(panel) {
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                model.activate(panel)
                            }
                        }
                        if (panel.start) RecentList(model, panel, area)
                        else DragArea(model, panel, area) { drag ->
                            Column(Modifier.fillMaxSize()) {
                                val listing = rows[panel]
                                if (listing == null) FileList(model, panel, !wide, drag)
                                else ArchiveList(model, panel, listing, !wide, drag)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PanelButton(model: ArchiverModel) = IconButton({ model.split(!model.two) }) {
    Icon(if (model.two) Icons.Outlined.CropSquare else Icons.Outlined.ViewColumn, stringResource(if (model.two) R.string.one_panel else R.string.two_panels))
}

@Composable
private fun Across(@androidx.annotation.StringRes label: Int, @androidx.annotation.StringRes description: Int, right: Boolean, act: () -> Unit) {
    val name = stringResource(description)
    TextButton(act) {
        Row(Modifier.clearAndSetSemantics { contentDescription = name }, verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(label), style = MaterialTheme.typography.labelMedium, maxLines = 1)
            Icon(if (right) Icons.AutoMirrored.Outlined.ArrowForward else Icons.AutoMirrored.Outlined.ArrowBack, null, Modifier.size(18.dp))
        }
    }
}

/** The line above the lists: a title, the folders above it, and the buttons. */
internal typealias Frame = @Composable (String, List<Pair<String, () -> Unit>>, @Composable RowScope.() -> Unit) -> Unit

@Composable
internal fun Heads(model: ArchiverModel, tools: @Composable RowScope.() -> Unit) = Surface(color = MaterialTheme.colorScheme.surfaceVariant) {
    Row(Modifier.statusBarsPadding().height(IntrinsicSize.Min)) {
        model.panels.both.forEachIndexed { index, panel ->
            if (index > 0) VerticalDivider()
            Path(model, panel, Modifier.weight(1f).fillMaxHeight(), tools)
        }
    }
}

/** What did not fit next to the path on a low screen. */
@Composable
internal fun MoreScope.rest(model: ArchiverModel) {
    item(R.string.detailed, if (model.detailed) Icons.Outlined.ViewAgenda else Icons.Outlined.ViewHeadline) { model.showDetails(!model.detailed) }
    item(R.string.one_panel, Icons.Outlined.CropSquare) { model.split(false) }
}

@Composable
private fun Path(model: ArchiverModel, panel: Panel, modifier: Modifier, tools: @Composable RowScope.() -> Unit) {
    val active = model.active === panel
    val folder = panel.folder
    val open = panel.archive
    val label = stringResource(R.string.active_panel)
    val colors = MaterialTheme.colorScheme
    Row(modifier.background(if (active) colors.primaryContainer else colors.surfaceVariant)
        .clickable { model.activate(panel) }.semantics { if (active) stateDescription = label }, verticalAlignment = Alignment.CenterVertically) {
        val parent = folder?.let(model::up)
        if (parent != null || open != null) IconButton({
            model.activate(panel)
            when {
                open == null -> parent?.let { model.browse(it) }
                open.path.isNotEmpty() -> model.goTo(open.path.substringBeforeLast('/', ""))
                open.outer != null -> model.goOut(open.outer)
                else -> { model.dropPicked(); model.find(null); model.back(split = true) }
            }
        }) {
            Icon(Icons.Outlined.ArrowUpward, stringResource(R.string.up_level))
        } else if (folder != null) BackButton { model.activate(panel); model.back(split = true) }
        else Spacer(Modifier.width(16.dp))
        val path = when {
            open != null -> (generateSequence(open) { it.outer }.toList().asReversed().map { it.source.name } + open.path).joinToString("/").trimEnd('/')
            folder != null -> place(folder)
            else -> stringResource(R.string.recent)
        }
        Text(path, Modifier.weight(1f).heightIn(min = 48.dp).wrapContentHeight(Alignment.CenterVertically),
            style = MaterialTheme.typography.titleSmall, fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
            maxLines = 1, overflow = TextOverflow.StartEllipsis)
        if (active) tools()
    }
}
