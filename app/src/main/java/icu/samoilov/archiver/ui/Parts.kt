@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)

package icu.samoilov.archiver.ui

import icu.samoilov.archiver.Revision
import androidx.compose.ui.text.style.TextDecoration

import android.content.Context
import android.text.format.DateUtils
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.Sort
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.border
import icu.samoilov.archiver.Layout
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.R
import icu.samoilov.archiver.Preview
import icu.samoilov.archiver.Storage
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** With large text two things side by side do not fit any more. */
@Composable
fun largeText() = LocalConfiguration.current.fontScale >= 1.3f

internal val LocalBarHeight = compositionLocalOf { 56.dp }
/** How much of the screen the buttons at the bottom take, in pixels. */
internal val LocalBottomHeight = staticCompositionLocalOf { mutableIntStateOf(0) }

@Composable
fun Bar(title: String, back: (() -> Unit)?, above: List<Step> = emptyList(), actions: @Composable RowScope.() -> Unit = {}) = TopAppBar(
    expandedHeight = maxOf(LocalBarHeight.current, with(LocalDensity.current) { 22.sp.toDp() * 2 }),
    title = {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (above.isNotEmpty()) Crumbs(above, Modifier.weight(1f, fill = false))
            BoxWithConstraints {
                val style = LocalTextStyle.current
                val wide = rememberTextMeasurer().measure(title, style, maxLines = 1).size.width > constraints.maxWidth
                Text(title, maxLines = 2, style = if (wide) style.copy(fontSize = 18.sp, lineHeight = 22.sp) else style, overflow = TextOverflow.Ellipsis)
            }
        }
    },
    navigationIcon = { if (back != null) BackButton(back) },
    actions = actions,
)

@Composable
internal fun Tool(icon: ImageVector, label: String, modifier: Modifier = Modifier, checked: Boolean? = null, tonal: Boolean = false, act: () -> Unit) {
    TooltipBox(TooltipDefaults.rememberTooltipPositionProvider(), { PlainTooltip { Text(label) } }, rememberTooltipState(), modifier) {
        when {
            checked != null -> IconToggleButton(checked, { act() }) { Icon(icon, label) }
            tonal -> FilledTonalIconButton(act, Modifier.size(56.dp)) { Icon(icon, label) }
            else -> IconButton(act) { Icon(icon, label) }
        }
    }
}

@Composable
fun BackButton(back: () -> Unit) = Tool(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.back), act = back)

/** Takes the place of the title while something is picked. */
@Composable
fun PickedBar(model: ArchiverModel, all: List<String>, extra: @Composable MoreScope.() -> Unit = {}, actions: @Composable RowScope.() -> Unit = {}) = TopAppBar(
    expandedHeight = LocalBarHeight.current,
    title = {
        val count = model.selected.size
        val label = stringResource(R.string.picked, count)
        BoxWithConstraints {
            val short = maxWidth < with(LocalDensity.current) { 110.sp.toDp() }
            Text(if (short) count.toString() else label, Modifier.clearAndSetSemantics { contentDescription = label },
                maxLines = 1, autoSize = TextAutoSize.StepBased(10.sp, 22.sp))
        }
    },
    navigationIcon = { Tool(Icons.Outlined.Close, stringResource(R.string.drop_picked), act = model::dropPicked) },
    actions = {
        actions()
        Tool(Icons.Outlined.SelectAll, if (model.archive == null && model.actions.search != null) stringResource(R.string.pick_found, all.size) else stringResource(R.string.pick_all)) { model.pick(all) }
        More {
            item(R.string.invert, Icons.Outlined.FlipToBack) { model.invert(all) }
            extra()
        }
    },
)

/** Shortcuts at the top of the storage, one line for all of them. */
@Composable
fun QuickFolders(model: ArchiverModel, go: (File) -> Unit) = Row(
    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp),
) {
    val shape = RoundedCornerShape(8.dp)
    for ((folder, name) in model.folders.quick) key(folder) {
        val pinned = folder in model.folders.pins
        val missing = folder in model.folders.unavailable
        var menu by remember { mutableStateOf(false) }
        Box {
            Row(Modifier.clip(shape).combinedClickable(
                onLongClick = if (pinned) ({ menu = true }) else null,
                onLongClickLabel = if (pinned) stringResource(R.string.unpin) else null,
            ) {
                model.folders.openQuick(folder, go)
            }.heightIn(min = 48.dp).padding(vertical = 5.dp).alpha(if (missing) 0.45f else 1f)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape).padding(12.dp, 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (pinned) Icon(Icons.Outlined.PushPin, null, Modifier.size(16.dp))
                Text(name, style = MaterialTheme.typography.labelLarge, maxLines = 1)
            }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem({ Text(stringResource(R.string.unpin)) }, { menu = false; model.folders.pin(folder) })
            }
        }
    }
}

