package com.simpmusic.media_jvm.mpv

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VideoMathTest {
    @Test
    fun coveringMatchesTheLongerNeed() {
        assertEquals(1244 to 700, videoTargetSize(400, 700, 16f / 9f, cover = true))
        assertEquals(400 to 225, videoTargetSize(400, 700, 16f / 9f, cover = false))
        assertEquals(800 to 450, videoTargetSize(800, 400, 16f / 9f, cover = true))
        assertEquals(711 to 400, videoTargetSize(800, 400, 16f / 9f, cover = false))
    }

    @Test
    fun unknownShapeAsksForTheBox() {
        assertEquals(400 to 700, videoTargetSize(400, 700, null, cover = true))
    }

    @Test
    fun hugeBoxesAreCappedWithTheirShape() {
        assertEquals(2560 to 1440, videoTargetSize(3840, 2160, 16f / 9f, cover = false))
    }

    @Test
    fun largestRequestWins() {
        assertEquals(300 to 300, largestSize(listOf(100 to 500, 300 to 300)))
        assertNull(largestSize(emptyList()))
    }

    @Test
    fun samplingTakesTheMiddleOfEachCell() {
        val source = IntArray(16) { it }
        assertArrayEquals(intArrayOf(5, 7, 13, 15), sampleFrame(source, 4, 4, 2, 2))
    }

    @Test
    fun steadyPositionFillsTheStaircase() {
        val position = SteadyPosition()
        assertEquals(1_000, position.update(1_000, 0, playing = true, speed = 1f))
        assertEquals(1_200, position.update(1_000, 200, playing = true, speed = 1f))
        // Never far past a reading that stopped moving.
        assertEquals(1_600, position.update(1_000, 5_000, playing = true, speed = 1f))
        // A late reading does not step it back; a seek does.
        assertEquals(1_600, position.update(1_400, 5_050, playing = true, speed = 1f))
        assertEquals(60_000, position.update(60_000, 5_100, playing = true, speed = 1f))
        assertEquals(10_000, position.update(10_000, 5_150, playing = true, speed = 1f))
    }

    @Test
    fun steadyPositionStandsStillWhilePaused() {
        val position = SteadyPosition()
        position.update(1_000, 0, playing = false, speed = 1f)
        assertEquals(1_000, position.update(1_000, 3_000, playing = false, speed = 1f))
        assertEquals(1_100, position.update(1_000, 3_100, playing = true, speed = 1f))
    }
}
