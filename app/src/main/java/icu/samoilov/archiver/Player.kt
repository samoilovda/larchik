package icu.samoilov.archiver

import android.content.*
import android.graphics.BitmapFactory
import android.media.*
import android.os.Handler
import android.os.Looper
import android.view.SurfaceHolder
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*

/** One file being played. [Sound] has at most one of these. */
internal class Player(private val context: Context, val view: Playback) {
    val item = view.item
    private val file = view.source
    private var key: String? = null
    private var player: MediaPlayer? = null
    private var surface: SurfaceHolder? = null
    private var appliedSpeed = 1f
    /** Silenced by a call or a voice message, not by the person. */
    private var interrupted = false
    private val audio = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(if (view.video) AudioAttributes.CONTENT_TYPE_MOVIE else AudioAttributes.CONTENT_TYPE_MUSIC).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener {
            if (leaving) { if (it < 0) Sound.lost() }
            else when (it) {
                AudioManager.AUDIOFOCUS_LOSS -> { interrupted = false; pause() }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> if (playing) { halt(); interrupted = true }
                AudioManager.AUDIOFOCUS_GAIN -> if (interrupted) { interrupted = false; play() }
            }
        }.build()
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && !leaving) pause()
        }
    }
    private var closed = false
    /** The next one counts already, and this one only fades out. */
    private var leaving = false
    private var level = 1f
    private val current get() = !closed && view.item === item

    var playing by mutableStateOf(false); private set
    var ready by mutableStateOf(false); private set
    var failed by mutableStateOf(false); private set
    var duration by mutableIntStateOf(0); private set
    var position by mutableIntStateOf(0); private set
    var ratio by mutableFloatStateOf(1f); private set
    var title by mutableStateOf<String?>(null); private set
    var artist by mutableStateOf<String?>(null); private set
    var cover by mutableStateOf<ImageBitmap?>(null); private set

    val name get() = title?.takeIf { it.isNotBlank() } ?: item.name

    init {
        ContextCompat.registerReceiver(context, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun leave() {
        leaving = true
        // It has been heard to the end.
        position = 0
    }

    fun volume(value: Float) {
        level = value
        runCatching { player?.setVolume(value, value) }
    }

    /** Milliseconds by the clock until the end, null when it is silent. */
    fun left(): Long? = runCatching { player?.takeIf { it.isPlaying }?.let { ((duration - it.currentPosition) / view.speed).toLong().coerceAtLeast(0) } }.getOrNull()

    fun close() {
        if (closed) return
        closed = true
        release()
        context.unregisterReceiver(noisy)
    }

    private fun save() {
        if (!ready) return
        if (view.item === item) view.position = position
        Places.rememberTrack(context, key, duration, position)
    }

    private fun release() {
        val old = player
        player = null
        save()
        ready = false
        playing = false
        runCatching { audio.abandonAudioFocusRequest(focus) }
        runCatching { old?.release() }
    }

    private fun fail() {
        if (closed) return
        failed = true
        release()
        Sound.failed(this)
    }

    private inline fun usePlayer(action: (MediaPlayer) -> Unit) {
        val p = player ?: return
        if (!current) return
        try { action(p) } catch (_: Exception) { fail() }
    }

    private suspend fun metadata() = withContext(Dispatchers.IO) {
        try {
            MediaMetadataRetriever().use { reader ->
                file.inputStream().use { reader.setDataSource(it.fd) }
                val name = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                val by = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                val art = reader.embeddedPicture?.let { bytes ->
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    options.inJustDecodeBounds = false
                    options.inSampleSize = sampleSize(options.outWidth, options.outHeight, 800)
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
                }
                withContext(Dispatchers.Main) {
                    if (current) { Tag(name, by?.takeIf { it.isNotBlank() }, null, 0).let { if (view.video) it else named(file.name, it) }.let { title = it.title; artist = it.artist }; cover = art; Sound.changed() }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* Missing tags do not prevent playback. */ }
        catch (_: OutOfMemoryError) { /* The embedded picture may be too large. */ }
    }

    suspend fun prepare() = coroutineScope {
        if (!view.video) launch { metadata() }
        var pending: MediaPlayer? = null
        try {
            val (id, place) = withContext(Dispatchers.IO) {
                val mark = Places.track(context, item, file, view.archive, view.origin)
                ensureActive()
                val p = MediaPlayer()
                pending = p
                p.setAudioAttributes(attributes)
                // A film has no equalizer on its screen, so none works there.
                if (!view.video) p.audioSessionId = Sound.tone.session
                file.inputStream().use { p.setDataSource(it.fd) }
                mark
            }
            if (!current) return@coroutineScope
            key = id
            player = pending
            pending = null
            usePlayer { p ->
                p.setOnErrorListener { source, _, _ ->
                    if (player === source && current) fail()
                    true
                }
                p.setOnInfoListener { source, what, _ ->
                    val missing = what == MediaPlayer.MEDIA_INFO_AUDIO_NOT_PLAYING || what == MediaPlayer.MEDIA_INFO_VIDEO_NOT_PLAYING
                    if (missing && player === source && current) fail()
                    missing
                }
                p.addOnRoutingChangedListener({ if (player === p && current && !view.video) Sound.tone.route(p.routedDevice) }, Handler(Looper.getMainLooper()))
                p.setVolume(level, level)
                p.setOnVideoSizeChangedListener { source, w, h ->
                    if (player === source && current && w > 0 && h > 0) ratio = w.toFloat() / h
                }
                p.setOnPreparedListener { source ->
                    if (player === source) usePlayer {
                        duration = it.duration.coerceAtLeast(0)
                        ready = true
                        val start = view.position ?: playbackPlace(duration, place) ?: 0
                        if (start > 0) seek(start)
                        if (view.play) play() else Sound.changed()
                    }
                }
                p.setOnCompletionListener { source ->
                    if (player === source && current && playing) {
                        position = 0
                        view.play = false
                        playing = false
                        save()
                        // The next track asks for the sound again, and nobody is to squeeze in between.
                        if (view.video) runCatching { audio.abandonAudioFocusRequest(focus) }
                        Sound.ended(this@Player)
                    }
                }
                surface?.let(p::setDisplay)
                p.prepareAsync()
            }
            var ticks = 0
            while (current && player != null) {
                delay(400)
                if (playing) usePlayer {
                    position = it.currentPosition.coerceIn(0, duration)
                    if (++ticks % 25 == 0) save()
                    Sound.tick(this@Player, 400)
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { if (current) fail() }
        catch (_: OutOfMemoryError) { if (current) fail() }
        finally { runCatching { pending?.release() } }
    }

    fun display(holder: SurfaceHolder?) {
        surface = holder
        usePlayer { it.setDisplay(holder) }
    }

    fun play() {
        interrupted = false
        view.play = true
        usePlayer {
            if (!ready || playing) return
            if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { view.play = false; Sound.drop(this); Sound.changed(); return }
            it.start()
            playing = true
            if (!view.video) Sound.tone.route(it.routedDevice)
            speed(view.speed)
        }
        Sound.changed()
    }

    /** Stops the sound, but still waits for its turn to go on. */
    private fun halt() {
        Sound.drop(this)
        view.play = false
        if (!playing) return
        usePlayer {
            it.pause()
            playing = false
            save()
        }
        Sound.changed()
    }

    fun pause() {
        interrupted = false
        halt()
        runCatching { audio.abandonAudioFocusRequest(focus) }
    }

    fun again() {
        seek(0)
        play()
    }

    fun toggle() { if (playing) pause() else if (!view.changing) play() }

    fun speed(value: Float) {
        view.speed = value
        // Setting nonzero playback parameters also starts a paused player.
        if (playing && appliedSpeed != value) usePlayer {
            try { it.playbackParams = it.playbackParams.setSpeed(value); appliedSpeed = value; Sound.changed() }
            catch (_: IllegalArgumentException) { view.speed = appliedSpeed }
        }
    }

    fun seek(ms: Int) = usePlayer {
        if (!ready || duration == 0) return
        position = ms.coerceIn(0, duration)
        it.seekTo(position.toLong(), MediaPlayer.SEEK_CLOSEST)
        Sound.changed()
    }

    fun jump(seconds: Int) = seek(seekPosition(position, seconds, duration))
}
