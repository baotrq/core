package org.simpmusic.lyrics.parser

import com.maxrave.domain.data.model.metadata.LyricsCredit
import org.simpmusic.lyrics.domain.Lyrics
import org.simpmusic.lyrics.models.response.UnisonResponse
import org.simpmusic.lyrics.models.response.YouLyPlusResponse

/** Null when it has none. Backing vocals stay in their line, in the brackets it puts around them. */
internal fun YouLyPlusResponse.toLyrics(): Lyrics? {
    val sung = lyrics.filter { it.text.isNotBlank() }
    if (sung.isEmpty()) return null
    val syncType =
        when (type) {
            "Word" -> "RICH_SYNCED"
            "Line" -> "LINE_SYNCED"
            else -> "UNSYNCED"
        }
    return Lyrics(
        lyrics =
            Lyrics.LyricsX(
                lines =
                    sung.map { line ->
                        val words =
                            if (syncType == "RICH_SYNCED") {
                                line.syllabus.map { TimedPiece(it.time.toLong(), it.text) }.toRichSyncWords()
                            } else {
                                ""
                            }
                        Lyrics.LyricsX.Line(
                            startTimeMs = line.time.toLong().toString(),
                            endTimeMs = (line.time + line.duration).toLong().toString(),
                            syllables = emptyList(),
                            // A line sung without word times keeps one for the whole line.
                            words = words.ifEmpty { if (syncType == "RICH_SYNCED") "<${formatMsToLrc(line.time.toLong())}>${line.text.trim()}" else line.text.trim() },
                        )
                    },
                syncType = syncType,
            ),
    )
}

/** Null when it has none, or only a copy taken down by its moderators. */
internal fun UnisonResponse.Copy.toLyrics(): Lyrics? {
    val text = lyrics?.takeIf { it.isNotBlank() && !hidden } ?: return null
    val parsed =
        when (format) {
            "ttml" -> parseTtmlLyrics(text)
            "lrc" -> if (WORD_TIME.containsMatchIn(text)) parseRichSyncLyrics(text) else parseSyncedLyrics(text)
            else -> parseUnsyncedLyrics(text)
        }
    return parsed.copy(id = id?.toString(), credit = credit())
}

/** Its terms ask for both names, each linked to its own page. */
private fun UnisonResponse.Copy.credit(): LyricsCredit =
    LyricsCredit(
        songUrl = if (videoId.isNullOrEmpty()) UNISON_SITE else "$UNISON_SITE/song/$videoId",
        submitter = submitter?.displayName?.takeIf { it.isNotBlank() },
        submitterUrl = submitter?.keyId?.takeIf { it.isNotBlank() }?.let { "$UNISON_SITE/curator/$it" },
    )

private const val UNISON_SITE = "https://unison.betterlyrics.org"
private val WORD_TIME = Regex("""<\d{1,2}:\d{2}\.\d{2,3}>""")
