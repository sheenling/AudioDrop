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

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import io.github.mkckr0.audio_share_app.R
import io.github.mkckr0.audio_share_app.audio.MicCapture
import io.github.mkckr0.audio_share_app.audio.PlaybackCapture
import io.github.mkckr0.audio_share_app.model.DirectRole
import io.github.mkckr0.audio_share_app.model.DirectSessionConfig
import io.github.mkckr0.audio_share_app.model.InjectionPrefs
import io.github.mkckr0.audio_share_app.model.RelayPublishSource
import io.github.mkckr0.audio_share_app.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground service owning one Direct LAN (ADP/1, docs/20-direct-lan.md) session: either a
 * host (listening for a single guest, accepting new guests after one leaves) or a guest (one
 * connection attempt). Independent of [RelayService] (cloud relay) — nothing here touches the
 * cloud paths.
 *
 * Foreground type handling mirrors [RelayService]: `mediaPlayback` is always declared,
 * `microphone` is added only while microphone publishing is requested and RECORD_AUDIO is
 * granted, and `mediaProjection` only while device-audio publishing holds a live grant from the
 * visible Activity's consent dialog ([prepareProjection] + [installProjection]). Types are
 * re-declared (never grown blindly) whenever the publish source changes. `START_NOT_STICKY`.
 *
 * The service hosts the session: [DirectClient] (plain TCP transport, heartbeat), [RelayMixer]
 * (decode + mix into the shared PcmSink in MIX_ALL mode with every received stream subscribed)
 * and [RelayPublisher] (mic / device capture → Opus → MEDIA).
 *
 * Concurrency model (same discipline as [RelayService]):
 *  - [lock] guards session membership (sessionActive, client, mixer, startJob, statsJob,
 *    activeRequest, pendingStart, stopPending) and the generation counter. Teardown bumps the
 *    generation and clears those fields in ONE critical section; [beginSession] installs the new
 *    client/mixer under the same lock after re-checking the generation, so a teardown can never be
 *    raced by a stale start.
 *  - [launchLock] guards the latest [LaunchRequest] token written by [startSession]; a stale
 *    [stopSession] / teardown only clears the token it was actually stopping, and a start that
 *    arrives while a teardown is pending is kept as [pendingStart] and started when the teardown
 *    finishes (instead of being dropped or wiped by stopSelf).
 *  - [publishLock] guards publisher / pending capture record (incl. its [pendingEpoch]) /
 *    publishStarting / publishRetry.
 *  - [linkEpoch] (atomic) identifies the current peer connection: bumped on every onReady and
 *    every connected/auth lost transition, stored with the pending record so a delayed
 *    PUBLISH_RESULT from an earlier guest can never be paired with a newer connection's record.
 *  - [publishApplyMutex] serialises publish-source transitions: the loop always drives towards the
 *    latest requested source in `config`, so the last request wins.
 *  - [projectionLock] guards the MediaProjection token and its callback.
 */
class DirectService : Service() {

    private val tag = "DirectService"
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val appContext: Context get() = applicationContext

    /** Guards session membership + generation transitions (see class comment). */
    private val lock = Any()
    /** Guards publisher / pending-record hand-off between network and service coroutines. */
    private val publishLock = Any()
    /** Guards the projection token + callback. */
    private val projectionLock = Any()
    /** Serialises publish-source transitions so the last requested source wins. */
    private val publishApplyMutex = Mutex()

    /** Bumped on every session start and teardown (under [lock]): stale coroutines compare and no-op. */
    private val generation = AtomicInteger(0)

    @Volatile
    private var config: DirectSessionConfig? = null

    @Volatile
    private var sessionActive = false

    @Volatile
    private var client: DirectClient? = null

    @Volatile
    private var mixer: RelayMixer? = null

    private var startJob: Job? = null
    private var statsJob: Job? = null

    /** The publish source the serialised apply loop has already applied for this session. */
    @Volatile
    private var appliedPublishSource: RelayPublishSource = RelayPublishSource.OFF

    /** Guarded by [lock]: the request the current session / in-flight start belongs to. */
    private var activeRequest: LaunchRequest? = null
    /** Guarded by [lock]: newest start request that arrived while a teardown was pending/running. */
    private var pendingStart: LaunchRequest? = null
    /** Guarded by [lock]: true from a stop request / terminal FAILED until the teardown finished. */
    @Volatile
    private var stopPending = false

    /** Bumped on every onReady and every connected/auth lost transition (connection epoch). */
    private val linkEpoch = AtomicInteger(0)

    // Publishing state.
    @Volatile
    private var publisher: RelayPublisher? = null
    @Volatile
    private var pendingRecord: AudioRecord? = null
    @Volatile
    private var pendingChannels = 0
    @Volatile
    private var pendingSource: RelayPublishSource = RelayPublishSource.OFF
    /** Connection epoch [pendingRecord] was opened for; guarded by [publishLock]. */
    private var pendingEpoch = 0

    // Wi-Fi locks following the high-performance setting (guarded by [lock]).
    private var wifiLocks: MutableList<WifiManager.WifiLock> = mutableListOf()
    @Volatile
    private var publishedStreamId = 0
    @Volatile
    private var publishStarting = false
    /** A publish request arrived while an open was in flight; re-checked when it finishes. */
    @Volatile
    private var publishRetry = false

    // Device-audio projection grant.
    @Volatile
    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var projectionToken: Any? = null

    // Notification.
    @Volatile
    private var notificationText: String = ""
    @Volatile
    private var lastClientState: DirectClient.State = DirectClient.State.IDLE

