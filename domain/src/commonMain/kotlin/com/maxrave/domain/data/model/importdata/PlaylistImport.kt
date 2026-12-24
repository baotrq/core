package com.maxrave.domain.data.model.importdata

/** Where an imported playlist comes from. */
enum class ImportService { YOUTUBE, SPOTIFY, APPLE_MUSIC }

/**
 * A playlist that can be imported. [id] is the service's own playlist id, or [LIKED_SONGS] for
 * Spotify's Liked Songs, which has none.
 *
 * Apple Music ids come in four shapes:
 * - `<storefront>/pl.…` is a public playlist. The country matters: the same editorial playlist held
 *   125 songs in `vn` and 50 in `us` when measured on 2026-12-24.
 * - `p.…` is a playlist in the signed-in library.
 * - [APPLE_FAVORITES_PREFIX]`p.…` is that library's own Favorite Songs playlist.
 * - [APPLE_LIBRARY_SONGS] is every song saved in the library.
 */
data class ImportSource(
    val service: ImportService,
    val id: String,
    val title: String = "",
    val thumbnail: String? = null,
    val owner: String? = null,
    val trackCount: Int? = null,
) {
    /** Songs of this playlist are also liked into Favorites. */
    val isLikedSongs: Boolean
        get() =
            when (service) {
                ImportService.SPOTIFY -> id == LIKED_SONGS
                ImportService.APPLE_MUSIC -> id.startsWith(APPLE_FAVORITES_PREFIX)
                ImportService.YOUTUBE -> false
            }

    companion object {
        const val LIKED_SONGS = "liked"
        const val APPLE_LIBRARY_SONGS = "library-songs"
        const val APPLE_FAVORITES_PREFIX = "favorites:"
    }
}

/** Progress of one import or re-sync. */
sealed interface PlaylistImportProgress {
    /** Reading the playlist from its service. */
    data object Reading : PlaylistImportProgress

    /** [done] of [total] Spotify or Apple Music tracks looked up on YouTube Music. */
    data class Matching(
        val done: Int,
        val total: Int,
    ) : PlaylistImportProgress

    data class Done(
        val localPlaylistId: Long,
        val title: String,
        /** Songs now in the playlist that this run added. */
        val added: Int,
        /** "Title – Artist" of the Spotify or Apple Music tracks no YouTube Music song matched. */
        val unmatched: List<String>,
        /**
         * Set when only the first part of the playlist could be read (signed out, the embed page):
         * how many tracks Spotify says it has.
         */
        val partialOf: Int? = null,
        /** Spotify Liked Songs or Apple Favorite Songs: the songs were also liked into Favorites. */
        val toFavorites: Boolean = false,
    ) : PlaylistImportProgress

    data class Error(
        val message: String,
        /** The service to sign in to when that would fix it (private playlist, Liked Songs, library). */
        val needsLogin: ImportService? = null,
    ) : PlaylistImportProgress
}

/**
 * Recognises a pasted playlist link. Accepts `open.spotify.com/playlist/<id>` (with or without
 * `/intl-xx/` and `?si=`), `spotify:playlist:<id>`, `music.apple.com/<country>/playlist/<name>/<id>`,
 * `music.apple.com/library/playlist/<id>`, and YouTube / YouTube Music links carrying `list=<id>`.
 * Returns null for anything else.
 */
object ImportLink {
    private val SPOTIFY_URL = Regex("""open\.spotify\.com/(?:intl-[a-zA-Z_-]+/)?(?:embed/)?playlist/([A-Za-z0-9]{10,})""")
    private val SPOTIFY_URI = Regex("""spotify:playlist:([A-Za-z0-9]{10,})""")
    private val APPLE_URL =
        Regex("""music\.apple\.com/(?:([a-zA-Z]{2})/)?playlist/(?:[^/\s?#]+/)?(pl\.[A-Za-z0-9_-]+)""")
    private val APPLE_LIBRARY_URL = Regex("""music\.apple\.com/(?:[a-zA-Z]{2}/)?library/playlist/(p\.[A-Za-z0-9_-]+)""")
    private const val APPLE_DEFAULT_STOREFRONT = "us"
    private val YOUTUBE_LIST = Regex("""(?:youtube\.com|youtu\.be)/[^\s]*[?&]list=([A-Za-z0-9_-]{10,})""")

    fun parse(text: String): ImportSource? {
        val input = text.trim()
        SPOTIFY_URL.find(input)?.let { return ImportSource(ImportService.SPOTIFY, it.groupValues[1]) }
        SPOTIFY_URI.find(input)?.let { return ImportSource(ImportService.SPOTIFY, it.groupValues[1]) }
        APPLE_URL.find(input)?.let { match ->
            val storefront = match.groupValues[1].lowercase().ifEmpty { APPLE_DEFAULT_STOREFRONT }
            return ImportSource(ImportService.APPLE_MUSIC, "$storefront/${match.groupValues[2]}")
        }
        APPLE_LIBRARY_URL.find(input)?.let { return ImportSource(ImportService.APPLE_MUSIC, it.groupValues[1]) }
        YOUTUBE_LIST.find(input)?.let { match ->
            val id = match.groupValues[1]
            // A radio ("RD…") has no fixed track list to copy.
            if (id.startsWith("RD")) return null
            return ImportSource(ImportService.YOUTUBE, id)
        }
        return null
    }

    /** A playlist whose songs must first be found on YouTube Music, so it can only be imported. */
    fun needsImport(text: String): Boolean = parse(text)?.let { it.service != ImportService.YOUTUBE } == true
}
