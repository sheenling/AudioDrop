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

package io.github.mkckr0.audio_share_app.service

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.audiofx.LoudnessEnhancer
import android.os.Build
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Player.Commands
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures.immediateVoidFuture
import com.google.common.util.concurrent.ListenableFuture
import io.github.mkckr0.audio_share_app.R
import io.github.mkckr0.audio_share_app.model.AppSettingsKeys
import io.github.mkckr0.audio_share_app.model.AudioConfigKeys
import io.github.mkckr0.audio_share_app.model.AudioMode
import io.github.mkckr0.audio_share_app.model.InjectionPrefs
import io.github.mkckr0.audio_share_app.model.NetworkConfigKeys
import io.github.mkckr0.audio_share_app.model.appSettingsDataStore
import io.github.mkckr0.audio_share_app.model.audioConfigDataStore
import io.github.mkckr0.audio_share_app.model.getBoolean
import io.github.mkckr0.audio_share_app.model.getFloat
import io.github.mkckr0.audio_share_app.model.getInteger
import io.github.mkckr0.audio_share_app.model.getResourceUri
import io.github.mkckr0.audio_share_app.model.networkConfigDataStore
import io.github.mkckr0.audio_share_app.model.resolvedPort
import io.github.mkckr0.audio_share_app.pb.Client
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import java.nio.ByteBuffer
import io.github.mkckr0.audio_share_app.audio.Dsp
import io.github.mkckr0.audio_share_app.audio.DspSettings
import io.github.mkckr0.audio_share_app.audio.PlaybackCapture
import io.github.mkckr0.audio_share_app.inject.InjectRuntime
import kotlin.time.Duration.Companion.seconds

/**
 * The format the PC is sending and what the phone managed to open. Used by the Audio page to show
 * the real numbers instead of making the user guess which side picked what.
 */
data class TrackInfo(
    val encoding: Int,
    val channels: Int,
    val sampleRate: Int,
    val bufferBytes: Int,
    val lowLatencyRequested: Boolean,
    val lowLatencyActive: Boolean,
    val codec: String = "pcm",
    val frameMs: Float = 7.5f,
    val jitterMs: Int = 0,
    val late: Int = 0,
    val plc: Int = 0,
    val lost: Int = 0,
    /** Wire PCM bit depth negotiated for v2 (empty = use [encodingName], e.g. legacy v1). */
    val wireEncoding: String = "",
) {
    /** Approximate buffer duration; bufferBytes covers all channels at the given encoding. */
    val bufferMs: Int
        get() {
            val bytesPerSample = when (encoding) {
                AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> 4
                AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
                AudioFormat.ENCODING_PCM_16BIT -> 2
                else -> 1
            }
            val perSecond = bytesPerSample * channels.coerceAtLeast(1) * sampleRate
            return if (perSecond <= 0) 0 else bufferBytes * 1000 / perSecond
        }

    val encodingName: String
        get() = when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> "float32"
            AudioFormat.ENCODING_PCM_16BIT -> "16-bit"
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> "24-bit"
            AudioFormat.ENCODING_PCM_32BIT -> "32-bit"
            AudioFormat.ENCODING_PCM_8BIT -> "8-bit"
            else -> "?"
        }
}

/** Wire PCM sample layout negotiated for v2 (bytes per sample, float or integer, display name). */
private data class WirePcmFormat(val bytesPerSample: Int, val isFloat: Boolean, val name: String)

@OptIn(UnstableApi::class)
class AudioPlayer(val context: Context) : SimpleBasePlayer(Looper.getMainLooper()) {

    private val tag = AudioPlayer::class.simpleName

    private var _initState: State = State.Builder()
        .setAvailableCommands(
            Commands.Builder()
                .addAll(
                    COMMAND_PLAY_PAUSE,
                    COMMAND_STOP,
                    COMMAND_GET_CURRENT_MEDIA_ITEM,
                    COMMAND_GET_METADATA,
                    // Required, or `setVolume()` silently returns before doing anything:
                    // SimpleBasePlayer checks shouldHandleCommand(COMMAND_SET_VOLUME) first, and a
                    // missing command means every volume slider in the app was a no-op.
                    COMMAND_SET_VOLUME,
                    COMMAND_RELEASE,
                )
                .build()
        )
        .build()
    private var _state: State = _initState
        set(value) {
            field = value
            // Derive "actually audible" for the side without a controller (the collapsed float ball).
            setPlayingState(value.playWhenReady && value.playbackState == Player.STATE_READY)
            updateSpeakerMuteYield()
        }
    override fun getState(): State = _state

    private var netClient = NetClient(context.applicationContext)

    private val injectionPrefs by lazy { InjectionPrefs(context.applicationContext) }

    /**
     * Whether received audio is fed to the injection channel. Injection = "PC sound as the phone's
     * mic", only meaningful when the receive mode is mic / speaker+inject. It used to be fed
     * unconditionally while the policy lived, so speaker-only mode still piped PC sound into target
     * apps. Refreshed on every receive-state change; the packet hot path only reads this boolean.
     */
    @Volatile
    private var feedInjection = false

    /**
     * Whether to write the speaker track; false in inject-only (mic) mode. The old code wrote every
     * packet as long as the track existed, so mic mode still played the media track at volume 0 and
     * mixed it — the same PCM written twice (injection queue + speaker track). Inject-only should
     * carry none of that cost: no writes, no playback, one audio path.
     */
    @Volatile
    private var wantsSpeaker = true

    private fun refreshInjectionGate() {
        val mode = injectionPrefs.mode
        feedInjection = mode == AudioMode.INJECT || mode == AudioMode.BOTH
        wantsSpeaker = receiving && mode != AudioMode.INJECT
        // Start or park the media track with the mode, so INJECT-only does not leave a playing
        // (and therefore mixed, and therefore wakelock-holding) silent track behind.
        val track = _audioTrack
        if (track != null) {
            runCatching {
                if (wantsSpeaker) track.play() else track.pause()
            }.onFailure {
                Log.w(tag, "track ${if (wantsSpeaker) "play" else "pause"} failed: ${it.message}")
            }
        }
        updateSpeakerMuteYield()
    }

    /**
     * Tells [PlaybackCapture.SpeakerMute] whether our own downlink is audibly using the phone
     * speaker. STREAM_MUSIC is a global stream: muting it for 本机外放 would also silence our
     * received audio, so muting yields while this is true and re-applies when it becomes false.
     */
    private fun updateSpeakerMuteYield() {
        val audible = playing && wantsSpeaker
        PlaybackCapture.SpeakerMute.setDownlinkActive(context.applicationContext, audible)
    }

    private var _audioTrack: AudioTrack? = null
    private val audioTrack get() = _audioTrack!!

    // v2 receive path: jitter buffer, blocking-write sink thread, optional Opus decoder.
    @Volatile
    private var _jitter: JitterBuffer? = null
    @Volatile
    private var _sink: MediaSinkThread? = null
    @Volatile
    private var _opusDecoder: OpusCodec.Decoder? = null

    /**
     * Adaptive buffer: enabled only on normal (non-low-latency) tracks; shrinks the effective buffer
     * at runtime to the smallest no-stutter value. null = not applicable (low-latency track, or this
     * ROM cannot report underruns).
     */
    @Volatile
    private var _adaptiveBuffer: AdaptiveBuffer? = null

    /** Bytes per frame: encoding depth × channels; converts byte counts to frames. */
    private fun bytesPerFrameFor(encoding: Int, channels: Int): Int {
        val bps = when (encoding) {
            AudioFormat.ENCODING_PCM_8BIT -> 1
            AudioFormat.ENCODING_PCM_16BIT -> 2
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
            else -> 4
        }
        return bps * channels.coerceAtLeast(1)
    }
    private var _loudnessEnhancer: LoudnessEnhancer? = null
    private val loudnessEnhancer get() = _loudnessEnhancer!!

    /**
     * Settings → Wi-Fi high-performance lock. On 29–33 this holds two locks: LOW_LATENCY covers foreground /
     * screen-on, HIGH_PERF covers screen-off (the case the switch exists for). Released together.
     */
    private var _wifiLocks: MutableList<android.net.wifi.WifiManager.WifiLock> = mutableListOf()

    private val scope: CoroutineScope = MainScope()
    private val retryScope: CoroutineScope = MainScope()

    init {
        // Wi-Fi lock is the one playback-side switch that can be toggled live without rebuilding the
        // AudioTrack. Follow the setting while a session is active: toggling it on after connecting
        // must actually acquire the lock (and off must release it), not wait for a reconnect.
        scope.launch {
            context.applicationContext.appSettingsDataStore.data
                .map { prefs ->
                    prefs[booleanPreferencesKey(AppSettingsKeys.WIFI_HIGH_PERF)]
                        ?: context.getBoolean(R.bool.default_wifi_high_perf)
                }
                .distinctUntilChanged()
                .collect { enabled ->
                    if (_state.playWhenReady) applyWifiLock(enabled)
                }
        }
    }

    /**
     * Consecutive automatic reconnect attempts. Reset when a session actually starts again, so a
     * long outage backs off without making a fresh manual start wait.
     */
    private val reconnectAttempts = java.util.concurrent.atomic.AtomicInteger(0)

