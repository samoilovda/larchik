package icu.samoilov.archiver.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.zIndex
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.Panel
import icu.samoilov.archiver.R
import icu.samoilov.archiver.Transfer
import icu.samoilov.archiver.destination
import icu.samoilov.archiver.accepts

private val GAP = 16.dp
private val LEAST = 280.dp

/** What the person has chosen, as far as the narrower panel stays of use. */
internal fun fit(share: Float, width: Dp): Float {
    val least = (LEAST / (width - GAP)).coerceIn(0f, .5f)
    return share.coerceIn(least, 1 - least)
}
private fun portion(share: Float, width: Dp, index: Int) = fit(share, width).let { if (index == 0) it else 1 - it }

@Composable
private fun room(): Dp {
    val window = LocalWindowInfo.current.containerSize
    return with(LocalDensity.current) {
        val insets = WindowInsets.safeDrawing
        val direction = LocalLayoutDirection.current
        (window.width - insets.getLeft(this, direction) - insets.getRight(this, direction)).toDp()
    }
}

/** Between two panels: pulled, it makes one wider. It takes its place from the right one, where the handle of a long list is not. */
@Composable
private fun Border(model: ArchiverModel, width: Dp) {
    val label = stringResource(R.string.panel_width)
    val equal = stringResource(R.string.panels_equal)
    val density = LocalDensity.current
    val sign = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
    val room by rememberUpdatedState(width)
    var held by remember { mutableStateOf(false) }
    DisposableEffect(sign) {
        model.pull = { side -> model.share = fit(fit(model.share, room) + sign * side * .05f, room); model.keepShare() }
        onDispose { model.pull = null }
    }
    Box(Modifier.width(GAP).fillMaxHeight().zIndex(1f).semantics {
        contentDescription = label
        progressBarRangeInfo = ProgressBarRangeInfo(fit(model.share, room), 0f..1f)
        setProgress { model.share = fit(it, room); model.keepShare(); true }
        customActions = listOf(CustomAccessibilityAction(equal) { model.share = .5f; model.keepShare(); true })
    }, Alignment.Center) {
        VerticalDivider()
        Box(Modifier.size(if (held) 6.dp else 4.dp, 48.dp).background(if (held) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline, CircleShape))
        Box(Modifier.matchParentSize().wrapContentWidth(Alignment.Start, unbounded = true).width(20.dp)
            .pointerInput(Unit) { detectTapGestures(onDoubleTap = { model.share = .5f; model.keepShare() }) }
            .pointerInput(Unit) {
                detectHorizontalDragGestures({ held = true; model.share = fit(model.share, room) }, { held = false; model.keepShare() }, { held = false; model.keepShare() }) { change, by ->
                    change.consume()
                    model.share = fit(model.share + sign * by / with(density) { (room - GAP).toPx() }, room)
                }
            })
    }
}

internal val LocalCompact = compositionLocalOf { false }

