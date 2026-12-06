package com.maxrave.data.mediaservice.ios

import com.maxrave.kotlinytmusicscraper.extractor.sameFile
import com.maxrave.kotlinytmusicscraper.extractor.secondHost

/** googlevideo throttles larger ranges, so audio is fetched one megabyte at a time. */
internal const val RANGE_CHUNK_BYTES = 1_048_576L

/**
 * The next range to fetch, as an inclusive `start..end`, for a request that still needs bytes
 * `[position, endExclusive)` of a file [total] bytes long; null when nothing is left. The range is at most
 * [chunk] bytes and never runs past [endExclusive] or the end of the file.
 */
internal fun nextRange(
    position: Long,
    endExclusive: Long,
    total: Long,
    chunk: Long = RANGE_CHUNK_BYTES,
): LongRange? {
    val limit = minOf(endExclusive, total)
    if (position < 0 || position >= limit) return null
    return position..(minOf(position + chunk, limit) - 1)
}

/**
 * Where a data request ends (exclusive): [offset] + [length], or the end of the file when the request wants
 * everything ([toEnd]); never past [total].
 */
internal fun requestEnd(
    offset: Long,
    length: Long,
    toEnd: Boolean,
    total: Long,
): Long = if (toEnd) total else minOf(offset + length, total)

/** What a failed fetch should do next. */
internal sealed interface RetryAction {
    /** Try again with [url] after [delayMs]. */
    data class Retry(
        val url: String,
        val delayMs: Long,
    ) : RetryAction

    /** Give up on this request. */
    data object Fail : RetryAction
}

/**
 * The retry decisions of one loading request, with no I/O and no clock (time is the sum of the delays it
 * hands out), so they can be tested.
 *
 * A 403 or 410 means the URL expired: continue only on a fresh URL that is the same FILE (itag, clen and lmt
 * match), because the bytes already handed to the player belong to that file. A connection error first tries
 * the URL's second host once, then retries the same URL with a doubling delay (0.5 s up to 8 s) until
 * [BUDGET_MS] of waiting has been spent.
 */
internal class LoaderRetry(
    initialUrl: String,
    private val budgetMs: Long = BUDGET_MS,
    private val maxRefreshes: Int = MAX_REFRESHES,
) {
    var url: String = initialUrl
        private set

    private var secondHostTried = false
    private var failures = 0
    private var waitedMs = 0L
    private var refreshes = 0

    fun onForbidden(freshUrl: String?): RetryAction {
        if (freshUrl == null || refreshes >= maxRefreshes) return RetryAction.Fail
        refreshes++
        if (!sameFile(url, freshUrl)) return RetryAction.Fail
        url = freshUrl
        secondHostTried = false
        return RetryAction.Retry(url, 0)
    }

    fun onNetworkError(): RetryAction {
        if (!secondHostTried) {
            secondHostTried = true
            val second = secondHost(url)
            if (second != null) {
                url = second
                return RetryAction.Retry(url, 0)
            }
        }
        val delay = backoffMs(failures)
        if (waitedMs + delay > budgetMs) return RetryAction.Fail
        failures++
        waitedMs += delay
        return RetryAction.Retry(url, delay)
    }

    /** A fetch worked: the connection is back, so the next drop gets a full budget. */
    fun onSuccess() {
        failures = 0
        waitedMs = 0L
    }

    companion object {
        const val BUDGET_MS = 30_000L
        const val MAX_REFRESHES = 3

        /** 0.5 s, 1 s, 2 s, 4 s, then 8 s for every later failure. */
        fun backoffMs(failure: Int): Long = minOf(500L shl failure.coerceIn(0, 10), 8_000L)
    }
}
