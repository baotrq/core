package com.maxrave.kotlinytmusicscraper.extractor

import com.maxrave.kotlinytmusicscraper.cipher.CipherDiskCache
import com.maxrave.kotlinytmusicscraper.cipher.FaradayCipherEngine
import com.maxrave.kotlinytmusicscraper.cipher.InnerTubeLogLevel
import com.maxrave.kotlinytmusicscraper.cipher.InnerTubeLogger
import com.maxrave.kotlinytmusicscraper.getCountry
import com.maxrave.kotlinytmusicscraper.getLanguage
import com.maxrave.kotlinytmusicscraper.models.YouTubeClient
import com.maxrave.kotlinytmusicscraper.models.YouTubeLocale
import com.maxrave.kotlinytmusicscraper.models.body.PlayerBody
import com.maxrave.ktorext.getEngine
import com.maxrave.logger.Logger
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.userAgent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.concurrent.AtomicReference
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private const val TAG = "IosExtractor"

/** One client gets 7 s (player request and CDN check); the whole resolve, retry included, 25 s. */
private val CLIENT_LIMIT = 7.seconds
private val TOTAL_LIMIT = 25.seconds

private val VISITOR_DATA_REGEX = Regex("\"(Cg[A-Za-z0-9_%\\-]{20,}=*)\"")

private const val ANDROID_UA = "com.google.android.youtube/20.10.38 (Linux; U; Android 11) gzip"
private const val ANDROID_VR_UA = "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"

/**
 * Measured 2026-12-06, signed out. WEB_REMIX with a visitorData read from music.youtube.com and the
 * player's signatureTimestamp answers a `signatureCipher` for itag 140; opened and with `n` solved
 * by FaradayCipherEngine it serves the whole file. The no-cipher clients below look better at
 * first and are not: ANDROID 20.10.38 answered a plain itag 140 URL for every video tried, but the CDN serves only the first ~1-2 MB of it (a Range at the middle of the
 * file is 403, a PoToken gate), so every URL is checked at the middle of the file (the newer 21.26.364 in YouTubeClient.ANDROID and IOS 21.26.4 send formats with no URL;
 * the repo's IOS 19.45.4 is refused with 400 FAILED_PRECONDITION). ANDROID_VR 1.65.10 works too but
 * is asked to "confirm you're not a bot" after a few requests. IOS and TV are kept last, in case
 * either starts answering with URLs or ciphers again.
 */
internal val VISIONOS_CLIENT =
    YouTubeClient(
        clientName = "VISIONOS",
        clientVersion = "1.02",
        api_key = "",
        userAgent = "com.google.ios.youtube/1.02 (RealityDevice14,1; U; CPU visionOS 25_6_0 like Mac OS X;)",
        deviceMake = "Apple",
        deviceModel = "RealityDevice14,1",
        osName = "visionOS",
        osVersion = "25.6.0.23O471",
        xClientName = 101,
    )

internal val IOS_CLIENTS: List<YouTubeClient> =
    listOf(
        // PipePipe's VISIONOS client: with a visitorData it serves whole files, plain URLs, no `n`, no PoToken
        // (measured by the coordinator 2026-12-06: 8 ids, start/middle/end all 206). Without visitorData: LOGIN_REQUIRED.
        VISIONOS_CLIENT,
        YouTubeClient.WEB_REMIX,
        YouTubeClient(
            clientName = "ANDROID",
            clientVersion = "20.10.38",
            api_key = "AIzaSyA8eiZmM1FaDVjRy-df2KTyQ_vz_yYM39w",
            userAgent = ANDROID_UA,
            osName = "Android",
            osVersion = "11",
            xClientName = 3,
        ),
        YouTubeClient(
            clientName = "ANDROID_VR",
            clientVersion = "1.65.10",
            api_key = "AIzaSyA8eiZmM1FaDVjRy-df2KTyQ_vz_yYM39w",
            userAgent = ANDROID_VR_UA,
            deviceMake = "Oculus",
            deviceModel = "Quest 3",
            osName = "Android",
            osVersion = "12L",
            xClientName = 28,
        ),
        YouTubeClient.IOS,
        YouTubeClient.TVHTML5,
    )

