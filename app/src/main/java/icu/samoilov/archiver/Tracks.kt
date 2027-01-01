package icu.samoilov.archiver

import java.io.File

private val sounds = setOf("mp3", "m4a", "aac", "ogg", "oga", "opus", "flac", "wav", "amr", "3gp")
private val movies = setOf("mp4", "m4v", "mkv", "webm", "3gp", "mov")

internal fun movie(name: String) = name.substringAfterLast('.', "").lowercase() in movies
internal fun sounding(name: String) = name.substringAfterLast('.', "").lowercase() in sounds
internal fun playable(name: String) = movie(name) || name.substringAfterLast('.', "").lowercase() in sounds

internal fun <T> tracks(around: List<T>, current: String, video: Boolean, path: (T) -> String?): List<T> {
    val folder = File(current).parent
    return around.filter {
        val name = path(it) ?: return@filter false
        name.substringAfterLast('.', "").lowercase() in (if (video) movies else sounds) && File(name).parent == folder
    }
}

internal fun playbackPlace(duration: Int, position: Int): Int? =
    if (duration <= 600_000) null else if (position in 0 until duration) position else 0

/** How long two tracks sound together: a short one is not to drown in it. */
internal fun overlap(seconds: Int, duration: Int) = minOf(seconds * 1000, duration / 3)

/** One after another in an album they were recorded to go on without a break. */
internal fun album(from: File, to: File, top: File?, shuffled: Boolean) = !shuffled && from.parentFile == to.parentFile && from.parentFile != top

internal fun seekPosition(position: Int, seconds: Int, duration: Int) =
    (position + seconds * 1000L).coerceIn(0, duration.toLong()).toInt()
