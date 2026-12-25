package com.maxrave.domain.utils

import kotlin.math.abs

// Moved from lyricsService so every source (LRCLIB, Spotify, canvas, extra lyrics) shares one matching rule.

private val WHITESPACE = Regex("""\s+""")
private val BRACKETED = Regex("""[(\[（][^)\]）]*[)\]）]""")
private val TITLE_PARTS = Regex("""\s+[-–—]\s+""")
private val ARTIST_SEPARATORS =
    Regex("""\s*(?:,|&|;|/|\s+and\s+|\s+x\s+|\s+with\s+|\s+feat\.?\s+|\s+ft\.?\s+|\s+và\s+)\s*""", RegexOption.IGNORE_CASE)

/** Bracket words that make it a different recording rather than a different label. */
private val VERSION_WORDS =
    setOf(
        "live", "remix", "remixed", "mix", "acoustic", "unplugged", "instrumental", "karaoke", "cappella", "acapella",
        "demo", "edit", "version", "cover", "sped", "slowed", "reverb", "nightcore", "lofi", "orchestral", "extended",
    )

// A table, since this module also targets iOS and java.text.Normalizer is JVM-only. Covers Vietnamese.
private val ACCENT_FOLDS: Map<Char, Char> =
    mapOf(
        'a' to "àáạảãâầấậẩẫăằắặẳẵäåāąǎ",
        'c' to "çćč",
        'd' to "đď",
        'e' to "èéẹẻẽêềếệểễëēęě",
        'g' to "ğ",
        'i' to "ìíịỉĩîïīı",
        'l' to "ł",
        'n' to "ñńň",
        'o' to "òóọỏõôồốộổỗơờớợởỡöøōő",
        'r' to "ř",
        's' to "śšş",
        't' to "ţť",
        'u' to "ùúụủũưừứựửữûüūůű",
        'y' to "ỳýỵỷỹÿ",
        'z' to "źżž",
    ).flatMap { (plain, marked) -> marked.map { it to plain } }.toMap()

private fun folded(text: String): String =
    text
        .lowercase()
        .map { ACCENT_FOLDS[it] ?: it }
        .map { if (it.isLetterOrDigit()) it else ' ' }
        .joinToString("")
        .replace(WHITESPACE, " ")
        .trim()

private fun compact(text: String): String = folded(text).replace(" ", "")

private fun artistKeys(artist: String): Set<String> =
    artist
        .split(ARTIST_SEPARATORS)
        .map(::compact)
        .filter { it.isNotEmpty() }
        .toSet()

/** Title outside its brackets; "Artist - Song" and "Song - Remaster" offer either side, minus the artist's name. */
private fun titleCores(
    title: String,
    artists: Set<String>,
): Set<String> {
    val parts =
        title
            .replace(BRACKETED, " ")
            .split(TITLE_PARTS)
            .map(::compact)
            .filter { it.isNotEmpty() }
    return parts.filterNot { it in artists }.ifEmpty { parts }.toSet()
}

private fun versionWords(
    title: String,
    artist: String,
): Set<String> = (folded(title).split(' ') - folded(artist).split(' ').toSet()).filter { it in VERSION_WORDS }.toSet()

private fun sharesAnArtist(
    a: Set<String>,
    b: Set<String>,
): Boolean =
    a.any { x ->
        b.any { y ->
            val (short, long) = if (x.length < y.length) x to y else y to x
            short == long || (short.length >= 4 && long.contains(short))
        }
    }

/**
 * Whether a catalogue's entry is this recording. Every test is a requirement, not a score: a miss
 * lets the next source answer, and the wrong words in time with the right song are worse than none.
 */
fun isSameRecording(
    candidateTitle: String,
    candidateArtist: String,
    candidateDuration: Double?,
    title: String,
    artist: String,
    durationSeconds: Int?,
    toleranceSeconds: Double,
): Boolean {
    val wantedArtists = artistKeys(artist)
    val theirArtists = artistKeys(candidateArtist)
    if (wantedArtists.isNotEmpty() && !sharesAnArtist(wantedArtists, theirArtists)) return false
    if (titleCores(candidateTitle, theirArtists).intersect(titleCores(title, wantedArtists)).isEmpty()) return false
    if (versionWords(candidateTitle, candidateArtist) != versionWords(title, artist)) return false
    if (durationSeconds == null || durationSeconds <= 0) return true
    // An entry with no length cannot be shown to be this cut: LRCLIB has some, and they answered for
    // lengths nothing else matched.
    return candidateDuration != null && abs(candidateDuration - durationSeconds) <= toleranceSeconds
}


/**
 * Whether a video on YouTube is the music video of this song, by the same artist. Looser about the title than
 * [isSameRecording], since a video's carries words of its own ("Official MV"), and blind to the length,
 * since a video adds an intro or a skit. A lyric video or an "official audio" is not one.
 */
fun isMusicVideoOf(
    videoTitle: String,
    videoArtist: String,
    title: String,
    artist: String,
): Boolean {
    val wantedArtists = artistKeys(artist)
    val theirArtists = artistKeys(videoArtist)
    // The artist's own channel only: anyone can put the artist's name in a title.
    if (wantedArtists.isEmpty() || !sharesAnArtist(wantedArtists, theirArtists)) return false
    if (showsOnlyWords(videoTitle, title)) return false
    if (versionWords(videoTitle, videoArtist) != versionWords(title, artist)) return false
    if (titleCores(videoTitle, theirArtists + wantedArtists).intersect(titleCores(title, wantedArtists)).isNotEmpty()) return true
    val plain = folded(title.replace(BRACKETED, " "))
    return plain.isNotEmpty() && " ${folded(videoTitle)} ".contains(" $plain ")
}

/**
 * Orders the videos [isMusicVideoOf] accepts, lowest first; equals keep the search's own order. The song's
 * bare title comes before a longer one. Then length, in steps of ten seconds: YouTube Music lists a TV
 * performance under the bare title too, and a music video is often longer than its song, so length only
 * settles what the title leaves open.
 */
fun musicVideoRank(
    videoTitle: String,
    videoArtist: String,
    videoSeconds: Int?,
    title: String,
    artist: String,
    songSeconds: Int?,
): Int {
    val artists = artistKeys(artist)
    val bare = titleCores(videoTitle, artistKeys(videoArtist) + artists).intersect(titleCores(title, artists)).isNotEmpty()
    val gap =
        when {
            songSeconds == null || songSeconds <= 0 -> 0
            videoSeconds == null || videoSeconds <= 0 -> MAX_GAP_STEPS
            else -> (abs(videoSeconds - songSeconds) / 10).coerceAtMost(MAX_GAP_STEPS)
        }
    return if (bare) gap else gap + MAX_GAP_STEPS + 1
}

private const val MAX_GAP_STEPS = 100

/** Whether a video says it is only the words, a still picture or a clip about the video, unless the song itself is called that. */
fun showsOnlyWords(
    videoTitle: String,
    songTitle: String,
): Boolean = (folded(videoTitle).split(' ') - folded(songTitle).split(' ').toSet()).any { it in NO_PICTURE_WORDS } || LYRIC_VIDEO_VI in folded(videoTitle)

private val NO_PICTURE_WORDS = setOf("lyric", "lyrics", "lyrical", "letra", "audio", "karaoke", "making", "teaser", "trailer", "footnotes")
private const val LYRIC_VIDEO_VI = "loi bai hat"
