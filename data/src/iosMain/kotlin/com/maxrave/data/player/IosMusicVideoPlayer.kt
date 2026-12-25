@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.maxrave.data.player

import com.maxrave.common.ITAG
import com.maxrave.data.network.isOnMeteredNetwork
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.manager.NetworkPrefs
import com.maxrave.domain.mediaservice.musicvideo.AudioMatcher
import com.maxrave.domain.mediaservice.musicvideo.AudioPrints
import com.maxrave.domain.mediaservice.musicvideo.MusicVideoPlayer
import com.maxrave.domain.mediaservice.musicvideo.SongVideoMap
import com.maxrave.domain.mediaservice.musicvideo.VideoFollow
import com.maxrave.domain.mediaservice.musicvideo.audioPrintsOf
import com.maxrave.domain.repository.StreamRepository
import com.maxrave.logger.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerActionAtItemEndNone
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemStatusFailed
import platform.AVFoundation.AVPlayerItemStatusReadyToPlay
import platform.AVFoundation.AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate
import platform.AVFoundation.actionAtItemEnd
import platform.AVFoundation.allowsExternalPlayback
import platform.AVFoundation.currentItem
import platform.AVFoundation.currentTime
import platform.AVFoundation.duration
import platform.AVFoundation.muted
import platform.AVFoundation.pause
import platform.AVFoundation.preferredMaximumResolution
import platform.AVFoundation.rate
import platform.AVFoundation.replaceCurrentItemWithPlayerItem
import platform.AVFoundation.seekToTime
import platform.AVFoundation.timeControlStatus
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMakeWithSeconds
import platform.Foundation.NSURL
import kotlin.math.abs
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * A second, silent AVPlayer holding the music video of the song that is playing: Android's
 * MusicVideoPlayerImpl (core/media/media3), after Mochy Music (github.com/realidkroo/Mochy-Music,
 * GPL-3.0). The song keeps its own player and its own sound; this one only follows it, by playing a
 * touch faster or slower and jumping when it is far off.
 *
 * Touched on the main thread only, like the views that show it.
 */
