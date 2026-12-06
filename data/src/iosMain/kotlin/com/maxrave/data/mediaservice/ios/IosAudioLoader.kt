package com.maxrave.data.mediaservice.ios

import com.maxrave.kotlinytmusicscraper.extractor.contentLengthOfUrl
import com.maxrave.kotlinytmusicscraper.extractor.withoutUrls
import com.maxrave.ktorext.getEngine
import com.maxrave.logger.Logger
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.userAgent
import io.ktor.utils.io.readAvailable
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import platform.AVFoundation.AVAssetResourceLoader
import platform.AVFoundation.AVAssetResourceLoaderDelegateProtocol
import platform.AVFoundation.AVAssetResourceLoadingRequest
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSLock
import platform.Foundation.create
import platform.darwin.NSObject

private const val TAG = "IosLoader"

/** The custom scheme AVPlayer is given; the delegate below turns reads of it into ranged GETs of the real URL. */
internal const val AUDIO_SCHEME = "simpmusic-audio"

/** The UTI AVPlayer is told the bytes are: itag 140/141 are AAC in an MP4 container. */
internal const val AUDIO_CONTENT_TYPE = "com.apple.m4a-audio"

/** What the CDN checks, when anything: the client the URL was minted for (the extractor tries VISIONOS first). */
private const val CDN_USER_AGENT = "com.google.ios.youtube/1.02 (RealityDevice14,1; U; CPU visionOS 25_6_0 like Mac OS X;)"

/** One HTTP client for every loader: its connections are reused across songs. */
internal object IosAudioHttp {
    val client: HttpClient by lazy {
        HttpClient(getEngine()) {
            expectSuccess = false
            install(HttpTimeout) {
                connectTimeoutMillis = 10_000
                socketTimeoutMillis = 15_000
                requestTimeoutMillis = 45_000
            }
        }
    }
}

/** The CDN answered with a status that is not a success. */
internal class HttpStatusException(
    val status: Int,
) : Exception("HTTP $status")

/**
 * The bytes of one audio file, fetched on demand in [RANGE_CHUNK_BYTES] ranges with the retry rules of
 * [LoaderRetry]. [refreshUrl] resolves a new URL after a 403/410; the new URL is used only when it names the
 * same file (see [LoaderRetry.onForbidden]), because the player already holds bytes of this one.
 */
internal class AudioStreamSource(
    val videoId: String,
    initialUrl: String,
    private val refreshUrl: suspend () -> String?,
    private val http: HttpClient = IosAudioHttp.client,
) {
    private val retry = LoaderRetry(initialUrl)
    private var totalLength: Long? = contentLengthOfUrl(initialUrl)

    /** The file's size in bytes: from the URL's `clen`, or else from the first range's Content-Range. */
    suspend fun totalLength(): Long {
        totalLength?.let { return it }
        var total = -1L
        fetchRange(0L..0L, onTotal = { total = it }) { }
        if (total <= 0) throw IllegalStateException("No content length")
        totalLength = total
        return total
    }

    /** Hands the bytes `[start, endExclusive)` to [sink] as they arrive, riding out failures per [LoaderRetry]. */
    suspend fun read(
        start: Long,
        endExclusive: Long,
        sink: (ByteArray) -> Unit,
    ) {
        val total = totalLength()
        var position = start
        while (true) {
            val range = nextRange(position, endExclusive, total) ?: return
            try {
                fetchRange(range, onTotal = {}) { bytes ->
                    sink(bytes)
                    position += bytes.size
                }
                retry.onSuccess()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                val forbidden = (e as? HttpStatusException)?.status?.let { it == 403 || it == 410 } == true
                val action =
                    if (forbidden) {
                        Logger.w(TAG, "$videoId: ${(e as HttpStatusException).status}, resolving a fresh URL")
                        retry.onForbidden(refreshUrl())
                    } else if (e is HttpStatusException) {
                        RetryAction.Fail
                    } else {
                        Logger.w(TAG, "$videoId: connection error (${e.message.withoutUrls()}), retrying")
                        retry.onNetworkError()
                    }
                when (action) {
                    is RetryAction.Retry -> if (action.delayMs > 0) delay(action.delayMs)
                    RetryAction.Fail -> {
                        Logger.e(TAG, "$videoId: giving up at byte $position (${e.message.withoutUrls()})")
                        throw e
                    }
                }
            }
        }
    }

    private suspend fun fetchRange(
        range: LongRange,
        onTotal: (Long) -> Unit,
        sink: (ByteArray) -> Unit,
    ) {
        http
            .prepareGet(retry.url) {
                userAgent(CDN_USER_AGENT)
                header(HttpHeaders.Range, "bytes=${range.first}-${range.last}")
            }.execute { response ->
                val status = response.status.value
                if (status != 206 && !(status == 200 && range.first == 0L)) throw HttpStatusException(status)
                response.headers[HttpHeaders.ContentRange]?.substringAfter('/', "")?.toLongOrNull()?.let(onTotal)
                val channel = response.bodyAsChannel()
                val buffer = ByteArray(64 * 1024)
                var received = 0L
                val wanted = range.last - range.first + 1
                while (received < wanted) {
                    val n = channel.readAvailable(buffer, 0, buffer.size)
                    if (n < 0) break
                    if (n == 0) continue
                    val take = minOf(n.toLong(), wanted - received).toInt()
                    sink(buffer.copyOf(take))
                    received += take
                }
                if (received < wanted) throw IllegalStateException("Short read")
            }
    }
}

