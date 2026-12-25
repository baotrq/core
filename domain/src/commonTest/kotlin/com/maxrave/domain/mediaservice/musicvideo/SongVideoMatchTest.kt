package com.maxrave.domain.mediaservice.musicvideo

import com.maxrave.domain.utils.isMusicVideoOf
import com.maxrave.domain.utils.musicVideoRank
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SongVideoMatchTest {
    private val rate = AudioPrints.SampleRate

    // Notes that change every quarter second, never the same tune for two seeds.
    private fun tune(
        seconds: Int,
        seed: Int,
    ): FloatArray {
        val random = Random(seed)
        val out = FloatArray(seconds * rate)
        val note = rate / 4
        for (from in out.indices step note) {
            val pitches = List(4) { 300.0 + random.nextDouble() * 1_600.0 }
            for (i in from until minOf(from + note, out.size)) {
                out[i] = pitches.sumOf { sin(2 * PI * it * i / rate) }.toFloat() * 0.15f
            }
        }
        return out
    }

    // As another encode of it would sound: quieter, with noise on top.
    private fun FloatArray.recorded(seed: Int): ShortArray {
        val random = Random(seed)
        return ShortArray(size) { ((this[it] * 0.7f + (random.nextFloat() - 0.5f) * 0.03f) * 32_000).toInt().toShort() }
    }

    private fun assertNear(
        expected: Long,
        actual: Long,
        within: Long,
    ) = assertTrue(abs(expected - actual) <= within, "expected $expected, got $actual")

    @Test
    fun soundFindsTheIntroAVideoAdds() {
        val song = tune(60, seed = 1)
        val video = tune(8, seed = 2) + song
        val map = AudioMatcher.match(assertNotNull(audioPrintsOf(song.recorded(3))), assertNotNull(audioPrintsOf(video.recorded(4))))
        assertNear(8_000 + 20_000, assertNotNull(map).videoMsAt(20_000), within = 40)
    }

    @Test
    fun soundFindsAPauseInTheMiddle() {
        val song = tune(80, seed = 5)
        val video = song.copyOfRange(0, 40 * rate) + tune(6, seed = 6) + song.copyOfRange(40 * rate, song.size)
        val map = assertNotNull(AudioMatcher.match(audioPrintsOf(song.recorded(7))!!, audioPrintsOf(video.recorded(8))!!))
        assertNear(20_000, map.videoMsAt(20_000), within = 40)
        assertNear(66_000, map.videoMsAt(60_000), within = 40)
    }

    @Test
    fun anotherRecordingIsNoMatch() {
        assertNull(AudioMatcher.match(audioPrintsOf(tune(60, seed = 9).recorded(1))!!, audioPrintsOf(tune(60, seed = 10).recorded(1))!!))
        assertNull(audioPrintsOf(ShortArray(rate * 5)))
    }

    private val words =
        listOf(
            "the river carries every lantern home", "nobody told me winter could be kind", "seven empty chairs around the fire",
            "I kept your letters underneath the stairs", "somewhere a radio is playing low", "we were younger than the morning light",
            "count the windows burning on the hill", "all my pockets full of foreign rain", "hold the door until the music ends",
            "every answer sounds the same tonight",
        )

    private fun lines(shiftMs: Long) = words.mapIndexed { i, text -> TimedText(10_000L + i * 6_000 + shiftMs, 14_000L + i * 6_000 + shiftMs, text) }

    @Test
    fun captionsSayHowFarTheVideoRuns() {
        val map = assertNotNull(CaptionAligner.align(lines(0), lines(5_000))).map
        assertNear(45_000, map.videoMsAt(40_000), within = 300)
        val other = words.map { it.reversed() }.mapIndexed { i, text -> TimedText(i * 5_000L, i * 5_000L + 4_000, text) }
        assertNull(CaptionAligner.align(lines(0), other))
    }

    @Test
    fun theOfficialVideoIsTheSongs() {
        assertTrue(isMusicVideoOf("Coldplay - Hymn For The Weekend (Official Video)", "Coldplay", "Hymn for the Weekend", "Coldplay"))
        assertTrue(isMusicVideoOf("Hymn For The Weekend", "Coldplay", "Hymn for the Weekend (feat. Beyoncé)", "Coldplay, Beyoncé"))
        assertTrue(isMusicVideoOf("Nơi Này Có Anh | Official Music Video", "Sơn Tùng M-TP", "Nơi này có anh", "Sơn Tùng M-TP"))
        assertFalse(isMusicVideoOf("Hymn For The Weekend (Live in Paris)", "Coldplay", "Hymn for the Weekend", "Coldplay"))
        assertFalse(isMusicVideoOf("Coldplay - Yellow (Official Video)", "Coldplay", "Hymn for the Weekend", "Coldplay"))
        assertFalse(isMusicVideoOf("Homecoming", "Kanye West", "Home", "Kanye West"))
        assertFalse(isMusicVideoOf("Hello", "Lionel Richie", "Hello", "Adele"))
        // Someone else's upload that names the artist, and videos that are only the words.
        assertFalse(isMusicVideoOf("Coldplay - Hymn For The Weekend", "Harmony Words", "Hymn for the Weekend", "Coldplay"))
        assertFalse(isMusicVideoOf("Hymn For The Weekend (Official Lyric Video)", "Coldplay", "Hymn for the Weekend", "Coldplay"))
        assertFalse(isMusicVideoOf("Hymn For The Weekend (Official Audio)", "Coldplay", "Hymn for the Weekend", "Coldplay"))
        assertFalse(isMusicVideoOf("Nơi Này Có Anh | Lời Bài Hát", "Sơn Tùng M-TP", "Nơi này có anh", "Sơn Tùng M-TP"))
    }

    @Test
    fun theRealVideoRanksFirst() {
        fun best(
            title: String,
            artist: String,
            seconds: Int?,
            vararg videos: Pair<String, Int?>,
        ) = videos.minByOrNull { musicVideoRank(it.first, artist, it.second, title, artist, seconds) }

        // A TV performance under the bare title, listed above the video.
        assertEquals(243, best("Viva La Vida", "Coldplay", 242, "Viva la Vida" to 257, "Viva La Vida" to 243)?.second)
        // The real video is longer than the song; another clip about it is closer.
        assertEquals("Counting Stars", best("Counting Stars", "OneRepublic", 257, "Counting Stars: Behind the Scenes" to 260, "Counting Stars" to 284)?.first)
        // A few seconds do not outweigh the search's own order, nor does an unknown length.
        assertEquals(261, best("Hymn for the Weekend", "Coldplay", 258, "Hymn for the Weekend (feat. Beyoncé)" to 261, "Hymn for the Weekend" to 259)?.second)
        assertEquals(257, best("Viva La Vida", "Coldplay", null, "Viva la Vida" to 257, "Viva La Vida" to 243)?.second)
        assertFalse(isMusicVideoOf("The Making of 'Counting Stars' | Vevo Footnotes", "OneRepublic", "Counting Stars", "OneRepublic"))
    }
}