    companion object {
        /**
         * Receive state: whether to actually take audio once connected. Connection (playWhenReady)
         * and receiving are independent — tapping "connect" only builds the link; the PC waits for
         * cmd_play before pushing. Lives in the companion because Home and the float ball are two
         * separate screens that would drift apart with a copy each; here there is one truth.
         */
        var receiving by mutableStateOf(false)
            private set

        /** Only AudioPlayer writes this; Home and the float ball read. */
        internal fun setReceivingState(on: Boolean) {
            receiving = on
        }

        /**
         * Whether sound is actually playing (`playWhenReady && STATE_READY`). The float ball releases
         * its MediaController when collapsed and cannot read the controller; without this derived
         * state the ball would never turn blue. Derived by the [_state] setter; UI read-only.
         */
        var playing by mutableStateOf(false)
            private set

        internal fun setPlayingState(on: Boolean) {
            if (playing != on) playing = on
        }

        /**
         * Notification artwork pool: one is picked at random per connection so it is not the same
         * image every day. 10 images: anime avatar, neon nightscape, mountain sunrise, galaxy,
         * beach sunset, cherry-blossom street, watercolor abstract, geometric minimalism, foggy
         * forest, rainy study night.
         */
        private val ARTWORKS = intArrayOf(
            R.drawable.artwork_1,
            R.drawable.artwork_2,
            R.drawable.artwork_3,
            R.drawable.artwork_4,
            R.drawable.artwork_5,
            R.drawable.artwork_6,
            R.drawable.artwork_7,
            R.drawable.artwork_8,
            R.drawable.artwork_9,
            R.drawable.artwork_10,
        )

        var message by mutableStateOf("")

        /**
         * What the AudioTrack actually ended up being. Announced by the PC on every connect, so it
         * is the only place the real sample rate / channels / buffer are known — the phone does not
         * choose them and cannot guess them.
         */
        var trackInfo by mutableStateOf<TrackInfo?>(null)
        /** Bytes the track could not take. Shown in the status log so loss is never silent. */
        @Volatile
        var droppedBytes: Long = 0
            private set

        /** How many write retries before the remaining bytes are counted as dropped (~60 ms). */
        const val MAX_WRITE_RETRIES = 6
        const val WRITE_RETRY_MS = 10L
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        return future {
            Log.d(tag, "handleSetPlayWhenReady playWhenReady=$playWhenReady")
            _state = state.buildUpon().setPlayerError(null).build()
            if (playWhenReady) {
                reconnectAttempts.set(0)
                // A pending automatic retry must not wake up later and stop() the session the user
                // just started. With the old fixed 3 s delay the window was tiny; the backoff makes
                // it real, so cancel it here.
                retryScope.coroutineContext.cancelChildren()
                // A previous session that ended in an error leaves NetClient's selector alive, and
                // start() refuses a second start ("Repeat start"). The retry path calls stop()
                // first, but a manual start right after a failed attempt did not — it silently did
                // nothing. Stopping here makes start idempotent from the UI's point of view.
                netClient.stop()
                applyWifiLock()
                // Audio page switches → Dsp singletons, before the first packet arrives.
                DspSettings.refresh(context)
                val networkConfig = context.networkConfigDataStore.data.first()
                val host = networkConfig[stringPreferencesKey(NetworkConfigKeys.HOST)]
                    ?: context.getString(R.string.default_host)
                val port = context.resolvedPort(networkConfig[intPreferencesKey(NetworkConfigKeys.PORT)])

                val mediaItem = MediaItem.fromUri("tcp://$host:$port").buildUpon()
                    .setMediaMetadata(
                        // Notification artwork: the system renders it as the media card's large
                        // image. One is drawn at random from the pool per connection.
                        MediaMetadata.Builder()
                            .setTitle("Audio Drop")
                            .setArtist("$host:$port")
                            .setArtworkUri(context.getResourceUri(ARTWORKS.random()))
                            .build()
                    )
                    .build()

                _state = state.buildUpon()
                    .setPlaylist(
                        listOf(
                            MediaItemData.Builder("media-1")
                                .setMediaItem(mediaItem)
                                .build()
                        )
                    )
                    .setCurrentMediaItemIndex(0)
                    .setPlaybackState(Player.STATE_BUFFERING)
                    .setPlayWhenReady(true, PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                    .build()

                netClient.start(
                    host = host,
                    port = port,
                    callback = NetClientCallBack(),
                    // The uplink borrows this connection: it needs the TCP control channel to ask for a
                    // slot, and it must not keep its own — a dropped session would otherwise leave two
                    // half-alive halves. Attach only once the handshake is done: attaching right after
                    // start() let a lane send CMD_UPLINK_START into the still-running handshake.
                    onReady = { UplinkController.attachClient(netClient) },
                )
                UplinkController.rememberContext(context)

                // The receive state must NOT be reset here. The old code called
                // setReceivingState(false), so "tap speaker chip → auto connect → connected → the
                // just-enabled receive switched back off": the toggle visibly bounced. Receiving is
                // the user's switch; the handshake re-sends cmd_play/cmd_pause per NetClient's intent.
            } else {
                _state = state.buildUpon()
                    .setPlayWhenReady(false, PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                    .build()
                netClient.stop()
                // The stopped client can no longer carry an uplink. Detaching first makes the next
                // send open its own control connection instead of borrowing a dead socket.
                UplinkController.attachClient(null)
                retryScope.coroutineContext.cancelChildren()
                releaseWifiLock()
                // Pause used to leave a playing-but-empty track behind: it kept the audio focus and
                // the output device while the phone was supposed to be silent.
                releaseTrack()
                trackInfo = null
                // Disconnecting must NOT touch the receive toggle: if the user disconnects while
                // receiving, reconnecting should keep receiving. Connection and receive are two
                // independent states — the user has stressed this repeatedly.
                message = context.getString(R.string.label_paused)
            }
        }
    }

    /**
     * Speaker volume. The default implementation only records the value in the player state, so the
     * AudioTrack kept playing at its old level — the slider moved, nothing was heard. This applies it
     * to the live track and remembers it for the next one.
     */
    override fun handleSetVolume(volume: Float): ListenableFuture<*> {
        val v = volume.coerceIn(0f, 1f)
        Log.d(tag, "handleSetVolume $v")
        _uiVolume = v
        runCatching { _audioTrack?.setVolume(v) }
        return immediateVoidFuture()
    }

    /**
     * Latest volume requested by the UI; applied again when a new AudioTrack is built.
     *
     * null = the UI never set one. A plain 1.0f default could not be told apart from "the user set
     * 100 %", so a leftover stored value (an older install saved 0.4) would override the slider.
     */
    @Volatile
    private var _uiVolume: Float? = null

    override fun handleStop(): ListenableFuture<*> {
        Log.d(tag, "handleStop")
        _state = _initState.buildUpon()
            .setPlaybackState(STATE_IDLE)
            .setPlayWhenReady(false, PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .build()
        netClient.stop()
        // Same reason as the pause path: a stopped client must not be handed to the uplink.
        UplinkController.attachClient(null)
        retryScope.coroutineContext.cancelChildren()
        releaseWifiLock()
        // A stopped player must not keep the track open: it held the audio focus and the output
        // device, and the Audio page kept showing the format of a stream that is no longer running.
        releaseTrack()
        trackInfo = null
        // Same as pause: disconnecting does not touch the receive toggle; the intent is kept so the
        // next connection pushes accordingly.
        message = context.getString(R.string.label_stopped)
        return immediateVoidFuture()
    }

    override fun handleRelease(): ListenableFuture<*> {
        Log.d(tag, "handleRelease")
        scope.cancel()
        netClient.stop()
        UplinkController.attachClient(null)
        retryScope.cancel()
        releaseWifiLock()
        releaseTrack()
        trackInfo = null
        setReceivingState(false)
        _state = State.Builder().build()
        return immediateVoidFuture()
    }

    /**
     * Toggles only "take audio", never the connection. The connection is built by
     * [handleSetPlayWhenReady], which has already negotiated the format and obtained the playback id;
     * this merely sends the PC cmd_play / cmd_pause — while connected but not receiving, the PC pushes
     * nothing and TCP plus heartbeats continue. The phone's AudioTrack also stays, so re-enabling does
     * not renegotiate.
     */
    fun setReceiving(on: Boolean) {
        // adb reverse forwards tcp: only, while downlink audio is UDP, so PC → phone cannot arrive on
        // that link at all. Rather than a silent switch, say so immediately and leave the toggle off.
        if (on && netClient.isUdpUnreachable) {
            message = context.getString(R.string.label_receive_needs_udp)
            setReceivingState(false)
            refreshInjectionGate()
            netClient.setReceivingAsync(false)
            invalidateState()
            return
        }
        setReceivingState(on)
        _jitter?.reset()
        refreshInjectionGate()
        // Wake the sink out of its idle wait (receiving was off) or its empty-buffer poll so the
        // toggle applies without waiting for the wait timeout.
        _sink?.wake()
        netClient.setReceivingAsync(on)
        invalidateState()
    }

    /** Tears down the effect and the track; both are recreated on the next format announcement. */
    private fun releaseTrack() {
        // Stop the adaptive buffer first: it holds the track reference and must not probe a released track.
        _adaptiveBuffer = null
        _loudnessEnhancer?.let { enhancer -> runCatching { enhancer.release() } }
        _loudnessEnhancer = null

        val sink = _sink
        _sink = null
        val jitter = _jitter
        _jitter = null
        val decoder = _opusDecoder
        _opusDecoder = null
        if (sink != null) {
            // The sink thread owns both the AudioTrack and the Opus decoder: requestStop() pauses
            // (wakes a blocking write), then the thread releases the track and closes the decoder
            // in its finally block when it exits. Closing the decoder here raced the sink's
            // decode/decodePlc calls (use-after-free of the native OpusDecoder).
            sink.requestStop()
            sink.join(300)
            _audioTrack = null
            jitter?.reset()
            return
        }
        _audioTrack?.let { track ->
            runCatching {
                track.pause()
                track.flush()
                track.release()
            }
        }
        _audioTrack = null
        jitter?.reset()
        runCatching { decoder?.close() }
    }

    /**
     * Builds the track with the requested buffer multiple, stepping down to 1x when the system
     * refuses. Why step down: `setBufferSizeInBytes` requires a multiple of the frame size
     * (minBufferSize is aligned) but some devices also reject it against an internal cap, throwing
     * `IllegalArgumentException("Invalid audio buffer size")`. With a single attempt, a user pulling
     * the buffer slider to 8x against stutter got no playback at all — worse than stutter. Now a
     * refusal falls back toward the minimum buffer: a bit more latency, but sound.
     *
     * @return null when even 1x cannot be built (the format really is unsupported).
     */
    private fun buildTrackWithBufferFallback(
        attributes: AudioAttributes,
        audioFormat: AudioFormat,
        minBufferSize: Int,
        bufferScale: Int,
    ): AudioTrack? {
        // Walk from the requested multiple down to 1x; null only when 1x fails too.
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

    /**
     * v2 sink: pops frames from the jitter buffer at the sound-card pace, decodes Opus when
     * negotiated, feeds the injection queue and writes 16-bit PCM to the AudioTrack with
     * WRITE_BLOCKING. One dedicated THREAD_PRIORITY_AUDIO thread; the receiver thread never
     * touches the AudioTrack.
     */
    private inner class MediaSinkThread(
        private val track: AudioTrack,
        private val jitter: JitterBuffer,
        private val decoder: OpusCodec.Decoder?,
        private val isOpus: Boolean,
        private val frameFrames: Int,
        private val pcmFrameBytes: Int,
        private val wireBytes: Int = 2,
        private val wireIsFloat: Boolean = false,
    ) {
        @Volatile
        private var running = true
        private var thread: Thread? = null
        private val direct = ByteBuffer.allocateDirect(4096).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        private val outPcm = ByteArray(pcmFrameBytes)
        private val plcPcm = ByteArray(pcmFrameBytes)
        private val shortBuf = if (isOpus) ShortArray(frameFrames * 2) else ShortArray(0)
        private var lastPcmLen = 0
        private var plcGain = 1.0f
        /** Consecutive concealed frame slots since the last real frame (for the 40 ms PLC cap). */
        private var missingFrames = 0
        private val frameNs = ((frameFrames * 1_000_000_000L) / 48_000L).coerceAtLeast(1_000_000L)
        private var nextDueNs = 0L
        private var lastOutputNs = 0L
        private var statsAtNs = 0L
        /** Monitor the idle (not receiving) branch waits on; see [wake]. */
        private val wakeLock = java.lang.Object()

        fun start() {
            thread = Thread({
                runCatching {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
                }
                run()
            }, "audiodrop-sink").apply { start() }
        }

        /** Stops the loop; pause() wakes a blocking write. The thread releases the track on exit. */
        fun requestStop() {
            running = false
            runCatching { track.pause() }
            wake()
        }

        /**
         * Wakes the loop from its idle wait. Called when receiving is toggled on/off and on stop:
         * while `receiving` is false the loop used to sleep 2 ms in a loop (~500 wakeups/s for as
         * long as the phone stayed connected but idle), now it blocks here until this fires.
         */
        fun wake() {
            synchronized(wakeLock) { wakeLock.notifyAll() }
        }

        fun join(timeoutMs: Long) {
            thread?.let { t ->
                if (t !== Thread.currentThread()) {
                    runCatching { t.join(timeoutMs) }
                }
            }
        }

        private fun samplesToPcm(shorts: ShortArray, sampleCount: Int, maxBytes: Int = pcmFrameBytes): Int {
            val n = minOf(sampleCount, shorts.size, maxBytes / 2)
            var q = 0
            for (i in 0 until n) {
                val v = shorts[i].toInt()
                outPcm[q++] = (v and 0xFF).toByte()
                outPcm[q++] = ((v shr 8) and 0xFF).toByte()
            }
            return q
        }

        private fun fadePcm(gain: Float): Int {
            var q = 0
            val n = minOf(lastPcmLen, plcPcm.size) / 2
            for (i in 0 until n) {
                val v = ((plcPcm[i * 2].toInt() and 0xFF) or (plcPcm[i * 2 + 1].toInt() shl 8))
                val f = (v * gain).toInt()
                outPcm[q++] = (f and 0xFF).toByte()
                outPcm[q++] = ((f shr 8) and 0xFF).toByte()
            }
            return q
        }

        /**
         * Converts one wire PCM payload (8/16/24/32-bit or float32, stereo LE) into the 16-bit
         * PCM buffer shared by AudioTrack and injection. 16-bit is a straight copy; other
         * depths are converted here so playback and injection stay on one 16-bit path.
         */
        private fun convertWirePcm(src: ByteArray, off: Int, len: Int): Int {
            if (wireBytes == 2 && !wireIsFloat) {
                val n = minOf(len, outPcm.size)
                System.arraycopy(src, off, outPcm, 0, n)
                return n
            }
            val samples = when (wireBytes) {
                1 -> len
                3 -> len / 3
                4 -> len / 4
                else -> len / 2
            }
            val n = minOf(samples, outPcm.size / 2)
            var q = 0
            for (i in 0 until n) {
                val s: Int = when (wireBytes) {
                    1 -> {
                        val u = src[off + i].toInt() and 0xFF
                        (u - 128) shl 8
                    }
                    3 -> {
                        val p = off + i * 3
                        var v = (src[p].toInt() and 0xFF) or
                            ((src[p + 1].toInt() and 0xFF) shl 8) or
                            ((src[p + 2].toInt() and 0xFF) shl 16)
                        v = (v shl 8) shr 8 // sign-extend 24 -> 32
                        v shr 8
                    }
                    4 -> {
                        val p = off + i * 4
                        val raw = (src[p].toInt() and 0xFF) or
                            ((src[p + 1].toInt() and 0xFF) shl 8) or
                            ((src[p + 2].toInt() and 0xFF) shl 16) or
                            ((src[p + 3].toInt() and 0xFF) shl 24)
                        if (wireIsFloat) {
                            val f = java.lang.Float.intBitsToFloat(raw).coerceIn(-1f, 1f)
                            Math.round(f * 32767f).coerceIn(-32768, 32767)
                        } else {
                            raw shr 16
                        }
                    }
                    else -> 0
                }
                outPcm[q++] = (s and 0xFF).toByte()
                outPcm[q++] = ((s shr 8) and 0xFF).toByte()
            }
            return q
        }

        private fun run() {
            try {
                val now0 = System.nanoTime()
                nextDueNs = now0
                lastOutputNs = now0
                statsAtNs = now0
                while (running) {
                    if (!receiving) {
                        jitter.reset()
                        missingFrames = 0
                        // Block until setReceiving(true) / requestStop() wakes us (or a 500 ms
                        // safety timeout) instead of polling every 2 ms for the whole time the
                        // phone is connected with receiving switched off.
                        var interrupted = false
                        synchronized(wakeLock) {
                            if (running && !receiving) {
                                try {
                                    wakeLock.wait(500L)
                                } catch (_: InterruptedException) {
                                    interrupted = true
                                }
                            }
                        }
                        if (interrupted) {
                            break
                        }
                        val resumedAt = System.nanoTime()
                        nextDueNs = resumedAt
                        lastOutputNs = resumedAt
                        continue
                    }
                    val missingBefore = jitter.missing
                    // Once a stream is running poll briefly so gaps/PLC stay on time; before the
                    // first frame (pre-buffer / PC silent) a longer wait costs nothing because
                    // push() notifies the lock immediately, and avoids 500 wakeups/s when idle.
                    val frame = jitter.poll(if (jitter.isStarted()) 2L else 20L)
                    val now = System.nanoTime()
                    var pcmLen = 0

                    if (frame != null) {
                        if (isOpus) {
                            val dec = decoder
                            if (dec != null) {
                                val n = dec.decode(frame.payload, 0, frame.payloadLen, shortBuf, frameFrames)
                                if (n > 0) {
                                    pcmLen = samplesToPcm(shortBuf, n * 2)
                                }
                            }
                        } else if (frame.payloadLen > 0) {
                            pcmLen = convertWirePcm(frame.payload, 0, frame.payloadLen)
                        }
                        if (pcmLen > 0) {
                            System.arraycopy(outPcm, 0, plcPcm, 0, pcmLen)
                            lastPcmLen = pcmLen
                            plcGain = 1.0f
                            missingFrames = 0
                        }
                    }

                    if (pcmLen == 0) {
                        // Conceal only when this frame slot is actually due. Two cases:
                        //  - jitter.poll saw a gap and advanced nextSeq (missing counter grew):
                        //    output one PLC/silence slot now, paced to nextDueNs below;
                        //  - the buffer is briefly empty: wait until one frame period has passed
                        //    since the last output before emitting concealment.
                        if (jitter.isActive()) {
                            val gapSlot = jitter.missing > missingBefore
                            val due = gapSlot || (now - lastOutputNs >= frameNs)
                            if (due) {
                                if (!gapSlot) {
                                    // Buffer ran dry for a whole frame period: this is a
                                    // time-based concealment slot. Advance the jitter sequence
                                    // so a packet arriving right after is not treated as
                                    // another missing frame (which doubled post-outage delay).
                                    jitter.noteConcealedSlot()
                                }
                                missingFrames++
                                // After 40 ms of continuous loss output silence; counting missing
                                // slots (not wall time since last output, which resets every
                                // concealed frame) is what makes the cap actually trigger.
                                val gapMs = missingFrames * jitter.frameMs
                                if (gapMs <= 40f && lastPcmLen > 0) {
                                    plcGain = maxOf(0.25f, plcGain * 0.85f)
                                    if (isOpus && decoder != null) {
                                        val n = decoder.decodePlc(shortBuf, frameFrames)
                                        pcmLen = if (n > 0) samplesToPcm(shortBuf, n * 2) else fadePcm(plcGain)
                                    } else {
                                        pcmLen = fadePcm(plcGain)
                                    }
                                } else {
                                    java.util.Arrays.fill(outPcm, 0, pcmFrameBytes, 0)
                                    pcmLen = pcmFrameBytes
                                }
                            } else {
                                continue
                            }
                        } else {
                            continue
                        }
                    }

                    // Re-anchor when idle (pre-buffer wait or a pause) left the due time in the
                    // past: without this the first frames after pre-buffering burst into
                    // AudioTrack and stay buffered there, permanently adding up to the configured
                    // pre-buffer duration to output latency. A normal write only shifts the due
                    // time by one frame, so steady-state cadence is untouched.
                    if (nextDueNs < now - frameNs) {
                        nextDueNs = now
                    }

                    // Pace at real time: AudioTrack blocking already throttles speaker output,
                    // explicit pacing also keeps inject-only and PLC bursts from running ahead.
                    while (running && System.nanoTime() < nextDueNs) {
                        val remain = nextDueNs - System.nanoTime()
                        if (remain > 1_500_000L) {
                            Thread.sleep((remain / 1_000_000L) - 1)
                        } else if (remain > 0) {
                            Thread.yield()
                        }
                    }
                    if (!running) {
                        break
                    }

                    if (feedInjection && InjectRuntime.isAttached) {
                        InjectRuntime.feed(outPcm, 0, pcmLen)
                    }
                    if (wantsSpeaker) {
                        // Audio page → speaker switches. The v2 sink (default PCM v2 and Opus) used
                        // to write the decoded frame straight to AudioTrack, so the four speaker
                        // switches only did anything on the legacy v1 path — a silently dead switch
                        // on the default protocol. Process the 16-bit stereo frame in place AFTER
                        // injection was fed (the mic path has its own Dsp.mic switches and must
                        // stay unprocessed here).
                        if (pcmLen >= 4 && Dsp.speaker.active) {
                            Dsp.speaker.process(outPcm, pcmLen / 4)
                        }
                        direct.clear()
                        direct.put(outPcm, 0, pcmLen)
                        direct.flip()
                        while (direct.hasRemaining() && running) {
                            val written = runCatching {
                                track.write(direct, direct.remaining(), AudioTrack.WRITE_BLOCKING)
                            }.getOrElse { t ->
                                Log.w(tag, "v2 track.write failed: ${t.message}")
                                -1
                            }
                            if (written < 0) {
                                droppedBytes += direct.remaining()
                                break
                            }
                            if (written == 0) {
                                Thread.sleep(1)
                            }
                        }
                    }

                    lastOutputNs = System.nanoTime()
                    nextDueNs += frameNs
                    if (nextDueNs < lastOutputNs - 100_000_000L) {
                        nextDueNs = lastOutputNs
                    }

                    if (lastOutputNs - statsAtNs >= 1_000_000_000L) {
                        statsAtNs = lastOutputNs
                        val bufferedDeci = jitter.bufferedDeciMs()
                        val buffered = bufferedDeci / 10
                        val late = jitter.late
                        val plc = jitter.plc
                        val lost = jitter.missing
                        // Field 0 is buffered ms in tenths (PC drift loop); field 5 is the
                        // configured jitter target ms. Old PCs only store these; old phones send
                        // 0 in field 5, which disables the PC drift controller.
                        netClient.sendStatsReport(
                            intArrayOf(bufferedDeci, jitter.jitterUs, late, plc, lost, jitter.targetMs)
                        )
                        scope.launch {
                            AudioPlayer.trackInfo = AudioPlayer.trackInfo?.copy(
                                jitterMs = buffered,
                                late = late,
                                plc = plc,
                                lost = lost,
                            )
                        }
                    }
                }
            } catch (t: Throwable) {
                // An exception ends the loop for good: record that so nothing waits on `running`.
                running = false
                Log.w(tag, "v2 sink stopped: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                // Owned release: the main thread never releases this track or this decoder
                // concurrently. Always release, even when the loop exited through the catch: an
                // unreleased AudioTrack held the audio focus and an output device until GC, and
                // the decoder must be closed on the thread that used it.
                runCatching { track.pause() }
                runCatching { track.stop() }
                runCatching { track.release() }
                Log.i(tag, "v2 sink track released")
                runCatching { decoder?.close() }
            }
        }
    }

    inner class NetClientCallBack : NetClient.Callback {
        private val tag = NetClientCallBack::class.simpleName

        override val scope: CoroutineScope = MainScope() + CoroutineName("NetClientCallbackScope")

        /** Cleared by [failPlayback] so NetClient never asks the PC to start into a dead session. */
        override var formatAccepted: Boolean = true
            private set

        override suspend fun log(message: String) {
//            Log.d(tag, "logMessage: $message")
            AudioPlayer.message = message
        }

        override suspend fun onReceiveAudioFormat(format: Client.AudioFormat) {
            // Every connection announces the format again; assume success until a step proves
            // otherwise, or a stale false from the previous session would block this one.
            formatAccepted = true
            val encoding = when (format.encoding) {
                Client.AudioFormat.Encoding.ENCODING_PCM_FLOAT -> AudioFormat.ENCODING_PCM_FLOAT
                Client.AudioFormat.Encoding.ENCODING_PCM_8BIT -> AudioFormat.ENCODING_PCM_8BIT
                Client.AudioFormat.Encoding.ENCODING_PCM_16BIT -> AudioFormat.ENCODING_PCM_16BIT
                Client.AudioFormat.Encoding.ENCODING_PCM_24BIT -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    AudioFormat.ENCODING_PCM_24BIT_PACKED
                } else {
                    AudioFormat.ENCODING_INVALID
                }

                Client.AudioFormat.Encoding.ENCODING_PCM_32BIT -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    AudioFormat.ENCODING_PCM_32BIT
                } else {
                    AudioFormat.ENCODING_INVALID
                }

                else -> {
                    AudioFormat.ENCODING_INVALID
                }
            }

            val channelMask = when (format.channels) {
                1 -> AudioFormat.CHANNEL_OUT_MONO
                2 -> AudioFormat.CHANNEL_OUT_STEREO
                3 -> AudioFormat.CHANNEL_OUT_STEREO or AudioFormat.CHANNEL_OUT_FRONT_CENTER
                4 -> AudioFormat.CHANNEL_OUT_QUAD
                5 -> AudioFormat.CHANNEL_OUT_QUAD or AudioFormat.CHANNEL_OUT_FRONT_CENTER
                6 -> AudioFormat.CHANNEL_OUT_5POINT1
                7 -> AudioFormat.CHANNEL_OUT_5POINT1 or AudioFormat.CHANNEL_OUT_BACK_CENTER
                8 -> AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
                else -> AudioFormat.CHANNEL_INVALID
            }

            Log.i(
                tag,
                "encoding: $encoding, channelMask: $channelMask, sampleRate: ${format.sampleRate}"
            )

            InjectRuntime.setSourceFormat(encoding, format.channels, format.sampleRate)
            droppedBytes = 0

            val minBufferSize =
                AudioTrack.getMinBufferSize(format.sampleRate, channelMask, encoding)
            if (minBufferSize <= 0) {
                // The device cannot open this combination at all (e.g. the PC was switched to 96 kHz,
                // or to 24-bit on a pre-Android-12 phone). This is a user-visible condition, not a
                // programming error: throwing here escaped through the callback's `launch {}` into
                // the default uncaught-exception handler and took the whole app down.
                Log.e(tag, "getMinBufferSize=$minBufferSize for enc=$encoding ch=$channelMask sr=${format.sampleRate}")
                failPlayback(context.getString(R.string.label_unsupported_format))
                return
            }

            Log.i(tag, "min buffer size: $minBufferSize bytes")

            val audioConfig = context.audioConfigDataStore.data.first()

            val bufferScale =
                (audioConfig[floatPreferencesKey(AudioConfigKeys.BUFFER_SCALE)] ?: context.getFloat(
                    R.string.default_buffer_scale
                )).toInt().coerceAtLeast(1)
            Log.i(tag, "buffer scale: $bufferScale")

            // Settings → playback & connection → low-latency mode. PERFORMANCE_MODE_NONE (the default) routes through the
            // system mixer, which is the single largest latency term on Android — Google measures
            // ~205 ms in that mode against ~20 ms when every low-latency recommendation is followed.
            // The setting defaults to on; if the device refuses the mode the builder throws and we
            // fall back to the plain track instead of going silent.
            val lowLatency = context.appSettingsDataStore.data.first()[
                booleanPreferencesKey(AppSettingsKeys.LOW_LATENCY)
            ] ?: context.getBoolean(R.bool.default_low_latency)

            // Every reconnect re-announces the format, so a fresh track replaces the old one. Without
            // this the previous AudioTrack and its effect leaked on each drop — two handles per
            // reconnect, and Android caps the number of open tracks per process.
            releaseTrack()

            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .apply {
                    // This plays the PC's sound as-is. On 12L+ the default AUTO re-applies HRTF/upmix
                    // on spatial-audio headphones — extra processing that also alters the waveform.
                    // Turn it off explicitly.
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S_V2) {
                        setSpatializationBehavior(AudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER)
                    }
                }
                .build()
            val audioFormat = AudioFormat.Builder()
                .setEncoding(encoding)
                .setChannelMask(channelMask)
                .setSampleRate(format.sampleRate)
                .build()

            // Try the low-latency path first, then the plain one. The fallback is not cosmetic: on
            // devices that only support fast tracks at 48 kHz or through specific channel masks,
            // asking for LOW_LATENCY throws UnsupportedOperationException and the old code had no
            // second chance. setPerformanceMode itself only exists from API 26, while minSdk is 24,
            // so the call also has to be gated by the version or it is a NoSuchMethodError there.
            // The low-latency track always uses the MINIMUM buffer, never × bufferScale: the slider
            // exists to cure stutter, but a fast track's latency advantage depends entirely on the
            // minimal buffer — at 10x it is no longer a low-latency track, just a big buffer wearing
            // the LOW_LATENCY name with worse latency than a plain 1x. The multiple therefore applies
            // only to the fallback normal track, where a larger buffer genuinely absorbs jitter.
            // A built low-latency track only counts when Android really kept it on the fast path
            // (getPerformanceMode() == LOW_LATENCY). Some devices accept the builder request but
            // silently hand back a normal track; keeping that track ignored bufferScale and the
            // adaptive buffer (they are only enabled on a normal track) while the 声音 page honestly
            // showed "fallback". Release it and build the real normal fallback instead.
            val lowLatencyCandidate = if (lowLatency && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching {
                    AudioTrack.Builder()
                        .setAudioAttributes(attributes)
                        .setAudioFormat(audioFormat)
                        .setBufferSizeInBytes(minBufferSize)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                        .build()
                }.onFailure { Log.w(tag, "low-latency track refused: ${it.message}") }
                    .getOrNull()
                    ?.takeIf { it.state == AudioTrack.STATE_INITIALIZED }
                    ?: run {
                        Log.i(tag, "low-latency track unavailable; falling back to a normal track")
                        null
                    }
            } else {
                null
            }
            val lowLatencyGranted = lowLatencyCandidate != null &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                runCatching { lowLatencyCandidate.performanceMode }
                    .getOrDefault(AudioTrack.PERFORMANCE_MODE_NONE) ==
                AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
            if (lowLatencyCandidate != null && !lowLatencyGranted) {
                Log.w(tag, "low-latency track granted, but the system chose a normal path; rebuilding normal track")
                runCatching { lowLatencyCandidate.release() }
            }
            val track = if (lowLatencyGranted) lowLatencyCandidate else null
            // `track != null` now means the fast path is really active.
            val usedLowLatency = track != null
            // Only build the fallback when the low-latency track was not granted. The old code
            // built it unconditionally and then never used it when `track != null`: every
            // reconnect left a second AudioTrack to the garbage collector, and until that
            // finalizer ran the process held two native tracks for one stream.
            val plainTrack = if (track == null) {
                buildTrackWithBufferFallback(
                    attributes, audioFormat, minBufferSize, bufferScale
                ) ?: run {
                    // Not even the minimum buffer can be built: the format really is unsupported; report it as such.
                    failPlayback(context.getString(R.string.label_unsupported_format))
                    return
                }
            } else {
                null
            }
            _audioTrack = track ?: plainTrack!!

            // Adaptive buffer: shrink the effective buffer at runtime to the smallest no-stutter
            // value. This solves "what should the buffer multiple be", which no user can judge — the
            // right value depends on this device's CPU, competing tasks and Wi-Fi jitter. Since API 24
            // setBufferSizeInFrames / getUnderrunCount allow shrinking without rebuilding the track,
            // backing off on underrun — exactly what the platform docs recommend. Low-latency tracks
            // already sit at the minimum buffer with nothing to shrink, so normal tracks only.
            _adaptiveBuffer = if (track == null) {
                val systemFrames = runCatching { _audioTrack!!.bufferSizeInFrames }.getOrDefault(0)
                // minBufferSize is in bytes and is the "minimum usable" amount; convert to frames as the floor.
                val frameBytes = bytesPerFrameFor(encoding, format.channels)
                val onePeak = if (frameBytes > 0) minBufferSize / frameBytes else 0
                if (systemFrames > 0 && onePeak > 0 && systemFrames > onePeak) {
                    AdaptiveBuffer(
                        _audioTrack!!,
                        maxFrames = systemFrames,
                        minFrames = onePeak,
                    )
                } else {
                    null
                }
            } else {
                null
            }
            Log.i(tag, "adaptive buffer enabled: ${_adaptiveBuffer != null}")

            // Publish what the device actually did, for the status card on the Audio page. The buffer
            // is read back from the live track: setBufferSizeInBytes is a request, and Android rounds
            // it up to the device period, so the requested number is not what is really there.
            //
            // Bytes per sample must follow the actual encoding: 8-bit is 1 byte/sample, 24-bit is 3.
            // The old "2 for 16-bit, 4 for everything else" overstated an 8-bit buffer 4×, displaying
            // a 64 ms buffer as 256 ms.
            val bytesPerSample = when (encoding) {
                AudioFormat.ENCODING_PCM_8BIT -> 1
                AudioFormat.ENCODING_PCM_16BIT -> 2
                AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
                else -> 4
            }
            val bytesPerFrame = bytesPerSample * format.channels.coerceAtLeast(1)
            val actualBufferBytes = runCatching {
                audioTrack.bufferSizeInFrames * bytesPerFrame
            }.getOrDefault(minBufferSize * bufferScale)

            prebufferMs = (audioConfig[floatPreferencesKey(AudioConfigKeys.PREBUFFER_MS)]
                ?: context.getFloat(R.string.default_prebuffer_ms)).toInt().coerceIn(0, 300)
            Log.i(tag, "prebuffer: ${prebufferMs}ms")

            // The UI volume wins, but only once the user has actually moved a slider. Before that
            // the stored value is the starting point, so an existing install keeps its level.
            val stored = audioConfig[floatPreferencesKey(AudioConfigKeys.VOLUME)]
                ?: context.getFloat(R.string.default_volume)
            val volume = _uiVolume ?: stored
            Log.i(tag, "volume: $volume (ui=$_uiVolume stored=$stored)")
            audioTrack.setVolume(volume)

            val loudnessEnhancerGain =
                (audioConfig[floatPreferencesKey(AudioConfigKeys.LOUDNESS_ENHANCER)]
                    ?: context.getFloat(R.string.default_loudness_enhancer)).toInt()
            Log.i(tag, "loudness enhancer: ${loudnessEnhancerGain}mB")
            if (loudnessEnhancerGain > 0) {
                // Attaching an effect knocks the track off the fast track: the effect chain must run
                // through AudioFlinger's effect path, and a fast track is by definition effect-free.
                // "Low latency" and "loudness boost" are thus mutually exclusive at the platform level
                // — the UI must reflect that or users believe both are active. usedLowLatency below is
                // re-read after attaching, and reported honestly.
                runCatching {
                    _loudnessEnhancer = LoudnessEnhancer(audioTrack.audioSessionId)
                    loudnessEnhancer.setTargetGain(loudnessEnhancerGain)
                    loudnessEnhancer.setEnabled(true)
                }.onFailure {
                    Log.w(tag, "LoudnessEnhancer unavailable: ${it.javaClass.simpleName}: ${it.message}")
                    _loudnessEnhancer = null
                }
            }

            // Re-read the performance mode after attaching the effect: an effect demotes a fast track
            // to a normal one, invalidating the earlier value. The UI shows whether low latency is
            // really still active based on this.
            val effectiveLowLatency = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                runCatching { audioTrack.performanceMode }
                    .getOrDefault(AudioTrack.PERFORMANCE_MODE_NONE) ==
                AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
            if (loudnessEnhancerGain > 0 && usedLowLatency && !effectiveLowLatency) {
                Log.w(
                    tag,
                    "loudness enhancer disabled the low-latency path " +
                        "(an audio effect always routes through the mixer)"
                )
            }

            // The status card is published only after the effect is attached: lowLatencyActive must be
            // the FINAL answer, else the UI would keep showing "low latency enabled" after the boost.
            trackInfo = TrackInfo(
                encoding = encoding,
                channels = format.channels,
                sampleRate = format.sampleRate,
                bufferBytes = actualBufferBytes,
                lowLatencyRequested = lowLatency,
                lowLatencyActive = effectiveLowLatency,
            )

            // Start the media track only when the speaker is wanted. In inject mode it stays STOPPED:
            // no mixing slot occupied, and AudioFlinger holds no output-thread wakelock for "a playing track".
            if (wantsSpeaker) {
                audioTrack.play()
            }
            initPrebuffer()
        }

        /** v2 format: 48 kHz / stereo with negotiated bit depth, frame length and codec. */
        override suspend fun onReceiveFormatV2(format: Client.AudioFormat) {
            formatAccepted = true
            val isOpus = format.codec == Client.AudioFormat.Codec.CODEC_OPUS
            val codecName = if (isOpus) "opus" else "pcm"
            // PCM bit depth chosen on the PC. Opus always decodes to 16-bit PCM, so the wire
            // format only applies to codec == PCM. The phone still writes 16-bit AudioTrack
            // and feeds 16-bit to injection; other depths are converted in the sink thread.
            val wireEncoding = if (isOpus) {
                WirePcmFormat(2, false, "16-bit")
            } else {
                when (format.encoding) {
                    Client.AudioFormat.Encoding.ENCODING_PCM_8BIT -> WirePcmFormat(1, false, "8-bit")
                    Client.AudioFormat.Encoding.ENCODING_PCM_24BIT -> WirePcmFormat(3, false, "24-bit")
                    Client.AudioFormat.Encoding.ENCODING_PCM_32BIT -> WirePcmFormat(4, false, "32-bit")
                    Client.AudioFormat.Encoding.ENCODING_PCM_FLOAT -> WirePcmFormat(4, true, "float32")
                    else -> WirePcmFormat(2, false, "16-bit")
                }
            }
            val frameMsX10 = if (isOpus) 100 else if (format.frameMsX10 > 0) format.frameMsX10 else 75
            val frameMs = frameMsX10 / 10f
            val frameFrames = if (isOpus) 480 else 48000 * frameMsX10 / 10000
            Log.i(tag, "v2 format codec=$codecName encoding=${wireEncoding.name} frameMs=$frameMs frames=$frameFrames")
            releaseTrack()

            val trackEncoding = AudioFormat.ENCODING_PCM_16BIT
            InjectRuntime.setSourceFormat(trackEncoding, 2, 48000)
            droppedBytes = 0

            val minBufferSize = AudioTrack.getMinBufferSize(
                48000, AudioFormat.CHANNEL_OUT_STEREO, trackEncoding
            )
            if (minBufferSize <= 0) {
                Log.e(tag, "v2 getMinBufferSize=$minBufferSize")
                failPlayback(context.getString(R.string.label_unsupported_format))
                return
            }

            val audioConfig = context.audioConfigDataStore.data.first()
            val bufferScale =
                (audioConfig[floatPreferencesKey(AudioConfigKeys.BUFFER_SCALE)] ?: context.getFloat(
                    R.string.default_buffer_scale
                )).toInt().coerceAtLeast(1)
            val lowLatency = context.appSettingsDataStore.data.first()[
                booleanPreferencesKey(AppSettingsKeys.LOW_LATENCY)
            ] ?: context.getBoolean(R.bool.default_low_latency)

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
                .setSampleRate(48000)
                .build()

            // Same rule as the v1 path: only take the low-latency builder result when Android
            // actually kept PERFORMANCE_MODE_LOW_LATENCY. Otherwise release it and use the normal
            // fallback built with bufferScale, so the buffer slider is not silently ignored.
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
                attributes, audioFormat, minBufferSize, bufferScale
            ) ?: run {
                failPlayback(context.getString(R.string.label_unsupported_format))
                return
            }
            _audioTrack = track
            _adaptiveBuffer = null

            val stored = audioConfig[floatPreferencesKey(AudioConfigKeys.VOLUME)]
                ?: context.getFloat(R.string.default_volume)
            track.setVolume(_uiVolume ?: stored)

            val loudnessEnhancerGain =
                (audioConfig[floatPreferencesKey(AudioConfigKeys.LOUDNESS_ENHANCER)]
                    ?: context.getFloat(R.string.default_loudness_enhancer)).toInt()
            if (loudnessEnhancerGain > 0) {
                runCatching {
                    _loudnessEnhancer = LoudnessEnhancer(track.audioSessionId)
                    loudnessEnhancer?.setTargetGain(loudnessEnhancerGain)
                    loudnessEnhancer?.setEnabled(true)
                }.onFailure {
                    Log.w(tag, "v2 LoudnessEnhancer unavailable: ${it.message}")
                    _loudnessEnhancer = null
                }
            }
            val effectiveLowLatency = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                runCatching { track.performanceMode }.getOrDefault(AudioTrack.PERFORMANCE_MODE_NONE) ==
                AudioTrack.PERFORMANCE_MODE_LOW_LATENCY

            _opusDecoder?.close()
            _opusDecoder = null
            if (isOpus) {
                if (!OpusCodec.isAvailable(context)) {
                    failPlayback(context.getString(R.string.label_unsupported_format))
                    return
                }
                val dec = runCatching { OpusCodec.Decoder(48000, 2) }.getOrNull()
                if (dec == null) {
                    failPlayback(context.getString(R.string.label_unsupported_format))
                    return
                }
                _opusDecoder = dec
            }

            val pcmFrameBytes = frameFrames * 2 * 2
            val jitterTarget = (audioConfig[floatPreferencesKey(AudioConfigKeys.JITTER_MS)]
                ?: context.getFloat(R.string.default_jitter_ms)).toInt().coerceIn(5, 80)
            // Keep at least 20 ms of headroom above the configured target so the PC's
            // drift controller can see overfill even when the target is at the 80 ms top end.
            val jitterMaxMs = (jitterTarget + 20).coerceIn(80, 120)
            val jitter = JitterBuffer(frameMs, jitterTarget, jitterMaxMs)
            _jitter = jitter
            val sink = MediaSinkThread(track, jitter, _opusDecoder, isOpus, frameFrames, pcmFrameBytes,
                wireEncoding.bytesPerSample, wireEncoding.isFloat)
            _sink = sink

            val actualBufferBytes = runCatching { track.bufferSizeInFrames * 4 }
                .getOrDefault(minBufferSize * bufferScale)
            trackInfo = TrackInfo(
                encoding = trackEncoding,
                channels = 2,
                sampleRate = 48000,
                bufferBytes = actualBufferBytes,
                lowLatencyRequested = lowLatency,
                lowLatencyActive = effectiveLowLatency,
                codec = codecName,
                frameMs = frameMs,
                jitterMs = jitterTarget,
                wireEncoding = wireEncoding.name,
            )
            if (wantsSpeaker) {
                track.play()
            } else {
                track.pause()
            }
            sink.start()
        }

        override fun onReceiveV2Frame(payload: ByteArray, offset: Int, length: Int, header: FrameHeader) {
            val jitter = _jitter
            if (jitter == null) {
                return
            }
            jitter.push(header.seq, header.ts, header.flags, payload, offset, length)
        }

        override suspend fun onPlaybackStarted() {
            reconnectAttempts.set(0)
            _state = state.buildUpon()
                .setPlaybackState(STATE_READY)
                .build()
            invalidateState()
            Log.d(tag, "onPlaybackStarted")
            message = context.getString(R.string.label_started)
        }

        // ---- uplink: deliberately no-ops here.
        //
        // The uplink is not owned by the player. It is started from the send card through
        // AudioPlayer.startUplink(), which drives NetClient directly, so that stopping playback and
        // stopping the uplink stay independent. These three exist only so the interface has a
        // complete implementation if a future caller routes them through the player.
        override suspend fun onUplinkStarted(id: Int) {
            Log.d(tag, "uplink started id=$id")
        }

        override suspend fun onUplinkRejected(reason: Int) {
            Log.w(tag, "uplink rejected reason=$reason")
        }

        override suspend fun onUplinkStopped() {
            Log.d(tag, "uplink stopped by peer")
        }

        /**
         * Stops the session for a condition the user caused and can fix (unsupported format,
         * unwritable track). It replaces `throw`: an exception raised in this callback ran inside a
         * `launch {}` on MainScope, so it reached the default uncaught-exception handler and killed
         * the process instead of showing the reason.
         */
        private suspend fun failPlayback(reason: String) {
            Log.w(tag, "playback stopped: $reason")
            formatAccepted = false
            netClient.stop()
            // Same as the pause path: a stopped client must not stay attached for the uplink to borrow.
            UplinkController.attachClient(null)
            releaseWifiLock()
            releaseTrack()
            trackInfo = null
            droppedBytes = 0
            AudioPlayer.message = reason
            _state = state.buildUpon()
                .setPlayWhenReady(false, PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                .setPlaybackState(Player.STATE_IDLE)
                .build()
            // The session is over; fold the receive state with it — leaving it true shows an on switch with no sound.
            setReceivingState(false)
            netClient.resetReceivingIntent()
            invalidateState()
        }

        /**
         * Settings → playback & connection → jitter buffer (prebuffer).
         *
         * The PC sends bare PCM with no sequence number or timestamp, so a real jitter buffer is
         * impossible without a new wire format. What *is* possible without touching the protocol is
         * to accumulate a few milliseconds before the first write: if the network hitches, that
         * reserve plays out instead of an immediate underrun. Cost is exactly the configured
         * latency, which is why it defaults to 0 (off) and the core path stays untouched.
         */
        private val prebuffer = ArrayDeque<ByteArray>()
        private var prebufferedBytes = 0
        private var prebufferTargetBytes = 0
        private var prebufferReady = false

        /** Read when the track is created; 0 disables the gate entirely. */
        private var prebufferMs = 0

        private fun initPrebuffer() {
            val bytesPerSample = when (audioTrack.format.encoding) {
                AudioFormat.ENCODING_PCM_8BIT -> 1
                AudioFormat.ENCODING_PCM_16BIT -> 2
                AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
                else -> 4
            }
            val bytesPerSec = audioTrack.sampleRate * audioTrack.channelCount * bytesPerSample
            // Read once per connection: changing it needs a stop/start, same as the other tuning rows.
            val ms = prebufferMs
            prebufferTargetBytes = if (ms <= 0) 0 else bytesPerSec * ms / 1000
            prebufferReady = prebufferTargetBytes <= 0
            prebuffer.clear()
            prebufferedBytes = 0
        }

        override suspend fun onReceiveAudioData(audioData: ByteBuffer) {
//            Log.d(tag, "${audioData.remaining()}")
            // Local backstop gate: when receiving is off, drop the whole packet.
            //
            // The PC already decides whether to push per cmd_play/cmd_pause, but that command is
            // asynchronous and the peer may not exist yet during the handshake, so early packets can
            // still arrive. Gate again here so "switch off" always means silence — state and what is
            // heard never diverge.
            if (!receiving) {
                return
            }
            // Tap for injection first: AudioTrack.write() advances the buffer position.
            // Feed only when the receive mode includes injection: in speaker-only mode the injection
            // policy, even alive, must not pour PC sound into target apps' recordings.
            if (feedInjection && InjectRuntime.isAttached) {
                InjectRuntime.feed(audioData)
            }
            // Inject-only, no speaker: skip the speaker path entirely. It used to only check
            // `track == null`, but the media track is built on connect, so in inject mode every packet
            // was still written into a volume-0 track — a wasted write path and mix pass.
            if (!wantsSpeaker) {
                return
            }
            // Track released between packets (stop / reconnect): nothing to write.
            val track = _audioTrack
            if (track == null) {
                return
            }
            // Prebuffer gate: speaker playback only. Injection has its own queue and must stay as
            // immediate as possible, so it is fed above, before this gate.
            if (!prebufferReady) {
                val copy = ByteArray(audioData.remaining())
                audioData.duplicate().get(copy)
                prebuffer.addLast(copy)
                prebufferedBytes += copy.size
                if (prebufferedBytes >= prebufferTargetBytes) {
                    prebufferReady = true
                    Log.i(tag, "prebuffer filled: ${prebufferedBytes} bytes")
                    while (prebuffer.isNotEmpty()) {
                        val chunk = prebuffer.removeFirst()
                        writeSpeakerChunk(chunk, 0, chunk.size)
                    }
                    prebuffer.clear()
                    prebufferedBytes = 0
                }
                return
            }
            // Audio page → speaker: denoise / mono / AGC / room reverb.
            //
            // The DSP works internally on 16-bit interleaved stereo (int16 ±32768). It used to process
            // only when the format was exactly that, so 8-bit or mono users flipping denoise/reverb
            // saw nothing happen — a silently dead switch. Now non-16-bit-stereo streams are converted
            // to the work format, processed, and converted back; 8-bit uses the standard definition
            // (unsigned, 128 = silence), matching Pcm.kt. Conversion runs only when a DSP switch is
            // actually on: with everything off, 8-bit is written directly with zero per-sample loops
            // on the hot path — the premise of "low latency, no processing".
            if (Dsp.speaker.active) {
                val encoding = track.format.encoding
                val channels = track.format.channelCount
                val work = toWorkFormat(audioData, encoding, channels)
                if (work != null) {
                    Dsp.speaker.process(work, work.size / 4)
                    val back = fromWorkFormat(work, encoding, channels)
                    if (back != null) {
                        writeTrack(back, 0, back.size)
                        return
                    }
                }
            }
            writeTrack(audioData, audioData.remaining())
        }

        /**
         * Speaker path for buffered chunks (legacy v1 pre-buffer flush). The normal v1 packet path
         * above applies Dsp.speaker, but the pre-buffer flush wrote raw chunks directly and skipped
         * the DSP for the whole pre-buffered prefix. Same conversion rules as toWorkFormat.
         */
        private suspend fun writeSpeakerChunk(bytes: ByteArray, offset: Int, length: Int) {
            val track = _audioTrack ?: return
            if (Dsp.speaker.active && length > 0) {
                val encoding = track.format.encoding
                val channels = track.format.channelCount
                val work = toWorkFormat(ByteBuffer.wrap(bytes, offset, length), encoding, channels)
                if (work != null) {
                    Dsp.speaker.process(work, work.size / 4)
                    val back = fromWorkFormat(work, encoding, channels)
                    if (back != null) {
                        writeTrack(back, 0, back.size)
                        return
                    }
                }
            }
            writeTrack(bytes, offset, length)
        }

        /**
         * Converts a packet of any PCM format into the DSP work format (16-bit interleaved stereo).
         *
         * null = this format cannot be converted (caller passes it through untouched; the DSP has no
         * effect but the audio stays intact). Already-16-bit-stereo takes the fast path with no
         * action beyond the copy.
         */
        private fun toWorkFormat(src: ByteBuffer, encoding: Int, channels: Int): ByteArray? {
            val n = src.remaining()
            if (n <= 0) {
                return null
            }
            if (encoding == AudioFormat.ENCODING_PCM_16BIT && channels == 2) {
                val out = ByteArray(n)
                src.duplicate().get(out)
                return out
            }
            val bps = when (encoding) {
                AudioFormat.ENCODING_PCM_8BIT -> 1
                AudioFormat.ENCODING_PCM_16BIT -> 2
                AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
                AudioFormat.ENCODING_PCM_FLOAT -> 4
                AudioFormat.ENCODING_PCM_32BIT -> 4
                else -> return null
            }
            if (channels < 1) {
                return null
            }
            val frames = n / (bps * channels)
            if (frames <= 0) {
                return null
            }
            val out = ByteArray(frames * 4)
            val buf = src.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN)
            var o = 0
            for (f in 0 until frames) {
                var l = 0
                var r = 0
                for (c in 0 until channels) {
                    val s = when (encoding) {
                        // 8-bit is unsigned with 128 as silence; <<8 scales it to 16-bit magnitude.
                        AudioFormat.ENCODING_PCM_8BIT -> ((buf.get().toInt() and 0xFF) - 128) shl 8
                        AudioFormat.ENCODING_PCM_16BIT -> buf.short.toInt()
                        AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                            val b0 = buf.get().toInt() and 0xFF
                            val b1 = buf.get().toInt() and 0xFF
                            val b2 = buf.get().toInt()
                            (b0 or (b1 shl 8) or (b2 shl 16)) shr 8
                        }
                        AudioFormat.ENCODING_PCM_FLOAT ->
                            (buf.float.coerceIn(-1f, 1f) * 32767f).toInt()
                        else -> buf.int shr 16
                    }
                    when (c) {
                        0 -> l = s
                        1 -> r = s
                        else -> Unit   // channels beyond two are dropped, matching the injection side's policy
                    }
                }
                if (channels == 1) {
                    r = l
                }
                out[o] = (l and 0xFF).toByte()
                out[o + 1] = ((l shr 8) and 0xFF).toByte()
                out[o + 2] = (r and 0xFF).toByte()
                out[o + 3] = ((r shr 8) and 0xFF).toByte()
                o += 4
            }
            return out
        }

        /** Converts processed work-format audio back to the device's encoding; null when unsupported (caller passes the original packet through). */
        private fun fromWorkFormat(work: ByteArray, encoding: Int, channels: Int): ByteArray? {
            if (encoding == AudioFormat.ENCODING_PCM_16BIT && channels == 2) {
                return work
            }
            val frames = work.size / 4
            if (frames <= 0) {
                return null
            }
            val bps = when (encoding) {
                AudioFormat.ENCODING_PCM_8BIT -> 1
                AudioFormat.ENCODING_PCM_16BIT -> 2
                AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
                AudioFormat.ENCODING_PCM_FLOAT -> 4
                AudioFormat.ENCODING_PCM_32BIT -> 4
                else -> return null
            }
            if (channels < 1) {
                return null
            }
            val out = ByteArray(frames * bps * channels)
            val buf = java.nio.ByteBuffer.wrap(out).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            for (f in 0 until frames) {
                val i = f * 4
                val l = (work[i].toInt() and 0xFF) or (work[i + 1].toInt() shl 8)
                val r = (work[i + 2].toInt() and 0xFF) or (work[i + 3].toInt() shl 8)
                val ls = l.toShort().toInt()
                val rs = r.toShort().toInt()
                for (c in 0 until channels) {
                    // Mono device: fold to (L+R)/2; multichannel: fill L/R in order.
                    val s = when {
                        channels == 1 -> ((ls + rs) / 2)
                        c == 0 -> ls
                        c == 1 -> rs
                        else -> 0
                    }
                    when (encoding) {
                        AudioFormat.ENCODING_PCM_8BIT -> buf.put(((s shr 8) + 128).toByte())
                        AudioFormat.ENCODING_PCM_16BIT -> buf.putShort(s.toShort())
                        AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                            buf.put((s and 0xFF).toByte())
                            buf.put(((s shr 8) and 0xFF).toByte())
                            buf.put(((s shr 16) and 0xFF).toByte())
                        }
                        AudioFormat.ENCODING_PCM_FLOAT -> buf.putFloat(s / 32768f)
                        else -> buf.putInt(s shl 16)
                    }
                }
            }
            return out
        }