    /** True while [teardownSession] is joining threads; a new session waits for it to finish. */
    @Volatile
    private var tearingDown = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Log.d(tag, "onCreate")
        instance = this
        createChannel()
        // Repair a media volume left at 0 by a killed uplink/relay session (idempotent).
        runCatching { PlaybackCapture.SpeakerMute.recover(this) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        val req = synchronized(launchLock) { launchRequest }
        if (req != null) {
            beginSessionAsync(req)
        }
        // NOT sticky: a restart in the background cannot start a microphone/mediaProjection
        // foreground service (SecurityException), and the socket/threads died with the process.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        Log.d(tag, "onDestroy")
        instance = null
        foregroundReady = false
        teardownSession(stopService = false, allowRestart = false)
        super.onDestroy()
    }

    // ------------------------------------------------------------------ session lifecycle (instance)

    /** True while [gen] is the current, active session and no teardown is in progress. */
    private fun isCurrentSession(gen: Int): Boolean =
        gen == generation.get() && sessionActive && !tearingDown

    /**
     * Starts [req] or queues it when a teardown is still pending/running. A duplicate start for
     * the session that is already active / being torn down is ignored; a *newer* request that
     * arrives during a teardown is stored as [pendingStart] and started by [teardownSession]
     * once the old session is fully cleaned up (never dropped, never wiped by stopSelf).
     */
    private fun beginSessionAsync(req: LaunchRequest) {
        synchronized(lock) {
            if (tearingDown || stopPending) {
                if (req !== activeRequest) pendingStart = req
                return
            }
            if (sessionActive || startJob?.isActive == true) {
                // Already running / starting (e.g. the duplicate onStartCommand produced by
                // prepareProjection's ensureRunning): leave the active session untouched.
                return
            }
            activeRequest = req
            pendingStart = null
            stopPending = false
            config = req.config
            sessionActive = true
            val gen = generation.incrementAndGet()
            startJob = serviceScope.launch {
                // A teardown of a previous session may still be joining its threads. Wait it out
                // (it only waits when it was already past its critical section), then start.
                while (tearingDown) delay(20)
                if (gen != generation.get() || !sessionActive) return@launch
                beginSession(gen)
            }
        }
    }

    /**
     * Disconnects / stops hosting: synchronously marks the stop pending and cancels the launch
     * request that was current when stop was requested (only that token — a newer start that
     * raced in keeps its request and is replayed after the teardown).
     */
    private fun stopSessionInternal(stopRequest: LaunchRequest?) {
        synchronized(lock) {
            stopPending = true
            pendingStart = null
            if (stopRequest != null) {
                synchronized(launchLock) { if (launchRequest === stopRequest) launchRequest = null }
            }
            val req = activeRequest
            if (req != null) {
                synchronized(launchLock) { if (launchRequest === req) launchRequest = null }
            }
        }
        teardownSession(stopService = true)
    }

