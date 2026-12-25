package com.maxrave.media3.ui

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.PixelCopy
import android.view.Surface
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.media3.common.Player
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

// Taller than the picture's shape, so black bars baked into it can be told to about a hundredth.
private const val FRAME_WIDTH = 96
private const val FRAME_HEIGHT = 108

/** From one read to the next while the video moves, and while waiting for its first picture. */
private const val READ_EVERY_MS = 300L
private const val FIRST_READ_EVERY_MS = 100L

/**
 * Hands [onFrame] a small copy of the picture [player] is showing (ARGB pixels, width, height), a few
 * times a second while the video moves. Always the whole picture, however much of it the
 * view crops away.
 *
 * The copy is made by the GPU (PixelCopy) on a thread of its own: the UI thread never waits for it. It
 * reads the video's own surface, whether that is a SurfaceView or a TextureView.
 */
@Composable
internal fun SampleVideoFrames(
    player: Player,
    lifecycle: Lifecycle,
    onFrame: (pixels: IntArray, width: Int, height: Int) -> Unit,
) {
    val host = LocalView.current
    val latestOnFrame by rememberUpdatedState(onFrame)
    LaunchedEffect(player, host, lifecycle) {
        val thread = HandlerThread("VideoFrames").apply { start() }
        val handler = Handler(thread.looper)
        val bitmap = Bitmap.createBitmap(FRAME_WIDTH, FRAME_HEIGHT, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(FRAME_WIDTH * FRAME_HEIGHT)
        var view: View? = null
        var texture: SurfaceTexture? = null
        var textureSurface: Surface? = null
        // Where the last read was: a paused video is read again only once it has been moved.
        var readAt = -1L
        try {
            while (isActive) {
                val started = SystemClock.uptimeMillis()
                val position = player.currentPosition
                if (position != readAt && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    if (view?.shows(player) != true) view = host.rootView.findVideoView(player)
                    // A TextureView has no Surface to hand out, so one is made for the texture it draws.
                    val shown = (view as? TextureView)?.surfaceTexture
                    if (shown !== texture) {
                        textureSurface?.release()
                        texture = shown
                        textureSurface = shown?.let(::Surface)
                    }
                    val surface = textureSurface ?: (view as? SurfaceView)?.holder?.surface
                    if (surface?.isValid == true && surface.copyInto(bitmap, handler)) {
                        bitmap.getPixels(pixels, 0, FRAME_WIDTH, 0, 0, FRAME_WIDTH, FRAME_HEIGHT)
                        readAt = position
                        latestOnFrame(pixels, FRAME_WIDTH, FRAME_HEIGHT)
                    }
                }
                // Counted from the start of the read, whose own time would otherwise come on top.
                val every = if (readAt < 0L) FIRST_READ_EVERY_MS else READ_EVERY_MS
                delay((every - (SystemClock.uptimeMillis() - started)).coerceAtLeast(1L))
            }
        } finally {
            textureSurface?.release()
            thread.quitSafely()
        }
    }
}

// Media3's PlayerSurface keeps the player it draws in its view's tag.
private fun View.shows(player: Player): Boolean =
    isAttachedToWindow &&
        tag === player &&
        when (this) {
            is SurfaceView -> holder.surface?.isValid == true
            is TextureView -> isAvailable
            else -> false
        }

private fun View.findVideoView(player: Player): View? {
    if (this is SurfaceView || this is TextureView) return takeIf { shows(player) }
    if (this !is ViewGroup) return null
    for (index in 0 until childCount) getChildAt(index).findVideoView(player)?.let { return it }
    return null
}

private suspend fun Surface.copyInto(
    bitmap: Bitmap,
    handler: Handler,
): Boolean =
    suspendCancellableCoroutine { done ->
        val asked =
            runCatching {
                PixelCopy.request(this, bitmap, { result -> if (done.isActive) done.resume(result == PixelCopy.SUCCESS) }, handler)
            }.isSuccess
        if (!asked && done.isActive) done.resume(false)
    }
