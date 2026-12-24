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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import platform.AVFoundation.AVAssetResourceLoader
import platform.AVFoundation.AVAssetResourceLoaderDelegateProtocol
import platform.AVFoundation.AVAssetResourceLoadingRequest
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSLock
import platform.Foundation.NSURLErrorCancelled
import platform.Foundation.NSURLErrorDomain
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

/** The piece the whole-file download works in: small enough that the first one lands in a fraction of a second. */
internal const val CACHE_CHUNK_BYTES = 262_144L

/** A file larger than this (about an hour of audio) is not kept in memory: it is fetched on demand instead. */
internal const val MAX_CACHED_FILE_BYTES = 64L * 1024 * 1024

/** How many pieces are downloaded at once. */
private const val DOWNLOAD_WORKERS = 4

/**
 * The bytes of one audio file.
 *
 * The WHOLE file is downloaded as soon as the first byte is asked for, [DOWNLOAD_WORKERS] pieces at a time,
 * and every read is answered from memory. This is what makes a song start quickly: YouTube's audio is a
 * fragmented MP4, and before AVPlayer plays one it reads the header of every fragment, one request after
 * another (about 25 for a four-minute song). Answered from the network each of those was a round trip, 5 to
 * 14 s in all on a phone; answered from memory they cost nothing. AVPlayer fetched the whole file within
 * seconds of starting anyway, so this downloads nothing extra. A song is 3 to 5 MB.
 *
 * Failures follow [LoaderRetry]. [refreshUrl] resolves a new URL after a 403/410; it is used only when it names
 * the same file (see [LoaderRetry.onForbidden]), because bytes of this one are already held.
 */
