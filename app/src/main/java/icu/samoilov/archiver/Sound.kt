package icu.samoilov.archiver

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** For what must be finished when the screens are gone already. */
internal val process = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

/** What sounds now. One for the whole app: it outlives the screens. Everything here happens on the main thread. */
internal object Sound {
    enum class Repeat { Off, All, One }
    /** What was listened to last, to go on from the same place another day. */
    class Last(val file: File, val top: File, val deep: Boolean, val position: Int, val kind: Group.Kind? = null, val key: String? = null)

    var player by mutableStateOf<Player?>(null); private set
    var last by mutableStateOf<Last?>(null); private set
    /** When to fall silent, by the clock of the phone since its start. */
    var sleepAt by mutableStateOf<Long?>(null); private set
    var sleepAfter by mutableStateOf(false); private set
    var videoBehind by mutableStateOf(true); private set

    /** Seconds for which the end of a track and the beginning of the next one sound together. */
    var fade by mutableIntStateOf(0); private set
    var albums by mutableStateOf(true); private set
    val tone by lazy { Tone(app.getSystemService(AudioManager::class.java), settings) }

    val view get() = player?.view
    val playing get() = player?.playing == true

    private lateinit var app: Context
    private val settings by lazy { app.getSharedPreferences("sound", Context.MODE_PRIVATE) }
    private var session: MediaSession? = null
    private val lock by lazy { app.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "archiver:sound").apply { setReferenceCounted(false) } }
    private var job: Job? = null
    private var timer: Job? = null
    private var idle: Job? = null
    private var heard = 0L
    private var failures = 0
    /** Goes silent while [player] is getting louder. */
    private var tail: Player? = null
    private var blend: Job? = null
    /** The one whose end has been met with the next one already. */
    private var crossed: Player? = null
    private var crossing = false

    /** Reads what [last] was. */
    private var recall: Job? = null
    suspend fun recalled(): Last? { recall?.join(); return last }

    fun start(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        videoBehind = settings.getBoolean("videoBehind", true)
        fade = settings.getInt("fade", 0).coerceIn(0, LONGEST)
        albums = settings.getBoolean("albums", true)
        val file = settings.getString("file", null)?.let(::File) ?: return
        val top = settings.getString("top", null)?.let(::File) ?: return
        val found = Last(file, top, settings.getBoolean("deep", false), settings.getInt("position", 0),
            Group.Kind.entries.firstOrNull { it.name == settings.getString("kind", null) }, settings.getString("key", null))
        recall = process.launch { if (withContext(Dispatchers.IO) { file.isFile } && player == null) last = found }
    }

    /** Starts [view], in place of what sounded before. */
    fun take(view: Playback) {
        if (this.view === view) return
        stop()
        heard = 0
        failures = 0
        view.shuffle(settings.getBoolean("shuffle", false) && !view.video)
        view.repeat = if (view.video) Repeat.Off else Repeat.entries.firstOrNull { it.name == settings.getString("repeat", null) } ?: Repeat.Off
        load(view)
    }

    private fun load(view: Playback) {
        job?.cancel()
        val old = player
        val cross = crossing && view.play && old?.playing == true
        crossing = false
        val next = Player(app, view)
        player = next
        if (cross) blend(old, next) else { drop(); old?.close() }
        job = process.launch { next.prepare() }
        changed()
    }

    private fun blend(old: Player, next: Player) {
        drop()
        tail = old
        old.leave()
        next.volume(0f)
        blend = process.launch {
            try {
                while (player === next && !next.playing && !next.failed && old.left() != null) delay(20)
                // Nothing to give way to: it may sound to its end.
                while (player === next && next.failed && old.left() != null) delay(50)
                val length = minOf(fade * 1000L, old.left() ?: 0)
                val start = SystemClock.elapsedRealtime()
                while (player === next && old.left() != null) {
                    val part = (SystemClock.elapsedRealtime() - start).toFloat() / length.coerceAtLeast(1)
                    if (part >= 1) break
                    // Together they stay as loud as one.
                    old.volume(cos(part * PI / 2).toFloat())
                    next.volume(sin(part * PI / 2).toFloat())
                    delay(30)
                }
            } finally {
                next.volume(1f)
                if (tail === old) tail = null
                old.close()
            }
        }
    }

    /** The track on its way out is silenced at once. */
    fun drop(by: Player? = player) {
        if (by !== player) return
        blend?.cancel()
        blend = null
    }

    /** Something else took the sound while the next track was not ready to take it over. */
    fun lost() { if (!playing) player?.pause() }

    fun guess() = tone.guess(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())

    /** All the music from now on comes at random and does not end. */
    fun endless() = settings.edit().putBoolean("shuffle", true).apply {
        if (settings.getString("repeat", null) in listOf(null, Repeat.Off.name)) putString("repeat", Repeat.All.name)
    }.apply()

    fun fade(seconds: Int) {
        fade = seconds.coerceIn(0, LONGEST)
        settings.edit().putInt("fade", fade).apply()
    }

    fun albums(whole: Boolean) {
        albums = whole
        settings.edit().putBoolean("albums", whole).apply()
    }

    fun stop(only: Playback? = null) {
        val old = player ?: return
        if (only != null && old.view !== only) return
        save()
        drop()
        crossing = false
        player = null
        old.close()
        tone.release()
        job?.cancel()
        idle?.cancel()
        sleep(null)
        session?.release()
        session = null
        hold(false)
        SoundService.stop(app)
    }

    /** Put out by the person: it is not to start by itself when the screen comes back. */
    private fun silence() { val old = view; stop(); old?.play = false }

    /** The bar with what sounds is put away for good. */
    fun forget() {
        stop()
        last = null
        settings.edit().remove("file").remove("top").apply()
    }

    fun shuffle() {
        val view = view ?: return
        view.shuffle(!view.shuffled)
        settings.edit().putBoolean("shuffle", view.shuffled).apply()
        changed()
    }

    fun repeat() {
        val view = view ?: return
        view.repeat = Repeat.entries[(view.repeat.ordinal + 1) % Repeat.entries.size]
        settings.edit().putString("repeat", view.repeat.name).apply()
        changed()
    }

    fun behind(on: Boolean) {
        videoBehind = on
        settings.edit().putBoolean("videoBehind", on).apply()
        changed()
    }

    /** The folder of the track with all that is below it, or the folder alone. */
    fun deep() {
        val view = view ?: return
        val top = view.top ?: return
        if (view.changing) return
        view.changing = true
        process.launch {
            try {
                val deep = !view.deep
                // A track from a folder below leads on through its own folder.
                val from = if (deep) top else view.source.parentFile ?: top
                val files = withContext(Dispatchers.IO) { if (deep) soundsBelow(from) else soundsIn(from) }
                if (view === this@Sound.view) view.replace(files, from, deep)
            } finally { view.changing = false }
            changed()
        }
    }

    /** @param minutes null puts the timer out, 0 is the end of this track */
    fun sleep(minutes: Int?) {
        timer?.cancel()
        sleepAfter = minutes == 0
        sleepAt = minutes?.takeIf { it > 0 }?.let { SystemClock.elapsedRealtime() + it * 60_000L }
        val at = sleepAt ?: return
        timer = process.launch {
            while (SystemClock.elapsedRealtime() < at) delay(minOf(5_000L, (at - SystemClock.elapsedRealtime()).coerceAtLeast(1)))
            sleepAt = null
            player?.pause()
        }
    }

    /** One of the queue, chosen by hand. */
    fun go(index: Int) {
        val view = view ?: return
        if (view.changing || view.fromArchive != null || index !in view.items.indices) return
        if (index == view.at) { player?.play(); return }
        view.pick(index)
        failures = 0
        player?.pause()
        start(view, index, 1, false)
    }

    /** One track of an artist or an album: the rest of it comes after, and nothing else. Null is the group from its beginning. */
    fun go(group: Group, chosen: File?) {
        val view = view ?: return
        if (view.changing || view.fromArchive != null || view.top == null) return
        val file = chosen ?: group.files.first()
        val same = view.part?.let { it.kind == group.kind && it.key == group.key } == true
        if (file == view.source) {
            if (!same) view.narrow(group)
            if (chosen == null) player?.seek(0)
            player?.play()
            changed()
            return
        }
        // Within the same group the order goes on: what has sounded does not come again.
        if (same && chosen != null) view.items.indexOfFirst { it.file == file }.let { if (it >= 0) { go(it); return } }
        view.changing = true
        process.launch {
            val fits = try { withContext(Dispatchers.IO) { file.isFile && video(file) == view.video } } finally { view.changing = false }
            if (Sound.view !== view || !fits) return@launch
            player?.pause()
            view.turn(group, file)
            view.play = true
            view.auto = false
            failures = 0
            load(view)
        }
    }

    /** Everything in the folder again. What sounds goes on. */
    fun whole() { if (view?.changing == false) { view?.narrow(null); changed() } }

    fun skip(step: Int, ended: Boolean = false, cross: Boolean = false) {
        val view = view ?: return
        if (view.changing) return
        val leave = player
        val index = view.next(view.at, step) ?: return
        if (!ended || cross) failures = 0
        if (!cross) leave?.pause()
        view.play = true
        view.auto = ended
        view.fromArchive?.let {
            if (it(step)) return
            view.play = false
            if (ended) changed() else leave?.play()
            return
        }
        crossing = cross
        start(view, index, step, ended)
    }

    private fun start(view: Playback, index: Int, step: Int, ended: Boolean) {
        view.play = true
        view.auto = ended
        view.changing = true
        changed()
        process.launch {
            try {
                var at: Int? = index
                var left = view.items.size
                while (at != null && left-- > 0) {
                    val file = view.items[at].file ?: break
                    if (withContext(Dispatchers.IO) { file.isFile && video(file) == view.video }) {
                        if (Sound.view === view) { view.move(at, file) }
                        break
                    }
                    at = view.next(at, step)
                }
            } finally { view.changing = false }
            // There was nothing to meet with.
            if (Sound.view === view && crossing && player?.item === view.item) { crossing = false; view.play = playing }
            moved(view)
        }
    }

    /** Another item of the same view: it needs a player of its own. */
    fun moved(view: Playback) {
        if (this.view === view && player?.item !== view.item) load(view)
        else changed()
    }

    fun ended(p: Player) {
        if (player !== p) return
        failures = 0
        val view = p.view
        // The next one is on its way already, only not in time.
        if (crossing && !sleepAfter) { view.play = true; return }
        if (sleepAfter) { sleepAfter = false; rest(); return }
        if (view.video) { rest(); return }
        if (view.repeat == Repeat.One || view.repeat == Repeat.All && view.items.size == 1) { p.again(); return }
        if (view.next(view.at, 1) == null) rest() else skip(1, ended = true)
    }

    /** In the middle of a folder one file the phone cannot play is no reason for silence. */
    fun failed(p: Player) {
        if (player !== p) return
        val view = p.view
        if (view.auto && !view.video && ++failures < minOf(20, view.items.size) && view.next(view.at, 1) != null) process.launch {
            while (tail != null && player === p) delay(50)
            if (player === p && view.play) skip(1, ended = true)
        }
        else rest()
    }

    private fun rest() = changed()

    fun tick(p: Player, ms: Int) {
        if (player !== p) return
        heard += ms
        if (heard % 10_000 < ms) save()
        cross(p)
    }

    /** Near its end the track meets the next one. */
    private fun cross(p: Player) {
        val view = p.view
        if (fade == 0 || p.duration == 0 || crossed === p || tail != null || view.changing || sleepAfter || view.video || view.top == null || view.repeat == Repeat.One) return
        val left = p.left() ?: return
        // Opening the next one takes a moment too.
        if (left > overlap(fade, p.duration) / view.speed + 400) return
        val next = view.next(view.at, 1)?.takeIf { it != view.at } ?: return
        crossed = p
        if (albums && album(view.source, view.items[next].file ?: return, view.top, view.shuffled)) return
        skip(1, ended = true, cross = true)
    }

    /** A minute of listening is worth coming back to, a second of trying what it is is not. */
    private fun save() {
        val p = player ?: return
        val view = p.view
        val top = view.top ?: return
        if (view.video || heard < 60_000 || !p.ready) return
        last = Last(view.source, top, view.deep, p.position, view.part?.kind, view.part?.key)
        settings.edit().putString("file", view.source.path).putString("top", top.path).putBoolean("deep", view.deep).putInt("position", p.position)
            .putString("kind", view.part?.kind?.name).putString("key", view.part?.key).apply()
    }

    private fun hold(on: Boolean) {
        if (on) lock.acquire(12 * 60 * 60 * 1000L) else if (lock.isHeld) lock.release()
    }

    /** Tells the phone what sounds: the lock screen, the shade and the headset learn it from here. */
    fun changed() {
        val p = player ?: return
        val view = p.view
        // Between two tracks the phone must not fall asleep.
        val busy = p.playing || tail != null && view.play || view.changing && view.play || !p.ready && !p.failed && view.play
        hold(busy)
        idle?.cancel()
        if (!busy) {
            save()
            idle = process.launch { delay(IDLE); if (player === p && !p.playing) stop() }
        }
        if (view.video && !videoBehind) { session?.release(); session = null; SoundService.stop(app); return }
        // Nothing has sounded yet, and maybe never will.
        if (session == null && !p.playing) return
        val s = session ?: MediaSession(app, "Larchik").also { session = it; it.setCallback(Buttons); it.isActive = true }
        s.setMetadata(MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, p.name)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, p.artist)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, p.duration.toLong())
            .apply { p.cover?.let { putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it.asAndroidBitmap()) } }.build())
        var can = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP or
            PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_FAST_FORWARD or PlaybackState.ACTION_REWIND
        if (view.next(view.at, 1) != null) can = can or PlaybackState.ACTION_SKIP_TO_NEXT
        if (view.next(view.at, -1) != null) can = can or PlaybackState.ACTION_SKIP_TO_PREVIOUS
        s.setPlaybackState(PlaybackState.Builder().setActions(can)
            .setState(if (p.playing) PlaybackState.STATE_PLAYING else if (busy) PlaybackState.STATE_BUFFERING else PlaybackState.STATE_PAUSED,
                p.position.toLong(), if (p.playing) view.speed else 0f).build())
        SoundService.show(app)
    }

    private object Buttons : MediaSession.Callback() {
        override fun onPlay() { player?.play() }
        override fun onPause() { player?.pause() }
        override fun onStop() = silence()
        override fun onSkipToNext() = skip(1)
        override fun onSkipToPrevious() = skip(-1)
        override fun onSeekTo(pos: Long) { player?.seek(pos.coerceIn(0, Int.MAX_VALUE.toLong()).toInt()) }
        override fun onFastForward() { player?.jump(30) }
        override fun onRewind() { player?.jump(-10) }
    }

    internal fun notification(context: Context): Notification {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.player_channel), NotificationManager.IMPORTANCE_LOW))
        fun button(icon: Int, name: Int, act: String) = Notification.Action.Builder(Icon.createWithResource(context, icon), context.getString(name),
            PendingIntent.getService(context, 0, Intent(context, SoundService::class.java).setAction(act), PendingIntent.FLAG_IMMUTABLE)).build()
        val p = player
        val builder = Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_box)
            .setContentTitle(p?.name ?: context.getString(R.string.app_name)).setContentText(p?.artist)
            .setLargeIcon(p?.cover?.asAndroidBitmap())
            .setVisibility(Notification.VISIBILITY_PUBLIC).setShowWhen(false).setOngoing(p?.playing == true)
            .setContentIntent(PendingIntent.getActivity(context, 3, Intent(context, MainActivity::class.java).setAction(SHOW), PendingIntent.FLAG_IMMUTABLE))
            .setDeleteIntent(PendingIntent.getService(context, 0, Intent(context, SoundService::class.java).setAction(CLOSE), PendingIntent.FLAG_IMMUTABLE))
        if (p != null) {
            builder.addAction(button(android.R.drawable.ic_media_previous, R.string.player_previous, PREVIOUS))
            builder.addAction(if (p.playing) button(android.R.drawable.ic_media_pause, R.string.player_pause, TOGGLE) else button(android.R.drawable.ic_media_play, R.string.player_play, TOGGLE))
            builder.addAction(button(android.R.drawable.ic_media_next, R.string.player_next, NEXT))
            builder.setStyle(Notification.MediaStyle().setMediaSession(session?.sessionToken).setShowActionsInCompactView(0, 1, 2))
        }
        return builder.build()
    }

    internal fun press(action: String?) {
        when (action) {
            TOGGLE -> player?.toggle()
            NEXT -> skip(1)
            PREVIOUS -> skip(-1)
            CLOSE -> silence()
        }
    }

    const val SHOW = "icu.samoilov.archiver.SOUND"
    private const val TOGGLE = "toggle"
    private const val NEXT = "next"
    private const val PREVIOUS = "previous"
    private const val CLOSE = "close"
    private const val CHANNEL = "player"
    /** Seconds. */
    const val LONGEST = 12
    private const val IDLE = 30 * 60_000L
}