        /**
         * Writes to the AudioTrack without silently dropping samples.
         *
         * A single `WRITE_NON_BLOCKING` call returns how many bytes it actually accepted, and the old
         * code ignored that: whenever the track buffer was full the remainder vanished, which is the
         * exact flaw this project set out to fix in audio-share (docs: "samples are silently
         * dropped"). It cannot simply switch to `WRITE_BLOCKING` either — that would stall the UDP
         * read loop, the kernel socket buffer would overflow, and the loss would move from our
         * buffer to the network. So: short bounded retries, then count the drop where it is visible.
         */
        private suspend fun writeTrack(data: ByteBuffer, length: Int) {
            // Snapshot: the main thread may null the field while this runs on the network coroutine.
            val track = _audioTrack ?: return
            var remaining = length
            var attempts = 0
            while (remaining > 0) {
                val written = runCatching {
                    track.write(data, remaining, AudioTrack.WRITE_NON_BLOCKING)
                }.getOrElse { t ->
                    Log.w(tag, "AudioTrack.write failed: ${t.message}")
                    droppedBytes += remaining
                    return
                }
                if (written < 0) {
                    Log.w(tag, "AudioTrack.write error $written")
                    droppedBytes += remaining
                    return
                }
                remaining -= written
                if (remaining <= 0) {
                    // Whole packet written: the adaptive buffer uses this to judge "still writing healthily".
                    _adaptiveBuffer?.onWritten()
                    return
                }
                // Buffer full. Give the device a couple of periods to drain before trying again;
                // after that, drop the rest so the network loop keeps up with the stream.
                if (++attempts > MAX_WRITE_RETRIES) {
                    droppedBytes += remaining
                    Log.w(tag, "AudioTrack full; dropped $remaining bytes (total $droppedBytes)")
                    return
                }
                delay(WRITE_RETRY_MS)
            }
        }

