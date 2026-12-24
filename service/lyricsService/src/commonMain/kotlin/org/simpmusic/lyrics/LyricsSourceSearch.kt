package org.simpmusic.lyrics

import com.maxrave.domain.utils.trackMatchScore
import io.ktor.client.call.body
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import kotlinx.serialization.json.Json
import org.simpmusic.lyrics.domain.Lyrics
import org.simpmusic.lyrics.models.response.KuGouLyricsFileResponse
import org.simpmusic.lyrics.models.response.KuGouLyricsSearchResponse
import org.simpmusic.lyrics.models.response.KuGouSongSearchResponse
import org.simpmusic.lyrics.models.response.LrcRedSearchResponse
import org.simpmusic.lyrics.models.response.LrclibObject
import org.simpmusic.lyrics.models.response.NetEaseLyricsResponse
import org.simpmusic.lyrics.models.response.NetEaseSearchResponse
import org.simpmusic.lyrics.models.response.UnisonResponse
import org.simpmusic.lyrics.models.response.YouLyPlusResponse
import org.simpmusic.lyrics.parser.artistForLyricsSearch
import org.simpmusic.lyrics.parser.forLyricsSearch
import org.simpmusic.lyrics.parser.parseKuGouFile
import org.simpmusic.lyrics.parser.parseLrclibLyrics
import org.simpmusic.lyrics.parser.parseNetEaseLines
import org.simpmusic.lyrics.parser.parseNetEaseWords
import org.simpmusic.lyrics.parser.parseTtmlLyrics
import org.simpmusic.lyrics.parser.toLyrics
import org.simpmusic.lyrics.parser.withoutCredits
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.math.abs

/**
 * The song whose lyrics are wanted.
 *
 * With [exact] only the song itself counts, by the rule every source follows ([trackMatchScore], and a
 * length within 3 seconds), and the first copy ends the search. Without it the user is choosing: the closest
 * few come back, whatever they are called.
 */
data class LyricsSearch(
    val title: String,
    val artist: String,
    val durationSeconds: Int?,
    val exact: Boolean,
    /** For a source that files lyrics by YouTube video. */
    val videoId: String? = null,
)

/** A copy of some song's lyrics, with the song as its source names it. */
data class FoundLyrics(
    val title: String,
    val artist: String,
    val durationSeconds: Int?,
    val lyrics: Lyrics,
)

