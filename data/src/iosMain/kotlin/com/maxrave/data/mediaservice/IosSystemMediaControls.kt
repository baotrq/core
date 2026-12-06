package com.maxrave.data.mediaservice

import com.maxrave.data.mediaservice.ios.IosAudioHttp
import com.maxrave.logger.Logger
import io.ktor.client.request.get
import io.ktor.client.statement.readRawBytes
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.Foundation.NSData
import platform.Foundation.create
import platform.MediaPlayer.MPChangePlaybackPositionCommandEvent
import platform.MediaPlayer.MPMediaItemArtwork
import platform.MediaPlayer.MPMediaItemPropertyAlbumTitle
import platform.MediaPlayer.MPMediaItemPropertyArtist
import platform.MediaPlayer.MPMediaItemPropertyArtwork
import platform.MediaPlayer.MPMediaItemPropertyPlaybackDuration
import platform.MediaPlayer.MPMediaItemPropertyTitle
import platform.MediaPlayer.MPNowPlayingInfoCenter
import platform.MediaPlayer.MPNowPlayingInfoPropertyElapsedPlaybackTime
import platform.MediaPlayer.MPNowPlayingInfoPropertyPlaybackRate
import platform.MediaPlayer.MPNowPlayingInfoPropertyPlaybackQueueCount
import platform.MediaPlayer.MPNowPlayingInfoPropertyPlaybackQueueIndex
import platform.MediaPlayer.MPNowPlayingPlaybackStatePaused
import platform.MediaPlayer.MPNowPlayingPlaybackStatePlaying
import platform.MediaPlayer.MPNowPlayingPlaybackStateStopped
import platform.MediaPlayer.MPRemoteCommand
import platform.MediaPlayer.MPRemoteCommandCenter
import platform.MediaPlayer.MPRemoteCommandHandlerStatusSuccess
import platform.UIKit.UIImage
import kotlin.time.TimeSource

private const val TAG = "IosPlayer"

