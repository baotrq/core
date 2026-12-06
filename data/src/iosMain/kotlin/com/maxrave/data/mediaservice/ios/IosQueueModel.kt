package com.maxrave.data.mediaservice.ios

import com.maxrave.domain.data.player.GenericMediaItem
import com.maxrave.domain.data.player.PlayerConstants
import kotlin.random.Random

/** What removing one track did to the current position. */
internal enum class RemoveEffect {
    /** The removed track was before the current one: the index moved down by one. */
    BEFORE_CURRENT,

    /** The removed track was the current one: [IosQueueModel.index] now names the track that takes over (or -1). */
    CURRENT,

    /** The removed track was after the current one. */
    AFTER_CURRENT,

    /** Nothing was removed. */
    NONE,
}

/**
 * The playlist, the current position, shuffle and repeat of the iOS player, with no AVFoundation in it.
 *
 * It follows MpvPlayerAdapter's model on purpose, because the shared player handler is written against
 * those semantics: `index` is a position in the UNSHUFFLED [playlist]; while shuffle is on, [shuffleOrder]
 * lists playlist indices in play order and [shuffleIndices] is its inverse; [timeline] is what the queue UI
 * shows (the shuffled order while shuffle is on). Not thread-safe: the adapter touches it from the main
 * thread only.
 */
