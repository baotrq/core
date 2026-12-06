package com.maxrave.data.mediaservice.ios

import com.maxrave.domain.data.player.GenericMediaItem
import com.maxrave.domain.data.player.GenericMediaMetadata
import com.maxrave.domain.data.player.PlayerConstants
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IosQueueModelTest {
    private fun item(id: String) = GenericMediaItem(mediaId = id, uri = null, metadata = GenericMediaMetadata.EMPTY)

    private fun queueOf(
        vararg ids: String,
        index: Int = 0,
    ) = IosQueueModel(Random(1)).apply {
        ids.forEach { playlist.add(item(it)) }
        this.index = index
    }

    private fun IosQueueModel.ids() = playlist.map { it.mediaId }

    @Test
    fun nextAndPreviousWithoutShuffleOrRepeat() {
        val q = queueOf("a", "b", "c", index = 1)
        assertTrue(q.hasNext())
        assertTrue(q.hasPrevious())
        assertEquals(2, q.nextIndex())
        assertEquals(0, q.previousIndex())
        q.index = 2
        assertFalse(q.hasNext())
        assertEquals(2, q.nextIndex())
        q.index = 0
        assertFalse(q.hasPrevious())
    }

    @Test
    fun repeatAllWrapsBothWays() {
        val q = queueOf("a", "b", "c", index = 2)
        q.repeatMode = PlayerConstants.REPEAT_MODE_ALL
        assertTrue(q.hasNext())
        assertEquals(0, q.nextIndex())
        q.index = 0
        assertTrue(q.hasPrevious())
        assertEquals(2, q.previousIndex())
    }

    @Test
    fun repeatOneDoesNotChangeNext() {
        val q = queueOf("a", "b", index = 0)
        q.repeatMode = PlayerConstants.REPEAT_MODE_ONE
        assertEquals(1, q.nextIndex())
        assertTrue(q.hasNext())
    }

    @Test
    fun shuffleKeepsCurrentFirstAndCoversThePlaylist() {
        val q = queueOf("a", "b", "c", "d", "e", index = 2)
        q.setShuffle(true)
        assertEquals(2, q.shuffleOrder.first())
        assertEquals(listOf(0, 1, 2, 3, 4), q.shuffleOrder.sorted())
        assertTrue(q.shuffleOrderCovers(5))
        // The timeline is the shuffled order; the unshuffled index maps back into the playlist.
        assertEquals("c", q.timeline().first().mediaId)
        assertEquals(q.shuffleOrder[3], q.unshuffledIndex(3))
        q.setShuffle(false)
        assertEquals(listOf("a", "b", "c", "d", "e"), q.timeline().map { it.mediaId })
        assertEquals(3, q.unshuffledIndex(3))
    }

    @Test
    fun shuffledNextFollowsTheOrder() {
        val q = queueOf("a", "b", "c", "d", index = 0)
        q.setShuffle(true)
        val order = q.shuffleOrder.toList()
        assertEquals(order[1], q.nextIndex())
        q.index = order[3]
        assertFalse(q.hasNext())
        assertTrue(q.hasPrevious())
        assertEquals(order[2], q.previousIndex())
    }

    @Test
    fun appendWhileShuffledNeverLandsBeforeTheCurrentTrack() {
        val q = queueOf("a", "b", "c", index = 0)
        q.setShuffle(true)
        q.append(item("d"))
        assertTrue(q.shuffleOrderCovers(4))
        assertEquals(0, q.shuffleOrder.first())
        assertTrue(q.shuffleIndices[3] >= 1)
    }

    @Test
    fun insertingRightAfterTheCurrentTrackPlaysItNextEvenShuffled() {
        val q = queueOf("a", "b", "c", index = 0)
        q.setShuffle(true)
        assertTrue(q.insert(1, item("x")))
        assertEquals("x", q.playlist[q.nextIndex()].mediaId)
        assertFalse(q.insert(9, item("y")))
    }

    @Test
    fun insertBeforeCurrentShiftsTheIndex() {
        val q = queueOf("a", "b", "c", index = 1)
        q.insert(0, item("x"))
        assertEquals(2, q.index)
        assertEquals("b", q.current?.mediaId)
    }

    @Test
    fun removeTracksAroundTheCurrentOne() {
        val q = queueOf("a", "b", "c", "d", index = 2)
        assertEquals(RemoveEffect.BEFORE_CURRENT, q.remove(0).first)
        assertEquals(1, q.index)
        assertEquals("c", q.current?.mediaId)
        assertEquals(RemoveEffect.AFTER_CURRENT, q.remove(2).first)
        assertEquals(RemoveEffect.CURRENT, q.remove(1).first)
        assertEquals("b", q.current?.mediaId)
        assertEquals(RemoveEffect.NONE, q.remove(7).first)
    }

    @Test
    fun removingTheCurrentTrackOfTheLastSlotMovesBack() {
        val q = queueOf("a", "b", index = 1)
        q.remove(1)
        assertEquals(0, q.index)
        q.remove(0)
        assertEquals(-1, q.index)
    }

    @Test
    fun removingTheCurrentTrackShuffledHandsOverToTheNextInShuffleOrder() {
        val q = queueOf("a", "b", "c", "d", index = 0)
        q.setShuffle(true)
        val expectedNextId = q.playlist[q.shuffleOrder[1]].mediaId
        q.remove(q.index)
        assertEquals(expectedNextId, q.current?.mediaId)
        assertTrue(q.shuffleOrderCovers(3))
    }

    @Test
    fun removeRangeOnlyBelowTheCurrentTrackAndNotShuffled() {
        val q = queueOf("a", "b", "c", "d", "e", index = 3)
        assertNull(q.removeRange(2, 4))
        assertNull(q.removeRange(2, 2))
        val removed = q.removeRange(0, 2)
        assertEquals(listOf("a", "b"), removed?.map { it.mediaId })
        assertEquals(1, q.index)
        assertEquals("d", q.current?.mediaId)
        q.setShuffle(true)
        assertNull(q.removeRange(0, 1))
    }

    @Test
    fun moveKeepsTheCurrentTrackCurrent() {
        val q = queueOf("a", "b", "c", "d", index = 1)
        q.move(0, 3)
        assertEquals(listOf("b", "c", "d", "a"), q.ids())
        assertEquals("b", q.current?.mediaId)
        q.move(3, 0)
        assertEquals("b", q.current?.mediaId)
        q.move(1, 1)
        q.move(1, 2)
        assertEquals("b", q.current?.mediaId)
        assertFalse(q.move(0, 9))
    }

    @Test
    fun moveShuffledReordersOnlyThePlayOrder() {
        val q = queueOf("a", "b", "c", "d", index = 0)
        q.setShuffle(true)
        val playlistBefore = q.ids()
        val movedId = q.playlist[q.shuffleOrder[3]].mediaId
        assertTrue(q.moveShuffled(3, 1))
        assertEquals(playlistBefore, q.ids())
        assertEquals(movedId, q.timeline()[1].mediaId)
        assertEquals(movedId, q.playlist[q.nextIndex()].mediaId)
        q.setShuffle(false)
        assertFalse(q.moveShuffled(0, 1))
    }

    @Test
    fun replaceAndClear() {
        val q = queueOf("a", "b", index = 0)
        assertTrue(q.replace(1, item("z")))
        assertFalse(q.replace(5, item("z")))
        assertEquals(listOf("a", "z"), q.ids())
        q.clear()
        assertEquals(-1, q.index)
        assertEquals(0, q.size)
        q.append(item("n"))
        assertEquals(0, q.index)
    }
}
