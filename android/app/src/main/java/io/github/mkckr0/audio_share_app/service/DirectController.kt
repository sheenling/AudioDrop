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
import android.media.projection.MediaProjection
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.mkckr0.audio_share_app.R
import io.github.mkckr0.audio_share_app.audio.MicCapture
import io.github.mkckr0.audio_share_app.audio.PlaybackCapture
import io.github.mkckr0.audio_share_app.model.DirectRole
import io.github.mkckr0.audio_share_app.model.DirectSessionConfig
import io.github.mkckr0.audio_share_app.model.DirectSettings
import io.github.mkckr0.audio_share_app.model.DirectSettingsStore
import io.github.mkckr0.audio_share_app.model.RelayPublishSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.SecureRandom

/**
 * UI-facing state machine of Direct LAN (ADP/1), same pattern as [RelayController]: Compose state
 * lives here, the foreground service ([DirectService]) runs the session and reports back through
 * the internal `on*` callbacks (always marshalled to the main thread). Persisted fields go through
 * [DirectSettingsStore]. The pairing code is never logged.
 *
 * Unlike the cloud relay there is no master switch and no invite: the Direct tab is always
 * available. A session is either a host (listening for one guest at a time) or a guest (one
 * connection attempt, no automatic reconnect).
 */
object DirectController {
    private const val TAG = "DirectController"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val secureRandom = SecureRandom()

    // ---- persisted fields (direct_config)
    var loaded by mutableStateOf(false); private set
    var host by mutableStateOf(""); private set
    /** Host listen port (the "Host" card). */
    var port by mutableStateOf(DirectProtocol.DEFAULT_PORT.toString()); private set
    /** Guest join port (the "Join" card); independent from the host listen port. */
    var peerPort by mutableStateOf(DirectProtocol.DEFAULT_PORT.toString()); private set
    var code by mutableStateOf(""); private set
    var publishSource by mutableStateOf(RelayPublishSource.OFF); private set
    var injectEnabled by mutableStateOf(false); private set

    // ---- live session state (written from service callbacks on the main thread)
    var state: DirectClient.State by mutableStateOf(DirectClient.State.IDLE); private set
    var lastError: String? by mutableStateOf(null); private set
    var peerDevice: String? by mutableStateOf(null); private set
    var sessionId: Long by mutableStateOf(0L); private set
    var streams: List<RelayStreamInfo> by mutableStateOf(emptyList()); private set
    var publishedStreamId: Int by mutableStateOf(0); private set
    var publishError: String? by mutableStateOf(null); private set
    var listeningError: String? by mutableStateOf(null); private set
    var rttMs: Int by mutableStateOf(-1); private set
    var stats: RelayUiStats by mutableStateOf(RelayUiStats()); private set

    /** Role of the session this app started; null when idle/failed/disconnected. */
    var activeRole: DirectRole? by mutableStateOf(null); private set

    /**
     * True while the service is still finishing a teardown (after a terminal FAILED or
     * disconnect). start/connect are refused and the UI buttons stay disabled until the service
     * reports completion via [onSessionEnded] (or the safety timeout fires). A new start issued
     * after that is never dropped or clobbered by the old teardown.
     */
    var sessionEnding by mutableStateOf(false); private set

    /** 6-digit pairing code shown while hosting (freshly generated on every host start). */
    var hostCode by mutableStateOf(""); private set

    @Volatile
    private var appContextRef: Context? = null

    /**
     * Main-thread intent flag: true from startHost()/connect() until resetSessionState() or a
     * terminal FAILED. Service callbacks arriving after a disconnect are ignored so a late event
     * from the old client can never overwrite the idle screen.
     */
    private var connectedIntent = false

    /** Guards the sessionEnding safety timeout against a newer ending / completion. Main thread only. */
    private var endingToken = 0

    val isHosting: Boolean get() = activeRole == DirectRole.HOST
    val isJoining: Boolean get() = activeRole == DirectRole.GUEST
    val isActive: Boolean get() = activeRole != null

    private fun post(block: suspend () -> Unit) {
        scope.launch { block() }
    }

    fun rememberContext(context: Context) {
        appContextRef = context.applicationContext
    }

    // ------------------------------------------------------------------ loading / persisted fields

