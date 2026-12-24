package org.simpmusic.lyrics.models.response

import kotlinx.serialization.Serializable

/** LyricsPlus' `/v2/lyrics/get`. Times are milliseconds. A miss is an `error` and none of these. */
@Serializable
internal data class YouLyPlusResponse(
    /** "Word", "Line" or "None". */
    val type: String? = null,
    val metadata: Metadata? = null,
    val lyrics: List<Line> = emptyList(),
    val processingTime: Processing? = null,
) {
    @Serializable
    data class Metadata(
        val title: String? = null,
        val artist: String? = null,
    )

    @Serializable
    data class Line(
        val time: Double = 0.0,
        val duration: Double = 0.0,
        val text: String = "",
        /** Syllables; the space after a word belongs to its last one. */
        val syllabus: List<Piece> = emptyList(),
    )

    @Serializable
    data class Piece(
        val time: Double = 0.0,
        val text: String = "",
    )

    @Serializable
    data class Processing(
        val selectedSongMetadata: Song? = null,
    ) {
        val song: Song? get() = selectedSongMetadata
    }

    /** The recording the lyrics were timed to; [duration] in seconds. */
    @Serializable
    data class Song(
        val duration: Double? = null,
    )
}
