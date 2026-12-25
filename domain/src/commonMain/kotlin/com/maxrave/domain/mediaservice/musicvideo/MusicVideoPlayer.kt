package com.maxrave.domain.mediaservice.musicvideo

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * Plays a song's music video without sound, in step with the song. Bound on Android, iOS and Desktop; where it
 * is missing, a song simply has no video to show.
 */
interface MusicVideoPlayer {
    /** The video that is loaded far enough to be shown, or null. */
    val readyVideoId: StateFlow<String?>

    /** Loads [videoId] and keeps it beside [songId]; with no [timing] it plays from the same second. */
    fun show(
        songId: String,
        videoId: String,
        timing: SongVideoMap?,
    )

    /** Stops following the song but keeps the video loaded, so it is there at once when shown again. */
    fun rest()

    fun hide()

    /**
     * Listens to both, all of them or only the [start], and works out where the song sits in the video. Null when they are not
     * the same recording (a live take, a longer cut that changes the music) or one could not be read.
     */
    suspend fun matchBySound(
        songId: String,
        videoId: String,
        start: Boolean,
    ): SongVideoMap?
}

/**
 * The music video YouTube itself named for a song, sent beside the song in a signed-in radio. In memory: a
 * search finds it again on the next run.
 */
object MusicVideoCounterparts {
    private const val KEPT = 500
    private val videoOf = MutableStateFlow<Map<String, String>>(emptyMap())

    fun of(songId: String): String? = videoOf.value[songId]

    fun record(found: Map<String, String>) {
        if (found.isEmpty()) return
        videoOf.update { known -> (if (known.size > KEPT) emptyMap() else known) + found }
    }
}
