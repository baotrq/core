package com.maxrave.domain.repository

import com.maxrave.domain.data.model.importdata.ImportSource
import com.maxrave.domain.data.model.importdata.PlaylistImportProgress
import kotlinx.coroutines.flow.Flow

/**
 * Turns a YouTube Music or Spotify playlist into a local playlist.
 *
 * YouTube playlists are copied as they are, and stay linked to YouTube the way "Save to local
 * playlist" links them. Spotify tracks cannot be played, so each one is looked up on YouTube Music
 * first; the ones that match nothing are reported, not guessed.
 */
interface PlaylistImportRepository {
    /** Name, cover and count of a playlist, read before importing it. */
    suspend fun preview(source: ImportSource): Result<ImportSource>

    /** The signed-in user's Spotify Liked Songs followed by their playlists. Fails when signed out. */
    suspend fun spotifyLibrary(): Result<List<ImportSource>>

    fun import(source: ImportSource): Flow<PlaylistImportProgress>

    /** Whether this local playlist came from Spotify and so can be re-synced. */
    suspend fun isSpotifyImport(localPlaylistId: Long): Boolean

    /**
     * The Spotify playlist id this local playlist was imported from ([ImportSource.LIKED_SONGS] for
     * Liked Songs), or null when it did not come from Spotify.
     */
    suspend fun spotifySourceOf(localPlaylistId: Long): String?

    /**
     * Emits whenever an import records where a playlist came from. That record is written after
     * the playlist row, so a list labelling playlists by origin must re-read on this as well as on
     * the table, or a fresh Spotify import shows as made here until something else changes.
     */
    fun importChanges(): Flow<Long>

    /**
     * Adds the Spotify tracks that are new since the last import or re-sync to the end of the
     * playlist. Songs removed or reordered in SimpMusic stay that way.
     */
    fun resync(localPlaylistId: Long): Flow<PlaylistImportProgress>

    /**
     * Brings songs liked on the signed-in YouTube account into Favorites. One way: nothing here
     * changes the account. Only songs newly liked on YouTube since the last sync are added, so a
     * song unliked in the app is not liked again. Runs at most every 15 minutes unless [force];
     * returns how many songs it added (0 when skipped or signed out).
     */
    suspend fun syncYouTubeLiked(force: Boolean = false): Result<Int>

    /**
     * Keeps an imported Spotify Liked Songs list current: once the user has imported Liked Songs,
     * newly liked Spotify songs are matched, added to that list and liked into Favorites. Does
     * nothing until that first import. Returns how many songs it added.
     */
    suspend fun syncSpotifyLiked(force: Boolean = false): Result<Int>
}
