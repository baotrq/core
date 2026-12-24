package com.maxrave.data.mediaservice.ios

import com.maxrave.domain.data.player.GenericMediaItem
import com.maxrave.domain.data.player.GenericPlaybackParameters
import com.maxrave.domain.data.player.LiveStreamRegistry
import com.maxrave.domain.data.player.PlayerConstants
import com.maxrave.domain.data.player.PlayerError
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.mediaservice.player.MediaPlayerInterface
import com.maxrave.domain.mediaservice.player.MediaPlayerListener
import com.maxrave.domain.repository.StreamRepository
import com.maxrave.kotlinytmusicscraper.extractor.durationMsOfUrl
import com.maxrave.kotlinytmusicscraper.extractor.withoutUrls
import com.maxrave.logger.Logger
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemDidPlayToEndTimeNotification
import platform.AVFoundation.AVPlayerItemFailedToPlayToEndTimeNotification
import platform.AVFoundation.AVPlayerItemStatusFailed
import platform.AVFoundation.AVPlayerItemStatusReadyToPlay
import platform.AVFoundation.AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.asset
import platform.AVFoundation.currentItem
import platform.AVFoundation.resourceLoader
import platform.AVFoundation.error
import platform.AVFoundation.currentTime
import platform.AVFoundation.defaultRate
import platform.AVFoundation.duration
import platform.AVFoundation.forwardPlaybackEndTime
import platform.AVFoundation.loadedTimeRanges
import platform.AVFoundation.pause
import platform.AVFoundation.play
import platform.AVFoundation.rate
import platform.AVFoundation.replaceCurrentItemWithPlayerItem
import platform.AVFoundation.seekToTime
import platform.AVFoundation.setDefaultRate
import platform.AVFoundation.setRate
import platform.AVFoundation.setVolume
import platform.AVFoundation.timeControlStatus
import platform.AVFoundation.volume
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMake
import platform.CoreMedia.CMTimeMakeWithSeconds
import platform.CoreMedia.CMTimeRangeGetEnd
import platform.AVFoundation.CMTimeRangeValue
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.Foundation.NSValue
import platform.darwin.dispatch_queue_create
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private const val TAG = "IosPlayer"

/** The prepared next track is built this long before the current one ends. */
internal const val PREFETCH_LEAD_MS = 15_000L

/** Position not advancing for this long while playback should be running: reload the track. */
internal const val STALL_RELOAD_AFTER_MS = 12_000L

private const val MAX_RELOADS = 2
private const val POLL_MS = 100L

/**
 * [MediaPlayerInterface] on one AVPlayer. The playlist/shuffle/repeat semantics are [IosQueueModel]'s
 * (MpvPlayerAdapter's), the state machine and listener order are MpvPlayerAdapter's too, because the shared
 * player handler is written against them. Not implemented: crossfade, effects, video, downloads, Cast.
 *
 * Everything runs on the main thread (AVPlayer is driven from there): the scope below is
 * `Dispatchers.Main`, and listeners are told through it, like MpvPlayerAdapter's `notifyListeners`.
 * Byte loading for googlevideo audio happens off it, in [AudioResourceLoaderDelegate].
 *
 * One AVPlayer rather than AVQueuePlayer: shuffle, repeat, Play next, moves and removals all change what
 * plays next at any moment, and AVQueuePlayer's own queue would have to be kept in step with
 * [IosQueueModel] after each of them. Instead the next track's AVPlayerItem is built [PREFETCH_LEAD_MS]
 * before the end and swapped in with replaceCurrentItem, which leaves only the gap of one item swap.
 */
