/*
 *    What this phone can do on its own, independent of anything the PC sends (the Audio page
 *    answers "what is arriving"; this answers "what is my hardware"). Three best-effort sources,
 *    because no single API reports all of it: PROPERTY_OUTPUT_SAMPLE_RATE (native mix rate),
 *    PROPERTY_OUTPUT_FRAMES_PER_BUFFER (fast-mixer burst size), and
 *    AudioTrack.getNativeOutputSampleRate() (same number, works even when the property is empty).
 *    Several OEM ROMs return "" for the properties — a blank row is honest where a made-up 48000
 *    would not be.
 */

package io.github.mkckr0.audio_share_app.audio

import android.content.Context
import android.media.AudioManager
import android.media.AudioTrack

data class DeviceAudioInfo(
    val nativeSampleRate: Int?,
    val framesPerBuffer: Int?,
    val outputChannels: Int?,
    val outputDevice: String?,
    /** Native rate / frames per buffer, the smallest buffer this device can run. */
    val burstMs: Double?,
    val lowLatencySupported: Boolean?,
)

object DeviceAudio {

    /** Reads everything the platform will tell us. Cheap enough for the main thread, but the
     *  Settings screen still calls it off it because AudioManager can be slow on some ROMs. */
    fun read(context: Context): DeviceAudioInfo {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val nativeRate = am?.let { manager ->
            manager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
                ?.toIntOrNull()
                ?.takeIf { it > 0 }
        } ?: runCatching { AudioTrack.getNativeOutputSampleRate(AudioManager.STREAM_MUSIC) }
            .getOrNull()
            ?.takeIf { it > 0 }

        val frames = am?.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
            ?.toIntOrNull()
            ?.takeIf { it > 0 }

        val burstMs = if (nativeRate != null && frames != null) {
            frames * 1000.0 / nativeRate
        } else {
            null
        }

        val device = am?.let { manager ->
            runCatching { manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull()
        }

        // GET_DEVICES_OUTPUTS returns every sink with no guaranteed order, so "the first one" was
        // arbitrary — on a phone with a USB DAC or HDMI it could report 8 channels from an output the
        // user is not even using. Preference order: the built-in speaker, because that is what the
        // app plays out of unless something else is plugged in, then whatever came first.
        val primary = device?.takeIf { it.isNotEmpty() }?.minByOrNull { info ->
            when (info.type) {
                android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> 0
                android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> 1
                android.media.AudioDeviceInfo.TYPE_USB_HEADSET,
                android.media.AudioDeviceInfo.TYPE_USB_DEVICE -> 2
                android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET -> 3
                else -> 4
            }
        }

        // Channel count of that same device, not the maximum across all sinks.
        val channels = primary?.channelCounts?.maxOrNull()?.takeIf { it > 0 }

        val deviceName = primary?.let { info ->
            runCatching { info.productName?.toString() }.getOrNull()?.takeIf { it.isNotBlank() }
        }

        // There is no runtime API for "actual latency", but the platform does publish whether the
        // device claims low-latency output support: PackageManager.FEATURE_AUDIO_LOW_LATENCY. That
        // is the documented way to answer this (Android NDK "Audio latency" guide), not a probe.
        val lowLatency: Boolean? = context.packageManager
            .hasSystemFeature(android.content.pm.PackageManager.FEATURE_AUDIO_LOW_LATENCY)

        return DeviceAudioInfo(
            nativeSampleRate = nativeRate,
            framesPerBuffer = frames,
            outputChannels = channels,
            outputDevice = deviceName,
            burstMs = burstMs,
            lowLatencySupported = lowLatency,
        )
    }
}
