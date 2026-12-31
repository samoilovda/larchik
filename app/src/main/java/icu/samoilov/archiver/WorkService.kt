package icu.samoilov.archiver

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager

/** Does no work itself: while it runs, Android lets the app finish an archive with the screen off. */
class WorkService : Service() {
    private var lock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == CANCEL) { onCancel?.invoke(); return START_NOT_STICKY }
        title = intent?.getStringExtra("title").orEmpty()
        startForeground(ID, notification(this, 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        running = true
        // The job may have ended before Android got round to starting the service.
        if (!wanted) { stopSelf(); return START_NOT_STICKY }
        if (lock == null) lock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "archiver:work").apply { acquire(6 * 60 * 60 * 1000L) }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) { stopSelf() }
    override fun onDestroy() { running = false; lock?.takeIf { it.isHeld }?.release(); lock = null }

    companion object {
        private const val ID = 1
        private const val CHANNEL = "work"
        private const val CANCEL = "cancel"
        private var title = ""
        @Volatile private var wanted = false
        @Volatile private var running = false
        @Volatile private var shown = -1
        var onCancel: (() -> Unit)? = null

        fun start(context: Context, title: String) {
            wanted = true
            shown = 0
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.work_channel), NotificationManager.IMPORTANCE_LOW))
            try {
                context.startForegroundService(Intent(context, WorkService::class.java).putExtra("title", title))
            } catch (_: IllegalStateException) {
                // Android refuses when the app is not on screen. The work goes on, only less protected.
            }
        }

        fun stop(context: Context) {
            wanted = false
            // Stopped between startForegroundService and startForeground, it would crash the app: then it stops itself.
            if (running) context.stopService(Intent(context, WorkService::class.java))
        }

        /** Comes from the thread that reads the core's output, many times a second. */
        fun progress(context: Context, percent: Int) {
            if (!wanted || percent == shown) return
            shown = percent
            context.getSystemService(NotificationManager::class.java).notify(ID, notification(context, percent))
        }

        private fun notification(context: Context, percent: Int): Notification {
            val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            val cancel = PendingIntent.getService(context, 0, Intent(context, WorkService::class.java).setAction(CANCEL), PendingIntent.FLAG_IMMUTABLE)
            return Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_box)
                .setContentTitle(title)
                .setProgress(100, percent, percent == 0)
                .setOngoing(true)
                .setContentIntent(open)
                .addAction(Notification.Action.Builder(null, context.getString(R.string.cancel), cancel).build())
                .build()
        }
    }
}
