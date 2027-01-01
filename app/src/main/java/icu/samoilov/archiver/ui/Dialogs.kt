@file:OptIn(ExperimentalMaterial3Api::class)

package icu.samoilov.archiver.ui

import android.os.SystemClock
import android.text.format.DateUtils
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Damaged files a list on screen still helps with. */
private const val PROBLEMS = 20

@Composable
fun Dialogs(model: ArchiverModel) {
    InstallDialogs(model)
    if (model.dropping) AlertDialog(
        onDismissRequest = { model.dropping = false },
        title = { Text(stringResource(R.string.drop_question)) },
        confirmButton = { TextButton(model.making::dropRevision) { Text(stringResource(R.string.drop_changes)) } },
        dismissButton = { TextButton({ model.dropping = false }) { Text(stringResource(R.string.cancel)) } },
    )
    // Out of the way while a folder is being chosen for the archive.
    if (model.picker == null) model.creating?.let { CreateDialog(model, it) }
    // The work waits for the password, and its late window would cover the question.
    if (model.askPassword == null) model.busy?.let { title ->
        val back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
        if (title != R.string.opening || slow(model.since)) AlertDialog(
            onDismissRequest = { if (!model.canGoBack) back?.onBackPressed() },
            properties = DialogProperties(dismissOnClickOutside = false),
            title = { Text(stringResource(title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val percent = model.percent
                    if (percent == 0) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else LinearProgressIndicator({ percent / 100f }, Modifier.fillMaxWidth())
                    val spent = SystemClock.elapsedRealtime() - model.since
                    val facts = listOfNotNull(
                        model.stage?.let { (at, all) -> stringResource(R.string.archive_of, at, all) }, if (percent > 0) "$percent%" else null,
                        model.moved?.let { (done, all) -> moved(done, all) },
                        // The first seconds promise anything.
                        if (percent in 2..99 && spent > 4000) stringResource(R.string.time_left, DateUtils.formatElapsedTime(spent * (100 - percent) / percent / 1000 + 1)) else null,
                    )
                    if (facts.isNotEmpty()) Text(facts.joinToString(" · "), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = { TextButton(model::cancel) { Text(stringResource(R.string.cancel)) } },
        ) else {
            // Keep the screen behind a quick open from taking a second tap.
            Spacer(Modifier.fillMaxSize().pointerInput(Unit) {
                awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } }
            })
        }
    }
    model.askPassword?.let { ask ->
        var text by remember(ask) { mutableStateOf("") }
        var shown by remember(ask) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { model.answerPassword(null) },
            title = { Text(stringResource(if (ask.wrong) R.string.password_wrong else R.string.password_needed)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                    Text(ask.archive)
                    if (ask.wrong) Text(stringResource(R.string.password_hint), style = MaterialTheme.typography.bodySmall)
                    PasswordField(text, stringResource(R.string.password), shown, { shown = !shown },
                        done = { if (text.isNotEmpty()) model.answerPassword(text) }) { text = it }
                }
            },
            confirmButton = { TextButton({ model.answerPassword(text) }, enabled = text.isNotEmpty()) { Text(stringResource(R.string.open)) } },
            dismissButton = { TextButton({ model.answerPassword(null) }) { Text(stringResource(if (ask.skip) R.string.skip else R.string.cancel)) } },
        )
    }
    model.gaps?.let { gaps ->
        AlertDialog(
            onDismissRequest = { model.gaps = null },
            title = { Text(stringResource(R.string.gaps_title)) },
            text = { Text(stringResource(R.string.gaps_text, model.extracting.listed(gaps.names))) },
            confirmButton = { TextButton({ model.gaps = null; gaps.again() }) { Text(stringResource(R.string.again)) } },
            dismissButton = { TextButton({ model.gaps = null; gaps.anyway() }) { Text(stringResource(R.string.open_anyway)) } },
        )
    }
    model.tested?.let { tested ->
        AlertDialog(
            onDismissRequest = { model.tested = null },
            icon = { if (tested.problems.isEmpty()) Icon(Icons.Outlined.CheckCircle, null, tint = MaterialTheme.colorScheme.tertiary) else Icon(Icons.Outlined.ErrorOutline, null, tint = MaterialTheme.colorScheme.primary) },
            title = { Text(stringResource(if (tested.problems.isNotEmpty()) R.string.not_sound else if (tested.unsure) R.string.readable else R.string.sound)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                    Text(tested.name)
                    if (tested.unsure) Text(stringResource(R.string.no_sums))
                    tested.problems.take(PROBLEMS).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                    if (tested.problems.size > PROBLEMS) Text(stringResource(R.string.more, tested.problems.size - PROBLEMS))
                }
            },
            confirmButton = { TextButton({ model.tested = null }) { Text(stringResource(R.string.ok)) } },
        )
    }
    model.renewal?.let { renewal ->
        AlertDialog(
            onDismissRequest = { model.renewal = null },
            title = { Text(stringResource(R.string.renew)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.renew_about, renewal.target.name))
                    renewal.names.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                    if (renewal.more > 0) Text(stringResource(R.string.more, renewal.more), style = MaterialTheme.typography.bodySmall)
                    if (renewal.locked) Text(stringResource(R.string.renew_locked))
                }
            },
            confirmButton = { TextButton({ model.making.renew() }) { Text(stringResource(R.string.save)) } },
            dismissButton = { TextButton({ model.renewal = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    model.problem?.let { problem ->
        AlertDialog(
            onDismissRequest = { model.error = null },
            title = { Text(stringResource(if (problem.archive == null) R.string.error else R.string.open_failed)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                    problem.archive?.let { Text(it) }
                    Text(problem.reason)
                }
            },
            confirmButton = { TextButton({ model.error = null }) { Text(stringResource(R.string.ok)) } },
        )
    }
}

@Composable
private fun CreateDialog(model: ArchiverModel, new: ArchiverModel.NewArchive) {
    val context = LocalContext.current
    if (new.revising) {
        AlertDialog(
            onDismissRequest = model.making::dropNew,
            title = { Text(stringResource(R.string.save_copy)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(new.stem, { model.making.change(new.copy(name = it)) }, modifier = Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.name)) },
                        suffix = { Text(new.suffix) }, singleLine = true)
                    Where(new.home, Modifier.fillMaxWidth(), model.folders.hasAccess) { model.pickFolder(null) }
                    Text(stringResource(R.string.keep_old))
                }
            },
            confirmButton = { TextButton(model.making::create, enabled = new.ready) { Text(stringResource(R.string.save)) } },
            dismissButton = { TextButton(model.making::dropNew) { Text(stringResource(R.string.cancel)) } },
        )
        return
    }
    val inside by produceState<Triple<Int, Long, Boolean>?>(null, new.sources) {
        value = withContext(Dispatchers.IO) {
            var files = 0
            var bytes = 0L
            for (top in new.sources) for (file in top.walk()) {
                ensureActive()
                if (file.isFile) { files++; bytes += file.length() }
            }
            val names = HashSet<String>()
            Triple(files, bytes, new.sources.any { ensureActive(); !names.add(it.name.lowercase()) })
        }
    }
    AlertDialog(
        onDismissRequest = model.making::dropNew,
        title = { Text(stringResource(R.string.new_archive)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(12.dp)) {
                Text(inside?.let { (files, bytes) -> pluralStringResource(R.plurals.files, files, files) + " · " + size(context, bytes) } ?: "…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(new.stem, { model.making.change(new.copy(name = it)) }, modifier = Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.name)) },
                    suffix = { Text(new.suffix) }, singleLine = true)
                Choice(listOf("ZIP", "7z"), if (new.sevenZ) 1 else 0) { model.making.change(new.copy(sevenZ = it == 1)) }
                Text(stringResource(if (new.sevenZ) R.string.about_7z else R.string.about_zip), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                val levels = listOf(0, 1, 5, 9)
                Text(stringResource(R.string.level), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Choice(listOf(R.string.level_none, R.string.level_fast, R.string.level_normal, R.string.level_max).map { stringResource(it) }, levels.indexOf(new.level)) { model.making.change(new.copy(level = levels[it])) }
                PasswordField(new.password, stringResource(R.string.password_optional), new.shown, { model.making.change(new.copy(shown = !new.shown)) }) {
                    model.making.change(new.copy(password = it))
                }
                if (!new.shown) PasswordField(new.again, stringResource(R.string.once_more), mismatch = new.again.isNotEmpty() && new.again != new.password) {
                    model.making.change(new.copy(again = it))
                }
                Pieces(new.piece) { model.making.change(new.copy(piece = it)) }
                if (inside?.third == true) Text(stringResource(R.string.same_names), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Where(new.home, Modifier.fillMaxWidth(), model.folders.hasAccess) { model.pickFolder(null) }
                // What other apps send comes here, and for a few photos an archive is often too much.
                TextButton({ model.tools.parcel(new.sources, home = new.home) { model.making.dropNew() } }, contentPadding = PaddingValues(4.dp, 0.dp)) { Text(stringResource(R.string.parcel_instead)) }
            }
        },
        confirmButton = {
            TextButton(model.making::create, enabled = new.ready) { Text(stringResource(if (new.share) R.string.compress_share else R.string.compress_now)) }
        },
        dismissButton = { TextButton(model.making::dropNew) { Text(stringResource(R.string.cancel)) } },
    )
}

/** For mail, messengers and memory cards that do not take big files: FAT32 stops a little short of 4 GiB, which is more than 4 GB. */
@Composable
private fun Pieces(size: Long, change: (Long) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val label = @Composable { bytes: Long -> if (bytes == 0L) stringResource(R.string.one_file) else stringResource(R.string.pieces_of, size(context, bytes)) }
    Box {
        TextButton({ open = true }, contentPadding = PaddingValues(4.dp, 0.dp)) { Text(label(size)); Icon(Icons.Outlined.ArrowDropDown, null) }
        DropdownMenu(open, { open = false }) {
            for (bytes in listOf(0L, 10_000_000, 20_000_000, 100_000_000, 1_900_000_000, 4_000_000_000)) DropdownMenuItem({ Text(label(bytes)) }, { open = false; change(bytes) })
        }
    }
}

@Composable
private fun Choice(options: List<String>, picked: Int, pick: (Int) -> Unit) {
    if (largeText() && options.size > 2) {
        options.chunked(2).forEachIndexed { row, pair -> Choice(pair, picked - 2 * row) { pick(2 * row + it) } }
        return
    }
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        options.forEachIndexed { i, label ->
            SegmentedButton(i == picked, { pick(i) }, SegmentedButtonDefaults.itemShape(i, options.size), icon = {}, contentPadding = PaddingValues(4.dp, 8.dp)) {
                Text(label, maxLines = 1, autoSize = TextAutoSize.StepBased(10.sp, 14.sp, 0.5.sp))
            }
        }
    }
}

@Composable
internal fun PasswordField(value: String, label: String, shown: Boolean = false, toggle: (() -> Unit)? = null,
    done: (() -> Unit)? = null, mismatch: Boolean = false, change: (String) -> Unit) = CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
    val focus = remember { FocusRequester() }
    // Asked for a password, people type it at once.
    if (done != null) LaunchedEffect(Unit) { focus.requestFocus() }
    OutlinedTextField(
        value, change, Modifier.fillMaxWidth().focusRequester(focus), label = { Text(label) }, singleLine = true,
        visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = done?.let { { it() } }),
        isError = mismatch,
        supportingText = if (mismatch) ({ Text(stringResource(R.string.password_mismatch)) }) else null,
        trailingIcon = if (toggle == null) null else ({
            Tool(if (shown) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility, stringResource(if (shown) R.string.hide_password else R.string.show_password), act = toggle)
        }),
    )
}
