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

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.audiofx.LoudnessEnhancer
import android.os.Build
import android.util.Log
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import io.github.mkckr0.audio_share_app.R
import io.github.mkckr0.audio_share_app.inject.InjectRuntime
import io.github.mkckr0.audio_share_app.model.AppSettingsKeys
import io.github.mkckr0.audio_share_app.model.AudioConfigKeys
import io.github.mkckr0.audio_share_app.model.appSettingsDataStore
import io.github.mkckr0.audio_share_app.model.audioConfigDataStore
import io.github.mkckr0.audio_share_app.model.getBoolean
import io.github.mkckr0.audio_share_app.model.getFloat
import kotlinx.coroutines.flow.first
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The shared PCM output tail and v2 AudioTrack setup, extracted from `AudioPlayer.MediaSinkThread`
 * / `AudioPlayer.onReceiveFormatV2` so both the LAN sink thread and the cloud [RelayMixer] feed
 * the same AudioTrack + injection + speaker-DSP path.
 *
 * [write] preserves the LAN order exactly:
 *  1. injection (only when [feedInjection] and `InjectRuntime.isAttached`),
 *  2. speaker DSP switches (`Dsp.speaker`) when [wantsSpeaker],
 *  3. blocking `AudioTrack.write` loop with dropped-byte accounting.
 *
 * [create] builds the v2 sink: 48 kHz / stereo / 16-bit AudioTrack with the existing buffer-scale
 * fallback and low-latency candidate rules, volume and `LoudnessEnhancer` configuration.
 *
 * Threading: [write] is called from one audio thread only. [halt]/[release] may be called from a
 * different thread to unblock a blocking write; [release] must only run after the writing thread
 * has stopped using the sink (or from that thread's `finally`). The track state transitions
 * (`play`/`pause`/`release`) are serialised by [stateLock]; [halt] racing [release] is safe.
 *
 * [create] never starts playback: the owner must call [applyPlayState] (after setting the gates)
 * before the first [write], otherwise the track stays stopped and blocking writes accumulate.
 */
class PcmSink private constructor(
    private val tag: String,
    private val track: AudioTrack?,
    private var loudnessEnhancer: LoudnessEnhancer?,
    private val onDropped: ((Long) -> Unit)?,
    /** What the device actually granted, for the track-info card. */
    val info: Info,
) {
    data class Info(
        val minBufferSize: Int,
        val bufferBytes: Int,
        val lowLatencyRequested: Boolean,
        val lowLatencyActive: Boolean,
        val bufferScale: Int,
        val volume: Float,
        val loudnessGainMb: Int,
    )

    /** Gate: forward PCM to the injection channel (still requires `InjectRuntime.isAttached`). */
    @Volatile
    var feedInjection: Boolean = false

    /** Whether to write the speaker track. False keeps the track paused (inject-only mode). */
    @Volatile
    var wantsSpeaker: Boolean = true

    /** Blocking-write loop guard; [halt] clears it. */
    @Volatile
    var running: Boolean = true

    /** Bytes the track could not take; reported through [onDropped] when supplied. */
    @Volatile
    var droppedBytes: Long = 0
        private set

    private var direct: ByteBuffer = ByteBuffer.allocateDirect(4096).order(ByteOrder.LITTLE_ENDIAN)
    private var pcmBytes = ByteArray(4096)

    /** Serialises track state transitions between the sink thread and halt()/release() callers. */
    private val stateLock = Any()
    private var released = false
    /** Last play/pause state successfully applied; null = unknown (re-apply on next call). */
    private var playStateApplied: Boolean? = null

    /** Applies a new speaker volume to the live track. */
    fun setVolume(volume: Float) {
        synchronized(stateLock) {
            if (released) return
            runCatching { track?.setVolume(volume) }
        }
    }

    /**
     * Starts or pauses the track to match [wantsSpeaker]. Called by the LAN gate refresh and by
     * the cloud mixer after setting the gates (and before the first write). Repeated calls with
     * the same state are no-ops; a halted/released sink is never started again.
     */
    fun applyPlayState() {
        synchronized(stateLock) {
            if (released || !running) return
            val t = track ?: return
            val want = wantsSpeaker
            if (playStateApplied == want) return
            runCatching {
                if (want) t.play() else t.pause()
            }.onSuccess {
                playStateApplied = want
            }.onFailure {
                Log.w(tag, "track ${if (want) "play" else "pause"} failed: ${it.message}")
            }
        }
    }

    /**
     * Stops accepting writes and pauses the track so a blocking `AudioTrack.write` returns
     * promptly. The track is released later by [release] from the sink owner's finally block.
     * Safe to call after (or concurrently with) [release].
     */
    fun halt() {
        running = false
        synchronized(stateLock) {
            if (released) return
            runCatching { track?.pause() }
            playStateApplied = null
        }
    }

    /** Releases the loudness enhancer and the AudioTrack. Idempotent; never runs twice. */
    fun release() {
        running = false
        synchronized(stateLock) {
            if (released) return
            released = true
            playStateApplied = null
            loudnessEnhancer?.let { enhancer -> runCatching { enhancer.release() } }
            loudnessEnhancer = null
            val t = track ?: return
            runCatching { t.pause() }
            runCatching { t.stop() }
            runCatching { t.release() }
        }
    }

    /**
     * LAN path: 16-bit stereo little-endian PCM in [pcm] (`pcmLen` bytes). The bytes are mutated
     * in place by `Dsp.speaker`, exactly like the former MediaSinkThread tail.
     */
    fun write(pcm: ByteArray, pcmLen: Int) {
        if (pcmLen <= 0 || pcmLen > pcm.size || !running) return
        if (feedInjection && InjectRuntime.isAttached) {
            InjectRuntime.feed(pcm, 0, pcmLen)
        }
        if (!wantsSpeaker) return
        val t = track ?: return
        // Audio page → speaker switches, applied AFTER injection was fed (the mic path has its
        // own Dsp.mic switches and stays unprocessed here).
        if (pcmLen >= 4 && Dsp.speaker.active) {
            Dsp.speaker.process(pcm, pcmLen / 4)
        }
        if (pcmLen > direct.capacity()) {
            direct = ByteBuffer.allocateDirect(pcmLen).order(ByteOrder.LITTLE_ENDIAN)
        }
        direct.clear()
        direct.put(pcm, 0, pcmLen)
        direct.flip()
        while (direct.hasRemaining() && running) {
            val written = runCatching {
                t.write(direct, direct.remaining(), AudioTrack.WRITE_BLOCKING)
            }.getOrElse { e ->
                Log.w(tag, "v2 track.write failed: ${e.message}")
                -1
            }
            if (written < 0) {
                droppedBytes += direct.remaining()
                onDropped?.invoke(droppedBytes)
                break
            }
            if (written == 0) {
                Thread.sleep(1)
            }
        }
    }

    /**
     * Relay path: interleaved stereo 16-bit samples, `sampleCount` = 2 × frames. Converted to
     * little-endian bytes and handed to the same [write] tail as the LAN sink.
     */
    fun write(pcm: ShortArray, sampleCount: Int) {
        val count = minOf(sampleCount, pcm.size)
        val bytes = count * 2
        if (bytes <= 0) return
        if (bytes > pcmBytes.size) pcmBytes = ByteArray(bytes)
        var q = 0
        for (i in 0 until count) {
            val v = pcm[i].toInt()
            pcmBytes[q++] = (v and 0xFF).toByte()
            pcmBytes[q++] = ((v shr 8) and 0xFF).toByte()
        }
        write(pcmBytes, bytes)
    }

    companion object {
        const val SAMPLE_RATE = 48_000
        const val CHANNELS = 2

        /**
         * Builds the v2 AudioTrack (48 kHz, stereo, 16-bit) with the existing configuration:
         * buffer scale from the Audio page, low-latency candidate that is only kept when Android
         * really granted `PERFORMANCE_MODE_LOW_LATENCY` (otherwise a normal track built with
         * `bufferScale`), volume ([volumeOverride] wins over the stored volume when the UI has
         * moved the slider) and the optional `LoudnessEnhancer`.
         *
         * @return null when the device cannot open the format even at 1× buffer; the caller
         *   reports "unsupported format" like the old code did.
         */
        suspend fun create(
            context: Context,
            tag: String = "PcmSink",
            volumeOverride: Float? = null,
            onDropped: ((Long) -> Unit)? = null,
        ): PcmSink? {
            val app = context.applicationContext
            val trackEncoding = AudioFormat.ENCODING_PCM_16BIT
            val minBufferSize = AudioTrack.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, trackEncoding
            )
            if (minBufferSize <= 0) {
                Log.e(tag, "v2 getMinBufferSize=$minBufferSize")
                return null
            }

            val audioConfig = app.audioConfigDataStore.data.first()
            val bufferScale = (audioConfig[floatPreferencesKey(AudioConfigKeys.BUFFER_SCALE)]
                ?: app.getFloat(R.string.default_buffer_scale)).toInt().coerceAtLeast(1)
            val lowLatency = app.appSettingsDataStore.data.first()[
                booleanPreferencesKey(AppSettingsKeys.LOW_LATENCY)
            ] ?: app.getBoolean(R.bool.default_low_latency)

            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S_V2) {
                        setSpatializationBehavior(AudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER)
                    }
                }
                .build()
            val audioFormat = AudioFormat.Builder()
                .setEncoding(trackEncoding)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setSampleRate(SAMPLE_RATE)
                .build()

            // Only take the low-latency builder result when Android actually kept
            // PERFORMANCE_MODE_LOW_LATENCY. Otherwise release it and use the normal fallback built
            // with bufferScale, so the buffer slider is not silently ignored.
            val lowLatencyCandidate = if (lowLatency && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching {
                    AudioTrack.Builder()
                        .setAudioAttributes(attributes)
                        .setAudioFormat(audioFormat)
                        .setBufferSizeInBytes(minBufferSize)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                        .build()
                }.onFailure { Log.w(tag, "v2 low-latency track refused: ${it.message}") }
                    .getOrNull()
                    ?.takeIf { it.state == AudioTrack.STATE_INITIALIZED }
            } else {
                null
            }
            val lowLatencyGranted = lowLatencyCandidate != null &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                runCatching { lowLatencyCandidate.performanceMode }
                    .getOrDefault(AudioTrack.PERFORMANCE_MODE_NONE) ==
                AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
            if (lowLatencyCandidate != null && !lowLatencyGranted) {
                Log.w(tag, "v2 low-latency track granted, but the system chose a normal path; rebuilding normal track")
                runCatching { lowLatencyCandidate.release() }
            }
            val lowLatencyTrack = if (lowLatencyGranted) lowLatencyCandidate else null
            val track = lowLatencyTrack ?: buildTrackWithBufferFallback(
                tag, attributes, audioFormat, minBufferSize, bufferScale
            ) ?: return null

            val storedVolume = audioConfig[floatPreferencesKey(AudioConfigKeys.VOLUME)]
                ?: app.getFloat(R.string.default_volume)
            val volume = volumeOverride ?: storedVolume
            track.setVolume(volume)

            val loudnessGainMb = (audioConfig[floatPreferencesKey(AudioConfigKeys.LOUDNESS_ENHANCER)]
                ?: app.getFloat(R.string.default_loudness_enhancer)).toInt()
            var enhancer: LoudnessEnhancer? = null
            if (loudnessGainMb > 0) {
                runCatching {
                    val e = LoudnessEnhancer(track.audioSessionId)
                    enhancer = e
                    e.setTargetGain(loudnessGainMb)
                    e.setEnabled(true)
                }.onFailure {
                    Log.w(tag, "v2 LoudnessEnhancer unavailable: ${it.message}")
                    runCatching { enhancer?.release() }
                    enhancer = null
                }
            }
            val effectiveLowLatency = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                runCatching { track.performanceMode }.getOrDefault(AudioTrack.PERFORMANCE_MODE_NONE) ==
                AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
            val actualBufferBytes = runCatching { track.bufferSizeInFrames * 4 }
                .getOrDefault(minBufferSize * bufferScale)

            return PcmSink(
                tag = tag,
                track = track,
                loudnessEnhancer = enhancer,
                onDropped = onDropped,
                info = Info(
                    minBufferSize = minBufferSize,
                    bufferBytes = actualBufferBytes,
                    lowLatencyRequested = lowLatency,
                    lowLatencyActive = effectiveLowLatency,
                    bufferScale = bufferScale,
                    volume = volume,
                    loudnessGainMb = loudnessGainMb,
                ),
            )
        }

        /**
         * Builds the track with the requested buffer multiple, stepping down to 1× when the
         * system refuses `setBufferSizeInBytes` (some devices throw "Invalid audio buffer size").
         * Same rule the v1 and v2 paths have always used.
         */
        private fun buildTrackWithBufferFallback(
            tag: String,
            attributes: AudioAttributes,
            audioFormat: AudioFormat,
            minBufferSize: Int,
            bufferScale: Int,
        ): AudioTrack? {
            var scale = bufferScale
            while (scale >= 1) {
                val built = runCatching {
                    AudioTrack.Builder()
                        .setAudioAttributes(attributes)
                        .setAudioFormat(audioFormat)
                        .setBufferSizeInBytes(minBufferSize * scale)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build()
                }.onFailure {
                    Log.w(tag, "AudioTrack build failed at ${scale}x: ${it.javaClass.simpleName}: ${it.message}")
                }.getOrNull()
                if (built != null && built.state == AudioTrack.STATE_INITIALIZED) {
                    if (scale != bufferScale) {
                        Log.w(tag, "buffer scale ${bufferScale}x refused; using ${scale}x")
                    }
                    return built
                }
                runCatching { built?.release() }
                scale--
            }
            return null
        }
    }
}
