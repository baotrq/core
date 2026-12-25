package com.simpmusic.media_jvm.mpv

import com.maxrave.logger.Logger
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Decodes a track to a file of raw 16-bit samples through a silent mpv handle of its own (`ao=pcm`), as
 * fast as it can be read. What the samples are (rate, channels) is up to the filter chain given.
 */
internal object MpvPcmDecoder {
    /**
     * @param filters the `af` chain the audio goes through on its way to [pcm].
     * @param lengthSeconds stops after this much of the track; null decodes all of it.
     * @param onWait runs between mpv's events, at least every quarter second.
     * @return whether the whole of it (or of [lengthSeconds]) was decoded.
     */
    suspend fun decode(
        url: String,
        pcm: File,
        filters: String,
        timeoutMs: Long,
        tag: String,
        lengthSeconds: Int? = null,
        onWait: suspend () -> Unit = {},
    ): Boolean {
        val lib = MpvLibrary.INSTANCE ?: return false
        val ctx = lib.mpv_create() ?: return false
        try {
            fun option(
                name: String,
                value: String,
            ): Boolean {
                val rc = lib.mpv_set_option_string(ctx, name, value)
                if (rc < 0) Logger.w(tag, "mpv_set_option_string($name) failed: ${lib.mpv_error_string(rc)}")
                return rc >= 0
            }
            option("terminal", "no")
            // Absent from lua-less builds, where it is off anyway.
            lib.mpv_set_option_string(ctx, "ytdl", "no")
            option("vid", "no")
            option("vo", "null")
            if (!option("ao", "pcm")) return false
            if (!option("ao-pcm-file", pcm.absolutePath)) return false
            option("ao-pcm-waveheader", "no")
            if (lengthSeconds != null) option("length", lengthSeconds.toString())
            // Same reconnect behaviour as the playing handles (see MpvPlayer.create).
            option("stream-lavf-o", "reconnect=1,reconnect_streamed=1,reconnect_delay_max=30")
            if (!option("af", filters)) return false
            if (lib.mpv_initialize(ctx) < 0) return false
            if (lib.mpv_command(ctx, arrayOf("loadfile", StreamRelay.wrap(url), null)) < 0) return false
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                currentCoroutineContext().ensureActive()
                onWait()
                val pointer = lib.mpv_wait_event(ctx, 0.25) ?: continue
                val event = MpvEvent(pointer).apply { read() }
                when (event.event_id) {
                    MpvEventId.END_FILE -> {
                        val endFile = event.data?.let { MpvEventEndFile(it).apply { read() } }
                        if (endFile?.reason == MpvEndFileReason.EOF) return true
                        Logger.w(tag, "Decoding stopped early: reason ${endFile?.reason}, ${endFile?.error?.let { lib.mpv_error_string(it) }}")
                        return false
                    }
                    MpvEventId.SHUTDOWN -> return false
                }
            }
            Logger.w(tag, "Gave up decoding after ${timeoutMs / 1000} s")
            return false
        } finally {
            // Torn down before the caller reads the file.
            lib.mpv_terminate_destroy(ctx)
        }
    }

    /** ao_pcm's output: raw 16-bit little-endian samples, no header (`ao-pcm-waveheader=no`). */
    fun read(file: File): ShortArray {
        val buffer = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return ShortArray(buffer.remaining()).also { buffer.get(it) }
    }
}
