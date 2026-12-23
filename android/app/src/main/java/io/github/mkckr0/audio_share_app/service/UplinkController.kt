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
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.mkckr0.audio_share_app.audio.MicCapture
import io.github.mkckr0.audio_share_app.audio.PlaybackCapture
import io.github.mkckr0.audio_share_app.model.NetworkConfigKeys
import io.github.mkckr0.audio_share_app.model.UplinkKeys
import io.github.mkckr0.audio_share_app.model.appSettingsDataStore
import io.github.mkckr0.audio_share_app.model.networkConfigDataStore
import io.github.mkckr0.audio_share_app.model.resolvedPort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey

/**
 * State machine for the uplink (phone → PC). Two independent lanes, either or both can run:
 * [Source.MIC] (the phone's mic — no processing, no dialog) and [Source.PLAYBACK] (other apps'
 * media audio — needs MediaProjection, cannot capture calls). The PC treats them as two sessions,
 * so each can bind to a different playback device (desktop "send" page) — hence [lanes] instead of
 * one global [State].
 *
 * Why its own singleton instead of a flag inside [AudioPlayer]: the uplink must run while playback
 * is stopped and stop without touching playback (sharing state would make one imply the other); it
 * borrows the TCP control connection from [NetClient] one-way; and failures here never propagate
 * into playback — every path below only changes a lane's state.
 */
object UplinkController {

    private const val TAG = "UplinkController"

    enum class State {
        IDLE,
        STARTING,
        RUNNING,
        NO_PERMISSION,
        BUSY,
        FAILED,
    }

    /** Uplink audio source. `wire` is the source type sent to the PC; fixed on both ends. */
    enum class Source(val wire: Int) {
        /** The phone's microphone: unprocessed, needs RECORD_AUDIO. */
        MIC(0),

        /** The phone's speaker output: other apps' media audio; needs MediaProjection, no calls. */
        PLAYBACK(1),
    }

    /** Compose-readable per-lane state. Written on the main thread only. */
    class Lane(val source: Source) {
        var state: State by mutableStateOf(State.IDLE)
        var detail: String by mutableStateOf("")
        var sentBytes: Long by mutableLongStateOf(0L)
        var droppedFrames: Long by mutableLongStateOf(0L)
        /** Whether the capture source is raw, for the UI caption. */
        var unprocessed: Boolean by mutableStateOf(false)
        /** Channel count actually obtained last time, for the UI caption. */
        var channels: Int by mutableIntStateOf(0)
        /** Phone-side queuing delay (ms): how long a packet waits from enqueue to actual send. */
        var queuedMs: Int by mutableIntStateOf(0)
        /** Input device actually routed to (mic lane only). */
        var inputDevice: String? by mutableStateOf(null)
        /**
         * Warning when the requested mic was not found (headset unplugged etc.). The lane keeps
         * sending on the system default, so this is not an error — just "your choice did not apply".
         */
        var warning: String? by mutableStateOf(null)

        val isRunning: Boolean get() = state == State.RUNNING || state == State.STARTING
    }

    /**
     * Per-lane state, both lanes pre-created here; [lane] only reads. Inserting into the map from a
     * Composable would be "modifying observed state during composition" and Compose throws on it.
     */
    val lanes = mutableStateMapOf<Source, Lane>(
        Source.MIC to Lane(Source.MIC),
        Source.PLAYBACK to Lane(Source.PLAYBACK),
    )

    fun lane(source: Source): Lane = lanes.getValue(source)

    /**
     * Marks a lane as waiting for RECORD_AUDIO when the permission request itself was denied,
     * before the controller was asked to start anything. Main thread only (Compose state). No
     * service is touched: the caller requests the permission before starting the foreground
     * service, so nothing was begun for this request.
     */
    fun markPermissionDenied(source: Source) {
        val state = lane(source)
        if (state.isRunning) {
            return
        }
        state.state = State.NO_PERMISSION
        state.detail = "permission"
    }