        private suspend fun writeTrack(bytes: ByteArray, offset: Int, length: Int) {
            val track = _audioTrack ?: return
            var done = 0
            var attempts = 0
            while (done < length) {
                val written = runCatching {
                    track.write(bytes, offset + done, length - done, AudioTrack.WRITE_NON_BLOCKING)
                }.getOrElse { t ->
                    Log.w(tag, "AudioTrack.write failed: ${t.message}")
                    droppedBytes += length - done
                    return
                }
                if (written < 0) {
                    Log.w(tag, "AudioTrack.write error $written")
                    droppedBytes += length - done
                    return
                }
                done += written
                if (done >= length) {
                    _adaptiveBuffer?.onWritten()
                    return
                }
                if (++attempts > MAX_WRITE_RETRIES) {
                    droppedBytes += length - done
                    Log.w(tag, "AudioTrack full; dropped ${length - done} bytes (total $droppedBytes)")
                    return
                }
                delay(WRITE_RETRY_MS)
            }
        }

        override suspend fun onError(message: String?, cause: Throwable?) {
            // Zeroing the server handle and stopping the sender. Does NOT touch playback state:
            // whether playback survives is decided below by the reconnect policy.
            UplinkController.onControlLost()
            // switch to retryScope to prevent NetClient cancel callback scope
            retryScope.launch {

                netClient.stop()

                val reason = message ?: cause?.stackTraceToString()

                // Settings → playback & connection → auto-reconnect. Off means the drop is final
                // until the user presses start again, which is what people want when the phone simply
                // walked out of range.
                val appSettings = context.appSettingsDataStore.data.first()
                val autoReconnect = appSettings[booleanPreferencesKey(AppSettingsKeys.AUTO_RECONNECT)]
                    ?: context.getBoolean(R.bool.default_auto_reconnect)
                if (!autoReconnect) {
                    val text = reason.orEmpty()
                    log(text)
                    AudioPlayer.message = text
                    // The drop is final: tear the session down like the pause path (netClient.stop()
                    // already ran above), so the AudioTrack, the Wi-Fi lock, the receive state and
                    // the uplink's borrowed connection do not outlive the connection.
                    UplinkController.attachClient(null)
                    releaseWifiLock()
                    releaseTrack()
                    trackInfo = null
                    setReceivingState(false)
                    netClient.resetReceivingIntent()
                    _state = state.buildUpon()
                        .setPlayWhenReady(false, PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                        .setPlaybackState(Player.STATE_IDLE)
                        .build()
                    invalidateState()
                    return@launch
                }

                // Bounded backoff. The PC being gone used to mean a TCP connect attempt every
                // three seconds for as long as the phone stayed in range — the only unbounded
                // retry loop in the app, and a radio wake every 3 s with the screen off. Keep the
                // first half minute quick (a PC reboot reconnects promptly), then settle at 30 s,
                // which still recovers without the user pressing anything.
                val attempt = reconnectAttempts.incrementAndGet()
                val waitSeconds = when {
                    attempt <= 5 -> 3
                    attempt <= 8 -> 10
                    else -> 30
                }
                log("$reason, ${context.getString(R.string.label_retry).format(waitSeconds)}")
                delay(waitSeconds.seconds)

                _state = state.buildUpon()
                    .setPlayerError(null)
                    .setPlaybackState(Player.STATE_BUFFERING)
                    .build()
                invalidateState()

                val networkConfig = context.networkConfigDataStore.data.first()
                val host = networkConfig[stringPreferencesKey(NetworkConfigKeys.HOST)]
                    ?: context.getString(R.string.default_host)
                val port = context.resolvedPort(networkConfig[intPreferencesKey(NetworkConfigKeys.PORT)])
                netClient.start(
                    host = host,
                    port = port,
                    callback = NetClientCallBack(),
                    // Auto-reconnect: the uplink re-borrows the connection once the new handshake is
                    // done (onError already detached the dead one).
                    onReady = { UplinkController.attachClient(netClient) },
                )
            }
        }
    }