/** The order stays for every list and for the next start. */
@Composable
fun OrderButton(order: ArchiverModel.Order, change: (ArchiverModel.Order) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Tool(Icons.AutoMirrored.Outlined.Sort, stringResource(R.string.order)) { open = true }
        DropdownMenu(open, { open = false }) {
            for (value in ArchiverModel.Order.entries) DropdownMenuItem(
                { Text(stringResource(when (value) {
                    ArchiverModel.Order.Name -> R.string.by_name; ArchiverModel.Order.NameBack -> R.string.by_name_back
                    ArchiverModel.Order.Date -> R.string.by_date; ArchiverModel.Order.DateBack -> R.string.by_date_back
                    ArchiverModel.Order.Size -> R.string.by_size; ArchiverModel.Order.SizeBack -> R.string.by_size_back
                })) }, { open = false; change(value) }, Modifier.semantics { selected = value == order },
                trailingIcon = { if (value == order) Icon(Icons.Outlined.Check, null) },
            )
        }
    }
}

internal fun ArchiverModel.nextLayout() = when (folders.views.next(folders.viewFolder).at(folders.viewFolder)) {
    Layout.List -> R.string.simple_list to Icons.Outlined.ViewHeadline
    Layout.Details -> R.string.detailed to Icons.Outlined.ViewAgenda
    Layout.Grid -> R.string.grid to Icons.Outlined.GridView
}

@Composable
fun ViewButton(model: ArchiverModel) {
    val (label, icon) = model.nextLayout()
    Tool(icon, stringResource(label), act = model.folders::nextView)
}

/** What stays under the thumb: one main action, the rest around it. */
@Composable
fun Bottom(content: @Composable ColumnScope.() -> Unit) = Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
    val height = LocalBottomHeight.current
    DisposableEffect(height) { onDispose { height.intValue = 0 } }
    val limit = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() / 2 }
    Column(Modifier.fillMaxWidth().onSizeChanged { height.intValue = it.height }) {
        HorizontalDivider()
        Column(Modifier.fillMaxWidth().navigationBarsPadding().heightIn(max = limit).verticalScroll(rememberScrollState()).padding(16.dp, 8.dp),
            Arrangement.spacedBy(if (largeText()) 8.dp else 0.dp), content = content)
    }
}

/** Two buttons in a row, or one under the other when the text is large. The main one is by the thumb. */
@Composable
fun Buttons(other: @Composable (Modifier) -> Unit, main: @Composable (Modifier) -> Unit) =
    if (largeText()) { main(Modifier.fillMaxWidth()); other(Modifier.fillMaxWidth()) }
    else Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp)) { other(Modifier.weight(1f)); main(Modifier.weight(1f)) }

/** @property beside what a long press on the name offers, null where there is nothing beside */
class Step(val name: String, val beside: Beside? = null, val go: () -> Unit)
class Beside(val folder: File, val hidden: Boolean, val copy: (File) -> Unit, val open: (File) -> Unit)

/** The folders above this one, each a way back to it. */
@Composable
fun Crumbs(above: List<Step>, modifier: Modifier = Modifier, current: String? = null, here: Beside? = null) {
    val scroll = rememberScrollState()
    LaunchedEffect(above.size, current, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
    Row(modifier.horizontalScroll(scroll).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        above.forEach { step ->
            Held(step.beside) { hold -> Text(
                step.name, Modifier.clip(RoundedCornerShape(8.dp)).combinedClickable(role = Role.Button, onLongClickLabel = hold?.let { stringResource(R.string.beside) }, onLongClick = hold, onClick = step.go).heightIn(min = 48.dp).wrapContentHeight().padding(horizontal = 8.dp),
                color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium, maxLines = 1,
            ) }
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(16.dp), MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (current != null) Held(here) { hold -> Text(current, (if (hold == null) Modifier else Modifier.clip(RoundedCornerShape(8.dp)).combinedClickable(onLongClickLabel = stringResource(R.string.beside), onLongClick = hold, onClick = hold)).heightIn(min = 48.dp).wrapContentHeight().padding(horizontal = 8.dp),
            color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium, maxLines = 1) }
    }
}

/** A name with a menu of its own: the folders that lie beside it, and its path. */
@Composable
private fun Held(beside: Beside?, name: @Composable (hold: (() -> Unit)?) -> Unit) {
    var open by remember(beside?.folder) { mutableStateOf(false) }
    Box {
        name(beside?.let { { open = true } })
        if (beside != null && open) {
            val folders by produceState<List<File>?>(null) { value = withContext(Dispatchers.IO) { Storage.beside(beside.folder, beside.hidden) } }
            DropdownMenu(true, { open = false }) {
                DropdownMenuItem({ Text(stringResource(R.string.copy_path)) }, { open = false; beside.copy(beside.folder) }, leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) })
                val found = folders.orEmpty()
                if (found.size > 1) HorizontalDivider()
                if (found.size > 1) for (folder in found) DropdownMenuItem({ Text(folder.name, maxLines = 1, overflow = TextOverflow.MiddleEllipsis) }, { open = false; if (folder != beside.folder) beside.open(folder) },
                    leadingIcon = { Icon(if (folder == beside.folder) Icons.Outlined.Check else Icons.Outlined.Folder, null) })
            }
        }
    }
}