    /** Loads persisted state once per process. */
    fun ensureLoaded(context: Context) {
        val app = context.applicationContext
        appContextRef = app
        if (loaded) return
        scope.launch {
            if (loaded) return@launch
            val s = runCatching { DirectSettingsStore.load(app) }.getOrDefault(DirectSettings())
            host = s.host
            port = s.port.filter { it in '0'..'9' }.take(5).ifEmpty { DirectProtocol.DEFAULT_PORT.toString() }
            peerPort = s.peerPort.filter { it in '0'..'9' }.take(5).ifEmpty { DirectProtocol.DEFAULT_PORT.toString() }
            code = s.code.filter { it in '0'..'9' }.take(DirectProtocol.PAIRING_CODE_LENGTH)
            // A MediaProjection grant never survives a process restart: device publishing is off.
            publishSource = if (s.publishSource == RelayPublishSource.DEVICE) RelayPublishSource.OFF else s.publishSource
            injectEnabled = s.injectEnabled
            loaded = true
        }
    }

    private fun saveSettingsAsync(app: Context) {
        val snapshot = DirectSettings(
            host = host,
            port = port,
            peerPort = peerPort,
            code = code,
            publishSource = publishSource,
            injectEnabled = injectEnabled,
        )
        scope.launch { runCatching { DirectSettingsStore.save(app, snapshot) } }
    }

    fun setHost(context: Context, value: String) {
        val app = context.applicationContext
        appContextRef = app
        host = value.take(128)
        saveSettingsAsync(app)
    }

    fun setPort(context: Context, value: String) {
        val app = context.applicationContext
        appContextRef = app
        port = value.filter { it in '0'..'9' }.take(5)
        saveSettingsAsync(app)
    }

    fun setPeerPort(context: Context, value: String) {
        val app = context.applicationContext
        appContextRef = app
        peerPort = value.filter { it in '0'..'9' }.take(5)
        saveSettingsAsync(app)
    }

    fun setCode(context: Context, value: String) {
        val app = context.applicationContext
        appContextRef = app
        code = value.filter { it in '0'..'9' }.take(DirectProtocol.PAIRING_CODE_LENGTH)
        saveSettingsAsync(app)
    }

    private fun parsePort(text: String): Int? {
        val p = text.trim().toIntOrNull() ?: return null
        return if (p in 1..65535) p else null
    }

    private fun sessionConfig(): DirectSessionConfig? {
        val role = activeRole ?: return null
        return DirectSessionConfig(
            role = role,
            host = host,
            port = parsePort(if (role == DirectRole.HOST) port else peerPort) ?: DirectProtocol.DEFAULT_PORT,
            pairingCode = if (role == DirectRole.HOST) hostCode else code,
            publishSource = publishSource,
            injectEnabled = injectEnabled,
        )
    }

    // ------------------------------------------------------------------ host / join / disconnect

    /** Starts hosting on [portText] with a freshly generated 6-digit pairing code. */
    fun startHost(context: Context, portText: String) {
        val app = context.applicationContext
        appContextRef = app
        post {
            if (activeRole != null || sessionEnding) return@post
            val p = parsePort(portText)
            if (p == null) {
                lastError = app.getString(R.string.direct_error_invalid_port)
                return@post
            }
            port = p.toString()
            saveSettingsAsync(app)
            val generated = DirectProtocol.generatePairingCode(secureRandom)
            hostCode = generated
            activeRole = DirectRole.HOST
            lastError = null
            publishError = null
            listeningError = null
            connectedIntent = true
            clearLiveDisplay()
            // Switch to LISTENING synchronously: the Stop button appears at once and a second tap
            // is rejected by the activeRole guard above. The service callbacks follow asynchronously.
            state = DirectClient.State.LISTENING
            DirectService.startSession(
                app,
                DirectSessionConfig(
                    role = DirectRole.HOST,
                    host = "",
                    port = p,
                    pairingCode = generated,
                    publishSource = publishSource,
                    injectEnabled = injectEnabled,
                ),
            )
        }
    }

