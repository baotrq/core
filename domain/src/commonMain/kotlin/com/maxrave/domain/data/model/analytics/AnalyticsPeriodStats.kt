package com.maxrave.domain.data.model.analytics

import com.maxrave.domain.data.entities.analytics.query.PlaybackSample
import kotlinx.datetime.LocalDate

/**
 * Everything the Analytics screen needs about ONE span of time.
 *
 * Returned whole rather than as a dozen separate flows, because the screen never wants one of
 * these numbers on its own: it wants this period beside the one before it, and two coherent
 * snapshots are what make a delta meaningful. A dozen flows arriving independently would let the
 * screen render a count from this week against a total from last.
 */
data class AnalyticsPeriodStats(
    val plays: Long = 0,
    val listenedSeconds: Long = 0,
    val distinctTracks: Int = 0,
    val distinctAlbums: Int = 0,
    val distinctArtists: Int = 0,
    /** Artists heard for the first time ever inside this span. */
    val newArtists: Int = 0,
    /** Days in the span that had at least one play — the denominator people actually mean. */
    val activeDays: Int = 0,
    val busiestDay: LocalDate? = null,
    val busiestDayPlays: Int = 0,
    /** 24 entries, local hours, index 0 = midnight. */
    val playsByHour: List<Int> = List(24) { 0 },
    val decades: List<DecadePlays> = emptyList(),
    /** Plays whose album carried a usable year — the decade chart's real denominator. */
    val datedPlays: Int = 0,
    val fingerprint: ListeningFingerprint = ListeningFingerprint(),
    /** Listening sessions in the span, see [listeningSessions]: a break over 30 minutes starts a new one. */
    val sessions: Int = 0,
    val longestSessionSeconds: Long = 0,
    /** The day the longest session started on. */
    val longestSessionDay: LocalDate? = null,
    /** Seconds listened on each local day that had a play. */
    val secondsByDay: Map<LocalDate, Long> = emptyMap(),
    /** 24 entries, seconds listened per local hour, index 0 = midnight. */
    val secondsByHour: List<Long> = List(24) { 0L },
    /** Seconds with each artist, by channel id; a track with two artists counts for both. */
    val secondsByArtist: Map<String, Long> = emptyMap(),
    /** The longest run of days in a row with at least one play. */
    val longestStreak: Int = 0,
    /** The song played the most times in one day; null when none was played twice in a day. */
    val repeatDay: RepeatDay? = null,
    /** How many songs were heard for the first time ever inside the span. */
    val newTrackCount: Int = 0,
    /** The most played of them, at most ten. */
    val newTracks: List<TrackListening> = emptyList(),
    /** Seconds spent on all of them. */
    val newTrackSeconds: Long = 0,
) {
    /** Plays per day over the days that had any, not over the calendar span. */
    val playsPerActiveDay: Int
        get() = if (activeDays > 0) (plays / activeDays).toInt() else 0

    /** True when there is nothing here at all, so the UI can skip the whole period. */
    val isEmpty: Boolean get() = plays == 0L
}

/** One song's plays and listened seconds inside a span. */
data class TrackListening(
    val videoId: String,
    val plays: Int,
    val seconds: Long,
)

/** A song and the day it was played [plays] times. */
data class RepeatDay(
    val videoId: String,
    val day: LocalDate,
    val plays: Int,
)

/** The longest run of consecutive days in [days]. */
fun longestStreak(days: Collection<LocalDate>): Int {
    var best = 0
    var run = 0
    var last: Long? = null
    days.map { it.toEpochDays().toLong() }.distinct().sorted().forEach { day ->
        run = if (last == day - 1) run + 1 else 1
        last = day
        if (run > best) best = run
    }
    return best
}

/** The song played most often on a single day, if any was played twice; the earliest such day wins a tie. */
fun repeatDayOf(plays: List<PlaybackSample>): RepeatDay? =
    plays
        .groupingBy { it.videoId to it.timestamp.date }
        .eachCount()
        .entries
        .filter { it.value > 1 }
        .sortedWith(compareByDescending<Map.Entry<Pair<String, LocalDate>, Int>> { it.value }.thenBy { it.key.second })
        .firstOrNull()
        ?.let { RepeatDay(videoId = it.key.first, day = it.key.second, plays = it.value) }

/** The plays of [newIds] inside the span, most played first, then longest listened. */
fun newTracksOf(
    plays: List<PlaybackSample>,
    newIds: Set<String>,
): List<TrackListening> =
    plays
        .filter { it.videoId in newIds }
        .groupBy { it.videoId }
        .map { (videoId, own) -> TrackListening(videoId, own.size, own.sumOf { it.listenedSecond }) }
        .sortedWith(compareByDescending<TrackListening> { it.plays }.thenByDescending { it.seconds })

data class DecadePlays(
    val decade: Int,
    val plays: Int,
)

/**
 * Five readings of listening *behaviour*, each bounded 0..1 by construction.
 *
 * Last.fm draws the same shape against a global average; we have no global corpus, so the screen
 * compares it against the same span one period earlier instead. That comparison is not decoration:
 * every axis here is self-normalised, so a lone polygon says almost nothing — "consistency 0.62"
 * is neither high nor low until there is something to be high or low against.
 */
data class ListeningFingerprint(
    /** 1 − relative spread of daily play counts. Even listening every day scores high. */
    val consistency: Float = 0f,
    /** New artists as a share of the artists heard. */
    val discovery: Float = 0f,
    /** Normalised entropy over per-artist play counts. Many artists, evenly, scores high. */
    val diversity: Float = 0f,
    /** Share of plays landing on the top five artists. */
    val concentration: Float = 0f,
    /** 1 − distinct tracks / plays. Replaying the same songs scores high. */
    val replay: Float = 0f,
) {
    /** In the order the radar draws them, clockwise from the top. */
    val axes: List<Float>
        get() = listOf(consistency, discovery, diversity, concentration, replay)
}
