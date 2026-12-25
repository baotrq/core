package com.maxrave.media3.musicvideo

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.maxrave.domain.mediaservice.musicvideo.AudioPrints
import com.maxrave.domain.repository.StreamRepository
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.runBlocking
import java.nio.ByteOrder

/** A recording, or the start of one, mono at [AudioPrints.SampleRate]. */
internal class Recording(
    val pcm: ShortArray,
    val originMs: Long,
)

private const val TIMEOUT_US = 10_000L

/** Decodes the first [seconds] of [id] through the player's own data source, so bytes already cached are not fetched again. */
@OptIn(UnstableApi::class)
internal suspend fun decodeRecording(
    factory: DataSource.Factory,
    id: String,
    streamRepository: StreamRepository,
    seconds: Int,
): Recording? {
    val limitUs = seconds * 1_000_000L
    val source = StreamSource(factory, id) { runBlocking { streamRepository.getNewFormat(id).firstOrNull()?.contentLength } }
    val extractor = MediaExtractor()
    var codec: MediaCodec? = null
    try {
        extractor.setDataSource(source)
        val track =
            (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME) ?: return null)
        codec = decoder
        decoder.configure(format, null, null, 0)
        decoder.start()
        var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var isFloat = false
        var originUs: Long? = null
        val mono = MonoDownsampler((seconds + 5) * AudioPrints.SampleRate)
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        while (true) {
            currentCoroutineContext().ensureActive()
            while (!inputDone) {
                val slot = decoder.dequeueInputBuffer(0L)
                if (slot < 0) break
                val size = decoder.getInputBuffer(slot)?.let { extractor.readSampleData(it, 0) } ?: -1
                if (size < 0 || extractor.sampleTime > limitUs) {
                    decoder.queueInputBuffer(slot, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputDone = true
                } else {
                    decoder.queueInputBuffer(slot, 0, size, extractor.sampleTime, 0)
                    extractor.advance()
                }
            }
            val slot = decoder.dequeueOutputBuffer(info, TIMEOUT_US)
            if (slot == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val out = decoder.outputFormat
                rate = out.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                channels = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                isFloat = out.containsKey(MediaFormat.KEY_PCM_ENCODING) && out.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
            } else if (slot >= 0) {
                val output = decoder.getOutputBuffer(slot)
                if (output != null && info.size > 0) {
                    if (originUs == null) originUs = info.presentationTimeUs
                    output.position(info.offset)
                    output.limit(info.offset + info.size)
                    output.order(ByteOrder.nativeOrder())
                    repeat(info.size / (if (isFloat) 4 else 2) / channels) {
                        var sum = 0f
                        repeat(channels) { sum += if (isFloat) output.float else output.short / 32_768f }
                        mono.add(sum / channels, rate)
                    }
                }
                decoder.releaseOutputBuffer(slot, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        }
        return Recording(mono.finish(), (originUs ?: 0L) / 1000)
    } finally {
        codec?.runCatching { stop() }
        codec?.release()
        extractor.release()
        source.close()
    }
}

/** Every frame goes to the output sample its moment falls in; their mean is that sample. */
private class MonoDownsampler(
    capacity: Int,
) {
    private val pcm = ShortArray(capacity)
    private var frames = 0L
    private var at = 0
    private var sum = 0f
    private var count = 0

    fun add(
        sample: Float,
        rate: Int,
    ) {
        val index = (frames++ * AudioPrints.SampleRate / rate).toInt()
        if (index != at) {
            write()
            at = index
        }
        sum += sample
        count++
    }

    fun finish(): ShortArray {
        write()
        return pcm.copyOf((at + 1).coerceAtMost(pcm.size))
    }

    private fun write() {
        if (count > 0 && at < pcm.size) pcm[at] = (sum / count * 32_767f).toInt().coerceIn(-32_768, 32_767).toShort()
        sum = 0f
        count = 0
    }
}

/**
 * What MediaExtractor reads a stream through. The player's source hands a stream over in chunks, so the end
 * of one is not the end of the file; [lengthOf] says where that is.
 */
@OptIn(UnstableApi::class)
private class StreamSource(
    private val factory: DataSource.Factory,
    private val id: String,
    private val lengthOf: () -> Long?,
) : MediaDataSource() {
    private var source: DataSource? = null
    private var position = 0L
    private var length: Long? = null

    override fun readAt(
        offset: Long,
        buffer: ByteArray,
        bufferOffset: Int,
        size: Int,
    ): Int {
        if (size == 0) return 0
        if (source == null || offset != position) open(offset)
        if (length?.let { offset >= it } == true) return -1
        var total = 0
        var emptyOpens = 0
        while (total < size) {
            val read = source!!.read(buffer, bufferOffset + total, size - total)
            if (read != C.RESULT_END_OF_INPUT) {
                emptyOpens = 0
                total += read
                position += read
                continue
            }
            // With no length known, two opens with nothing in them are the end.
            if (length?.let { position >= it } == true || emptyOpens++ > 0) break
            open(position)
        }
        return if (total == 0) -1 else total
    }

    override fun getSize(): Long {
        if (source == null) open(0L)
        return length ?: -1L
    }

    override fun close() {
        source?.close()
        source = null
    }

    private fun open(offset: Long) {
        close()
        if (length?.let { offset >= it } == true) {
            position = offset
            return
        }
        val next = factory.createDataSource()
        next.open(DataSpec.Builder().setUri(id.toUri()).setKey(id).setPosition(offset).build())
        source = next
        position = offset
        // Opening is what stores the stream's format, and with it its length.
        if (length == null) length = lengthOf()?.takeIf { it > 0 }
    }
}
