package org.simpmusic.lyrics

import com.maxrave.ktorext.crypto.Hmac
import com.maxrave.ktorext.crypto.HmacUri
import com.maxrave.logger.Logger
import io.ktor.client.call.body
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import org.simpmusic.lyrics.am.AMAlbumResource
import org.simpmusic.lyrics.am.AMApiException
import org.simpmusic.lyrics.am.AMItem
import org.simpmusic.lyrics.am.AMPage
import org.simpmusic.lyrics.am.AMSongWithAlbum
import org.simpmusic.lyrics.am.parseAMHlsVariants
import org.simpmusic.lyrics.am.pickAMRendition
import org.simpmusic.lyrics.am.AMArtistResource
import org.simpmusic.lyrics.am.AMSearchResponse
import org.simpmusic.lyrics.models.request.AudioAnalysisBody
import org.simpmusic.lyrics.models.request.DeleteBody
import org.simpmusic.lyrics.models.request.LyricsBody
import org.simpmusic.lyrics.models.request.TranslatedLyricsBody
import org.simpmusic.lyrics.models.response.BaseResponse
import org.simpmusic.lyrics.models.response.BetterLyricsResponse
import org.simpmusic.lyrics.models.response.LrclibObject
import org.simpmusic.lyrics.models.response.LyricsResponse
import org.simpmusic.lyrics.models.response.TranslatedLyricsResponse
import org.simpmusic.lyrics.parser.bestLrclibMatch
import org.simpmusic.lyrics.parser.kugouCandidate
import org.simpmusic.lyrics.parser.kugouLrc
import org.simpmusic.lyrics.parser.kugouSongHashes
import org.simpmusic.lyrics.parser.lrcRedIsrc
import org.simpmusic.lyrics.parser.megalobizSheetId
import org.simpmusic.lyrics.parser.parseLrclibLyrics
import org.simpmusic.lyrics.parser.parseSyncedLyrics
import org.simpmusic.lyrics.parser.parseTtmlLyrics
import org.simpmusic.lyrics.parser.parseUnsyncedLyrics
import kotlin.math.abs

private const val TAG = "SimpMusicLyricsClient"

/** An error the SimpMusic Lyrics API answered with; [code] 404 means nobody has added that song yet. */
class SimpMusicLyricsApiException(
    val code: Int,
    message: String,
) : Exception(message)

class SimpMusicLyricsClient {
    private val algorithm = ""

    private val hmacService = Hmac("HmacSHA256", "simpmusic-lyrics")
    private val lyricsService = SimpMusicLyrics()
    private val sourceSearch = LyricsSourceSearch(lyricsService)
    private var insertingLyrics: Pair<String?, Boolean> = (null to false)
    private val isInsertingLyrics: Boolean
        get() = insertingLyrics.second

    private var tooManyRequest: Boolean = false

    private var insertingTranslatedLyrics: Pair<String?, Boolean> = (null to false)
    private val isInsertingTranslatedLyrics: Boolean
        get() = insertingTranslatedLyrics.second

    suspend fun getLyrics(videoId: String): Result<List<LyricsResponse>> =
        runCatching {
            lyricsService.findLyricsByVideoId(videoId).bodyOrThrow<List<LyricsResponse>>()
        }

    suspend fun getTranslatedLyrics(
        videoId: String,
        language: String,
    ): Result<TranslatedLyricsResponse> =
        runCatching {
            if (language.length != 2) {
                throw IllegalArgumentException("Language code must be a 2-letter code")
            }
            lyricsService.findTranslatedLyrics(videoId, language).bodyOrThrow<TranslatedLyricsResponse>()
        }

    suspend fun insertLyrics(lyricsBody: LyricsBody): Result<LyricsResponse> =
        runCatching {
            if (tooManyRequest) {
                throw IllegalStateException("Too many requests, please wait before trying again.")
            }
            if (isInsertingLyrics && insertingLyrics.first == lyricsBody.videoId) {
                throw IllegalStateException("Already inserting lyrics, please wait until the current operation is complete.")
            }
            insertingLyrics = lyricsBody.videoId to true
            val hmacTimestamp =
                hmacService.getMacTimestampPair(
                    HmacUri.BASE_HMAC_URI,
                )
            lyricsService.insertLyrics(lyricsBody, hmacTimestamp).bodyOrThrow<LyricsResponse>()
        }

