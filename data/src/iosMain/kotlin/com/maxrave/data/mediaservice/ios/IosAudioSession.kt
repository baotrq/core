package com.maxrave.data.mediaservice.ios

import com.maxrave.logger.Logger
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.AVAudioSessionInterruptionNotification
import platform.AVFAudio.AVAudioSessionInterruptionOptionKey
import platform.AVFAudio.AVAudioSessionInterruptionOptionShouldResume
import platform.AVFAudio.AVAudioSessionInterruptionTypeBegan
import platform.AVFAudio.AVAudioSessionInterruptionTypeEnded
import platform.AVFAudio.AVAudioSessionInterruptionTypeKey
import platform.AVFAudio.AVAudioSessionRouteChangeNotification
import platform.AVFAudio.AVAudioSessionRouteChangeReasonKey
import platform.AVFAudio.AVAudioSessionRouteChangeReasonOldDeviceUnavailable
import platform.AVFAudio.setActive
import platform.Foundation.NSError
import platform.Foundation.NSNotification
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.NSOperationQueue

private const val TAG = "IosPlayer"

/**
 * The app's AVAudioSession: category `.playback` (so audio continues with the screen locked), activated
 * before playing, plus the two system events a music player must react to.
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosAudioSession(
    /** A call or Siri took the audio. */
    private val onInterruptionBegan: () -> Unit,
    /** The interruption ended; [shouldResume] is the system's advice. */
    private val onInterruptionEnded: (shouldResume: Boolean) -> Unit,
    /** The output the sound was leaving by is gone (headphones pulled out). */
    private val onOldDeviceUnavailable: () -> Unit,
) {
    private val center = NSNotificationCenter.defaultCenter
    private val tokens = mutableListOf<Any>()
    private var configured = false

    fun activate() {
        val session = AVAudioSession.sharedInstance()
        memScoped {
            val error = alloc<ObjCObjectVar<NSError?>>()
            if (!configured) {
                if (!session.setCategory(AVAudioSessionCategoryPlayback, error.ptr)) {
                    Logger.w(TAG, "AVAudioSession category failed: ${error.value?.code}")
                }
                observe()
                configured = true
            }
            if (!session.setActive(true, error.ptr)) {
                Logger.w(TAG, "AVAudioSession activation failed: ${error.value?.code}")
            }
        }
    }

    fun release() {
        tokens.forEach { center.removeObserver(it) }
        tokens.clear()
    }

    private fun observe() {
        tokens +=
            center.addObserverForName(AVAudioSessionInterruptionNotification, null, NSOperationQueue.mainQueue) { note: NSNotification? ->
                val info = note?.userInfo
                when ((info?.get(AVAudioSessionInterruptionTypeKey) as? NSNumber)?.unsignedIntegerValue) {
                    AVAudioSessionInterruptionTypeBegan -> {
                        Logger.i(TAG, "Audio interruption began")
                        onInterruptionBegan()
                    }
                    AVAudioSessionInterruptionTypeEnded -> {
                        val options = (info[AVAudioSessionInterruptionOptionKey] as? NSNumber)?.unsignedIntegerValue ?: 0uL
                        val resume = (options and AVAudioSessionInterruptionOptionShouldResume) != 0uL
                        Logger.i(TAG, "Audio interruption ended (shouldResume=$resume)")
                        onInterruptionEnded(resume)
                    }
                }
            }
        tokens +=
            center.addObserverForName(AVAudioSessionRouteChangeNotification, null, NSOperationQueue.mainQueue) { note: NSNotification? ->
                val reason = (note?.userInfo?.get(AVAudioSessionRouteChangeReasonKey) as? NSNumber)?.unsignedIntegerValue
                if (reason == AVAudioSessionRouteChangeReasonOldDeviceUnavailable) {
                    Logger.i(TAG, "Audio route lost its device")
                    onOldDeviceUnavailable()
                }
            }
    }
}