@OptIn(ExperimentalForeignApi::class)
class IosAvPlayerAdapter internal constructor(
    private val resolver: IosStreamResolver,
) : MediaPlayerInterface {
    constructor(
        dataStoreManager: DataStoreManager,
        streamRepository: StreamRepository,
    ) : this(RepositoryStreamResolver(dataStoreManager, streamRepository))

    private enum class InternalState { IDLE, PREPARING, READY, PLAYING, PAUSED, ENDED, ERROR }

    /** One track's AVFoundation objects. [delegate] is null for live HLS. */
    private class LoadedTrack(
        val videoId: String,
        val item: AVPlayerItem,
        val delegate: AudioResourceLoaderDelegate?,
        val isLive: Boolean,
        /**
         * The stream's real length, from its URL. AVPlayer cannot be asked: YouTube's audio file is a fragmented
         * MP4 whose header already states the full length, and AVFoundation adds the fragments on top of it,
         * so it reports every song as twice as long and plays silence through the second half.
         */
        val durationMs: Long?,
    ) {
        val observers = mutableListOf<Any>()
        var readyHandled = false

        // How far the file's download had got at the last poll (see the watchdog).
        var downloadSeen = 0

        // The end of this track has been acted on. Two things can report it (AVPlayer's notification and the
        // position check in poll()); acting on both would skip a song.
        var endHandled = false

        // Where the track starts. Applied once the item is ready: a seek on an item still loading can stall it
        // before it has even read its header (seen on the paused launch restore).
        var startMs = 0L
    }

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val loaderScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val loaderQueue = dispatch_queue_create("com.baotrq.simpmusic.audio-loader", null)
    private val avPlayer = AVPlayer()
    private val queue = IosQueueModel()
    private val listeners = mutableListOf<MediaPlayerListener>()
    private val session =
        IosAudioSession(
            onInterruptionBegan = {
                if (internalState == InternalState.PLAYING || internalPlayWhenReady) {
                    resumeAfterInterruption = internalPlayWhenReady
                    pause()
                }
            },
            onInterruptionEnded = { shouldResume ->
                if (shouldResume && resumeAfterInterruption) play()
                resumeAfterInterruption = false
            },
            onOldDeviceUnavailable = {
                resumeAfterInterruption = false
                pause()
            },
        )

    private var resumeAfterInterruption = false
    private var internalState = InternalState.IDLE
    private var internalPlayWhenReady = true
    private var internalVolume = 1f
    private var internalSleepFade = 1f
    private var internalSpeed = 1f
    private var internalPitch = 1f

    private var cachedPosition = 0L
    private var cachedDuration = 0L
    private var cachedBufferedPosition = 0L
    private var cachedIsLoading = false

    private var loaded: LoadedTrack? = null
    private var preparedNext: LoadedTrack? = null
    private var loadJob: Job? = null
    private var prefetchJob: Job? = null
    private var pollJob: Job? = null
    private var pendingSeekMs = -1L
    private var trackCounter = 0

    private var retryCount = 0
    private var retryVideoId: String? = null

    // Stall watchdog: the last moment the position moved (or something legitimately reset the clock).
    private var progressMark: TimeMark = TimeSource.Monotonic.markNow()
    private var progressPositionMs = 0L

    // A failure happened while offline: hold the track (and the reload tries) until the network is back.
    private var waitingForNetwork = false

    init {
        scope.launch { IosNetworkMonitor.online.collect { online -> if (online) onNetworkBack() } }
    }

    // ========== Transport ==========

    override fun play() {
        scope.launch {
            when (internalState) {
                InternalState.READY, InternalState.ENDED, InternalState.PAUSED -> {
                    if (loaded == null) {
                        Logger.w(TAG, "play() with nothing loaded")
                        return@launch
                    }
                    if (internalState == InternalState.ENDED) {
                        seekPlayerTo(0L)
                        cachedPosition = 0L
                        loaded?.endHandled = false
                    }
                    session.activate()
                    applyRate()
                    avPlayer.play()
                    applyRate()
                    markProgress()
                    transitionToState(InternalState.PLAYING)
                    internalPlayWhenReady = true
                }
                InternalState.PREPARING -> {
                    if (!cachedIsLoading) {
                        cachedIsLoading = true
                        notifyListeners { onIsLoadingChanged(true) }
                    }
                    internalPlayWhenReady = true
                }
                InternalState.PLAYING -> {
                    internalPlayWhenReady = true
                    cachedIsLoading = false
                }
                // The tries ran out (or no URL resolved): Play tries the track again where it stopped,
                // as Media3 re-prepares an idle player on play.
                InternalState.ERROR -> {
                    val videoId = queue.current?.mediaId
                    if (videoId == null) {
                        Logger.w(TAG, "play() in state ERROR with nothing to reload")
                        return@launch
                    }
                    retryVideoId = videoId
                    retryCount = 0
                    internalPlayWhenReady = true
                    reloadCurrent("play after error")
                }
                else -> Logger.w(TAG, "play() in state $internalState")
            }
        }
    }

    override fun pause() {
        scope.launch {
            when (internalState) {
                InternalState.PLAYING, InternalState.READY -> {
                    avPlayer.pause()
                    transitionToState(InternalState.PAUSED)
                    internalPlayWhenReady = false
                }
                InternalState.PREPARING -> internalPlayWhenReady = false
                else -> Logger.w(TAG, "pause() in state $internalState")
            }
            // Playback has stopped, so a sleep-timer attenuation has served its purpose.
            if (internalSleepFade < 1f) {
                internalSleepFade = 1f
                applyVolume()
            }
        }
    }

    override fun stop() {
        scope.launch {
            avPlayer.pause()
            avPlayer.replaceCurrentItemWithPlayerItem(null)
            releaseLoaded()
            transitionToState(InternalState.IDLE)
            stopPolling()
        }
    }

    override fun seekTo(positionMs: Long) {
        if (isCurrentTrackLive()) return
        cachedPosition = positionMs
        scope.launch {
            val track = loaded
            if (loadJob?.isActive == true) {
                // Still resolving the URL: the new item starts from here.
                pendingSeekMs = positionMs
            } else if (track != null && !track.readyHandled) {
                // Attached but not loaded yet: it starts from here once ready.
                track.startMs = positionMs
            } else {
                seekPlayerTo(positionMs)
            }
            markProgress()
            notifyListeners { onSeeked(positionMs) }
        }
    }

    override fun seekTo(
        mediaItemIndex: Int,
        positionMs: Long,
    ) {
        if (mediaItemIndex !in queue.playlist.indices) return
        scope.launch {
            val shouldPlay = internalPlayWhenReady
            loadJob?.cancel()
            queue.index = mediaItemIndex
            queue.unpinCurrent()
            loadAndPlay(mediaItemIndex, positionMs, shouldPlay)
        }
    }

    override fun seekBack() = seekTo((cachedPosition - 5000).coerceAtLeast(0))

    override fun seekForward() = seekTo((cachedPosition + 5000).coerceAtMost(cachedDuration))

    override fun seekToNext() {
        scope.launch {
            if (queue.hasNext()) seekTo(queue.nextIndex(), 0)
        }
    }

    override fun seekToPrevious() {
        scope.launch {
            val thresholdMs = 3000L
            if (cachedPosition > thresholdMs && !isCurrentTrackLive()) {
                seekPlayerTo(0)
                cachedPosition = 0
            } else if (queue.hasPrevious()) {
                seekTo(queue.previousIndex(), 0)
            } else if (!isCurrentTrackLive()) {
                seekPlayerTo(0)
                cachedPosition = 0
            }
        }
    }

    override fun skipByUser(forward: Boolean) {
        if (internalPlayWhenReady) {
            if (forward) seekToNext() else seekToPrevious()
            return
        }
        scope.launch {
            val target =
                when {
                    forward -> if (queue.hasNext()) queue.nextIndex() else return@launch
                    cachedPosition > 3000L && !isCurrentTrackLive() -> null
                    queue.hasPrevious() -> queue.previousIndex()
                    else -> null
                }
            if (target == null) {
                seekTo(0)
                play()
            } else {
                // Recorded before the load starts, which reads it to decide whether to play.
                internalPlayWhenReady = true
                seekTo(target, 0)
            }
        }
    }

    override fun seekToPreviousMediaItem() {
        scope.launch {
            if (queue.hasPrevious()) seekTo(queue.previousIndex(), 0)
        }
    }

    override fun prepare() {
        if (queue.playlist.isNotEmpty() && queue.index >= 0) {
            scope.launch { loadAndPlay(queue.index, 0, false) }
        }
    }

    // ========== Media items ==========

    // The queue changes at once here, as in addMediaItem: the handler calls clear, set, a run of appends and
    // then seekTo(index) back to back on this same main thread, so a queue change left for later would land
    // after the appends and cut the queue back to one track (the launch restore then loaded nothing).
    override fun setMediaItem(mediaItem: GenericMediaItem) {
        loadJob?.cancel()
        dropPrepared()
        queue.setSingle(mediaItem)
        notifyTimelineChanged()
        scope.launch { loadAndPlay(0, 0, internalPlayWhenReady) }
    }

    override fun addMediaItem(mediaItem: GenericMediaItem) {
        queue.append(mediaItem)
        notifyTimelineChanged()
    }

    override fun addMediaItem(
        index: Int,
        mediaItem: GenericMediaItem,
    ) {
        if (queue.insert(index, mediaItem)) {
            dropPreparedIfStale()
            notifyTimelineChanged()
        }
    }

    override fun removeMediaItem(index: Int) {
        scope.launch {
            val (effect, _) = queue.remove(index)
            when (effect) {
                RemoveEffect.NONE -> return@launch
                RemoveEffect.CURRENT -> {
                    queue.unpinCurrent()
                    if (queue.index >= 0) {
                        loadAndPlay(queue.index, 0, internalPlayWhenReady)
                    } else {
                        clearCurrent()
                    }
                }
                else -> dropPreparedIfStale()
            }
            notifyTimelineChanged()
        }
    }

    override fun removeMediaItems(
        fromIndex: Int,
        toIndex: Int,
        onRemoved: (removedIds: List<String>) -> Unit,
    ) {
        scope.launch {
            val removed = queue.removeRange(fromIndex, toIndex)
            if (removed == null) {
                onRemoved(emptyList())
                return@launch
            }
            // Before anything else can run, so the caller cuts its copy of the queue in this same step.
            onRemoved(removed.map { it.mediaId })
            notifyTimelineChanged()
        }
    }

    override fun moveMediaItem(
        fromIndex: Int,
        toIndex: Int,
    ) {
        scope.launch {
            if (queue.move(fromIndex, toIndex)) {
                dropPreparedIfStale()
                notifyTimelineChanged()
            }
        }
    }

    override fun moveShuffledItem(
        fromShuffledIndex: Int,
        toShuffledIndex: Int,
    ) {
        scope.launch {
            if (queue.moveShuffled(fromShuffledIndex, toShuffledIndex)) {
                dropPreparedIfStale()
                notifyTimelineChanged()
            }
        }
    }

    override fun clearMediaItems() {
        // The queue at once (see setMediaItem); the player itself on the next main-thread turn, still ahead
        // of any load queued after this call.
        loadJob?.cancel()
        dropPrepared()
        queue.clear()
        notifyTimelineChanged()
        scope.launch { clearCurrent() }
    }

    override fun replaceMediaItem(
        index: Int,
        mediaItem: GenericMediaItem,
    ) {
        scope.launch {
            val replacedId = queue.playlist.getOrNull(index)?.mediaId
            if (!queue.replace(index, mediaItem)) return@launch
            if (preparedNext?.videoId == replacedId) dropPrepared()
            notifyTimelineChanged()
            if (index == queue.index) loadAndPlay(index, 0, internalPlayWhenReady)
        }
    }

    override fun getMediaItemAt(index: Int): GenericMediaItem? = queue.playlist.getOrNull(index)

    override fun getCurrentMediaTimeLine(): List<GenericMediaItem> = queue.timeline()

    override fun getUnshuffledIndex(shuffledIndex: Int): Int = queue.unshuffledIndex(shuffledIndex)

    // ========== State ==========

    override val isPlaying: Boolean get() = internalState == InternalState.PLAYING
    override val currentPosition: Long get() = cachedPosition
    override val duration: Long get() = cachedDuration
    override val bufferedPosition: Long get() = cachedBufferedPosition
    override val bufferedPercentage: Int
        get() {
            val dur = duration
            if (dur <= 0) return 0
            return ((bufferedPosition * 100) / dur).toInt().coerceIn(0, 100)
        }
    override val currentMediaItem: GenericMediaItem? get() = queue.current
    override val currentMediaItemIndex: Int get() = queue.index
    override val mediaItemCount: Int get() = queue.size
    override val contentPosition: Long get() = cachedPosition
    override val playbackState: Int
        get() =
            when (internalState) {
                InternalState.IDLE -> PlayerConstants.STATE_IDLE
                InternalState.PREPARING -> PlayerConstants.STATE_BUFFERING
                InternalState.READY, InternalState.PLAYING, InternalState.PAUSED -> PlayerConstants.STATE_READY
                InternalState.ENDED -> PlayerConstants.STATE_ENDED
                InternalState.ERROR -> PlayerConstants.STATE_IDLE
            }

    override fun hasNextMediaItem(): Boolean = queue.hasNext()

    override fun hasPreviousMediaItem(): Boolean = queue.hasPrevious()

    override var shuffleModeEnabled: Boolean
        get() = queue.shuffleEnabled
        set(value) {
            if (queue.shuffleEnabled == value) return
            queue.setShuffle(value)
            dropPreparedIfStale()
            val list = queue.timeline()
            notifyListeners { onShuffleModeEnabledChanged(value, list) }
            notifyTimelineChanged()
        }

    override var repeatMode: Int
        get() = queue.repeatMode
        set(value) {
            if (queue.repeatMode == value) return
            queue.repeatMode = value
            dropPreparedIfStale()
            notifyListeners { onRepeatModeChanged(value) }
        }

    override var playWhenReady: Boolean
        get() = internalPlayWhenReady
        set(value) {
            internalPlayWhenReady = value
            if (value) play() else pause()
        }

    override var playbackParameters: GenericPlaybackParameters
        get() = GenericPlaybackParameters(internalSpeed, internalPitch)
        set(value) {
            internalSpeed = value.speed
            internalPitch = value.pitch
            scope.launch { applyRate() }
        }

    override val audioSessionId: Int get() = 0

    override var volume: Float
        get() = internalVolume
        set(value) {
            internalVolume = value.coerceIn(0f, 1f)
            scope.launch { applyVolume() }
            notifyListeners { onVolumeChanged(internalVolume) }
        }

    override var sleepFadeFactor: Float
        get() = internalSleepFade
        set(value) {
            internalSleepFade = value.coerceIn(0f, 1f)
            scope.launch { applyVolume() }
        }

    override var crossfadeSuppressed: Boolean = false
    override var albumTrackIds: Set<String> = emptySet()
    override var skipSilenceEnabled: Boolean = false

    override fun addListener(listener: MediaPlayerListener) {
        listeners.add(listener)
    }

    override fun removeListener(listener: MediaPlayerListener) {
        listeners.remove(listener)
    }

    override fun release() {
        loadJob?.cancel()
        prefetchJob?.cancel()
        stopPolling()
        avPlayer.pause()
        avPlayer.replaceCurrentItemWithPlayerItem(null)
        releaseLoaded()
        dropPrepared()
        session.release()
        listeners.clear()
        scope.cancel()
        loaderScope.cancel()
    }

    /** For tests: the id of the track built ahead of time, if any. */
    internal val preparedNextId: String? get() = preparedNext?.videoId

    // ========== Internals ==========

    private fun isCurrentTrackLive(): Boolean = queue.current?.mediaId?.let(LiveStreamRegistry::isLive) == true

    private fun applyVolume() {
        avPlayer.volume = internalVolume * internalSleepFade
    }

    private fun applyRate() {
        // defaultRate is what play() starts at; rate changes the running one.
        avPlayer.defaultRate = internalSpeed
        if (internalState == InternalState.PLAYING) avPlayer.rate = internalSpeed
    }

    private fun markProgress() {
        progressMark = TimeSource.Monotonic.markNow()
        progressPositionMs = cachedPosition
    }

    private fun seekPlayerTo(positionMs: Long) {
        // Never past the real end: AVPlayer would accept it (it believes the track is twice as long).
        val target = loaded?.durationMs?.let { positionMs.coerceAtMost(it) } ?: positionMs
        Logger.i(TAG, "Seek to ${target}ms")
        val zero = CMTimeMake(0, 1)
        avPlayer.seekToTime(CMTimeMakeWithSeconds(target / 1000.0, 1000), toleranceBefore = zero, toleranceAfter = zero) { }
    }

    private fun notifyListeners(block: MediaPlayerListener.() -> Unit) {
        scope.launch { listeners.forEach(block) }
    }

    private fun notifyTimelineChanged() {
        val list = queue.timeline()
        notifyListeners { onTimelineChanged(list, "TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED") }
    }

    private fun transitionToState(newState: InternalState) {
        if (internalState == newState) return
        val oldState = internalState
        internalState = newState
        Logger.d(TAG, "State $oldState -> $newState (playWhenReady=$internalPlayWhenReady)")
        when (newState) {
            InternalState.PAUSED -> {
                listeners.forEach { it.onPlaybackStateChanged(PlayerConstants.STATE_READY) }
                listeners.forEach { it.onIsPlayingChanged(false) }
            }
            InternalState.IDLE -> {
                listeners.forEach { it.onPlaybackStateChanged(PlayerConstants.STATE_IDLE) }
                listeners.forEach { it.onIsPlayingChanged(false) }
            }
            InternalState.PREPARING -> {
                cachedIsLoading = true
                listeners.forEach { it.onPlaybackStateChanged(PlayerConstants.STATE_BUFFERING) }
                listeners.forEach { it.onIsLoadingChanged(true) }
            }
            InternalState.READY -> {
                cachedIsLoading = false
                listeners.forEach { it.onPlaybackStateChanged(PlayerConstants.STATE_READY) }
                listeners.forEach { it.onIsLoadingChanged(false) }
                if (internalPlayWhenReady) play() else listeners.forEach { it.onIsPlayingChanged(false) }
            }
            InternalState.PLAYING -> {
                cachedIsLoading = false
                listeners.forEach { it.onPlaybackStateChanged(PlayerConstants.STATE_READY) }
                listeners.forEach { it.onIsLoadingChanged(false) }
                listeners.forEach { it.onIsPlayingChanged(true) }
            }
            InternalState.ENDED -> {
                listeners.forEach { it.onPlaybackStateChanged(PlayerConstants.STATE_ENDED) }
                listeners.forEach { it.onIsPlayingChanged(false) }
            }
            InternalState.ERROR -> {
                listeners.forEach { it.onPlaybackStateChanged(PlayerConstants.STATE_IDLE) }
                listeners.forEach { it.onIsPlayingChanged(false) }
                listeners.forEach {
                    it.onPlayerError(
                        PlayerError(
                            errorCode = PlayerConstants.ERROR_CODE_TIMEOUT,
                            errorCodeName = "ERROR_UNKNOWN",
                            message = "Can not extract playable URL or playback error",
                        ),
                    )
                }
            }
        }
    }

    private fun buildTrack(
        videoId: String,
        resolved: ResolvedStream,
    ): LoadedTrack {
        val asset: AVURLAsset
        var delegate: AudioResourceLoaderDelegate? = null
        val durationMs = if (resolved.isLive) null else durationMsOfUrl(resolved.url)
        if (resolved.isLive) {
            asset = AVURLAsset.URLAssetWithURL(NSURL.URLWithString(resolved.url)!!, null)
        } else {
            val source = AudioStreamSource(videoId, resolved.url, refreshUrl = { resolver.fresh(videoId) }, scope = loaderScope)
            delegate = AudioResourceLoaderDelegate(source, loaderScope)
            trackCounter++
            asset = AVURLAsset.URLAssetWithURL(NSURL.URLWithString("$AUDIO_SCHEME://$videoId/$trackCounter.m4a")!!, null)
            asset.resourceLoader.setDelegate(delegate, queue = loaderQueue)
        }
        val item = AVPlayerItem.playerItemWithAsset(asset)
        if (durationMs != null) {
            // Ends the item at its real end instead of at AVPlayer's doubled one.
            item.forwardPlaybackEndTime = CMTimeMakeWithSeconds(durationMs / 1000.0, 1000)
        } else if (!resolved.isLive) {
            Logger.w(TAG, "$videoId: its URL does not state a length, using AVPlayer's")
        }
        return LoadedTrack(videoId, item, delegate, resolved.isLive, durationMs)
    }

    private fun observe(track: LoadedTrack) {
        val center = NSNotificationCenter.defaultCenter
        track.observers +=
            center.addObserverForName(AVPlayerItemDidPlayToEndTimeNotification, track.item, NSOperationQueue.mainQueue) { _ ->
                scope.launch { onTrackEnded(track) }
            }
        track.observers +=
            center.addObserverForName(AVPlayerItemFailedToPlayToEndTimeNotification, track.item, NSOperationQueue.mainQueue) { _ ->
                scope.launch { if (loaded === track) onTrackFailed("failed to play to end") }
            }
    }

    private fun discard(track: LoadedTrack) {
        track.observers.forEach { NSNotificationCenter.defaultCenter.removeObserver(it) }
        track.observers.clear()
        track.delegate?.cancelAll()
    }

    private fun releaseLoaded() {
        loaded?.let(::discard)
        loaded = null
    }

    private fun dropPrepared() {
        prefetchJob?.cancel()
        prefetchJob = null
        preparedNext?.let(::discard)
        preparedNext = null
    }

    /** The prepared track is kept only while it is still the one Next would play. */
    private fun dropPreparedIfStale() {
        val prepared = preparedNext ?: return
        val nextId = if (queue.hasNext()) queue.playlist.getOrNull(queue.nextIndex())?.mediaId else null
        if (nextId != prepared.videoId) dropPrepared()
    }

    private fun clearCurrent() {
        avPlayer.pause()
        avPlayer.replaceCurrentItemWithPlayerItem(null)
        releaseLoaded()
        stopPolling()
    }

    /** Resolve, build, attach and start the track at [index]. Runs on the main thread; the network part does not. */
    private fun loadAndPlay(
        index: Int,
        startPositionMs: Long,
        shouldPlay: Boolean,
    ) {
        if (index !in queue.playlist.indices) return
        val mediaItem = queue.playlist[index]
        val videoId = mediaItem.mediaId
        loadJob?.cancel()
        pendingSeekMs = -1L
        waitingForNetwork = false
        loadJob =
            scope.launch {
                try {
                    transitionToState(InternalState.PREPARING)
                    notifyListeners { onMediaItemTransition(mediaItem, PlayerConstants.MEDIA_ITEM_TRANSITION_REASON_AUTO) }

                    avPlayer.pause()
                    stopPolling()
                    cachedPosition = startPositionMs
                    cachedDuration = 0L
                    cachedBufferedPosition = 0L

                    var track = preparedNext?.takeIf { it.videoId == videoId && it.item.status != AVPlayerItemStatusFailed }
                    if (track != null) {
                        preparedNext = null
                        Logger.d(TAG, "Using the prepared item for $videoId")
                    } else {
                        dropPrepared()
                        Logger.i(TAG, "Resolving $videoId")
                        var resolved = withContext(Dispatchers.Default) { resolver.resolve(mediaItem) }
                        if (resolved == null) {
                            Logger.w(TAG, "First resolve failed for $videoId, invalidating and retrying")
                            withContext(Dispatchers.Default) { resolver.invalidate(videoId) }
                            resolved = withContext(Dispatchers.Default) { resolver.resolve(mediaItem) }
                        }
                        if (resolved == null) {
                            Logger.e(TAG, "No playable URL for $videoId")
                            transitionToState(InternalState.ERROR)
                            return@launch
                        }
                        Logger.i(TAG, "Resolved $videoId")
                        track = buildTrack(videoId, resolved)
                    }

                    releaseLoaded()
                    loaded = track
                    observe(track)
                    avPlayer.replaceCurrentItemWithPlayerItem(track.item)
                    applyVolume()
                    val start = if (pendingSeekMs >= 0) pendingSeekMs else startPositionMs
                    pendingSeekMs = -1L
                    if (start > 0) {
                        track.startMs = start
                        cachedPosition = start
                    }
                    markProgress()
                    startPolling()
                } catch (e: Exception) {
                    if (e !is CancellationException) {
                        Logger.e(TAG, "Load error: ${e.message.withoutUrls()}")
                        transitionToState(InternalState.ERROR)
                    }
                }
            }
    }

    private fun onTrackEnded(track: LoadedTrack) {
        if (loaded !== track || track.endHandled) return
        track.endHandled = true
        if (internalState == InternalState.ENDED) return
        transitionToState(InternalState.ENDED)
        when (queue.repeatMode) {
            PlayerConstants.REPEAT_MODE_ONE -> seekTo(queue.index, 0)
            else -> if (queue.hasNext()) seekToNext()
        }
    }

    /** A failure of the current track: reload it (at the same position) a couple of times, then report. */
    private fun onTrackFailed(reason: String) {
        val videoId = queue.current?.mediaId ?: return
        if (!IosNetworkMonitor.isOnline) {
            waitForNetwork(videoId, reason)
            return
        }
        if (retryVideoId != videoId) {
            retryVideoId = videoId
            retryCount = 0
        }
        if (retryCount < MAX_RELOADS) {
            retryCount++
            Logger.w(TAG, "Reloading $videoId ($reason), attempt $retryCount/$MAX_RELOADS")
            reloadCurrent(reason)
            return
        }
        Logger.e(TAG, "Giving up on $videoId ($reason)")
        stopPolling()
        transitionToState(InternalState.ERROR)
    }

    /** Builds the current track again at its last position; waits for the network first when offline. */
    private fun reloadCurrent(reason: String) {
        val videoId = queue.current?.mediaId ?: return
        if (!IosNetworkMonitor.isOnline) {
            waitForNetwork(videoId, reason)
            return
        }
        scope.launch {
            withContext(Dispatchers.Default) { resolver.invalidate(videoId) }
            dropPrepared()
            loadAndPlay(queue.index, cachedPosition, internalPlayWhenReady)
        }
    }

    /**
     * Offline: no reload and no try used up. The loader keeps riding out the drop meanwhile, so the track may
     * well resume by itself; [onNetworkBack] picks up whatever is still stuck.
     */
    private fun waitForNetwork(
        videoId: String,
        reason: String,
    ) {
        if (!waitingForNetwork) Logger.w(TAG, "Offline: holding $videoId until the network is back ($reason)")
        waitingForNetwork = true
        markProgress()
        if (internalPlayWhenReady && !cachedIsLoading) {
            cachedIsLoading = true
            notifyListeners { onIsLoadingChanged(true) }
        }
    }

    private fun onNetworkBack() {
        if (!waitingForNetwork) return
        waitingForNetwork = false
        Logger.i(TAG, "Network is back")
        // A stalled track gets a fresh 12 s to recover through the loader before the watchdog reloads it;
        // a failed item is reloaded by the next poll; an errored player is not polled, so it is reloaded here.
        markProgress()
        if (internalState == InternalState.ERROR) reloadCurrent("network back")
    }

    // ========== Polling: position, duration, buffering, readiness, watchdog, prefetch ==========

    private fun startPolling() {
        stopPolling()
        pollJob =
            scope.launch {
                while (isActive) {
                    try {
                        poll()
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                    }
                    delay(POLL_MS.milliseconds)
                }
            }
    }

    private fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    private fun poll() {
        val track = loaded ?: return
        val item = track.item

        if (item.status == AVPlayerItemStatusFailed) {
            onTrackFailed("item failed: ${item.error?.code}")
            return
        }
        if (item.status == AVPlayerItemStatusReadyToPlay && !track.readyHandled) {
            track.readyHandled = true
            Logger.i(TAG, "${track.videoId} ready")
            if (track.startMs > 0) {
                seekPlayerTo(track.startMs)
                cachedPosition = track.startMs
                markProgress()
            }
            transitionToState(InternalState.READY)
        }

        val seconds = CMTimeGetSeconds(avPlayer.currentTime())
        if (seconds.isFinite() && seconds >= 0 && internalState != InternalState.PREPARING) cachedPosition = (seconds * 1000).toLong()
        val knownDurationMs = track.durationMs
        if (knownDurationMs != null) {
            cachedDuration = knownDurationMs
        } else {
            val durationSeconds = CMTimeGetSeconds(item.duration)
            if (!track.isLive && durationSeconds.isFinite() && durationSeconds > 0) cachedDuration = (durationSeconds * 1000).toLong()
        }
        (item.loadedTimeRanges.lastOrNull() as? NSValue)?.let { value ->
            val end = CMTimeGetSeconds(CMTimeRangeGetEnd(value.CMTimeRangeValue))
            if (end.isFinite() && end >= 0) cachedBufferedPosition = (end * 1000).toLong()
        }
        if (knownDurationMs != null) {
            cachedPosition = cachedPosition.coerceAtMost(knownDurationMs)
            cachedBufferedPosition = cachedBufferedPosition.coerceAtMost(knownDurationMs)
            // AVPlayer normally reports the end itself (forwardPlaybackEndTime); this covers it not doing so.
            if (internalState == InternalState.PLAYING && cachedPosition >= knownDurationMs) {
                onTrackEnded(track)
                return
            }
        }

        if (internalState == InternalState.PLAYING) {
            val waiting = avPlayer.timeControlStatus == AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate
            val stalled = waiting && internalPlayWhenReady
            if (stalled != cachedIsLoading) {
                cachedIsLoading = stalled
                notifyListeners { onIsLoadingChanged(stalled) }
            }
        }

        // A file still downloading is loading, not stuck: on a slow connection a song can need longer than the
        // watchdog allows before it is ready, and reloading it then only starts the download over.
        if (!track.readyHandled) {
            val downloaded = track.delegate?.downloadProgress ?: 0
            if (downloaded != track.downloadSeen) {
                track.downloadSeen = downloaded
                markProgress()
            }
        }

        // Watchdog: playback is supposed to be running and the position has not moved for 12 s.
        val running = (internalState == InternalState.PLAYING || internalState == InternalState.PREPARING) && internalPlayWhenReady
        if (!running) {
            markProgress()
        } else if (kotlin.math.abs(cachedPosition - progressPositionMs) > 200 && internalState == InternalState.PLAYING) {
            markProgress()
            retryCount = 0
        } else if (progressMark.elapsedNow().inWholeMilliseconds >= STALL_RELOAD_AFTER_MS) {
            if (IosNetworkMonitor.isOnline) {
                Logger.w(TAG, "Stalled for ${STALL_RELOAD_AFTER_MS / 1000}s at ${cachedPosition}ms, reloading ${track.videoId}")
            }
            markProgress()
            onTrackFailed("stalled")
            return
        }

        maybePrefetchNext(track)
    }

    private fun maybePrefetchNext(track: LoadedTrack) {
        if (track.isLive || cachedDuration <= 0 || cachedDuration - cachedPosition > PREFETCH_LEAD_MS) return
        if (queue.repeatMode == PlayerConstants.REPEAT_MODE_ONE || !queue.hasNext()) return
        val nextIndex = queue.nextIndex()
        if (nextIndex == queue.index) return
        val next = queue.playlist.getOrNull(nextIndex) ?: return
        if (preparedNext?.videoId == next.mediaId || prefetchJob?.isActive == true) return
        prefetchJob =
            scope.launch {
                val resolved = withContext(Dispatchers.Default) { runCatching { resolver.resolve(next) }.getOrNull() } ?: return@launch
                if (resolved.isLive) return@launch
                val prepared = buildTrack(next.mediaId, resolved)
                preparedNext = prepared
                // Starts the loader's first requests now, so the swap finds the file already opening.
                prepared.item.asset.loadValuesAsynchronouslyForKeys(listOf("playable", "duration")) { }
                Logger.d(TAG, "Prepared next item ${next.mediaId}")
            }
    }
}
