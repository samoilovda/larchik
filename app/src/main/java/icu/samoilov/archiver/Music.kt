package icu.samoilov.archiver

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

/** An icon of its own for the music, beside the one of Larchik. Both lead into the same app. */
internal object Music {
    /** As it is called in the manifest. */
    const val NAME = "icu.samoilov.archiver.Music"

    fun shown(context: Context) =
        context.packageManager.getComponentEnabledSetting(ComponentName(context, NAME)) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED

    fun show(context: Context, on: Boolean) = context.packageManager.setComponentEnabledSetting(ComponentName(context, NAME),
        if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, PackageManager.DONT_KILL_APP)
}
