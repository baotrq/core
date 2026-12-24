package com.maxrave.domain.data.model.lyrics

import com.maxrave.domain.data.model.metadata.Lyrics

/** What one source answered for a song. [order] is its place in the user's list; [value] is the caller's own. */
class LyricsAnswer<T>(
    val sourceId: String,
    val lyrics: Lyrics,
    val order: Int,
    val value: T,
) {
    private val text: String by lazy {
        lyrics.lines.orEmpty().joinToString("\n") { it.words.replace(TIME_MARK, " ") }
    }

    internal val script: LyricsScript by lazy { dominantScript(text) }

    /** Only for lyrics in Latin letters, and only when it shows. */
    internal val language: String? by lazy { latinLanguage(text) }

    /** 2: every word has its time, 1: every line does, 0: no times. */
    val timing: Int by lazy {
        val lines = lyrics.lines.orEmpty()
        when {
            lyrics.syncType != "RICH_SYNCED" && lyrics.syncType != "LINE_SYNCED" -> 0
            // Every line on one stamp is plain text dressed up as timed lyrics.
            lines.size > 1 && lines.all { it.startTimeMs == lines.first().startTimeMs } -> 0
            // One line with timed words among many without is noise.
            lyrics.syncType == "RICH_SYNCED" && lines.count { TIME_MARK.containsMatchIn(it.words) } * 2 >= lines.size -> 2
            else -> 1
        }
    }

    private companion object {
        val TIME_MARK = Regex("<[^>]*>")
    }
}

/**
 * Picks the lyrics that are most likely the song as it is sung, after Mochy Music's LyricsHelper (GPL-3.0,
 * github.com/realidkroo/Mochy-Music). In order of weight:
 *
 * 1. The song's own language. A source that sends a translation or a romanization loses to one that sends the
 *    words being sung, however well the first is timed. What the song is in is read from its title and artist,
 *    then from what YouTube has for this very video, then from what most of the sources agree on.
 * 2. Lyrics with times over lyrics without.
 * 3. Times for every word over times for every line.
 * 4. The user's order.
 *
 * Mochy also scores duets and backing vocals. This app draws neither apart from the rest, so a source would win
 * for something nobody can see; both are left out.
 */
