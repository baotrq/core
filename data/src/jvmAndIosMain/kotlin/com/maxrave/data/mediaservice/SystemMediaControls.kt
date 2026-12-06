package com.maxrave.data.mediaservice

/**
 * What the player handler shows to the operating system (lock screen, media keys, MPRIS, SMTC)
 * and the commands that come back. Desktop backs it with NowPlayingCenter / the macOS integration,
 * iOS with MPNowPlayingInfoCenter and MPRemoteCommandCenter.
 *
 * Every method may be called from any thread ([setNowPlaying] from the handler's own coroutine); implementations hop to whatever thread the platform
 * wants. Nothing here may throw: a platform without media controls simply ignores the calls.
 */
interface SystemMediaControls {
    /** Starts listening for the system's transport commands. Called once, before anything else. */
    fun setCommandListener(listener: SystemMediaCommandListener)

    /** A new track started: its metadata, and which transport buttons make sense for it. */
    suspend fun setNowPlaying(info: SystemNowPlaying)

    /** Play/pause state changed. */
    fun setPlaying(isPlaying: Boolean)

    /** Which transport buttons are enabled. */
    fun setCommandsEnabled(
        isPlaying: Boolean,
        hasNext: Boolean,
        hasPrevious: Boolean,
        canSeek: Boolean,
    )

    /** Periodic position update, in seconds, with the playback rate (1.0 = normal). */
    fun setElapsed(
        positionSeconds: Double,
        rate: Double,
    )

    /** Stops listening and clears whatever is shown. */
    fun release()
}

/** Transport commands coming back from the system. */
interface SystemMediaCommandListener {
    /** Play, pause and toggle all arrive here: the handler toggles. */
    fun onPlayPause()

    fun onNext()

    fun onPrevious()

    fun onStop()

    fun onSeekForward()

    fun onSeekBackward()

    fun onSeekTo(positionSeconds: Double)
}

/** The track the system should show. [artworkUrl] is a remote image URL; the implementation loads it. */
data class SystemNowPlaying(
    val title: String,
    val artists: List<String>?,
    val album: String?,
    val artworkUrl: String?,
    val durationSeconds: Double,
    val elapsedSeconds: Double,
    val queueIndex: Int,
    val queueCount: Int,
    val hasNext: Boolean,
    val hasPrevious: Boolean,
    val canSeek: Boolean,
)
