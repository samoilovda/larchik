package icu.samoilov.archiver

import android.Manifest.permission.POST_NOTIFICATIONS
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.core.content.IntentCompat
import icu.samoilov.archiver.ui.ArchiverApp

class MainActivity : ComponentActivity() {
    private val model: ArchiverModel by viewModels()
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val saved = savedInstanceState?.getBundle("navigation")
        model.start(saved?.keySet()?.associateWith { saved.getString(it).orEmpty() }.orEmpty())
        setContent {
            // Long work shows its progress in a notification, so that is the moment to ask. After two refusals Android stays silent.
            LaunchedEffect(model.busy) {
                val long = model.busy == R.string.extracting || model.busy == R.string.compressing || model.busy == R.string.installing
                if (long && Build.VERSION.SDK_INT >= 33 && checkSelfPermission(POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                    askNotifications.launch(POST_NOTIFICATIONS)
            }
            ArchiverApp(model, askAccess = {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            }, leave = { moveTaskToBack(true) })
        }
        if (savedInstanceState == null) take(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBundle("navigation", Bundle().apply { model.location().forEach { (key, value) -> putString(key, value) } })
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); take(intent) }
    override fun onStart() { super.onStart(); WorkService.visible(this, true); model.safes.back(); model.link.visible(true) }
    override fun onStop() { WorkService.visible(this, false); model.safes.away(); model.link.visible(false); super.onStop() }
    override fun onResume() { super.onResume(); model.folders.refresh() }

    private fun take(intent: Intent) {
        when (intent.action) {
            "icu.samoilov.archiver.MUSIC" -> model.showing.openMusic()
            Intent.ACTION_MAIN -> if (intent.component?.className == Music.NAME) model.showing.openMusic() else model.showing.leaveMusic()
            "icu.samoilov.archiver.DOWNLOADS" -> model.shortcut(Storage.downloads)
            "icu.samoilov.archiver.SCAN" -> model.shortcut(Storage.downloads) {
                if (Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE).resolveActivity(packageManager) != null) model.documents.scan(emptyList()) else model.message = getString(R.string.no_camera)
            }
            "icu.samoilov.archiver.DEVICES" -> model.shortcut(model.lastFolder) { model.link.show(emptyList()) }
            "icu.samoilov.archiver.TRASH" -> model.shortcut(trash = true)
            "icu.samoilov.archiver.COMPRESS" -> model.shortcut(choose = true)
            Recipes.RECIPE -> model.shortcut(choose = true, recipe = intent.getStringExtra("recipe"))
            Sound.SHOW -> model.showing.openPlayer()
            WorkService.OPEN -> model.shortcut(model.lastFolder)
            Intent.ACTION_VIEW -> intent.data?.takeIf { it.scheme == "content" }?.let { model.showing.openUri(it, intent.type) }
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> {
                val uris = IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                    ?: listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
                // ClipData often repeats EXTRA_STREAM. Some messengers send only ClipData.
                val shared = uris.ifEmpty { intent.clipData?.let { clip -> (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri } }.orEmpty() }
                if (shared.isEmpty()) model.message = getString(R.string.nothing_shared) else model.receive(shared)
            }
        }
    }
}