/**
 * Resolves playable AAC (itag 140/141) URLs on iOS without PipePipe: asks a mobile InnerTube client
 * for the player response, opens any `signatureCipher`, solves `n` with [FaradayCipherEngine]
 * (QuickJS, on a 32 MB thread) and checks one URL really answers before handing it back.
 */
internal class IosStreamExtractor(
    private val http: HttpClient = HttpClient(getEngine()),
    private val diskCache: CipherDiskCache? = IosCipherDiskCache(),
    private val clients: List<YouTubeClient> = IOS_CLIENTS,
) {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }

    private val engine by lazy { FaradayCipherEngine(http, LargeStackThreadDispatcher(), bridgedLogger, diskCache) }

    /** The client the last successful [resolve] used, for the log and the real-network check. */
    var lastClient: String? = null
        private set

    /** How one client's attempt ended; only [Resolved] and [CutOff] change the session order. */
    private sealed interface Attempt {
        class Resolved(val urls: List<Pair<Int, String>>) : Attempt

        /** An answer, but the CDN refused the URL past the start. */
        data object CutOff : Attempt

        /** Answered, nothing usable (not playable, no AAC, challenges unsolved). */
        data object Declined : Attempt

        /** Errored or timed out: nothing was learned about the client. */
        data object NoAnswer : Attempt
    }

    private class Pass(val urls: List<Pair<Int, String>>?, val onlyNoAnswers: Boolean)

    /** Client order for this process: the last winner first, a cut-off client last. */
    private val order = AtomicReference(clients)

    private fun record(
        client: YouTubeClient,
        event: ClientEvent,
    ) {
        while (true) {
            val current = order.value
            if (order.compareAndSet(current, reorderClients(current, client, event))) return
        }
    }

    suspend fun resolve(videoId: String): List<Pair<Int, String>> {
        val mark = TimeSource.Monotonic.markNow()
        pass(videoId, mark).let { first ->
            first.urls?.let { return it }
            // Every client failed. A new visitorData sometimes changes the answer; pointless when nothing answered at all.
            if (!first.onlyNoAnswers && mark.elapsedNow() < TOTAL_LIMIT) {
                val old = webVisitorData
                webVisitorData = null
                val second = pass(videoId, mark)
                second.urls?.let { return it }
                webVisitorData = old ?: webVisitorData // the retry did not help: keep what worked before
            }
        }
        Logger.w(TAG, "no client produced a playable AAC URL for $videoId")
        return emptyList()
    }

    private suspend fun pass(
        videoId: String,
        mark: TimeSource.Monotonic.ValueTimeMark,
    ): Pass {
        var attempts = 0
        var noAnswers = 0
        for (client in order.value) {
            val remaining = TOTAL_LIMIT - mark.elapsedNow()
            if (remaining <= Duration.ZERO) break
            attempts++
            val attempt =
                try {
                    withTimeoutOrNull(minOf(CLIENT_LIMIT, remaining)) { attemptWith(client, videoId) } ?: Attempt.NoAnswer
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Logger.w(TAG, "${client.clientName} failed for $videoId: ${e::class.simpleName}: ${e.message.withoutUrls()}")
                    Attempt.NoAnswer
                }
            when (attempt) {
                is Attempt.Resolved -> {
                    record(client, ClientEvent.RESOLVED)
                    lastClient = client.clientName
                    Logger.i(TAG, "$videoId resolved by ${client.clientName}: itags=${attempt.urls.map { it.first }} in ${mark.elapsedNow()}")
                    return Pass(attempt.urls, false)
                }
                Attempt.CutOff -> record(client, ClientEvent.CUT_OFF)
                Attempt.NoAnswer -> noAnswers++
                Attempt.Declined -> Unit
            }
        }
        return Pass(null, attempts > 0 && noAnswers == attempts)
    }

    private suspend fun attemptWith(
        client: YouTubeClient,
        videoId: String,
    ): Attempt {
        val webClient = client.clientName.startsWith("WEB")
        val sts = if (webClient) engine.playerInfo()?.signatureTimestamp else null
        return resolveWith(client, videoId, signatureTimestamp = sts, mayAskForInfo = !webClient)
    }

    private suspend fun resolveWith(
        client: YouTubeClient,
        videoId: String,
        signatureTimestamp: Int?,
        mayAskForInfo: Boolean,
    ): Attempt {
        val root = requestPlayer(client, videoId, signatureTimestamp, visitorDataFor(client))
        val status = root["playabilityStatus"]?.jsonObject?.get("status")?.jsonPrimitive?.contentOrNull
        if (status != "OK") {
            Logger.w(TAG, "${client.clientName} playabilityStatus=$status")
            return Attempt.Declined
        }
        val adaptive = root["streamingData"]?.jsonObject?.get("adaptiveFormats") as? JsonArray
        val formats = selectAacFormats(adaptive)
        if (formats.isEmpty()) {
            Logger.w(TAG, "${client.clientName}: no AAC formats")
            return Attempt.Declined
        }

        // Open ciphers, collect what must be solved.
        val prepared =
            formats.mapNotNull { format ->
                val parts =
                    when {
                        format.signatureCipher != null -> parseSignatureCipher(format.signatureCipher) ?: return@mapNotNull null
                        else -> CipherParts(format.url!!, null, "signature")
                    }
                format to parts
            }
        val signatures = prepared.mapNotNull { it.second.signature }.distinct()
        val nValues = prepared.mapNotNull { nParameterOf(it.second.url) }.distinct()
        if ((signatures.isNotEmpty() || nValues.isNotEmpty()) && mayAskForInfo) {
            // Something has to be solved, so the response must match the player we solve with: ask
            // again with that player's signatureTimestamp. (Clients that hand out plain URLs never
            // pay for the player lookup.)
            val info = engine.playerInfo()
            if (info != null) return resolveWith(client, videoId, info.signatureTimestamp, mayAskForInfo = false)
        }
        val solved =
            if (signatures.isEmpty() && nValues.isEmpty()) {
                FaradayCipherEngine.DecodeResult(emptyMap(), emptyMap())
            } else {
                engine.decode(playerIdOrThrow(), signatures, nValues)
            }

        val urls =
            prepared.mapNotNull { (format, parts) ->
                val n = nParameterOf(parts.url)
                val newN = n?.let { solved.nParameters[it] ?: return@mapNotNull null }
                val sig = parts.signature?.let { solved.signatures[it] ?: return@mapNotNull null }
                format.itag to rebuildUrl(parts.url, newN, sig, parts.signatureParam)
            }
        if (urls.isEmpty()) {
            Logger.w(TAG, "${client.clientName}: could not solve challenges (sig=${signatures.size} n=${nValues.size})")
            engine.invalidate()
            return Attempt.Declined
        }
        if (!isServed(urls.first().second, client)) {
            Logger.w(TAG, "${client.clientName}: CDN refused the URL for itag ${urls.first().first}")
            // Only a URL the engine unscrambled can be wrong because of a stale player; a plain one says nothing about it.
            if (signatures.isNotEmpty() || nValues.isNotEmpty()) engine.invalidate()
            return Attempt.CutOff
        }
        return Attempt.Resolved(urls)
    }

    private var playerId: String? = null

    private suspend fun playerIdOrThrow(): String {
        // decode() needs the player id; playerInfo() is cached by the engine for 30 minutes.
        return playerId ?: engine.playerInfo()?.playerId?.also { playerId = it } ?: error("no player id")
    }

    private suspend fun requestPlayer(
        client: YouTubeClient,
        videoId: String,
        signatureTimestamp: Int?,
        visitorData: String?,
    ): JsonObject {
        val locale = YouTubeLocale(gl = getCountry(), hl = getLanguage())
        val body =
            PlayerBody(
                context = client.toContext(locale, visitorData),
                videoId = videoId,
                playlistId = null,
                cpn = null,
                playbackContext =
                    PlayerBody.PlaybackContext(
                        PlayerBody.PlaybackContext.ContentPlaybackContext(signatureTimestamp = signatureTimestamp ?: 20073),
                    ),
            )
        val text =
            http
                .post {
                    url(
                        when {
                            client.referer != null -> "https://music.youtube.com/youtubei/v1/player"
                            client.clientName == "VISIONOS" -> "https://youtubei.googleapis.com/youtubei/v1/player"
                            else -> "https://www.youtube.com/youtubei/v1/player"
                        },
                    )
                    if (client.referer != null) {
                        header(HttpHeaders.Origin, "https://music.youtube.com")
                        header(HttpHeaders.Referrer, client.referer)
                    }
                    if (visitorData != null) header("X-Goog-Visitor-Id", visitorData)
                    parameter("prettyPrint", false)
                    contentType(ContentType.Application.Json)
                    userAgent(client.userAgent)
                    header("X-YouTube-Client-Name", "${client.xClientName ?: 1}")
                    header("X-YouTube-Client-Version", client.clientVersion)
                    setBody(json.encodeToString(PlayerBody.serializer(), body))
                }.bodyAsText()
        return json.parseToJsonElement(text).jsonObject
    }

    @Volatile
    private var webVisitorData: String? = null

    /** Web clients are refused ("page needs to be reloaded") without a visitorData; music.youtube.com hands one out. */
    private suspend fun visitorDataFor(client: YouTubeClient): String? {
        if (!client.clientName.startsWith("WEB") && client.clientName != "VISIONOS") return null
        webVisitorData?.let { return it }
        val text =
            runCatching {
                http.get("https://music.youtube.com/sw.js_data") { userAgent(YouTubeClient.USER_AGENT_WEB) }.bodyAsText()
            }.onFailure { rethrowCancel(it) }.getOrNull() ?: return null
        return VISITOR_DATA_REGEX.find(text)?.groupValues?.get(1)?.also { webVisitorData = it }
    }

    /**
     * A 2-byte ranged GET from the middle of the file: 200 or 206 means the CDN will serve this URL.
     * The middle, not the start: URLs that are not allowed past the first ~1-2 MB answer the start fine.
     */
    private suspend fun isServed(
        url: String,
        client: YouTubeClient,
    ): Boolean =
        withTimeoutOrNull(10_000L) {
            val response =
                http.get(url) {
                    userAgent(client.userAgent)
                    val middle = (contentLengthOfUrl(url) ?: 0L) / 2
                    header(HttpHeaders.Range, "bytes=$middle-${middle + 1}")
                }
            val ok = response.status.value == 200 || response.status.value == 206
            if (!ok) Logger.w(TAG, "CDN answered ${response.status.value} for the middle of the file (clen=${contentLengthOfUrl(url)})")
            ok
        } ?: false

    private fun rethrowCancel(t: Throwable) {
        if (t is CancellationException) throw t
    }

    private val bridgedLogger =
        InnerTubeLogger { event ->
            val message = event.message + event.details.entries.joinToString(prefix = " [", postfix = "]") { "${it.key}=${it.value}" }
            when (event.level) {
                InnerTubeLogLevel.DEBUG -> Logger.d(TAG, message)
                InnerTubeLogLevel.INFO -> Logger.i(TAG, message)
                InnerTubeLogLevel.WARN -> Logger.w(TAG, message)
                InnerTubeLogLevel.ERROR -> Logger.e(TAG, message)
            }
        }
}
