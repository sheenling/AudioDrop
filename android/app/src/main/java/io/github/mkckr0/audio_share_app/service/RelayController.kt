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
import io.github.mkckr0.audio_share_app.model.RelayPublishSource
import io.github.mkckr0.audio_share_app.model.RelayRoomSettings
import io.github.mkckr0.audio_share_app.model.RelaySessionConfig
import io.github.mkckr0.audio_share_app.model.RelaySettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Aggregated transport + mixer + publisher counters shown on the Cloud / Room screen. */
data class RelayUiStats(
    val rttMs: Int = -1,
    val playing: Boolean = false,
    val activeStreams: Int = 0,
    val jitterTargetMs: Int = 60,
    val bufferedMs: Int = 0,
    val late: Long = 0,
    val plc: Long = 0,
    val underruns: Long = 0,
    val dropped: Long = 0,
    val rxPackets: Long = 0,
    val txFrames: Long = 0,
    val txMedia: Long = 0,
    val txBytes: Long = 0,
    val rxBytes: Long = 0,
    val mediaDropped: Long = 0,
    val queuedMs: Int = 0,
    val txPublishedFrames: Long = 0,
    val txPublishedBytes: Long = 0,
)

/**
 * UI-facing state machine of the cloud relay, same pattern as [UplinkController]: Compose state
 * lives here, the foreground service ([RelayService]) runs the session and reports back through
 * the internal `on*` callbacks (always marshalled to the main thread). Persisted settings go
 * through [RelaySettingsStore]; the token and invite fields are never logged.
 *
 * When `cloud_relay_enabled` is false the screen hides every cloud entry and none of the actions
 * below talk to the service.
 */
object RelayController {
    private const val TAG = "RelayController"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    // ---- master switch + persisted invite/choices
    var loaded by mutableStateOf(false); private set
    var masterEnabled by mutableStateOf(false); private set
    var invite by mutableStateOf<RelayInvite?>(null); private set
    var inviteError by mutableStateOf<String?>(null); private set

    // ---- live session state (written from service callbacks on the main thread)
    var state: RelayClient.State by mutableStateOf(RelayClient.State.IDLE); private set
    var lastError: String? by mutableStateOf(null); private set
    var serverCertSha256: String? by mutableStateOf(null); private set
    var grantsPub: Boolean by mutableStateOf(false); private set
    var grantsSub: Boolean by mutableStateOf(false); private set
    var streams: List<RelayStreamInfo> by mutableStateOf(emptyList()); private set
    var peerCount: Int by mutableStateOf(0); private set
    var publishedStreamId: Int by mutableStateOf(0); private set
    var publishError: String? by mutableStateOf(null); private set
    var listeningError: String? by mutableStateOf(null); private set
    var stats: RelayUiStats by mutableStateOf(RelayUiStats()); private set

    /**
     * True while the service is still finishing a teardown (after a terminal FAILED or
     * disconnect). connect is refused and the UI buttons stay disabled until the service reports
     * completion via [onSessionEnded] (or the safety timeout fires). A new connect issued after
     * that is never dropped or clobbered by the old teardown.
     */
    var sessionEnding by mutableStateOf(false); private set

    // ---- room choices (persisted in relay_config)
    var listenMode: RelayListenMode by mutableStateOf(RelayListenMode.SINGLE); private set
    var selectedStreamId: Int by mutableStateOf(0); private set
    var subscribed: Set<Int> by mutableStateOf(emptySet()); private set
    var publishSource: RelayPublishSource by mutableStateOf(RelayPublishSource.OFF); private set
    var injectEnabled: Boolean by mutableStateOf(false); private set

    @Volatile
    private var appContextRef: Context? = null

    /**
     * Main-thread intent flag: true from connect() until resetSessionState() (disconnect, master
     * off, forget invite). Service callbacks arriving after a disconnect are ignored so a late
     * "reconnecting" from the old client can never overwrite the idle screen.
     */
    private var connectedIntent = false

    /** Guards the sessionEnding safety timeout against a newer ending / completion. Main thread only. */
    private var endingToken = 0

    val isConnectingOrConnected: Boolean
        get() = state == RelayClient.State.CONNECTING || state == RelayClient.State.AUTHENTICATING ||
            state == RelayClient.State.CONNECTED || state == RelayClient.State.RECONNECTING

