package org.simpmusic.lyrics.models.response

import kotlinx.serialization.Serializable

/** Unison's `/lyrics`: the best ranked copy it has for a song. */
@Serializable
internal data class UnisonResponse(
    val data: Copy? = null,
) {
    @Serializable
    data class Copy(
        val id: Long? = null,
        val videoId: String? = null,
        val song: String? = null,
        val artist: String? = null,
        val lyrics: String? = null,
        /** "ttml", "lrc" or "plain". */
        val format: String? = null,
        val hidden: Boolean = false,
        val submitter: Submitter? = null,
    )

    @Serializable
    data class Submitter(
        val keyId: String? = null,
        val displayName: String? = null,
    )
}
