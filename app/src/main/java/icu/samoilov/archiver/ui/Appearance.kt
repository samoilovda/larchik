@file:OptIn(ExperimentalMaterial3Api::class)

package icu.samoilov.archiver.ui

import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import icu.samoilov.archiver.R
import kotlin.math.roundToInt

internal data class Appearance(val size: Int, val margin: Int, val spacing: Int, val font: Int, val justify: Boolean, val sepia: Boolean) {
    fun save(prefs: SharedPreferences) {
        prefs.edit {
            putInt("size", size).putInt("margin", margin).putInt("spacing", spacing)
            putInt("font", font).putBoolean("justify", justify).putBoolean("sepia", sepia)
        }
    }

    companion object {
        fun load(prefs: SharedPreferences, scale: Float) = Appearance(
            prefs.getInt("size", (scale * 100).roundToInt()).coerceIn(80, 200), prefs.getInt("margin", 16),
            prefs.getInt("spacing", 15), prefs.getInt("font", 0), prefs.getBoolean("justify", false), prefs.getBoolean("sepia", false))
    }
}

@Composable
internal fun Appearance.style(): String {
    val colors = MaterialTheme.colorScheme
    val paper = if (sepia) "#f4e7ca" else "#%06x".format(colors.surface.toArgb() and 0xffffff)
    val ink = if (sepia) "#432f19" else "#%06x".format(colors.onSurface.toArgb() and 0xffffff)
    val link = if (sepia) "#934221" else "#%06x".format(colors.primary.toArgb() and 0xffffff)
    val family = when (font) {
        1 -> "font-family:serif!important;"
        2 -> "font-family:sans-serif!important;"
        else -> ""
    }
    // A line longer than about 80 letters is hard to follow, and a tablet on its side has room for 200.
    val align = if (justify) "justify" else "start"
    return """
        html,body{background-color:$paper!important;color:$ink!important;margin:0!important}
        body{padding:12px max(${margin}px,calc(50% - ${size * 34 / 10}px)) 72px!important;overflow-wrap:anywhere}
        body,body *{line-height:${spacing / 10.0}!important;$family}
        body *{color:inherit!important;background-color:transparent!important}
        body a,body a *{color:$link!important}
        body,p,li,blockquote{text-align:$align!important;hyphens:auto;-webkit-hyphens:auto}
        img{max-width:100%!important;height:auto!important}
        pre{white-space:pre-wrap}table{border-collapse:collapse}td,th{padding:.25em;border:1px solid}
    """.trimIndent()
}

@Composable
internal fun AppearanceSheet(initial: Appearance, close: () -> Unit, apply: (Appearance) -> Unit) {
    var look by remember { mutableStateOf(initial) }
    ModalBottomSheet(close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)) {
            Text(stringResource(R.string.read_look), style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.read_size, look.size))
            Slider(look.size.toFloat(), { look = look.copy(size = it.roundToInt()) }, valueRange = 80f..200f, steps = 23)
            Text(stringResource(R.string.read_margin))
            Slider(look.margin.toFloat(), { look = look.copy(margin = it.roundToInt()) }, valueRange = 0f..40f, steps = 9)
            Text(stringResource(R.string.read_spacing))
            Slider(look.spacing.toFloat(), { look = look.copy(spacing = it.roundToInt()) }, valueRange = 10f..22f, steps = 11)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(R.string.read_original, R.string.read_serif, R.string.read_sans).forEachIndexed { i, title ->
                    FilterChip(look.font == i, { look = look.copy(font = i) }, { Text(stringResource(title)) })
                }
            }
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { look = look.copy(justify = !look.justify) },
                verticalAlignment = Alignment.CenterVertically) {
                Checkbox(look.justify, null)
                Text(stringResource(R.string.read_justify), Modifier.padding(start = 12.dp))
            }
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { look = look.copy(sepia = !look.sepia) },
                verticalAlignment = Alignment.CenterVertically) {
                Checkbox(look.sepia, null)
                Text(stringResource(R.string.read_sepia), Modifier.padding(start = 12.dp))
            }
            Button({ apply(look) }, Modifier.align(Alignment.End).padding(vertical = 12.dp)) { Text(stringResource(R.string.ok)) }
        }
    }
}
