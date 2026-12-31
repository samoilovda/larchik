package icu.samoilov.archiver.install

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.graphics.drawable.toBitmap
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.R
import icu.samoilov.archiver.engine.Step
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

private const val LENT = 300L shl 20
private const val ICON_SIDE = 192

internal class Installations(private val app: Application, private val model: ArchiverModel, private val tidy: () -> Unit) {
    class Review(
        val source: File, val archive: () -> Unit, val problem: Problem? = null, val data: PackageFile? = null,
        val icon: Bitmap? = null, val code: Long? = null, val version: String? = null,
    )
    class Error(val problem: Problem, val detail: String? = null)

    private val permission = app.getSharedPreferences("install_source", Context.MODE_PRIVATE)
    private val waiting get() = permission.getString("file", null)?.let(::File)
    fun holds(folder: File) = review?.source?.startsWith(folder) == true || waiting?.startsWith(folder) == true ||
        Sessions.current?.let { (it.waitsForExtras || !it.finished && it.obb.isNotEmpty()) && File(it.source).startsWith(folder) } == true
    var review by mutableStateOf<Review?>(null); private set
    var error by mutableStateOf<Error?>(null)
    var explain by mutableStateOf(false)

    private val extrasFromStart = allowed() && writes()
    init {
        Sessions.start(app)
        app.cacheDir.listFiles { file -> file.name.startsWith("base-") }?.forEach(File::delete)
    }

    private fun icon(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth !in 1..1024 || bounds.outHeight !in 1..1024) return null
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    /** The name and the icon as Android itself shows them. It only reads files, so a base out of a set is lent to it for a moment. */
    private fun looks(data: PackageFile, tick: () -> Unit): Pair<String?, Bitmap?>? {
        val lent = if (data.format == Format.Apk) null else File(app.cacheDir, "base-${System.nanoTime()}.apk")
        if (lent != null && data.parts.first().size > minOf(LENT, app.cacheDir.usableSpace / 2)) return null
        try {
            if (lent != null) data.copy(parts = data.parts.take(1)).writeParts(tick, {}) { _, _, copy -> lent.outputStream().use(copy) }
            val path = (lent ?: data.source).path
            val about = app.packageManager.getPackageArchiveInfo(path, 0)?.applicationInfo ?: return null
            about.sourceDir = path
            about.publicSourceDir = path
            val resources = app.packageManager.getResourcesForApplication(about)
            val label = about.nonLocalizedLabel?.toString() ?: about.labelRes.takeIf { it != 0 }?.let { runCatching { resources.getString(it) }.getOrNull() }
            val icon = about.icon.takeIf { it != 0 }?.let { runCatching { resources.getDrawable(it, null).toBitmap(ICON_SIDE, ICON_SIDE) }.getOrNull() }
            return label to icon
        } finally { lent?.delete() }
    }

    suspend fun review(file: File, archive: () -> Unit): Boolean {
        val device = Device(Build.SUPPORTED_ABIS.toList(), app.resources.displayMetrics.densityDpi,
            model.phoneLanguages(), Build.VERSION.SDK_INT)
        val found = withContext(Dispatchers.IO) {
            try {
                val data = inspect(file, device) { ensureActive() } ?: return@withContext null
                val old = app.installed(data.app.packageName)
                val (label, drawn) = runCatching { looks(data) { ensureActive() } }.onFailure { if (it is CancellationException) throw it }.getOrNull() ?: (null to null)
                val picture = drawn ?: data.icon?.let { runCatching { icon(it) }.getOrNull() }
                Review(file, archive, data = data.copy(label = label ?: data.label), icon = picture, code = old?.longVersionCode, version = old?.versionName)
            } catch (e: Invalid) { Review(file, archive, e.problem) }
        } ?: return false
        review = found
        return true
    }

    fun close() {
        explain = false
        review = null
        tidy()
    }

    fun archive() {
        val item = review ?: return
        review = null
        item.archive()
    }

    /** Up to Android 12 the OBB folder needs the old storage permission too. */
    val asksToWrite get() = review?.data?.obb?.isNotEmpty() == true && !writes()

    fun request(activity: Activity) {
        val file = review?.data ?: return
        if (!allowed()) explain = true
        else {
            if (needsRestart(file)) { remember(file); restart(activity) }
            install(file)
        }
    }

    private fun writes() = Build.VERSION.SDK_INT > 32 ||
        app.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    /** The OBB folder opens only to a process started with the permissions. */
    private fun needsRestart(file: PackageFile) = file.obb.isNotEmpty() && !extrasFromStart && allowed() && writes()

    /** The new process finds the file in the settings and goes on. */
    private fun restart(activity: Activity) {
        activity.startActivity(Intent.makeRestartActivityTask(activity.componentName))
        Runtime.getRuntime().exit(0)
    }

    private fun remember(file: PackageFile) = check(permission.edit().putString("file", file.source.path).putLong("size", file.length)
        .putLong("modified", file.modified).putString("package", file.app.packageName).putLong("code", file.app.code).commit())

    private fun allowed() = try { app.packageManager.canRequestPackageInstalls() } catch (_: SecurityException) { false }

    fun settings(activity: Activity) {
        val file = review?.data ?: return
        explain = false
        try {
            remember(file)
            activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}")))
        } catch (e: Exception) {
            permission.edit().clear().apply()
            error = Error(Problem.Blocked, e.message)
        }
    }

    fun resume(activity: Activity) {
        val file = waiting ?: return
        if (model.busy != null) return
        val data = review?.data
        if (review == null) {
            model.work(R.string.opening) {
                try {
                    if (!review(file) { model.openRestored(file) }) error = Error(Problem.Damaged)
                } finally {
                    if (review?.data == null) permission.edit().clear().apply()
                }
            }
            return
        }
        val unchanged = data != null && data.source == file && data.length == permission.getLong("size", -1) &&
            data.modified == permission.getLong("modified", -1) && data.app.packageName == permission.getString("package", "") &&
            data.app.code == permission.getLong("code", -1)
        if (unchanged && needsRestart(data)) restart(activity)
        permission.edit().clear().apply()
        if (unchanged && allowed()) install(data)
    }

    /** Android lets those allowed to install apps into the OBB folder. Where it does not, the person hears where the files are. */
    fun extras(receipt: Receipt) {
        if (model.busy != null || Sessions.current !== receipt || !receipt.waitsForExtras) return
        model.work(R.string.copying) {
            var copied = false
            try {
                withContext(Dispatchers.IO) {
                    copyExtras(File(receipt.source), receipt.obb.lines(), receipt.pkg, model.root.resolve("Android/obb/${receipt.pkg}"), { ensureActive() }) { done, all ->
                        model.advance(Step((done * 100 / all.coerceAtLeast(1)).toInt().coerceAtMost(99), done, all))
                    }
                }
                copied = true
            } catch (_: IOException) {
            } catch (_: SecurityException) {
            } finally { Sessions.extras(app, receipt, copied) }
        }
    }

    private fun install(file: PackageFile) {
        if (Sessions.current != null || model.busy != null) return
        review = null
        model.work(R.string.installing) {
            try {
                Sessions.install(app, file) { done ->
                    model.advance(Step((done * 100 / file.size).toInt().coerceAtMost(99), done, file.size))
                }
            } catch (e: CancellationException) {
                if (Sessions.current == null) error = Error(Problem.Cancelled)
                throw e
            } catch (e: Invalid) {
                error = Error(e.problem)
            } catch (e: Exception) {
                val fallback = if (e is SecurityException) Problem.Blocked else Problem.Failed
                error = Error(failure(e.message.orEmpty(), fallback), e.message)
            }
        }
    }
}