/**
 * One file or folder.
 * @param size stands to the right, so sizes are easy to compare
 * @param picked null while nothing is being picked
 * @param onPick a tap on the picture or a long press anywhere, null where there is nothing to pick for
 * @param picture stands for the tile
 */
@Composable
fun FileRow(
    name: String, folder: Boolean, details: String, modifier: Modifier = Modifier, size: String = "", locked: Boolean = false, detailed: Boolean = false,
    picked: Boolean? = null, card: Boolean = false, change: Revision.State? = null, onPick: (() -> Unit)? = null, onHold: (() -> Unit)? = onPick, picture: (@Composable () -> Unit)? = null, onClick: () -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val colors = MaterialTheme.colorScheme
    Column(modifier.background(if (picked == true) colors.secondaryContainer else colors.background)
        .background(colors.onSurface.copy(alpha = if (hovered) 0.09f else 0f))
        .combinedClickable(interactionSource = source, onLongClick = onHold, onClick = onClick).semantics { if (picked != null) selected = picked }) {
        val compact = LocalCompact.current
        val large = largeText()
        val mono = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 12.sp, letterSpacing = 0.sp)
        val faint = MaterialTheme.colorScheme.onSurfaceVariant
        Row(Modifier.fillMaxWidth().heightIn(min = if (detailed || compact) 48.dp else 60.dp).padding(end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            val choose = stringResource(R.string.choose, name)
            val pick = when {
                onPick == null -> Modifier
                picked != null -> Modifier.toggleable(picked, role = Role.Checkbox) { onPick() }
                else -> Modifier.clickable(role = Role.Checkbox, onClick = onPick)
            }.then(if (onPick == null) Modifier else Modifier.semantics { contentDescription = choose })
            Box(Modifier.width(if (detailed) 48.dp else 68.dp).heightIn(min = if (detailed || compact) 48.dp else 60.dp).then(pick), Alignment.Center) {
                if (picked != null) Checkbox(picked, null) else if (picture != null) picture() else Tile(name, folder, locked, small = detailed, card)
            }
            Column(Modifier.weight(1f).padding(vertical = if (detailed || compact) 4.dp else 8.dp)) {
                when (change) {
                    Revision.State.New -> Text(stringResource(R.string.entry_new), color = colors.primary, style = MaterialTheme.typography.labelMedium)
                    Revision.State.Replaced -> Text(stringResource(R.string.entry_replaced), color = colors.tertiary, style = MaterialTheme.typography.labelMedium)
                    Revision.State.Removed -> Text(stringResource(R.string.entry_removed), color = colors.error, style = MaterialTheme.typography.labelMedium)
                    else -> Unit
                }
                Text(name, textDecoration = if (change == Revision.State.Removed) TextDecoration.LineThrough else null, style = if (detailed) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge, maxLines = if ((detailed || compact) && !large) 1 else 3, overflow = TextOverflow.MiddleEllipsis)
                val under = listOf(if (large) size else "", details).filter { it.isNotEmpty() }.joinToString(" · ")
                if (under.isNotEmpty()) Text(under, maxLines = if (compact && !large) 1 else Int.MAX_VALUE, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = faint)
            }
            if (size.isNotEmpty() && !large) Text(size, Modifier.padding(start = 12.dp), style = mono, color = faint, maxLines = 1)
        }
        HorizontalDivider(Modifier.padding(start = if (detailed) 48.dp else 68.dp))
    }
}

