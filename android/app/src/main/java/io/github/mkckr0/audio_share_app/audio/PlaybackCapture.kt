/*
 *    Copyright 2022-2024 mkckr0 <https://github.com/mkckr0>
 *
 *    Licensed under the Apache License, Version 2.0 (the "License");
 *    you may not use this file except in compliance with the License.
 *    You may obtain a copy of the License at
 *
 *        http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an "AS IS" BASIS,
 *    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *    See the License for the specific language governing permissions and
 *    limitations under the License.
 */

package io.github.mkckr0.audio_share_app.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioManager
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Process
import android.util.Log

/**
 * Phone speaker output (and other apps' media audio) → uplink. This is `AudioPlaybackCapture`, not
 * `AudioRecord(MIC)`: the system copies the playing audio instead of opening a physical mic, and
 * all constraints come from that mechanism. Requires a `MediaProjection` grant from the system
 * dialog, re-authorized every session (Android 14 tokens are single-use). Only USAGE_MEDIA / GAME /
 * UNKNOWN are capturable — calls are a hard system limit; apps can opt out with
 * `allowAudioPlaybackCapture="false"` and DRM yields silence. The app's own UID must be excluded or
 * "PC → speaker → recaptured → back to PC" forms a loop.
 */
object PlaybackCapture {

    private const val TAG = "PlaybackCapture"

    const val SAMPLE_RATE = 48_000
    const val CHANNELS = 2

    @Volatile
    var lastError: String? = null
        private set

    /** AudioPlaybackCapture exists only on Android 10+; older versions are mic-only. */
    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    /**
     * Opens a playback capture channel.
     *
     * @param projection a user-authorized MediaProjection; the caller must `stop()` it when done.
     * @return null on failure, reason in [lastError].
     */
    @SuppressLint("MissingPermission")
    fun open(context: Context, projection: MediaProjection): AudioRecord? {
        lastError = null
        if (!isSupported()) {
            lastError = "needs Android 10"
            return null
        }

        // Two tiers: stereo first (most media is stereo), then mono if it cannot be built.
        for (channels in intArrayOf(2, 1)) {
            try {
                val channelMask =
                    if (channels == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO

                val captureConfig = android.media.AudioPlaybackCaptureConfiguration.Builder(projection)
                    // Media and game only; call usages are never capturable anyway, listing them
                    // just makes the intent explicit.
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    // Critical: exclude ourselves, or "PC sound → speaker → recaptured → back to
                    // PC" is an infinite loop.
                    .excludeUid(Process.myUid())
                    .build()

                val record = AudioRecord.Builder()
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(channelMask)
                            .build()
                    )
                    .setBufferSizeInBytes(
                        AudioRecord.getMinBufferSize(
                            SAMPLE_RATE,
                            channelMask,
                            AudioFormat.ENCODING_PCM_16BIT
                        ).coerceAtLeast(4096)
                    )
                    // Never call setAudioSource() here: playback capture and audio sources are
                    // mutually exclusive and setting both throws.
                    .setAudioPlaybackCaptureConfig(captureConfig)
                    .build()

                if (record.state != AudioRecord.STATE_INITIALIZED) {
                    Log.w(TAG, "not initialised ($channels ch), state=${record.state}")
                    runCatching { record.release() }
                    continue
                }
                Channels.actual = channels
                Log.i(TAG, "opened playback capture: $channels ch @ $SAMPLE_RATE")
                return record
            } catch (t: Throwable) {
                Log.w(TAG, "open($channels ch) failed: ${t.javaClass.simpleName}: ${t.message}")
                // Map the exception to the same vocabulary MicCapture uses, so the UI can tell
                // "no permission" apart from "nothing is playing" — they need different fixes.
                lastError = when (t) {
                    is SecurityException -> "permission"
                    is IllegalStateException -> "projection"
                    else -> t.message ?: t.javaClass.simpleName
                }
            }
        }

        if (lastError == null) {
            lastError = "unavailable"
        }
        return null
    }

    /** Channel count actually obtained; separate from [MicCapture.actualChannels] since each path negotiates its own. */
    object Channels {
        @Volatile
        var actual: Int = CHANNELS
    }

    /**
     * Mutes the phone's own speaker while capturing playback. PlaybackCapture grabs the mix before
     * volume is applied, so without this the phone keeps playing — the user hears both devices.
     * Sets STREAM_MUSIC to 0, saves the old value and restores it on stop (ringer/alarms untouched).
     * Failures never affect capture: muting is a UX nicety, and some ROMs reject external volume
     * changes — better the phone keeps sounding than the uplink dies.
     */
    object SpeakerMute {

        private const val TAG = "PlaybackCapture.Mute"

        /** Whether we did the muting; only then may restore run, so user-set volume is not clobbered. */
        @Volatile
        private var muted = false

        /** Media volume from before muting, for restore. */
        @Volatile
        private var savedVolume = -1

        /** Mutes the phone speaker. Idempotent: returns immediately if already muted. */
        fun mute(context: Context) {
            if (muted) {
                return
            }
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            runCatching {
                val current = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                if (current <= 0) {
                    // User already muted it: do not take over, or stop would "restore" sound.
                    Log.i(TAG, "already silent, not taking over")
                    return
                }
                savedVolume = current
                am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
                muted = true
                Log.i(TAG, "speaker muted (was $current)")
            }.onFailure {
                Log.w(TAG, "mute failed: ${it.javaClass.simpleName}: ${it.message}")
            }
        }

        /** Restores the pre-mute volume; only acts when [mute] actually took effect, else user silence would become sound. */
        fun restore(context: Context) {
            if (!muted) {
                return
            }
            val saved = savedVolume
            muted = false
            savedVolume = -1
            if (saved <= 0) {
                return
            }
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            runCatching {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, saved, 0)
                Log.i(TAG, "speaker restored to $saved")
            }.onFailure {
                Log.w(TAG, "restore failed: ${it.javaClass.simpleName}: ${it.message}")
            }
        }
    }

    /**
     * Advisory only: whether another app is currently playing media. Not a hard check (capturing
     * nothing just yields silence) — it explains "nothing to capture" in the UI.
     */
    fun isAudioPlaying(context: Context): Boolean {
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
            am.isMusicActive
        } catch (_: Throwable) {
            false
        }
    }
}