internal class IosQueueModel(
    private val random: Random = Random.Default,
) {
    val playlist = mutableListOf<GenericMediaItem>()
    var index = -1
    var shuffleEnabled = false
    var repeatMode = PlayerConstants.REPEAT_MODE_OFF

    val shuffleOrder = mutableListOf<Int>()
    val shuffleIndices = mutableListOf<Int>()

    /** Tracks that must keep the slot they were given in the shuffled order (Play next). */
    private val pinnedNextItems = mutableSetOf<GenericMediaItem>()

    val size: Int get() = playlist.size
    val current: GenericMediaItem? get() = playlist.getOrNull(index)

    // ----- shuffle -----

    fun createShuffleOrder() {
        pinnedNextItems.clear()
        if (playlist.isEmpty()) {
            shuffleIndices.clear()
            shuffleOrder.clear()
            return
        }
        val indices = playlist.indices.toMutableList()
        if (index in indices) indices.removeAt(index)
        indices.shuffle(random)
        if (index in playlist.indices) indices.add(0, index)
        shuffleOrder.clear()
        shuffleOrder.addAll(indices)
        rebuildShuffleIndices()
    }

    fun clearShuffleOrder() {
        shuffleIndices.clear()
        shuffleOrder.clear()
        pinnedNextItems.clear()
    }

    private fun insertIntoShuffleOrder(
        insertedOriginalIndex: Int,
        afterShufflePos: Int,
    ) {
        if (playlist.isEmpty() || insertedOriginalIndex !in playlist.indices) return
        for (i in shuffleOrder.indices) {
            if (shuffleOrder[i] >= insertedOriginalIndex) shuffleOrder[i]++
        }
        val insertPos = (afterShufflePos + 1).coerceIn(0, shuffleOrder.size)
        shuffleOrder.add(insertPos, insertedOriginalIndex)
        rebuildShuffleIndices()
    }

    private fun insertAppendedIntoShuffleOrder() {
        val appendedIndex = playlist.lastIndex
        if (!shuffleOrderCovers(appendedIndex)) {
            createShuffleOrder()
            return
        }
        val orderSize = shuffleOrder.size
        val currentShufflePos = (shuffleIndices.getOrNull(index) ?: -1).coerceIn(-1, orderSize - 1)
        var firstOpenPos = currentShufflePos + 1
        while (firstOpenPos < orderSize) {
            val item = shuffleOrder.getOrNull(firstOpenPos)?.let { playlist.getOrNull(it) } ?: break
            if (item !in pinnedNextItems) break
            firstOpenPos++
        }
        insertIntoShuffleOrder(appendedIndex, random.nextInt(firstOpenPos, orderSize + 1) - 1)
    }

    /** Whether [shuffleOrder] is a permutation of the playlist indices `0 until size`. */
    fun shuffleOrderCovers(size: Int): Boolean {
        if (shuffleOrder.size != size || shuffleIndices.size != size) return false
        val seen = BooleanArray(size)
        for (i in 0 until size) {
            val entry = shuffleOrder.getOrNull(i) ?: return false
            if (entry !in 0 until size || seen[entry]) return false
            seen[entry] = true
        }
        return true
    }

    private fun removeFromShuffleOrder(removedOriginalIndex: Int) {
        shuffleOrder.remove(removedOriginalIndex)
        for (i in shuffleOrder.indices) {
            if (shuffleOrder[i] > removedOriginalIndex) shuffleOrder[i]--
        }
        rebuildShuffleIndices()
    }

    private fun rebuildShuffleIndices() {
        shuffleIndices.clear()
        shuffleIndices.addAll(List(playlist.size) { 0 })
        shuffleOrder.forEachIndexed { shuffledPos, originalIndex ->
            if (originalIndex in shuffleIndices.indices) shuffleIndices[originalIndex] = shuffledPos
        }
    }

    /** The current track has had its turn: still pinned, it would hold every later append back. */
    fun unpinCurrent() {
        current?.let { pinnedNextItems.remove(it) }
    }

    fun setShuffle(enabled: Boolean) {
        shuffleEnabled = enabled
        if (enabled) createShuffleOrder() else clearShuffleOrder()
    }

    /** The queue as the UI shows it: the shuffled order while shuffle is on. */
    fun timeline(): List<GenericMediaItem> =
        if (!shuffleEnabled || shuffleOrder.isEmpty()) {
            playlist.toList()
        } else {
            shuffleOrder.mapNotNull { playlist.getOrNull(it) }
        }

    fun unshuffledIndex(shuffledIndex: Int): Int = if (shuffleEnabled) shuffleOrder.getOrNull(shuffledIndex) ?: -1 else shuffledIndex

    // ----- navigation -----

    fun hasNext(): Boolean =
        when (repeatMode) {
            PlayerConstants.REPEAT_MODE_ALL -> true
            else ->
                if (shuffleEnabled && shuffleOrder.isNotEmpty()) {
                    val pos = shuffleIndices.getOrNull(index) ?: -1
                    pos >= 0 && pos < shuffleOrder.lastIndex
                } else {
                    index < playlist.size - 1
                }
        }

    fun hasPrevious(): Boolean =
        when (repeatMode) {
            PlayerConstants.REPEAT_MODE_ALL -> true
            else ->
                if (shuffleEnabled && shuffleOrder.isNotEmpty()) {
                    (shuffleIndices.getOrNull(index) ?: -1) > 0
                } else {
                    index > 0
                }
        }

    /** The index Next plays after [from]; [from] itself when nothing follows it. */
    fun nextIndex(from: Int = index): Int =
        when (repeatMode) {
            PlayerConstants.REPEAT_MODE_ALL -> {
                if (shuffleEnabled && shuffleOrder.isNotEmpty()) {
                    val pos = shuffleIndices.getOrNull(from) ?: 0
                    shuffleOrder.getOrNull((pos + 1) % shuffleOrder.size) ?: from
                } else if (from < playlist.size - 1) {
                    from + 1
                } else {
                    0
                }
            }
            else -> {
                if (shuffleEnabled && shuffleOrder.isNotEmpty()) {
                    val next = (shuffleIndices.getOrNull(from) ?: 0) + 1
                    if (next < shuffleOrder.size) shuffleOrder.getOrNull(next) ?: from else from
                } else {
                    (from + 1).coerceAtMost(playlist.size - 1)
                }
            }
        }

    fun previousIndex(): Int =
        when (repeatMode) {
            PlayerConstants.REPEAT_MODE_ALL -> {
                if (shuffleEnabled && shuffleOrder.isNotEmpty()) {
                    val pos = shuffleIndices.getOrNull(index) ?: 0
                    val prev = if (pos > 0) pos - 1 else shuffleOrder.size - 1
                    shuffleOrder.getOrNull(prev) ?: index
                } else if (index > 0) {
                    index - 1
                } else {
                    playlist.size - 1
                }
            }
            else -> {
                if (shuffleEnabled && shuffleOrder.isNotEmpty()) {
                    val prev = (shuffleIndices.getOrNull(index) ?: 0) - 1
                    if (prev >= 0) shuffleOrder.getOrNull(prev) ?: index else index
                } else {
                    (index - 1).coerceAtLeast(0)
                }
            }
        }

    // ----- editing -----

    /** An empty playlist that gains an item points at it, as ExoPlayer's own does. */
    private fun pointAtFirstItemIfUnset() {
        if (index < 0 && playlist.isNotEmpty()) index = 0
    }

    fun setSingle(item: GenericMediaItem) {
        playlist.clear()
        playlist.add(item)
        index = 0
        if (shuffleEnabled) createShuffleOrder()
    }

    fun append(item: GenericMediaItem) {
        playlist.add(item)
        pointAtFirstItemIfUnset()
        if (shuffleEnabled) insertAppendedIntoShuffleOrder()
    }

    /** Inserts at [at]; false (and nothing done) when [at] is outside `0..size`. */
    fun insert(
        at: Int,
        item: GenericMediaItem,
    ): Boolean {
        if (at !in 0..playlist.size) return false
        val indexBefore = index
        playlist.add(at, item)
        if (at <= index) index++
        pointAtFirstItemIfUnset()
        if (shuffleEnabled) {
            if (indexBefore >= 0 && at == indexBefore + 1) {
                insertIntoShuffleOrder(at, shuffleIndices.getOrNull(indexBefore) ?: 0)
                pinnedNextItems.add(item)
            } else {
                createShuffleOrder()
            }
        }
        return true
    }

    fun remove(at: Int): Pair<RemoveEffect, GenericMediaItem?> {
        if (at !in playlist.indices) return RemoveEffect.NONE to null
        val shuffledPos = if (shuffleEnabled) shuffleIndices.getOrNull(at) ?: -1 else -1
        val track = playlist.removeAt(at)
        if (shuffleEnabled) removeFromShuffleOrder(at)
        pinnedNextItems.remove(track)
        val effect =
            when {
                at < index -> {
                    index--
                    RemoveEffect.BEFORE_CURRENT
                }
                at == index -> {
                    if (shuffleEnabled && shuffleOrder.isNotEmpty()) {
                        // The track after it in the shuffled order takes over: the removal shifted it into this slot.
                        index = shuffleOrder[shuffledPos.coerceIn(0, shuffleOrder.lastIndex)]
                    } else if (index >= playlist.size) {
                        index = playlist.size - 1
                    }
                    RemoveEffect.CURRENT
                }
                else -> RemoveEffect.AFTER_CURRENT
            }
        return effect to track
    }

    /**
     * Drops `[from, to)` of already played tracks. Refused (null) unless the range lies strictly below the
     * current track and shuffle is off: with shuffle on the tracks before the current one in the unshuffled
     * list are not the played ones.
     */
    fun removeRange(
        from: Int,
        to: Int,
    ): List<GenericMediaItem>? {
        val refused = from < 0 || to <= from || to > playlist.size || to > index || shuffleEnabled
        if (refused) return null
        val removed = playlist.subList(from, to).toList()
        playlist.subList(from, to).clear()
        index -= removed.size
        return removed
    }

    fun move(
        from: Int,
        to: Int,
    ): Boolean {
        if (from !in playlist.indices || to !in playlist.indices) return false
        val item = playlist.removeAt(from)
        playlist.add(to, item)
        index =
            when {
                index == from -> to
                from < index && to >= index -> index - 1
                from > index && to <= index -> index + 1
                else -> index
            }
        if (shuffleEnabled) createShuffleOrder()
        return true
    }

    fun moveShuffled(
        from: Int,
        to: Int,
    ): Boolean {
        if (!shuffleEnabled) return false
        if (from !in shuffleOrder.indices || to !in shuffleOrder.indices) return false
        shuffleOrder.add(to, shuffleOrder.removeAt(from))
        rebuildShuffleIndices()
        playlist.getOrNull(shuffleOrder[to])?.let { moved ->
            if (to == (shuffleIndices.getOrNull(index) ?: -1) + 1) pinnedNextItems.add(moved) else pinnedNextItems.remove(moved)
        }
        return true
    }

    fun clear() {
        playlist.clear()
        index = -1
        clearShuffleOrder()
    }

    fun replace(
        at: Int,
        item: GenericMediaItem,
    ): Boolean {
        if (at !in playlist.indices) return false
        playlist[at] = item
        if (shuffleEnabled) createShuffleOrder()
        return true
    }
}