class IosMusicVideoPlayer internal constructor(
    private val song: AvPlayerAdapter,
    private val streams: StreamRepository,
    private val dataStore: DataStoreManager,
    private val cache: IosAudioCache,
) : MusicVideoPlayer {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _readyVideoId = MutableStateFlow<String?>(null)
    override val readyVideoId: StateFlow<String?> = _readyVideoId.asStateFlow()

    private var songId: String? = null
    private var videoId: String? = null
    private var timing: SongVideoMap? = null
    private var following: Job? = null
    private var loading: Job? = null
    private var retries = 0
    private var seeking: TimeMark? = null
    private val follower = VideoFollow()
    private val clock = TimeSource.Monotonic.markNow()

    // Logged once per video and timing: how closely the picture follows, which nothing else shows.
    private var settledFor: String? = null

    /** The player a view of the music video shows. */
    val player: AVPlayer by lazy {
        AVPlayer().apply {
            muted = true
            actionAtItemEnd = AVPlayerActionAtItemEndNone
            allowsExternalPlayback = false
        }
    }

    override fun show(
        songId: String,
        videoId: String,
        timing: SongVideoMap?,
    ) {
        this.songId = songId
        if (timing !== this.timing) settledFor = null
        this.timing = timing
        if (this.videoId != videoId) {
            this.videoId = videoId
            settledFor = null
            _readyVideoId.value = null
            retries = 0
            load(videoId)
        }
        if (following?.isActive != true) {
            following =
                scope.launch {
                    while (isActive) {
                        follow()
                        delay(VideoFollow.FOLLOW_EVERY_MS)
                    }
                }
        }
    }

    override fun rest() {
        following?.cancel()
        following = null
        if (videoId != null) player.pause()
    }

    override fun hide() {
        following?.cancel()
        following = null
        if (videoId == null) return
        loading?.cancel()
        songId = null
        videoId = null
        timing = null
        seeking = null
        _readyVideoId.value = null
        // Lets go of what was buffered; the player itself stays for the next song.
        player.pause()
        player.replaceCurrentItemWithPlayerItem(null)
    }

    private fun load(id: String) {
        loading?.cancel()
        seeking = null
        follower.loading(nowMs())
        player.pause()
        player.replaceCurrentItemWithPlayerItem(null)
        loading =
            scope.launch {
                try {
                    val url =
                        withContext(Dispatchers.IO) {
                            streams.getStream(dataStore, id, false, true, muxed = true).filterNotNull().firstOrNull()
                        } ?: error("No video stream")
                    val item = AVPlayerItem.playerItemWithURL(NSURL.URLWithString(IosStreamRelay.wrap(url)) ?: error("Invalid stream URL"))
                    val label =
                        dataStore.getString(NetworkPrefs.MOBILE_VIDEO_QUALITY).first()?.takeIf { isOnMeteredNetwork() && it.isNotEmpty() }
                            ?: dataStore.videoQuality.first()
                    videoSquare(label)?.let { item.preferredMaximumResolution = it }
                    player.replaceCurrentItemWithPlayerItem(item)
                    targetMs()?.let { seek(it.coerceAtLeast(0L)) }
                    while (item.status != AVPlayerItemStatusReadyToPlay && item.status != AVPlayerItemStatusFailed) delay(100)
                    if (item.status == AVPlayerItemStatusFailed) error(item.error?.localizedDescription ?: "Playback failed")
                    follower.ready(nowMs())
                    _readyVideoId.value = id
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    // Never the link: it carries the listener's address.
                    Logger.w(TAG, "Video $id failed: ${error.message}")
                    if (retries++ < MAX_RETRIES) {
                        delay(RETRY_AFTER_MS)
                        load(id)
                    } else {
                        _readyVideoId.value = null
                    }
                }
            }
    }

    private fun targetMs(): Long? {
        // Between two songs the player may already be on the next one while this still holds the last.
        if (song.currentMediaItem?.mediaId != songId) return null
        val at = song.currentPosition
        return timing?.videoMsAt(at) ?: at
    }

    private fun follow() {
        if (loading?.isActive == true) return
        val item = player.currentItem ?: return
        // A link that stopped working partway through.
        if (item.status == AVPlayerItemStatusFailed) {
            val id = videoId ?: return
            if (retries++ < MAX_RETRIES) load(id) else _readyVideoId.value = null
            return
        }
        val playing = song.isPlaying
        if (!playing && player.rate != 0f) player.pause()
        val seconds = CMTimeGetSeconds(item.duration)
        val step =
            follower.step(
                nowMs = nowMs(),
                playing = playing,
                songSpeed = song.playbackParameters.speed,
                targetMs = targetMs(),
                timed = timing != null,
                durationMs = if (seconds.isNaN() || seconds.isInfinite()) 0L else (seconds * 1000).toLong(),
                positionMs = (CMTimeGetSeconds(player.currentTime()) * 1000).toLong(),
                // A jump that never reports back stops holding things up after a while.
                buffering =
                    seeking?.let { it.elapsedNow().inWholeMilliseconds < SEEK_GIVE_UP_MS } == true ||
                        player.timeControlStatus == AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate,
            )
        if (playing && step.inStep && settledFor != videoId) {
            settledFor = videoId
            Logger.i(TAG, "$videoId in step at ${song.currentPosition} ms, off by ${step.driftMs} ms")
        }
        step.seekToMs?.let(::seek)
        if (playing) step.speed?.let(::setRate)
    }

    // Counted from 1: the follower reads 0 as "nothing is loading".
    private fun nowMs(): Long = clock.elapsedNow().inWholeMilliseconds + 1

    // Also starts it: a paused AVPlayer plays as soon as it is given a rate.
    private fun setRate(value: Float) {
        if (abs(value - player.rate) >= VideoFollow.SPEED_STEP) player.rate = value
    }

    private fun seek(positionMs: Long) {
        val started = TimeSource.Monotonic.markNow()
        seeking = started
        val tolerance = CMTimeMakeWithSeconds(SEEK_TOLERANCE_MS / 1000.0, 1000)
        player.seekToTime(
            CMTimeMakeWithSeconds(positionMs / 1000.0, 1000),
            toleranceBefore = tolerance,
            toleranceAfter = tolerance,
        ) { finished ->
            scope.launch {
                if (seeking != started) return@launch
                seeking = null
                if (finished) follower.ready(nowMs())
            }
        }
    }

    // One recording at a time: listening must not compete with the song for the network and the decoder.
    private val listening = Mutex()
    private val prints = LinkedHashMap<String, AudioPrints>()

    override suspend fun matchBySound(
        songId: String,
        videoId: String,
        start: Boolean,
    ): SongVideoMap? =
        listening.withLock {
            val here = printsOf(songId, start, temporary = false) ?: return@withLock null
            val there = printsOf(videoId, start, temporary = true) ?: return@withLock null
            withContext(Dispatchers.Default) { AudioMatcher.match(here, there) }
        }

    private suspend fun printsOf(
        id: String,
        start: Boolean,
        temporary: Boolean,
    ): AudioPrints? {
        prints["$id/$start"]?.let { return it }
        return try {
            val pcm =
                withTimeoutOrNull(LISTEN_TIMEOUT_MS) {
                    cache.sound(id, audioDownloadPath(id), temporary) {
                        withContext(Dispatchers.IO) {
                            val keepItag = cache.partialItag(id)?.takeIf { it !in ITAG.VIDEO }
                            streams
                                .getStream(dataStore, id, false, false, audioMimeType = "audio/mp4", keepItag = keepItag)
                                .filterNotNull()
                                .firstOrNull()
                                ?.takeIf { !it.contains(".m3u8") }
                        }
                    }
                } ?: return null
            // Both lengths from one listen: the whole is asked for right after the start.
            val made =
                withContext(Dispatchers.Default) {
                    listOf(true to START_SECONDS, false to WHOLE_SECONDS).mapNotNull { (isStart, seconds) ->
                        audioPrintsOf(pcm.copyOf(minOf(pcm.size, seconds * AudioPrints.SampleRate)))?.let { "$id/$isStart" to it }
                    }
                }
            prints.putAll(made)
            while (prints.size > KEPT_PRINTS) prints.remove(prints.keys.first())
            prints["$id/$start"]
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(TAG, "Couldn't listen to $id: ${e.message}")
            null
        }
    }

    private companion object {
        const val TAG = "MusicVideo"

        const val MAX_RETRIES = 3
        const val RETRY_AFTER_MS = 1_000L

        const val SEEK_TOLERANCE_MS = 40.0
        const val SEEK_GIVE_UP_MS = 9_000L

        // The start is quick and lines up any intro; the whole finds the cuts and skits further on.
        const val START_SECONDS = 60
        const val WHOLE_SECONDS = 10 * 60
        const val LISTEN_TIMEOUT_MS = 90_000L
        const val KEPT_PRINTS = 8
    }
}