internal class AudioStreamSource(
    val videoId: String,
    initialUrl: String,
    private val refreshUrl: suspend () -> String?,
    private val scope: CoroutineScope,
    private val http: HttpClient = IosAudioHttp.client,
) {
    private val retry = LoaderRetry(initialUrl)
    private val retryLock = Mutex()
    private var totalLength: Long? = contentLengthOfUrl(initialUrl)

    // The whole-file download. Everything below is guarded by [lock], except the bytes themselves: a piece is
    // written by the one worker that claimed it and read only after it is marked DONE.
    private val lock = Mutex()
    private val downloads = SupervisorJob(scope.coroutineContext[Job])
    private var buffer: ByteArray? = null
    private var pieces = IntArray(0)
    private var activeWorkers = 0
    private var failure: Throwable? = null
    private var wanted = 0
    private var closed = false

    /** Goes up each time a piece lands or the download fails: what waiting readers (and the watchdog) watch. */
    private val progress = MutableStateFlow(0)
    val downloadProgress: Int get() = progress.value

    /** The file's size in bytes: from the URL's `clen`, or else from the first range's Content-Range. */
    suspend fun totalLength(): Long {
        totalLength?.let { return it }
        var total = -1L
        fetchRange(currentUrl(), 0L..0L, onTotal = { total = it }) { _, _ -> }
        if (total <= 0) throw IllegalStateException("No content length")
        totalLength = total
        return total
    }

    /** Hands the bytes `[start, endExclusive)` to [sink] in order, riding out failures per [LoaderRetry]. */
    suspend fun read(
        start: Long,
        endExclusive: Long,
        sink: (ByteArray) -> Unit,
    ) {
        val total = totalLength()
        if (total > MAX_CACHED_FILE_BYTES) return readDirect(start, endExclusive, total, sink)
        val limit = minOf(endExclusive, total)
        var position = start
        while (position in 0 until limit) {
            val piece = (position / CACHE_CHUNK_BYTES).toInt()
            val bytes = awaitPiece(piece, total)
            val pieceEnd = minOf((piece + 1) * CACHE_CHUNK_BYTES, limit)
            sink(bytes.copyOfRange(position.toInt(), pieceEnd.toInt()))
            position = pieceEnd
            // A request "to the end of the file" is usually cancelled after its first bytes: let that land.
            yield()
        }
    }

    /** Stops the download and lets go of the bytes: the asset is no longer wanted. */
    fun close() {
        downloads.cancel()
        scope.launch {
            lock.withLock {
                closed = true
                buffer = null
            }
        }
    }

    /** The file's bytes once [piece] is in them; starts or re-aims the download as needed. */
    private suspend fun awaitPiece(
        piece: Int,
        total: Long,
    ): ByteArray {
        var first = true
        while (true) {
            val seen = progress.value
            lock.withLock {
                if (closed) throw CancellationException("Source closed")
                val bytes = buffer ?: ByteArray(total.toInt()).also {
                    buffer = it
                    pieces = IntArray(((total + CACHE_CHUNK_BYTES - 1) / CACHE_CHUNK_BYTES).toInt())
                }
                if (pieces[piece] == PIECE_DONE) return bytes
                // A failure from before this read began belongs to an earlier attempt: this read starts a new one.
                if (!first) failure?.let { throw it }
                wanted = piece
                if (activeWorkers == 0) {
                    failure = null
                    repeat(DOWNLOAD_WORKERS) {
                        activeWorkers++
                        scope.launch(downloads + Dispatchers.Default) { work(bytes, total) }
                    }
                }
            }
            first = false
            progress.first { it != seen }
        }
    }

    private suspend fun work(
        bytes: ByteArray,
        total: Long,
    ) {
        try {
            while (true) {
                val piece = lock.withLock { if (failure != null) null else claimNext() } ?: return
                try {
                    fetchPiece(piece, total, bytes)
                } catch (e: Throwable) {
                    withContext(NonCancellable) {
                        lock.withLock {
                            pieces[piece] = PIECE_MISSING
                            if (e !is CancellationException) failure = e
                        }
                    }
                    if (e is CancellationException) throw e
                    progress.update { it + 1 }
                    return
                }
                lock.withLock { pieces[piece] = PIECE_DONE }
                progress.update { it + 1 }
            }
        } finally {
            withContext(NonCancellable) { lock.withLock { activeWorkers-- } }
        }
    }

    /** The next piece to fetch: the first missing one from where a reader is waiting, else the first missing one. */
    private fun claimNext(): Int? {
        val from = wanted.coerceIn(0, pieces.size)
        val next =
            (from until pieces.size).firstOrNull { pieces[it] == PIECE_MISSING }
                ?: (0 until from).firstOrNull { pieces[it] == PIECE_MISSING }
                ?: return null
        pieces[next] = PIECE_LOADING
        return next
    }

    private suspend fun fetchPiece(
        piece: Int,
        total: Long,
        into: ByteArray,
    ) {
        val first = piece * CACHE_CHUNK_BYTES
        val last = minOf(first + CACHE_CHUNK_BYTES, total) - 1
        while (true) {
            val url = currentUrl()
            try {
                var position = first.toInt()
                fetchRange(url, first..last, onTotal = {}) { chunk, length ->
                    chunk.copyInto(into, position, 0, length)
                    position += length
                }
                retryLock.withLock { retry.onSuccess() }
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                when (val action = onFailure(e, url, first)) {
                    is RetryAction.Retry -> if (action.delayMs > 0) delay(action.delayMs)
                    RetryAction.Fail -> throw e
                }
            }
        }
    }

    /** The old way, for a file too large to hold: [RANGE_CHUNK_BYTES] ranges fetched as they are asked for. */
    private suspend fun readDirect(
        start: Long,
        endExclusive: Long,
        total: Long,
        sink: (ByteArray) -> Unit,
    ) {
        var position = start
        while (true) {
            val range = nextRange(position, endExclusive, total) ?: return
            val url = currentUrl()
            try {
                fetchRange(url, range, onTotal = {}) { chunk, length ->
                    sink(chunk.copyOf(length))
                    position += length
                }
                retryLock.withLock { retry.onSuccess() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                when (val action = onFailure(e, url, position)) {
                    is RetryAction.Retry -> if (action.delayMs > 0) delay(action.delayMs)
                    RetryAction.Fail -> throw e
                }
            }
        }
    }

    private suspend fun currentUrl(): String = retryLock.withLock { retry.url }

    /**
     * What a failed fetch of [usedUrl] does next. Several pieces fail together when the URL expires or the
     * connection drops, so only the first of them acts: the others find the URL already changed and just retry.
     */
    private suspend fun onFailure(
        e: Throwable,
        usedUrl: String,
        position: Long,
    ): RetryAction =
        retryLock.withLock {
            if (retry.url != usedUrl) return@withLock RetryAction.Retry(retry.url, 0)
            val status = (e as? HttpStatusException)?.status
            val action =
                if (status == 403 || status == 410) {
                    Logger.w(TAG, "$videoId: $status, resolving a fresh URL")
                    retry.onForbidden(refreshUrl())
                } else if (status != null) {
                    RetryAction.Fail
                } else {
                    Logger.w(TAG, "$videoId: connection error (${e.message.withoutUrls()}), retrying")
                    retry.onNetworkError()
                }
            if (action == RetryAction.Fail) Logger.e(TAG, "$videoId: giving up at byte $position (${e.message.withoutUrls()})")
            action
        }

    private suspend fun fetchRange(
        url: String,
        range: LongRange,
        onTotal: (Long) -> Unit,
        sink: (chunk: ByteArray, length: Int) -> Unit,
    ) {
        http
            .prepareGet(url) {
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
                    sink(buffer, take)
                    received += take
                }
                if (received < wanted) throw IllegalStateException("Short read")
            }
    }

    private companion object {
        const val PIECE_MISSING = 0
        const val PIECE_LOADING = 1
        const val PIECE_DONE = 2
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

    /** Goes up as the file downloads: the player's stall watchdog reads it as "still loading, not stuck". */
    val downloadProgress: Int get() = source.downloadProgress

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
                        Logger.i(TAG, "${source.videoId}: bytes ${data.requestedOffset}+${if (data.requestsAllDataToEndOfResource) "end" else data.requestedLength.toString()} of $total")
                        val end = requestEnd(data.requestedOffset, data.requestedLength, data.requestsAllDataToEndOfResource, total)
                        source.read(data.currentOffset, end) { bytes -> data.respondWithData(bytes.toNSData()) }
                    }
                    request.finishLoading()
                } catch (e: CancellationException) {
                    // AVPlayer cancelled it: nothing to report.
                } catch (e: Throwable) {
                    Logger.w(TAG, "${source.videoId}: request failed (${e.message.withoutUrls()})")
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

    /**
     * Stops every request in flight: the asset is no longer wanted. Each one is also FINISHED, with an error:
     * a request we drop without finishing stays open on AVFoundation's side, and the next asset's requests
     * then waited behind it until it timed out (about two minutes before a restored track would load).
     */
    fun cancelAll() {
        lock.lock()
        val all = jobs.toList()
        jobs.clear()
        lock.unlock()
        all.forEach { (request, job) ->
            job.cancel()
            if (!request.isFinished() && !request.isCancelled()) {
                request.finishLoadingWithError(NSError.errorWithDomain(NSURLErrorDomain, NSURLErrorCancelled, null))
            }
        }
        source.close()
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun ByteArray.toNSData(): NSData =
    if (isEmpty()) {
        NSData()
    } else {
        usePinned { NSData.create(bytes = it.addressOf(0), length = size.toULong()) }
    }
