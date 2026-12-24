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
     * Keeps the phone's own speaker quiet while capturing playback. PlaybackCapture grabs the mix
     * BEFORE volume is applied, so without muting the phone keeps playing too — the user hears
     * both devices. Sets STREAM_MUSIC to 0, saves the old value and restores it on stop
     * (ringer/alarms untouched). Failures never affect capture: muting is a UX nicety, and some
     * ROMs reject external volume changes — better the phone keeps sounding than the uplink dies.
     *
     * Real-device safeguards:
     * - The saved volume is written to SharedPreferences BEFORE muting, and [recover] repairs a
     *   volume left at 0 when the process was killed while sending.
     * - Restore never overwrites a volume the user changed during the session (only restores when
     *   the stream is still at 0).
     * - While the app itself is audibly playing the downlink through the phone speaker
     *   ([setDownlinkActive]), muting yields: the system STREAM_MUSIC volume is global and would
     *   otherwise silence our own received audio. It re-applies when the downlink stops.
     */
    object SpeakerMute {

        private const val TAG = "PlaybackCapture.Mute"
        private const val PREFS = "audiodrop_speaker_mute"
        private const val KEY_MUTED = "muted"
        private const val KEY_SAVED = "saved_volume"

        /** Whether we did the muting; only then may restore run, so user-set volume is not clobbered. */
        @Volatile
        private var muted = false

        /** Media volume from before muting, for restore. */
        @Volatile
        private var savedVolume = -1

        /**
         * Lanes that want STREAM_MUSIC muted (cloud/Direct device publish, uplink playback
         * capture). A set of owner tokens, not a single flag: with two lanes active, stopping one
         * must not restore the speaker (double audio / feedback) or re-mute it while another
         * lane is still playing.
         */
        private val muteOwners = mutableSetOf<String>()

        /** Owners currently playing an audible downlink (LAN player, cloud/Direct mixer). */
        private val downlinkOwners = mutableSetOf<String>()

        /** Mutes the phone speaker unless a downlink is using it. Idempotent per [owner]. */
        @Synchronized
        fun mute(context: Context, owner: String = "default") {
            muteOwners.add(owner)
            applyMuteIfPossible(context.applicationContext)
        }

        /** Drops [owner]'s mute wish; restores the pre-mute volume once no lane wants it quiet. */
        @Synchronized
        fun restore(context: Context, owner: String = "default") {
            muteOwners.remove(owner)
            if (muteOwners.isEmpty()) {
                restoreNow(context.applicationContext)
            }
        }

        /**
         * Called by a downlink player/mixer when its speaker output starts or stops being
         * audible. Muting yields while any downlink plays (STREAM_MUSIC is global), then
         * re-applies once the last downlink stops and some lane still wants the phone quiet.
         */
        @Synchronized
        fun setDownlinkActive(context: Context, active: Boolean, owner: String = "default") {
            val changed = if (active) downlinkOwners.add(owner) else downlinkOwners.remove(owner)
            if (!changed) {
                return
            }
            val app = context.applicationContext
            if (active) {
                restoreNow(app)
            } else if (muteOwners.isNotEmpty() && downlinkOwners.isEmpty()) {
                applyMuteIfPossible(app)
            }
        }

        /**
         * Repairs a media volume left at 0 by a process that died while sending. Runs at app
         * start; no-op while this process is actively muting. Restores only if the stream is still
         * silent, so a volume the user chose afterwards wins.
         */
        @Synchronized
        fun recover(context: Context) {
            if (muted) {
                return
            }
            val app = context.applicationContext
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (!prefs.getBoolean(KEY_MUTED, false)) {
                return
            }
            val saved = prefs.getInt(KEY_SAVED, -1)
            prefs.edit().remove(KEY_MUTED).remove(KEY_SAVED).commit()
            Log.i(TAG, "recovering media volume from a previous process (saved=$saved)")
            restoreVolume(app, saved)
        }

        private fun applyMuteIfPossible(context: Context) {
            if (muted || downlinkOwners.isNotEmpty()) {
                return
            }
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            runCatching {
                val current = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                if (current <= 0) {
                    // User already muted it: do not take over, or stop would "restore" sound.
                    Log.i(TAG, "already silent, not taking over")
                    return
                }
                // Persist BEFORE muting (apply(): the in-memory value is immediate, and this can run
                // on the main or audio thread where a commit() disk write is a jank/StrictMode risk;
                // recover() still repairs a process killed before the async write lands).
                prefs.edit()
                    .putBoolean(KEY_MUTED, true)
                    .putInt(KEY_SAVED, current)
                    .apply()
                am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
                // Only claim the mute when the stream really reads 0. Some OEM ROMs clamp a
                // third-party setStreamVolume(0) to their minimum non-zero index (or ignore it);
                // claiming the mute anyway leaves restore() seeing a non-zero volume, so the old
                // value would never come back and the saved state would look muting when it is not.
                val now = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                if (now == 0) {
                    savedVolume = current
                    muted = true
                    Log.i(TAG, "speaker muted (was $current)")
                } else {
                    prefs.edit().remove(KEY_MUTED).remove(KEY_SAVED).apply()
                    Log.w(TAG, "mute did not take effect (volume $now, was $current)")
                }
            }.onFailure {
                prefs.edit().remove(KEY_MUTED).remove(KEY_SAVED).apply()
                Log.w(TAG, "mute failed: ${it.javaClass.simpleName}: ${it.message}")
            }
        }

        private fun restoreNow(context: Context) {
            if (!muted) {
                return
            }
            val saved = savedVolume
            muted = false
            savedVolume = -1
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove(KEY_MUTED).remove(KEY_SAVED).apply()
            restoreVolume(context, saved)
        }

        private fun restoreVolume(context: Context, saved: Int) {
            if (saved <= 0) {
                return
            }
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            runCatching {
                val current = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                if (current != 0) {
                    // The user changed volume during the session; their choice wins.
                    Log.i(TAG, "volume changed during session (now $current), not restoring $saved")
                    return
                }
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
