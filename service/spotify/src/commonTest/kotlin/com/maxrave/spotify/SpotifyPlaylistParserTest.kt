package com.maxrave.spotify

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SpotifyPlaylistParserTest {
    @Test
    fun embedPageGivesTracks() {
        // The shape of open.spotify.com/embed/playlist/<id>, as fetched on 2026-11-30.
        val html =
            """<html><script id="__NEXT_DATA__" type="application/json">{"props":{"pageProps":{"state":{"data":{"entity":{"name":"Today’s Top Hits","subtitle":"Spotify","coverArt":{"sources":[{"url":"small","width":60},{"url":"big","width":640}]},"trackList":[{"uri":"spotify:track:1o9mAOmNm3wT2NdyGV1Ard","title":"Babydoll","subtitle":"Jamie Miller","duration":178822},{"uri":"spotify:track:3h5T5JypYU7huFiVYhv1dr","title":"BbY WOW","subtitle":"KAROL G,${' '}Judeline,${' '}rusowsky","duration":225834},{"uri":"spotify:episode:x","title":"Podcast","subtitle":"","duration":1}]}}}}}}</script></html>"""
        val info = SpotifyPlaylistParser.parseEmbed(html, "id")
        assertEquals("Today’s Top Hits", info.name)
        assertEquals("big", info.imageUrl)
        assertEquals(2, info.tracks.size)
        assertEquals(listOf("KAROL G", "Judeline", "rusowsky"), info.tracks[1].artists)
        assertEquals(225834L, info.tracks[1].durationMs)
    }

    @Test
    fun graphqlPlaylistGivesTracksAndTotal() {
        val root =
            SpotifyPlaylistParser.gqlRoot(
                """{"data":{"playlistV2":{"__typename":"Playlist","name":"Mix","ownerV2":{"data":{"name":"me"}},"images":{"items":[{"sources":[{"url":"cover","width":300}]}]},"content":{"totalCount":250,"items":[{"itemV2":{"_uri":"spotify:track:abc1234567","data":{"__typename":"Track","name":"Song","artists":{"items":[{"profile":{"name":"A"}},{"profile":{"name":"B"}}]},"trackDuration":{"totalMilliseconds":200000}}}},{"itemV2":{"_uri":"spotify:local:x","data":{"__typename":"LocalTrack","name":"Local"}}}]}}}}""",
            )
        val info = SpotifyPlaylistParser.parsePlaylist(root, "pid")
        assertEquals(250, info.total)
        assertEquals(1, info.tracks.size)
        assertEquals(listOf("A", "B"), info.tracks[0].artists)
        assertEquals(200000L, info.tracks[0].durationMs)
        assertEquals("cover", info.imageUrl)
    }

    @Test
    fun rotatedHashIsReported() {
        val error = assertFailsWith<SpotifyApiException> { SpotifyPlaylistParser.gqlRoot("""{"errors":[{"message":"PersistedQueryNotFound"}]}""") }
        assertTrue(error.hashRotated)
    }
}
