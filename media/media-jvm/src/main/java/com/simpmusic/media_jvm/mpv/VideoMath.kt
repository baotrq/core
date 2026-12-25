package com.simpmusic.media_jvm.mpv

import kotlin.math.roundToInt

/*
 * The arithmetic behind the Desktop video views and the music video player, apart from mpv and Compose so
 * it can be tested.
 */

// Software rendering is paid per pixel; past this the picture is stretched instead.
private const val MAX_VIDEO_SIDE = 2_560

/**
 * The size to ask mpv for: the video's own [ratio], covering a [boxWidth] x [boxHeight] box ([cover]) or
 * fitting inside it, so no black bars are ever part of the frame and the view does the cropping.
 */
fun videoTargetSize(
    boxWidth: Int,
    boxHeight: Int,
    ratio: Float?,
    cover: Boolean,
): Pair<Int, Int> {
    if (ratio == null || ratio <= 0f || boxWidth <= 0 || boxHeight <= 0) return boxWidth to boxHeight
    val wider = boxWidth.toFloat() / boxHeight > ratio
    // Covering a box wider than the video means matching its width; fitting means matching its height.
    var width = if (wider == cover) boxWidth.toFloat() else boxHeight * ratio
    var height = if (wider == cover) boxWidth / ratio else boxHeight.toFloat()
    val over = maxOf(width, height) / MAX_VIDEO_SIDE
    if (over > 1f) {
        width /= over
        height /= over
    }
    return width.roundToInt().coerceAtLeast(1) to height.roundToInt().coerceAtLeast(1)
}

/** The request with the most pixels, or null when there is none. */
fun largestSize(requests: Collection<Pair<Int, Int>>): Pair<Int, Int>? = requests.maxByOrNull { it.first.toLong() * it.second }

/** A small [width] x [height] copy of an [sourceWidth] x [sourceHeight] frame, nearest pixel. */
fun sampleFrame(
    source: IntArray,
    sourceWidth: Int,
    sourceHeight: Int,
    width: Int,
    height: Int,
): IntArray =
    IntArray(width * height) { at ->
        val x = ((at % width) * 2L + 1) * sourceWidth / (2L * width)
        val y = ((at / width) * 2L + 1) * sourceHeight / (2L * height)
        source[(y * sourceWidth + x).toInt()]
    }

// The handler's smoothing uses the same limits (JvmMediaPlayerHandlerImpl).
private const val MAX_AHEAD_MS = 600L
private const val SNAP_AT_MS = 1_000L

/**
 * mpv moves the song's `time-pos` only a few times a second, in steps too coarse to follow a video by.
 * This carries the last reading forward on the clock, never backwards and never far past it.
 */
class SteadyPosition {
    private var reported = -1L
    private var reportedAt = 0L
    private var last = 0L

    fun update(
        positionMs: Long,
        nowMs: Long,
        playing: Boolean,
        speed: Float,
    ): Long {
        if (positionMs != reported) {
            reported = positionMs
            reportedAt = nowMs
        }
        if (!playing) {
            // Held where it stands: the clock starts again from here.
            reportedAt = nowMs
            last = positionMs
            return last
        }
        val estimate = reported + ((nowMs - reportedAt) * speed).toLong().coerceIn(0L, MAX_AHEAD_MS)
        // A little behind the last answer is a late reading; far behind is a seek or a new song.
        last = if (estimate < last && last - estimate < SNAP_AT_MS) last else estimate
        return last
    }
}
