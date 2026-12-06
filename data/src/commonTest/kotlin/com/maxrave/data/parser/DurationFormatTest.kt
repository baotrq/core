package com.maxrave.data.parser

import kotlin.test.Test
import kotlin.test.assertEquals

/** Same strings `"%02d:%02d".format(s / 60, s % 60)` wrote before the JVM-only call was removed. */
class DurationFormatTest {
    @Test
    fun padsMinutesAndSeconds() {
        assertEquals("00:00", formatMinutesSeconds(0))
        assertEquals("00:09", formatMinutesSeconds(9))
        assertEquals("01:05", formatMinutesSeconds(65))
        assertEquals("03:45", formatMinutesSeconds(225))
    }

    @Test
    fun minutesKeepCountingPastAnHour() {
        assertEquals("60:00", formatMinutesSeconds(3600))
        assertEquals("123:20", formatMinutesSeconds(7400))
    }
}
