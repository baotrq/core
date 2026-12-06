package com.maxrave.data.mediaservice.ios

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IosLoaderPolicyTest {
    private val mb = RANGE_CHUNK_BYTES

    @Test
    fun rangesAreOneMegabyteAndInclusive() {
        assertEquals(0L..(mb - 1), nextRange(0, 10 * mb, 10 * mb))
        assertEquals(mb..(2 * mb - 1), nextRange(mb, 10 * mb, 10 * mb))
    }

    @Test
    fun rangesStopAtTheRequestEndAndTheFileEnd() {
        assertEquals(0L..1L, nextRange(0, 2, 10 * mb))
        assertEquals(100L..199L, nextRange(100, 200, 10 * mb))
        // The last chunk is clamped to the file, whatever the request asked for.
        assertEquals((10 * mb - 5)..(10 * mb - 1), nextRange(10 * mb - 5, 20 * mb, 10 * mb))
        assertNull(nextRange(10 * mb, 20 * mb, 10 * mb))
        assertNull(nextRange(200, 200, 10 * mb))
        assertNull(nextRange(-1, 200, 10 * mb))
    }

    @Test
    fun requestEndHonoursToEndOfResource() {
        assertEquals(600L, requestEnd(500, 100, toEnd = false, total = 1000))
        assertEquals(1000L, requestEnd(500, 9999, toEnd = false, total = 1000))
        assertEquals(1000L, requestEnd(0, 2, toEnd = true, total = 1000))
    }

    @Test
    fun backoffDoublesFromHalfASecondToEight() {
        assertEquals(listOf(500L, 1000L, 2000L, 4000L, 8000L, 8000L), (0..5).map { LoaderRetry.backoffMs(it) })
    }

    private val base = "https://rr1---sn-aaa.googlevideo.com/videoplayback?itag=140&clen=3000000&lmt=1700000&mn=sn-aaa,sn-bbb&fvip=3&expire=1"

    @Test
    fun connectionErrorsTrySecondHostThenBackOffThenGiveUp() {
        val retry = LoaderRetry(base)
        val first = assertIs<RetryAction.Retry>(retry.onNetworkError())
        assertTrue(first.url.startsWith("https://rr3---sn-bbb.googlevideo.com/"))
        assertEquals(0L, first.delayMs)
        // Same URL from here on, with 0.5, 1, 2, 4, 8, 8 s: 23.5 s of waiting, then 8 more would pass 30 s.
        val delays = mutableListOf<Long>()
        while (true) {
            val action = retry.onNetworkError()
            if (action is RetryAction.Retry) delays += action.delayMs else break
        }
        assertEquals(listOf(500L, 1000L, 2000L, 4000L, 8000L, 8000L), delays)
    }

    @Test
    fun aWorkingFetchGivesTheNextDropAFullBudget() {
        val retry = LoaderRetry("https://example.com/a?itag=140")
        repeat(3) { retry.onNetworkError() }
        retry.onSuccess()
        assertEquals(500L, (retry.onNetworkError() as RetryAction.Retry).delayMs)
    }

    @Test
    fun forbiddenContinuesOnlyOnTheSameFile() {
        val sameFileNewSignature = base.replace("expire=1", "expire=2&sig=x")
        val retry = LoaderRetry(base)
        val action = assertIs<RetryAction.Retry>(retry.onForbidden(sameFileNewSignature))
        assertEquals(sameFileNewSignature, action.url)
        assertEquals(sameFileNewSignature, retry.url)
    }

    @Test
    fun forbiddenFailsOnADifferentFileOrNothing() {
        assertEquals(RetryAction.Fail, LoaderRetry(base).onForbidden(base.replace("lmt=1700000", "lmt=1800000")))
        assertEquals(RetryAction.Fail, LoaderRetry(base).onForbidden(base.replace("clen=3000000", "clen=3000001")))
        assertEquals(RetryAction.Fail, LoaderRetry(base).onForbidden(base.replace("itag=140", "itag=141")))
        assertEquals(RetryAction.Fail, LoaderRetry(base).onForbidden(null))
        // A URL naming no itag is never "the same file".
        assertEquals(RetryAction.Fail, LoaderRetry("https://example.com/a").onForbidden("https://example.com/a"))
    }

    @Test
    fun refreshesAreCapped() {
        val retry = LoaderRetry(base)
        repeat(LoaderRetry.MAX_REFRESHES) { assertIs<RetryAction.Retry>(retry.onForbidden(base)) }
        assertEquals(RetryAction.Fail, retry.onForbidden(base))
    }
}
