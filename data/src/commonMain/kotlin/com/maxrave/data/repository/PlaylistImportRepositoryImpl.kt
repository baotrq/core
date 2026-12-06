package com.maxrave.data.repository

import com.maxrave.data.db.datasource.LocalDataSource
import com.maxrave.data.importplaylist.TrackMatcher
import com.maxrave.data.mapping.toTrack
import com.maxrave.domain.data.entities.LocalPlaylistEntity
import com.maxrave.domain.data.entities.PairSongLocalPlaylist
import com.maxrave.domain.data.model.browse.playlist.Author
import com.maxrave.domain.data.model.browse.playlist.PlaylistState
import com.maxrave.domain.data.model.importdata.ImportService
import com.maxrave.domain.data.model.importdata.ImportSource
import com.maxrave.domain.data.model.importdata.PlaylistImportProgress
import com.maxrave.domain.data.model.searchResult.songs.Thumbnail
import com.maxrave.domain.extension.now
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.repository.LocalPlaylistRepository
import com.maxrave.domain.repository.PlaylistImportRepository
import com.maxrave.domain.repository.PlaylistRepository
import com.maxrave.domain.utils.LocalResource
import com.maxrave.domain.utils.Resource
import com.maxrave.domain.utils.toSongEntity
import com.maxrave.kotlinytmusicscraper.YouTube
import com.maxrave.kotlinytmusicscraper.models.SongItem
import com.maxrave.logger.Logger
import com.maxrave.spotify.Spotify
import com.maxrave.spotify.SpotifyApiException
import com.maxrave.spotify.SpotifyPlaylistInfo
import com.maxrave.spotify.SpotifyPlaylistTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlin.time.Clock

private const val TAG = "PlaylistImport"

// Searches run in parallel, but not so many that YouTube starts refusing them.
private const val MATCH_CONCURRENCY = 4
private const val SPOTIFY_PAGE = 100

// Liked Songs can run to thousands; a cap keeps one import from running for half an hour.
private const val MAX_SPOTIFY_TRACKS = 5000

/** YouTube Music's Liked Music playlist, which goes to Favorites rather than becoming a playlist. */
const val YOUTUBE_LIKED_MUSIC = "LM"
private const val LIKED_SYNC_INTERVAL_MS = 15 * 60 * 1000L
private const val SPOTIFY_LIKED_PLAYLIST_KEY = "spotify_liked_playlist_id"

/** DataStore key holding what a Spotify import needs to be re-synced: [SpotifyImportRecord]. */
private fun recordKey(localPlaylistId: Long) = "spotify_import_$localPlaylistId"

/**
 * Hands the import record of playlist [from] to [to], unless [to] already has one. Library sync's
 * duplicate cleanup calls it before deleting [from], or Re-sync from Spotify and the origin tag
 * would go with the copy that held the record. There is no remove API, so [from]'s key stays
 * behind, the same as when a playlist is deleted.
 */
internal suspend fun DataStoreManager.moveSpotifyImportRecord(
    from: Long,
    to: Long,
) {
    if (from == to || getString(recordKey(to)).first() != null) return
    val record = getString(recordKey(from)).first() ?: return
    putString(recordKey(to), record)
}

/**
 * Where a local playlist came from on Spotify, and every Spotify track already handled for it
 * (added or not found). Re-sync adds only tracks missing from [seen], so a song the user deleted
 * here does not come back.
 */
@Serializable
private data class SpotifyImportRecord(
    val source: String,
    val seen: List<String>,
)