    /** Connects as guest to [hostText]:[portText] with the 6-digit [codeText]. */
    fun connect(context: Context, hostText: String, portText: String, codeText: String) {
        val app = context.applicationContext
        appContextRef = app
        post {
            if (activeRole != null || sessionEnding) return@post
            val h = hostText.trim()
            val p = parsePort(portText)
            val c = codeText.trim()
            if (h.isEmpty()) {
                lastError = app.getString(R.string.direct_error_invalid_host)
                return@post
            }
            if (p == null) {
                lastError = app.getString(R.string.direct_error_invalid_port)
                return@post
            }
            if (!DirectProtocol.isValidPairingCode(c)) {
                lastError = app.getString(R.string.direct_error_invalid_code)
                return@post
            }
            host = h
            peerPort = p.toString()
            code = c
            saveSettingsAsync(app)
            hostCode = ""
            activeRole = DirectRole.GUEST
            lastError = null
            publishError = null
            listeningError = null
            connectedIntent = true
            clearLiveDisplay()
            state = DirectClient.State.CONNECTING
            DirectService.startSession(
                app,
                DirectSessionConfig(
                    role = DirectRole.GUEST,
                    host = h,
                    port = p,
                    pairingCode = c,
                    publishSource = publishSource,
                    injectEnabled = injectEnabled,
                ),
            )
        }
    }

    /** Stops hosting or disconnects the guest; resets the screen to idle. */
    fun disconnect(context: Context) {
        val app = context.applicationContext
        appContextRef = app
        post {
            if (activeRole == null && sessionEnding) return@post
            val wasDevice = publishSource == RelayPublishSource.DEVICE
            resetSessionState()
            // Busy until the service confirms its teardown finished: a new start/connect issued
            // after that cannot be dropped or wiped by the old teardown.
            beginSessionEnding()
            if (wasDevice) {
                // A MediaProjection grant is single-use; device publishing is not resumed next time.
                publishSource = RelayPublishSource.OFF
                saveSettingsAsync(app)
            }
            withContext(Dispatchers.IO) { DirectService.stopSession(app) }
        }
    }

    // ------------------------------------------------------------------ live choices

    fun setInjectEnabled(context: Context, on: Boolean) {
        if (on == injectEnabled) return
        val app = context.applicationContext
        appContextRef = app
        injectEnabled = on
        persistAndApply(app)
    }

    /**
     * Publish source selector. MIC needs RECORD_AUDIO (requested by the UI first). DEVICE needs
     * Android 10+ and a live [projection] grant obtained through [prepareProjection] + the system
     * consent dialog; the token's ownership moves to [DirectService] here.
     *
     * Selecting the source that is already selected while connected and not live is an explicit
     * retry (permission granted after a failure, fresh consent for the Device chip, or a
     * capture/encoder that stopped) — never a silent no-op and never dropping a fresh grant.
     */
    fun setPublishSource(context: Context, source: RelayPublishSource, projection: MediaProjection? = null) {
        val app = context.applicationContext
        appContextRef = app
        post {
            val connected = state == DirectClient.State.CONNECTED && activeRole != null
            if (source != RelayPublishSource.OFF && source == publishSource && connected) {
                if (publishedStreamId != 0) {
                    // Already publishing this source: ignore the repeated selection, release any
                    // extra grant the consent dialog produced.
                    runCatching { projection?.stop() }
                    if (projection != null) DirectService.dropProjection(app)
                    return@post
                }
                when (source) {
                    RelayPublishSource.MIC -> {
                        if (!MicCapture.hasPermission(app)) {
                            publishError = app.getString(R.string.direct_publish_need_mic_permission)
                            return@post
                        }
                        if (projection != null) {
                            runCatching { projection.stop() }
                            DirectService.dropProjection(app)
                        }
                        publishError = null
                        DirectService.retryPublish(app)
                    }
                    RelayPublishSource.DEVICE -> {
                        if (!PlaybackCapture.isSupported()) {
                            runCatching { projection?.stop() }
                            DirectService.dropProjection(app)
                            publishError = app.getString(R.string.direct_publish_needs_android10)
                            return@post
                        }
                        if (projection != null && !MicCapture.hasPermission(app)) {
                            runCatching { projection.stop() }
                            DirectService.dropProjection(app)
                            publishError = app.getString(R.string.direct_publish_need_mic_permission)
                            return@post
                        }
                        if (projection != null) {
                            // Fresh grant for the still-selected source: replaces/stops the old
                            // token inside the service and retries with the new one.
                            DirectService.installProjection(app, projection)
                        }
                        // projection == null: the service may still hold a valid grant; if not it
                        // reports the need-projection error through onPublishResult.
                        publishError = null
                        DirectService.retryPublish(app)
                    }
                    RelayPublishSource.OFF -> {}
                }
                return@post
            }
            if (source != RelayPublishSource.OFF) {
                if (!connected) {
                    // Includes the case where the session ended while the consent dialog was open:
                    // release the token AND drop the provisional projection foreground type.
                    runCatching { projection?.stop() }
                    DirectService.dropProjection(app)
                    return@post
                }
                when (source) {
                    RelayPublishSource.MIC -> {
                        if (!MicCapture.hasPermission(app)) {
                            publishError = app.getString(R.string.direct_publish_need_mic_permission)
                            return@post
                        }
                        if (projection != null) {
                            runCatching { projection.stop() }
                            DirectService.dropProjection(app)
                        }
                    }
                    RelayPublishSource.DEVICE -> {
                        if (!PlaybackCapture.isSupported()) {
                            runCatching { projection?.stop() }
                            DirectService.dropProjection(app)
                            publishError = app.getString(R.string.direct_publish_needs_android10)
                            return@post
                        }
                        if (projection == null) {
                            publishError = app.getString(R.string.direct_publish_need_projection)
                            return@post
                        }
                        if (!MicCapture.hasPermission(app)) {
                            runCatching { projection.stop() }
                            DirectService.dropProjection(app)
                            publishError = app.getString(R.string.direct_publish_need_mic_permission)
                            return@post
                        }
                    }
                    RelayPublishSource.OFF -> {}
                }
            }
            if (source == publishSource) {
                runCatching { projection?.stop() }
                if (projection != null) DirectService.dropProjection(app)
                return@post
            }
            if (source == RelayPublishSource.DEVICE && projection != null) {
                DirectService.installProjection(app, projection)
            }
            publishError = null
            publishSource = source
            persistAndApply(app)
        }
    }

