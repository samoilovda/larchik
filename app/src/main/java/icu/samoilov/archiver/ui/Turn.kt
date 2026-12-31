package icu.samoilov.archiver.ui

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.OrientationEventListener
import android.view.Surface
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ScreenRotation
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import icu.samoilov.archiver.R
import kotlinx.coroutines.delay

/** How the screen would stand for a device held at [angle], or null while that is anyone's guess: lying flat or halfway. */
internal fun turned(angle: Int): Int? = when {
    angle < 0 -> null
    angle !in 30..330 -> Surface.ROTATION_0
    angle in 60..120 -> Surface.ROTATION_270
    angle in 150..210 -> Surface.ROTATION_180
    angle in 240..300 -> Surface.ROTATION_90
    else -> null
}

/** The button waits in a corner at the bottom, both of the screen as it stands and as the person sees it. */
internal fun cornerLeft(now: Int, wanted: Int) = (wanted - now).mod(4) == 1

/** @param upright whether the device is taller than wide at [Surface.ROTATION_0]: phones are, and some tablets are not */
internal fun orientation(rotation: Int, upright: Boolean): Int = when (if (upright) rotation else (rotation + 1) % 4) {
    Surface.ROTATION_0 -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    Surface.ROTATION_90 -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
    Surface.ROTATION_180 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
    else -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
}

/** With the rotation locked, offers to turn the screen after the device. The lock itself stays, and so do other apps. */
@Composable
internal fun BoxScope.TurnButton() {
    val activity = LocalActivity.current ?: return
    val configuration = LocalConfiguration.current
    val large = configuration.smallestScreenWidthDp >= 600
    // There Android gives the app no say in how the screen stands.
    if (large && Build.VERSION.SDK_INT >= 36) return
    var held by remember { mutableStateOf<Int?>(null) }
    var locked by remember { mutableStateOf(false) }
    var offered by remember { mutableStateOf<Int?>(null) }

    LifecycleResumeEffect(activity) {
        val resolver = activity.contentResolver
        fun look() {
            locked = Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 0
            // While it is unspecified Android may show a button of its own next to ours.
            if (!locked) activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            else if (activity.requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
        }
        val settings = object : ContentObserver(Handler(Looper.getMainLooper())) { override fun onChange(self: Boolean) = look() }
        val sensor = object : OrientationEventListener(activity) {
            override fun onOrientationChanged(angle: Int) { turned(angle)?.let { held = it } }
        }
        look()
        resolver.registerContentObserver(Settings.System.getUriFor(Settings.System.ACCELEROMETER_ROTATION), false, settings)
        if (sensor.canDetectOrientation()) sensor.enable()
        onPauseOrDispose {
            sensor.disable()
            resolver.unregisterContentObserver(settings)
            held = null
            if (activity.requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_LOCKED) activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    val now = activity.display?.rotation ?: Surface.ROTATION_0
    val wanted = held?.takeIf { locked && it != now && !activity.isInMultiWindowMode && (large || it != Surface.ROTATION_180) }
    LaunchedEffect(wanted, now) {
        offered = null
        if (wanted == null) return@LaunchedEffect
        // Not at every tilt of the hand, and not for long: it lies over the list.
        delay(400)
        offered = wanted
        delay(6000)
        offered = null
    }
    offered?.takeIf { it == wanted }?.let { rotation ->
        FilledTonalIconButton({
            val tall = configuration.orientation == Configuration.ORIENTATION_PORTRAIT
            activity.requestedOrientation = orientation(rotation, upright = tall == (now % 2 == 0))
        }, Modifier.align(if (cornerLeft(now, rotation)) AbsoluteAlignment.BottomLeft else AbsoluteAlignment.BottomRight)
            .windowInsetsPadding(WindowInsets.safeDrawing.union(WindowInsets(bottom = LocalBottomHeight.current.intValue))).padding(12.dp).size(56.dp)) {
            Icon(Icons.Outlined.ScreenRotation, stringResource(R.string.turn_screen))
        }
    }
}