internal class PlaylistImportRepositoryImpl(
    private val localDataSource: LocalDataSource,
    private val dataStoreManager: DataStoreManager,
    private val spotify: Spotify,
    private val youTube: YouTube,
    private val playlistRepository: PlaylistRepository,
    private val localPlaylistRepository: LocalPlaylistRepository,
) : PlaylistImportRepository {
    private val json = Json { ignoreUnknownKeys = true }

    private val importChanges = MutableStateFlow(0L)

    override fun importChanges(): Flow<Long> = importChanges

    private val anonymousLock = Mutex()
    private var anonymousToken: Pair<String, Long>? = null

    override suspend fun preview(source: ImportSource): Result<ImportSource> =
        runCatching {
            when (source.service) {
                ImportService.YOUTUBE -> previewYouTube(source)
                ImportService.SPOTIFY -> previewSpotify(source)
            }
        }.onFailure { Logger.w(TAG, "preview ${source.service} failed: ${it.message}") }

    private suspend fun previewYouTube(source: ImportSource): ImportSource {
        val result =
            playlistRepository
                .getPlaylistData(source.id, "")
                .first()
        val browse = (result as? Resource.Success)?.data?.first ?: throw Exception(result.message ?: "Playlist not found")
        return source.copy(
            title = browse.title,
            thumbnail = browse.thumbnails.lastOrNull()?.url,
            owner = browse.author.name,
            trackCount = browse.trackCount.takeIf { it > 0 },
        )
    }

    private suspend fun previewSpotify(source: ImportSource): ImportSource {
        if (source.isLikedSongs) {
            val tokens = spotifyTokens(requireLogin = true)
            val (_, total) = spotify.fetchLikedSongs(tokens.first, tokens.second, 0, 1).getOrThrow()
            return source.copy(title = "Spotify Liked Songs", trackCount = total)
        }
        val info =
            readSpotifyPage(source.id, offset = 0, limit = 1).getOrNull()
                ?: spotify.getEmbedPlaylist(source.id).getOrThrow()
        return source.copy(
            title = info.name,
            thumbnail = info.imageUrl,
            owner = info.owner,
            trackCount = info.total ?: spotify.getPlaylistSongCount(source.id) ?: info.tracks.size,
        )
    }

    override suspend fun spotifyLibrary(): Result<List<ImportSource>> =
        runCatching {
            val (token, clientToken) = spotifyTokens(requireLogin = true)
            val liked = spotify.fetchLikedSongs(token, clientToken, 0, 1).getOrThrow()
            val playlists = mutableListOf<SpotifyPlaylistInfo>()
            var offset = 0
            while (true) {
                val (page, total) = spotify.fetchLibraryPlaylists(token, clientToken, offset, 50).getOrThrow()
                playlists += page
                offset += 50
                if (page.isEmpty() || offset >= (total ?: 0) || offset >= 1000) break
            }
            listOf(
                ImportSource(ImportService.SPOTIFY, ImportSource.LIKED_SONGS, "Spotify Liked Songs", trackCount = liked.second),
            ) +
                playlists.distinctBy { it.id }.map {
                    ImportSource(ImportService.SPOTIFY, it.id, it.name, it.imageUrl, it.owner, it.total)
                }
        }.onFailure { Logger.w(TAG, "spotifyLibrary failed: ${it.message}") }

    override fun import(source: ImportSource): Flow<PlaylistImportProgress> =
        channelFlow {
            send(PlaylistImportProgress.Reading)
            try {
                when (source.service) {
                    ImportService.YOUTUBE -> importYouTube(source) { send(it) }
                    ImportService.SPOTIFY -> importSpotify(source, existingPlaylistId = null) { send(it) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(TAG, "import ${source.service} failed: ${e.message}")
                send(e.toProgressError())
            }
        }.flowOn(Dispatchers.IO)

    override suspend fun isSpotifyImport(localPlaylistId: Long): Boolean =
        dataStoreManager.getString(recordKey(localPlaylistId)).first() != null

    override suspend fun spotifySourceOf(localPlaylistId: Long): String? = readRecord(localPlaylistId)?.source

    override fun resync(localPlaylistId: Long): Flow<PlaylistImportProgress> =
        channelFlow {
            send(PlaylistImportProgress.Reading)
            try {
                val record = readRecord(localPlaylistId) ?: throw Exception("This playlist was not imported from Spotify")
                val source = ImportSource(ImportService.SPOTIFY, record.source)
                importSpotify(source, existingPlaylistId = localPlaylistId) { send(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(TAG, "resync failed: ${e.message}")
                send(e.toProgressError())
            }
        }.flowOn(Dispatchers.IO)

    private val spotifyLikedLock = Mutex()
    private var spotifyLikedSyncedAt = 0L

    override suspend fun syncSpotifyLiked(force: Boolean): Result<Int> =
        runCatching {
            spotifyLikedLock.withLock {
                val nowMs = Clock.System.now().toEpochMilliseconds()
                if (dataStoreManager.spdc.first().isEmpty()) return@runCatching 0
                if (!force && nowMs - spotifyLikedSyncedAt < LIKED_SYNC_INTERVAL_MS) return@runCatching 0
                // Automatic only after the user imported Liked Songs once.
                val playlistId = spotifyLikedPlaylistId() ?: return@runCatching 0
                spotifyLikedSyncedAt = nowMs
                var added = 0
                importSpotify(ImportSource(ImportService.SPOTIFY, ImportSource.LIKED_SONGS), existingPlaylistId = playlistId) { progress ->
                    if (progress is PlaylistImportProgress.Done) added = progress.added
                }
                added
            }
        }.onFailure { Logger.w(TAG, "Spotify liked sync failed: ${it.message}") }

    /** The local playlist Liked Songs was imported into, if it still exists. */
    private suspend fun spotifyLikedPlaylistId(): Long? {
        val remembered = dataStoreManager.getString(SPOTIFY_LIKED_PLAYLIST_KEY).first()?.toLongOrNull()
        if (remembered != null && localDataSource.getLocalPlaylist(remembered) != null && readRecord(remembered)?.source == ImportSource.LIKED_SONGS) {
            return remembered
        }
        // Imported by a build that did not remember it, or the remembered one was deleted.
        val found =
            localDataSource.getAllLocalPlaylists(1000, 0).firstOrNull { readRecord(it.id)?.source == ImportSource.LIKED_SONGS }?.id
        found?.let { dataStoreManager.putString(SPOTIFY_LIKED_PLAYLIST_KEY, it.toString()) }
        return found
    }

    // ── YouTube ─────────────────────────────────────────────────────────

    private val likedSyncLock = Mutex()
    private var likedSyncedAt = 0L

    override suspend fun syncYouTubeLiked(force: Boolean): Result<Int> =
        runCatching {
            likedSyncLock.withLock {
                val nowMs = Clock.System.now().toEpochMilliseconds()
                if (dataStoreManager.loggedIn.first() != DataStoreManager.TRUE) return@runCatching 0
                if (!force && nowMs - likedSyncedAt < LIKED_SYNC_INTERVAL_MS) return@runCatching 0
                // At launch this runs before the session cookie reaches the YouTube client; asking
                // then answers with a bare "Error".
                YouTubeSession.awaitApplied()
                val result = playlistRepository.getFullPlaylistData(YOUTUBE_LIKED_MUSIC, "").first()
                val tracks = (result as? Resource.Success)?.data?.tracks ?: throw Exception(result.message ?: "Liked Music not found")
                likedSyncedAt = nowMs
                // Not per account: the session cookie rotates, and a record that reset with it would
                // like again every song the user had unliked here.
                val key = "youtube_liked_seen"
                val seen =
                    dataStoreManager.getString(key).first()?.let {
                        runCatching { json.decodeFromString(ListSerializer(String.serializer()), it) }.getOrNull()
                    }.orEmpty().toSet()
                val fresh = tracks.distinctBy { it.videoId }.filter { it.videoId !in seen }
                // Liked Music lists the newest like first; marking oldest first leaves the newest
                // with the latest favoriteAt, so Favorites keeps YouTube's order.
                fresh.reversed().forEach { track ->
                    localDataSource.insertSong(track.toSongEntity())
                    localDataSource.updateLiked(1, track.videoId)
                }
                dataStoreManager.putString(key, json.encodeToString(ListSerializer(String.serializer()), (seen + tracks.map { it.videoId }).toList()))
                Logger.i(TAG, "YouTube liked: ${fresh.size} new of ${tracks.size}")
                fresh.size
            }
        }.onFailure { Logger.w(TAG, "YouTube liked sync failed: ${it.message}") }

    private suspend fun importYouTube(
        source: ImportSource,
        emit: suspend (PlaylistImportProgress) -> Unit,
    ) {
        val result =
            playlistRepository
                .getFullPlaylistData(source.id, "")
                .first()
        val browse = (result as? Resource.Success)?.data ?: throw Exception(result.message ?: "Playlist not found")
        val tracks = browse.tracks.distinctBy { it.videoId }
        if (tracks.isEmpty()) throw Exception("This playlist is empty")
        // The same path as "Save to local playlist", so the copy stays linked to YouTube.
        val state =
            PlaylistState(
                id = source.id,
                title = browse.title,
                isRadio = false,
                author = Author(browse.author.id, browse.author.name),
                thumbnail = browse.thumbnails.lastOrNull()?.url,
                year = browse.year,
                trackCount = tracks.size,
            )
        val outcome =
            localPlaylistRepository
                .syncYouTubePlaylistToLocalPlaylist(state, tracks, "ok", "error")
                .filter { it !is LocalResource.Loading }
                .first()
        // The setVideoId step can fail after the playlist and its songs are written; the copy is
        // still there, so only a missing playlist counts as a failure.
        val localId =
            localDataSource.getLocalPlaylistByYoutubePlaylistId(source.id)?.id
                ?: throw Exception((outcome as? LocalResource.Error)?.message ?: "Could not save the playlist")
        emit(PlaylistImportProgress.Done(localId, browse.title, tracks.size, emptyList()))
    }

    // ── Spotify ─────────────────────────────────────────────────────────

    private suspend fun importSpotify(
        source: ImportSource,
        existingPlaylistId: Long?,
        emit: suspend (PlaylistImportProgress) -> Unit,
    ) {
        val read = readAllSpotifyTracks(source)
        val record = existingPlaylistId?.let { readRecord(it) }
        val seen = record?.seen?.toSet().orEmpty()
        val todo = read.tracks.distinctBy { it.id }.filter { it.id !in seen }

        emit(PlaylistImportProgress.Matching(0, todo.size))
        val matched = matchAll(todo) { done -> emit(PlaylistImportProgress.Matching(done, todo.size)) }

        val found = matched.mapNotNull { it.second }.distinctBy { it.videoId }
        val unmatched =
            matched.filter { it.second == null }.map { (track, _) ->
                listOf(track.name, track.artists.joinToString(", ")).filter { it.isNotBlank() }.joinToString(" – ")
            }
        localDataSource.insertSongs(found.map { it.toSongEntity() })
        if (source.isLikedSongs) {
            // Spotify lists the newest like first; oldest first keeps that order in Favorites.
            found.reversed().forEach { localDataSource.updateLiked(1, it.videoId) }
        }

        val playlistId =
            if (existingPlaylistId == null) {
                val id =
                    localDataSource.insertLocalPlaylistWithTracks(
                        LocalPlaylistEntity(title = read.title, thumbnail = read.imageUrl, tracks = found.map { it.videoId }),
                        found.map { it.videoId },
                    )
                if (id == -1L) throw Exception("Could not save the playlist")
                id
            } else {
                appendToPlaylist(existingPlaylistId, found.map { it.videoId })
                existingPlaylistId
            }

        if (source.isLikedSongs) dataStoreManager.putString(SPOTIFY_LIKED_PLAYLIST_KEY, playlistId.toString())
        val newSeen = (record?.seen.orEmpty() + todo.map { it.id }).distinct()
        dataStoreManager.putString(
            recordKey(playlistId),
            json.encodeToString(SpotifyImportRecord.serializer(), SpotifyImportRecord(source.id, newSeen)),
        )
        importChanges.update { it + 1 }
        Logger.i(TAG, "spotify ${source.id}: ${found.size} added, ${unmatched.size} not found, read ${read.tracks.size}/${read.total}")
        emit(
            PlaylistImportProgress.Done(
                localPlaylistId = playlistId,
                title = read.title,
                added = found.size,
                unmatched = unmatched,
                partialOf = read.total?.takeIf { read.partial && it > read.tracks.size },
                toFavorites = source.isLikedSongs,
            ),
        )
    }

    private suspend fun appendToPlaylist(
        playlistId: Long,
        videoIds: List<String>,
    ) {
        val playlist = localDataSource.getLocalPlaylist(playlistId) ?: throw Exception("The playlist no longer exists")
        val current = playlist.tracks.orEmpty()
        val toAdd = videoIds.filter { it !in current }
        if (toAdd.isEmpty()) return
        toAdd.forEachIndexed { i, videoId ->
            localDataSource.insertPairSongLocalPlaylist(
                PairSongLocalPlaylist(
                    playlistId = playlistId,
                    songId = videoId,
                    position = current.size + i,
                    inPlaylist = now(),
                ),
            )
        }
        localDataSource.updateLocalPlaylistTracks(current + toAdd, playlistId)
    }

    private data class SpotifyRead(
        val title: String,
        val imageUrl: String?,
        val tracks: List<SpotifyPlaylistTrack>,
        val total: Int?,
        /** True when the embed page was all that could be read. */
        val partial: Boolean,
    )

    private suspend fun readAllSpotifyTracks(source: ImportSource): SpotifyRead {
        if (source.isLikedSongs) {
            val (token, clientToken) = spotifyTokens(requireLogin = true)
            val tracks = mutableListOf<SpotifyPlaylistTrack>()
            var total: Int? = null
            while (tracks.size < MAX_SPOTIFY_TRACKS) {
                val (page, count) = spotify.fetchLikedSongs(token, clientToken, tracks.size, SPOTIFY_PAGE).getOrThrow()
                total = count
                tracks += page
                if (page.isEmpty() || tracks.size >= (count ?: 0)) break
            }
            return SpotifyRead("Spotify Liked Songs", null, tracks, total, partial = false)
        }

        val first = readSpotifyPage(source.id, 0, SPOTIFY_PAGE)
        val firstPage =
            first.getOrElse { error ->
                // GraphQL refused (no usable token, or a rotated hash): the embed page still has
                // the first 100 tracks of any public playlist.
                Logger.w(TAG, "GraphQL read failed, using the embed page: ${error.message}")
                val embed = spotify.getEmbedPlaylist(source.id).getOrThrow()
                val total = spotify.getPlaylistSongCount(source.id)
                return SpotifyRead(embed.name, embed.imageUrl, embed.tracks, total, partial = true)
            }
        val tracks = firstPage.tracks.toMutableList()
        val total = firstPage.total
        while (total != null && tracks.size < total && tracks.size < MAX_SPOTIFY_TRACKS) {
            val page = readSpotifyPage(source.id, tracks.size, SPOTIFY_PAGE).getOrThrow()
            if (page.tracks.isEmpty()) break
            tracks += page.tracks
        }
        return SpotifyRead(firstPage.name, firstPage.imageUrl, tracks, total, partial = false)
    }

    /** One GraphQL page, signed in when possible, otherwise with the anonymous web-player token. */
    private suspend fun readSpotifyPage(
        playlistId: String,
        offset: Int,
        limit: Int,
    ): Result<SpotifyPlaylistInfo> =
        runCatching {
            val (token, clientToken) = spotifyTokens(requireLogin = false)
            spotify.fetchPlaylist(playlistId, token, clientToken, offset, limit).getOrThrow()
        }

    private suspend fun matchAll(
        tracks: List<SpotifyPlaylistTrack>,
        onProgress: suspend (Int) -> Unit,
    ): List<Pair<SpotifyPlaylistTrack, com.maxrave.domain.data.model.browse.album.Track?>> =
        coroutineScope {
            val semaphore = Semaphore(MATCH_CONCURRENCY)
            val progressLock = Mutex()
            var done = 0
            tracks
                .map { track ->
                    async {
                        val match = semaphore.withPermit { matchOne(track) }
                        progressLock.withLock {
                            done++
                            onProgress(done)
                        }
                        track to match
                    }
                }.awaitAll()
        }

    private suspend fun matchOne(track: SpotifyPlaylistTrack): com.maxrave.domain.data.model.browse.album.Track? {
        if (track.name.isBlank()) return null
        val results =
            youTube
                .search(TrackMatcher.query(track.name, track.artists), YouTube.SearchFilter.FILTER_SONG)
                .getOrElse {
                    Logger.w(TAG, "search failed for ${track.id}: ${it.message}")
                    return null
                }.items
                .filterIsInstance<SongItem>()
                .distinctBy { it.id }
        val best =
            results
                .map { item ->
                    item to
                        TrackMatcher.score(
                            track.name,
                            track.artists,
                            track.durationMs,
                            TrackMatcher.Candidate(item.title, item.artists.map { it.name }, item.duration),
                        )
                }.maxByOrNull { it.second }
                ?.takeIf { it.second >= TrackMatcher.THRESHOLD }
                ?.first
                ?: return null
        return best.toImportTrack()
    }

    private fun SongItem.toImportTrack() =
        toTrack().let { track ->
            track.copy(
                duration = duration?.let { s -> "${s / 60}:${(s % 60).toString().padStart(2, '0')}" } ?: "",
                // toSongEntity() takes the last thumbnail and throws on an empty list.
                thumbnails = track.thumbnails?.takeIf { it.isNotEmpty() } ?: listOf(Thumbnail(544, thumbnail, 544)),
            )
        }

    private suspend fun readRecord(localPlaylistId: Long): SpotifyImportRecord? =
        dataStoreManager.getString(recordKey(localPlaylistId)).first()?.let {
            runCatching { json.decodeFromString(SpotifyImportRecord.serializer(), it) }.getOrNull()
        }

    // ── Tokens ──────────────────────────────────────────────────────────

    /**
     * A web-player token and a client token. Signed in (sp_dc stored), the personal token the
     * lyrics and Canvas already cache is reused. Signed out, an anonymous one is fetched, unless
     * [requireLogin], which fails with [SpotifyLoginRequired].
     */
    private suspend fun spotifyTokens(requireLogin: Boolean): Pair<String, String?> {
        val nowMs = Clock.System.now().toEpochMilliseconds()
        val spdc = dataStoreManager.spdc.first()
        val clientToken = clientToken(nowMs)
        if (spdc.isNotEmpty()) {
            val cached = dataStoreManager.spotifyPersonalToken.first()
            if (cached.isNotEmpty() && dataStoreManager.spotifyPersonalTokenExpires.first() > nowMs + 60_000) {
                return cached to clientToken
            }
            val fresh = spotify.getPersonalTokenWithTotp(spdc).getOrThrow()
            if (fresh.isAnonymous && requireLogin) throw SpotifyLoginRequired()
            dataStoreManager.setSpotifyPersonalToken(fresh.accessToken)
            dataStoreManager.setSpotifyPersonalTokenExpires(fresh.accessTokenExpirationTimestampMs)
            return fresh.accessToken to clientToken
        }
        if (requireLogin) throw SpotifyLoginRequired()
        val token =
            anonymousLock.withLock {
                anonymousToken?.takeIf { it.second > nowMs + 60_000 }?.first
                    ?: spotify.getAnonymousToken().getOrThrow().let {
                        anonymousToken = it.accessToken to it.accessTokenExpirationTimestampMs
                        it.accessToken
                    }
            }
        return token to clientToken
    }

    private suspend fun clientToken(nowMs: Long): String? {
        val cached = dataStoreManager.spotifyClientToken.first()
        if (cached.isNotEmpty() && dataStoreManager.spotifyClientTokenExpires.first() > nowMs + 60_000) return cached
        return spotify
            .getClientToken()
            .onSuccess {
                dataStoreManager.setSpotifyClientToken(it.grantedToken.token)
                dataStoreManager.setSpotifyClientTokenExpires(nowMs + it.grantedToken.expiresAfterSeconds * 1000L)
            }.getOrNull()
            ?.grantedToken
            ?.token
    }

    private class SpotifyLoginRequired : Exception("Sign in to Spotify to import this")

    private fun Throwable.toProgressError() =
        PlaylistImportProgress.Error(
            message = message ?: "Import failed",
            needsSpotifyLogin = this is SpotifyLoginRequired || (this is SpotifyApiException && message?.contains("not found") == true),
        )
}