/**
 * Lock screen, Control Center and headphone buttons: MPNowPlayingInfoCenter shows the track, and
 * MPRemoteCommandCenter's commands are turned into [SystemMediaCommandListener] calls.
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosSystemMediaControls : SystemMediaControls {
    private val infoCenter = MPNowPlayingInfoCenter.defaultCenter()
    private val commands = MPRemoteCommandCenter.sharedCommandCenter()
    private val registered = mutableListOf<Pair<MPRemoteCommand, Any>>()
    private val info = mutableMapOf<Any?, Any?>()

    private var artworkUrl: String? = null
    private var isPlaying = false
    private var lastElapsed = 0.0
    private var lastRate = 0.0
    private var lastPush = TimeSource.Monotonic.markNow()

    override fun setCommandListener(listener: SystemMediaCommandListener) {
        removeTargets()
        fun add(
            command: MPRemoteCommand,
            action: () -> Unit,
        ) {
            command.enabled = true
            val token =
                command.addTargetWithHandler { _ ->
                    action()
                    MPRemoteCommandHandlerStatusSuccess
                }
            registered += command to token
        }
        add(commands.playCommand) { listener.onPlayPause() }
        add(commands.pauseCommand) { listener.onPlayPause() }
        add(commands.togglePlayPauseCommand) { listener.onPlayPause() }
        add(commands.nextTrackCommand) { listener.onNext() }
        add(commands.previousTrackCommand) { listener.onPrevious() }
        val seek =
            commands.changePlaybackPositionCommand.addTargetWithHandler { event ->
                (event as? MPChangePlaybackPositionCommandEvent)?.let { listener.onSeekTo(it.positionTime) }
                MPRemoteCommandHandlerStatusSuccess
            }
        registered += commands.changePlaybackPositionCommand to seek
    }

    override suspend fun setNowPlaying(info: SystemNowPlaying) {
        this.info[MPMediaItemPropertyTitle] = info.title
        this.info[MPMediaItemPropertyArtist] = info.artists?.joinToString(", ") ?: ""
        this.info[MPMediaItemPropertyAlbumTitle] = info.album ?: ""
        this.info[MPMediaItemPropertyPlaybackDuration] = info.durationSeconds
        this.info[MPNowPlayingInfoPropertyElapsedPlaybackTime] = info.elapsedSeconds
        this.info[MPNowPlayingInfoPropertyPlaybackRate] = if (isPlaying) 1.0 else 0.0
        this.info[MPNowPlayingInfoPropertyPlaybackQueueIndex] = info.queueIndex
        this.info[MPNowPlayingInfoPropertyPlaybackQueueCount] = info.queueCount
        this.info.remove(MPMediaItemPropertyArtwork)
        artworkUrl = info.artworkUrl
        lastElapsed = info.elapsedSeconds
        lastPush = TimeSource.Monotonic.markNow()
        push()
        applyEnabled(info.hasNext, info.hasPrevious, info.canSeek)

        val url = info.artworkUrl
        if (!url.isNullOrEmpty()) {
            val image = fetchImage(url) ?: return
            // The song may have changed while the picture downloaded.
            if (artworkUrl != url) return
            this.info[MPMediaItemPropertyArtwork] = MPMediaItemArtwork(boundsSize = image.size) { _ -> image }
            push()
        }
    }

    override fun setPlaying(isPlaying: Boolean) {
        this.isPlaying = isPlaying
        info[MPNowPlayingInfoPropertyPlaybackRate] = if (isPlaying) 1.0 else 0.0
        infoCenter.playbackState = if (isPlaying) MPNowPlayingPlaybackStatePlaying else MPNowPlayingPlaybackStatePaused
        push()
    }

    override fun setCommandsEnabled(
        isPlaying: Boolean,
        hasNext: Boolean,
        hasPrevious: Boolean,
        canSeek: Boolean,
    ) {
        applyEnabled(hasNext, hasPrevious, canSeek)
    }

    override fun setElapsed(
        positionSeconds: Double,
        rate: Double,
    ) {
        // The system extrapolates from (elapsed, rate), so it only needs telling when the position left that line.
        val rateNow = if (isPlaying) rate else 0.0
        val expected = lastElapsed + lastPush.elapsedNow().inWholeMilliseconds / 1000.0 * lastRate
        val drifted = kotlin.math.abs(positionSeconds - expected) > 1.0 || rateNow != lastRate
        if (!drifted && lastPush.elapsedNow().inWholeSeconds < 10) return
        lastElapsed = positionSeconds
        lastRate = rateNow
        lastPush = TimeSource.Monotonic.markNow()
        info[MPNowPlayingInfoPropertyElapsedPlaybackTime] = positionSeconds
        info[MPNowPlayingInfoPropertyPlaybackRate] = rateNow
        push()
    }

    override fun release() {
        removeTargets()
        info.clear()
        artworkUrl = null
        infoCenter.nowPlayingInfo = null
        infoCenter.playbackState = MPNowPlayingPlaybackStateStopped
    }

    private fun push() {
        infoCenter.nowPlayingInfo = info.toMap()
    }

    private fun applyEnabled(
        hasNext: Boolean,
        hasPrevious: Boolean,
        canSeek: Boolean,
    ) {
        commands.nextTrackCommand.enabled = hasNext
        commands.previousTrackCommand.enabled = hasPrevious
        commands.changePlaybackPositionCommand.enabled = canSeek
    }

    private fun removeTargets() {
        registered.forEach { (command, token) -> command.removeTarget(token) }
        registered.clear()
    }

    private suspend fun fetchImage(url: String): UIImage? =
        try {
            withContext(Dispatchers.Default) {
                val bytes = IosAudioHttp.client.get(url).readRawBytes()
                bytes.usePinned { UIImage.imageWithData(NSData.create(bytes = it.addressOf(0), length = bytes.size.toULong())) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Logger.d(TAG, "Artwork not loaded: ${e::class.simpleName}")
            null
        }
}