    suspend fun insertTranslatedLyrics(translatedLyricsBody: TranslatedLyricsBody): Result<TranslatedLyricsResponse> =
        runCatching {
            if (translatedLyricsBody.language.length != 2) {
                throw IllegalArgumentException("Language code must be a 2-letter code")
            }
            if (isInsertingTranslatedLyrics && insertingTranslatedLyrics.first == translatedLyricsBody.videoId) {
                throw IllegalStateException("Already inserting translated lyrics, please wait until the current operation is complete.")
            }
            insertingTranslatedLyrics = translatedLyricsBody.videoId to true
            val hmacTimestamp =
                hmacService.getMacTimestampPair(
                    HmacUri.TRANSLATED_HMAC_URI,
                )
            lyricsService.insertTranslatedLyrics(translatedLyricsBody, hmacTimestamp).bodyOrThrow<TranslatedLyricsResponse>()
        }

    /** One song's audio analysis; the server merges it into what it holds and answers nothing else. */
    suspend fun insertAudioAnalysis(audioAnalysisBody: AudioAnalysisBody): Result<Unit> =
        runCatching {
            val hmacTimestamp = hmacService.getMacTimestampPair(HmacUri.AUDIO_ANALYSIS_HMAC_URI)
            val response = lyricsService.insertAudioAnalysis(audioAnalysisBody, hmacTimestamp)
            if (!response.status.isSuccess()) {
                throw SimpMusicLyricsApiException(response.status.value, "Audio analysis refused with HTTP ${response.status.value}")
            }
        }

    suspend fun voteLyrics(
        lyricsId: String,
        upvote: Boolean,
    ): Result<LyricsResponse> =
        runCatching {
            val hmacTimestamp =
                hmacService.getMacTimestampPair(
                    HmacUri.VOTE_HMAC_URI,
                )
            lyricsService.voteLyrics(lyricsId, upvote, hmacTimestamp).bodyOrThrow<LyricsResponse>()
        }

    suspend fun voteTranslatedLyrics(
        translatedLyricsId: String,
        upvote: Boolean,
    ): Result<TranslatedLyricsResponse> =
        runCatching {
            val hmacTimestamp =
                hmacService.getMacTimestampPair(
                    HmacUri.VOTE_TRANSLATED_HMAC_URI,
                )
            lyricsService.voteTranslatedLyrics(translatedLyricsId, upvote, hmacTimestamp).bodyOrThrow<TranslatedLyricsResponse>()
        }

    /** Deletes lyrics [id] contributed under [contributorEmail]; the server answers 403 when they are someone else's. */
    suspend fun deleteLyrics(
        id: String,
        contributorEmail: String,
    ): Result<LyricsResponse> =
        runCatching {
            val hmacTimestamp = hmacService.getMacTimestampPair(HmacUri.BASE_HMAC_URI)
            lyricsService.deleteLyrics(DeleteBody(id, contributorEmail), hmacTimestamp).bodyOrThrow<LyricsResponse>()
        }

    /** Deletes translation [id] contributed under [contributorEmail]; the server answers 403 when it is someone else's. */
    suspend fun deleteTranslatedLyrics(
        id: String,
        contributorEmail: String,
    ): Result<TranslatedLyricsResponse> =
        runCatching {
            val hmacTimestamp = hmacService.getMacTimestampPair(HmacUri.TRANSLATED_HMAC_URI)
            lyricsService.deleteTranslatedLyrics(DeleteBody(id, contributorEmail), hmacTimestamp).bodyOrThrow<TranslatedLyricsResponse>()
        }

    suspend fun searchLrclibLyrics(
        q_track: String,
        q_artist: String,
        duration: Int?,
    ) = runCatching {
        val rs =
            lyricsService
                .searchLrclibLyrics(
                    q_track = q_track,
                    q_artist = q_artist,
                ).body<List<LrclibObject>>()
        val lrclibObject: LrclibObject? = bestLrclibMatch(rs, q_track, q_artist, duration)
        lrclibObject?.let { record -> parseLrclibLyrics(record)?.copy(id = record.id.toString()) }
    }

    /** KuGou's public lyric endpoints, line-synced. Null when no song of this title and length is there. */
    suspend fun searchKugouLyrics(
        track: String,
        artist: String,
        durationSeconds: Int?,
    ) = runCatching {
        val songs =
            lyricsService.getText(
                "https://mobileservice.kugou.com/api/v3/search/song",
                mapOf("version" to "9108", "plat" to "0", "pagesize" to "8", "showtype" to "0", "keyword" to "$track - $artist"),
            )
        kugouSongHashes(songs, track, artist, durationSeconds)
            .take(3)
            .firstNotNullOfOrNull { hash ->
                val candidates =
                    lyricsService.getText(
                        "https://lyrics.kugou.com/search",
                        mapOf("ver" to "1", "man" to "yes", "client" to "pc", "hash" to hash),
                    )
                val (id, accessKey) = kugouCandidate(candidates) ?: return@firstNotNullOfOrNull null
                kugouLrc(
                    lyricsService.getText(
                        "https://lyrics.kugou.com/download",
                        mapOf("fmt" to "lrc", "charset" to "utf8", "client" to "pc", "ver" to "1", "id" to id, "accesskey" to accessKey),
                    ),
                )
            }?.let { parseSyncedLyrics(it) }
    }

