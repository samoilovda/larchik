package icu.samoilov.archiver

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.sqrt

/** How loud a track is from its beginning to its end. */
internal object Wave {
    const val BARS = 120
    private const val LONGEST = 20 * 60_000_000L
    private val known = LruCache<String, FloatArray>(50)
    private val one = Mutex()

    fun ready(file: File): FloatArray? = known[file.path]

    /** Null for what is too long or cannot be read. */
    suspend fun of(file: File): FloatArray? = ready(file) ?: one.withLock {
        ready(file) ?: withContext(Dispatchers.Default) {
            try { read(file) { ensureActive() }?.also { known.put(file.path, it) } }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { null }
        }
    }

    private inline fun read(file: File, check: () -> Unit): FloatArray? {
        val from = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            file.inputStream().use { from.setDataSource(it.fd) }
            val track = (0 until from.trackCount).firstOrNull { from.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: return null
            val format = from.getTrackFormat(track)
            val length = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0
            if (length !in 1..LONGEST) return null
            from.selectTrack(track)
            val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec = decoder
            decoder.configure(format, null, null, 0)
            decoder.start()
            val sum = DoubleArray(BARS)
            val count = IntArray(BARS)
            val info = MediaCodec.BufferInfo()
            var fed = false
            while (true) {
                check()
                while (!fed) {
                    val at = decoder.dequeueInputBuffer(0)
                    if (at < 0) break
                    val size = from.readSampleData(decoder.getInputBuffer(at)!!, 0)
                    if (size < 0) { decoder.queueInputBuffer(at, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); fed = true }
                    else { decoder.queueInputBuffer(at, 0, size, from.sampleTime, 0); from.advance() }
                }
                val at = decoder.dequeueOutputBuffer(info, 10_000)
                if (at < 0) continue
                if (info.size > 0) {
                    val sound = decoder.getOutputBuffer(at)!!.order(java.nio.ByteOrder.nativeOrder())
                    val bar = (info.presentationTimeUs * BARS / length).toInt().coerceIn(0, BARS - 1)
                    // One sample of eight tells as much.
                    val shape = decoder.outputFormat
                    when (if (shape.containsKey(MediaFormat.KEY_PCM_ENCODING)) shape.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT) {
                        AudioFormat.ENCODING_PCM_16BIT -> for (i in 0 until info.size - 1 step 16) { val v = sound.getShort(i).toDouble(); sum[bar] += v * v; count[bar]++ }
                        AudioFormat.ENCODING_PCM_FLOAT -> for (i in 0 until info.size - 3 step 32) { val v = sound.getFloat(i).toDouble(); sum[bar] += v * v; count[bar]++ }
                        else -> return null
                    }
                }
                decoder.releaseOutputBuffer(at, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
            return level(FloatArray(BARS) { if (count[it] == 0) 0f else sqrt(sum[it] / count[it]).toFloat() })
        } finally {
            runCatching { codec?.release() }
            from.release()
        }
    }

    /** The loudest place reaches the top. */
    internal fun level(bars: FloatArray): FloatArray {
        val top = bars.max()
        return if (top <= 0f) bars else FloatArray(bars.size) { bars[it] / top }
    }
}