class LyricsPicker(
    title: String,
    artist: String,
    album: String? = null,
) {
    private val songScript = dominantScript(listOfNotNull(title, artist, album).joinToString(" "))

    // The title only: singers with a Vietnamese name release songs in English too.
    private val vietnamese = !songScript.isNative() && hasVietnameseLetters(title)

    /** Null when [answers] is empty. */
    fun <T> best(answers: List<LyricsAnswer<T>>): LyricsAnswer<T>? {
        if (answers.isEmpty()) return null
        val reference = referenceScript(answers)
        val chinese = isChinese(reference, answers)
        val hindi =
            reference == LyricsScript.DEVANAGARI ||
                answers.any { it.script == LyricsScript.DEVANAGARI || it.language == ROMANIZED_HINDI }
        val pool = eligible(answers, reference, chinese)
        val keys = pool.languageKeys()
        val majority = if (reference == null && !vietnamese) keys.majority(minVotes = 2) else null
        // One Korean or Japanese answer is proof enough: nobody translates into those by mistake.
        val trusted =
            pool
                .map { it.script }
                .filter { it.isNative() }
                .groupingBy { it }
                .eachCount()
                .filter { (script, count) -> count >= 2 || script == LyricsScript.KANA || script == LyricsScript.HANGUL }
                .keys

        fun languageScore(
            index: Int,
            answer: LyricsAnswer<T>,
        ): Int {
            // Hindi songs come in their own script from YouTube and in Latin letters from the others. Both are the song.
            val hindiMatch =
                hindi &&
                    (
                        answer.script == LyricsScript.DEVANAGARI ||
                            answer.language == ROMANIZED_HINDI ||
                            (answer.script == LyricsScript.LATIN && answer.language == null)
                    )
            return when {
                hindiMatch -> 3
                reference != null ->
                    when {
                        answer.script == reference -> 3
                        sameFamily(answer.script, reference) -> 2
                        answer.script == LyricsScript.UNKNOWN -> 1
                        else -> 0
                    }
                vietnamese ->
                    when {
                        answer.language == VIETNAMESE -> 3
                        answer.script == LyricsScript.UNKNOWN || (answer.script == LyricsScript.LATIN && answer.language == null) -> 1
                        else -> 0
                    }
                majority != null ->
                    when {
                        keys[index] == majority -> 3
                        answer.script == LyricsScript.UNKNOWN -> 1
                        else -> 0
                    }
                trusted.isNotEmpty() ->
                    when (answer.script) {
                        in trusted -> 2
                        LyricsScript.UNKNOWN -> 1
                        else -> 0
                    }
                answer.script.isNative() -> 0
                else -> 1
            }
        }

        return pool
            .withIndex()
            .maxWithOrNull(
                compareBy<IndexedValue<LyricsAnswer<T>>> { (index, answer) -> languageScore(index, answer) }
                    .thenBy { it.value.timing.coerceAtMost(1) }
                    .thenBy { it.value.timing }
                    // Chinese services are the strongest for Chinese songs, so there they win a tie.
                    .thenBy { chinese && it.value.sourceId in CHINESE_SOURCES }
                    .thenByDescending { it.value.order },
            )?.value
    }

    /**
     * Whether [answer] is good enough to stop asking: timed (every word of it with [everyWord]) and, as far as
     * the song's title and artist say, in the song's language.
     */
    fun settles(
        answer: LyricsAnswer<*>,
        everyWord: Boolean,
    ): Boolean = answer.timing >= (if (everyWord) 2 else 1) && fits(answer)

    /** False for lyrics that, going by the title and artist, are not in the song's language. */
    fun fits(answer: LyricsAnswer<*>): Boolean =
        when {
            songScript.isNative() ->
                answer.script == songScript ||
                    sameFamily(answer.script, songScript) ||
                    (songScript == LyricsScript.DEVANAGARI && answer.language == ROMANIZED_HINDI)
            vietnamese -> answer.script == LyricsScript.LATIN && (answer.language == null || answer.language == VIETNAMESE)
            // Songs with an English title are often sung in another language, so any script will do, except for a
            // Chinese service sending Chinese: that is what its translations look like.
            else -> !(answer.sourceId in CHINESE_SOURCES && answer.script == LyricsScript.HAN)
        }

    private fun referenceScript(answers: List<LyricsAnswer<*>>): LyricsScript? {
        val script =
            songScript.takeIf { it.isNative() }
                ?: answers.filter { it.sourceId in THIS_VIDEO_SOURCES }.map { it.script }.firstOrNull { it.isNative() }
                ?: return null
        // A name in kanji alone reads as Chinese. No Chinese source puts kana in a Chinese song.
        return if (script == LyricsScript.HAN && answers.any { it.script == LyricsScript.KANA }) LyricsScript.KANA else script
    }

    private fun isChinese(
        reference: LyricsScript?,
        answers: List<LyricsAnswer<*>>,
    ): Boolean {
        if (reference != null) return reference == LyricsScript.HAN
        if (vietnamese || answers.any { it.script == LyricsScript.KANA }) return false
        return answers.filter { it.sourceId !in CHINESE_SOURCES }.languageKeys().majority(minVotes = 1) == LyricsScript.HAN.name
    }

    /**
     * The answers to choose from. For a song that is not Chinese, a Chinese service is only heard when it times
     * every word, or when nothing else has times, and never with Chinese text while anything else is there.
     */
    private fun <T> eligible(
        answers: List<LyricsAnswer<T>>,
        reference: LyricsScript?,
        chineseSong: Boolean,
    ): List<LyricsAnswer<T>> {
        if (chineseSong) return answers
        val (chinese, main) = answers.partition { it.sourceId in CHINESE_SOURCES }
        val songLanguage =
            when {
                reference != null -> reference.name
                vietnamese -> LATIN_PREFIX + VIETNAMESE
                else -> main.languageKeys().majority(minVotes = 1)
            }
        val mainHasTimes = main.any { it.timing > 0 }
        val originals =
            chinese.filter { answer ->
                (answer.timing == 2 || (!mainHasTimes && answer.timing > 0)) &&
                    answer.script != LyricsScript.HAN &&
                    (songLanguage == null || answer.keyWithin(songLanguage) == songLanguage)
            }
        return (main + originals)
            .ifEmpty { chinese.filter { it.script != LyricsScript.HAN } }
            .ifEmpty { chinese }
    }

    /** What answers are compared by: the language where it shows, the script otherwise. */
    private fun List<LyricsAnswer<*>>.languageKeys(): List<String> {
        val keys =
            map { answer ->
                if (answer.script == LyricsScript.LATIN) answer.language?.let { LATIN_PREFIX + it } ?: LyricsScript.LATIN.name else answer.script.name
            }
        // Latin lyrics whose language did not show count as the one most of the others are in.
        val common =
            keys
                .filter { it.startsWith(LATIN_PREFIX) }
                .groupingBy { it }
                .eachCount()
                .maxByOrNull { it.value }
                ?.key ?: return keys
        return keys.map { if (it == LyricsScript.LATIN.name) common else it }
    }

    private fun LyricsAnswer<*>.keyWithin(songLanguage: String): String =
        when {
            script == LyricsScript.LATIN ->
                language?.let { LATIN_PREFIX + it }
                    ?: songLanguage.takeIf { it.startsWith(LATIN_PREFIX) || it == LyricsScript.LATIN.name }
                    ?: LyricsScript.LATIN.name
            script == LyricsScript.KANA && songLanguage == LyricsScript.HAN.name -> songLanguage
            else -> script.name
        }

    /** The key there are clearly the most of: at least [minVotes], and more than any other. */
    private fun List<String>.majority(minVotes: Int): String? {
        val ranked =
            filter { it != LyricsScript.UNKNOWN.name }
                .groupingBy { it }
                .eachCount()
                .entries
                .sortedByDescending { it.value }
        val top = ranked.firstOrNull() ?: return null
        return top.key.takeIf { top.value >= minVotes && top.value > (ranked.getOrNull(1)?.value ?: 0) }
    }

    private companion object {
        /** Found by title in catalogues made for Chinese listeners. */
        val CHINESE_SOURCES = setOf(LyricsSource.KUGOU.id, LyricsSource.NETEASE.id)

        /** Lyrics that belong to this very video rather than to a search result, so their language is the song's. */
        val THIS_VIDEO_SOURCES = setOf(LyricsSource.YOUTUBE.id, "youtube_music")
        const val LATIN_PREFIX = "latin:"

        fun LyricsScript.isNative() = this != LyricsScript.LATIN && this != LyricsScript.UNKNOWN

        /** A Japanese title can be all kanji while the lyrics have kana. */
        fun sameFamily(
            a: LyricsScript,
            b: LyricsScript,
        ): Boolean = (a == LyricsScript.HAN || a == LyricsScript.KANA) && (b == LyricsScript.HAN || b == LyricsScript.KANA)
    }
}
