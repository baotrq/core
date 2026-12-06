package com.maxrave.data.di.loader

import com.maxrave.common.Config
import com.maxrave.domain.mediaservice.handler.DownloadHandler
import com.maxrave.domain.mediaservice.handler.MediaPlayerHandler
import com.maxrave.domain.mediaservice.player.MediaPlayerInterface
import com.maxrave.domain.repository.CacheRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.koin.core.context.loadKoinModules
import org.koin.core.qualifier.named
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.koin.dsl.module

actual fun loadMediaService() {
    // The scope the repositories and the player handler share. Android and Desktop each bind their own
    // in their player module; the main-thread scope is Android's, and Compose on iOS lives there too.
    loadKoinModules(
        module {
            single<CoroutineScope>(qualifier = named(Config.SERVICE_SCOPE)) {
                CoroutineScope(Dispatchers.Main + SupervisorJob())
            }
            // Placeholders until the AVPlayer backend and downloads exist (docs/ios-port-plan.md, step 7).
            single<MediaPlayerInterface> { get<MediaPlayerHandler>().player }
            single<CacheRepository> {
                object : CacheRepository {
                    override suspend fun getCacheSize(cacheName: String): Long = 0L

                    override fun clearCache(cacheName: String) {}

                    override suspend fun getAllCacheKeys(cacheName: String): List<String> = emptyList()

                    override suspend fun getFullyCachedSongIds(): List<String> = emptyList()

                    override suspend fun removeCachedSong(videoId: String) {}
                }
            }
            single<DownloadHandler> { NoopDownloadHandler() }
        },
    )
}

private class NoopDownloadHandler : DownloadHandler {
    override suspend fun downloadTrack(
        videoId: String,
        title: String,
        thumbnail: String,
    ) {}

    override fun removeDownload(videoId: String) {}

    override fun removeAllDownloads() {}

    override val downloads: StateFlow<Map<String, Pair<DownloadHandler.Download?, DownloadHandler.Download?>>> =
        MutableStateFlow<Map<String, Pair<DownloadHandler.Download?, DownloadHandler.Download?>>>(emptyMap()).asStateFlow()

    override val downloadTask: StateFlow<Map<String, Int>> = MutableStateFlow<Map<String, Int>>(emptyMap()).asStateFlow()
}

actual fun loadLoginSyncModule() {
}