/** What the file is, at a glance: its extension in a square, or a picture where there is none. */
@Composable
fun Tile(name: String, folder: Boolean, locked: Boolean, small: Boolean, card: Boolean) {
    val archive = !folder && icu.samoilov.archiver.Storage.isArchive(name)
    val colors = MaterialTheme.colorScheme
    val (paper, ink) = when {
        folder -> folderColors()
        archive -> colors.primaryContainer to colors.onPrimaryContainer
        Preview.isViewable(name) -> colors.tertiaryContainer to colors.onTertiaryContainer
        else -> colors.surfaceVariant to colors.onSurfaceVariant
    }
    val kind = name.substringAfterLast('.', "").takeIf { !folder && it.length in 1..4 && it.all(Char::isLetterOrDigit) }
    val lockedText = stringResource(R.string.locked)
    Box(if (locked) Modifier.semantics { contentDescription = lockedText } else Modifier) {
        Box(Modifier.size(if (small) 28.dp else 40.dp).background(paper, RoundedCornerShape(if (small) 6.dp else 8.dp)), Alignment.Center) {
            if (kind == null) Icon(if (card) Icons.Outlined.SdCard else if (folder) Icons.Outlined.Folder else Icons.AutoMirrored.Outlined.InsertDriveFile, null, Modifier.size(if (small) 18.dp else 22.dp), ink)
            // A picture made of letters: it does not grow with the text, and the name says the same.
            else Text(
                kind.uppercase(), Modifier.clearAndSetSemantics {}, ink, maxLines = 1, softWrap = false,
                fontSize = with(androidx.compose.ui.platform.LocalDensity.current) { (if (small) 9.dp else 12.dp).toSp() }, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, letterSpacing = 0.sp, lineHeight = 1.em,
            )
        }
        if (locked) Icon(
            Icons.Outlined.Lock, null, Modifier.align(Alignment.BottomEnd).offset(4.dp, 4.dp).size(if (small) 14.dp else 18.dp).background(colors.background, RoundedCornerShape(50)).padding(2.dp), colors.primary,
        )
    }
}

/** A quick read should leave no trace on screen. */
@Composable
internal fun slow(request: Any?, after: Long = 300) = key(request) {
    val elapsed by produceState(false) { delay(after); value = true }
    elapsed
}

@Composable
internal fun SlowRead(request: Any?, content: @Composable () -> Unit = { LinearProgressIndicator(Modifier.fillMaxWidth()) }) {
    if (slow(request)) content()
}

/** Leave at least one row for the files when the controls wrap. */
@Composable
internal fun ListTools(content: @Composable ColumnScope.() -> Unit) = BoxWithConstraints(Modifier.fillMaxWidth()) {
    Column(Modifier.fillMaxWidth().heightIn(max = (maxHeight - 56.dp).coerceAtLeast(0.dp)).verticalScroll(rememberScrollState()), content = content)
}

/** One line above a detailed list that sums it up. */
@Composable
fun Summary(text: String) = Text(
    text, Modifier.fillMaxWidth().padding(16.dp, 4.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
    style = MaterialTheme.typography.bodySmall,
)

@Composable
fun Nothing(text: String, modifier: Modifier) = Box(modifier.fillMaxSize().padding(32.dp), Alignment.Center) {
    Text(text, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** The chest from the icon, where a screen would otherwise be only words. */
@Composable
fun Mark() = Icon(painterResource(R.drawable.ic_mark), null, Modifier.size(96.dp), androidx.compose.ui.graphics.Color.Unspecified)

fun size(context: Context, bytes: Long): String = Storage.size(context, bytes)
/** 1.2 of 3.4 GB */
@Composable
fun moved(done: Long, total: Long): String = stringResource(R.string.size_of, Storage.inUnitOf(done, total), size(LocalContext.current, total))
@Composable
fun exactSize(value: Long) = Storage.size(LocalContext.current, value, exact = true)

fun date(context: Context, time: Long): String =
    if (DateUtils.isToday(time)) DateUtils.formatDateTime(context, time, DateUtils.FORMAT_SHOW_TIME)
    else DateUtils.formatDateTime(context, time, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)

private val exact = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
fun exactDate(time: Long): String = exact.format(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()))

/** Download/Письма, and the plain words for the storage itself. */
@Composable
fun place(folder: File): String {
    val context = LocalContext.current
    val name by produceState(folder.name, folder, context) { value = withContext(Dispatchers.IO) { Storage.place(context, folder) } }
    return name
}
