package com.maxrave.domain.data.model.lyrics

import com.maxrave.domain.data.model.metadata.Line
import com.maxrave.domain.data.model.metadata.Lyrics
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LyricsPickerTest {
    private val english = "the rain is falling and you are waiting by the door\nI know that we can never go back now but it's all for you"
    private val vietnamese = "mưa rơi trên phố vắng không một bóng người\nanh vẫn đứng chờ em ở cuối con đường"
    private val japanese = "雨が降る街で君を待つ\n夜の空はまだ青い"
    private val romaji = "ame ga furu machi de kimi wo matsu\nyoru no sora wa mada aoi kimi no koto dake"
    private val korean = "비가 오는 거리에서 너를 기다려\nwaiting for you 오늘도"
    private val chinese = "雨落在空的街道上\n我在路口等你回来"

    private fun answer(
        source: String,
        text: String,
        order: Int,
        syncType: String = "LINE_SYNCED",
    ): LyricsAnswer<String> {
        val lines =
            text.lines().mapIndexed { index, words ->
                val timed = if (syncType == "RICH_SYNCED") words.split(' ').joinToString(" ") { "<00:0$index.10>$it" } else words
                Line(endTimeMs = "0", startTimeMs = if (syncType == "UNSYNCED") "0" else "${index * 1000}", words = timed)
            }
        return LyricsAnswer(source, Lyrics(lines = lines, syncType = syncType), order, source)
    }

    @Test
    fun nothingAskedNothingPicked() = assertNull(LyricsPicker("Song", "Singer").best(emptyList<LyricsAnswer<String>>()))

    @Test
    fun theUsersOrderDecidesBetweenEquals() {
        val picker = LyricsPicker("Rainy Door", "Nobody")
        assertEquals("a", picker.best(listOf(answer("b", english, 1), answer("a", english, 0)))?.value)
    }

    @Test
    fun wordTimesBeatLineTimesAndTimesBeatNone() {
        val picker = LyricsPicker("Rainy Door", "Nobody")
        val plain = answer("plain", english, 0, "UNSYNCED")
        val lines = answer("lines", english, 1)
        val words = answer("words", english, 2, "RICH_SYNCED")
        assertEquals("lines", picker.best(listOf(plain, lines))?.value)
        assertEquals("words", picker.best(listOf(plain, lines, words))?.value)
    }

    @Test
    fun aTranslationLosesToTheSongHoweverWellItIsTimed() {
        val translated = answer("a", english, 0, "RICH_SYNCED")
        assertEquals("b", LyricsPicker("雨の街", "だれか").best(listOf(translated, answer("b", japanese, 1)))?.value)
        assertEquals("b", LyricsPicker("Mưa Trên Phố Vắng", "Nobody").best(listOf(translated, answer("b", vietnamese, 1)))?.value)
        // Even without times: the wrong words in time are still the wrong words.
        assertEquals("b", LyricsPicker("비 오는 거리", "Nobody").best(listOf(translated, answer("b", korean, 1, "UNSYNCED")))?.value)
    }

    @Test
    fun romajiLosesToKana() {
        assertEquals("b", LyricsPicker("雨の街", "だれか").best(listOf(answer("a", romaji, 0), answer("b", japanese, 1)))?.value)
    }

    @Test
    fun aKoreanSongWithAnEnglishTitleKeepsItsHangul() {
        val picker = LyricsPicker("Waiting", "Somebody")
        assertEquals("b", picker.best(listOf(answer("a", english, 0), answer("b", korean, 1)))?.value)
        assertTrue(picker.settles(answer("a", korean, 0), everyWord = false))
    }

    @Test
    fun aKanjiTitleIsStillJapanese() {
        val picked = LyricsPicker("雨夜", "Nobody").best(listOf(answer(LyricsSource.NETEASE.id, chinese, 0), answer("b", japanese, 1)))
        assertEquals("b", picked?.value)
    }

    @Test
    fun chineseServicesSpeakUpForChineseSongs() {
        val netEase = answer(LyricsSource.NETEASE.id, chinese, 5)
        assertEquals(netEase.value, LyricsPicker("雨落", "Nobody").best(listOf(answer("a", chinese, 0), netEase))?.value)
        // For another song, their Chinese is a translation.
        val picker = LyricsPicker("Rainy Door", "Nobody")
        assertEquals("a", picker.best(listOf(netEase, answer("a", english, 6, "UNSYNCED")))?.value)
        assertFalse(picker.settles(netEase, everyWord = false))
        // Until there is nothing else to show.
        assertEquals(netEase.value, picker.best(listOf(netEase))?.value)
    }

    @Test
    fun youTubesOwnCopySaysWhatTheSongIsIn() {
        val answers = listOf(answer("a", english, 0), answer("b", chinese, 1), answer("youtube_music", chinese, 9, "UNSYNCED"))
        assertEquals("b", LyricsPicker("Rain", "Nobody").best(answers)?.value)
    }

    @Test
    fun theOddOneOutLoses() {
        val spanish = "que la lluvia no para y yo te espero en la puerta\npero siempre estás en mi corazón como el primer día"
        val answers = listOf(answer("a", english, 0), answer("b", spanish, 1), answer("c", spanish, 2))
        assertEquals("b", LyricsPicker("La Puerta", "Nobody").best(answers)?.value)
    }

    @Test
    fun askingStopsAtTheFirstGoodAnswer() {
        val picker = LyricsPicker("Mưa Trên Phố Vắng", "Nobody")
        assertTrue(picker.settles(answer("a", vietnamese, 0), everyWord = false))
        assertFalse(picker.settles(answer("a", vietnamese, 0), everyWord = true))
        assertTrue(picker.settles(answer("a", vietnamese, 0, "RICH_SYNCED"), everyWord = true))
        assertFalse(picker.settles(answer("a", vietnamese, 0, "UNSYNCED"), everyWord = false))
        assertFalse(picker.settles(answer("a", english, 0, "RICH_SYNCED"), everyWord = false))
        // Too short to tell the language of: taken at its word.
        assertTrue(picker.settles(answer("a", "la la la\noh oh", 0), everyWord = false))
    }

    @Test
    fun linesAllOnOneStampAreNotTimed() {
        val stamped = Lyrics(lines = List(4) { Line(endTimeMs = "0", startTimeMs = "0", words = "same stamp") }, syncType = "LINE_SYNCED")
        assertEquals(0, LyricsAnswer("a", stamped, 0, Unit).timing)
    }

    @Test
    fun aVietnameseSingersEnglishSongIsNotHeldToVietnamese() {
        assertTrue(LyricsPicker("Rainy Door", "Người Nào Đó").settles(answer("a", english, 0), everyWord = false))
    }
}
