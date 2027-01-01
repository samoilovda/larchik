package icu.samoilov.archiver

import android.content.*
import android.graphics.BitmapFactory
import android.media.*
import android.view.SurfaceHolder
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.*

internal class Player(private val model: ArchiverModel, val view: Playback, context: Context, private val lifecycle: Lifecycle) {
    val item = view.item
    private val file = view.source
    private val open = model.archive
    private var key: String? = null
    private var player: MediaPlayer? = null
    private var surface: SurfaceHolder? = null
    private var appliedSpeed = 1f
    private val audio = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(if (view.video) AudioAttributes.CONTENT_TYPE_MOVIE else AudioAttributes.CONTENT_TYPE_MUSIC).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(attributes)
        .setWillPauseWhenDucked(true).setOnAudioFocusChangeListener { if (it < 0 && current) pause() }.build()
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && current) pause()
        }
    }
    private val observer = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) pause()
        if (event == Lifecycle.Event.ON_RESUME && view.play) start()
    }
    private var closed = false
    private val current get() = !closed && model.viewing === view && view.item === item

    var playing by mutableStateOf(false); private set
    var ready by mutableStateOf(false); private set
    var failed by mutableStateOf(false); private set
    var duration by mutableIntStateOf(0); private set
    var position by mutableIntStateOf(0); private set
    var ratio by mutableFloatStateOf(1f); private set
    var title by mutableStateOf<String?>(null); private set
    var artist by mutableStateOf<String?>(null); private set
    var cover by mutableStateOf<ImageBitmap?>(null); private set

    fun listen(context: Context) {
        lifecycle.addObserver(observer)
        ContextCompat.registerReceiver(context, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun close(context: Context) {
        closed = true
        lifecycle.removeObserver(observer)
        release()
        context.unregisterReceiver(noisy)
    }

    private fun save() {
        if (!ready) return
        if (view.item === item) view.position = position
        model.documents.rememberTrack(key, duration, position)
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
        failed = true
        release()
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
                    if (current) { title = name; artist = by; cover = art }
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
                val mark = model.documents.track(item, file, open)
                ensureActive()
                val p = MediaPlayer()
                pending = p
                p.setAudioAttributes(attributes)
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
                p.setOnVideoSizeChangedListener { source, w, h ->
                    if (player === source && current && w > 0 && h > 0) ratio = w.toFloat() / h
                }
                p.setOnPreparedListener { source ->
                    if (player === source) usePlayer {
                        duration = it.duration.coerceAtLeast(0)
                        ready = true
                        val start = view.position ?: playbackPlace(duration, place) ?: 0
                        if (start > 0) seek(start)
                        if (view.play) start()
                    }
                }
                p.setOnCompletionListener { source ->
                    if (player === source && current && playing) {
                        position = 0
                        view.play = false
                        playing = false
                        save()
                        runCatching { audio.abandonAudioFocusRequest(focus) }
                        if (!view.video) skip(1)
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

    private fun start() = usePlayer {
        if (!ready || playing || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { view.play = false; return }
        it.start()
        playing = true
        view.play = true
        speed(view.speed)
    }

    private fun pause() {
        view.play = false
        if (!playing) return
        usePlayer {
            it.pause()
            playing = false
            save()
            audio.abandonAudioFocusRequest(focus)
        }
    }

    fun toggle() { if (playing) pause() else if (!view.changing) start() }

    fun speed(value: Float) {
        view.speed = value
        // Setting nonzero playback parameters also starts a paused player.
        if (playing && appliedSpeed != value) usePlayer {
            try { it.playbackParams = it.playbackParams.setSpeed(value); appliedSpeed = value }
            catch (_: IllegalArgumentException) { view.speed = appliedSpeed }
        }
    }

    fun seek(ms: Int) = usePlayer {
        if (!ready || duration == 0) return
        position = ms.coerceIn(0, duration)
        it.seekTo(position.toLong(), MediaPlayer.SEEK_CLOSEST)
    }

    fun jump(seconds: Int) = seek(seekPosition(position, seconds, duration))

    fun skip(step: Int) {
        if (!current || view.changing || view.at + step !in view.items.indices || model.busy != null) return
        pause()
        view.play = true
        model.skip(view, step)
    }
}
