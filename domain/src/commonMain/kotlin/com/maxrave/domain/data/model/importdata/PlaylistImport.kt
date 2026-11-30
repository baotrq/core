package com.maxrave.domain.data.model.importdata

/** Where an imported playlist comes from. */
enum class ImportService { YOUTUBE, SPOTIFY }

/**
 * A playlist that can be imported. [id] is the service's own playlist id, or [LIKED_SONGS] for
 * Spotify's Liked Songs, which has none.
 */
data class ImportSource(
    val service: ImportService,
    val id: String,
    val title: String = "",
    val thumbnail: String? = null,
    val owner: String? = null,
    val trackCount: Int? = null,
) {
    val isLikedSongs: Boolean get() = service == ImportService.SPOTIFY && id == LIKED_SONGS

    companion object {
        const val LIKED_SONGS = "liked"
    }
}

/** Progress of one import or re-sync. */
sealed interface PlaylistImportProgress {
    /** Reading the playlist from its service. */
    data object Reading : PlaylistImportProgress

    /** [done] of [total] Spotify tracks looked up on YouTube Music. */
    data class Matching(
        val done: Int,
        val total: Int,
    ) : PlaylistImportProgress

    data class Done(
        val localPlaylistId: Long,
        val title: String,
        /** Songs now in the playlist that this run added. */
        val added: Int,
        /** "Title – Artist" of the Spotify tracks no YouTube Music song matched. */
        val unmatched: List<String>,
        /**
         * Set when only the first part of the playlist could be read (signed out, the embed page):
         * how many tracks Spotify says it has.
         */
        val partialOf: Int? = null,
        /** Spotify Liked Songs: the songs were also liked into Favorites. */
        val toFavorites: Boolean = false,
    ) : PlaylistImportProgress

    data class Error(
        val message: String,
        /** True when signing in to Spotify would fix it (private playlist, Liked Songs, library). */
        val needsSpotifyLogin: Boolean = false,
    ) : PlaylistImportProgress
}

/**
 * Recognises a pasted playlist link. Accepts `open.spotify.com/playlist/<id>` (with or without
 * `/intl-xx/` and `?si=`), `spotify:playlist:<id>`, and YouTube / YouTube Music links carrying
 * `list=<id>`. Returns null for anything else.
 */
object ImportLink {
    private val SPOTIFY_URL = Regex("""open\.spotify\.com/(?:intl-[a-zA-Z_-]+/)?(?:embed/)?playlist/([A-Za-z0-9]{10,})""")
    private val SPOTIFY_URI = Regex("""spotify:playlist:([A-Za-z0-9]{10,})""")
    private val YOUTUBE_LIST = Regex("""(?:youtube\.com|youtu\.be)/[^\s]*[?&]list=([A-Za-z0-9_-]{10,})""")

    fun parse(text: String): ImportSource? {
        val input = text.trim()
        SPOTIFY_URL.find(input)?.let { return ImportSource(ImportService.SPOTIFY, it.groupValues[1]) }
        SPOTIFY_URI.find(input)?.let { return ImportSource(ImportService.SPOTIFY, it.groupValues[1]) }
        YOUTUBE_LIST.find(input)?.let { match ->
            val id = match.groupValues[1]
            // A radio ("RD…") has no fixed track list to copy.
            if (id.startsWith("RD")) return null
            return ImportSource(ImportService.YOUTUBE, id)
        }
        return null
    }

    fun isSpotify(text: String): Boolean = parse(text)?.service == ImportService.SPOTIFY
}
