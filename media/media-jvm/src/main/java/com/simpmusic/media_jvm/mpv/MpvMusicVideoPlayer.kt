package com.simpmusic.media_jvm.mpv

import com.maxrave.common.MERGING_DATA_TYPE
import com.maxrave.domain.data.player.AppOnScreen
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.mediaservice.musicvideo.AudioMatcher
import com.maxrave.domain.mediaservice.musicvideo.AudioPrints
import com.maxrave.domain.mediaservice.musicvideo.MusicVideoPlayer
import com.maxrave.domain.mediaservice.musicvideo.SongVideoMap
import com.maxrave.domain.mediaservice.musicvideo.VideoFollow
import com.maxrave.domain.mediaservice.musicvideo.audioPrintsOf
import com.maxrave.domain.mediaservice.musicvideo.linkHasExpired
import com.maxrave.domain.mediaservice.player.MediaPlayerInterface
import com.maxrave.domain.repository.StreamRepository
import com.maxrave.logger.Logger
import com.simpmusic.media_jvm.download.getDownloadPath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.lastOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.math.abs

private const val TAG = "MusicVideo"
private const val MAX_RETRIES = 3

// How often the song's position is read; the video is corrected every [VideoFollow.FOLLOW_EVERY_MS].
private const val READ_EVERY_MS = 50L

// A jump that never comes back is given up on, or the video would never be corrected again.
private const val SEEK_GIVE_UP_MS = 9_000L

// A load that has shown nothing for this long is taken as failed.
private const val LOAD_GIVE_UP_MS = 15_000L
private const val LOAD_CHECK_MS = 500L

// Frames have to be taken from mpv even before a view has asked for a size, or it waits on each one.
private const val IDLE_WIDTH = 160
private const val IDLE_HEIGHT = 90

private const val START_SECONDS = 60
private const val WHOLE_SECONDS = 10 * 60
private const val LISTEN_TIMEOUT_MS = 90_000L
private const val KEPT_PRINTS = 8

/**
 * Desktop's [MusicVideoPlayer], the twin of Android's MusicVideoPlayerImpl: a second mpv handle with no
 * audio holding the song's music video, following the song.
 *
 * Every field and every call into the handle is confined to [scope], the single player thread.
 */
