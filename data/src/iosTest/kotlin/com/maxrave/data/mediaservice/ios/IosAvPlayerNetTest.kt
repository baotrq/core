package com.maxrave.data.mediaservice.ios

import com.maxrave.domain.data.player.GenericMediaItem
import com.maxrave.domain.data.player.GenericMediaMetadata
import com.maxrave.domain.data.player.PlayerError
import com.maxrave.domain.mediaservice.player.MediaPlayerListener
import com.maxrave.kotlinytmusicscraper.extractor.Extractor
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.Foundation.NSDate
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.NSRunLoop
import platform.Foundation.runUntilDate
import platform.posix.getenv
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/**
 * Drives the real [IosAvPlayerAdapter] against YouTube: two songs, a seek to 20 s before the end of the first,
 * and the hand-over to the second. A no-op unless SIMPMUSIC_NET_TEST is set (run with
 * `SIMCTL_CHILD_SIMPMUSIC_NET_TEST=1`). The test thread is the main thread, so waiting pumps the run loop:
 * the adapter lives on Dispatchers.Main.
 */
@OptIn(ExperimentalForeignApi::class)
class IosAvPlayerNetTest {
    private val clock = TimeSource.Monotonic.markNow()
    private val timeline = mutableListOf<String>()

    private fun note(text: String) {
        val line = "[NETTEST +${clock.elapsedNow().inWholeMilliseconds}ms] $text"
        timeline += line
        println(line)
    }

    private fun item(id: String) = GenericMediaItem(mediaId = id, uri = null, metadata = GenericMediaMetadata.EMPTY)

    private fun pumpUntil(
        timeoutMs: Long,
        what: String,
        condition: () -> Boolean,
    ) {
        val start = TimeSource.Monotonic.markNow()
        while (!condition()) {
            if (start.elapsedNow().inWholeMilliseconds > timeoutMs) throw AssertionError("Timed out after ${timeoutMs}ms waiting for $what")
            NSRunLoop.currentRunLoop.runUntilDate(NSDate.dateWithTimeIntervalSinceNow(0.05))
        }
    }

    private val resolver =
        object : IosStreamResolver {
            private val extractor = Extractor().also { it.init() }

            private suspend fun extract(videoId: String): String? =
                withContext(Dispatchers.Default) { extractor.newPipePlayer(videoId).firstOrNull()?.second }

            override suspend fun resolve(mediaItem: GenericMediaItem): ResolvedStream? =
                extract(mediaItem.mediaId)?.let { ResolvedStream(it, isLive = false) }

            override suspend fun fresh(videoId: String): String? {
                note("refresh requested for $videoId")
                return extract(videoId)
            }

            override suspend fun invalidate(videoId: String) = Unit
        }

    @Test
    fun twoSongsPlayAndHandOver() {
        if (getenv("SIMPMUSIC_NET_TEST") == null) return
        val first = "fJ9rUzIMcZQ"
        val second = "kJQP7kiw5Fk"
        val adapter = IosAvPlayerAdapter(resolver)
        val transitions = mutableListOf<String>()
        var error: PlayerError? = null
        adapter.addListener(
            object : MediaPlayerListener {
                override fun onMediaItemTransition(
                    mediaItem: GenericMediaItem?,
                    reason: Int,
                ) {
                    transitions += mediaItem?.mediaId.orEmpty()
                    note("transition -> ${mediaItem?.mediaId} (reason $reason)")
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) = note("isPlaying=$isPlaying")

                override fun onPlayerError(error: PlayerError) {
                    note("PLAYER ERROR ${error.errorCodeName}")
                }
            },
        )
        try {
            adapter.addMediaItem(item(first))
            adapter.addMediaItem(item(second))
            adapter.playWhenReady = true
            adapter.prepare()
            note("started")

            pumpUntil(60_000, "first audio") { adapter.isPlaying && adapter.currentPosition > 1_500 }
            note("first audio: position=${adapter.currentPosition}ms duration=${adapter.duration}ms")
            assertTrue(adapter.duration > 60_000, "duration read from the file")

            val start = adapter.currentPosition
            pumpUntil(60_000, "20 s of playback") { adapter.currentPosition >= start + 20_000 }
            note("played 20 s: position=${adapter.currentPosition}ms buffered=${adapter.bufferedPosition}ms")

            val seekTo = adapter.duration - 20_000
            adapter.seekTo(seekTo)
            note("seek to ${seekTo}ms")
            pumpUntil(30_000, "position after the seek") { adapter.currentPosition >= seekTo }
            pumpUntil(25_000, "next item prepared") { adapter.preparedNextId == second }
            note("next item prepared (current position ${adapter.currentPosition}ms)")

            pumpUntil(60_000, "transition to the second song") { adapter.currentMediaItemIndex == 1 }
            note("transition seen, index=1")
            pumpUntil(40_000, "second song playing") { adapter.isPlaying && adapter.currentPosition > 2_000 }
            note("second song playing: position=${adapter.currentPosition}ms duration=${adapter.duration}ms")
            assertEquals(second, adapter.currentMediaItem?.mediaId)
            assertTrue(error == null)
        } finally {
            adapter.release()
        }
    }
}