    /** Apple Music's word timing, filed by recording. Null unless a hit is surely this recording. */
    suspend fun searchLrcRedLyrics(
        track: String,
        artist: String,
        durationSeconds: Int?,
    ) = runCatching {
        val search = lyricsService.getText("https://lrc.red/search.json", mapOf("q" to "$track $artist".trim()))
        lrcRedIsrc(search, track, artist, durationSeconds)?.let { isrc ->
            parseTtmlLyrics(lyricsService.getText("https://lrc.red/s/$isrc.ttml"))
        }
    }

    /** Megalobiz's free public API, line-synced. */
    suspend fun searchMegalobizLyrics(
        track: String,
        artist: String,
        durationSeconds: Int?,
    ) = runCatching {
        val base = "https://api.megalobiz.com/api/public/v1"
        val search =
            lyricsService.getText(
                "$base/search",
                buildMap {
                    put("title", track)
                    put("artist", artist)
                    put("limit", "5")
                    durationSeconds?.let { put("duration", it.toString()) }
                },
            )
        megalobizSheetId(search, track, artist, durationSeconds)?.let { id ->
            parseSyncedLyrics(lyricsService.getText("$base/lrc/$id", mapOf("format" to "lrc")))
        }
    }

    suspend fun searchBetterLyrics(
        q_track: String,
        q_artist: String,
        durationSeconds: Int?,
    ) = runCatching {
        val rs =
            lyricsService
                .searchBetterLyrics(
                    q_track = q_track,
                    q_artist = q_artist,
                    durationSeconds = durationSeconds,
                ).body<BetterLyricsResponse>()
        rs.ttml
    }

    suspend fun findLrcRedLyrics(search: LyricsSearch): Result<List<FoundLyrics>> = runCatching { sourceSearch.lrcRed(search) }

    suspend fun findYouLyPlusLyrics(search: LyricsSearch): Result<List<FoundLyrics>> = runCatching { sourceSearch.youLyPlus(search) }

    suspend fun findUnisonLyrics(search: LyricsSearch): Result<List<FoundLyrics>> = runCatching { sourceSearch.unison(search) }

    suspend fun findKuGouLyrics(search: LyricsSearch): Result<List<FoundLyrics>> = runCatching { sourceSearch.kuGou(search) }

    suspend fun findNetEaseLyrics(search: LyricsSearch): Result<List<FoundLyrics>> = runCatching { sourceSearch.netEase(search) }

    /** Every close LRCLIB record, for the user to choose from; [searchLrclibLyrics] picks one by itself. */
    suspend fun findLrclibLyrics(search: LyricsSearch): Result<List<FoundLyrics>> = runCatching { sourceSearch.lrclib(search) }

    suspend fun searchAMArtist(
        name: String,
        limit: Int = 5,
    ): Result<List<AMArtistResource>> =
        runCatching {
            val response = lyricsService.searchAMArtist(name, limit)
            if (response.status.value !in 200..299) {
                throw Exception("AM search failed: ${response.status.value}")
            }
            val parsed = response.body<AMSearchResponse>()
            val resources = parsed.resources?.artists.orEmpty()
            // Keep the search ranking from results.data; fall back to the resources map order.
            parsed.results
                ?.artists
                ?.data
                ?.mapNotNull { resources[it.id] }
                ?: resources.values.toList()
        }

    /**
     * Fetch a single artist by id, including [AMEditorialArtwork] (name-logo PNG) and keyColor.
     * Returns null when the id is not present in the response.
     */
    suspend fun getAMArtist(id: String): Result<AMArtistResource?> =
        runCatching {
            val response = lyricsService.getAMArtist(id)
            if (response.status.value !in 200..299) {
                throw Exception("AM artist fetch failed: ${response.status.value}")
            }
            response
                .body<AMSearchResponse>()
                .resources
                ?.artists
                ?.get(id)
        }

