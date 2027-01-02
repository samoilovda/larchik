package icu.samoilov.archiver.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** Warm paper and sealing wax. Every text here has a contrast of 4.5 or more. */
private val light = lightColorScheme(
    primary = Color(0xFFB04524), onPrimary = Color.White, primaryContainer = Color(0xFFFCE8E0), onPrimaryContainer = Color(0xFF5C2110),
    secondary = Color(0xFF655F57), onSecondary = Color.White, secondaryContainer = Color(0xFFFCE8E0), onSecondaryContainer = Color(0xFF5C2110),
    tertiary = Color(0xFF1F6E5C), onTertiary = Color.White, tertiaryContainer = Color(0xFFE2F2ED), onTertiaryContainer = Color(0xFF0E4438),
    error = Color(0xFFBA2B2B), onError = Color.White, errorContainer = Color(0xFFFBE3E0), onErrorContainer = Color(0xFF6B1414),
    background = Color(0xFFF7F5F0), onBackground = Color(0xFF1C1917), surface = Color(0xFFF7F5F0), onSurface = Color(0xFF1C1917),
    surfaceVariant = Color(0xFFEDE9E0), onSurfaceVariant = Color(0xFF655F57), outline = Color(0xFF8A8276), outlineVariant = Color(0xFFDED8CC),
    surfaceTint = Color(0xFFB04524), surfaceContainerLowest = Color.White, surfaceContainerLow = Color.White, surfaceContainer = Color.White,
    surfaceContainerHigh = Color.White, surfaceContainerHighest = Color(0xFFEDE9E0),
    inverseSurface = Color(0xFF32302C), inverseOnSurface = Color(0xFFF7F5F0), inversePrimary = Color(0xFFF0835C),
)
private val dark = darkColorScheme(
    primary = Color(0xFFF0835C), onPrimary = Color(0xFF2A0D04), primaryContainer = Color(0xFF472215), onPrimaryContainer = Color(0xFFFFDBCF),
    secondary = Color(0xFFABA49A), onSecondary = Color(0xFF1E1C19), secondaryContainer = Color(0xFF472215), onSecondaryContainer = Color(0xFFFFDBCF),
    tertiary = Color(0xFF6CD4BA), onTertiary = Color(0xFF07352A), tertiaryContainer = Color(0xFF163830), onTertiaryContainer = Color(0xFFBDEBDD),
    error = Color(0xFFF27B7B), onError = Color(0xFF3B0808), errorContainer = Color(0xFF4F1C1C), onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF141311), onBackground = Color(0xFFF3EFE8), surface = Color(0xFF141311), onSurface = Color(0xFFF3EFE8),
    surfaceVariant = Color(0xFF292622), onSurfaceVariant = Color(0xFFABA49A), outline = Color(0xFF7D766B), outlineVariant = Color(0xFF38342E),
    surfaceTint = Color(0xFFF0835C), surfaceContainerLowest = Color(0xFF0F0E0D), surfaceContainerLow = Color(0xFF1E1C19), surfaceContainer = Color(0xFF1E1C19),
    surfaceContainerHigh = Color(0xFF1E1C19), surfaceContainerHighest = Color(0xFF292622),
    inverseSurface = Color(0xFFF3EFE8), inverseOnSurface = Color(0xFF1E1C19), inversePrimary = Color(0xFFB04524),
)

/** Folders are the colour of sand: neither archives nor pictures, and easy to tell in a long list. */
@Composable
fun folderColors(): Pair<Color, Color> = if (isSystemInDarkTheme()) Color(0xFF3D3320) to Color(0xFFEAD7A8) else Color(0xFFF3E5C3) to Color(0xFF5E4A1E)

@Composable
fun LarchikTheme(night: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) = MaterialTheme(if (night) dark else light, content = content)
