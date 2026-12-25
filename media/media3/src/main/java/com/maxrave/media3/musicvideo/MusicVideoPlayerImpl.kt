package com.maxrave.media3.musicvideo

import android.content.Context
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.mediaservice.musicvideo.AudioMatcher
import com.maxrave.domain.mediaservice.musicvideo.AudioPrints
import com.maxrave.domain.mediaservice.musicvideo.MusicVideoPlayer
import com.maxrave.domain.mediaservice.musicvideo.SongVideoMap
import com.maxrave.domain.mediaservice.musicvideo.audioPrintsOf
import com.maxrave.domain.mediaservice.player.MediaPlayerInterface
import com.maxrave.domain.repository.StreamRepository
import com.maxrave.logger.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.lastOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * A second, silent player holding the music video of the song that is playing, after Mochy Music's
 * YouTubeVideoSession and VideoAudioSync (github.com/realidkroo/Mochy-Music, GPL-3.0). The song keeps its
 * own player and its own sound; this one only follows it, by playing a touch faster or slower and jumping
 * when it is far off.
 *
 * Touched on the main thread only, like the views that show it.
 */
@OptIn(UnstableApi::class)
internal class MusicVideoPlayerImpl(
    private val context: Context,
    private val song: MediaPlayerInterface,
    private val network: DataSource.Factory,
    private val songAudio: DataSource.Factory,
    private val streamRepository: StreamRepository,
    private val dataStoreManager: DataStoreManager,
    private val scope: CoroutineScope,
) : MusicVideoPlayer {
    private val _readyVideoId = MutableStateFlow<String?>(null)
    override val readyVideoId: StateFlow<String?> = _readyVideoId.asStateFlow()

    private var songId: String? = null
    private var videoId: String? = null
    private var timing: SongVideoMap? = null
    private var following: Job? = null
    private var retries = 0
    private var seekStartedAt = 0L
    private var seekLatencyMs = 600.0
    private var speed = 1f

    // Logged once per video and timing: how closely the picture follows, which nothing else shows.
    private var settledFor: String? = null

    private val links = ConcurrentHashMap<String, String>()

    val player: ExoPlayer by lazy {
        ExoPlayer
            // A decoder that will not start (the song's own video may still hold one) hands over to the next.
            .Builder(context, DefaultRenderersFactory(context).setEnableDecoderFallback(true))
            .setLoadControl(
                DefaultLoadControl
                    .Builder()
                    .setBufferDurationsMs(12_000, 40_000, 800, 1_600)
                    .setTargetBufferBytes(12 * 1024 * 1024)
                    .build(),
            ).build()
            .apply {
                volume = 0f
                repeatMode = Player.REPEAT_MODE_ONE
                setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
                trackSelectionParameters = trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build()
                addListener(listener)
            }
    }

    private val listener =
        object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState != Player.STATE_READY) return
                if (seekStartedAt != 0L) {
                    // How long a jump takes on this connection, so the next one aims that far ahead.
                    seekLatencyMs = seekLatencyMs * 0.6 + (SystemClock.elapsedRealtime() - seekStartedAt) * 0.4
                    seekStartedAt = 0L
                }
                retries = 0
                _readyVideoId.value = videoId
            }

            override fun onPlayerError(error: PlaybackException) {
                val id = videoId ?: return
                Logger.w(TAG, "Video $id failed: ${error.errorCodeName}")
                links.remove(id)
                if (retries++ >= MAX_RETRIES) {
                    _readyVideoId.value = null
                    return
                }
                load(id)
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
                scope.launch(Dispatchers.Main) {
                    while (isActive) {
                        follow()
                        delay(FOLLOW_EVERY_MS)
                    }
                }
        }
    }

    override fun rest() {
        following?.cancel()
        following = null
        if (videoId != null) player.playWhenReady = false
    }

    override fun hide() {
        following?.cancel()
        following = null
        if (videoId == null) return
        songId = null
        videoId = null
        timing = null
        _readyVideoId.value = null
        // Lets go of the decoder and what was buffered; the player itself stays for the next song.
        player.stop()
        player.clearMediaItems()
    }

    private fun load(id: String) {
        val source =
            ProgressiveMediaSource
                .Factory(ResolvingDataSource.Factory(network) { spec -> spec.withUri(linkOf(id).toUri()) })
                .createMediaSource(MediaItem.Builder().setMediaId(id).setUri("$SCHEME://$id").build())
        seekStartedAt = SystemClock.elapsedRealtime()
        player.setMediaSource(source, (targetMs() ?: 0L).coerceAtLeast(0L))
        player.prepare()
    }

    // On the loading thread. Never logged: the link carries the listener's address.
    private fun linkOf(id: String): String =
        links[id]?.takeIf { !it.hasExpired() }
            ?: runBlocking(Dispatchers.IO) {
                streamRepository.getStream(dataStoreManager, id, isDownloading = false, isVideo = true).lastOrNull()
            }?.also { links[id] = it }
            ?: throw IOException("No video stream for $id")

    private fun String.hasExpired(): Boolean {
        val expires = EXPIRES.find(this)?.groupValues?.get(1)?.toLongOrNull() ?: return false
        return expires * 1000 < System.currentTimeMillis() + 60_000
    }

    private fun targetMs(): Long? {
        // Between two songs the player may already be on the next one while this still holds the last.
        if (song.currentMediaItem?.mediaId != songId) return null
        val at = song.currentPosition
        return timing?.videoMsAt(at) ?: at
    }

    private fun follow() {
        val p = player
        val playing = song.isPlaying
        if (p.playWhenReady != playing) p.playWhenReady = playing
        val songSpeed = song.playbackParameters.speed
        val target = targetMs()
        val duration = p.duration
        // Past either end of the video, or with nothing to go by, it just plays on.
        if (target == null || duration <= 0L || (timing != null && target !in 0..duration)) return setSpeed(songSpeed)
        // With no timing a video shorter than the song starts over with it.
        val wanted = if (timing == null) target % duration else target
        val now = SystemClock.elapsedRealtime()
        // Jumping again while it loads would throw away what is on its way.
        if (p.playbackState == Player.STATE_BUFFERING) {
            if (seekStartedAt != 0L && now - seekStartedAt > SEEK_GIVE_UP_MS) seekStartedAt = 0L
            return
        }
        val drift = p.currentPosition - wanted
        if (playing && abs(drift) < SETTLED_MS && settledFor != videoId) {
            settledFor = videoId
            Logger.i(TAG, "$videoId in step at ${song.currentPosition} ms, off by $drift ms")
        }
        if (abs(drift) > JUMP_AT_MS) {
            val lead = if (playing) (seekLatencyMs * songSpeed).toLong().coerceIn(0L, MAX_LEAD_MS) else 0L
            seekStartedAt = now
            p.seekTo((wanted + lead).coerceAtMost(duration - 1L))
            return setSpeed(songSpeed)
        }
        val nudge = if (!playing || abs(drift) < SETTLED_MS) 0f else (-drift / CATCH_UP_MS).coerceIn(-MAX_NUDGE, MAX_NUDGE)
        setSpeed(songSpeed * (1f + nudge))
    }

    private fun setSpeed(value: Float) {
        if (abs(value - speed) < 0.004f) return
        speed = value
        player.setPlaybackSpeed(value)
    }

    // One recording at a time: listening must not compete with the song for the network and the decoder.
    private val listening = Mutex()
    private val prints = LinkedHashMap<String, AudioPrints>()

    override suspend fun matchBySound(
        songId: String,
        videoId: String,
        start: Boolean,
    ): SongVideoMap? =
        withContext(Dispatchers.IO) {
            val seconds = if (start) START_SECONDS else WHOLE_SECONDS
            listening.withLock {
                val here = printsOf(songId, seconds) ?: return@withLock null
                val there = printsOf(videoId, seconds) ?: return@withLock null
                AudioMatcher.match(here, there)
            }
        }

    private suspend fun printsOf(
        id: String,
        seconds: Int,
    ): AudioPrints? {
        val key = "$id/$seconds"
        prints[key]?.let { return it }
        return try {
            val sound = withTimeoutOrNull(LISTEN_TIMEOUT_MS) { decodeRecording(songAudio, id, streamRepository, seconds) } ?: return null
            audioPrintsOf(sound.pcm, sound.originMs)?.also {
                prints[key] = it
                if (prints.size > KEPT_PRINTS) prints.remove(prints.keys.first())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(TAG, "Couldn't listen to $id: ${e.message}")
            null
        }
    }

    private companion object {
        const val TAG = "MusicVideo"
        const val SCHEME = "simpmusic-video"
        val EXPIRES = Regex("""[?&/]expire[=/](\d+)""")

        const val MAX_RETRIES = 3
        const val FOLLOW_EVERY_MS = 250L

        // Further off than this and the picture jumps to the song instead of catching up.
        const val JUMP_AT_MS = 1_200L

        // This close counts as in step; a gap of CATCH_UP_MS is closed at the full nudge's pace.
        const val SETTLED_MS = 40L
        const val CATCH_UP_MS = 2_500f
        const val MAX_NUDGE = 0.12f

        const val SEEK_GIVE_UP_MS = 9_000L
        const val MAX_LEAD_MS = 3_000L

        // The start is quick and lines up any intro; the whole finds the cuts and skits further on.
        const val START_SECONDS = 60
        const val WHOLE_SECONDS = 10 * 60
        const val LISTEN_TIMEOUT_MS = 90_000L
        const val KEPT_PRINTS = 8
    }
}