@Composable
internal fun Browser(model: ArchiverModel, snackbar: @Composable () -> Unit, wide: Boolean) {
    val window = LocalWindowInfo.current.containerSize
    val both = wide && model.two
    val compact = with(LocalDensity.current) { window.height.toDp() < 500.dp }
    val active = model.active
    val open = active.archive
    val panels = if (model.adding != null) listOf(active) else model.panels.visible(both)
    if (both && panels.size == 1) {
        if (model.busy == null) LaunchedEffect(active) { model.folders.showOther() }
        if (active.start) { HomeScreen(model, snackbar, wide); return }
    }

    val rows = panels.associateWith { panel ->
        key(panel) { panel.archive?.let { archiveRows(model, it, panel.revision) } }
    }
    val width = room()
    // Six buttons would leave no room for the path in a narrow panel.
    val small = both && (width - GAP) * portion(model.share, width, model.panels.both.indexOf(active)) < 380.dp
    val tight = both && (compact || small) || !wide && (width < 360.dp || largeText())
    val extra: (@Composable MoreScope.() -> Unit)? = if (!tight) null else ({
        val (label, icon) = model.nextLayout()
        item(label, icon, model.folders::nextView)
        if (both) item(R.string.one_panel, Icons.Outlined.CropSquare) { model.split(false) }
    })
    val menu: @Composable MoreScope.() -> Unit = {
        if (both && model.adding == null && model.panels.canCompare) item(R.string.compare_panels, Icons.Outlined.CompareArrows, model::compare)
    }
    val switch = @Composable {
        if (both && active.selected.isNotEmpty() && model.actions.carried == null) {
            val transfer = remember(active, active.selected, active.archive) { Transfer(active, active.selected) }
            if (model.panels.other.accepts(transfer)) {
                val target = model.panels.other.archive!!
                Across(R.string.copy, R.string.copy_other, target.source.name, target.source.path + "/" + target.path,
                    144.dp, active === model.panels.both.first()) { model.across(transfer, true) }
            }
            model.panels.other.destination(transfer)?.let { target ->
                // Up to five icons and the selection count share the bar with the two buttons.
                val room = ((width - 400.dp) / 2).coerceIn(80.dp, 240.dp)
                val name = if (target == model.root) stringResource(R.string.storage) else model.folders.title(target)
                val right = active === model.panels.both.first()
                if (open != null) Across(R.string.extract_all, R.string.extract_other, name, target.path, room, right) { model.across(transfer, true) }
                else {
                    Across(R.string.copy, R.string.copy_other, name, target.path, room, right) { model.across(transfer, true) }
                    Across(R.string.move, R.string.move_other, name, target.path, room, right) { model.across(transfer, false) }
                }
            }
        }
        if (wide && !(both && (compact || small) && !active.picking)) PanelButton(model)
    }
    // Two panes need no title: their paths say it, and the buttons stand next to the one they are for.
    val frame: Frame = { title, above, tools -> if (both) Heads(model, tools = tools) else Bar(title, { model.back() }, if (wide) above else emptyList(), tools) }
    CompositionLocalProvider(LocalCompact provides compact, LocalBarHeight provides if (both || compact) 48.dp else 56.dp) {
        Scaffold(
            modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
            topBar = { key(active) { Column {
                when {
                    open != null -> ArchiveTop(model, open, rows.getValue(active)!!, extra, menu, switch, frame)
                    active.start -> RecentTop(model, wide, both)
                    else -> FilesTop(model, extra, menu, switch, frame)
                }
                if (both && active.picking) Heads(model, pathsOnly = true) {}
            } } },
            bottomBar = { key(active) {
                when {
                    open != null -> ArchiveBottom(model, open, rows.getValue(active)!!)
                    active.start -> RecentBottom(model, wide, both)
                    else -> FilesBottom(model, wide)
                }
            } },
            snackbarHost = snackbar,
        ) { padding ->
            Box(Modifier.padding(padding).fillMaxSize()) {
            Row(Modifier.fillMaxSize()) {
                panels.forEachIndexed { index, panel ->
                    if (index > 0) Border(model, width)
                    key(panel) {
                        val area = Modifier.weight(if (panels.size == 1) 1f else portion(model.share, width, index)).fillMaxHeight().pointerInput(panel) {
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                model.activate(panel)
                            }
                        }
                        if (panel.start) RecentList(model, panel, area)
                        else DragArea(model, panel, area) { drag ->
                            Column(Modifier.fillMaxSize()) {
                                val listing = rows[panel]
                                val crumbs = !wide || !both && panel.picking
                                if (listing == null) FileList(model, panel, crumbs, drag)
                                else ArchiveList(model, panel, listing, crumbs, drag)
                            }
                        }
                    }
                }
            }
            LinkDock(model, Modifier.align(Alignment.BottomCenter))
            }
        }
    }
}