    val isActive: Boolean
        get() = state == RelayClient.State.CONNECTING || state == RelayClient.State.AUTHENTICATING ||
            state == RelayClient.State.CONNECTED || state == RelayClient.State.RECONNECTING

    private fun post(block: suspend () -> Unit) {
        scope.launch { block() }
    }

    fun rememberContext(context: Context) {
        appContextRef = context.applicationContext
    }

    private fun currentRoom() = RelayRoomSettings(
        listenMode = listenMode,
        selectedStreamId = selectedStreamId,
        subscribed = subscribed,
        publishSource = publishSource,
        injectEnabled = injectEnabled,
    )

    private fun currentConfig(): RelaySessionConfig? =
        invite?.let { RelaySessionConfig(it, currentRoom()) }

    // ------------------------------------------------------------------ loading / master switch

    /** Loads persisted state once per process. */
    fun ensureLoaded(context: Context) {
        val app = context.applicationContext
        appContextRef = app
        if (loaded) return
        scope.launch {
            if (loaded) return@launch
            val enabled = runCatching { RelaySettingsStore.loadMasterEnabled(app) }.getOrDefault(false)
            masterEnabled = enabled
            if (enabled) loadInviteAndRoom(app)
            loaded = true
        }
    }

    private suspend fun loadInviteAndRoom(app: Context) {
        invite = runCatching { RelaySettingsStore.loadInvite(app) }.getOrNull()
        inviteError = null
        val room = runCatching { RelaySettingsStore.loadRoom(app) }.getOrDefault(RelayRoomSettings())
        listenMode = room.listenMode
        selectedStreamId = room.selectedStreamId
        subscribed = room.subscribed
        publishSource = room.publishSource
        injectEnabled = room.injectEnabled
    }

    /**
     * Master switch (`cloud_relay_enabled`), persisted in app_settings. Turning it off stops any
     * running cloud session and releases the foreground service/projection; LAN is untouched.
     */
    fun setMasterEnabled(context: Context, on: Boolean) {
        val app = context.applicationContext
        appContextRef = app
        post {
            RelaySettingsStore.setMasterEnabled(app, on)
            masterEnabled = on
            if (on) {
                loadInviteAndRoom(app)
            } else {
                inviteError = null
                if (publishSource == RelayPublishSource.DEVICE) {
                    publishSource = RelayPublishSource.OFF
                    runCatching { RelaySettingsStore.saveRoom(app, currentRoom()) }
                }
                resetSessionState()
                beginSessionEnding()
                withContext(Dispatchers.IO) { RelayService.stopSession(app) }
            }
        }
    }

    // ------------------------------------------------------------------ invite

    /** Parses and persists an invite code; shows the parsed room/identity/fingerprint. */
    fun importInvite(context: Context, text: String) {
        val app = context.applicationContext
        appContextRef = app
        post {
            if (isActive) {
                inviteError = "Disconnect before importing another invite."
                return@post
            }
            val parsed = try {
                RelayInviteParser.parse(text)
            } catch (e: RelayInviteFormatException) {
                inviteError = e.message ?: "Invalid invite code."
                return@post
            } catch (t: Throwable) {
                inviteError = "Invalid invite code."
                return@post
            }
            RelaySettingsStore.saveInvite(app, parsed)
            invite = parsed
            inviteError = null
            lastError = null
            // A new invite may point at another room/token: old stream ids are meaningless.
            subscribed = emptySet()
            selectedStreamId = 0
            publishSource = RelayPublishSource.OFF
            RelaySettingsStore.saveRoom(app, currentRoom())
            // Import is only reachable while idle or failed (the old session is already down).
            resetSessionState()
        }
    }

    /** Forgets the saved invite/token and disconnects. */
    fun forgetInvite(context: Context) {
        val app = context.applicationContext
        appContextRef = app
        post {
            resetSessionState()
            beginSessionEnding()
            withContext(Dispatchers.IO) { RelayService.stopSession(app) }
            RelaySettingsStore.clearInvite(app)
            invite = null
            inviteError = null
            subscribed = emptySet()
            selectedStreamId = 0
            publishSource = RelayPublishSource.OFF
            RelaySettingsStore.saveRoom(app, currentRoom())
        }
    }

    // ------------------------------------------------------------------ connect / disconnect

