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
        // The job this was started for may be over, and files on their way have given the title since.
        title = (if (working) null else beside) ?: intent?.getStringExtra("title").orEmpty()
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
        private const val FINISHED = "finished"
        private const val RESULT = 2
        const val OPEN = "icu.samoilov.archiver.OPEN_RESULT"
        var foreground = false
            private set

        fun visible(context: Context, on: Boolean) {
            foreground = on
            if (on) context.getSystemService(NotificationManager::class.java).cancel(RESULT)
        }

        fun finished(context: Context, title: Int, failed: Boolean, folder: Boolean) {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (!manager.areNotificationsEnabled()) return
            manager.createNotificationChannel(NotificationChannel(FINISHED, context.getString(R.string.finished_channel),
                NotificationManager.IMPORTANCE_DEFAULT).apply { setSound(null, null) })
            val intent = Intent(context, MainActivity::class.java)
            if (folder) intent.action = OPEN
            val open = PendingIntent.getActivity(context, RESULT, intent, PendingIntent.FLAG_IMMUTABLE)
            val operation = when (title) {
                R.string.compressing -> R.string.compression
                R.string.extracting -> R.string.extraction
                R.string.copying -> R.string.file_copy
                R.string.moving -> R.string.file_move
                R.string.deleting -> R.string.file_delete
                R.string.restoring -> R.string.file_restore
                R.string.testing -> R.string.archive_test
                R.string.opening -> R.string.file_open
                R.string.saving, R.string.renewing -> R.string.file_save
                R.string.installing -> R.string.app_install
                else -> title
            }
            val notice = Notification.Builder(context, FINISHED)
                .setSmallIcon(R.drawable.ic_box)
                .setContentTitle(context.getString(operation))
                .setContentText(context.getString(if (failed) R.string.work_failed else R.string.install_done))
                .setContentIntent(open)
                .setAutoCancel(true)
            if (folder) notice.addAction(Notification.Action.Builder(null, context.getString(R.string.open_folder), open).build())
            try { manager.notify(RESULT, notice.build()) } catch (_: SecurityException) { /* Permission was withdrawn. */ }
        }
        private const val CANCEL = "cancel"
        private var title = ""
        @Volatile private var wanted = false
        @Volatile private var running = false
        @Volatile private var shown = -1
        var onCancel: (() -> Unit)? = null

        /** The one work of the app, for which [start] and [stop] are called. */
        private var working = false
        fun start(context: Context, title: String) {
            if (title != beside) working = true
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

        /** Files on their way to another device or from it go on beside other work, and after it. Null when there are none. */
        private var beside: String? = null
        fun also(context: Context, title: String?) {
            if (title == beside) return
            val before = beside
            beside = title
            if (title != null && !wanted) start(context, title)
            else if (title == null && before != null && !working) stop(context)
        }

        fun stop(context: Context) {
            // The service stays as it is, and Android would not let a hidden app start it again.
            working = false
            beside?.let { title = it; shown = -1; if (running) progress(context, 0) else start(context, it); return }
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
