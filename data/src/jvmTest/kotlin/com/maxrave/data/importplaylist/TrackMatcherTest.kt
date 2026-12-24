package com.maxrave.data.importplaylist

import com.maxrave.domain.data.model.importdata.ImportLink
import com.maxrave.domain.data.model.importdata.ImportService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TrackMatcherTest {
    private fun score(
        title: String,
        artists: List<String>,
        seconds: Int,
        candidateTitle: String,
        candidateArtists: List<String>,
        candidateSeconds: Int?,
    ) = TrackMatcher.score(title, artists, seconds * 1000L, TrackMatcher.Candidate(candidateTitle, candidateArtists, candidateSeconds))

    @Test
    fun sameSongMatches() {
        assertTrue(score("Blinding Lights", listOf("The Weeknd"), 200, "Blinding Lights", listOf("The Weeknd"), 201) >= TrackMatcher.THRESHOLD)
    }

    @Test
    fun remasterSuffixAndGuestStillMatch() {
        assertTrue(
            score("Bohemian Rhapsody - Remastered 2011", listOf("Queen"), 354, "Bohemian Rhapsody", listOf("Queen"), 355) >=
                TrackMatcher.THRESHOLD,
        )
        assertTrue(
            score("Stay (feat. Justin Bieber)", listOf("The Kid LAROI", "Justin Bieber"), 141, "Stay", listOf("The Kid LAROI & Justin Bieber"), 142) >=
                TrackMatcher.THRESHOLD,
        )
    }

    @Test
    fun vietnameseAccentsMatch() {
        assertTrue(score("Không Thể Say", listOf("HIEUTHUHAI"), 228, "Không Thể Say", listOf("HIEUTHUHAI"), 228) >= TrackMatcher.THRESHOLD)
    }

    @Test
    fun differentArtistIsRejected() {
        assertEquals(0.0, score("Hello", listOf("Adele"), 295, "Hello", listOf("Lionel Richie"), 250))
    }

    @Test
    fun liveOrRemixOnOneSideIsRejected() {
        assertEquals(0.0, score("Shape of You", listOf("Ed Sheeran"), 233, "Shape of You (Acoustic)", listOf("Ed Sheeran"), 223))
        assertEquals(0.0, score("Levels - Live", listOf("Avicii"), 300, "Levels", listOf("Avicii"), 200))
    }

    @Test
    fun queryDropsGuestCredit() {
        assertEquals("Stay The Kid LAROI", TrackMatcher.query("Stay (feat. Justin Bieber)", listOf("The Kid LAROI", "Justin Bieber")))
    }

    @Test
    fun linksAreRecognised() {
        val spotify = ImportLink.parse("https://open.spotify.com/intl-vi/playlist/37i9dQZF1DXcBWIGoYBM5M?si=abc")
        assertEquals(ImportService.SPOTIFY, spotify?.service)
        assertEquals("37i9dQZF1DXcBWIGoYBM5M", spotify?.id)
        assertEquals("37i9dQZF1DXcBWIGoYBM5M", ImportLink.parse("spotify:playlist:37i9dQZF1DXcBWIGoYBM5M")?.id)
        val youtube = ImportLink.parse("https://music.youtube.com/playlist?list=PLx0sYbCqOb8TBPRdmBHs5Iftvv9TPboYG&si=x")
        assertEquals(ImportService.YOUTUBE, youtube?.service)
        assertEquals("PLx0sYbCqOb8TBPRdmBHs5Iftvv9TPboYG", youtube?.id)
        assertNull(ImportLink.parse("https://music.youtube.com/watch?v=abc&list=RDAMVMabcdefghijk"))
        assertNull(ImportLink.parse("just some words"))
    }

    @Test
    fun appleMusicLinksKeepTheirCountry() {
        val id = "pl.f4d106fed2bd41149aaacabb233eb5eb"
        val vn = ImportLink.parse("https://music.apple.com/vn/playlist/todays-hits/$id?l=vi")
        assertEquals(ImportService.APPLE_MUSIC, vn?.service)
        assertEquals("vn/$id", vn?.id)
        // A name in another script arrives percent-encoded, and the name can be missing altogether.
        assertEquals("jp/$id", ImportLink.parse("https://music.apple.com/jp/playlist/%E4%BB%8A%E6%97%A5/$id")?.id)
        assertEquals("us/$id", ImportLink.parse("https://music.apple.com/playlist/$id")?.id)
        // A listener's own shared playlist.
        assertEquals("us/pl.u-8aAVZAjIJv0-P5", ImportLink.parse("https://music.apple.com/us/playlist/mix/pl.u-8aAVZAjIJv0-P5")?.id)
        assertEquals("p.AbC-123", ImportLink.parse("https://music.apple.com/library/playlist/p.AbC-123")?.id)
        assertNull(ImportLink.parse("https://music.apple.com/us/album/housewife/6822497773"))
    }

    @Test
    fun onlyOtherServicesNeedAnImport() {
        assertTrue(ImportLink.needsImport("https://music.apple.com/us/playlist/x/pl.606afcbb70264d2eb2b51d8dbcfa6a12"))
        assertTrue(ImportLink.needsImport("spotify:playlist:37i9dQZF1DXcBWIGoYBM5M"))
        assertFalse(ImportLink.needsImport("https://music.youtube.com/playlist?list=PLx0sYbCqOb8TBPRdmBHs5Iftvv9TPboYG"))
        assertFalse(ImportLink.needsImport("apple music"))
    }

    @Test
    fun appleArtistLineMatchesSeparateArtists() {
        // Apple writes every artist in one string.
        assertTrue(
            score("STAY", listOf("The Kid LAROI & Justin Bieber"), 141, "Stay", listOf("The Kid LAROI", "Justin Bieber"), 142) >=
                TrackMatcher.THRESHOLD,
        )
    }
}
