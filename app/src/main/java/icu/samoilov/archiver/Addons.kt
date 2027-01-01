package icu.samoilov.archiver

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import java.io.File

/**
 * Apps of their own that add to Larchik what does not belong in it. Only those signed with the same key count.
 *
 * There are two kinds. One has a window, and gets the files picked like from any app that shares them. The other is
 * a program for Larchik to run, as it runs its own cores: it needs no permissions, and sees what Larchik shows it.
 */
internal object Addons {
    /** @property files where files can be handed over, null for a program */
    class Addon(val label: String, val about: String?, val version: String, val files: ComponentName?)

    private const val FILES = "icu.samoilov.archiver.addon.FILES"
    /** In both kinds the number of the agreement: what comes with a newer one is left alone. */
    private const val MARK = "icu.samoilov.archiver.addon"
    private const val AGREED = 1
    private const val SAFE = "icu.samoilov.archiver.safe"

    private fun trusted(context: Context, name: String) = name != context.packageName && context.packageManager.checkSignatures(context.packageName, name) == PackageManager.SIGNATURE_MATCH

    fun all(context: Context): List<Addon> {
        val manager = context.packageManager
        fun version(name: String) = runCatching { manager.getPackageInfo(name, 0).versionName }.getOrNull().orEmpty()
        val windows = manager.queryIntentActivities(Intent(FILES).setType("*/*"), PackageManager.GET_META_DATA).map { it.activityInfo }
            .filter { it.metaData?.getInt(MARK) == AGREED && it.exported && trusted(context, it.packageName) }
            .map { Addon(it.loadLabel(manager).toString(), text(context, it.packageName, it.descriptionRes), version(it.packageName), ComponentName(it.packageName, it.name)) }
        val program = engine(context)?.let {
            val app = manager.getApplicationInfo(SAFE, 0)
            Addon(app.loadLabel(manager).toString(), text(context, SAFE, app.descriptionRes), version(SAFE), null)
        }
        return (windows + listOfNotNull(program)).sortedBy { it.label }
    }

    private fun text(context: Context, name: String, id: Int) = if (id == 0) null else context.packageManager.getText(name, id, null)?.toString()

    /** The program of the addon "Safe". Asked for anew each time: an update puts it into another folder. */
    fun engine(context: Context): File? {
        val app = try { context.packageManager.getApplicationInfo(SAFE, PackageManager.GET_META_DATA) } catch (_: PackageManager.NameNotFoundException) { return null }
        if (app.metaData?.getInt(MARK) != AGREED || !app.enabled || !trusted(context, SAFE)) return null
        return File(app.nativeLibraryDir, "libsafe.so").takeIf { it.canExecute() }
    }
}
