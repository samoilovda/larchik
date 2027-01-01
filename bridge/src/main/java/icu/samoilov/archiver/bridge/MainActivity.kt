package icu.samoilov.archiver.bridge

import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect

class MainActivity : ComponentActivity() {
    private val model: BridgeModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Another app's window on top could make Accept look like something else.
        window.decorView.filterTouchesWhenObscured = true
        setContent {
            val awake = model.going != null || model.request != null
            LaunchedEffect(awake) { if (awake) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            BridgeTheme { BridgeScreen(model, leave = { model.drop(); finish() }) }
        }
        // Also after Android has killed the app: the right to read the files comes back with the window.
        if (model.fresh) model.take(intent)
    }

    /** The window stays when the theme changes, and the icons of the status bar have to follow. */
    override fun onConfigurationChanged(newConfig: Configuration) { super.onConfigurationChanged(newConfig); enableEdgeToEdge() }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); model.take(intent) }
    override fun onStart() { super.onStart(); model.start() }
    override fun onStop() {
        if (!isChangingConfigurations) { model.stop(); Toast.makeText(this, R.string.left_toast, Toast.LENGTH_SHORT).show() }
        super.onStop()
    }
}
