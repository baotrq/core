package com.maxrave.domain.repository

import com.maxrave.domain.data.model.metadata.Lyrics
import com.maxrave.domain.data.model.searchResult.videos.VideosResult
import com.maxrave.domain.mediaservice.musicvideo.SongVideoMap

/** Which music video belongs to a song, and where the song sits in it. */
interface MusicVideoRepository {
    /** The official video of a song, or null when none is found. Throws when it could not be looked up. */
    suspend fun findVideo(
        songId: String,
        title: String,
        artists: List<String>,
        durationSeconds: Int?,
    ): String?

    /** Reads the video's captions against the song's own timed [lyrics]; null when that says nothing. */
    suspend fun matchByCaptions(
        videoId: String,
        lyrics: Lyrics,
    ): SongVideoMap?

    suspend fun search(query: String): List<VideosResult>
}
