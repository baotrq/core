package com.maxrave.domain.repository

import com.maxrave.domain.data.entities.SearchHistory
import com.maxrave.domain.data.model.searchResult.SearchSuggestions
import com.maxrave.domain.data.model.searchResult.albums.AlbumsResult
import com.maxrave.domain.data.model.searchResult.artists.ArtistsResult
import com.maxrave.domain.data.model.searchResult.playlists.PlaylistsResult
import com.maxrave.domain.data.model.searchResult.songs.SongsResult
import com.maxrave.domain.data.model.searchResult.videos.VideosResult
import com.maxrave.domain.data.type.SearchResultType
import com.maxrave.domain.utils.Resource
import kotlinx.coroutines.flow.Flow

interface SearchRepository {
    fun getSearchHistory(): Flow<List<SearchHistory>>

    fun insertSearchHistory(searchHistory: SearchHistory): Flow<Long>

    suspend fun deleteSearchHistory()

    /** YouTube's own pick for [query], the card above its results. Null when it has none or cannot be reached. */
    suspend fun getSearchTopResult(query: String): SearchResultType?

    /** Every filter reads its first page and then up to [morePages] more. */
    fun getSearchDataSong(
        query: String,
        morePages: Int = 2,
    ): Flow<Resource<ArrayList<SongsResult>>>

    fun getSearchDataVideo(
        query: String,
        morePages: Int = 2,
    ): Flow<Resource<ArrayList<VideosResult>>>

    fun getSearchDataPodcast(query: String): Flow<Resource<ArrayList<PlaylistsResult>>>

    fun getSearchDataFeaturedPlaylist(query: String): Flow<Resource<ArrayList<PlaylistsResult>>>

    fun getSearchDataArtist(
        query: String,
        morePages: Int = 2,
    ): Flow<Resource<ArrayList<ArtistsResult>>>

    fun getSearchDataAlbum(
        query: String,
        morePages: Int = 2,
    ): Flow<Resource<ArrayList<AlbumsResult>>>

    fun getSearchDataPlaylist(
        query: String,
        morePages: Int = 2,
    ): Flow<Resource<ArrayList<PlaylistsResult>>>

    fun getSuggestQuery(query: String): Flow<Resource<SearchSuggestions>>
}