@Composable
internal fun PanelButton(model: ArchiverModel) = Tool(if (model.two) Icons.Outlined.CropSquare else Icons.Outlined.ViewColumn,
    stringResource(if (model.two) R.string.one_panel else R.string.two_panels)) { model.split(!model.two) }

@Composable
private fun Across(@androidx.annotation.StringRes label: Int, @androidx.annotation.StringRes description: Int,
    folder: String, path: String, room: Dp, right: Boolean, act: () -> Unit) {
    val name = stringResource(description, path)
    val text = if (room >= with(LocalDensity.current) { 128.sp.toDp() }) stringResource(description, folder) else stringResource(label)
    TextButton(act, Modifier.widthIn(max = room)) {
        Row(Modifier.clearAndSetSemantics { contentDescription = name }, verticalAlignment = Alignment.CenterVertically) {
            Text(text, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelMedium, maxLines = 1,
                autoSize = TextAutoSize.StepBased(10.sp, 12.sp), overflow = TextOverflow.Ellipsis)
            Icon(if (right) Icons.AutoMirrored.Outlined.ArrowForward else Icons.AutoMirrored.Outlined.ArrowBack, null, Modifier.size(18.dp))
        }
    }
}

/** The line above the lists: a title, the folders above it, and the buttons. */
internal typealias Frame = @Composable (String, List<Pair<String, () -> Unit>>, @Composable RowScope.() -> Unit) -> Unit

@Composable
internal fun Heads(model: ArchiverModel, pathsOnly: Boolean = false, tools: @Composable RowScope.() -> Unit) = Surface(color = MaterialTheme.colorScheme.surfaceVariant) {
    val width = room()
    Row(if (pathsOnly) Modifier.height(36.dp) else Modifier.statusBarsPadding().height(IntrinsicSize.Min)) {
        model.panels.both.forEachIndexed { index, panel ->
            if (index > 0) Box(Modifier.width(GAP).fillMaxHeight(), Alignment.Center) { VerticalDivider() }
            Path(model, panel, Modifier.weight(portion(model.share, width, index)).fillMaxHeight(), pathsOnly, tools)
        }
    }
}

@Composable
private fun Path(model: ArchiverModel, panel: Panel, modifier: Modifier, pathsOnly: Boolean, tools: @Composable RowScope.() -> Unit) {
    val active = model.active === panel
    val folder = panel.folder
    val open = panel.archive
    val label = stringResource(R.string.active_panel)
    val colors = MaterialTheme.colorScheme
    val area = if (pathsOnly) Modifier.padding(horizontal = 12.dp) else Modifier.clickable { model.activate(panel) }
    Row(modifier.background(if (active) colors.primaryContainer else colors.surfaceVariant).then(area)
        .semantics { if (active) stateDescription = label }, verticalAlignment = Alignment.CenterVertically) {
        if (!pathsOnly) {
            val parent = folder?.let(model.folders::up)
            if (parent != null || open != null) Tool(Icons.Outlined.ArrowUpward, stringResource(R.string.up_level)) {
                model.activate(panel)
                model.upLevel(split = true)
            } else if (folder != null) BackButton { model.activate(panel); model.back(split = true) }
            else Spacer(Modifier.width(16.dp))
        }
        val path = when {
            open != null -> (generateSequence(open) { it.outer }.toList().asReversed().map { it.source.name } + open.path).joinToString("/").trimEnd('/')
            folder == model.root -> model.folders.title(model.root)
            folder != null -> place(folder)
            else -> stringResource(R.string.recent)
        }
        Text(path, Modifier.weight(1f).heightIn(min = if (pathsOnly) 36.dp else 48.dp).wrapContentHeight(Alignment.CenterVertically),
            style = if (pathsOnly) MaterialTheme.typography.bodySmall else MaterialTheme.typography.titleSmall, fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
            maxLines = 1, overflow = TextOverflow.StartEllipsis)
        if (active && !pathsOnly) tools()
    }
}