internal class LyricsSourceSearch(
    private val service: SimpMusicLyrics,
) {
    private val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
            coerceInputValues = true
        }

    suspend fun lrcRed(search: LyricsSearch): List<FoundLyrics> {
        val answer = service.searchLrcRed("${search.title} ${search.artist}".trim()).textOrNull() ?: return emptyList()
        val results =
            json.decodeFromString<LrcRedSearchResponse>(answer).results.filter {
                it.lyricsUrl?.startsWith("https://lrc.red/") == true && (it.timingType == "word" || it.timingType == "line")
            }
        val ranked = search.rank(results) { SongLabel(it.trackName.orEmpty(), it.artistName.orEmpty().splitArtists(), it.duration) }
        return search.load(if (search.exact) ranked.sortedByDescending { it.timingType == "word" } else ranked) { result ->
            val ttml = service.fetchLrcRedLyrics(result.lyricsUrl.orEmpty()).textOrNull() ?: return@load null
            val lyrics = parseTtmlLyrics(ttml).takeUnless { it.lyrics?.lines.isNullOrEmpty() } ?: return@load null
            FoundLyrics(
                title = result.trackName.orEmpty(),
                artist = result.artistName.orEmpty(),
                durationSeconds = result.duration?.toInt(),
                lyrics = lyrics.copy(id = result.id),
            )
        }
    }

    /**
     * YouLyPlus picks the song and the best timed lyrics itself, so there is one answer to check. Its servers are
     * run by volunteers: the one that answered last is asked first, and the next only when it cannot be reached.
     */
    suspend fun youLyPlus(search: LyricsSearch): List<FoundLyrics> {
        // Its search takes a title at its word: "(Official Music Video)" finds nothing.
        val title = search.title.forLyricsSearch()
        val artist = search.artist.artistForLyricsSearch()
        var failure: Exception? = null
        for (server in listOf(youLyPlusServer) + (YOULYPLUS_SERVERS - youLyPlusServer)) {
            val body =
                try {
                    val response = service.getYouLyPlusLyrics(server, title, artist, search.durationSeconds)
                    val text = response.bodyAsText()
                    // A server that is down answers with its host's own error page, in 404 too.
                    if (!text.trimStart().startsWith("{") || response.status.value !in setOf(200, 404)) {
                        throw IllegalStateException("$server answered ${response.status.value}")
                    }
                    text
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    failure = error
                    continue
                }
            youLyPlusServer = server
            val answer = json.decodeFromString<YouLyPlusResponse>(body)
            val lyrics = answer.toLyrics() ?: return emptyList()
            val song = answer.metadata
            val seconds =
                answer.processingTime
                    ?.song
                    ?.duration
            val found =
                FoundLyrics(
                    title = song?.title.orEmpty(),
                    artist = song?.artist.orEmpty(),
                    durationSeconds = seconds?.toInt(),
                    lyrics = lyrics,
                )
            return search.rank(listOf(found)) { SongLabel(it.title, it.artist.splitArtists(), seconds) }
        }
        throw failure ?: IllegalStateException("No YouLyPlus server answered")
    }

    /** By this very video first; a match by name has to pass the same rule as everywhere else. */
    suspend fun unison(search: LyricsSearch): List<FoundLyrics> {
        val byVideo = search.videoId?.let { service.getUnisonLyrics(it).textOrNull()?.unisonLyrics() }
        if (byVideo != null) return listOf(byVideo)
        val byName =
            service
                .getUnisonLyrics(search.title.forLyricsSearch(), search.artist.artistForLyricsSearch(), search.durationSeconds)
                .textOrNull()
                ?.unisonLyrics() ?: return emptyList()
        // It says nothing about the length of what it found; it already held it to within 2 seconds of ours.
        return search.rank(listOf(byName)) { SongLabel(it.title, it.artist.splitArtists(), null) }
    }

    private fun String.unisonLyrics(): FoundLyrics? {
        val copy = json.decodeFromString<UnisonResponse>(this).data ?: return null
        val lyrics = copy.toLyrics()?.takeUnless { it.lyrics?.lines.isNullOrEmpty() } ?: return null
        return FoundLyrics(title = copy.song.orEmpty(), artist = copy.artist.orEmpty(), durationSeconds = null, lyrics = lyrics)
    }

    @OptIn(ExperimentalEncodingApi::class)
    suspend fun kuGou(search: LyricsSearch): List<FoundLyrics> {
        // KuGou finds nothing for "Song (feat. Someone)", so the bracketed part stays out of the question.
        val title = search.title.replace(BRACKETED, " ").trim().ifEmpty { search.title }
        val answer = service.searchKuGouSongs("$title ${search.artist}".trim()).textOrNull() ?: return emptyList()
        val songs =
            json
                .decodeFromString<KuGouSongSearchResponse>(answer)
                .data
                ?.info
                .orEmpty()
                .filter { it.hash.isNotEmpty() }
        return search.load(search.rank(songs) { SongLabel(it.songname, it.singername.splitArtists(), it.duration.toDouble()) }) { song ->
            val candidate =
                service
                    .searchKuGouLyrics(song.hash, song.duration * 1_000L)
                    .textOrNull()
                    ?.let { json.decodeFromString<KuGouLyricsSearchResponse>(it) }
                    ?.candidates
                    ?.firstOrNull() ?: return@load null
            val content =
                service
                    .downloadKuGouLyrics(candidate.id, candidate.accesskey)
                    .textOrNull()
                    ?.let { json.decodeFromString<KuGouLyricsFileResponse>(it) }
                    ?.content
                    ?.takeIf { it.isNotEmpty() } ?: return@load null
            val file = parseKuGouFile(Base64.decode(content)) ?: return@load null
            // A recording can be filed with another one's lyrics: a search for Adele's "Skyfall" was answered
            // with a tribute band's file. The file says which recording it was timed to.
            if (search.exact && file.title.isNotBlank() && trackMatchScore(search.title, emptyList(), file.title, emptyList()) <= 0f) {
                return@load null
            }
            val lines = file.lines.withoutCredits(titleLineOf = listOf(file.title, file.artist, song.songname)) ?: return@load null
            FoundLyrics(
                title = file.title.ifBlank { song.songname },
                artist = file.artist.ifBlank { song.singername },
                durationSeconds = song.duration,
                lyrics = lines.toLyrics(candidate.id, wordByWord = true),
            )
        }
    }

    suspend fun netEase(search: LyricsSearch): List<FoundLyrics> {
        val answer = service.searchNetEaseSongs("${search.title} ${search.artist}".trim()).textOrNull() ?: return emptyList()
        val songs =
            json
                .decodeFromString<NetEaseSearchResponse>(answer)
                .result
                ?.songs
                .orEmpty()
        val ranked = search.rank(songs) { song -> SongLabel(song.name, song.artists.mapNotNull { it.name }, song.durationMs / 1_000.0) }
        return search.load(ranked) { song ->
            val file = service.fetchNetEaseLyrics(song.id).textOrNull()?.let { json.decodeFromString<NetEaseLyricsResponse>(it) } ?: return@load null
            val lyrics =
                file.yrc
                    ?.lyric
                    ?.let(::parseNetEaseWords)
                    ?.withoutCredits()
                    ?.toLyrics(song.id.toString(), wordByWord = true)
                    ?: file.lrc
                        ?.lyric
                        ?.let(::parseNetEaseLines)
                        ?.withoutCredits()
                        ?.toLyrics(song.id.toString(), wordByWord = false)
                    ?: return@load null
            FoundLyrics(
                title = song.name,
                artist = song.artists.mapNotNull { it.name }.joinToString(", "),
                durationSeconds = (song.durationMs / 1_000L).toInt(),
                lyrics = lyrics,
            )
        }
    }

    /** LRCLIB's answer already holds the lyrics of every record, so nothing more is asked for. */
    suspend fun lrclib(search: LyricsSearch): List<FoundLyrics> {
        val records = service.searchLrclibLyrics(q_track = search.title, q_artist = search.artist).body<List<LrclibObject>>()
        val ranked =
            search.rank(records) { record ->
                SongLabel(record.trackName ?: record.name, record.artistName.orEmpty().splitArtists(), record.duration?.toDouble())
            }
        return ranked
            .mapNotNull { record ->
                parseLrclibLyrics(record)?.let { lyrics ->
                    FoundLyrics(
                        title = record.trackName ?: record.name,
                        artist = record.artistName.orEmpty(),
                        durationSeconds = record.duration?.toInt(),
                        lyrics = lyrics.copy(id = record.id.toString()),
                    )
                }
            }.take(MAX_LRCLIB_RECORDS)
    }

    private class SongLabel(
        val title: String,
        val artists: List<String>,
        val durationSeconds: Double?,
    )

    /** Closest first: by name, then by length. */
    private fun <T> LyricsSearch.rank(
        results: List<T>,
        label: (T) -> SongLabel,
    ): List<T> =
        results
            .mapNotNull { result ->
                val song = label(result)
                val score = trackMatchScore(title, listOf(artist).filter { it.isNotBlank() }, song.title, song.artists)
                val wanted = durationSeconds?.takeIf { it > 0 }
                val gap = if (wanted == null || song.durationSeconds == null) 0.0 else abs(song.durationSeconds - wanted)
                if (exact && (score <= 0f || gap > DURATION_TOLERANCE_SECONDS)) null else Triple(result, score, gap)
            }.sortedWith(compareByDescending<Triple<T, Float, Double>> { it.second }.thenBy { it.third })
            .map { it.first }

    private suspend fun <T> LyricsSearch.load(
        ranked: List<T>,
        fetch: suspend (T) -> FoundLyrics?,
    ): List<FoundLyrics> {
        val found = ArrayList<FoundLyrics>()
        var failure: Exception? = null
        for (result in ranked.take(MAX_LOOKUPS)) {
            try {
                fetch(result)?.let { found.add(it) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // One copy that cannot be read does not hide the others.
                failure = error
            }
            if (exact && found.isNotEmpty()) break
        }
        // With nothing but failures the source failed, which is not the same as having no lyrics.
        if (found.isEmpty()) failure?.let { throw it }
        return found
    }

    private fun String.splitArtists(): List<String> = split('、', ',', '&', '/').map { it.trim() }

    /** Null for "nothing here"; any other refusal is an error of the source. */
    private suspend fun HttpResponse.textOrNull(): String? =
        when (status.value) {
            in 200..299 -> bodyAsText()
            404 -> null
            else -> throw IllegalStateException("${call.request.url.host} answered ${status.value}")
        }

    private companion object {
        val YOULYPLUS_SERVERS =
            listOf("https://lyricsplus.binimum.org", "https://lyricsplus.prjktla.my.id", "https://lyricsplus.prjktla.workers.dev")

        /** The server that answered last, for the rest of this run. */
        var youLyPlusServer = YOULYPLUS_SERVERS.first()

        const val DURATION_TOLERANCE_SECONDS = 3.0

        /** Songs whose lyrics are fetched from one source in one search. */
        const val MAX_LOOKUPS = 3
        const val MAX_LRCLIB_RECORDS = 6
        val BRACKETED = Regex("[(（\\[][^)）\\]]*[)）\\]]")
    }
}