    private suspend fun beginSession(gen: Int) {
        val startCfg = config ?: return

        // Local ownership until the atomic install below: an early return, a cancellation at any
        // suspension point or an exception releases whatever was already started here (mixer
        // thread, Wi-Fi locks). Once handedOff is set, teardown owns mixer / locks / client.
        var mix: RelayMixer? = null
        var locks: List<WifiManager.WifiLock> = emptyList()
        var handedOff = false
        try {
            // 1. Mixer (listening). A failure is reported but does not prevent publishing.
            try {
                val m = RelayMixer(appContext, tag = "DirectMixer")
                m.setMode(RelayListenMode.MIX_ALL)
                m.setSelectedStream(0)
                m.setSubscribed(emptySet())
                m.setFeedInjection(startCfg.injectEnabled)
                m.updateStreams(emptyList())
                // Publish the mixer to the cleanup path BEFORE start(): the caller's job may be
                // cancelled while the IO start is in flight, and the cancellation must still find
                // and stop a mixer thread that was started.
                mix = m
                val ok = withContext(Dispatchers.IO) { m.start() }
                if (!ok) {
                    mix = null
                    DirectController.onListeningError(appContext.getString(R.string.direct_error_audio_output))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                runCatching { mix?.stop() }
                mix = null
                Log.w(tag, "mixer start failed: ${t.javaClass.simpleName}: ${t.message}")
                DirectController.onListeningError(appContext.getString(R.string.direct_error_audio_output))
            }
            if (!isCurrentSession(gen)) return

            // 2. Wi-Fi locks: read the setting and acquire them locally (suspends on DataStore).
            //    They are only published in the atomic install below.
            locks = collectWifiLocks(appContext)
            if (!isCurrentSession(gen)) return

            // 3. Direct client (plain TCP; host listens, guest connects once).
            val c = DirectClient(
                device = publishLabel(),
                listener = SessionListener(gen),
            )
            synchronized(lock) {
                if (tearingDown || gen != generation.get() || !sessionActive) {
                    // Stale: the finally block releases the mixer and locks again.
                } else {
                    // Install everything atomically under the same lock teardown uses to swap
                    // fields: a teardown either ran before this block (we see the bumped
                    // generation and bail without any side effect) or runs after it (and finds
                    // the client and mixer to clean up).
                    val latest = config ?: startCfg
                    val m = mix
                    if (m != null) {
                        m.setMode(RelayListenMode.MIX_ALL)
                        m.setSelectedStream(0)
                        m.setSubscribed(emptySet())
                        m.setFeedInjection(latest.injectEnabled)
                    }
                    appliedPublishSource = latest.publishSource
                    mixer = mix
                    client = c
                    installWifiLocksLocked(locks)
                    statsJob = serviceScope.launch { statsLoop(gen) }
                    when (latest.role) {
                        DirectRole.HOST -> c.startHost(latest.port, latest.pairingCode)
                        DirectRole.GUEST -> c.connect(latest.host, latest.port, latest.pairingCode)
                    }
                    handedOff = true
                }
            }
        } finally {
            if (!handedOff) {
                releaseLocks(locks)
                runCatching { mix?.stop() }
            }
        }
    }

    private fun applyConfig(newConfig: DirectSessionConfig) {
        val old = config
        config = newConfig
        val m = mixer
        if (old == null || old.injectEnabled != newConfig.injectEnabled) {
            m?.setFeedInjection(newConfig.injectEnabled)
        }
        if (old == null || old.publishSource != newConfig.publishSource) {
            // Serialised publish-source application. The loop always re-reads the LATEST requested
            // source, so a burst like MIC -> DEVICE -> OFF collapses to the last request: no stale
            // foreground type is ever re-declared after a newer OFF, and maybeStartPublish only
            // runs for the final target.
            serviceScope.launch {
                publishApplyMutex.withLock {
                    while (true) {
                        val target = config?.publishSource ?: RelayPublishSource.OFF
                        val from = appliedPublishSource
                        if (target == from) break
                        appliedPublishSource = target
                        switchPublishSource(from, target)
                    }
                }
            }
        }
    }

    private fun installProjection(p: MediaProjection) {
        clearProjection()
        val token = Any()
        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                serviceScope.launch { handleProjectionStopped(token, p) }
            }
        }
        synchronized(projectionLock) {
            projection = p
            projectionCallback = cb
            projectionToken = token
        }
        val registered = runCatching { p.registerCallback(cb, mainHandler) }.isSuccess
        if (!registered) Log.w(tag, "projection.registerCallback failed")
        // Types are refreshed by the serialised publish-source apply when it flips to DEVICE;
        // dropping the projection type here would revoke the declaration the grant was obtained under.
    }

    private fun clearProjection() {
        val p: MediaProjection?
        val cb: MediaProjection.Callback?
        synchronized(projectionLock) {
            p = projection
            cb = projectionCallback
            projection = null
            projectionCallback = null
            projectionToken = null
        }
        if (p != null) {
            cb?.let { runCatching { p.unregisterCallback(it) } }
            runCatching { p.stop() }
        }
    }

    private fun handleProjectionStopped(token: Any, p: MediaProjection) {
        val current: Boolean
        synchronized(projectionLock) {
            current = projectionToken === token && projection === p
            if (current) {
                projection = null
                projectionCallback = null
                projectionToken = null
            }
        }
        if (!current) return
        Log.i(tag, "projection stopped by the system")
        if (config?.publishSource == RelayPublishSource.DEVICE) {
            stopPublisherAndPending()
            config = config?.let { it.copy(publishSource = RelayPublishSource.OFF) }
            appliedPublishSource = RelayPublishSource.OFF
            refreshForegroundTypes(RelayPublishSource.OFF)
            DirectController.onProjectionLost(appContext.getString(R.string.direct_publish_projection_stopped))
        }
    }

    private fun refreshForegroundTypes(source: RelayPublishSource) {
        val useMic = source == RelayPublishSource.MIC && MicCapture.hasPermission(appContext)
        val useProjection = source == RelayPublishSource.DEVICE && projection != null
        setTypes(useMic = useMic, useProjection = useProjection)
    }

    /**
     * Tears the whole session down. Idempotent. The generation bump and the clearing of every
     * session field happen atomically under [lock]; the blocking joins run afterwards without
     * holding it. A start that arrived while the teardown was pending/running is kept as
     * [pendingStart] (or the newer [launchRequest] token) and started once cleanup finishes
     * instead of stopping the service; otherwise stopSelf runs only when no newer generation
     * exists. [allowRestart] is false from onDestroy (a dying instance starts nothing).
     */
    private fun teardownSession(stopService: Boolean, allowRestart: Boolean = stopService) {
        val myGen: Int
        val c: DirectClient?
        val m: RelayMixer?
        var cancelledStats: Job? = null
        val stoppedRequest: LaunchRequest?
        synchronized(lock) {
            tearingDown = true
            stopPending = true
            myGen = generation.incrementAndGet()
            sessionActive = false
            startJob = null
            cancelledStats = statsJob
            statsJob = null
            stoppedRequest = activeRequest
            activeRequest = null
            c = client
            m = mixer
            client = null
            mixer = null
            releaseWifiLockLocked()
            // Clear the launch request only if it still belongs to the session being stopped; a
            // newer startSession() wrote its own token and must not be wiped here.
            if (stoppedRequest != null) {
                synchronized(launchLock) {
                    if (launchRequest === stoppedRequest) launchRequest = null
                }
            }
        }
        var next: LaunchRequest? = null
        var stopNow = false
        try {
            cancelledStats?.cancel()
            stopPublisherAndPending(c)
            clearProjection()
            appliedPublishSource = RelayPublishSource.OFF
            synchronized(publishLock) {
                publishRetry = false
                publishStarting = false
            }
            runCatching { c?.stop() }
            runCatching { m?.stop() }
            foregroundReady = false
            lastClientState = DirectClient.State.IDLE
        } finally {
            synchronized(lock) {
                tearingDown = false
                stopPending = false
                if (allowRestart) {
                    next = pendingStart ?: synchronized(launchLock) { launchRequest }
                    pendingStart = null
                } else {
                    pendingStart = null
                }
                // Only stop the service when nothing newer is waiting to start.
                if (next == null && stopService && generation.get() == myGen) {
                    stopNow = true
                }
            }
            val nextReq = next
            if (nextReq != null && allowRestart) {
                Log.i(tag, "starting pending session after teardown")
                beginSessionAsync(nextReq)
            } else if (stopNow) {
                // Re-check under the lock right before stopping: a session that started since the
                // decision above bumps the generation and must not be stopped.
                val stillIdle = synchronized(lock) { generation.get() == myGen && pendingStart == null }
                if (stillIdle) {
                    runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                    runCatching { stopSelf() }
                }
            }
            // Tells the controller its "session ending" busy state can be cleared.
            DirectController.onSessionEnded()
        }
    }

    // ------------------------------------------------------------------ publishing

    private fun publishLabel(): String {
        val model = runCatching { Build.MODEL }.getOrNull()?.trim().orEmpty()
        val label = if (model.isEmpty()) "Android" else "Android $model"
        return label.take(32)
    }

    // ------------------------------------------------------------------ Wi-Fi lock (call with [lock] held)

    private suspend fun collectWifiLocks(app: Context): List<WifiManager.WifiLock> =
        WifiLockHelper.collect(app, "direct")

    private fun installWifiLocksLocked(locks: List<WifiManager.WifiLock>) {
        wifiLocks.forEach { old -> runCatching { old.release() } }
        wifiLocks = locks.toMutableList()
        if (locks.isNotEmpty()) Log.i(tag, "direct wifi locks held: ${locks.size}")
    }

    private fun releaseLocks(locks: List<WifiManager.WifiLock>) {
        WifiLockHelper.release(locks)
    }

    private fun releaseWifiLockLocked() {
        val locks = wifiLocks
        wifiLocks = mutableListOf()
        for (lock in locks) runCatching { lock.release() }
    }

    /**
     * PlaybackCapture grabs the audio mix BEFORE volume is applied, so without muting the phone
     * keeps playing the captured audio too (the peer hears it and it can feed back into a mic).
     * SpeakerMute yields while the downlink is audible (RelayMixer reports it) and re-applies
     * the mute afterwards; these helpers keep the per-service ownership of the mute.
     *
     * SpeakerMute tracks owners in a thread-safe set, so both calls are idempotent and safe to
     * issue unconditionally from any thread (no local "muted" flag that could race between the
     * publisher coroutine and the client-callback cleanup).
     */
    private fun muteSpeakerForDevicePublish() {
        runCatching { PlaybackCapture.SpeakerMute.mute(appContext, "direct-device") }
    }

    private fun restoreSpeakerForDevicePublish() {
        runCatching { PlaybackCapture.SpeakerMute.restore(appContext, "direct-device") }
    }

    /**
     * Explicit retry for the already selected publish source: permission was granted after a
     * "Microphone permission is required" failure, a fresh MediaProjection grant arrived for the
     * still-selected Device chip, or a capture/encoder that stopped on its own is retried.
     * Re-declares the foreground types first (the microphone type may have been missing while
     * RECORD_AUDIO was revoked), then drives [maybeStartPublish]; it is a safe no-op while a
     * publisher / pending record exists or a start is already in flight ([publishRetry]).
     */
    private fun retryPublish() {
        val gen = generation.get()
        val c = client ?: return
        val cfg = config ?: return
        if (!isCurrentSession(gen)) return
        if (c.state != DirectClient.State.CONNECTED) return
        val source = cfg.publishSource
        if (source == RelayPublishSource.OFF) return
        refreshForegroundTypes(source)
        maybeStartPublish(gen)
    }

    /**
     * Called after a guest is connected / a session is ready (and when the publish source changes
     * while connected): opens the capture record for the requested source on IO, then asks the
     * client to publish. A request that arrives while an open is already in flight is not dropped:
     * [publishRetry] makes the in-flight attempt re-check the latest source when it finishes.
     * The open is bound to the connection epoch current when it started (see [linkEpoch]).
     */
    private fun maybeStartPublish(gen: Int) {
        if (!isCurrentSession(gen)) return
        val c = client ?: return
        val cfg = config ?: return
        val source = cfg.publishSource
        if (source == RelayPublishSource.OFF) return
        val epoch = linkEpoch.get()
        synchronized(publishLock) {
            if (publisher != null || pendingRecord != null) return
            if (publishStarting) {
                publishRetry = true
                return
            }
            publishStarting = true
            publishRetry = false
        }
        serviceScope.launch {
            var handedOff = false
            var record: AudioRecord? = null
            var retry = false
            try {
                if (!isCurrentSession(gen) || client !== c || epoch != linkEpoch.get()) return@launch
                when (source) {
                    RelayPublishSource.MIC -> {
                        if (!MicCapture.hasPermission(appContext)) {
                            DirectController.onPublishResult(false, 0, appContext.getString(R.string.direct_publish_need_mic_permission))
                            return@launch
                        }
                        val pref = InjectionPrefs(appContext)
                        record = withContext(Dispatchers.IO) {
                            MicCapture.open(
                                appContext,
                                input = MicCapture.parseInput(pref.micInput),
                                channelMode = MicCapture.parseChannels(pref.micChannels),
                            )
                        }
                        if (record == null) {
                            DirectController.onPublishResult(false, 0, "Microphone unavailable (${MicCapture.lastError ?: "unknown"})")
                            return@launch
                        }
                        handedOff = requestPublishWithRecord(gen, epoch, c, record, MicCapture.actualChannels, source)
                    }
                    RelayPublishSource.DEVICE -> {
                        val proj = projection
                        if (proj == null) {
                            DirectController.onPublishResult(false, 0, appContext.getString(R.string.direct_publish_need_projection))
                            return@launch
                        }
                        if (!PlaybackCapture.isSupported()) {
                            DirectController.onPublishResult(false, 0, appContext.getString(R.string.direct_publish_needs_android10))
                            return@launch
                        }
                        if (!MicCapture.hasPermission(appContext)) {
                            DirectController.onPublishResult(false, 0, appContext.getString(R.string.direct_publish_need_mic_permission))
                            return@launch
                        }
                        record = withContext(Dispatchers.IO) { PlaybackCapture.open(appContext, proj) }
                        if (record == null) {
                            DirectController.onPublishResult(false, 0, "Device audio unavailable (${PlaybackCapture.lastError ?: "unknown"})")
                            return@launch
                        }
                        muteSpeakerForDevicePublish()
                        handedOff = requestPublishWithRecord(gen, epoch, c, record, PlaybackCapture.Channels.actual, source)
                    }
                    RelayPublishSource.OFF -> {}
                }
            } catch (t: Throwable) {
                Log.w(tag, "publish open failed: ${t.javaClass.simpleName}: ${t.message}")
                DirectController.onPublishResult(false, 0, t.message ?: "publish failed")
            } finally {
                if (!handedOff) {
                    restoreSpeakerForDevicePublish()
                    record?.let { releaseRecord(it) }
                }
                synchronized(publishLock) {
                    publishStarting = false
                    retry = publishRetry
                    publishRetry = false
                }
                if (retry) maybeStartPublish(gen)
            }
        }
    }

    /** Stores [record] as pending (for connection [epoch]) and sends PUBLISH_REQ. Returns true when ownership moved. */
    private fun requestPublishWithRecord(
        gen: Int,
        epoch: Int,
        c: DirectClient,
        record: AudioRecord,
        channels: Int,
        source: RelayPublishSource,
    ): Boolean {
        val ch = if (channels == 1) 1 else 2
        val sourceKind = if (source == RelayPublishSource.MIC) RelayPublisher.SOURCE_MIC else RelayPublisher.SOURCE_DEVICE
        val cfg = PublishConfig(
            channels = ch,
            bitrateBps = RelayPublisher.bitrateFor(ch),
            label = publishLabel(),
            sourceKind = sourceKind,
            frameMs = RelayPublisher.FRAME_MS,
        )
        synchronized(publishLock) {
            if (!isCurrentSession(gen) || client !== c || epoch != linkEpoch.get() ||
                c.state != DirectClient.State.CONNECTED ||
                config?.publishSource != source || publisher != null || pendingRecord != null) {
                return false
            }
            pendingRecord = record
            pendingChannels = ch
            pendingSource = source
            pendingEpoch = epoch
            c.requestPublish(cfg)
        }
        return true
    }

    /**
     * Handles the PUBLISH_RESULT for connection [epoch]. A delayed result from an earlier guest
     * (host keeps the same service [gen] across guests) fails the epoch checks and is dropped
     * before it can touch the current connection's pending record or publisher.
     */
    private fun handlePublishResult(gen: Int, epoch: Int, ok: Boolean, streamId: Int, reason: String) {
        serviceScope.launch {
            if (!isCurrentSession(gen) || epoch != linkEpoch.get()) return@launch
            val c = client ?: return@launch
            if (ok) {
                var rec: AudioRecord? = null
                var ch = 0
                var src = RelayPublishSource.OFF
                var stale = false
                synchronized(publishLock) {
                    // Stale result (connection changed / record detached): never touch the pending
                    // record or publisher that may belong to a newer peer connection.
                    if (epoch != linkEpoch.get() || pendingEpoch != epoch) {
                        stale = true
                    } else {
                        rec = pendingRecord
                        ch = pendingChannels
                        src = pendingSource
                        pendingRecord = null
                        pendingEpoch = 0
                    }
                }
                if (stale) return@launch
                val record = rec
                if (record == null || config?.publishSource != src || src == RelayPublishSource.OFF) {
                    record?.let { releaseRecord(it) }
                    restoreSpeakerForDevicePublish()
                    c.requestPublish(null)
                    return@launch
                }
                val sourceKind = if (src == RelayPublishSource.MIC) RelayPublisher.SOURCE_MIC else RelayPublisher.SOURCE_DEVICE
                val holder = arrayOfNulls<RelayPublisher>(1)
                val pub = RelayPublisher(
                    record = record,
                    channels = ch,
                    streamId = streamId,
                    sourceKind = sourceKind,
                    send = { sid, frame -> c.sendMedia(sid, frame).accepted },
                    onStopped = { r -> handlePublisherStopped(gen, holder[0], r) },
                )
                holder[0] = pub
                // Register the publisher BEFORE start(): if its capture thread fails immediately
                // (e.g. startRecording() throws), onStopped runs at once and handlePublisherStopped
                // must find and clear this very publisher instead of leaving a dead one registered.
                var stored = false
                synchronized(publishLock) {
                    if (isCurrentSession(gen) && epoch == linkEpoch.get() && client === c &&
                        config?.publishSource == src && publisher == null && pendingRecord == null) {
                        publisher = pub
                        publishedStreamId = streamId
                        stored = true
                    }
                }
                if (!stored) {
                    releaseRecord(record)
                    restoreSpeakerForDevicePublish()
                    c.requestPublish(null)
                    return@launch
                }
                if (!pub.start()) {
                    synchronized(publishLock) {
                        if (publisher === pub) {
                            publisher = null
                            publishedStreamId = 0
                        }
                    }
                    releaseRecord(record)
                    restoreSpeakerForDevicePublish()
                    DirectController.onPublishResult(false, 0, "Opus encoder unavailable")
                    c.requestPublish(null)
                    return@launch
                }
                // Report "live" only when the publisher has not already finished on its own; the
                // capture thread sets `finished` BEFORE onStopped, and the report is posted while
                // still holding publishLock, so either we post first and handlePublisherStopped's
                // "stopped" report lands after (final state = stopped), or finished is already set
                // and nothing is reported as live.
                var live = false
                synchronized(publishLock) {
                    if (publisher === pub && !pub.finished) {
                        live = true
                        DirectController.onPublishResult(true, streamId, "")
                    }
                }
                if (live) updateNotification()
            } else {
                var rec: AudioRecord? = null
                var stale = false
                synchronized(publishLock) {
                    if (epoch != linkEpoch.get() || pendingEpoch != epoch) {
                        stale = true
                    } else {
                        rec = pendingRecord
                        pendingRecord = null
                        pendingEpoch = 0
                    }
                }
                if (stale) return@launch
                rec?.let { releaseRecord(it) }
                // A device-audio publish muted the phone before PUBLISH_REQ; a rejected request
                // (or one whose pending record vanished) must not leave the speaker muted.
                restoreSpeakerForDevicePublish()
                DirectController.onPublishResult(false, 0, reason)
            }
        }
    }

    private fun handlePublisherStopped(gen: Int, pub: RelayPublisher?, reason: String?) {
        serviceScope.launch {
            if (gen != generation.get()) return@launch
            synchronized(publishLock) {
                if (pub == null || publisher !== pub) return@launch
                publisher = null
                publishedStreamId = 0
            }
            Log.i(tag, "publisher stopped: ${reason ?: "stopped"}")
            restoreSpeakerForDevicePublish()
            DirectController.onPublishStopped(if (reason == "link lost") null else reason)
            // If the link is still up (capture failed), release the peer-side stream.
            if (reason != "link lost") client?.requestPublish(null)
            updateNotification()
        }
    }

    /**
     * Stops any publisher / pending record and clears the client's publish request (sends
     * UNPUBLISH). [unpublishClient] defaults to the current client; teardown passes the client it
     * captured under [lock] because the field is already cleared there.
     */
    private fun stopPublisherAndPending(unpublishClient: DirectClient? = client) {
        val pub: RelayPublisher?
        val rec: AudioRecord?
        synchronized(publishLock) {
            pub = publisher
            rec = pendingRecord
            publisher = null
            pendingRecord = null
            pendingEpoch = 0
            publishedStreamId = 0
        }
        // requestPublish(null) is idempotent: it only sends UNPUBLISH when a stream id is active.
        runCatching { unpublishClient?.requestPublish(null) }
        runCatching { pub?.stop() }
        rec?.let { releaseRecord(it) }
        restoreSpeakerForDevicePublish()
    }

    private fun releaseRecord(rec: AudioRecord) {
        runCatching { MicCapture.onRecordReleased(rec) }
        runCatching { rec.release() }
    }

    /**
     * Detaches the active publisher / pending capture record under [publishLock] without blocking.
     * Used when a peer vanishes: the caller stops them asynchronously, so a fast reconnect of the
     * next guest can never race a stale cleanup against the fresh publisher.
     */
    private fun detachPublisherAndPending(): Pair<RelayPublisher?, AudioRecord?> {
        synchronized(publishLock) {
            val pub = publisher
            val rec = pendingRecord
            publisher = null
            pendingRecord = null
            pendingEpoch = 0
            publishedStreamId = 0
            restoreSpeakerForDevicePublish()
            return pub to rec
        }
    }

    /** Runs under [publishApplyMutex]; [old]/[new] come from the serialised apply loop. */
    private fun switchPublishSource(old: RelayPublishSource, new: RelayPublishSource) {
        if (old == new) return
        val gen = generation.get()
        stopPublisherAndPending()
        if (old == RelayPublishSource.DEVICE && new != RelayPublishSource.DEVICE) {
            clearProjection()
        }
        refreshForegroundTypes(new)
        DirectController.onPublishStopped(null, clearError = true)
        if (new == RelayPublishSource.OFF) {
            updateNotification()
            return
        }
        if (!isCurrentSession(gen)) return
        val c = client ?: return
        if (c.state != DirectClient.State.CONNECTED) return // started from onReady once connected
        maybeStartPublish(gen)
    }

    /**
     * Finishes a lost-link teardown off the client thread. The publisher / pending record / device
     * projection were already detached synchronously in the state callback; this only performs the
     * blocking stops and, for a terminal failure ([failed] = true), tears the service down.
     */
    private fun handleConnectionLost(gen: Int, failed: Boolean, detached: Pair<RelayPublisher?, AudioRecord?>) {
        runCatching { detached.first?.stop() }
        detached.second?.let { releaseRecord(it) }
        if (gen != generation.get()) return
        updateNotification()
        if (failed) {
            // Terminal failure (guest connect/auth error, host bind/listener error): session over.
            teardownSession(stopService = true)
        }
    }

    // ------------------------------------------------------------------ client callbacks

    private inner class SessionListener(private val gen: Int) : DirectClient.Listener {
        private fun current(): Boolean = gen == generation.get()

        override fun onState(state: DirectClient.State, error: String?) {
            if (!current()) return
            val prev = lastClientState
            lastClientState = state
            DirectController.onClientState(state, error)
            val lost = when (state) {
                DirectClient.State.FAILED -> true
                // Host: a guest that was authenticating or connected is gone; listener stays up.
                DirectClient.State.LISTENING ->
                    prev == DirectClient.State.CONNECTED || prev == DirectClient.State.AUTHENTICATING
                else -> false
            }
            if (lost) {
                // New connection epoch: any in-flight publish-open / delayed publish-result from
                // the previous connection is now stale. Also mark a terminal teardown pending
                // synchronously, before the blocking cleanup starts, so a start arriving in the
                // meantime is queued as a pending start instead of being dropped.
                linkEpoch.incrementAndGet()
                if (state == DirectClient.State.FAILED) {
                    synchronized(lock) { stopPending = true }
                }
                // Drop the wanted publish synchronously so a new guest's WELCOME can never send a
                // PUBLISH_REQ ahead of the fresh capture record onReady will open.
                runCatching { client?.requestPublish(null) }
                val detached = detachPublisherAndPending()
                if (config?.publishSource == RelayPublishSource.DEVICE) {
                    // A MediaProjection grant belongs to the guest that left; stop device publishing.
                    clearProjection()
                    config = config?.let { it.copy(publishSource = RelayPublishSource.OFF) }
                    appliedPublishSource = RelayPublishSource.OFF
                    refreshForegroundTypes(RelayPublishSource.OFF)
                    DirectController.onProjectionLost(null)
                }
                val terminal = state == DirectClient.State.FAILED
                serviceScope.launch { handleConnectionLost(gen, terminal, detached) }
            }
            updateNotification()
        }

        override fun onReady(peerDevice: String, sessionId: Long) {
            if (!current()) return
            // New peer connection: bump the epoch before starting/retrying publishing.
            linkEpoch.incrementAndGet()
            lastClientState = DirectClient.State.CONNECTED
            DirectController.onReady(peerDevice, sessionId)
            maybeStartPublish(gen)
            updateNotification()
        }

        override fun onStreamsChanged(streams: List<RelayStreamInfo>) {
            if (!current()) return
            val m = mixer
            if (m != null) {
                m.updateStreams(streams)
                m.setSubscribed(streams.map { it.streamId }.toSet())
                m.setMode(RelayListenMode.MIX_ALL)
                m.setSelectedStream(0)
            }
            DirectController.onStreamsChanged(streams)
        }

        override fun onPublishResult(ok: Boolean, streamId: Int, reason: String) {
            if (!current()) return
            // Bind the result to the connection epoch it arrived on; handlePublishResult drops it
            // if a guest change / link loss happened while the coroutine was being dispatched.
            handlePublishResult(gen, linkEpoch.get(), ok, streamId, reason)
        }

        override fun onMedia(streamId: Int, header: FrameHeader, payload: ByteArray, offset: Int, length: Int) {
            if (!current()) return
            mixer?.pushMedia(streamId, header, payload, offset, length)
        }
    }

    // ------------------------------------------------------------------ stats

    private suspend fun statsLoop(gen: Int) {
        while (gen == generation.get() && sessionActive) {
            delay(500)
            if (gen != generation.get()) break
            val c = client ?: continue
            val cs = c.stats
            val ms = mixer?.stats
            val pub = publisher
            DirectController.onSessionStats(
                RelayUiStats(
                    rttMs = cs.rttMs,
                    playing = ms?.playing ?: false,
                    activeStreams = ms?.activeStreams ?: 0,
                    jitterTargetMs = ms?.jitterTargetMs ?: 60,
                    bufferedMs = ms?.bufferedMs ?: 0,
                    late = ms?.late ?: 0,
                    plc = ms?.plc ?: 0,
                    underruns = ms?.underruns ?: 0,
                    dropped = ms?.dropped ?: 0,
                    rxPackets = ms?.rxPackets ?: 0,
                    txFrames = cs.txFrames,
                    txMedia = cs.txMedia,
                    txBytes = cs.txBytes,
                    rxBytes = cs.rxBytes,
                    mediaDropped = cs.mediaDropped,
                    queuedMs = cs.queuedMs,
                    txPublishedFrames = if (publishedStreamId != 0) pub?.sentFrames ?: 0 else 0,
                    txPublishedBytes = if (publishedStreamId != 0) pub?.sentBytes ?: 0 else 0,
                )
            )
        }
    }

    // ------------------------------------------------------------------ foreground + notification

    private fun startForegroundCompat() {
        val notification = buildNotification()
        val needsMic = foregroundTypes and TYPE_MIC != 0
        val needsProjection = foregroundTypes and TYPE_PROJECTION != 0
        val ok = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                if (needsMic) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                if (needsProjection) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                startForeground(NOTIFICATION_ID, notification, type)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && needsProjection) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                )
            } else {
                // API 24-29 (and 29 without projection): microphone/playback types only exist from
                // API 30; an untyped foreground service follows the same rule as RelayService.
                startForeground(NOTIFICATION_ID, notification)
            }
        }
        if (ok.isFailure) {
            Log.w(tag, "typed startForeground failed (${ok.exceptionOrNull()?.javaClass?.simpleName}), retrying untyped")
            runCatching { startForeground(NOTIFICATION_ID, notification) }
        }
        if (ok.isSuccess) markForegroundReady() else Log.w(tag, "service is foreground but untyped")
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = notificationText.ifEmpty { getString(R.string.direct_notification_text_idle) }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_pair)
            .setContentTitle(getString(R.string.direct_notification_title))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .build()
    }

    private fun updateNotification() {
        val state = lastClientState
        val role = config?.role
        val port = config?.port ?: DirectProtocol.DEFAULT_PORT
        notificationText = when (state) {
            DirectClient.State.CONNECTED -> if (role == DirectRole.GUEST) {
                getString(R.string.direct_notification_text_connected_guest)
            } else {
                getString(R.string.direct_notification_text_connected_host, port)
            }
            DirectClient.State.CONNECTING -> getString(R.string.direct_notification_text_connecting)
            DirectClient.State.AUTHENTICATING -> if (role == DirectRole.HOST) {
                getString(R.string.direct_notification_text_guest_auth)
            } else {
                getString(R.string.direct_notification_text_connecting)
            }
            DirectClient.State.LISTENING -> getString(R.string.direct_notification_text_listening, port)
            DirectClient.State.FAILED -> getString(R.string.direct_notification_text_failed)
            DirectClient.State.IDLE -> getString(R.string.direct_notification_text_idle)
        }
        if (instance === this) {
            runCatching {
                val manager = getSystemService(NotificationManager::class.java)
                manager?.notify(NOTIFICATION_ID, buildNotification())
            }
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.direct_notification_channel),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        manager.createNotificationChannel(channel)
    }

    /** Launch token of one [startSession] call; identity compare keeps a stale stop from clearing it. */
    private class LaunchRequest(val config: DirectSessionConfig)

    companion object {
        private const val CHANNEL_ID = "direct_lan"
        private const val NOTIFICATION_ID = 0x1004
        private const val TYPE_PLAYBACK = 1
        private const val TYPE_MIC = 2
        private const val TYPE_PROJECTION = 4

        @Volatile
        private var foregroundTypes = TYPE_PLAYBACK

        @Volatile
        private var instance: DirectService? = null

        /**
         * Launch token written by [startSession]. Each start gets a fresh object identity; stale
         * stops / teardowns compare with `===` so they only clear the request they actually
         * stopped and never a newer start.
         */
        @Volatile
        private var launchRequest: LaunchRequest? = null

        private val launchLock = Any()

        /** Whether the service has really entered the foreground (mirrors RelayService). */
        @Volatile
        var foregroundReady: Boolean = false
            private set

        internal fun markForegroundReady() {
            foregroundReady = true
        }

        suspend fun awaitForeground(timeoutMs: Long = 2_000): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (foregroundReady) return true
                delay(20)
            }
            return foregroundReady
        }

        private fun computeTypes(context: Context, source: RelayPublishSource, projection: MediaProjection?): Int {
            var t = TYPE_PLAYBACK
            if (source == RelayPublishSource.MIC && MicCapture.hasPermission(context)) t = t or TYPE_MIC
            if (source == RelayPublishSource.DEVICE && projection != null) t = t or TYPE_PROJECTION
            return t
        }

        /** Declares the foreground types actually in use; a change re-declares immediately. */
        fun setTypes(useMic: Boolean, useProjection: Boolean) {
            val next = TYPE_PLAYBACK or (if (useMic) TYPE_MIC else 0) or (if (useProjection) TYPE_PROJECTION else 0)
            val changed = foregroundTypes != next
            foregroundTypes = next
            if (changed) {
                foregroundReady = false
                instance?.let { svc -> runCatching { svc.startForegroundCompat() } }
            }
        }

        fun ensureRunning(context: Context) {
            runCatching {
                val intent = Intent(context, DirectService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.onFailure {
                Log.w("DirectService", "start failed: ${it.javaClass.simpleName}: ${it.message}")
            }
        }

        /** Starts a host/guest session with [config]. Call from a visible Activity. */
        fun startSession(context: Context, config: DirectSessionConfig) {
            val app = context.applicationContext
            synchronized(launchLock) { launchRequest = LaunchRequest(config) }
            val inst = instance
            foregroundTypes = computeTypes(app, config.publishSource, inst?.projection)
            foregroundReady = false
            ensureRunning(app)
        }

        /** Applies publish/injection changes live while a session is active. */
        fun updateConfig(context: Context, config: DirectSessionConfig) {
            instance?.applyConfig(config)
        }

        /**
         * Retries publishing for the already selected source (permission granted after a failure,
         * fresh MediaProjection grant, or a capture/encoder that stopped). Safe to call any time.
         */
        fun retryPublish(context: Context) {
            instance?.retryPublish()
        }

        /**
         * Starts the mediaProjection-type foreground declaration BEFORE the Activity calls
         * `getMediaProjection()`, and waits until the service is really foreground — same rule and
         * timing as RelayService.prepareProjection / UplinkController.prepareProjection.
         */
        suspend fun prepareProjection(context: Context): Boolean {
            val app = context.applicationContext
            val inst = instance
            val source = inst?.config?.publishSource ?: synchronized(launchLock) { launchRequest?.config?.publishSource }
            val useMic = source == RelayPublishSource.MIC && MicCapture.hasPermission(app)
            setTypes(useMic = useMic, useProjection = true)
            ensureRunning(app)
            return awaitForeground()
        }

        /**
         * Drops the provisional `mediaProjection` foreground type again when the grant flow bailed
         * out. A service that has no active session left stops itself instead of lingering.
         */
        fun dropProjection(context: Context) {
            val app = context.applicationContext
            val inst = instance
            if (inst == null || !inst.sessionActive) {
                foregroundReady = false
                runCatching { app.stopService(Intent(app, DirectService::class.java)) }
                return
            }
            inst.refreshForegroundTypes(inst.config?.publishSource ?: RelayPublishSource.OFF)
        }

        /** Hand a freshly granted MediaProjection to the running service (registers its callback). */
        fun installProjection(context: Context, projection: MediaProjection) {
            val inst = instance
            if (inst != null) {
                inst.installProjection(projection)
            } else {
                runCatching { projection.stop() }
            }
        }

        /**
         * Disconnects / stops hosting: stops client/mixer/publisher, releases the projection.
         * Clears only the launch request that was current when stop was requested (a newer
         * startSession() that raced in keeps its request and is started once teardown finishes);
         * notifies the controller via [DirectController.onSessionEnded] when cleanup is complete.
         */
        fun stopSession(context: Context) {
            val captured = synchronized(launchLock) { launchRequest }
            val inst = instance
            if (inst != null) {
                inst.stopSessionInternal(captured)
            } else {
                val keepNewer = synchronized(launchLock) {
                    if (launchRequest === captured) {
                        launchRequest = null
                        false
                    } else {
                        true
                    }
                }
                foregroundReady = false
                if (!keepNewer) {
                    runCatching { context.stopService(Intent(context, DirectService::class.java)) }
                }
                DirectController.onSessionEnded()
            }
        }

        /** Stops the service from the outside; idempotent. */
        fun stop(context: Context) {
            foregroundReady = false
            runCatching { context.stopService(Intent(context, DirectService::class.java)) }
        }
    }
}
