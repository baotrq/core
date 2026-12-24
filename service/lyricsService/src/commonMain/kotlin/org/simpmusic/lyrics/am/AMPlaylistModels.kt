package org.simpmusic.lyrics.am

import kotlinx.serialization.Serializable

/**
 * One page of the AM API in its default shape: a [data] list, and [next] when there are more. [next]
 * is a path (`/v1/…?offset=100`), not a full url.
 */
@Serializable
data class AMPage(
    val data: List<AMItem> = emptyList(),
    val next: String? = null,
)

/** A playlist, a song or a storefront; which one is up to the request that asked for it. */
@Serializable
data class AMItem(
    val id: String,
    val type: String? = null,
    val attributes: AMItemAttributes? = null,
    val relationships: AMItemRelationships? = null,
)

@Serializable
data class AMItemAttributes(
    val name: String? = null,
    val artistName: String? = null,
    val curatorName: String? = null,
    val durationInMillis: Long? = null,
    val artwork: AMArtwork? = null,
    val playParams: AMPlayParams? = null,
    /** Set on a library's own Favorite Songs playlist. */
    val isFavoriteSongs: Boolean? = null,
)

@Serializable
data class AMPlayParams(
    /** The catalog song behind a library song. A library id changes when a song is re-added; this does not. */
    val catalogId: String? = null,
)

@Serializable
data class AMItemRelationships(
    val tracks: AMPage? = null,
)

/** Apple answered with an error; [code] is the HTTP status. */
class AMApiException(
    val code: Int,
) : Exception(
        when (code) {
            404 -> "Apple Music has no public playlist at this link"
            // Apple answers 403, not 401, to a session that has ended.
            401, 403 -> "Apple Music refused the request. Sign in again"
            else -> "Apple Music answered $code"
        },
    )
