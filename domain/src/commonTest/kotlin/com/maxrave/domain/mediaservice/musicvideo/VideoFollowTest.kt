package com.maxrave.domain.mediaservice.musicvideo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VideoFollowTest {
    private fun VideoFollow.at(
        target: Long?,
        position: Long,
        playing: Boolean = true,
        timed: Boolean = true,
        duration: Long = 200_000L,
        buffering: Boolean = false,
        now: Long = 10_000L,
    ) = step(now, playing, 1f, target, timed, duration, position, buffering)

    @Test
    fun inStepPlaysAtTheSongsSpeed() {
        val step = VideoFollow().at(target = 5_000, position = 5_010)
        assertNull(step.seekToMs)
        assertEquals(1f, step.speed)
        assertTrue(step.inStep)
    }

    @Test
    fun aheadSlowsDownAndBehindSpeedsUp() {
        assertEquals(0.88f, VideoFollow().at(target = 5_000, position = 6_000).speed!!, 0.001f)
        assertEquals(1.08f, VideoFollow().at(target = 5_000, position = 4_800).speed!!, 0.001f)
    }

    @Test
    fun farOffJumpsAheadByTheLoadTime() {
        val follow = VideoFollow()
        assertEquals(20_600L, follow.at(target = 20_000, position = 0).seekToMs)
        // Paused there is nothing to lead.
        assertEquals(20_000L, follow.at(target = 20_000, position = 0, playing = false).seekToMs)
    }

    @Test
    fun aSlowLoadMovesTheNextJumpFurtherAhead() {
        val follow = VideoFollow()
        follow.loading(1_000)
        follow.ready(3_000)
        assertEquals(21_160L, follow.at(target = 20_000, position = 0).seekToMs)
    }

    @Test
    fun nothingWhileBuffering() {
        val step = VideoFollow().at(target = 90_000, position = 0, buffering = true)
        assertNull(step.seekToMs)
        assertNull(step.speed)
    }

    @Test
    fun outsideTheVideoItPlaysOn() {
        val step = VideoFollow().at(target = -3_000, position = 0)
        assertNull(step.seekToMs)
        assertEquals(1f, step.speed)
    }

    @Test
    fun untimedShortVideoStartsOver() {
        val step = VideoFollow().at(target = 250_000, position = 50_000, timed = false)
        assertNotNull(step.speed)
        assertNull(step.seekToMs)
        assertTrue(step.inStep)
    }

    @Test
    fun linkExpiry() {
        assertTrue(linkHasExpired("https://x/videoplayback?expire=100&a=1", 100_000))
        assertFalse(linkHasExpired("https://x/videoplayback?expire=1000&a=1", 100_000))
        assertFalse(linkHasExpired("https://x/videoplayback", 100_000))
    }
}
