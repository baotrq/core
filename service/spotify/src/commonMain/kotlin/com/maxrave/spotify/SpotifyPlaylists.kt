package com.maxrave.spotify

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** One Spotify track, reduced to what matching it on YouTube Music needs. */
data class SpotifyPlaylistTrack(
    val id: String,
    val name: String,
    val artists: List<String>,
    val durationMs: Long,
)

/**
 * A playlist (or Liked Songs) as read from Spotify. [tracks] holds what one request returned, and
 * [total] is Spotify's own count, so `tracks.size < total` means there are more pages.
 */
data class SpotifyPlaylistInfo(
    val id: String,
    val name: String,
    val imageUrl: String?,
    val owner: String?,
    val total: Int?,
    val tracks: List<SpotifyPlaylistTrack> = emptyList(),
)

/**
 * Persisted-query hashes of the web player's GraphQL operations, as ArchiveTune (GPL-3.0,
 * github.com/rukamori/ArchiveTune) ships them. Spotify rotates these; a rotated hash answers
 * `PersistedQueryNotFound`, which the callers report rather than guess around.
 */
object SpotifyOperations {
    const val FETCH_PLAYLIST = "fetchPlaylist"
    const val FETCH_LIBRARY_TRACKS = "fetchLibraryTracks"
    const val LIBRARY_V3 = "libraryV3"

    val hashes =
        mapOf(
            FETCH_PLAYLIST to "346811f856fb0b7e4f6c59f8ebea78dd081c6e2fb01b77c954b26259d5fc6763",
            FETCH_LIBRARY_TRACKS to "087278b20b743578a6262c2b0b4bcd20d879c503cc359a2285baf083ef944240",
            LIBRARY_V3 to "973e511ca44261fda7eebac8b653155e7caee3675abb4fb110cc1b8c78b091c3",
        )
}

class SpotifyApiException(
    message: String,
    val hashRotated: Boolean = false,
) : Exception(message)

internal object SpotifyPlaylistParser {
    private val json = Json { ignoreUnknownKeys = true }

    // The embed lists artists as "A, B" (a no-break space after the comma).
    private val ARTIST_SEPARATOR = Regex(""",[\s ]*""")

    fun buildBody(
        operationName: String,
        variables: JsonObject,
    ): String =
        buildJsonObject {
            put("variables", variables)
            put("operationName", operationName)
            putJsonObject("extensions") {
                putJsonObject("persistedQuery") {
                    put("version", 1)
                    put("sha256Hash", SpotifyOperations.hashes.getValue(operationName))
                }
            }
        }.toString()

    fun playlistVariables(
        playlistId: String,
        offset: Int,
        limit: Int,
    ): JsonObject =
        buildJsonObject {
            put("uri", "spotify:playlist:$playlistId")
            put("offset", offset)
            put("limit", limit)
            put("enableWatchFeedEntrypoint", false)
        }

    fun likedVariables(
        offset: Int,
        limit: Int,
    ): JsonObject =
        buildJsonObject {
            put("offset", offset)
            put("limit", limit)
        }

    fun libraryVariables(
        offset: Int,
        limit: Int,
    ): JsonObject =
        buildJsonObject {
            putJsonArray("filters") { add("Playlists") }
            put("order", null as String?)
            put("textFilter", "")
            putJsonArray("features") {
                add("LIKED_SONGS")
                add("YOUR_EPISODES_V2")
            }
            put("limit", limit)
            put("offset", offset)
            // Without this, playlists inside folders never appear.
            put("flatten", true)
            putJsonArray("expandedFolders") {}
            put("folderUri", null as String?)
            put("includeFoldersWhenFlattening", false)
        }

    /** The GraphQL answer as an object, or an exception naming why it is unusable. */
    fun gqlRoot(text: String): JsonObject {
        val root = json.parseToJsonElement(text).obj ?: throw SpotifyApiException("Spotify answered no JSON")
        val error = root.arr("errors")?.firstOrNull()?.obj?.str("message")
        if (error != null) {
            throw SpotifyApiException(
                "Spotify: $error",
                hashRotated = error.contains("PersistedQueryNotFound", ignoreCase = true),
            )
        }
        return root
    }

    fun parsePlaylist(
        root: JsonObject,
        playlistId: String,
    ): SpotifyPlaylistInfo {
        val playlist =
            root.obj("data")?.obj("playlistV2")
                ?: throw SpotifyApiException("Spotify: no playlist in the answer")
        if (playlist.str("__typename") == "NotFound") throw SpotifyApiException("Spotify: playlist not found")
        val content = playlist.obj("content")
        val tracks =
            content?.arr("items").orEmpty().mapNotNull { item ->
                val wrapper = item.obj?.obj("itemV2") ?: return@mapNotNull null
                val data = wrapper.obj("data") ?: return@mapNotNull null
                // Podcast episodes and local files share the list; only real tracks can be matched.
                if (data.str("__typename").let { it != null && it != "Track" }) return@mapNotNull null
                parseTrack(data, wrapper.str("_uri") ?: wrapper.str("uri"))
            }
        return SpotifyPlaylistInfo(
            id = playlistId,
            name = playlist.str("name").orEmpty(),
            imageUrl = largestImage(playlist.obj("images")?.arr("items")?.firstOrNull()?.obj?.arr("sources")),
            owner = playlist.obj("ownerV2")?.obj("data")?.str("name"),
            total = content?.int("totalCount"),
            tracks = tracks,
        )
    }