/**
 * The resource-loader delegate of one AVURLAsset: answers its content-information and data requests from an
 * [AudioStreamSource]. AVURLAsset holds its delegate weakly, so whoever creates the asset keeps this alive.
 */
@OptIn(ExperimentalForeignApi::class)
internal class AudioResourceLoaderDelegate(
    private val source: AudioStreamSource,
    private val scope: CoroutineScope,
) : NSObject(),
    AVAssetResourceLoaderDelegateProtocol {
    private val lock = NSLock()
    private val jobs = mutableMapOf<AVAssetResourceLoadingRequest, Job>()

    @ObjCSignatureOverride
    override fun resourceLoader(
        resourceLoader: AVAssetResourceLoader,
        shouldWaitForLoadingOfRequestedResource: AVAssetResourceLoadingRequest,
    ): Boolean {
        val request = shouldWaitForLoadingOfRequestedResource
        val job =
            scope.launch(Dispatchers.Default) {
                try {
                    val total = source.totalLength()
                    request.contentInformationRequest?.let {
                        it.contentType = AUDIO_CONTENT_TYPE
                        it.contentLength = total
                        it.byteRangeAccessSupported = true
                    }
                    request.dataRequest?.let { data ->
                        val end = requestEnd(data.requestedOffset, data.requestedLength, data.requestsAllDataToEndOfResource, total)
                        source.read(data.currentOffset, end) { bytes -> data.respondWithData(bytes.toNSData()) }
                    }
                    request.finishLoading()
                } catch (e: CancellationException) {
                    // AVPlayer cancelled it: nothing to report.
                } catch (e: Throwable) {
                    request.finishLoadingWithError(NSError.errorWithDomain("SimpMusicLoader", 1L, null))
                } finally {
                    lock.lock()
                    jobs.remove(request)
                    lock.unlock()
                }
            }
        lock.lock()
        if (job.isActive) jobs[request] = job
        lock.unlock()
        return true
    }

    @ObjCSignatureOverride
    override fun resourceLoader(
        resourceLoader: AVAssetResourceLoader,
        didCancelLoadingRequest: AVAssetResourceLoadingRequest,
    ) {
        lock.lock()
        val job = jobs.remove(didCancelLoadingRequest)
        lock.unlock()
        job?.cancel()
    }

    /** Stops every request in flight: the asset is no longer wanted. */
    fun cancelAll() {
        lock.lock()
        val all = jobs.values.toList()
        jobs.clear()
        lock.unlock()
        all.forEach { it.cancel() }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun ByteArray.toNSData(): NSData =
    if (isEmpty()) {
        NSData()
    } else {
        usePinned { NSData.create(bytes = it.addressOf(0), length = size.toULong()) }
    }