class MpvMusicVideoPlayer(
    private val scope: CoroutineScope,
    private val song: MediaPlayerInterface,
    private val dataStoreManager: DataStoreManager,
    private val streamRepository: StreamRepository,
) : MusicVideoPlayer {
    private val _readyVideoId = MutableStateFlow<String?>(null)
    override val readyVideoId: StateFlow<String?> = _readyVideoId.asStateFlow()

    private val _videoFrames = MutableStateFlow<MpvVideoFrameSource?>(null)

    /** The pictures of the video that is loaded, for the views to draw. */
    val videoFrames: StateFlow<MpvVideoFrameSource?> = _videoFrames.asStateFlow()

    private var songId: String? = null
    private var videoId: String? = null
    private var timing: SongVideoMap? = null
    private var handle: MpvPlayer? = null
    private var loading: Job? = null
    private var givingUp: Job? = null
    private var following: Job? = null
    private var follower = VideoFollow()
    private val songPosition = SteadyPosition()
    private var songAtMs = 0L
    private var retries = 0
    private var speed = 1f
    private var handlePlaying = false
    // When the load or jump now under way was asked for, or 0.
    private var seekingSince = 0L
    private var settledFor: String? = null
    private val links = HashMap<String, String>()

    @Volatile
    private var cachePercent = 100f

    override fun show(
        songId: String,
        videoId: String,
        timing: SongVideoMap?,
    ) {
        scope.launch {
            this@MpvMusicVideoPlayer.songId = songId
            if (timing !== this@MpvMusicVideoPlayer.timing) settledFor = null
            this@MpvMusicVideoPlayer.timing = timing
            if (this@MpvMusicVideoPlayer.videoId != videoId) {
                this@MpvMusicVideoPlayer.videoId = videoId
                settledFor = null
                retries = 0
                // The last video's picture must not stand in for this one while it loads.
                release()
                load(videoId)
            }
            if (following?.isActive != true) following = scope.launch { keepFollowing() }
        }
    }

    override fun rest() {
        scope.launch {
            following?.cancel()
            following = null
            handlePlaying = false
            handle?.pause()
        }
    }

    override fun hide() {
        scope.launch {
            following?.cancel()
            following = null
            songId = null
            videoId = null
            timing = null
            release()
        }
    }

    private fun release() {
        loading?.cancel()
        loading = null
        givingUp?.cancel()
        _readyVideoId.value = null
        _videoFrames.value = null
        handle?.release()
        handle = null
    }

    private fun load(id: String) {
        loading?.cancel()
        givingUp?.cancel()
        loading =
            scope.launch {
                val link = linkOf(id) ?: return@launch failed(id, "no video stream")
                handle?.release()
                handle = null
                _videoFrames.value = null
                val player = MpvPlayer.create(audioOnly = false, silent = true)
                val frames = player?.videoFrames
                if (player == null || frames == null) {
                    player?.release()
                    _readyVideoId.value = null
                    return@launch
                }
                handle = player
                follower = VideoFollow()
                speed = 1f
                cachePercent = 100f
                seekingSince = nowMs()
                // Rested while the link was being fetched, it loads paused.
                handlePlaying = following?.isActive == true && song.isPlaying && AppOnScreen.onScreen.value
                frames.requestSize(this@MpvMusicVideoPlayer, IDLE_WIDTH, IDLE_HEIGHT)
                player.setEventListener(listener)
                player.setLooping(true)
                follower.loading(nowMs())
                // Never logged: the link carries the listener's address.
                player.loadFile(
                    link,
                    startPaused = !handlePlaying,
                    startMs = (targetMs(song.currentPosition) ?: 0L).coerceAtLeast(0L),
                    chunked = true,
                )
                _videoFrames.value = frames
                givingUp = scope.launch { giveUpIfNothingShows(id) }
            }
    }

    // Some failures say nothing: no error and no picture. Cancelled once a picture shows. Time spent
    // rested does not count; a paused handle still shows its first picture.
    private suspend fun giveUpIfNothingShows(id: String) {
        var waited = 0L
        while (waited < LOAD_GIVE_UP_MS) {
            delay(LOAD_CHECK_MS)
            if (following?.isActive == true) waited += LOAD_CHECK_MS
        }
        failed(id, "no picture in ${LOAD_GIVE_UP_MS / 1000} s")
    }

    private val listener =
        object : MpvPlayerEventAdapter() {
            // On mpv's event thread: everything goes back to the player thread.
            override fun restarted(player: MpvPlayer) {
                scope.launch {
                    if (player !== handle) return@launch
                    player.clearStart()
                    seekingSince = 0L
                    givingUp?.cancel()
                    retries = 0
                    follower.ready(nowMs())
                    _readyVideoId.value = videoId
                }
            }

            override fun buffering(
                player: MpvPlayer,
                newCache: Float,
            ) {
                if (!player.isReleased) cachePercent = newCache
            }

            override fun error(player: MpvPlayer) {
                scope.launch {
                    if (player !== handle) return@launch
                    failed(videoId ?: return@launch, "mpv error")
                }
            }
        }

    // A link can be refused or cut off part way: asked for afresh, a few times.
    private fun failed(
        id: String,
        why: String,
    ) {
        Logger.w(TAG, "Video $id failed: $why")
        links.remove(id)
        _readyVideoId.value = null
        // Given up: nothing is left downloading.
        if (retries++ >= MAX_RETRIES) return release()
        load(id)
    }

    private suspend fun linkOf(id: String): String? =
        links[id]?.takeIf { !linkHasExpired(it, System.currentTimeMillis()) }
            ?: streamRepository.getStream(dataStoreManager, id, isDownloading = false, isVideo = true).lastOrNull()?.also { links[id] = it }

    // [at] is the song's position.
    private fun targetMs(at: Long): Long? {
        // Between two songs the player may already be on the next one while this still holds the last.
        if (song.currentMediaItem?.mediaId != songId) return null
        return timing?.videoMsAt(at) ?: at
    }

    private suspend fun keepFollowing() {
        var sinceFollowed = VideoFollow.FOLLOW_EVERY_MS
        while (scope.isActive) {
            val playing = song.isPlaying && AppOnScreen.onScreen.value
            songAtMs = songPosition.update(song.currentPosition, nowMs(), playing, song.playbackParameters.speed)
            if (sinceFollowed >= VideoFollow.FOLLOW_EVERY_MS) {
                sinceFollowed = 0L
                follow(playing)
            }
            // Nothing moves while paused or off screen, so there is nothing to read as often.
            val wait = if (playing) READ_EVERY_MS else VideoFollow.FOLLOW_EVERY_MS
            delay(wait)
            sinceFollowed += wait
        }
    }

    private fun follow(playing: Boolean) {
        val player = handle ?: return
        if (handlePlaying != playing) {
            handlePlaying = playing
            if (playing) player.play() else player.pause()
        }
        val step =
            follower.step(
                nowMs = nowMs(),
                playing = playing,
                songSpeed = song.playbackParameters.speed,
                targetMs = targetMs(songAtMs),
                timed = timing != null,
                durationMs = player.length,
                positionMs = player.time,
                buffering = (seekingSince != 0L && nowMs() - seekingSince < SEEK_GIVE_UP_MS) || cachePercent < 100f,
            )
        if (playing && step.inStep && settledFor != videoId) {
            settledFor = videoId
            Logger.i(TAG, "$videoId in step at $songAtMs ms, off by ${step.driftMs} ms")
        }
        step.seekToMs?.let {
            seekingSince = nowMs()
            player.seekTo(it)
        }
        step.speed?.let {
            if (abs(it - speed) >= VideoFollow.SPEED_STEP) {
                speed = it
                player.setRate(it)
            }
        }
    }

    private fun nowMs(): Long = System.nanoTime() / 1_000_000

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
                withContext(Dispatchers.Default) { AudioMatcher.match(here, there) }
            }
        }

    private suspend fun printsOf(
        id: String,
        seconds: Int,
    ): AudioPrints? {
        val key = "$id/$seconds"
        prints[key]?.let { return it }
        var pcm: File? = null
        return try {
            val file = File.createTempFile("simpmusic-listen", ".pcm").also { pcm = it }
            val decoded =
                withTimeoutOrNull(LISTEN_TIMEOUT_MS) {
                    val url = audioUrlOf(id) ?: return@withTimeoutOrNull false
                    MpvPcmDecoder.decode(url, file, LISTEN_FILTERS, LISTEN_TIMEOUT_MS, TAG, lengthSeconds = seconds)
                }
            if (decoded != true) return null
            audioPrintsOf(MpvPcmDecoder.read(file))?.also {
                prints[key] = it
                if (prints.size > KEPT_PRINTS) prints.remove(prints.keys.first())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(TAG, "Couldn't listen to $id: ${e.message}")
            null
        } finally {
            pcm?.delete()
        }
    }

    /** The recording's sound alone: a download first, then the stored link, then a fresh one. */
    private suspend fun audioUrlOf(id: String): String? {
        File(getDownloadPath())
            .listFiles()
            ?.firstOrNull { it.name.contains(id) && !it.name.contains(MERGING_DATA_TYPE.VIDEO) && it.length() > 0 }
            ?.let { return it.absolutePath }
        val stored = streamRepository.getNewFormat(id).lastOrNull()?.audioUrl?.takeIf { it.isNotEmpty() }
        if (stored != null && streamRepository.is403Url(stored).firstOrNull() == false) return stored
        return streamRepository.getStream(dataStoreManager, id, isDownloading = false, isVideo = false).lastOrNull()
    }
}

// Mono at the rate AudioPrints works in.
private val LISTEN_FILTERS = "lavfi=[aresample=${AudioPrints.SampleRate},aformat=sample_fmts=s16:channel_layouts=mono]"
