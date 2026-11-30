package com.maxrave.data.importplaylist

import com.maxrave.domain.data.model.importdata.ImportLink
import com.maxrave.domain.data.model.importdata.ImportService
import kotlin.test.Test
import kotlin.test.assertEquals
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
}