    /** Starts the mediaProjection-type foreground declaration and waits until it is ready. */
    suspend fun prepareProjection(context: Context): Boolean = DirectService.prepareProjection(context)

    /** The user did not grant RECORD_AUDIO (needed by both publish sources). */
    fun reportPermissionDenied(context: Context) {
        val app = context.applicationContext
        post { publishError = app.getString(R.string.direct_publish_need_mic_permission) }
    }

    /** The user cancelled or the system refused the screen-capture consent dialog. */
    fun reportProjectionDenied(context: Context) {
        val app = context.applicationContext
        post {
            if (publishSource != RelayPublishSource.DEVICE) {
                publishError = app.getString(R.string.direct_publish_need_projection)
            }
            // prepareProjection() may already have declared the mediaProjection foreground type:
            // drop it again so no dangling projection type stays behind a failed/denied grant.
            DirectService.dropProjection(app)
        }
    }

    /** Drops a provisional mediaProjection foreground type after an unused grant. */
    fun dropProjection(context: Context) {
        DirectService.dropProjection(context.applicationContext)
    }

    private fun persistAndApply(app: Context) {
        val cfg = sessionConfig()
        val snapshot = DirectSettings(
            host = host,
            port = port,
            peerPort = peerPort,
            code = code,
            publishSource = publishSource,
            injectEnabled = injectEnabled,
        )
        scope.launch {
            runCatching { DirectSettingsStore.save(app, snapshot) }
            if (cfg != null) DirectService.updateConfig(app, cfg)
        }
    }

    // ------------------------------------------------------------------ service callbacks

