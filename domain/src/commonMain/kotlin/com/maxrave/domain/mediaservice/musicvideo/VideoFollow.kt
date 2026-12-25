package com.maxrave.domain.mediaservice.musicvideo

import kotlin.math.abs

/**
 * How the silent video is kept beside the song, shared by every platform's [MusicVideoPlayer]: it plays a
 * touch faster or slower than the song and jumps when it is far off. After Mochy Music's VideoAudioSync
 * (github.com/realidkroo/Mochy-Music, GPL-3.0).
 *
 * Times are in ms; [nowMs] is any monotonic clock.
 */
class VideoFollow {
    private var seekStartedAt = 0L
    private var seekLatencyMs = 600.0

    class Step(
        /** Where to jump to, or null. */
        val seekToMs: Long? = null,
        /** The speed to play at, or null to leave it as it is. */
        val speed: Float? = null,
        /** How far the video is off, or null when there is nothing to compare with. */
        val driftMs: Long? = null,
    ) {
        /** Close enough to count as in step. */
        val inStep: Boolean get() = driftMs != null && abs(driftMs) < SETTLED_MS
    }

    /** A load or a jump has been asked for. */
    fun loading(nowMs: Long) {
        seekStartedAt = nowMs
    }

    /** It is showing a picture again: how long that took says how far ahead the next jump aims. */
    fun ready(nowMs: Long) {
        if (seekStartedAt == 0L) return
        seekLatencyMs = seekLatencyMs * 0.6 + (nowMs - seekStartedAt) * 0.4
        seekStartedAt = 0L
    }

    /**
     * @param targetMs where the video should be, or null with nothing to go by.
     * @param timed whether [targetMs] comes from a time map; without one the video starts over with the song.
     */
    fun step(
        nowMs: Long,
        playing: Boolean,
        songSpeed: Float,
        targetMs: Long?,
        timed: Boolean,
        durationMs: Long,
        positionMs: Long,
        buffering: Boolean,
    ): Step {
        // Past either end of the video, or with nothing to go by, it just plays on.
        if (targetMs == null || durationMs <= 0L || (timed && targetMs !in 0..durationMs)) return Step(speed = songSpeed)
        // With no timing a video shorter than the song starts over with it.
        val wanted = if (timed) targetMs else targetMs % durationMs
        // Jumping again while it loads would throw away what is on its way.
        if (buffering) {
            if (seekStartedAt != 0L && nowMs - seekStartedAt > SEEK_GIVE_UP_MS) seekStartedAt = 0L
            return Step()
        }
        val drift = positionMs - wanted
        if (abs(drift) > JUMP_AT_MS) {
            val lead = if (playing) (seekLatencyMs * songSpeed).toLong().coerceIn(0L, MAX_LEAD_MS) else 0L
            seekStartedAt = nowMs
            return Step(seekToMs = (wanted + lead).coerceAtMost(durationMs - 1L), speed = songSpeed, driftMs = drift)
        }
        val nudge = if (!playing || abs(drift) < SETTLED_MS) 0f else (-drift / CATCH_UP_MS).coerceIn(-MAX_NUDGE, MAX_NUDGE)
        return Step(speed = songSpeed * (1f + nudge), driftMs = drift)
    }

    companion object {
        const val FOLLOW_EVERY_MS = 250L

        // A change of speed smaller than this is not worth asking the player for.
        const val SPEED_STEP = 0.004f

        // Further off than this and the picture jumps to the song instead of catching up.
        private const val JUMP_AT_MS = 1_200L

        // This close counts as in step; a gap of CATCH_UP_MS is closed at the full nudge's pace.
        private const val SETTLED_MS = 40L
        private const val CATCH_UP_MS = 2_500f
        private const val MAX_NUDGE = 0.12f

        private const val SEEK_GIVE_UP_MS = 9_000L
        private const val MAX_LEAD_MS = 3_000L
    }
}

private val EXPIRES = Regex("""[?&/]expire[=/](\d+)""")

/** Whether a googlevideo link is past its `expire` time, or within a minute of it. */
fun linkHasExpired(
    link: String,
    nowEpochMs: Long,
): Boolean {
    val expires = EXPIRES.find(link)?.groupValues?.get(1)?.toLongOrNull() ?: return false
    return expires * 1000 < nowEpochMs + 60_000
}