    fun connect(context: Context) {
        val app = context.applicationContext
        appContextRef = app
        post {
            val inv = invite
            if (inv == null) {
                lastError = "Import an invite code first."
                return@post
            }
            if (!masterEnabled) {
                lastError = "Cloud relay is off."
                return@post
            }
            if (state != RelayClient.State.IDLE && state != RelayClient.State.FAILED) return@post
            if (sessionEnding) return@post
            lastError = null
            publishError = null
            listeningError = null
            publishedStreamId = 0
            connectedIntent = true
            // Switch to CONNECTING synchronously: the Disconnect button appears at once and a
            // second Connect tap is rejected by the state guard above. The service's own state
            // callbacks (CONNECTING / AUTHENTICATING / CONNECTED …) follow asynchronously.
            state = RelayClient.State.CONNECTING
            streams = emptyList()
            peerCount = 0
            grantsPub = false
            grantsSub = false
            serverCertSha256 = null
            stats = RelayUiStats()
            RelayService.startSession(app, RelaySessionConfig(inv, currentRoom()))
        }
    }

    fun disconnect(context: Context) {
        val app = context.applicationContext
        appContextRef = app
        post {
            if ((state == RelayClient.State.IDLE || state == RelayClient.State.FAILED) && sessionEnding) return@post
            val wasDevice = publishSource == RelayPublishSource.DEVICE
            resetSessionState()
            // Busy until the service confirms its teardown finished: a new connect issued after
            // that cannot be dropped or wiped by the old teardown.
            beginSessionEnding()
            if (wasDevice) {
                // A MediaProjection grant is single-use; device publishing is not resumed on reconnect.
                publishSource = RelayPublishSource.OFF
                RelaySettingsStore.saveRoom(app, currentRoom())
            }
            withContext(Dispatchers.IO) { RelayService.stopSession(app) }
        }
    }

    // ------------------------------------------------------------------ room choices

    fun setListenMode(context: Context, mode: RelayListenMode) {
        if (mode == listenMode) return
        listenMode = mode
        persistRoomAndApply(context.applicationContext)
    }

    /** Selects the single stream to listen to (SINGLE mode); also subscribes to it. */
    fun setSelectedStream(context: Context, streamId: Int) {
        val prevSub = subscribed
        val prevSel = selectedStreamId
        selectedStreamId = streamId
        if (streamId != 0 && streamId !in subscribed) subscribed = subscribed + streamId
        if (prevSub == subscribed && prevSel == selectedStreamId) return
        persistRoomAndApply(context.applicationContext)
    }

    fun setSubscribed(context: Context, streamId: Int, on: Boolean) {
        val next = if (on) subscribed + streamId else subscribed - streamId
        if (next == subscribed) return
        subscribed = next
        if (on && (selectedStreamId == 0 || selectedStreamId !in next)) {
            selectedStreamId = streamId
        } else if (!on && selectedStreamId == streamId) {
            selectedStreamId = next.minOrNull() ?: 0
        }
        persistRoomAndApply(context.applicationContext)
    }

    fun setInjectEnabled(context: Context, on: Boolean) {
        if (on == injectEnabled) return
        injectEnabled = on
        persistRoomAndApply(context.applicationContext)
    }

