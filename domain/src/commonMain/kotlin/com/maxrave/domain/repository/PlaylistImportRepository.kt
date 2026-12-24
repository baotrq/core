package com.maxrave.domain.repository

import com.maxrave.domain.data.model.importdata.ImportSource
import com.maxrave.domain.data.model.importdata.PlaylistImportProgress
import kotlinx.coroutines.flow.Flow

/**
 * Turns a YouTube Music, Spotify or Apple Music playlist into a local playlist.
 *
 * YouTube playlists are copied as they are, and stay linked to YouTube the way "Save to local
 * playlist" links them. Spotify and Apple Music tracks cannot be played, so each one is looked up on
 * YouTube Music first; the ones that match nothing are reported, not guessed.
 */
interface PlaylistImportRepository {
    /** Name, cover and count of a playlist, read before importing it. */
    suspend fun preview(source: ImportSource): Result<ImportSource>

    /** The signed-in user's Spotify Liked Songs followed by their playlists. Fails when signed out. */
    suspend fun spotifyLibrary(): Result<List<ImportSource>>

    /** Whether an Apple Music session is stored. */
    val appleMusicSignedIn: Flow<Boolean>

    /**
     * Stores an Apple Music session after checking it with Apple. [userToken] is the web player's
     * `media-user-token` cookie. Fails, storing nothing, when Apple refuses it.
     */
    suspend fun signInAppleMusic(userToken: String): Result<Unit>

    suspend fun signOutAppleMusic()

    /** The signed-in Apple Music library: Favorite Songs, all library songs, then the playlists. */
    suspend fun appleMusicLibrary(): Result<List<ImportSource>>

    fun import(source: ImportSource): Flow<PlaylistImportProgress>

    /**
     * The Spotify or Apple Music playlist this local playlist was imported from, only its service
     * and id filled in, or null when it was not. One that has a source can be re-synced.
     */
    suspend fun sourceOf(localPlaylistId: Long): ImportSource?

    /**
     * Emits whenever an import records where a playlist came from. That record is written after
     * the playlist row, so a list labelling playlists by origin must re-read on this as well as on
     * the table, or a fresh Spotify import shows as made here until something else changes.
     */
    fun importChanges(): Flow<Long>

    /**
     * Adds the tracks that are new on [sourceOf] since the last import or re-sync to the end of the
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
