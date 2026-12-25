package com.maxrave.domain.data.model.analytics

import com.maxrave.domain.data.entities.analytics.query.PlaybackSample
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PeriodDetailsTest {
    private fun play(
        videoId: String,
        day: Int,
        listened: Long = 60,
    ) = PlaybackSample(LocalDateTime(2026, 12, day, 12, 0), listened, videoId)

    @Test
    fun streakCountsConsecutiveDaysOnly() {
        val days = listOf(1, 2, 3, 5, 6, 7, 8, 10).map { LocalDate(2026, 12, it) }
        assertEquals(4, longestStreak(days.shuffled()))
        assertEquals(0, longestStreak(emptyList()))
        assertEquals(2, longestStreak(listOf(LocalDate(2026, 11, 30), LocalDate(2026, 12, 1))))
    }

    @Test
    fun repeatNeedsTwoPlaysOnOneDay() {
        assertNull(repeatDayOf(listOf(play("a", 1), play("a", 2), play("b", 1))))
        val found = repeatDayOf(listOf(play("a", 1), play("a", 1), play("b", 3), play("b", 3), play("b", 3)))
        assertEquals(RepeatDay("b", LocalDate(2026, 12, 3), 3), found)
    }

    @Test
    fun newTracksAreRankedByPlaysThenTime() {
        val plays = listOf(play("old", 1), play("x", 1, 10), play("y", 1, 90), play("y", 2, 90), play("z", 2, 50))
        assertEquals(
            listOf(TrackListening("y", 2, 180), TrackListening("z", 1, 50), TrackListening("x", 1, 10)),
            newTracksOf(plays, setOf("x", "y", "z")),
        )
    }
}