    /**
     * Publish source selector. MIC needs RECORD_AUDIO (requested by the UI first). DEVICE needs
     * Android 10+ and a live [projection] grant obtained through [prepareProjection] + the system
     * consent dialog; the token's ownership moves to [RelayService] here.
     *
     * Selecting the source that is already selected while connected and not live is an explicit
     * retry (permission granted after a failure, fresh consent for the Device chip, or a
     * capture/encoder that stopped) — never a silent no-op and never dropping a fresh grant.
     */
    fun setPublishSource(context: Context, source: RelayPublishSource, projection: MediaProjection? = null) {
        val app = context.applicationContext
        appContextRef = app
        post {
            val connected = state == RelayClient.State.CONNECTED && invite != null
            if (source != RelayPublishSource.OFF && source == publishSource && connected) {
                if (publishedStreamId != 0) {
                    // Already publishing this source: ignore the repeated selection, release any
                    // extra grant the consent dialog produced.
                    runCatching { projection?.stop() }
                    if (projection != null) RelayService.dropProjection(app)
                    return@post
                }
                when (source) {
                    RelayPublishSource.MIC -> {
                        if (!MicCapture.hasPermission(app)) {
                            publishError = app.getString(R.string.cloud_publish_need_mic_permission)
                            return@post
                        }
                        if (projection != null) {
                            runCatching { projection.stop() }
                            RelayService.dropProjection(app)
                        }
                        publishError = null
                        RelayService.retryPublish(app)
                    }
                    RelayPublishSource.DEVICE -> {
                        if (!PlaybackCapture.isSupported()) {
                            runCatching { projection?.stop() }
                            RelayService.dropProjection(app)
                            publishError = app.getString(R.string.cloud_publish_needs_android10)
                            return@post
                        }
                        if (projection != null && !MicCapture.hasPermission(app)) {
                            runCatching { projection.stop() }
                            RelayService.dropProjection(app)
                            publishError = app.getString(R.string.cloud_publish_need_mic_permission)
                            return@post
                        }
                        if (projection != null) {
                            // Fresh grant for the still-selected source: replaces/stops the old
                            // token inside the service and retries with the new one.
                            RelayService.installProjection(app, projection)
                        }
                        // projection == null: the service may still hold a valid grant; if not it
                        // reports the need-projection error through onPublishResult.
                        publishError = null
                        RelayService.retryPublish(app)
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
                    RelayService.dropProjection(app)
                    return@post
                }
                when (source) {
                    RelayPublishSource.MIC -> {
                        if (!MicCapture.hasPermission(app)) {
                            publishError = app.getString(R.string.cloud_publish_need_mic_permission)
                            return@post
                        }
                        if (projection != null) {
                            runCatching { projection.stop() }
                            RelayService.dropProjection(app)
                        }
                    }
                    RelayPublishSource.DEVICE -> {
                        if (!PlaybackCapture.isSupported()) {
                            runCatching { projection?.stop() }
                            RelayService.dropProjection(app)
                            publishError = app.getString(R.string.cloud_publish_needs_android10)
                            return@post
                        }
                        if (projection == null) {
                            publishError = app.getString(R.string.cloud_publish_need_projection)
                            return@post
                        }
                        if (!MicCapture.hasPermission(app)) {
                            runCatching { projection.stop() }
                            RelayService.dropProjection(app)
                            publishError = app.getString(R.string.cloud_publish_need_mic_permission)
                            return@post
                        }
                    }
                    RelayPublishSource.OFF -> {}
                }
            }
            if (source == publishSource) {
                runCatching { projection?.stop() }
                if (projection != null) RelayService.dropProjection(app)
                return@post
            }
            if (source == RelayPublishSource.DEVICE && projection != null) {
                RelayService.installProjection(app, projection)
            }
            publishError = null
            publishSource = source
            RelaySettingsStore.saveRoom(app, currentRoom())
            val cfg = currentConfig() ?: return@post
            RelayService.updateConfig(app, cfg)
        }
    }

    /** Starts the mediaProjection-type foreground declaration and waits until it is ready. */
    suspend fun prepareProjection(context: Context): Boolean = RelayService.prepareProjection(context)

    /** The user did not grant RECORD_AUDIO (needed by both publish sources). */
    fun reportPermissionDenied(context: Context) {
        val app = context.applicationContext
        post { publishError = app.getString(R.string.cloud_publish_need_mic_permission) }
    }

    /** The user cancelled or the system refused the screen-capture consent dialog. */
    fun reportProjectionDenied(context: Context) {
        val app = context.applicationContext
        post {
            if (publishSource != RelayPublishSource.DEVICE) {
                publishError = app.getString(R.string.cloud_publish_need_projection)
            }
            // prepareProjection() may already have declared the mediaProjection foreground type:
            // drop it again so no dangling projection type stays behind a failed/denied grant.
            RelayService.dropProjection(app)
        }
    }

    /** Drops a provisional mediaProjection foreground type after an unused grant. */
    fun dropProjection(context: Context) {
        RelayService.dropProjection(context.applicationContext)
    }

    private fun persistRoomAndApply(app: Context) {
        val cfg = currentConfig()
        scope.launch {
            RelaySettingsStore.saveRoom(app, currentRoom())
            if (cfg != null) RelayService.updateConfig(app, cfg)
        }
    }

    // ------------------------------------------------------------------ service callbacks

    internal fun onClientState(state: RelayClient.State, error: String?) {
        post {
            if (!connectedIntent) return@post
            val prev = this.state
            this.state = state
            when (state) {
                RelayClient.State.CONNECTED -> lastError = null
                RelayClient.State.IDLE -> {}
                else -> if (error != null) lastError = error
            }
            if (state == RelayClient.State.RECONNECTING || state == RelayClient.State.FAILED) {
                publishedStreamId = 0
                // Displays the room as empty while the link is down; the subscription choices are
                // kept (the client replays SUBSCRIBE after reconnecting and WELCOME prunes ids
                // that vanished while away).
                streams = emptyList()
                peerCount = 0
                grantsPub = false
                grantsSub = false
                if (publishSource == RelayPublishSource.DEVICE) {
                    // Device audio publishing cannot survive a reconnect (single-use projection grant).
                    publishSource = RelayPublishSource.OFF
                    appContextRef?.let { app -> scope.launch { RelaySettingsStore.saveRoom(app, currentRoom()) } }
                }
            }
            if (state == RelayClient.State.FAILED) {
                connectedIntent = false
                // Stay busy until the service reports its teardown finished; connect is refused
                // while sessionEnding so nothing is issued into the void.
                beginSessionEnding()
            } else if (state == RelayClient.State.IDLE) {
                clearDisplay()
                publishedStreamId = 0
            }
            if (prev != state) Log.d(TAG, "state $prev -> $state")
        }
    }

    /**
     * Called by [RelayService] when a session teardown finished (posted to the main thread):
     * clears the [sessionEnding] busy guard so the next connect can proceed.
     */
    internal fun onSessionEnded() {
        post { clearSessionEnding() }
    }

    internal fun onClientWelcome(
        grantsPub: Boolean,
        grantsSub: Boolean,
        streams: List<RelayStreamInfo>,
        peerCount: Int,
        serverCertSha256: String?,
    ) {
        post {
            if (!connectedIntent) return@post
            this.grantsPub = grantsPub
            this.grantsSub = grantsSub
            this.peerCount = peerCount
            if (serverCertSha256 != null) this.serverCertSha256 = serverCertSha256
            lastError = null
            applyStreamList(streams)
        }
    }

    internal fun onStreamsChanged(streams: List<RelayStreamInfo>) {
        post {
            if (!connectedIntent) return@post
            applyStreamList(streams)
        }
    }

    private fun applyStreamList(streams: List<RelayStreamInfo>) {
        this.streams = streams
        val ids = streams.map { it.streamId }.toSet()
        val prunedSubs = subscribed.filter { it in ids }.toSet()
        var sel = selectedStreamId
        if (sel != 0 && sel !in ids) sel = prunedSubs.minOrNull() ?: 0
        if (sel == 0 && prunedSubs.isNotEmpty()) sel = prunedSubs.minOrNull() ?: 0
        val changed = prunedSubs != subscribed || sel != selectedStreamId
        subscribed = prunedSubs
        selectedStreamId = sel
        if (changed) {
            appContextRef?.let { app -> persistRoomAndApply(app) }
        }
    }

    internal fun onPublishResult(ok: Boolean, streamId: Int, reason: String) {
        post {
            if (!connectedIntent) return@post
            // A result that lands after the link went away is stale; the RECONNECTING/FAILED
            // transition already reset the publish display.
            if (state != RelayClient.State.CONNECTED) return@post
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

    /** Device-audio projection lost (system stopped it or the connection dropped). */
    internal fun onProjectionLost(reason: String?) {
        post {
            if (!connectedIntent) return@post
            publishedStreamId = 0
            if (reason != null) publishError = reason
            if (publishSource == RelayPublishSource.DEVICE) {
                publishSource = RelayPublishSource.OFF
                appContextRef?.let { app -> scope.launch { RelaySettingsStore.saveRoom(app, currentRoom()) } }
            }
        }
    }

    internal fun onSessionStats(stats: RelayUiStats) {
        post {
            if (!connectedIntent) return@post
            this.stats = stats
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

    private fun clearDisplay() {
        streams = emptyList()
        peerCount = 0
        grantsPub = false
        grantsSub = false
        serverCertSha256 = null
        stats = RelayUiStats()
    }

    private fun resetSessionState() {
        connectedIntent = false
        state = RelayClient.State.IDLE
        lastError = null
        publishedStreamId = 0
        publishError = null
        listeningError = null
        clearDisplay()
    }

    private const val SESSION_END_TIMEOUT_MS = 6_000L
}
