package icu.samoilov.archiver.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import icu.samoilov.archiver.Curve
import icu.samoilov.archiver.Output
import icu.samoilov.archiver.R
import icu.samoilov.archiver.Sound
import kotlin.math.roundToInt

@Composable
private fun name(output: Output) = when (output.kind) {
    Output.Kind.Phone -> stringResource(R.string.output_phone)
    Output.Kind.Wire -> stringResource(R.string.output_wire)
    Output.Kind.Usb -> output.name.ifEmpty { "USB" }
    Output.Kind.Bluetooth -> output.name.ifEmpty { "Bluetooth" }
    Output.Kind.Other -> output.name.ifEmpty { stringResource(R.string.output_other) }
}

/** The equalizer of what the sound goes to now, and how one track passes into another. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ToneSheet(close: () -> Unit) = ModalBottomSheet(close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
    val tone = Sound.tone
    val curve = tone.curve
    val output = tone.output
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = 16.dp)) {
        Check(stringResource(R.string.crossfade_albums), Sound.albums, Sound.fade > 0, above = {
            val label = stringResource(R.string.crossfade)
            val now = if (Sound.fade == 0) stringResource(R.string.crossfade_off) else stringResource(R.string.seconds, Sound.fade)
            Text("$label: $now", style = MaterialTheme.typography.titleMedium)
            Slider(Sound.fade.toFloat(), { Sound.fade(it.roundToInt()) }, Modifier.semantics { contentDescription = label; stateDescription = now },
                valueRange = 0f..Sound.LONGEST.toFloat(), steps = Sound.LONGEST - 1)
        }) { Sound.albums(it) }
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        when {
            output == null -> Text(stringResource(R.string.tone_play_first), Modifier.padding(vertical = 16.dp))
            tone.missing -> Text(stringResource(R.string.tone_missing), Modifier.padding(vertical = 16.dp))
            else -> {
                Check(stringResource(R.string.equalizer), curve.on, true, name(output)) { tone.set(curve.copy(on = it)) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((label, gains) in listOf(R.string.tone_flat to Curve.FLAT, R.string.tone_bass to Curve.BASS, R.string.tone_voice to Curve.VOICE, R.string.tone_bright to Curve.BRIGHT))
                        FilterChip(curve.gains == gains, { tone.set(Curve(true, gains)) }, { Text(stringResource(label)) })
                }
                for ((i, hz) in Curve.CENTRES.withIndex()) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val label = if (hz < 1000) stringResource(R.string.hertz, hz.toInt()) else stringResource(R.string.kilohertz, (hz / 1000).toInt())
                    val gain = curve.gains[i].roundToInt()
                    val value = stringResource(R.string.decibels, if (gain > 0) "+$gain" else "$gain")
                    Text(label, Modifier.width(with(LocalDensity.current) { 52.sp.toDp() }), maxLines = 1, style = MaterialTheme.typography.bodySmall)
                    Slider(curve.gains[i], { to -> tone.set(Curve(true, curve.gains.toMutableList().also { it[i] = to.roundToInt().toFloat() })) },
                        Modifier.weight(1f).height(44.dp).semantics { contentDescription = label; stateDescription = value }, valueRange = -Curve.LIMIT..Curve.LIMIT,
                        thumb = { Box(Modifier.size(20.dp).background(MaterialTheme.colorScheme.primary, CircleShape)) }, track = { Track(it.value / Curve.LIMIT) })
                    Text(value, Modifier.width(with(LocalDensity.current) { 52.sp.toDp() }), maxLines = 1, textAlign = TextAlign.End, style = MaterialTheme.typography.bodySmall)
                }
                Text(stringResource(R.string.tone_kept), Modifier.padding(vertical = 12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** Louder goes one way from the middle, quieter the other. */
@Composable
private fun Track(part: Float) {
    val colors = MaterialTheme.colorScheme
    val side = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -part else part
    Canvas(Modifier.fillMaxWidth().height(20.dp)) {
        val middle = size.width / 2
        val thick = 4.dp.toPx()
        drawLine(colors.outlineVariant, Offset(0f, center.y), Offset(size.width, center.y), thick, StrokeCap.Round)
        drawLine(colors.outline, Offset(middle, 0f), Offset(middle, size.height), 1.dp.toPx())
        drawLine(colors.primary, Offset(middle, center.y), Offset(middle + side * middle, center.y), thick)
    }
}

@Composable
private fun Check(title: String, on: Boolean, enabled: Boolean, below: String? = null, above: @Composable () -> Unit = {}, set: (Boolean) -> Unit) {
    above()
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(on, enabled, Role.Switch, onValueChange = set), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = if (below == null) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.titleMedium)
            below?.let { Text(it, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium) }
        }
        Switch(on, null, enabled = enabled)
    }
}
