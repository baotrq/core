package com.maxrave.data.mediaservice.ios

import com.maxrave.domain.data.player.GenericMediaItem
import com.maxrave.domain.data.player.LiveStreamRegistry
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.repository.StreamRepository
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.lastOrNull

/** What AVPlayer is given for a track: a live HLS playlist, or an AAC file URL our resource loader fetches. */
internal class ResolvedStream(
    val url: String,
    val isLive: Boolean,
)

/** Where [IosAvPlayerAdapter] gets stream URLs from. Always called off the main thread. */
internal interface IosStreamResolver {
    suspend fun resolve(mediaItem: GenericMediaItem): ResolvedStream?

    /** A new URL for [videoId] after the old one was refused: the cached format is dropped first. */
    suspend fun fresh(videoId: String): String?

    suspend fun invalidate(videoId: String)
}

/**
 * The way MpvPlayerAdapter.extractPlayableUrl does it, minus downloads and video: a live broadcast hands its
 * HLS playlist over, else the saved format's audio URL if the CDN still accepts it, else a fresh extraction.
 */
internal class RepositoryStreamResolver(
    private val dataStoreManager: DataStoreManager,
    private val streamRepository: StreamRepository,
) : IosStreamResolver {
    override suspend fun resolve(mediaItem: GenericMediaItem): ResolvedStream? {
        val videoId = mediaItem.mediaId
        if (LiveStreamRegistry.isLive(videoId)) {
            val url = stream(videoId) ?: return null
            return ResolvedStream(url, isLive = true)
        }
        streamRepository.getNewFormat(videoId).lastOrNull()?.audioUrl?.takeIf { it.isNotEmpty() }?.let { audioUrl ->
            if (streamRepository.is403Url(audioUrl).firstOrNull() == false) return ResolvedStream(audioUrl, isLive = false)
        }
        val url = stream(videoId) ?: return null
        // getStream is where a live broadcast is first recognised.
        return ResolvedStream(url, isLive = LiveStreamRegistry.isLive(videoId))
    }

    override suspend fun fresh(videoId: String): String? {
        streamRepository.invalidateFormat(videoId)
        return stream(videoId)
    }

    override suspend fun invalidate(videoId: String) = streamRepository.invalidateFormat(videoId)

    private suspend fun stream(videoId: String): String? =
        streamRepository.getStream(dataStoreManager, videoId, isDownloading = false, isVideo = false).lastOrNull()
}
