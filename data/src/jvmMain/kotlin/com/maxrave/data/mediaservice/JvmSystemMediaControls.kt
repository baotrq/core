package com.maxrave.data.mediaservice

import com.maxrave.data.mediaservice.mac.MacOSMediaIntegration
import com.maxrave.data.mediaservice.mac.MacOSRemoteCommandListener
import com.maxrave.data.mediaservice.mac.NowPlayingInfo
import com.maxrave.domain.utils.connectArtists
import com.maxrave.logger.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.simpmusic.nowplayingcenter.NPYC
import org.simpmusic.nowplayingcenter.domain.NowPlayingListener
import org.simpmusic.nowplayingcenter.domain.Platform

private val TAG = "JvmSystemMediaControls"

/**
 * Desktop system media controls: NPYC on Linux (MPRIS) and Windows (SMTC), the dedicated
 * [MacOSMediaIntegration] on macOS. Moved out of the player handler as it was.
 */
class JvmSystemMediaControls(
    private val coroutineScope: CoroutineScope,
) : SystemMediaControls {
    // Linux (MPRIS) and Windows (SMTC) both go through NPYC/JMTC; macOS uses the
    // dedicated MacOSMediaIntegration below. runCatching keeps a failed native
    // init from taking down the whole handler — every nypc call site is already
    // null-safe, so a null here simply disables system media controls.
    private val nypc =
        if (getPlatform() is Platform.Linux || getPlatform() is Platform.Windows) {
            runCatching { NPYC(getPlatform()) }.getOrNull()
        } else {
            null
        }

    // macOS Media Integration (Now Playing Center + Remote Command Center)
    private val macOSMediaIntegration: MacOSMediaIntegration? by lazy {
        if (MacOSMediaIntegration.isSupported()) {
            MacOSMediaIntegration.getInstance()
        } else {
            null
        }
    }

    private fun getPlatform(): Platform {
        val os = System.getProperty("os.name").lowercase()
        return if (os.contains("win")) {
            Platform.Windows
        } else if (os.contains("mac")) {
            Platform.MacOs
        } else {
            Platform.Linux(
                "SimpMusic",
                // MPRIS DesktopEntry: GNOME takes the media widget's icon from "<this>.desktop",
                // so it must name the file the AppImage's AppRun installs (desktopApp/build.gradle.kts).
                "com-maxrave-simpmusic-MainKt",
            )
        }
    }

    override fun setCommandListener(listener: SystemMediaCommandListener) {
        nypc?.setListener(
            object : NowPlayingListener {
                override fun onPlayPause() {
                    listener.onPlayPause()
                }

                override fun onNext() {
                    listener.onNext()
                }

                override fun onPrevious() {
                    listener.onPrevious()
                }

                override fun onStop() {
                    listener.onStop()
                }
            },
        )
        // Initialize macOS media integration
        initializeMacOSMediaIntegration(listener)
    }

    override suspend fun setNowPlaying(info: SystemNowPlaying) {
        nypc?.setNowPlaying(
            info.title,
            info.artists?.joinToString(", ") ?: "",
            info.album ?: "",
            info.artworkUrl,
        )
        updateMacOSNowPlayingInfo(info)
    }

    override fun setPlaying(isPlaying: Boolean) {
        updateMacOSPlaybackState(isPlaying)
    }

    override fun setCommandsEnabled(
        isPlaying: Boolean,
        hasNext: Boolean,
        hasPrevious: Boolean,
        canSeek: Boolean,
    ) {
        coroutineScope.launch {
            nypc?.setButtonEnabled(
                isPlaying = isPlaying,
                canGoNext = hasNext,
                canGoPrevious = hasPrevious,
            )
        }
        updateMacOSCommandsEnabled(hasNext, hasPrevious, canSeek)
    }

    override fun setElapsed(
        positionSeconds: Double,
        rate: Double,
    ) {
        macOSMediaIntegration?.updateElapsedTime(positionSeconds, rate)
    }

    override fun release() {
        nypc?.removeListener()
        // Release macOS media integration
        clearMacOSNowPlayingInfo()
        macOSMediaIntegration?.release()
    }

    /**
     * Initialize macOS Now Playing Center and Remote Command Center
     */
    private fun initializeMacOSMediaIntegration(listener: SystemMediaCommandListener) {
        macOSMediaIntegration?.let { integration ->
            if (integration.initialize()) {
                integration.setRemoteCommandListener(
                    object : MacOSRemoteCommandListener {
                        override fun onPlay() {
                            Logger.d(TAG, "macOS Remote: Play")
                            listener.onPlayPause()
                        }

                        override fun onPause() {
                            Logger.d(TAG, "macOS Remote: Pause")
                            listener.onPlayPause()
                        }

                        override fun onTogglePlayPause() {
                            Logger.d(TAG, "macOS Remote: Toggle Play/Pause")
                            listener.onPlayPause()
                        }

                        override fun onStop() {
                            Logger.d(TAG, "macOS Remote: Stop")
                            listener.onStop()
                        }

                        override fun onNextTrack() {
                            Logger.d(TAG, "macOS Remote: Next Track")
                            listener.onNext()
                        }

                        override fun onPreviousTrack() {
                            Logger.d(TAG, "macOS Remote: Previous Track")
                            listener.onPrevious()
                        }

                        override fun onSeekForward() {
                            Logger.d(TAG, "macOS Remote: Seek Forward")
                            listener.onSeekForward()
                        }

                        override fun onSeekBackward() {
                            Logger.d(TAG, "macOS Remote: Seek Backward")
                            listener.onSeekBackward()
                        }

                        override fun onChangePlaybackPosition(positionSeconds: Double) {
                            Logger.d(TAG, "macOS Remote: Seek to ${positionSeconds}s")
                            listener.onSeekTo(positionSeconds)
                        }
                    },
                )
                Logger.d(TAG, "macOS media integration initialized successfully")
            }
        }
    }
    // ========== macOS Now Playing Integration ==========

    /**
     * Update macOS Now Playing info with current media item
     */
    private fun updateMacOSNowPlayingInfo(info: SystemNowPlaying) {
        macOSMediaIntegration?.updateNowPlayingInfo(
            NowPlayingInfo(
                title = info.title,
                artist = info.artists?.connectArtists() ?: "Unknown Artist",
                album = info.album ?: "",
                durationSeconds = info.durationSeconds,
                elapsedTimeSeconds = info.elapsedSeconds,
                playbackRate = 1.0,
                artworkUrl = info.artworkUrl,
                queueIndex = info.queueIndex,
                queueCount = info.queueCount,
            ),
        )

        // Update remote command buttons enabled state
        updateMacOSCommandsEnabled(info.hasNext, info.hasPrevious, info.canSeek)

        // Load artwork asynchronously
        val artworkUrl = info.artworkUrl
        if (!artworkUrl.isNullOrEmpty()) {
            coroutineScope.launch {
                macOSMediaIntegration?.loadAndSetArtwork(artworkUrl)
            }
        }
    }

    /**
     * Update macOS Now Playing playback state
     */
    private fun updateMacOSPlaybackState(isPlaying: Boolean) {
        macOSMediaIntegration?.updatePlaybackState(isPlaying)
    }

    /**
     * Update macOS remote command buttons enabled state
     */
    private fun updateMacOSCommandsEnabled(
        hasNext: Boolean,
        hasPrevious: Boolean,
        canSeek: Boolean,
    ) {
        macOSMediaIntegration?.updateCommandsEnabled(
            hasNext = hasNext,
            hasPrevious = hasPrevious,
            canSeek = canSeek,
        )
    }

    /**
     * Clear macOS Now Playing info
     */
    private fun clearMacOSNowPlayingInfo() {
        macOSMediaIntegration?.clearNowPlayingInfo()
    }
}