    /**
     * All exceptions in ListenableFuture will be suppressed, need log it
     */
    private fun future(block: suspend CoroutineScope.() -> Unit): ListenableFuture<*> {
        return scope.future {
            try {
                block()
            } catch (e: Exception) {
                Log.e(tag, e.stackTraceToString())
            }
        }
    }

    /**
     * Settings → Wi-Fi high-performance lock. `WIFI_MODE_FULL_HIGH_PERF` keeps the radio out of power save while the
     * screen is off, which is exactly when the jitter spikes. Read at playback start and followed
     * live while a session is active (see the init collector), so toggling it after connecting
     * acquires/releases the lock immediately. [enabledOverride] skips the DataStore read for that
     * live path.
     */
    @Suppress("DEPRECATION")
    private suspend fun applyWifiLock(enabledOverride: Boolean? = null) {
        val enabled = enabledOverride ?: run {
            val settings = context.appSettingsDataStore.data.first()
            settings[booleanPreferencesKey(AppSettingsKeys.WIFI_HIGH_PERF)]
                ?: context.getBoolean(R.bool.default_wifi_high_perf)
        }
        if (!enabled) {
            releaseWifiLock()
            return
        }
        if (_wifiLocks.isNotEmpty()) {
            return
        }
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
            ?: return
        // The switch exists for the screen-off case. On API 29–33 WIFI_MODE_FULL_LOW_LATENCY is
        // only honoured while the app is in the foreground with the screen on, so on its own it
        // does nothing in a pocket; WIFI_MODE_FULL_HIGH_PERF is documented to stay active with the
        // screen off or the app in the background. Acquiring both is the combination the platform
        // documents: LOW_LATENCY while foreground/screen-on, HIGH_PERF otherwise.
        // On 34+ HIGH_PERF is deprecated and automatically replaced by LOW_LATENCY, so the pair
        // collapses to two low-latency locks; the foreground restriction is then unavoidable.
        val locks = mutableListOf<android.net.wifi.WifiManager.WifiLock>()
        fun acquire(mode: Int, name: String) {
            runCatching {
                wifi.createWifiLock(mode, "AudioDrop:$name")
                    .apply { setReferenceCounted(false) }
                    .also {
                        it.acquire()
                        locks += it
                    }
            }.onFailure { Log.w(tag, "wifi lock $name failed: ${it.message}") }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            acquire(android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "low-latency")
        }
        acquire(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "screen-off")
        _wifiLocks = locks
        Log.i(tag, "wifi locks held: ${locks.size}")
    }

    private fun releaseWifiLock() {
        for (lock in _wifiLocks) {
            runCatching { lock.release() }
        }
        _wifiLocks.clear()
    }
}
