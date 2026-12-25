package com.simpmusic.media_jvm.mpv

/*
 * The range arithmetic of [StreamRelay]'s chunked mode. googlevideo throttles an open-ended request
 * ("bytes=N-", which is what mpv sends) to about 140 kB/s, so a start part-way hangs; closed ranges of
 * a couple of megabytes come at full speed.
 */

// Small first, so a seek shows a picture soon; doubled up to the largest.
internal const val FIRST_CHUNK_BYTES = 256L * 1024
internal const val MAX_CHUNK_BYTES = 2L * 1024 * 1024

/** The bytes asked for; [last] is inclusive, null for "to the end". */
internal data class AskedRange(
    val first: Long,
    val last: Long?,
)

private val SINGLE_RANGE = Regex("""bytes=(\d+)-(\d*)""")
private val CONTENT_RANGE = Regex("""bytes (\d+)-(\d+)/(\d+)""")

/**
 * What a Range header asks for; no header is the whole file. Null for one the relay does not split (a
 * suffix, several ranges, nonsense), which is passed upstream as it is.
 */
internal fun askedRange(header: String?): AskedRange? {
    if (header == null) return AskedRange(0L, null)
    val match = SINGLE_RANGE.matchEntire(header.trim()) ?: return null
    val first = match.groupValues[1].toLongOrNull() ?: return null
    val last = match.groupValues[2].takeIf { it.isNotEmpty() }?.let { it.toLongOrNull() ?: return null }
    if (last != null && last < first) return null
    return AskedRange(first, last)
}

/** The upstream Range for up to [size] bytes from [from], never past [last]. */
internal fun chunkRange(
    from: Long,
    size: Long,
    last: Long?,
): String {
    val end = from + size - 1
    return "bytes=$from-${if (last != null) minOf(end, last) else end}"
}

internal fun nextChunkSize(size: Long): Long = minOf(size * 2, MAX_CHUNK_BYTES)

/** The first byte and the file's size in a Content-Range answer, or null without both. */
internal fun contentRange(header: String?): Pair<Long, Long>? {
    val match = header?.let { CONTENT_RANGE.matchEntire(it.trim()) } ?: return null
    val first = match.groupValues[1].toLongOrNull() ?: return null
    val total = match.groupValues[3].toLongOrNull() ?: return null
    return first to total
}
