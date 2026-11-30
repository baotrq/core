package com.maxrave.data.importplaylist

import kotlin.math.abs

/**
 * Decides which YouTube Music search result is the same recording as a Spotify track.
 *
 * Same idea as ArchiveTune's and Echo Music's Spotify import (GPL-3.0): score title, artist and
 * length, keep the best, and refuse anything under a bar rather than add a cover or a remix by
 * mistake. Two things here are requirements, not scores: a shared artist, and the same version
 * words (a "Live" or "Remix" on one side only is a different recording).
 */
internal object TrackMatcher {
    /** Under this, the track is reported as not found instead of imported. */
    const val THRESHOLD = 0.6

    private val VERSION_WORDS =
        setOf(
            "live", "remix", "acoustic", "instrumental", "karaoke", "cover", "demo",
            "sped", "slowed", "reverb", "nightcore", "unplugged", "orchestral", "piano",
        )

    // Marks that only tag a version or a guest, never the song itself.
    private val NOISE =
        Regex(
            """\s[-–—]\s.*(remaster|version|edit|mono|stereo|mix).*$|\((?:feat|ft|with)\.?[^)]*\)|\[(?:feat|ft|with)\.?[^]]*]""",
            RegexOption.IGNORE_CASE,
        )
    private val ARTIST_SEPARATORS = Regex("""\s*(?:,|&|\bx\b|\bfeat\.?|\bft\.?|\band\b|\bvà\b)\s*""", RegexOption.IGNORE_CASE)

    data class Candidate(
        val title: String,
        val artists: List<String>,
        val durationSeconds: Int?,
    )

    fun score(
        title: String,
        artists: List<String>,
        durationMs: Long,
        candidate: Candidate,
    ): Double {
        val wanted = artistKeys(artists)
        val theirs = artistKeys(candidate.artists)
        if (wanted.isNotEmpty() && theirs.isNotEmpty() && !sharesArtist(wanted, theirs)) return 0.0
        if (versionWords(title) != versionWords(candidate.title)) return 0.0

        val titleScore = titleSimilarity(title, candidate.title)
        if (titleScore < 0.5) return 0.0
        val artistScore = if (theirs.isEmpty()) 0.5 else 1.0

        val seconds = durationMs / 1000.0
        val durationScore =
            when {
                durationMs <= 0 || candidate.durationSeconds == null -> 0.5
                abs(candidate.durationSeconds - seconds) <= 3 -> 1.0
                abs(candidate.durationSeconds - seconds) <= 10 -> 0.6
                abs(candidate.durationSeconds - seconds) <= 30 -> 0.2
                else -> 0.0
            }
        return 0.5 * titleScore + 0.3 * artistScore + 0.2 * durationScore
    }

    /** The query to search YouTube Music with: the title without guest credits, then the first artist. */
    fun query(
        title: String,
        artists: List<String>,
    ): String = listOfNotNull(title.replace(NOISE, " ").trim(), artists.firstOrNull()).joinToString(" ")

    private fun titleSimilarity(
        a: String,
        b: String,
    ): Double {
        val x = core(a)
        val y = core(b)
        if (x.isEmpty() || y.isEmpty()) return 0.0
        if (x == y) return 1.0
        val cx = x.replace(" ", "")
        val cy = y.replace(" ", "")
        if (cx == cy) return 1.0
        if (cx.contains(cy) || cy.contains(cx)) return 0.85
        val wx = x.split(' ').toSet()
        val wy = y.split(' ').toSet()
        return wx.intersect(wy).size.toDouble() / wx.union(wy).size
    }

    private fun core(title: String): String = fold(title.replace(NOISE, " ").replace(Regex("""[(\[].*?[)\]]"""), " "))

    private fun versionWords(title: String): Set<String> = fold(title).split(' ').filter { it in VERSION_WORDS }.toSet()

    private fun artistKeys(artists: List<String>): Set<String> =
        artists
            .flatMap { it.split(ARTIST_SEPARATORS) }
            .map { fold(it).replace(" ", "") }
            .filter { it.isNotEmpty() }
            .toSet()

    private fun sharesArtist(
        a: Set<String>,
        b: Set<String>,
    ): Boolean =
        a.any { x ->
            b.any { y ->
                val (short, long) = if (x.length < y.length) x to y else y to x
                short == long || (short.length >= 4 && long.contains(short))
            }
        }

    /** Lowercase letters and digits of any script, accents removed from Latin, single spaces. */
    fun fold(text: String): String {
        val sb = StringBuilder(text.length)
        for (c in text.lowercase()) {
            val base = LATIN_FOLD[c] ?: c
            sb.append(if (base.isLetterOrDigit()) base else ' ')
        }
        return sb.toString().trim().replace(Regex("\\s+"), " ")
    }

    // Common accented Latin letters, Vietnamese included; enough for matching titles, not a full
    // Unicode decomposition (which common Kotlin does not offer).
    private val LATIN_FOLD: Map<Char, Char> =
        buildMap {
            fun add(
                chars: String,
                base: Char,
            ) = chars.forEach { put(it, base) }
            add("àáâãäåāăąạảấầẩẫậắằẳẵặ", 'a')
            add("èéêëēĕėęěẹẻẽếềểễệ", 'e')
            add("ìíîïĩīĭįỉị", 'i')
            add("òóôõöøōŏőơọỏốồổỗộớờởỡợ", 'o')
            add("ùúûüũūŭůűųưụủứừửữự", 'u')
            add("ỳýÿŷỵỷỹ", 'y')
            add("çćĉċč", 'c')
            add("ñńņňŉ", 'n')
            add("đď", 'd')
            add("śŝşšß", 's')
            add("źżž", 'z')
            add("ğĝġģ", 'g')
            add("łľĺļ", 'l')
            add("řŕŗ", 'r')
            add("ťţ", 't')
        }
}