    /**
     * Search the AM catalog for albums, ranked the way AM ranked them. Each result already carries
     * its animated artwork when it has one, so the caller needs no follow-up request.
     */
    suspend fun searchAMAlbum(
        query: String,
        limit: Int = 5,
    ): Result<List<AMAlbumResource>> =
        runCatching {
            val response = lyricsService.searchAMAlbum(query, limit)
            if (response.status.value !in 200..299) {
                throw Exception("AM album search failed: ${response.status.value}")
            }
            val parsed = response.body<AMSearchResponse>()
            val resources = parsed.resources?.albums.orEmpty()
            // Keep the search ranking from results.data; fall back to the resources map order.
            parsed.results
                ?.albums
                ?.data
                ?.mapNotNull { resources[it.id] }
                ?: resources.values.toList()
        }

    /**
     * Tracks reached by title, each paired with the album it appears on.
     *
     * The pairing comes from `relationships.albums`, never from the flat `resources.albums` map:
     * that map holds every album any hit belongs to, so reading an album out of it directly
     * attaches whichever release happens to carry artwork to whatever track was searched for.
     * Order follows the search ranking; the caller still decides which hit is the right track.
     */
    suspend fun searchAMSongsWithAlbums(
        query: String,
        limit: Int = 5,
    ): Result<List<AMSongWithAlbum>> =
        runCatching {
            val response = lyricsService.searchAMSongs(query, limit)
            if (response.status.value !in 200..299) {
                throw Exception("AM song search failed: ${response.status.value}")
            }
            val parsed = response.body<AMSearchResponse>()
            val songs = parsed.resources?.songs.orEmpty()
            val albums = parsed.resources?.albums.orEmpty()
            val ranked =
                parsed.results
                    ?.songs
                    ?.data
                    ?.mapNotNull { songs[it.id] }
                    ?: songs.values.toList()
            ranked.mapNotNull { song ->
                val albumId =
                    song.relationships
                        ?.albums
                        ?.data
                        ?.firstOrNull()
                        ?.id
                val album = albumId?.let { albums[it] } ?: return@mapNotNull null
                AMSongWithAlbum(
                    songName = song.attributes?.name,
                    artistName = song.attributes?.artistName,
                    durationInMillis = song.attributes?.durationInMillis,
                    album = album,
                )
            }
        }

    /** A public playlist with its first tracks inline (`relationships.tracks`); null when there is none. */
    suspend fun getAMPlaylist(
        storefront: String,
        id: String,
    ): Result<AMItem?> = getAMPage("/v1/catalog/$storefront/playlists/$id?limit[tracks]=100").map { it.data.firstOrNull() }

    /**
     * One page of [path], which is a request path or the `next` of an earlier page. [userToken] is
     * needed for a listener's own library. Fails with [AMApiException] on any error status.
     */
    suspend fun getAMPage(
        path: String,
        userToken: String? = null,
    ): Result<AMPage> =
        runCatching {
            val response = lyricsService.getAM(path, userToken)
            if (response.status.value !in 200..299) throw AMApiException(response.status.value)
            response.body<AMPage>()
        }

    /**
     * Resolve an animated-artwork master playlist down to the single rendition worth playing, and
     * return its media-playlist url.
     *
     * Doing this here rather than leaving it to the player is what makes the two platforms agree:
     * mpv defaults to `--hls-bitrate=max` and would take the top of the ladder — on a measured
     * artwork that is 2048x2732 10-bit HEVC at 20 Mbps, 52 MB for a 22-second loop — while
     * ExoPlayer would pick by its own bandwidth estimate. Handing both a chosen rendition removes
     * the question. Returns null when the url is not a master playlist.
     */
    suspend fun selectAMRendition(
        masterUrl: String,
        minWidth: Int,
    ): Result<String?> =
        runCatching {
            val response = lyricsService.fetchAMHlsPlaylist(masterUrl)
            if (response.status.value !in 200..299) {
                throw Exception("AM playlist fetch failed: ${response.status.value}")
            }
            parseAMHlsVariants(response.bodyAsText(), masterUrl)
                .pickAMRendition(minWidth)
                ?.uri
        }

    private suspend inline fun <reified T> HttpResponse.bodyOrThrow(): T {
        if (this.status.value == 429) {
            tooManyRequest = true
            Logger.e(TAG, "Too many requests: ${this.status.value}")
        } else {
            tooManyRequest = false
        }
        try {
            val data = body<BaseResponse<T>>()
            if (data.error != null) {
                val error = data.error
                val message = "Error response: ${error.reason} (code: ${error.code})"
                // 404 is the normal answer for a song nobody has added lyrics for, not a failure.
                if (error.code == 404) Logger.d(TAG, message) else Logger.e(TAG, message)
                throw SimpMusicLyricsApiException(error.code, message)
            }
            return data.data ?: throw Exception("Response data is null")
        } catch (e: Exception) {
            throw e
        }
    }
}
