package com.maxrave.kotlinytmusicscraper.extractor

import com.maxrave.kotlinytmusicscraper.models.SongItem
import com.maxrave.kotlinytmusicscraper.models.response.DownloadProgress
import com.maxrave.logger.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import platform.Foundation.NSThread

actual class Extractor {
    // Kept for a later decision on whether a mobile client takes web cookies; today it is not sent
    // (signed-out requests work, and mobile clients ignore web cookies).
    private var cookie: String? = null

    private val streams by lazy { IosStreamExtractor() }

    actual fun init() {
    }

    actual fun logIn(cookie: String?) {
        this.cookie = cookie
    }

    /**
     * Blocks the calling thread while the network and QuickJS work (the JVM actuals do the same).
     * Never throws: an empty list means "nothing playable found".
     */
    actual fun newPipePlayer(videoId: String): List<Pair<Int, String>> {
        if (NSThread.isMainThread) {
            Logger.w("IosExtractor", "newPipePlayer called on the main thread; this blocks the UI")
        }
        return try {
            runBlocking { streams.resolve(videoId) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Logger.w("IosExtractor", "newPipePlayer failed: ${e::class.simpleName}: ${e.message.withoutUrls()}")
            emptyList()
        }
    }

    actual fun liveHlsUrl(videoId: String): String? = null

    actual fun mergeAudioVideoDownload(filePath: String): DownloadProgress = DownloadProgress.failed("Not supported on iOS")

    actual fun saveAudioWithThumbnail(
        filePath: String,
        track: SongItem,
    ): DownloadProgress = DownloadProgress.failed("Not supported on iOS")
}