/** Does no work itself: while it runs, Android lets the sound go on with the screen off. */
class SoundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        running = true
        // Android wants the notification after every startForegroundService, whatever we make of it next.
        try { startForeground(ID, Sound.notification(this), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK) }
        catch (_: IllegalStateException) { /* Not allowed from behind other apps: the sound goes on while the phone lets it. */ }
        Sound.press(intent?.action)
        if (!wanted) stopSelf()
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) { if (!Sound.playing) Sound.stop() }
    override fun onDestroy() { running = false }

    internal companion object {
        private const val ID = 3
        private var wanted = false
        private var running = false

        fun show(context: Context) {
            if (wanted && running) { context.getSystemService(NotificationManager::class.java).notify(ID, Sound.notification(context)); return }
            if (wanted) return
            wanted = true
            try { context.startForegroundService(Intent(context, SoundService::class.java)) } catch (_: IllegalStateException) { wanted = false }
        }

        fun stop(context: Context) {
            if (!wanted) return
            wanted = false
            // Stopped before startForeground, it would crash the app: then it stops itself.
            if (running) context.stopService(Intent(context, SoundService::class.java))
        }
    }
}

private fun sounds(files: List<File>) = files.filter { sounding(it.name) && !it.name.startsWith(".") && it.isFile }
internal fun soundsIn(folder: File): List<File> = sounds(folder.listFiles().orEmpty().toList()).sortedWith(compareBy(Storage.natural) { it.name })

/** Folder by folder, as they stand on the screen: the folders inside go after the files. */
internal fun soundsBelow(folder: File, limit: Int = 20_000): List<File> {
    val out = mutableListOf<File>()
    val stack = ArrayDeque(listOf(folder))
    val private = File(Environment.getExternalStorageDirectory() ?: File("/"), "Android")
    while (stack.isNotEmpty() && out.size < limit) {
        val next = stack.removeLast()
        val all = next.listFiles() ?: continue
        out += sounds(all.toList()).sortedWith(compareBy(Storage.natural) { it.name })
        stack += all.filter { it.isDirectory && !it.name.startsWith(".") && it != private && !java.nio.file.Files.isSymbolicLink(it.toPath()) }
            .sortedWith(compareBy(Storage.natural) { it.name }).asReversed()
    }
    return out.take(limit)
}