    /** "Sending" if any lane runs; used by the foreground service and swipe-away decisions. */
    val isRunning: Boolean get() = lanes.values.any { it.isRunning }

    private class Session(
        val source: Source,
        val scope: CoroutineScope,
        /**
         * The playback lane's projection token, owned HERE, not by the page that started capture:
         * `MediaProjection.stop()` must be called or the system cast indicator stays on and the next
         * session gets a dead token. Pages are destroyed on tab switch and would lose the token, so
         * the longer-lived controller holds and releases it.
         */
        var projection: android.media.projection.MediaProjection?,
        var client: NetClient?,
        var sender: UplinkSender? = null,
        /**
         * Callback registered on [projection]; must be unregistered before releasing the token, or
         * our own stop() triggers onStop and a normal teardown shows as "the system stopped capture".
         */
        var projectionCallback: android.media.projection.MediaProjection.Callback? = null,
    )

    /**
     * One start attempt per lane. `stop()` runs on the UI thread and `finish()` on an IO coroutine —
     * both mutate this map, so it must be concurrent: a plain mutableMapOf loses entries, and the
     * lost session's AudioRecord is never released, holding the mic forever.
     */
    private val sessions = java.util.concurrent.ConcurrentHashMap<Source, Session>()
    private var net: NetClient? = null

    /**
     * Control connection opened for send-only use. Normally the uplink borrows [AudioPlayer]'s
     * connection, but the user may never enable receiving; then nobody else connects, so open a
     * control-only connection (no playback handshake) here and close it when done.
     */
    @Volatile
    private var ownClient: NetClient? = null

    /** Guards ownClient's check+create: both lanes starting at once would each open one and the second overwrites (leaks) the first. */
    private val ownClientLock = Mutex()

    /**
     * Per-lane teardown chain. `stop()` / `finish()` tear an old uplink down asynchronously (stop
     * the sender, send CMD_UPLINK_STOP, release the projection), while a new start for the same
     * lane must wait for that to finish before it opens the record or asks for a new uplink id.
     * Without the chain a quick off→on (or retry right after a failure) let the old
     * CMD_UPLINK_STOP run after the new CMD_UPLINK_START on the shared borrowed connection and
     * close the fresh lane — the new sender then failed with "link lost" within a few frames.
     */
    private val teardownDone =
        java.util.concurrent.ConcurrentHashMap<Source, java.util.concurrent.CompletableFuture<Unit>>()