    fun parseLikedSongs(root: JsonObject): Pair<List<SpotifyPlaylistTrack>, Int?> {
        val tracksData =
            root.obj("data")?.obj("me")?.obj("library")?.obj("tracks")
                ?: throw SpotifyApiException("Spotify: no liked songs in the answer")
        val tracks =
            tracksData.arr("items").orEmpty().mapNotNull { item ->
                val wrapper = item.obj?.obj("track") ?: return@mapNotNull null
                val data = wrapper.obj("data") ?: return@mapNotNull null
                parseTrack(data, wrapper.str("_uri") ?: wrapper.str("uri"))
            }
        return tracks to tracksData.int("totalCount")
    }

    fun parseLibraryPlaylists(root: JsonObject): Pair<List<SpotifyPlaylistInfo>, Int?> {
        val library =
            root.obj("data")?.obj("me")?.obj("libraryV3")
                ?: throw SpotifyApiException("Spotify: no library in the answer")
        val playlists =
            library.arr("items").orEmpty().mapNotNull { item ->
                val wrapper = item.obj?.obj("item") ?: return@mapNotNull null
                if (wrapper.str("__typename") != "PlaylistResponseWrapper") return@mapNotNull null
                val data = wrapper.obj("data") ?: return@mapNotNull null
                if (data.str("__typename") != "Playlist") return@mapNotNull null
                val uri = wrapper.str("_uri") ?: return@mapNotNull null
                SpotifyPlaylistInfo(
                    id = uri.substringAfterLast(':'),
                    name = data.str("name").orEmpty(),
                    imageUrl = largestImage(data.obj("images")?.arr("items")?.firstOrNull()?.obj?.arr("sources")),
                    owner = data.obj("ownerV2")?.obj("data")?.str("name"),
                    total =
                        data.obj("content")?.int("totalCount")
                            ?: data.obj("contents")?.int("totalCount")
                            ?: data.int("totalCount"),
                )
            }
        return playlists to library.int("totalCount")
    }

    /** The embed page's `__NEXT_DATA__`, which holds at most the first 100 tracks. */
    fun parseEmbed(
        html: String,
        playlistId: String,
    ): SpotifyPlaylistInfo {
        val start = html.indexOf("<script id=\"__NEXT_DATA__\"")
        if (start < 0) throw SpotifyApiException("Spotify: the playlist page could not be read")
        val bodyStart = html.indexOf('>', start) + 1
        val bodyEnd = html.indexOf("</script>", bodyStart)
        if (bodyStart <= 0 || bodyEnd < 0) throw SpotifyApiException("Spotify: the playlist page could not be read")
        val entity =
            json
                .parseToJsonElement(html.substring(bodyStart, bodyEnd))
                .obj
                ?.obj("props")
                ?.obj("pageProps")
                ?.obj("state")
                ?.obj("data")
                ?.obj("entity")
                ?: throw SpotifyApiException("Spotify: playlist not found")
        val tracks =
            entity.arr("trackList").orEmpty().mapNotNull { item ->
                val track = item.obj ?: return@mapNotNull null
                val uri = track.str("uri") ?: return@mapNotNull null
                if (!uri.startsWith("spotify:track:")) return@mapNotNull null
                SpotifyPlaylistTrack(
                    id = uri.substringAfterLast(':'),
                    name = track.str("title").orEmpty(),
                    artists = track.str("subtitle").orEmpty().split(ARTIST_SEPARATOR).map { it.trim() }.filter { it.isNotEmpty() },
                    durationMs = track.long("duration") ?: 0L,
                )
            }
        return SpotifyPlaylistInfo(
            id = playlistId,
            name = entity.str("name") ?: entity.str("title").orEmpty(),
            imageUrl = largestImage(entity.obj("coverArt")?.arr("sources")),
            owner = entity.str("subtitle"),
            total = null,
            tracks = tracks,
        )
    }

    private fun parseTrack(
        data: JsonObject,
        uri: String?,
    ): SpotifyPlaylistTrack? {
        val trackUri = uri ?: data.str("uri") ?: return null
        if (!trackUri.startsWith("spotify:track:")) return null
        return SpotifyPlaylistTrack(
            id = trackUri.substringAfterLast(':'),
            name = data.str("name").orEmpty(),
            artists =
                data
                    .obj("artists")
                    ?.arr("items")
                    .orEmpty()
                    .mapNotNull { it.obj?.obj("profile")?.str("name") },
            durationMs =
                data.obj("trackDuration")?.long("totalMilliseconds")
                    ?: data.obj("duration")?.long("totalMilliseconds")
                    ?: 0L,
        )
    }

    private fun largestImage(sources: JsonArray?): String? =
        sources
            ?.mapNotNull { it.obj }
            ?.maxByOrNull { it.int("width") ?: 0 }
            ?.str("url")

    private val JsonElement.obj: JsonObject? get() = this as? JsonObject

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

    private fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull

    private fun JsonObject.int(key: String): Int? = long(key)?.toInt()
}
