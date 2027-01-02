package icu.samoilov.archiver.bridge;

import android.annotation.SuppressLint;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * Opens the devices in Larchik: while that screen is there, others see this phone and can send to it. Nothing listens behind the
 * person's back, and every stranger is asked about there. In a process of its own, as the one with the network ends by force.
 */
public final class DevicesTile extends TileService {
    private static final String LARCHIK = "icu.samoilov.archiver";

    @Override
    public void onStartListening() {
        Tile tile = getQsTile();
        if (tile == null) return;
        // It is a door and not a switch.
        tile.setState(Tile.STATE_INACTIVE);
        tile.updateTile();
    }

    @Override
    public void onClick() {
        if (isLocked()) unlockAndRun(this::open); else open();
    }

    @SuppressLint("StartActivityAndCollapseDeprecated") // The other way is there only since Android 14.
    private void open() {
        Intent devices = new Intent(LARCHIK + ".DEVICES").setClassName(LARCHIK, LARCHIK + ".MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 0, devices, PendingIntent.FLAG_IMMUTABLE));
            else startActivityAndCollapse(devices);
        } catch (ActivityNotFoundException | SecurityException ignored) { /* Larchik is not there. */ }
    }
}