    /** Runs [block] after any teardown already queued for [source], on IO, exactly once. */
    private fun launchTeardown(source: Source, block: suspend () -> Unit) {
        val next = java.util.concurrent.CompletableFuture<Unit>()
        val previous = teardownDone.put(source, next)
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                previous?.let { runCatching { it.get() } }
                block()
            } catch (t: Throwable) {
                Log.w(TAG, "lane teardown $source failed: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                next.complete(Unit)
                teardownDone.remove(source, next)
            }
        }
    }

    /**
     * Called by whoever holds the NetClient (currently AudioPlayer's callback). The uplink never owns
     * the connection, it only borrows. null = that connection is gone, and every lane borrowing it
     * must stop too: `NetClient.stop()` nulls the callback so the IO loop will not report errors —
     * without finishing here the lane would sit at RUNNING with the switch on, sending nothing.
     */
    fun attachClient(client: NetClient?) {
        val previous = net
        net = client
        if (client == null && previous != null) {
            detachLanesOn(previous)
        }
    }

    /** Stops every lane borrowing [client]. */
    private fun detachLanesOn(client: NetClient) {
        val doomed = sessions.filterValues { it.client === client }
        if (doomed.isEmpty()) {
            return
        }
        Log.i(TAG, "dropping ${doomed.size} uplink lane(s) that borrowed a dead connection")
        for ((source, session) in doomed) {
            sessions.remove(source, session)
            session.sender?.stop()
            session.scope.cancel()
            releaseProjection(session)
            val state = lane(source)
            state.state = State.IDLE
            state.detail = ""
            state.sentBytes = 0
            state.droppedFrames = 0
            state.channels = 0
            state.queuedMs = 0
            state.warning = null
            state.inputDevice = null
            // Restore the phone speaker on disconnect too, or it stays muted until the user adjusts volume.
            if (source == Source.PLAYBACK) {
                appContextRef?.let { PlaybackCapture.SpeakerMute.restore(it, "uplink") }
            }
        }
        persist()
        if (!isRunning) {
            appContextRef?.let { UplinkService.stop(it) }
        }
    }

    /**
     * Opens one sending lane.
     *
     * @param context for permission checks and config reads; only the application context is kept.
     * @param source  the lane to open.
     * @param projection MediaProjection for the playback source; null for the mic source.
     * @return true when submitted (actual outcome in that lane's [Lane.state]).
     */
    fun start(
        context: Context,
        source: Source = Source.MIC,
        projection: android.media.projection.MediaProjection? = null,
        onNeedPermission: () -> Unit = {},
    ): Boolean {
        val state = lane(source)
        if (state.isRunning) {
            // A lane is already running: this grant's token is unneeded and must be released now, or the cast indicator stays on.
            runCatching { projection?.stop() }
            return true
        }
        val appContext = context.applicationContext
        // Needed by finish()/detachLanesOn() to restore the muted speaker even when no UI page
        // (which also calls rememberContext) is alive.
        rememberContext(appContext)

        // AudioPlaybackCapture only exists from Android 10 (API 29). Before this guard the user on
        // Android 7-9 was shown the MediaProjection consent dialog (that API exists there for
        // screen capture) and only afterwards got "needs Android 10" — an unnecessary permission
        // prompt for a lane that can never work. Reject before the token is touched; the UI maps
        // detail "needs Android 10" to the dedicated message.
        if (source == Source.PLAYBACK && !PlaybackCapture.isSupported()) {
            runCatching { projection?.stop() }
            state.state = State.BUSY
            state.detail = "needs Android 10"
            return false
        }

        // Both lanes need RECORD_AUDIO: obviously the mic lane, and AudioPlaybackCapture lists it as
        // a prerequisite too — without it startRecording throws SecurityException, which would be
        // misread as "nothing is playing".
        if (!MicCapture.hasPermission(appContext)) {
            runCatching { projection?.stop() }
            state.state = State.NO_PERMISSION
            state.detail = "permission"
            // prepareProjection() may have started the projection-type foreground service for the
            // token before this check. Nothing is capturing, so stop it (or drop the projection
            // type if the mic lane is running) instead of leaving a dangling notification.
            if (!isRunning) {
                UplinkService.stop(appContext)
            } else {
                refreshForegroundTypes()
            }
            onNeedPermission()
            return false
        }
        if (source == Source.PLAYBACK && projection == null) {
            state.state = State.NO_PERMISSION
            state.detail = "projection"
            // prepareProjection() may have already started the service for the token. With no token,
            // nothing is capturing: stopping the service avoids a dangling foreground notification;
            // if the mic lane is running, only drop the projection type.
            if (!isRunning) {
                UplinkService.stop(appContext)
            } else {
                refreshForegroundTypes()
            }
            return false
        }

        state.state = State.STARTING
        state.detail = ""
        state.warning = null
        // Front-most first: the capture must stay alive with the screen off, and this service is
        // the only thing that guarantees that when nothing is playing. Declare only the types that
        // will really be in use — Android 14 rejects `mediaProjection` without a live token.
        val usesProjection = source == Source.PLAYBACK ||
            lane(Source.PLAYBACK).isRunning
        val usesMic = source == Source.MIC || lane(Source.MIC).isRunning
        UplinkService.setTypes(useMic = usesMic, useProjection = usesProjection)
        UplinkService.ensureRunning(appContext)

        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val session = Session(source, s, projection, null)
        sessions[source] = session

        // Android 15+ ends the projection on lock screen, another cast session, or process death;
        // the user can also stop it from the status-bar chip. Without the callback the AudioRecord
        // would just read silence while the lane still shows "sending". Register before opening
        // capture, so even a stop between grant and recording start is finalized.
        if (source == Source.PLAYBACK && projection != null) {
            val callback = object : android.media.projection.MediaProjection.Callback() {
                override fun onStop() {
                    // A normal teardown unregisters first; seeing this usually means the system stopped it. Ignore stale callbacks from a replaced session.
                    if (sessions[source] !== session) {
                        return
                    }
                    Log.i(TAG, "projection stopped by the system; ending the playback lane")
                    CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                        finish(source, State.FAILED, "projection_stopped", expected = session)
                    }
                }
            }
            val registered = runCatching {
                projection.registerCallback(callback, android.os.Handler(android.os.Looper.getMainLooper()))
            }.onFailure {
                Log.w(TAG, "projection.registerCallback failed: ${it.javaClass.simpleName}: ${it.message}")
            }.isSuccess
            if (registered) {
                session.projectionCallback = callback
            }
        }

        s.launch {
            // Wait for any stop/failure teardown of this lane from just before this start: its
            // sender stop, CMD_UPLINK_STOP and projection release must finish first, or the old
            // stop command would close the lane this start is about to open on the same borrowed
            // connection. Runs on IO; a no-op when nothing was pending.
            teardownDone[source]?.let { runCatching { it.get() } }
            // Held until either the sender owns it or we give up, so no path can leak the record.
            var opened: android.media.AudioRecord? = null
            try {
                // A microphone/projection foreground service is what keeps capture alive
                // with the screen off. If the ROM rejected the typed startForeground (or the
                // background start), fail visibly instead of reporting RUNNING and being silenced
                // later.
                val fgReady = withContext(Dispatchers.IO) { UplinkService.awaitForeground() }
                if (!fgReady) {
                    finish(source, State.FAILED, "foreground service not ready", expected = session)
                    return@launch
                }
                // Borrow the playback connection when there is one; otherwise open a control-only
                // connection of our own, so sending works without receiving first.
                val client = net ?: ensureOwnClient(appContext)
                if (client == null) {
                    finish(source, State.FAILED,
                           appContext.getString(io.github.mkckr0.audio_share_app.R.string.send_state_need_connection),
                           expected = session)
                    return@launch
                }
                // Written before startUplink: stop() relies on this field to send CMD_UPLINK_STOP.
                session.client = client

                // Exactly one AudioRecord per lane: open it here, read its channel count, tell the
                // PC, then hand the same object to the sender.
                opened = withContext(Dispatchers.IO) {
                    when (source) {
                        Source.MIC -> {
                            // One read of the user settings: which mic, how many channels. On IO —
                            // SharedPreferences loads from disk on first access.
                            val pref = io.github.mkckr0.audio_share_app.model.InjectionPrefs(appContext)
                            MicCapture.open(
                                appContext,
                                input = MicCapture.parseInput(pref.micInput),
                                channelMode = MicCapture.parseChannels(pref.micChannels),
                            )
                        }
                        Source.PLAYBACK -> PlaybackCapture.open(appContext, projection!!)
                    }
                }
                val record = opened
                if (record == null) {
                    val why = when (source) {
                        Source.MIC -> MicCapture.lastError
                        Source.PLAYBACK -> PlaybackCapture.lastError
                    }
                    // "permission" and "projection" both mean "the user has to grant something".
                    val noPermission = why == "permission" || why == "projection"
                    finish(source, if (noPermission) State.NO_PERMISSION else State.BUSY,
                           why ?: "unavailable", expected = session)
                    return@launch
                }

                val channels = when (source) {
                    Source.MIC -> MicCapture.actualChannels
                    Source.PLAYBACK -> PlaybackCapture.Channels.actual
                }
                state.unprocessed = source == Source.MIC &&
                    MicCapture.source == MicCapture.Source.UNPROCESSED

                // Mute the phone's own speaker while capturing playback: AudioPlaybackCapture grabs
                // the mix BEFORE volume is applied, so without muting the phone keeps playing too.
                // Media stream only (ringer/alarms/calls unaffected), restored on stop; failures do
                // not affect capture.
                if (source == Source.PLAYBACK) {
                    PlaybackCapture.SpeakerMute.mute(appContext, "uplink")
                }

                val cfg = appContext.networkConfigDataStore.data.first()
                val host = cfg[stringPreferencesKey(NetworkConfigKeys.HOST)]
                    ?: appContext.getString(io.github.mkckr0.audio_share_app.R.string.default_host)
                val port = appContext.resolvedPort(cfg[intPreferencesKey(NetworkConfigKeys.PORT)])

                val id = client.startUplink(channels, source.wire, host, port)
                if (id <= 0) {
                    finish(source, State.FAILED, uplinkRefusalText(appContext, id), expected = session)
                    return@launch
                }

                val packetSender = object : PacketSender {
                    override fun send(packet: ByteArray): Boolean {
                        // Called from the sender's own thread. Must NOT use runBlocking: that used
                        // to build a whole coroutine event loop ~260×/s while blocking the caller.
                        // NetClient.sendUplink is now a plain function doing one trySend; actual
                        // writing happens in order on the connection's resident coroutine.
                        return runCatching { client.sendUplink(source.wire, packet) }.getOrDefault(false)
                    }

                    override fun close() {
                        // The transport belongs to NetClient; stopUplink closes it.
                    }
                }

                val snd = UplinkSender(
                    record = record,
                    channels = channels,
                    sender = packetSender,
                    v2 = client.negotiatedV2,
                    codec = if (client.negotiatedV2) client.negotiatedCodec else 0,
                    frameMsX10 = if (!client.negotiatedV2) 100
                    else if (client.negotiatedCodec == 1) 100
                    else if (channels == 1) 100 else 75,
                    onStats = { sent, dropped, queued ->
                        // Fired from the sender thread; Compose state must be written on main.
                        s.launch(Dispatchers.Main) {
                            state.sentBytes = sent
                            state.droppedFrames = dropped
                            state.queuedMs = queued
                        }
                    },
                    onStopped = {
                        // The sender gave up (link gone). Flip the switch off instead of leaving it
                        // on while no packet can leave. The sender thread already released the
                        // record/encoder/queue, so finish() must not call sender.stop() again.
                        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                            finish(source, State.FAILED, "link lost", alreadyStopped = true, expected = session)
                        }
                    },
                    onFailed = { reason ->
                        // Capture-side failure (startRecording threw, read failed). The sender
                        // already tore down its resources, so finish() skips sender.stop().
                        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                            finish(source, State.FAILED, reason, alreadyStopped = true, expected = session)
                        }
                    },
                    onRoutedDevice = { name ->
                        // Only the mic lane's device name means anything to the user; the playback
                        // lane routes to a remote mix, and showing it as an "input device" misleads.
                        if (source == Source.MIC) {
                            s.launch(Dispatchers.Main) {
                                state.inputDevice = name
                                state.warning = micWarning(appContext)
                            }
                        }
                    },
                )

                // The sender now owns the record: clear our handle so the finally block leaves it
                // alone, then let stop() find it through the session.
                opened = null
                session.sender = snd
                if (!snd.start()) {
                    snd.stop()
                    session.sender = null
                    finish(source, State.FAILED, "sender did not start", expected = session)
                    return@launch
                }

                persist()
                withContext(Dispatchers.Main) {
                    state.channels = channels
                    state.state = State.RUNNING
                    state.detail = ""
                    state.warning = if (source == Source.MIC) {
                        micWarning(appContext)
                    } else {
                        null
                    }
                }
            } catch (t: kotlinx.coroutines.CancellationException) {
                // stop() cancels this scope. That is a user action, not a failure: do not paint a
                // red "send failed" over a switch the user just turned off.
                Log.d(TAG, "start $source cancelled")
                throw t
            } catch (t: Throwable) {
                Log.w(TAG, "start $source failed: ${t.javaClass.simpleName}: ${t.message}")
                finish(source, State.FAILED, t.message ?: t.javaClass.simpleName, expected = session)
            } finally {
                // Only reaches here when we never handed the record to a sender (early return or
                // exception). Releasing twice would be a native crash, hence the nulling above.
                opened?.let {
                    MicCapture.onRecordReleased(it)
                    runCatching { it.release() }
                }
            }
        }
        return true
    }

    /**
     * Own control connection for send-only use. Reuses an existing one to avoid reconnecting.
     *
     * The lock is required: with both lanes starting at once, both coroutines see `ownClient == null`
     * and each opens one; the later write overwrites the earlier and that socket plus its IO thread
     * leak forever.
     */
    private suspend fun ensureOwnClient(context: Context): NetClient? = ownClientLock.withLock {
        ownClient?.let { return@withLock it }
        withContext(Dispatchers.IO) {
            var fresh: NetClient? = null
            try {
                val cfg = context.networkConfigDataStore.data.first()
                val host = cfg[stringPreferencesKey(NetworkConfigKeys.HOST)]
                    ?: context.getString(io.github.mkckr0.audio_share_app.R.string.default_host)
                val port = context.resolvedPort(cfg[intPreferencesKey(NetworkConfigKeys.PORT)])
                val client = NetClient(context)
                fresh = client
                // No audio comes in on this connection, so its callback only has to satisfy the
                // interface. A fresh instance each time: NetClient.stop() cancels the callback's
                // scope, and a shared singleton would leave the next connection silently dead.
                client.startControlOnly(host, port, object : NetClient.Callback {
                    override val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                    override suspend fun log(message: String) {}
                    override suspend fun onReceiveAudioFormat(
                        format: io.github.mkckr0.audio_share_app.pb.Client.AudioFormat,
                    ) {}
                    override suspend fun onPlaybackStarted() {}
                    override suspend fun onReceiveAudioData(audioData: java.nio.ByteBuffer) {}
                    override suspend fun onError(message: String?, cause: Throwable?) {}
                })
                ownClient = client
                client
            } catch (t: Throwable) {
                Log.w(TAG, "own control connection failed: ${t.javaClass.simpleName}: ${t.message}")
                // A half-built client holds a selector thread; without this every retry leaks one.
                fresh?.let { runCatching { it.stop() } }
                null
            }
        }
    }

    /**
     * Starts the mediaProjection-type foreground service BEFORE `getMediaProjection()` and waits
     * until it is really in the foreground. Platform rule (since Android 10 / targetSdk 29, checked
     * when the projection callback registers): "Media projections require a foreground service of
     * type ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION". Starting the service is not enough
     * — `startForegroundService()` only posts to the main thread, and the grant callback runs on that
     * same thread, so calling `getMediaProjection()` straight from it fails the check (users saw
     * "tapped allow, nothing started, second try works"). Hence await, not just ensureRunning.
     *
     * @return false when the service failed to reach the foreground in time (the ROM rejected this
     * type); the caller may continue but `getMediaProjection()` will likely fail — show the reason.
     */
    suspend fun prepareProjection(context: Context): Boolean {
        val appContext = context.applicationContext
        rememberContext(appContext)
        UplinkService.setTypes(
            useMic = lane(Source.MIC).isRunning,
            useProjection = true,
        )
        UplinkService.ensureRunning(appContext)
        return UplinkService.awaitForeground()
    }

    /** Stops one sending lane. Never touches the other lane, never touches playback. */
    fun stop(context: Context, source: Source) {
        val session = sessions.remove(source)

        // Everything that can block goes to IO: stop() is called from a switch on the main thread,
        // and UplinkSender.stop() joins two threads with 500 ms timeouts. Tracked in [teardownDone]
        // so a start that follows immediately waits for the old lane to be closed first.
        if (session != null) {
            launchTeardown(source) {
                session.sender?.stop()
                session.client?.let { client ->
                    runCatching { client.stopUplink(source.wire) }
                }
                // The projection token is owned by the controller and released here: tab switches
                // skip HomeScreen's cleanup, and page-only release would leave "casting" on and
                // deny the next capture a fresh token.
                releaseProjection(session)
            }
        }
        session?.scope?.cancel()

        val state = lane(source)
        state.state = State.IDLE
        state.detail = ""
        state.sentBytes = 0
        state.droppedFrames = 0
        state.channels = 0
        state.queuedMs = 0
        state.inputDevice = null
        state.warning = null
        // Restore the phone speaker when the playback lane stops (see PlaybackCapture.SpeakerMute).
        if (source == Source.PLAYBACK) {
            PlaybackCapture.SpeakerMute.restore(context.applicationContext, "uplink")
        }
        persist()

        // Only stop the service once nothing is capturing any more; the other lane may still be on.
        if (!isRunning) {
            UplinkService.stop(context)
            // Nothing is sending any more: close the connection we opened ourselves. A borrowed
            // one belongs to playback and must survive.
            closeOwnClient()
        } else {
            refreshForegroundTypes()
        }
    }

    /** Closes the send-only connection we opened ourselves. Borrowed connections are untouched. */
    private fun closeOwnClient() {
        val client = ownClient ?: return
        ownClient = null
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            // Tell the PC to release the renderers first: without this they stay open until the
            // 3 s uplink timeout, and reopening the same device can then fail.
            for (lane in lanes.keys) {
                runCatching { client.stopUplink(lane.wire) }
            }
            runCatching { client.stop() }
        }
    }

    /**
     * The borrowed playback connection died (e.g. the user pressed stop). Only lanes borrowing THAT
     * connection are affected; our own connection is still up, so its lane keeps sending.
     */
    fun onControlLost() {
        net?.let { detachLanesOn(it) }
    }

    /**
     * Re-declares the foreground service types from the lanes actually capturing right now.
     * Only-growing is not allowed: once the playback lane stops, the `mediaProjection` type must be
     * revoked, or starting the mic lane later looks like declaring the type without a token. The
     * declared set must equal the used set.
     */
    private fun refreshForegroundTypes() {
        UplinkService.setTypes(
            useMic = lane(Source.MIC).isRunning,
            useProjection = lane(Source.PLAYBACK).isRunning,
        )
    }

    /**
     * Releases one lane's projection token. Idempotent: stop / finish / detach all funnel here but
     * only the first really stops. Mandatory: without `MediaProjection.stop()` the system cast
     * indicator stays on, and on Android 14+ a token supports exactly one capture session — keeping
     * it makes the next one fail outright.
     */
    private fun releaseProjection(session: Session?) {
        val projection = session?.projection ?: return
        session.projection = null
        // Unregister before stop: otherwise our own stop() fires onStop and a normal teardown reads as a system kill.
        session.projectionCallback?.let { callback ->
            session.projectionCallback = null
            runCatching { projection.unregisterCallback(callback) }
        }
        runCatching { projection.stop() }
    }

    /**
     * Finishes one lane.
     *
     * @param alreadyStopped true when the send thread stopped on its own: sender.stop() would then
     *   join itself on the same thread and must be skipped (the thread is gone; that stop already
     *   stopped the AudioRecord).
     */
    private suspend fun finish(
        source: Source,
        newState: State,
        why: String,
        alreadyStopped: Boolean = false,
        expected: Session? = null,
    ) {
        // remove(key, value), not remove(key): if the user stopped then immediately re-started, the
        // map already holds the new session and an unconditional remove would tear that fresh lane
        // down and leak its AudioRecord.
        val session = sessions[source]
        if (expected != null && session !== expected) {
            // This lane was taken over by stop() or a newer start: clean up only our own resources,
            // never overwrite the UI state. null counts too — the user pressed stop before this
            // coroutine failed, and "stopped" must not be rewritten as "failed".
            if (!alreadyStopped) {
                expected.sender?.stop()
            }
            releaseProjection(expected)
            return
        }
        if (session != null && !sessions.remove(source, session)) {
            return
        }
        if (!alreadyStopped) {
            session?.sender?.stop()
        }
        session?.client?.let { client ->
            // Tracked like stop(): a restart right after a failure must not race this stop command
            // against its own CMD_UPLINK_START on the shared connection.
            launchTeardown(source) {
                runCatching { client.stopUplink(source.wire) }
            }
        }
        releaseProjection(session)
        // Restore the phone speaker as soon as the capture is down, before the final state
        // becomes visible: a new lane started right after seeing that state then cannot have its
        // fresh mute undone by this late old-session teardown.
        if (source == Source.PLAYBACK) {
            appContextRef?.let { PlaybackCapture.SpeakerMute.restore(it, "uplink") }
        }
        val state = lane(source)
        // Compose state must be written on main; this runs on the lane's IO scope.
        withContext(Dispatchers.Main) {
            state.state = newState
            state.detail = why
            // No longer sending: device-specific warnings (headset not found etc.) must not linger.
            state.warning = null
            state.inputDevice = null
        }
        // Cancel after the state write: most finish() call sites run on this very scope, and
        // cancelling first would throw CancellationException out of withContext(Main) above, so the
        // failure reason never reaches the UI (stuck on "starting").
        session?.scope?.cancel()
        persist()
        // Nothing is capturing on this lane any more, so the foreground service has no reason to
        // stay unless the other lane is still running.
        if (!isRunning) {
            appContextRef?.let { UplinkService.stop(it) }
            closeOwnClient()
        } else {
            refreshForegroundTypes()
        }
    }

    /**
     * Remembers "was sending". Both lanes share it, so this is global rather than per-lane; after a
     * restart the UI uses it to offer re-enabling — never auto-starts.
     */
    private fun persist() {
        val ctx = appContextRef ?: return
        val enabled = isRunning
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching {
                ctx.appSettingsDataStore.updateData { prefs ->
                    prefs.toMutablePreferences().apply {
                        this[booleanPreferencesKey(UplinkKeys.ENABLED)] = enabled
                    }
                }
            }
        }
    }

    /**
     * The mic lane's non-fatal warning: on the injection mix (Android 12/13 echo, see
     * [MicCapture.readRoutedDevice]) wins over the missing-headset hint.
     */
    private fun micWarning(context: Context): String? = when {
        MicCapture.routedToMix ->
            context.getString(io.github.mkckr0.audio_share_app.R.string.send_warning_mix_echo)
        else -> MicCapture.deviceWarningRes?.let { context.getString(it) }
    }

    /** Keeps an application context for persistence (used only for DataStore writes). */
    private var appContextRef: Context? = null

    fun rememberContext(context: Context) {
        appContextRef = context.applicationContext
    }

    /**
     * Translates the startUplink return code into a user-readable message. The bare number used to
     * reach the screen as "pc refused (-1)", which says nothing: negative values encode the PC's
     * reason, 0 means the local socket could not be opened.
     */
    private fun uplinkRefusalText(context: Context, code: Int): String = when {
        code == 0 -> context.getString(io.github.mkckr0.audio_share_app.R.string.send_state_need_connection)
        code == -1 -> context.getString(io.github.mkckr0.audio_share_app.R.string.send_state_need_connection)
        // -2: the PC did not answer the uplink request within the start timeout.
        code == -2 -> context.getString(io.github.mkckr0.audio_share_app.R.string.label_timeout)
        else -> {
            // Codes arrive as -reason - 1.
            val reason = -code - 1
            context.getString(io.github.mkckr0.audio_share_app.R.string.send_state_pc_reason, reason)
        }
    }
}