    internal fun onClientState(state: DirectClient.State, error: String?) {
        post {
            if (!connectedIntent) return@post
            val prev = this.state
            this.state = state
            when (state) {
                DirectClient.State.CONNECTED -> lastError = null
                DirectClient.State.IDLE -> {}
                else -> if (error != null) lastError = error
            }
            when (state) {
                DirectClient.State.LISTENING -> {
                    // Host: the guest that was connected/authenticating is gone; keep listening.
                    if (prev == DirectClient.State.CONNECTED || prev == DirectClient.State.AUTHENTICATING) {
                        clearLiveDisplay()
                    }
                }
                DirectClient.State.AUTHENTICATING -> {
                    if (prev == DirectClient.State.LISTENING) {
                        peerDevice = null
                        sessionId = 0
                    }
                }
                DirectClient.State.FAILED, DirectClient.State.IDLE -> {
                    // Terminal for this attempt: the service tears itself down; the user retries.
                    clearLiveDisplay()
                    val wasDevice = publishSource == RelayPublishSource.DEVICE
                    activeRole = null
                    hostCode = ""
                    if (state == DirectClient.State.FAILED) {
                        connectedIntent = false
                        // Stay busy until the service reports its teardown finished; start/connect
                        // are refused while sessionEnding so nothing is issued into the void.
                        beginSessionEnding()
                    }
                    if (wasDevice) {
                        publishSource = RelayPublishSource.OFF
                        appContextRef?.let { app -> saveSettingsAsync(app) }
                    }
                }
                else -> {}
            }
            if (prev != state) Log.d(TAG, "state $prev -> $state")
        }
    }

    /**
     * Called by [DirectService] when a session teardown finished (posted to the main thread):
     * clears the [sessionEnding] busy guard so the next start/connect can proceed.
     */
    internal fun onSessionEnded() {
        post { clearSessionEnding() }
    }

    internal fun onReady(peerDevice: String, sessionId: Long) {
        post {
            if (!connectedIntent) return@post
            this.peerDevice = peerDevice
            this.sessionId = sessionId
            this.state = DirectClient.State.CONNECTED
            this.lastError = null
        }
    }

    internal fun onStreamsChanged(streams: List<RelayStreamInfo>) {
        post {
            if (!connectedIntent) return@post
            this.streams = streams
        }
    }

    internal fun onPublishResult(ok: Boolean, streamId: Int, reason: String) {
        post {
            if (!connectedIntent) return@post
            // A result that lands after the peer went away is stale; the LISTENING/FAILED
            // transition already reset the publish display.
            if (state != DirectClient.State.CONNECTED) return@post
            if (ok) {
                publishedStreamId = streamId
                publishError = null
            } else {
                publishedStreamId = 0
                publishError = reason
            }
        }
    }

    internal fun onPublishStopped(reason: String?, clearError: Boolean = false) {
        post {
            if (!connectedIntent) return@post
            publishedStreamId = 0
            if (state != DirectClient.State.CONNECTED) return@post
            if (clearError) publishError = null
            if (reason != null) publishError = reason
        }
    }

    internal fun onListeningError(message: String) {
        post {
            if (!connectedIntent) return@post
            listeningError = message
        }
    }

    /** Device-audio projection lost (system stopped it or the guest/link went away). */
    internal fun onProjectionLost(reason: String?) {
        post {
            if (!connectedIntent) return@post
            publishedStreamId = 0
            if (reason != null) publishError = reason
            if (publishSource == RelayPublishSource.DEVICE) {
                publishSource = RelayPublishSource.OFF
                appContextRef?.let { app -> saveSettingsAsync(app) }
            }
        }
    }

    internal fun onSessionStats(stats: RelayUiStats) {
        post {
            if (!connectedIntent) return@post
            this.stats = stats
            this.rttMs = stats.rttMs
        }
    }

    // ------------------------------------------------------------------ helpers

    /** Enters the busy state and arms the safety timeout that clears it if no service callback arrives. */
    private fun beginSessionEnding() {
        val token = ++endingToken
        sessionEnding = true
        scope.launch {
            delay(SESSION_END_TIMEOUT_MS)
            if (endingToken == token && sessionEnding) {
                Log.w(TAG, "session-end callback timed out; clearing busy state")
                endingToken++
                sessionEnding = false
            }
        }
    }

    private fun clearSessionEnding() {
        endingToken++
        sessionEnding = false
    }

    private fun clearLiveDisplay() {
        streams = emptyList()
        peerDevice = null
        sessionId = 0
        publishedStreamId = 0
        stats = RelayUiStats()
        rttMs = -1
    }

    private fun resetSessionState() {
        connectedIntent = false
        activeRole = null
        hostCode = ""
        state = DirectClient.State.IDLE
        lastError = null
        publishError = null
        listeningError = null
        clearLiveDisplay()
    }

    private const val SESSION_END_TIMEOUT_MS = 6_000L
}
