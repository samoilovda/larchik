package icu.samoilov.archiver

import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import java.io.File

/**
 * Apps of their own that add to Larchik what does not belong in it. Only those signed with the same key count, and none has a window.
 *
 * "Safe" is a program for Larchik to run, as it runs its own cores: it needs no permissions, and sees what Larchik shows it.
 * "Bridge" is a service that speaks with the network in the place of Larchik, which has no permission for that.
 */
internal object Addons {
    class Addon(val label: String, val about: String?, val version: String)

    /** The number of the agreement: what comes with a newer one is left alone. */
    private const val MARK = "icu.samoilov.archiver.addon"
    private const val AGREED = 1
    private const val SAFE = "icu.samoilov.archiver.safe"
    private const val BRIDGE = "icu.samoilov.archiver.bridge"

    private fun find(context: Context, name: String): ApplicationInfo? {
        val manager = context.packageManager
        val app = try { manager.getApplicationInfo(name, PackageManager.GET_META_DATA) } catch (_: PackageManager.NameNotFoundException) { return null }
        return app.takeIf { it.metaData?.getInt(MARK) == AGREED && it.enabled && manager.checkSignatures(context.packageName, name) == PackageManager.SIGNATURE_MATCH }
    }

    fun all(context: Context): List<Addon> = listOf(SAFE, BRIDGE).mapNotNull { find(context, it) }.map { app ->
        val manager = context.packageManager
        Addon(app.loadLabel(manager).toString(), if (app.descriptionRes == 0) null else manager.getText(app.packageName, app.descriptionRes, null)?.toString(),
            runCatching { manager.getPackageInfo(app.packageName, 0).versionName }.getOrNull().orEmpty())
    }

    /** The program of the addon "Safe". Asked for anew each time: an update puts it into another folder. */
    fun engine(context: Context): File? = find(context, SAFE)?.let { File(it.nativeLibraryDir, "libsafe.so") }?.takeIf { it.canExecute() }

    /** The service of the addon "Bridge". */
    fun bridge(context: Context): ComponentName? = find(context, BRIDGE)?.let { ComponentName(BRIDGE, "$BRIDGE.LinkService") }
}
