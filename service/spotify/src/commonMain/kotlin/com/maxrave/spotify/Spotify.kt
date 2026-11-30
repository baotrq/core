package com.maxrave.spotify

import com.maxrave.spotify.auth.SpotifyAuth
import com.maxrave.spotify.model.response.spotify.CanvasResponse
import com.maxrave.spotify.model.response.spotify.ClientTokenResponse
import com.maxrave.spotify.model.response.spotify.PersonalTokenResponse
import com.maxrave.spotify.model.response.spotify.SpotifyLyricsResponse
import com.maxrave.spotify.model.response.spotify.search.SpotifySearchResponse
import io.ktor.client.call.body
import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.engine.http

class Spotify {
    private val spotifyClient = SpotifyClient()
    private val spotifyAuth = SpotifyAuth(spotifyClient)

    /**
     * Remove proxy for client
     */
    fun removeProxy() {
        spotifyClient.proxy = null
    }

    /**
     * Set the proxy for client
     */
    fun setProxy(
        isHttp: Boolean,
        host: String,
        port: Int,
    ) {
        val verifiedHost =
            if (!host.contains("http")) {
                "http://$host"
            } else {
                host
            }
        runCatching {
            if (isHttp) ProxyBuilder.http("$verifiedHost:$port") else ProxyBuilder.socks(verifiedHost, port)
        }.onSuccess {
            spotifyClient.proxy = it
        }.onFailure {
            it.printStackTrace()
        }
    }

    /**
     * Get personal token using the standard method
     */
    suspend fun getPersonalToken(spdc: String) =
        runCatching {
            spotifyClient.getSpotifyLyricsToken(spdc).body<PersonalTokenResponse>()
        }

    /**
     * Get personal token using the more reliable TOTP-based method
     * This should be used when the standard method fails
     */
    suspend fun getPersonalTokenWithTotp(spdc: String) = spotifyAuth.refreshToken(spdc)

    suspend fun getClientToken() =
        runCatching {
            spotifyClient
                .getSpotifyClientToken()
                .body<ClientTokenResponse>()
        }

    suspend fun searchSpotifyTrack(
        query: String,
        authToken: String,
        clientToken: String,
    ) = runCatching {
        spotifyClient
            .searchSpotifyTrack(query, authToken, clientToken)
            .body<SpotifySearchResponse>()
    }

    suspend fun getSpotifyLyrics(
        trackId: String,
        token: String,
        clientToken: String,
    ) = runCatching {
        spotifyClient
            .getSpotifyLyrics(
                token = token,
                clientToken = clientToken,
                trackId,
            ).body<SpotifyLyricsResponse>()
    }

    /**
     * A token the web player gets before anyone signs in. It is enough to read a public playlist
     * in full through GraphQL; the caller falls back to [getEmbedPlaylist] when it is refused.
     */
    suspend fun getAnonymousToken() = spotifyAuth.refreshToken("")

    /** The first 100 tracks of a public playlist, with no token at all. */
    suspend fun getEmbedPlaylist(playlistId: String) =
        runCatching {
            val response = spotifyClient.getEmbedPlaylist(playlistId)
            if (response.status.value == 404) throw SpotifyApiException("Spotify: playlist not found")
            SpotifyPlaylistParser.parseEmbed(response.body<String>(), playlistId)
        }

    /** How many tracks a public playlist has, read off its web page; null when the page does not say. */
    suspend fun getPlaylistSongCount(playlistId: String): Int? =
        runCatching {
            val html = spotifyClient.getPlaylistPage(playlistId).body<String>()
            Regex("""<meta name="music:song_count" content="(\d+)"""")
                .find(html)
                ?.groupValues
                ?.get(1)
                ?.toInt()
        }.getOrNull()

    /** One page of a playlist: its name, cover and count, plus [limit] tracks from [offset]. */
    suspend fun fetchPlaylist(
        playlistId: String,
        token: String,
        clientToken: String?,
        offset: Int = 0,
        limit: Int = 100,
    ) = runCatching {
        val root =
            pathfinder(
                SpotifyOperations.FETCH_PLAYLIST,
                SpotifyPlaylistParser.playlistVariables(playlistId, offset, limit),
                token,
                clientToken,
            )
        SpotifyPlaylistParser.parsePlaylist(root, playlistId)
    }

    /** One page of the signed-in user's Liked Songs, with the total count. */
    suspend fun fetchLikedSongs(
        token: String,
        clientToken: String?,
        offset: Int = 0,
        limit: Int = 100,
    ) = runCatching {
        val root =
            pathfinder(
                SpotifyOperations.FETCH_LIBRARY_TRACKS,
                SpotifyPlaylistParser.likedVariables(offset, limit),
                token,
                clientToken,
            )
        SpotifyPlaylistParser.parseLikedSongs(root)
    }

    /** One page of the playlists in the signed-in user's library (folders flattened), with the total. */
    suspend fun fetchLibraryPlaylists(
        token: String,
        clientToken: String?,
        offset: Int = 0,
        limit: Int = 50,
    ) = runCatching {
        val root =
            pathfinder(
                SpotifyOperations.LIBRARY_V3,
                SpotifyPlaylistParser.libraryVariables(offset, limit),
                token,
                clientToken,
            )
        SpotifyPlaylistParser.parseLibraryPlaylists(root)
    }

    private suspend fun pathfinder(
        operationName: String,
        variables: kotlinx.serialization.json.JsonObject,
        token: String,
        clientToken: String?,
    ): kotlinx.serialization.json.JsonObject {
        val response =
            spotifyClient.pathfinderQuery(
                SpotifyPlaylistParser.buildBody(operationName, variables),
                token,
                clientToken,
            )
        val text = response.body<String>()
        when (response.status.value) {
            in 200..299 -> {}
            401 -> throw SpotifyApiException("Spotify: token refused")
            412 -> throw SpotifyApiException("Spotify: $operationName changed", hashRotated = true)
            else -> throw SpotifyApiException("Spotify: $operationName answered ${response.status.value}")
        }
        return SpotifyPlaylistParser.gqlRoot(text)
    }

    suspend fun getSpotifyCanvas(
        trackId: String,
        token: String,
        clientToken: String,
    ) = runCatching {
        spotifyClient.getSpotifyCanvas(trackId, token, clientToken).body<CanvasResponse>()
    }
}