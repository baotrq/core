package org.simpmusic.lyrics.parser

import kotlinx.serialization.json.Json
import org.simpmusic.lyrics.models.response.UnisonResponse
import org.simpmusic.lyrics.models.response.YouLyPlusResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class CommunityLyricsParsersTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun youLyPlusSyllablesBecomeWords() {
        val answer =
            json.decodeFromString<YouLyPlusResponse>(
                """
                {"type":"Word","metadata":{"title":"Paper Boat","artist":"Nobody"},
                 "lyrics":[
                  {"time":1000,"duration":1500,"text":"paper boat (oh-oh)","syllabus":[
                    {"time":1000,"duration":200,"text":"pa"},{"time":1200,"duration":200,"text":"per "},
                    {"time":1500,"duration":400,"text":"boat "},{"time":2000,"duration":200,"text":"(oh-","isBackground":true},
                    {"time":2200,"duration":200,"text":"oh)","isBackground":true}],
                   "element":{"key":"L1","singer":"v1"}},
                  {"time":4000,"duration":900,"text":"no pieces","syllabus":[]}],
                 "processingTime":{"selectedSongMetadata":{"source":"x","duration":201.57}}}
                """.trimIndent(),
            )
        assertEquals(201.57, answer.processingTime?.song?.duration)
        val lyrics = assertNotNull(answer.toLyrics()?.lyrics)
        assertEquals("RICH_SYNCED", lyrics.syncType)
        assertEquals("<00:01.00>paper <00:01.50>boat <00:02.00>(oh-oh)", lyrics.lines?.first()?.words)
        assertEquals("2500", lyrics.lines?.first()?.endTimeMs)
        assertEquals("<00:04.00>no pieces", lyrics.lines?.last()?.words)
    }

    @Test
    fun youLyPlusLinesAndMisses() {
        val lines = json.decodeFromString<YouLyPlusResponse>("""{"type":"Line","lyrics":[{"time":1000,"duration":500,"text":"one line"}]}""")
        assertEquals("LINE_SYNCED", lines.toLyrics()?.lyrics?.syncType)
        assertEquals("one line", lines.toLyrics()?.lyrics?.lines?.single()?.words)
        assertNull(json.decodeFromString<YouLyPlusResponse>("""{"error":"Lyrics not found"}""").toLyrics())
    }

    @Test
    fun unisonNamesItselfAndTheSubmitter() {
        val answer =
            json.decodeFromString<UnisonResponse>(
                """
                {"success":true,"data":{"id":7,"videoId":"abc_-123","song":"Paper Boat","artist":"Nobody","format":"lrc",
                 "lyrics":"[00:01.00]first line\n[00:02.00]second line","submitter":{"keyId":"k9","displayName":"somebody","tier":"elite"}}}
                """.trimIndent(),
            )
        val lyrics = assertNotNull(answer.data?.toLyrics())
        assertEquals("LINE_SYNCED", lyrics.lyrics?.syncType)
        assertEquals(2, lyrics.lyrics?.lines?.size)
        assertEquals("7", lyrics.id)
        assertEquals("https://unison.betterlyrics.org/song/abc_-123", lyrics.credit?.songUrl)
        assertEquals("somebody", lyrics.credit?.submitter)
        assertEquals("https://unison.betterlyrics.org/curator/k9", lyrics.credit?.submitterUrl)
    }

    @Test
    fun unisonMissesAndHiddenCopies() {
        assertNull(json.decodeFromString<UnisonResponse>("""{"success":false,"error":"Lyrics not found","code":"NOT_FOUND"}""").data)
        assertNull(json.decodeFromString<UnisonResponse>("""{"data":{"lyrics":"words","format":"plain","hidden":true}}""").data?.toLyrics())
    }
}
